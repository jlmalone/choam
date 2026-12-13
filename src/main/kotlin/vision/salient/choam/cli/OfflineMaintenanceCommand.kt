package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.system.measureTimeMillis

@Serializable
private data class MaintenanceConfiguration(
    val format: Int,
    val sietchExecutable: String,
    val indexPath: String,
    val sshConfigPath: String,
    val enrollmentPaths: List<String>,
    val peers: List<PeerCatalog>,
    val scanSeconds: Long = 60,
    val maxEntries: Long = 10_000,
    val maxHashBytes: Long = 1_610_612_736,
    val totalSeconds: Long = 110,
    val publishSeconds: Long = 8,
    val continuationScanSeconds: Long? = null,
    val activationRetrySeconds: Long? = null,
    val extendedContinuationSeconds: Long? = null,
)

@Serializable
private data class PeerCatalog(val host: String, val origin: String, val root: String)

private const val SCAN_EXIT_ALLOWANCE_SECONDS = 12L
private const val PEER_PULL_SECONDS = 34L
private const val PEER_EXIT_ALLOWANCE_SECONDS = 2L
private const val SIETCH_TIME_DEFERRED_STATUS = 79

internal class OfflineMaintenanceCommand : CliktCommand(name = "maintain", help = "Run one bounded offline catalog maintenance cycle") {
    private val configPath by argument("configuration-file")
    private val completionReceipt by option(
        "--completion-receipt", help = "On success, reserve stdout for the Infrastructure Agent run receipt."
    ).flag()

    @Serializable
    private data class Completion(val schema: Int, val runID: String, val workFinished: Boolean)
    private data class CycleResult(val failure: CliktError?, val remoteCompletionConfirmed: Boolean)

    override fun run() {
        val runId = if (completionReceipt) {
            val raw = System.getenv("SERVER_MONITOR_JOB_RUN_ID")
            raw?.let { value ->
                runCatching { UUID.fromString(value).toString() }.getOrNull()
                    ?.takeIf { it.equals(value, ignoreCase = true) }
            }
                ?: throw CliktError("--completion-receipt requires a valid Infrastructure Agent run ID")
        } else null
        val file = Path.of(configPath).toRealPath()
        val config = Files.newInputStream(file).use {
            val bytes = it.readNBytes(16_385)
            require(bytes.size <= 16_384) { "Maintenance configuration is too large" }
            Json.decodeFromString<MaintenanceConfiguration>(bytes.decodeToString(throwOnInvalidSequence = true))
        }
        validate(config)
        val index = Path.of(config.indexPath)
        val lockPath = index.parent.resolve("maintenance.lock")
        val result = FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
            val lock = channel.tryLock() ?: throw CliktError("Catalog maintenance is already active")
            lock.use { maintain(config, index.resolveSibling("${index.fileName}.maintenance-cursor")) }
        }
        if (runId != null && result.remoteCompletionConfirmed) {
            echo(Json.encodeToString(Completion.serializer(), Completion(1, runId, true)))
        }
        result.failure?.let { throw it }
    }

    private fun validate(config: MaintenanceConfiguration) {
        require(config.format == 1 && config.enrollmentPaths.size in 1..4 && config.peers.size in 1..4)
        require(config.enrollmentPaths.distinct().size == config.enrollmentPaths.size && config.peers.distinct().size == config.peers.size)
        val paths = config.enrollmentPaths + listOf(config.sietchExecutable, config.indexPath, config.sshConfigPath)
        require(paths.all { Path.of(it).isAbsolute }) { "Maintenance paths must be absolute" }
        require(config.scanSeconds in 1..120 && config.maxEntries in 1..20_000 &&
            config.maxHashBytes in 0..2_147_483_648L && config.totalSeconds in 1..300 &&
            config.publishSeconds in 1..120 && config.publishSeconds < config.totalSeconds)
        config.continuationScanSeconds?.let {
            require(it in config.scanSeconds..(config.totalSeconds - config.publishSeconds - SCAN_EXIT_ALLOWANCE_SECONDS)) {
                "Continuation scan time must fit before the publication and process-exit budgets"
            }
        }
        config.activationRetrySeconds?.let {
            require(it in PEER_PULL_SECONDS..config.totalSeconds) {
                "Prepared catalog activation time must fit the maintenance cycle"
            }
        }
        config.extendedContinuationSeconds?.let { extended ->
            val regular = requireNotNull(config.continuationScanSeconds) {
                "An extended continuation requires continuationScanSeconds"
            }
            require(extended in (regular + 1)..3_600) {
                "An extended continuation must exceed continuationScanSeconds and be at most 3600 seconds"
            }
        }
    }

    private fun maintain(config: MaintenanceConfiguration, cursorPath: Path): CycleResult {
        val started = System.nanoTime()
        val choam = listOf(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("java.class.path"), "vision.salient.choam.MainKt", "offline-catalog",
        )
        val localCount = config.enrollmentPaths.size
        val total = localCount + config.peers.size
        val start = reserveNextStart(cursorPath, total)
        val continuationPath = cursorPath.resolveSibling("${cursorPath.fileName}.continuations")
        val extendedPath = cursorPath.resolveSibling("${cursorPath.fileName}.extended-continuations")
        val publicationPath = cursorPath.resolveSibling("${cursorPath.fileName}.pending-publications")
        var pendingPublications = readEnrollments(publicationPath).intersect(config.enrollmentPaths.toSet())
        var continuations = if (config.continuationScanSeconds == null) emptySet() else {
            val saved = readEnrollments(continuationPath).intersect(config.enrollmentPaths.toSet())
            // A pending publication proves the scan finished even if writing
            // its completion was interrupted before clearing the continuation.
            (saved - pendingPublications).also { active ->
                if (active != saved) writeMaintenanceState(continuationPath, Json.encodeToString(active))
            }
        }
        var extendedCandidates = if (config.extendedContinuationSeconds == null) {
            Files.deleteIfExists(extendedPath)
            emptySet()
        } else {
            val saved = readEnrollments(extendedPath)
            saved.intersect(continuations).also { active ->
                if (active != saved) writeMaintenanceState(extendedPath, Json.encodeToString(active))
            }
        }
        val extended = config.extendedContinuationSeconds?.takeIf {
            config.enrollmentPaths.getOrNull(start)?.let { it in extendedCandidates } == true
        }
        // Extended windows are for one local root. They do not increase the peer budget.
        val cycleItems = if (extended == null) total else 1
        val cycleSeconds = if (extended == null) config.totalSeconds
            else extended + config.publishSeconds + SCAN_EXIT_ALLOWANCE_SECONDS + 2
        val deadline = started + TimeUnit.SECONDS.toNanos(cycleSeconds)
        var failures = 0
        var deferredItems = total - cycleItems
        var permissionRequired = false
        var remoteCompletionConfirmed = true
        for (offset in 0 until cycleItems) {
            val position = (start + offset) % total
            if (deadline - System.nanoTime() <= 0) {
                echo("${cycleItems - offset} maintenance items deferred to a later cycle", err = true)
                deferredItems += cycleItems - offset
                break
            }
            val status = if (position < localCount) {
                val enrollment = config.enrollmentPaths[position]
                val continuing = config.continuationScanSeconds != null && enrollment in continuations
                val scanStatus = if (enrollment in pendingPublications) 0 else {
                    if (extended != null) {
                        // Consume this attempt before launch, including when the worker is interrupted.
                        val updated = extendedCandidates - enrollment
                        writeMaintenanceState(extendedPath, Json.encodeToString(updated))
                        extendedCandidates = updated
                    }
                    scanRoot(config, position, deadline, continuing, firstInCycle = offset == 0, extendedSeconds = extended) { finished, ordinaryContinuationTimedOut ->
                        // Record the successful scan before clearing its continuation.
                        if (finished == 0) {
                            val updated = pendingPublications + enrollment
                            writeMaintenanceState(publicationPath, Json.encodeToString(updated))
                            pendingPublications = updated
                        }
                        if (config.continuationScanSeconds != null) {
                            val updated = when (finished) {
                                CATALOG_DEFERRED_STATUS -> continuations + enrollment
                                0 -> continuations - enrollment
                                else -> continuations
                            }
                            if (updated != continuations) {
                                writeMaintenanceState(continuationPath, Json.encodeToString(updated))
                                continuations = updated
                            }
                        }
                        if (config.extendedContinuationSeconds != null) {
                            val updated = when {
                                finished == 0 -> extendedCandidates - enrollment
                                finished == CATALOG_DEFERRED_STATUS && ordinaryContinuationTimedOut -> extendedCandidates + enrollment
                                finished == CATALOG_DEFERRED_STATUS -> extendedCandidates - enrollment
                                else -> extendedCandidates
                            }
                            if (updated != extendedCandidates) {
                                writeMaintenanceState(extendedPath, Json.encodeToString(updated))
                                extendedCandidates = updated
                            }
                        }
                    }
                }
                if (scanStatus == 77) permissionRequired = true
                if (scanStatus != 0) scanStatus else {
                    val published = stage(
                        "publish ${position + 1}", choam + listOf(
                            "publish", "--max-seconds", maxOf(1, config.publishSeconds - 1).toString(), enrollment, config.indexPath,
                        ),
                        config.publishSeconds, deadline,
                    )
                    if (published == 77) permissionRequired = true
                    if (published != null && published != CATALOG_DEFERRED_STATUS && published != 77) {
                        val updated = pendingPublications - enrollment
                        writeMaintenanceState(publicationPath, Json.encodeToString(updated))
                        pendingPublications = updated
                    }
                    published
                }
            } else {
                val peerPosition = position - localCount
                val peer = config.peers[peerPosition]
                val preparedOnly = config.activationRetrySeconds != null &&
                    hasPreparedCatalogActivation(Path.of(config.indexPath), peer.root)
                val pullLimit = if (preparedOnly) requireNotNull(config.activationRetrySeconds) else PEER_PULL_SECONDS
                val pullSeconds = minOf(pullLimit, TimeUnit.NANOSECONDS.toSeconds(deadline - System.nanoTime()))
                val waitForRotation = preparedOnly && offset != 0 && pullSeconds < pullLimit
                if (pullSeconds <= PEER_EXIT_ALLOWANCE_SECONDS || waitForRotation) CATALOG_DEFERRED_STATUS else {
                    val localMode = if (preparedOnly) listOf("--prepared-only", "--recheck-peer-next-cycle") else emptyList()
                    val pull = choam + listOf(
                        "pull", "--ssh-config", config.sshConfigPath,
                        "--max-seconds", (pullSeconds - PEER_EXIT_ALLOWANCE_SECONDS).toString(),
                    ) + localMode + listOf(peer.host, peer.origin, peer.root, config.indexPath)
                    stage("pull ${peerPosition + 1}", pull, pullSeconds, deadline).also {
                        if (!preparedOnly && it != 0 && it != CATALOG_DEFERRED_STATUS) remoteCompletionConfirmed = false
                    }
                }
            }
            if (status == CATALOG_DEFERRED_STATUS) {
                deferredItems++
            } else if (status != 0) failures++
            if (completionReceipt && !remoteCompletionConfirmed) {
                val deferred = total - offset - 1
                if (deferred > 0) echo("$deferred maintenance items deferred after an unsuccessful peer pull", err = true)
                break
            }
        }
        val failure = when {
            permissionRequired -> CliktError("$failures maintenance stages did not complete. Restore the scheduled worker's volume, state and index access.",
                statusCode = 77)
            failures != 0 -> CliktError("$failures maintenance stages did not complete")
            deferredItems != 0 -> CliktError(
                "$deferredItems catalog maintenance items will continue in a later cycle",
                statusCode = CATALOG_DEFERRED_STATUS,
            )
            else -> null
        }
        return CycleResult(failure, remoteCompletionConfirmed)
    }

    private fun reserveNextStart(path: Path, count: Int): Int {
        val current = if (Files.notExists(path, NOFOLLOW_LINKS)) 0 else {
            Files.newInputStream(path, NOFOLLOW_LINKS).use {
                it.readNBytes(16).decodeToString().trim().toIntOrNull()
            }?.takeIf { it in 0 until count } ?: 0
        }
        writeMaintenanceState(path, ((current + 1) % count).toString())
        return current
    }

    private fun readEnrollments(path: Path): Set<String> {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return emptySet()
        return Files.newInputStream(path, NOFOLLOW_LINKS).use {
            val bytes = it.readNBytes(16_385)
            require(bytes.size <= 16_384) { "Maintenance state is too large" }
            Json.decodeFromString<Set<String>>(bytes.decodeToString(throwOnInvalidSequence = true))
        }
    }

    private fun writeMaintenanceState(path: Path, contents: String) {
        val stage = Files.createTempFile(path.parent, "maintenance-state-", ".tmp")
        try {
            Files.writeString(stage, contents)
            FileChannel.open(stage, WRITE).use { it.force(true) }
            Files.move(stage, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(stage)
        }
    }

    private fun scanRoot(
        config: MaintenanceConfiguration, position: Int, deadline: Long,
        continuing: Boolean, firstInCycle: Boolean, extendedSeconds: Long?, scanFinished: (Int, Boolean) -> Unit,
    ): Int? {
        val enrollment = config.enrollmentPaths[position]
        val scanDeadline = deadline - TimeUnit.SECONDS.toNanos(config.publishSeconds)
        val scanAllowance = TimeUnit.NANOSECONDS.toSeconds(scanDeadline - System.nanoTime())
        if (scanAllowance <= SCAN_EXIT_ALLOWANCE_SECONDS) {
            echo("scan ${position + 1} deferred to preserve the publication budget", err = true)
            return CATALOG_DEFERRED_STATUS
        }
        val scanLimit = extendedSeconds ?: if (continuing) requireNotNull(config.continuationScanSeconds) else config.scanSeconds
        val scanSeconds = minOf(scanLimit, scanAllowance - SCAN_EXIT_ALLOWANCE_SECONDS)
        if (continuing && !firstInCycle && scanSeconds < scanLimit) {
            // The cursor already rotates across all roots and peers. Preserve the
            // continuation until it can start with a fresh maintenance window.
            echo("scan ${position + 1} deferred until its continuation window fits", err = true)
            return CATALOG_DEFERRED_STATUS
        }
        val scan = listOf(
            config.sietchExecutable, "observe", "--max-seconds", scanSeconds.toString(),
            "--max-entries", config.maxEntries.toString(), "--max-hash-bytes", config.maxHashBytes.toString(),
            enrollment,
        )
        val ordinaryContinuation = continuing && extendedSeconds == null
        val status = stage("scan ${position + 1}", scan, scanSeconds + SCAN_EXIT_ALLOWANCE_SECONDS, scanDeadline,
            classifyScanDeferrals = config.extendedContinuationSeconds != null,
            onStoppedTimeout = { scanFinished(CATALOG_DEFERRED_STATUS, ordinaryContinuation) },
            onExit = { exit ->
                val timeLimited = exit == SIETCH_TIME_DEFERRED_STATUS
                scanFinished(if (timeLimited) CATALOG_DEFERRED_STATUS else exit, ordinaryContinuation && timeLimited)
            })
        return if (status == SIETCH_TIME_DEFERRED_STATUS) CATALOG_DEFERRED_STATUS else status
    }

    private fun stage(
        label: String, command: List<String>, seconds: Long, deadline: Long,
        classifyScanDeferrals: Boolean = false,
        onStoppedTimeout: () -> Unit = {}, onExit: (Int) -> Unit = {},
    ): Int? {
        var status: Int? = null
        val elapsed = measureTimeMillis {
            val start = System.nanoTime()
            val stageDeadline = minOf(start + TimeUnit.SECONDS.toNanos(seconds), deadline - TimeUnit.SECONDS.toNanos(1))
            if (stageDeadline <= start) {
                echo("$label deferred before launch to preserve the maintenance deadline", err = true)
                return CATALOG_DEFERRED_STATUS
            }
            runCatching {
                val builder = ProcessBuilder(listOf("/usr/bin/nice", "-n", "19") + command).inheritIO()
                if (classifyScanDeferrals) builder.environment()["SIETCH_CLASSIFY_DEFERRALS"] = "1"
                if (completionReceipt) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
                val process = builder.start()
                try {
                    val remaining = (stageDeadline - System.nanoTime()).coerceAtLeast(0)
                    if (!process.waitFor(remaining, TimeUnit.NANOSECONDS)) {
                        val stopped = stopStage(process, deadline)
                        val ownership = if (stopped) "Known local processes exited." else "Local process exit could not be confirmed."
                        val timeout = CliktError("$label timed out. $ownership Remaining maintenance stages were deferred.")
                        if (stopped) {
                            try {
                                onStoppedTimeout()
                            } catch (failure: Exception) {
                                timeout.addSuppressed(failure)
                            }
                        }
                        throw timeout
                    }
                    status = process.exitValue()
                } catch (failure: InterruptedException) {
                    stopStage(process, deadline)
                    throw failure
                }
            }.onFailure {
                if (it is CliktError) throw it
                if (it is InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw CliktError("$label was interrupted. Remaining maintenance stages were deferred.")
                }
                echo("$label could not complete: ${it.javaClass.simpleName}", err = true)
            }
        }
        status?.let(onExit)
        echo("$label elapsedMs=$elapsed exit=${status ?: "timeout-or-launch-failure"}", err = true)
        return status
    }

    private fun stopStage(process: Process, deadline: Long): Boolean {
        val descendants = process.descendants().use { children -> children.toList() }
        process.destroyForcibly()
        descendants.forEach { it.destroyForcibly() }
        val stopDeadline = minOf(deadline, System.nanoTime() + TimeUnit.SECONDS.toNanos(1))
        while (process.isAlive || descendants.any(ProcessHandle::isAlive)) {
            val remaining = stopDeadline - System.nanoTime()
            if (remaining <= 0 || Thread.currentThread().isInterrupted) return false
            LockSupport.parkNanos(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(20)))
        }
        return true
    }
}
