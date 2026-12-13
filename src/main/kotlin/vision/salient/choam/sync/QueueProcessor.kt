package vision.salient.choam.sync

import mu.KotlinLogging
import vision.salient.choam.cli.TargetResolver
import vision.salient.choam.config.ChoamConfig
import vision.salient.choam.config.MachineProfile
import vision.salient.choam.lowPriority
import vision.salient.choam.niceRemote
import vision.salient.choam.network.*
import vision.salient.choam.receipt.QueueReceiptStore
import vision.salient.choam.receipt.TransferReceiptState
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

private val logger = KotlinLogging.logger {}

enum class ProcessingMode {
    /** User is at the terminal — show colored output */
    INTERACTIVE,
    /** Daemon or web trigger — log only, fail-closed on pre-flight */
    UNATTENDED
}

data class ProcessingResult(
    val completed: Int,
    val failed: Int,
    val deferred: Int
)

/** Receipt-only state for an already-present legacy success. */
internal fun alreadyPresentReceiptState(authoritativeComparison: Boolean): TransferReceiptState =
    if (authoritativeComparison) TransferReceiptState.VERIFYING_FILES else TransferReceiptState.DEFERRED

/** A receipt attempt is eligible only for a no-follow-links regular-file observation. */
internal fun receiptExpectationsFor(
    attributes: BasicFileAttributes?,
    reusable: QueueReceiptStore.Expectations? = null,
): QueueReceiptStore.Expectations? =
    attributes?.takeIf { it.isRegularFile }?.let { reusable ?: QueueReceiptStore.Expectations(it.size(), 1) }

/**
 * Unified queue processor used by CLI, daemon, and web.
 *
 * Eliminates the three duplicated processing implementations with a single
 * class that handles both interactive and unattended modes.
 */
class QueueProcessor(
    private val config: ChoamConfig,
    private val queue: TransferQueueStore,
    private val mode: ProcessingMode = ProcessingMode.UNATTENDED,
    private val bandwidthOverride: Int? = null,
    private val echo: (String) -> Unit = { logger.info { it } }
) {
    private val rsyncEngine = RsyncTransferEngine()
    private val historyStore = SyncHistoryStore()
    private val networkDetector = NetworkDetector()
    private val receiptStore = QueueReceiptStore(queue.receiptDatabasePath)
    private data class Reachability(val reachable: Boolean, val checkedAt: Long)
    private val sshReachability = mutableMapOf<String, Reachability>()

    /** ICMP may be blocked even when the queue's actual SSH transport works. */
    private fun sshTransportReachable(machine: MachineProfile, route: NetworkRoute, requireTrustedHost: Boolean): Boolean {
        val target = machine.sshUser?.let { "$it@${route.targetAddress}" } ?: route.targetAddress
        val key = "$target:${machine.sshPort}:$requireTrustedHost"
        val now = System.currentTimeMillis()
        sshReachability[key]?.let { cached ->
            if (now - cached.checkedAt < 30_000) return cached.reachable
        }
        val command = buildList {
            add("ssh")
            add("-o"); add("BatchMode=yes")
            if (requireTrustedHost) { add("-o"); add("StrictHostKeyChecking=yes") }
            add("-o"); add("ConnectionAttempts=1")
            add("-o"); add("ConnectTimeout=5")
            if (machine.sshPort != 22) { add("-p"); add(machine.sshPort.toString()) }
            add(target)
            add(niceRemote("true"))
        }
        val reachable = try {
            val process = ProcessBuilder(lowPriority(command))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                false
            } else {
                process.exitValue() == 0
            }
        } catch (e: Exception) {
            logger.debug(e) { "SSH reachability probe failed for ${route.targetAddress}" }
            false
        }
        sshReachability[key] = Reachability(reachable, System.currentTimeMillis())
        return reachable
    }

    /**
     * Only a regular file has a local expectation trusted by this tranche. New directory
     * receipts are deliberately ineligible: root metadata cannot prove a tree was stable.
     * Every attempt revalidates the current source before it may reuse stored expectations.
     */
    private fun receiptExpectations(entry: TransferQueueEntry, source: File): QueueReceiptStore.Expectations? {
        val attributes = try {
            Files.readAttributes(source.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: Exception) {
            return null
        }
        return receiptExpectationsFor(attributes, receiptStore.reusableExpectations(entry.id))
    }

    private fun admitReceipt(entry: TransferQueueEntry, source: File): Boolean {
        val expectations = receiptExpectations(entry, source) ?: return false
        return when (receiptStore.admit(entry.id, expectations.bytes, expectations.files)) {
            is QueueReceiptStore.MutationResult.Applied -> true
            QueueReceiptStore.MutationResult.Unavailable -> {
                logger.warn { "Receipt storage unavailable; legacy queue processing continues" }
                false
            }
            else -> false
        }
    }

    private fun observeReceipt(admitted: Boolean, entry: TransferQueueEntry, state: TransferReceiptState, failureCode: String? = null, processExitCode: Int? = null) {
        if (!admitted) return
        if (receiptStore.observe(entry.id, state, failureCode, processExitCode) == QueueReceiptStore.MutationResult.Unavailable) {
            logger.warn { "Receipt storage unavailable; legacy queue processing continues" }
        }
    }

    private fun observeExistingReceipt(entry: TransferQueueEntry, state: TransferReceiptState, failureCode: String) {
        observeReceipt(receiptStore.load(entry.id) is QueueReceiptStore.ReadResult.Present, entry, state, failureCode)
    }

    /**
     * Process all pending queue entries.
     * Returns a summary of results.
     */
    fun processAll(onlyEntryId: String? = null): ProcessingResult {
        // Watchdog: recover stale RUNNING entries
        val recovered = if (onlyEntryId == null) queue.recoverStaleRunning() else 0
        if (recovered > 0) {
            echo("Watchdog: recovered $recovered stale transfers stuck in RUNNING state")
        }

        // Check network quality before claiming any entries
        val networkStatus = networkDetector.assessNetwork()
        when (networkStatus.quality) {
            NetworkQuality.HOTSPOT -> {
                echo("Skipping queue — connected to hotspot: ${networkStatus.ssid}")
                return ProcessingResult(0, 0, 0)
            }
            NetworkQuality.OFFLINE -> {
                echo("Skipping queue — no network connectivity.")
                return ProcessingResult(0, 0, 0)
            }
            else -> {}
        }

        val localMachine = TargetResolver(config).findLocalMachine()
        if (localMachine == null) {
            echo("Cannot determine local machine.")
            return ProcessingResult(0, 0, 0)
        }

        // Atomic claim loop — two concurrent processors will never claim the same entry.
        // claimNext() uses SELECT+UPDATE in a transaction with PID tracking.
        var completed = 0
        var failed = 0
        var deferred = 0

        while (true) {
            val entry = queue.claimNext(onlyEntryId) ?: break

            try {
                val result = processSingle(entry, localMachine)
                when (result) {
                    SingleResult.COMPLETED -> completed++
                    SingleResult.FAILED -> failed++
                    SingleResult.DEFERRED -> deferred++
                }
            } catch (e: Exception) {
                logger.error(e) { "Unexpected error processing ${entry.id}" }
                failWithBackoff(entry, "Internal error: ${e.message}")
                failed++
            }
            if (onlyEntryId != null) break
        }

        if (completed + failed + deferred == 0) {
            echo("No pending transfers to process.")
        } else {
            echo("Queue complete: $completed succeeded, $failed failed, $deferred deferred")
        }
        return ProcessingResult(completed, failed, deferred)
    }

    enum class SingleResult { COMPLETED, FAILED, DEFERRED }

    /**
     * Mark an entry FAILED with bounded-retry semantics: increment the retry counter and
     * schedule exponential backoff, or give up once MAX_RETRIES is exceeded.
     *
     * Any bare FAILED transition remains immediately claimable. Routing every deterministic
     * processing failure through this method prevents one bad entry from spinning and
     * starving the rest of the queue.
     */
    private fun failWithBackoff(entry: TransferQueueEntry, message: String, bytes: Long? = null) {
        // Error detail remains exclusively in the legacy queue. Receipts get a fixed code only.
        // A receipt is strictly observational.  Do not infer it exists or let it affect retry.
        observeExistingReceipt(entry, TransferReceiptState.FAILED, "PROCESSING_FAILED")
        val newRetryCount = entry.retryCount + 1
        val exhausted = newRetryCount > TransferQueueEntry.MAX_RETRIES
        val nextRetry = if (exhausted) null else TransferQueueEntry.nextBackoff(newRetryCount)
        val suffix = if (exhausted) " [max retries exhausted]" else ""
        queue.update(entry.id) {
            it.copy(
                status = TransferStatus.FAILED,
                error = message + suffix,
                retryCount = newRetryCount,
                nextRetryAt = nextRetry?.toString(),
                bytesTransferred = bytes ?: it.bytesTransferred
            )
        }
    }

    private fun processSingle(
        entry: TransferQueueEntry,
        localMachine: MachineProfile
    ): SingleResult {
        val remoteMachine = config.machines[entry.destinationMachine]
        if (remoteMachine == null) {
            echo("  ${entry.id}: unknown machine '${entry.destinationMachine}'")
            failWithBackoff(entry, "Unknown machine")
            return SingleResult.FAILED
        }
        if (entry.mode == TransferMode.MOVE && moveHostsOverlap(localMachine, remoteMachine)) {
            failWithBackoff(entry, "MOVE requires distinct source and destination machine identities")
            return SingleResult.FAILED
        }

        val srcFile = File(entry.sourcePath)
        if (entry.mode == TransferMode.MOVE && isMoveCleanupStagedPath(srcFile.toPath())) {
            failWithBackoff(entry, MOVE_STAGED_SOURCE_REFUSAL)
            return SingleResult.FAILED
        }
        if (!srcFile.exists()) {
            echo("  ${entry.id}: source not found: ${entry.sourcePath}")
            // Back off instead of a bare FAILED. A bare FAILED keeps retry_count=0 /
            // next_retry_at=NULL, so claimNext() re-claims this same (oldest) entry
            // immediately and the drain spins on it, never reaching the others — the queue
            // looks frozen. Backoff makes the drain skip past to other transfers and lets a
            // permanently-missing source exhaust its retries and drop out of contention.
            val cleanupDetail = if (entry.mode == TransferMode.MOVE) {
                MoveCleanupJournal(queue.receiptDatabasePath).missingSourceDetail(entry.id)
            } else null
            if (cleanupDetail != null) echo("  ${entry.id}: $cleanupDetail")
            failWithBackoff(entry, cleanupDetail ?: "Source not found")
            return SingleResult.FAILED
        }

        if (entry.mode == TransferMode.MOVE && !Files.isRegularFile(srcFile.toPath(), NOFOLLOW_LINKS) &&
            !Files.isDirectory(srcFile.toPath(), NOFOLLOW_LINKS)
        ) {
            val reason = "Queued MOVE requires a regular file or directory source"
            echo("  ${entry.id}: $reason")
            failWithBackoff(entry, reason)
            return SingleResult.FAILED
        }

        val route = networkDetector.detectBestRoute(localMachine, remoteMachine)
        val connectivity = networkDetector.testConnectivity(route)
        if (!connectivity.reachable && !sshTransportReachable(remoteMachine, route, entry.mode == TransferMode.MOVE)) {
            echo("  ${entry.id}: ${remoteMachine.name} unreachable — will retry later")
            queue.defer(entry.id, "${remoteMachine.name} unreachable")
            return SingleResult.DEFERRED
        }
        if (!connectivity.reachable) {
            echo("  ${entry.id}: ICMP unavailable; SSH transport confirmed")
        }

        // ── SOURCE GUARD: acquire lock, lsof check, fingerprint ──
        val guard = try {
            SourceGuard.acquire(entry.sourcePath, entry.mode, entry.id)
        } catch (e: SourceGuardException) {
            echo("  ${entry.id}: SourceGuard: ${e.message}")
            failWithBackoff(entry, "[SG_ACQUIRE] ${e.message}")
            return SingleResult.FAILED
        }

        // For SQLite MOVE: checkpoint WAL and verify quiescent before any transfer work
        if (entry.mode == TransferMode.MOVE && srcFile.isFile && SourceGuard.isSqlite(entry.sourcePath)) {
            try {
                guard.checkpointAndVerifyWal()
            } catch (e: SourceGuardException) {
                echo("  ${entry.id}: SQLite not quiescent: ${e.message}")
                failWithBackoff(entry, "[SG_WAL] ${e.message}")
                guard.close()
                return SingleResult.FAILED
            }
        }

        try {
            // Update daemon health with active transfer info
            vision.salient.choam.daemon.DaemonState.activeTransferId = entry.id
            vision.salient.choam.daemon.DaemonState.activeTransferName = java.io.File(entry.sourcePath).name
            vision.salient.choam.daemon.DaemonState.writeHealth()

            return processSingleGuarded(entry, localMachine, remoteMachine, route, guard)
        } finally {
            guard.close()
            vision.salient.choam.daemon.DaemonState.activeTransferId = null
            vision.salient.choam.daemon.DaemonState.activeTransferName = null
            vision.salient.choam.daemon.DaemonState.writeHealth()
        }
    }

    private fun cleanupDirectoryMove(
        entry: TransferQueueEntry,
        source: File,
        manifest: DirectoryMoveManifest,
        localMachine: MachineProfile,
        remoteMachine: MachineProfile,
        route: NetworkRoute
    ): VerifyResult {
        val destination = ManifestWriter.resolveRemoteDirPath(source, entry.destinationPath)
        val result = PostTransferVerifier.verifyDirectory(manifest, destination, remoteMachine, route)
        if (result.verified != manifest.files.size || result.failed.isNotEmpty()) {
            return VerifyResult(false, "Directory MOVE could not verify every destination file. Source retained.")
        }
        return try {
            val root = source.toPath().toRealPath()
            val current = DirectoryMoveManifest.capture(source.toPath(), entry.moveExclusions)
            if (current.rootFileKey != manifest.rootFileKey || current.files != manifest.files) {
                return VerifyResult(false, "Directory contents changed before cleanup. Source retained.")
            }
            val journal = MoveCleanupJournal(queue.receiptDatabasePath)
            var removed = 0
            var registryPending = 0
            for ((relative, fingerprint) in manifest.files) {
                val file = root.resolve(relative)
                if (file.toRealPath() != file) {
                    return VerifyResult(false, "Directory MOVE cleanup stopped after $removed files: source path changed")
                }
                SourceGuard.acquire(file.toString(), TransferMode.MOVE, entry.id).use { fileGuard ->
                    if (fileGuard.fingerprint != fingerprint) {
                        return VerifyResult(false, "Directory MOVE cleanup stopped after $removed files: source identity changed")
                    }
                    val remoteFile = "$destination/$relative"
                    if (!PostTransferVerifier.verifySingleFile(file.toFile(), remoteFile, remoteMachine, route, fingerprint)) {
                        return VerifyResult(false, "Directory MOVE cleanup stopped after $removed files: destination evidence changed")
                    }
                    val cleanup = journal.removeAndReconcile(
                        fileGuard, localMachine.name.takeUnless { entry.noCatalog }, remoteMachine.name, remoteFile, entry.id
                    ) {
                        PostTransferVerifier.verifySingleFile(file.toFile(), remoteFile, remoteMachine, route, fingerprint)
                    }
                    cleanup.registry?.takeUnless { it.passed }?.let {
                        registryPending++
                        if (registryPending == 1) echo("  ${entry.id}: first registry issue: ${it.detail}")
                    }
                    if (!cleanup.removal.passed) {
                        val registryDetail = cleanup.registry?.takeIf { !it.passed }?.let { "; registry pending: ${it.detail}" }.orEmpty()
                        return VerifyResult(false, "Directory MOVE cleanup stopped after $removed files: ${cleanup.removal.detail}$registryDetail")
                    }
                    removed++
                }
            }
            if (registryPending > 0) {
                echo("  ${entry.id}: $registryPending moved file(s) need registry reconciliation")
            }
            VerifyResult(true, "Authorized directory files removed")
        } catch (error: Exception) {
            VerifyResult(false, "Directory MOVE cleanup requires reconciliation: ${error.message}")
        }
    }


    /** Process a single entry with the caller's source guard held. */
    private fun processSingleGuarded(
        entry: TransferQueueEntry,
        localMachine: MachineProfile,
        remoteMachine: MachineProfile,
        route: NetworkRoute,
        guard: SourceGuard
    ): SingleResult {
        val srcFile = File(entry.sourcePath)
        if (entry.moveExclusions.isNotEmpty() && (entry.mode != TransferMode.MOVE || !srcFile.isDirectory)) {
            failWithBackoff(entry, "Scoped MOVE requires the original source directory")
            return SingleResult.FAILED
        }
        val effectiveBwLimit = bandwidthOverride ?: entry.bandwidthLimitKBps
        val exactDirectoryDestination = entry.mode == TransferMode.MOVE && srcFile.isDirectory &&
            !entry.destinationPath.endsWith("/")
        val directoryMove = if (entry.mode == TransferMode.MOVE && srcFile.isDirectory) {
            try {
                if (exactDirectoryDestination) {
                    val destination = Path.of(entry.destinationPath)
                    if (!destination.isAbsolute || destination.parent == null || destination.normalize() != destination) {
                        failWithBackoff(entry, "Exact directory MOVE requires a normalized absolute destination directory")
                        return SingleResult.FAILED
                    }
                }
                val previous = MoveCleanupJournal(queue.receiptDatabasePath).latestQueueCleanupAttempt(entry.id)
                if (previous != null) {
                    failWithBackoff(entry, "Directory MOVE cleanup already began. Inspect the latest attempt with choam move-cleanup $previous.")
                    return SingleResult.FAILED
                }
                DirectoryMoveManifest.capture(srcFile.toPath(), entry.moveExclusions)
            } catch (error: Exception) {
                failWithBackoff(entry, "Directory MOVE manifest or cleanup journal unavailable: ${error.message}")
                return SingleResult.FAILED
            }
        } else null

        // This is the first point at which source ownership is guarded.  Admission failure is
        // receipt-only: transfer semantics, cancellation, and retry accounting stay legacy-owned.
        val receiptAdmitted = admitReceipt(entry, srcFile)
        observeReceipt(receiptAdmitted, entry, TransferReceiptState.ACTIVE)

        // ── PRE-FLIGHT SAFETY CHECK ──
        val manifestPairs = directoryMove?.let { manifest ->
            val destination = ManifestWriter.resolveRemoteDirPath(srcFile, entry.destinationPath)
            manifest.files.keys.map { relative -> srcFile.resolve(relative) to "$destination/$relative" }
        }
        val preflightOutcome = SendPreflight.checkRemoteFiles(
            listOf(entry.sourcePath), entry.destinationPath, remoteMachine, route, manifestPairs,
            requireTrustedHost = entry.mode == TransferMode.MOVE
        )

        when (preflightOutcome) {
            is PreflightOutcome.UnsafeAbort -> {
                echo("  ${entry.id}: pre-flight unsafe — ${preflightOutcome.reason}")
                // Backoff (not a bare FAILED) so a persistently-unsafe/timing-out pre-flight
                // can't be instantly re-claimed and spin the drain on one entry.
                failWithBackoff(entry, preflightOutcome.reason)
                return SingleResult.FAILED
            }
            is PreflightOutcome.FallThrough -> {
                // SSH unreachable for pre-flight — defer rather than proceeding blind
                echo("  ${entry.id}: pre-flight SSH unreachable — deferring")
                observeReceipt(receiptAdmitted, entry, TransferReceiptState.DEFERRED, failureCode = "NETWORK_DEFERRED")
                queue.defer(entry.id, "pre-flight SSH unreachable")
                return SingleResult.DEFERRED
            }
            is PreflightOutcome.Resolved -> {
                val preflight = preflightOutcome.result

                if (preflight.hasConflicts && !entry.force && !entry.backup) {
                    // A conflict is DETERMINISTIC: the same preflight will keep producing it until
                    // a human resolves the destination. A bare FAILED here (retry_count=0,
                    // next_retry_at=NULL) is re-claimed by claimNext() instantly, spinning a tight
                    // loop that wedges the whole queue behind this one entry (observed: 94 min at
                    // ~26 s/iteration on a phantom .DS_Store conflict). Route through backoff so the
                    // drain moves on to other transfers and this entry exhausts its retries instead.
                    val conflictNames = preflight.conflictFiles.take(3).joinToString { File(it.localPath).name }
                    echo("  ${entry.id}: CONFLICT — ${preflight.conflictFiles.size} destination file(s) differ: $conflictNames")
                    failWithBackoff(entry,
                        "Conflict: ${preflight.conflictFiles.size} destination file(s) exist with different content ($conflictNames). " +
                            "Use --force to overwrite or --backup to preserve the remote copies.")
                    return SingleResult.FAILED
                }

                if (preflight.hasConflicts && entry.backup) {
                    val backupOk = SendPreflight.backupRemoteFiles(
                        preflight.conflictFiles, remoteMachine, route, requireTrustedHost = entry.mode == TransferMode.MOVE
                    )
                    if (!backupOk) {
                        echo("  ${entry.id}: remote backup failed — refusing to overwrite without backup")
                        failWithBackoff(entry, "Remote backup failed — refusing to overwrite without backup")
                        return SingleResult.FAILED
                    }
                }

                if (directoryMove == null && preflight.identicalFiles.isNotEmpty() &&
                    preflight.newFiles.isEmpty() && preflight.conflictFiles.isEmpty()
                ) {
                    val metadataOnly = preflight.identicalFiles.filter { manifest ->
                        manifest.localChecksum == null || manifest.remoteChecksum == null ||
                            manifest.localChecksum != manifest.remoteChecksum ||
                            manifest.localSize != manifest.remoteSize
                    }
                    var authoritativeComparison = metadataOnly.isEmpty()
                    // Already at destination — for MOVE, verify full integrity then delete source
                    if (entry.mode == TransferMode.MOVE) {
                        // ── SOURCE GUARD: verify source unchanged since guard acquisition ──
                        // This covers the race where source changes between preflight and deletion.
                        val sourceCheck = guard.verifySourceUnchanged()
                        if (!sourceCheck.passed) {
                            echo("  ${entry.id}: source changed since guard: ${sourceCheck.detail} — source kept")
                            failWithBackoff(entry, "[SG_VERIFY] Source changed: ${sourceCheck.detail}")
                            return SingleResult.FAILED
                        }

                        // For SQLite MOVE: verify still quiescent
                        if (SourceGuard.isSqlite(entry.sourcePath)) {
                            val quiescentCheck = guard.verifySqliteMoveQuiescent()
                            if (!quiescentCheck.passed) {
                                echo("  ${entry.id}: SQLite modified: ${quiescentCheck.detail} — source kept")
                                failWithBackoff(entry, "[SG_VERIFY] SQLite modified: ${quiescentCheck.detail}")
                                return SingleResult.FAILED
                            }
                        }

                        val totalFiles = preflight.identicalFiles.size

                        // A remote manifest may still match after the destination bytes change.
                        val verified = PostTransferVerifier.verifySingleFile(
                            srcFile, entry.destinationPath, remoteMachine, route, guard.fingerprint
                        )
                        if (!verified) {
                            val reason = "Destination byte verification failed — source kept"
                            echo("  ${entry.id}: $reason")
                            failWithBackoff(entry, reason)
                            return SingleResult.FAILED
                        }
                        val cleanup = MoveCleanupJournal(queue.receiptDatabasePath).removeAndReconcile(
                            guard, localMachine.name.takeUnless { entry.noCatalog }, remoteMachine.name, entry.destinationPath, entry.id
                        ) {
                            PostTransferVerifier.verifySingleFile(
                                srcFile, entry.destinationPath, remoteMachine, route, guard.fingerprint
                            )
                        }
                        cleanup.registry?.takeUnless { it.passed }?.let { echo("  ${entry.id}: registry pending: ${it.detail}") }
                        if (!cleanup.removal.passed) {
                            echo("  ${entry.id}: ${cleanup.removal.detail}")
                            failWithBackoff(entry, "[SG_VERIFY] ${cleanup.removal.detail}")
                            return SingleResult.FAILED
                        }
                        authoritativeComparison = true

                        echo("  ${entry.id}: $totalFiles file(s) verified (size + SHA-256) at destination")
                        echo("  ${entry.id}: deleted local ${srcFile.name}")
                    } else {
                        echo("  ${entry.id}: already present at destination — skipping")
                        // Backfill manifests on already-identical directory copies
                        if (srcFile.isDirectory) {
                            val remoteDirPath = ManifestWriter.resolveRemoteDirPath(srcFile, entry.destinationPath)
                            ManifestWriter.writeManifestsAfterTransfer(
                                sourceDir = srcFile,
                                remoteDirPath = remoteDirPath,
                                machine = remoteMachine,
                                route = route,
                                writeLocal = true,
                                echo = echo
                            )
                        }
                    }
                    // Only matching checksums or an authoritative hash comparison can enter
                    // verification. A metadata-only COPY remains a legacy success, while its
                    // receipt is explicitly deferred until authoritative verification exists.
                    if (authoritativeComparison) {
                        observeReceipt(receiptAdmitted, entry, TransferReceiptState.VERIFYING_BYTES, processExitCode = 0)
                        observeReceipt(receiptAdmitted, entry, alreadyPresentReceiptState(true), processExitCode = 0)
                    } else {
                        observeReceipt(receiptAdmitted, entry, alreadyPresentReceiptState(false), failureCode = "AUTHORITATIVE_VERIFICATION_REQUIRED")
                    }
                    queue.update(entry.id) {
                        it.copy(status = TransferStatus.COMPLETED, completedAt = Instant.now().toString(), error = null)
                    }
                    return SingleResult.COMPLETED
                }
            }
        }

        // ── TRANSFER ──
        queue.update(entry.id) { it.copy(status = TransferStatus.RUNNING, startedAt = Instant.now().toString()) }

        val startTime = Instant.now()
        val progressFile = Paths.get(System.getProperty("user.home"), ".choam", "queue-progress-${entry.id}.json")
        Files.createDirectories(progressFile.parent)

        // Pre-compute aggregate stats for directory transfers.
        // Subtract identical files (already at destination) — rsync skips them,
        // so including them in the denominator would make progress misleadingly low.
        val isDir = srcFile.isDirectory
        // preflightOutcome is always Resolved here — UnsafeAbort and FallThrough return early above
        val resolvedPreflight = (preflightOutcome as PreflightOutcome.Resolved).result
        val identicalCount = resolvedPreflight.identicalFiles.size
        val identicalBytes = resolvedPreflight.identicalFiles.sumOf { it.localSize ?: 0L }

        val dirTotalFiles: Int
        val dirTotalBytes: Long
        if (directoryMove != null) {
            val identicalPaths = resolvedPreflight.identicalFiles.map { it.localPath }.toSet()
            val pendingFiles = directoryMove.files.filterKeys { srcFile.resolve(it).absolutePath !in identicalPaths }
            dirTotalFiles = pendingFiles.size.coerceAtLeast(1)
            dirTotalBytes = pendingFiles.values.sumOf { it.size }
        } else if (isDir) {
            var count = 0
            var bytes = 0L
            srcFile.walkTopDown().filter { it.isFile && it.name != MANIFEST_FILENAME }.forEach {
                count++
                bytes += it.length()
            }
            dirTotalFiles = (count - identicalCount).coerceAtLeast(1)
            dirTotalBytes = (bytes - identicalBytes).coerceAtLeast(0)
        } else {
            dirTotalFiles = 1
            dirTotalBytes = srcFile.length()
        }

        // Aggregate progress tracker for directory transfers
        var lastFileName = ""
        var filesCompleted = 0
        var completedBytes = 0L      // sum of sizes of fully transferred files
        var lastFileSize = 0L        // estimated size of the file currently in progress
        var lastBytesTransferred = 0L // for detecting file transitions when filename parsing fails
        var lastStatusSnapshotAt = 0L

        val result = rsyncEngine.transfer(
            sourcePath = entry.sourcePath,
            targetPath = if (directoryMove != null) {
                "${ManifestWriter.resolveRemoteDirPath(srcFile, entry.destinationPath).trimEnd('/')}/"
            } else entry.destinationPath,
            targetMachine = remoteMachine,
            route = route,
            bandwidthLimitKBps = effectiveBwLimit,
            // Exclude the manifest AND volatile junk (.DS_Store, *.tmp, *.part) so the transfer
            // matches the tree/preflight accounting — otherwise a transferred .DS_Store diverges
            // per-directory and manufactures a phantom CONFLICT on the next re-move.
            // alwaysExcludedRsyncPatterns() already includes the manifest name.
            excludePatterns = alwaysExcludedRsyncPatterns(),
            // Directory MOVE resolves its destination before passing the exact
            // relative file list to rsync.
            appendSourceSlash = directoryMove != null,
            manifestPaths = directoryMove?.files?.keys,
            requireTrustedHost = entry.mode == TransferMode.MOVE
        ) { progress ->
            // Detect file transitions via two signals:
            // 1. fileName changed (primary — works for most files)
            // 2. bytesTransferred dropped significantly (fallback — catches filenames
            //    containing '%' that the rsync parser misses as filename lines)
            val fileChanged = progress.fileName.isNotEmpty() && progress.fileName != lastFileName
            val bytesReset = lastBytesTransferred > 0 && progress.bytesTransferred < lastBytesTransferred / 2

            if (fileChanged || bytesReset) {
                if (lastFileName.isNotEmpty() || bytesReset) {
                    filesCompleted++
                    completedBytes += lastFileSize
                }
                lastFileName = progress.fileName
                lastFileSize = progress.totalBytes
            }
            lastBytesTransferred = progress.bytesTransferred

            // Update estimated size of current file from rsync's own calculation
            if (progress.totalBytes > 0) {
                lastFileSize = progress.totalBytes
            }

            val overallBytes = completedBytes + progress.bytesTransferred

            // Write progress sidecar for web dashboard
            try {
                val escapedName = progress.fileName.replace("\"", "\\\"")
                val json = buildString {
                    append("{")
                    append("\"bytesTransferred\":${progress.bytesTransferred},")
                    append("\"totalBytes\":${progress.totalBytes},")
                    append("\"speedBytesPerSec\":${progress.speedBytesPerSec},")
                    append("\"fileName\":\"$escapedName\",")
                    append("\"filesCompleted\":$filesCompleted,")
                    append("\"totalFiles\":$dirTotalFiles,")
                    append("\"overallBytesTransferred\":$overallBytes,")
                    append("\"overallTotalBytes\":$dirTotalBytes")
                    append("}")
                }
                Files.writeString(progressFile, json)
                val now = System.currentTimeMillis()
                if (now - lastStatusSnapshotAt >= 1_000) {
                    writeQueueStatusSnapshot(queue.loadAll())
                    lastStatusSnapshotAt = now
                }
            } catch (_: Exception) { }
        }

        try { Files.deleteIfExists(progressFile) } catch (_: Exception) { }

        return when (result) {
            is TransferResult.Success -> {
                val bytes = result.bytesTransferred.coerceAtLeast(srcFile.length())

                // A zero rsync exit only begins local verification. It is never destination
                // evidence, a destination commit, or a completed delivery assertion.
                observeReceipt(receiptAdmitted, entry, TransferReceiptState.VERIFYING_BYTES, processExitCode = 0)
                observeReceipt(receiptAdmitted, entry, TransferReceiptState.VERIFYING_FILES, processExitCode = 0)

                // ── SOURCE GUARD: post-transfer verification ──
                val sourceCheck = guard.verifySourceUnchanged()
                if (!sourceCheck.passed) {
                    echo("  ${entry.id}: source changed during transfer: ${sourceCheck.detail}")
                    failWithBackoff(
                        entry,
                        "[SG_VERIFY] Source changed during transfer: ${sourceCheck.detail}",
                        bytes
                    )
                    return SingleResult.FAILED
                }

                // Track whether MOVE verification succeeded (COPY always succeeds here)
                var moveVerificationFailed = false
                var moveVerificationError: String? = null

                if (directoryMove != null) {
                    val cleanup = cleanupDirectoryMove(entry, srcFile, directoryMove, localMachine, remoteMachine, route)
                    if (!cleanup.passed) {
                        failWithBackoff(entry, cleanup.detail, bytes)
                        return SingleResult.FAILED
                    }
                    echo("  ${entry.id}: moved ${directoryMove.files.size} verified files; source directories retained")
                } else if (entry.mode == TransferMode.MOVE) {
                    // For SQLite MOVE: verify still quiescent (WAL/SHM/lsof)
                    if (SourceGuard.isSqlite(entry.sourcePath)) {
                        val quiescentCheck = guard.verifySqliteMoveQuiescent()
                        if (!quiescentCheck.passed) {
                            echo("  ${entry.id}: SQLite modified during transfer: ${quiescentCheck.detail} — source kept")
                            failWithBackoff(
                                entry,
                                "[SG_VERIFY] SQLite modified: ${quiescentCheck.detail}",
                                bytes
                            )
                            return SingleResult.FAILED
                        }
                    }

                    val verified = PostTransferVerifier.verifySingleFile(
                        srcFile, entry.destinationPath, remoteMachine, route, guard.fingerprint
                    )
                    if (verified) {
                        val cleanup = MoveCleanupJournal(queue.receiptDatabasePath).removeAndReconcile(
                            guard, localMachine.name.takeUnless { entry.noCatalog }, remoteMachine.name, entry.destinationPath, entry.id
                        ) {
                            PostTransferVerifier.verifySingleFile(
                                srcFile, entry.destinationPath, remoteMachine, route, guard.fingerprint
                            )
                        }
                        cleanup.registry?.takeUnless { it.passed }?.let { echo("  ${entry.id}: registry pending: ${it.detail}") }
                        if (!cleanup.removal.passed) {
                            echo("  ${entry.id}: ${cleanup.removal.detail}")
                            failWithBackoff(entry, "[SG_VERIFY] ${cleanup.removal.detail}", bytes)
                            return SingleResult.FAILED
                        }
                        echo("  ${entry.id}: moved ${srcFile.name} (SHA-256 verified, source guarded)")
                    } else {
                        echo("  ${entry.id}: transferred but verification failed — source kept")
                        moveVerificationFailed = true
                        moveVerificationError = "Move verification failed: SHA-256 mismatch or unavailable for ${srcFile.name}"
                    }
                } else {
                    echo("  ${entry.id}: sent ${srcFile.name}")
                    // COPY: write manifests on both sides for directory transfers
                    if (srcFile.isDirectory) {
                        val remoteDirPath = ManifestWriter.resolveRemoteDirPath(srcFile, entry.destinationPath)
                        ManifestWriter.writeManifestsAfterTransfer(
                            sourceDir = srcFile,
                            remoteDirPath = remoteDirPath,
                            machine = remoteMachine,
                            route = route,
                            writeLocal = true,
                            echo = echo
                        )
                    }
                }

                if (moveVerificationFailed) {
                    // Transfer succeeded but MOVE verification failed — mark FAILED, not COMPLETED.
                    // Bounded retry + backoff so a deterministic verify failure can't spin forever.
                    failWithBackoff(entry,
                        moveVerificationError ?: "Move verification failed", bytes)
                    historyStore.record(SyncSession(
                        sourceMachine = localMachine.name,
                        targetMachine = remoteMachine.name,
                        repositories = listOf("send:${srcFile.name}"),
                        startTime = startTime,
                        endTime = Instant.now(),
                        status = SyncStatus.FAILED,
                        statistics = SyncStatistics(filesTransferred = 1, bytesTransferred = bytes, errors = 1)
                    ))
                    SingleResult.FAILED
                } else {
                    queue.update(entry.id) {
                        it.copy(
                            status = TransferStatus.COMPLETED,
                            completedAt = Instant.now().toString(),
                            bytesTransferred = bytes,
                            error = null
                        )
                    }

                    historyStore.record(SyncSession(
                        sourceMachine = localMachine.name,
                        targetMachine = remoteMachine.name,
                        repositories = listOf("send:${srcFile.name}"),
                        startTime = startTime,
                        endTime = Instant.now(),
                        status = SyncStatus.COMPLETED,
                        statistics = SyncStatistics(filesTransferred = 1, bytesTransferred = bytes)
                    ))

                    SingleResult.COMPLETED
                }
            }
            is TransferResult.Failure -> {
                // Transient failures don't count against retry limit
                val isTransient = result.errorClass == RsyncErrorClass.TRANSIENT
                val newRetryCount = if (isTransient) entry.retryCount else entry.retryCount + 1
                val exhausted = newRetryCount > TransferQueueEntry.MAX_RETRIES
                val nextRetry = if (exhausted) null else TransferQueueEntry.nextBackoff(
                    if (isTransient) entry.retryCount else newRetryCount
                )

                val suffix = buildString {
                    if (isTransient) append(" [connectivity — retry preserved]")
                    if (exhausted) append(" [max retries exhausted]")
                }

                echo("  ${entry.id}: ${result.message}$suffix")

                observeReceipt(receiptAdmitted, entry, TransferReceiptState.FAILED, failureCode = "TRANSFER_FAILED")

                queue.update(entry.id) {
                    it.copy(
                        status = TransferStatus.FAILED,
                        error = result.message + suffix,
                        retryCount = newRetryCount,
                        nextRetryAt = nextRetry?.toString()
                    )
                }

                SingleResult.FAILED
            }
        }.also {
            // Cleanup progress file after transfer completes (success or failure)
            try { Files.deleteIfExists(progressFile) } catch (_: Exception) {}
        }
    }

}
