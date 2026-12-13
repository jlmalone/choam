package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import mu.KotlinLogging
import vision.salient.choam.dag.ConfigResolver
import vision.salient.choam.network.NetworkDetector
import vision.salient.choam.sync.RsyncTransferEngine
import vision.salient.choam.network.TransferResult
import vision.salient.choam.sync.ProcessingMode
import vision.salient.choam.sync.QueueProcessor
import vision.salient.choam.sync.QueueRunLock
import vision.salient.choam.sync.TransferMode
import vision.salient.choam.sync.TransferQueueEntry
import vision.salient.choam.sync.TransferQueueStore
import vision.salient.choam.sync.alwaysExcludedRsyncPatterns
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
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
        Move a repository from this machine through the verified MOVE processor.
        Live MOVE requires matching repository directory names on both machines.
        Use --dry-run to preview either transfer direction.

    """.trimIndent()
) {
    private val repo by argument(help = "Repository name to move")
    private val from by option("--from", help = "Source machine name").required()
    private val to by option("--to", help = "Target machine name").required()
    private val dryRun by option("--dry-run", "-n", help = "Show what would be moved without transferring or deleting").flag()

    override fun run() {
        val config = try {
            ConfigResolver.resolve()
        } catch (e: Exception) {
            echo("Error: ${e.message}", err = true)
            echo("Run 'choam init' first to create config.", err = true)
            return
        }

        // Resolve machines
        val sourceMachine = config.machines[from]
        if (sourceMachine == null) {
            echo("Error: Source machine '$from' not found. Available: ${config.machines.keys.joinToString(", ")}", err = true)
            return
        }
        val targetMachine = config.machines[to]
        if (targetMachine == null) {
            echo("Error: Target machine '$to' not found. Available: ${config.machines.keys.joinToString(", ")}", err = true)
            return
        }

        if (from == to) {
            echo("Error: Source and target machines are the same.", err = true)
            return
        }

        // Resolve repo paths on both machines
        val sourceRepoPath = sourceMachine.repositories[repo]
        if (sourceRepoPath == null) {
            echo("Error: Repository '$repo' not configured on source machine '$from'.", err = true)
            echo("  Configured repos on $from: ${sourceMachine.repositories.keys.joinToString(", ").ifEmpty { "(none)" }}", err = true)
            return
        }
        val targetRepoPath = targetMachine.repositories[repo]
        if (targetRepoPath == null) {
            echo("Error: Repository '$repo' not configured on target machine '$to'.", err = true)
            echo("  Configured repos on $to: ${targetMachine.repositories.keys.joinToString(", ").ifEmpty { "(none)" }}", err = true)
            return
        }

        val repoConfig = config.repositories[repo]
        val excludePatterns = repoConfig?.excludePatterns ?: config.defaultSyncRules.excludePatterns
        if (!dryRun) {
            val localMachine = TargetResolver(config).findLocalMachine()
            if (localMachine == null || localMachine != sourceMachine || localMachine == targetMachine) {
                throw CliktError("Run live repository MOVE on the source machine with a remote destination.")
            }
            if (excludePatterns.any { it !in alwaysExcludedRsyncPatterns() }) {
                throw CliktError("Live repository MOVE cannot represent this repository's custom exclusions.")
            }
            val source = Path.of(sourceRepoPath)
            val target = Path.of(targetRepoPath)
            val parent = target.parent
            if (!source.isAbsolute || !target.isAbsolute || parent == null ||
                source != source.normalize() || target != target.normalize() ||
                source.fileName != target.fileName || !Files.isDirectory(source, NOFOLLOW_LINKS)
            ) {
                throw CliktError("Live repository MOVE requires matching, absolute directory paths and a regular source directory.")
            }
            val lock = QueueRunLock()
            if (!lock.tryAcquire()) throw CliktError("Another queue processor is active. No MOVE was admitted.")
            lock.use {
                val queue = TransferQueueStore()
                val admitted = queue.add(
                    TransferQueueEntry(
                        sourcePath = source.toString(),
                        destinationMachine = to,
                        destinationPath = parent.toString().trimEnd('/') + "/",
                        mode = TransferMode.MOVE
                    )
                )
                echo("Repository MOVE queue entry: ${admitted.id}")
                val result = QueueProcessor(config, queue, ProcessingMode.INTERACTIVE, echo = ::echo)
                    .processAll(onlyEntryId = admitted.id)
                if (result.completed != 1) {
                    throw CliktError("Repository MOVE did not complete. Check queue entry ${admitted.id}.")
                }
                echo("Verified repository files moved. Registry reconciliation is pending.")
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
            targetPath = targetRepoPath,
            sourceMachine = if (!sourceIsLocal) sourceMachine else null,
            targetMachine = if (!targetIsLocal) targetMachine else null,
            route = route,
            excludePatterns = excludePatterns,
            dryRun = true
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

    companion object {
        /**
         * Compute the target path by replacing the source path prefix with the target prefix.
         * Extracted for testability.
         *
         * Example: buildTargetPath("/Volumes/EXT-4TB/film/Aliens.mkv", "/Volumes/EXT-4TB/film", "/Users/example/film")
         *   → "/Users/example/film/Aliens.mkv"
         */
        fun buildTargetPath(sourcePath: String, sourcePrefix: String, targetPrefix: String): String {
            val normalizedSource = sourcePrefix.trimEnd('/')
            val normalizedTarget = targetPrefix.trimEnd('/')
            return if (sourcePath.startsWith(normalizedSource)) {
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
        fun updateRegistryAfterMove(
            unifiedDbPath: String,
            fromMachine: String,
            toMachine: String,
            fromPathPrefix: String,
            toPathPrefix: String
        ): Long {
            val normalizedFrom = fromPathPrefix.trimEnd('/')
            val normalizedTo = toPathPrefix.trimEnd('/')

            return try {
                val conn = DriverManager.getConnection("jdbc:sqlite:$unifiedDbPath")
                conn.autoCommit = false

                // Find all entries for the source machine under the repo path
                val selectStmt = conn.prepareStatement(
                    "SELECT cid, machine_name, file_path, file_size, verified_at, registered_at FROM content_locations WHERE machine_name = ? AND file_path LIKE ?"
                )
                selectStmt.setString(1, fromMachine)
                selectStmt.setString(2, "$normalizedFrom/%")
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
