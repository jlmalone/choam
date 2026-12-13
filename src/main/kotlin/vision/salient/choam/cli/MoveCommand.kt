package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import mu.KotlinLogging
import vision.salient.choam.config.MachineProfile
import vision.salient.choam.dag.ConfigResolver
import vision.salient.choam.lowPriority
import vision.salient.choam.network.NetworkDetector
import vision.salient.choam.niceRemote
import vision.salient.choam.sync.RsyncTransferEngine
import vision.salient.choam.network.TransferResult
import vision.salient.choam.sync.ProcessingMode
import vision.salient.choam.sync.QueueProcessor
import vision.salient.choam.sync.QueueRunLock
import vision.salient.choam.sync.TransferMode
import vision.salient.choam.sync.TransferQueueEntry
import vision.salient.choam.sync.TransferQueueStore
import vision.salient.choam.sync.alwaysExcludedRsyncPatterns
import vision.salient.choam.sync.DirectoryMoveExclusions
import vision.salient.choam.sync.moveHostsOverlap
import vision.salient.choam.sync.isMoveCleanupStagedPath
import vision.salient.choam.sync.MOVE_STAGED_SOURCE_REFUSAL
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager

private val logger = KotlinLogging.logger {}

/**
 * Result of a move operation — extracted for reporting.
 */
data class MoveResult(
    val repo: String,
    val fromMachine: String,
    val toMachine: String,
    val filesTransferred: Long,
    val filesVerified: Long,
    val filesFailed: Long,
    val failedPaths: List<String>,
    val sourceDeleted: Boolean,
    val registryUpdated: Boolean
) {
    val success: Boolean get() = filesFailed == 0L && sourceDeleted && registryUpdated
}

class MoveCommand : CliktCommand(
    name = "move",
    help = """
        Move a repository through the verified MOVE processor on its source machine.
        Live MOVE uses the configured repository directory on the target machine.
        Use --dry-run to preview either transfer direction.

    """.trimIndent()
) {
    private val repo by argument(help = "Repository name to move")
    private val from by option("--from", help = "Source machine name").required()
    private val to by option("--to", help = "Target machine name").required()
    private val dryRun by option("--dry-run", "-n", help = "Show what would be moved without transferring or deleting").flag()
    private val plan by option("--plan", help = "Check contents and estimate space from the source machine without moving files.").flag()
    private val planCatalog by option("--plan-catalog", help = "Private catalog and physical device mapping JSON for advisory copy evidence.")
    private val planDevices by option("--plan-devices", help = "Private repository device mapping JSON for bound copy evidence.")
    private val sourceExecution by option("--source-execution", hidden = true)

    override fun run() {
        val config = try {
            ConfigResolver.resolve()
        } catch (e: Exception) {
            throw CliktError("Could not load CHOAM configuration: ${e.message}")
        }

        // Resolve machines
        val sourceMachine = config.machines[from]
        if (sourceMachine == null) {
            throw CliktError("Source machine '$from' not found.")
        }
        val targetMachine = config.machines[to]
        if (targetMachine == null) {
            throw CliktError("Target machine '$to' not found.")
        }

        if (from == to || moveHostsOverlap(sourceMachine, targetMachine)) {
            throw CliktError("Source and target machines are the same.")
        }

        // Resolve repo paths on both machines
        val sourceRepoPath = sourceMachine.repositories[repo]
        if (sourceRepoPath == null) {
            throw CliktError("Repository '$repo' is not configured on source machine '$from'.")
        }
        val targetRepoPath = targetMachine.repositories[repo]
        if (targetRepoPath == null) {
            throw CliktError("Repository '$repo' is not configured on target machine '$to'.")
        }

        val repoConfig = config.repositories[repo]
        val excludePatterns = repoConfig?.excludePatterns ?: config.defaultSyncRules.excludePatterns
        if (dryRun && plan) throw CliktError("Choose either --dry-run or --plan.")
        if (planCatalog != null && !plan) throw CliktError("--plan-catalog requires --plan.")
        if (planDevices != null && !plan) throw CliktError("--plan-devices requires --plan.")
        if (sourceExecution != null && (dryRun || plan)) throw CliktError("Source execution requires live MOVE.")
        if (!dryRun) {
            val localMachine = TargetResolver(config).findLocalMachine()
            val customExclusions = excludePatterns.filterNot { it in alwaysExcludedRsyncPatterns() }
            try {
                DirectoryMoveExclusions(customExclusions)
            } catch (error: IllegalArgumentException) {
                throw CliktError(error.message ?: "Unsupported custom directory MOVE exclusion")
            }
            val source = Path.of(sourceRepoPath)
            val target = Path.of(targetRepoPath)
            if (!source.isAbsolute || !target.isAbsolute || source.parent == null || target.parent == null ||
                source != source.normalize() || target != target.normalize()
            ) {
                throw CliktError("Live repository MOVE requires normalized absolute repository paths.")
            }
            if (isMoveCleanupStagedPath(source)) throw CliktError(MOVE_STAGED_SOURCE_REFUSAL)
            if (plan) {
                if (localMachine != sourceMachine) throw CliktError("Run the repository plan on the configured source machine.")
                val binding = planDevices?.let {
                    MovePlanDeviceMap.read(Path.of(it))[repo] ?: throw CliktError("No device mapping for this repository.")
                }
                echo(RepositoryMovePlan.create(source, target, sourceMachine, targetMachine, customExclusions, planCatalog, binding))
                return
            }
            val binding = requestBinding(source, target, sourceMachine, targetMachine, excludePatterns)
            if (sourceExecution != null && (localMachine != sourceMachine || sourceExecution != binding)) {
                throw CliktError("Source execution host or repository configuration did not match the MOVE request.")
            }
            if (localMachine == targetMachine && sourceExecution == null) {
                executeOnSource(targetMachine, sourceMachine, binding)
                return
            }
            if (localMachine != sourceMachine || !Files.isDirectory(source, NOFOLLOW_LINKS)) {
                throw CliktError("Live repository MOVE requires a regular directory on the configured source machine.")
            }
            val lock = QueueRunLock()
            if (!lock.tryAcquire()) throw CliktError("Another queue processor is active. No MOVE was admitted.")
            lock.use {
                val queue = TransferQueueStore()
                val admitted = queue.add(
                    TransferQueueEntry(
                        sourcePath = source.toString(),
                        destinationMachine = to,
                        destinationPath = target.toString(),
                        mode = TransferMode.MOVE,
                        moveExclusions = customExclusions
                    )
                )
                echo("Repository MOVE queue entry: ${admitted.id}")
                val result = QueueProcessor(config, queue, ProcessingMode.INTERACTIVE, echo = ::echo)
                    .processAll(onlyEntryId = admitted.id)
                if (result.completed != 1) {
                    throw CliktError("Repository MOVE did not complete. Check queue entry ${admitted.id}.")
                }
                echo("Verified repository files moved.")
            }
            return
        }

        // Determine local machine
        val hostname = try {
            InetAddress.getLocalHost().hostName
        } catch (_: Exception) { "unknown" }
        val localMachineKey = config.machines.entries
            .find { it.value.hostname == hostname || it.value.hostname.startsWith(hostname) }
            ?.key

        val sourceIsLocal = from == localMachineKey
        val targetIsLocal = to == localMachineKey

        if (!sourceIsLocal && !targetIsLocal) {
            echo("Error: At least one of --from/--to must be the local machine ($localMachineKey).", err = true)
            echo("  Run the preview on one of the two machines.", err = true)
            return
        }

        // Check target reachability
        val remoteProfile = if (sourceIsLocal) targetMachine else sourceMachine
        val remoteIp = remoteProfile.tailscaleIp ?: remoteProfile.hostname

        echo("Move: $repo")
        echo("  From: $from ($sourceRepoPath)")
        echo("  To:   $to ($targetRepoPath)")
        echo("  Mode: DRY RUN")
        echo()

        echo("Checking reachability ($remoteIp)...")
        val reachable = try {
            InetAddress.getByName(remoteIp).isReachable(10000)
        } catch (_: Exception) { false }

        if (!reachable) {
            echo("\u001b[31mUnreachable\u001b[0m — cannot proceed.", err = true)
            return
        }
        echo("\u001b[32mReachable\u001b[0m")
        echo()

        // ============ PHASE 1: TRANSFER ============
        echo("Phase 1: Transfer ($from → $to)")

        val networkDetector = NetworkDetector()
        val route = networkDetector.detectBestRoute(sourceMachine, targetMachine)

        val rsyncEngine = RsyncTransferEngine()
        val transferResult = rsyncEngine.transfer(
            sourcePath = sourceRepoPath,
            targetPath = targetRepoPath.trimEnd('/') + "/",
            sourceMachine = if (!sourceIsLocal) sourceMachine else null,
            targetMachine = if (!targetIsLocal) targetMachine else null,
            route = route,
            excludePatterns = (alwaysExcludedRsyncPatterns() + excludePatterns).distinct(),
            dryRun = true,
            appendSourceSlash = true
        )

        when (transferResult) {
            is TransferResult.Failure -> {
                echo("\u001b[31mTransfer failed: ${transferResult.message}\u001b[0m", err = true)
                echo("Source files are untouched.", err = true)
                return
            }
            is TransferResult.Success -> {
                echo("\u001b[32mTransfer complete\u001b[0m")
            }
        }

        echo("Dry run complete. No files or registry locations were changed.")
    }

    private fun requestBinding(
        source: Path,
        target: Path,
        sourceMachine: MachineProfile,
        targetMachine: MachineProfile,
        exclusions: List<String>
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val identities = listOf(sourceMachine, targetMachine).flatMap {
            listOf(it.name, it.hostname, it.tailscaleIp.orEmpty(), it.sshUser.orEmpty(), it.sshPort.toString())
        }
        val fields = listOf("choam-source-move-v1", repo, from, to, source.toString(), target.toString())
        for (value in fields + identities + exclusions) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun executeOnSource(local: MachineProfile, source: MachineProfile, binding: String) {
        val route = NetworkDetector().detectBestRoute(local, source)
        val destination = source.sshUser?.let { "$it@${route.targetAddress}" } ?: route.targetAddress
        val remoteCommand = niceRemote(
            listOf("choam", "move", "--from", from, "--to", to, "--source-execution", binding, "--", repo)
                .joinToString(" ") { shellEscape(it) }
        )
        val command = lowPriority(listOf(
            "ssh", "-n", "-T", "-p", source.sshPort.toString(),
            "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes", "-o", "ClearAllForwardings=yes",
            "-o", "ConnectTimeout=10", "-o", "ServerAliveInterval=15", "-o", "ServerAliveCountMax=4",
            "--", destination, remoteCommand
        ))
        echo("Running guarded repository MOVE on $from. Check that machine's queue if the connection drops.")
        val process = try {
            ProcessBuilder(command).inheritIO().start()
        } catch (error: java.io.IOException) {
            throw CliktError("Could not start the source SSH command: ${error.message}")
        }
        val status = try {
            process.waitFor()
        } catch (_: InterruptedException) {
            process.destroy()
            Thread.currentThread().interrupt()
            throw CliktError("Source connection interrupted. Check the queue on $from before retrying.")
        }
        if (status != 0) {
            throw CliktError("Source MOVE exited with status $status. Check the source output and queue before retrying.")
        }
    }

    companion object {
        /**
         * Compute the target path by replacing the source path prefix with the target prefix.
         * Extracted for testability.
         *
         */
        fun buildTargetPath(sourcePath: String, sourcePrefix: String, targetPrefix: String): String {
            val normalizedSource = sourcePrefix.trimEnd('/')
            val normalizedTarget = targetPrefix.trimEnd('/')
            return if (sourcePath == normalizedSource || sourcePath.startsWith("$normalizedSource/")) {
                normalizedTarget + sourcePath.removePrefix(normalizedSource)
            } else {
                // Path doesn't match prefix — return as-is (shouldn't happen in normal usage)
                sourcePath
            }
        }

        /**
         * Update the unified registry after a move: change machine_name and rewrite file_path
         * prefix for all entries matching the source machine and repo path.
         * Extracted for testability.
         *
         * @return number of entries updated
         */
        @Deprecated("Legacy registry migration helper. Live MOVE uses verified per-file registry reconciliation.")
        fun updateRegistryAfterMove(
            unifiedDbPath: String,
            fromMachine: String,
            toMachine: String,
            fromPathPrefix: String,
            toPathPrefix: String
        ): Long {
            val normalizedFrom = fromPathPrefix.trimEnd('/')
            val normalizedTo = toPathPrefix.trimEnd('/')
            if (normalizedFrom.isEmpty() || normalizedTo.isEmpty() ||
                (fromMachine == toMachine && normalizedFrom == normalizedTo)
            ) return 0

            return try {
                val conn = DriverManager.getConnection("jdbc:sqlite:$unifiedDbPath")
                conn.autoCommit = false

                // Find all entries for the source machine under the repo path
                val selectStmt = conn.prepareStatement(
                    """
                    SELECT cid, machine_name, file_path, file_size, verified_at, registered_at
                    FROM content_locations WHERE machine_name = ? AND substr(file_path, 1, length(?)) = ?
                    """.trimIndent()
                )
                selectStmt.setString(1, fromMachine)
                selectStmt.setString(2, "$normalizedFrom/")
                selectStmt.setString(3, "$normalizedFrom/")
                val rs = selectStmt.executeQuery()

                val insertStmt = conn.prepareStatement("""
                    INSERT OR REPLACE INTO content_locations
                    (cid, machine_name, file_path, file_size, verified_at, registered_at, last_synced_at)
                    VALUES (?, ?, ?, ?, ?, ?, datetime('now'))
                """)

                val deleteStmt = conn.prepareStatement(
                    "DELETE FROM content_locations WHERE cid = ? AND machine_name = ? AND file_path = ?"
                )

                var count = 0L
                // Collect entries to avoid modifying while iterating
                data class Entry(val cid: String, val filePath: String, val fileSize: Long?, val verifiedAt: String?, val registeredAt: String)
                val entries = mutableListOf<Entry>()
                while (rs.next()) {
                    entries.add(Entry(
                        cid = rs.getString("cid"),
                        filePath = rs.getString("file_path"),
                        fileSize = rs.getLong("file_size").let { if (rs.wasNull()) null else it },
                        verifiedAt = rs.getString("verified_at"),
                        registeredAt = rs.getString("registered_at")
                    ))
                }
                rs.close()
                selectStmt.close()

                for (entry in entries) {
                    val newPath = buildTargetPath(entry.filePath, normalizedFrom, normalizedTo)

                    // Insert new entry for target machine
                    insertStmt.setString(1, entry.cid)
                    insertStmt.setString(2, toMachine)
                    insertStmt.setString(3, newPath)
                    if (entry.fileSize != null) insertStmt.setLong(4, entry.fileSize)
                    else insertStmt.setNull(4, java.sql.Types.INTEGER)
                    insertStmt.setString(5, entry.verifiedAt)
                    insertStmt.setString(6, entry.registeredAt)
                    insertStmt.executeUpdate()

                    // Delete old entry for source machine
                    deleteStmt.setString(1, entry.cid)
                    deleteStmt.setString(2, fromMachine)
                    deleteStmt.setString(3, entry.filePath)
                    deleteStmt.executeUpdate()

                    count++
                }

                conn.commit()
                conn.autoCommit = true
                insertStmt.close()
                deleteStmt.close()
                conn.close()
                count
            } catch (e: Exception) {
                logger.warn(e) { "Failed to update registry after move" }
                0
            }
        }

        /**
         * Shell-escape a path for safe use in SSH commands.
         */
        fun shellEscape(path: String): String {
            // Single-quote the entire path, escaping any embedded single quotes
            return "'" + path.replace("'", "'\\''") + "'"
        }
    }
}
