package vision.salient.choam.sync

import kotlinx.serialization.json.Json
import vision.salient.choam.config.MachineProfile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import java.util.UUID

/** Private cleanup evidence. An incomplete record never authorizes a retry to unlink a file. */
internal class MoveCleanupJournal(
    private val database: Path = Path.of(System.getProperty("user.home"), ".choam", "transfer_queue.db")
) {
    data class Attempt(
        val id: String,
        val queueEntryId: String?,
        val sourcePath: String,
        val sourceFileKey: String,
        val sourceSize: Long,
        val sourceMtime: String,
        val sourceSha256: String,
        val destinationMachine: String,
        val destinationPath: String,
        val authorizedAt: String,
        val outcome: String?,
        val finishedAt: String?,
        val registrySourceMachine: String?,
        val sourceParentKey: String?,
        val sourceChangeTime: String?,
        val registryReconciledAt: String? = null,
        val unixFsCid: String? = null,
        val destinationOrigin: String? = null,
        val stageParentKey: String? = null,
    )

    private fun readConnection(): Connection =
        DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath().toUri()}?mode=ro")

    // Local operator bindings are independent of mutable profile names and the signed configuration DAG.
    private val destinationOrigins: Map<String, String> by lazy {
        val path = database.resolveSibling("observation-identities.json")
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return@lazy emptyMap()
        runCatching {
            Files.newInputStream(path, NOFOLLOW_LINKS).use { stream ->
                val bytes = stream.readNBytes(65_537)
                require(bytes.size <= 65_536)
                Json.decodeFromString<Map<String, String>>(bytes.decodeToString(throwOnInvalidSequence = true)).filterValues {
                    runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun hasColumn(connection: Connection, column: String): Boolean =
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info(move_cleanup_attempts)").use { rows ->
                while (rows.next()) {
                    if (rows.getString("name") == column) return true
                }
                false
            }
        }

    data class RegistryWork(val cursor: Long, val attemptId: String, val outcome: String?, val sourcePath: String)

    fun unresolvedRegistryWork(queueEntryId: String, before: Long?, limit: Int): List<RegistryWork> {
        require(limit in 1..101)
        if (Files.notExists(database, NOFOLLOW_LINKS)) return emptyList()
        return readConnection().use { connection ->
            if (!hasColumn(connection, "registry_source_machine")) return emptyList()
            val unresolved = if (hasColumn(connection, "registry_reconciled_at")) {
                "AND registry_reconciled_at IS NULL"
            } else ""
            val cursor = if (before != null) "AND rowid < ?" else ""
            connection.prepareStatement("""
                SELECT rowid, attempt_id, outcome, source_path
                FROM move_cleanup_attempts
                WHERE queue_entry_id = ? AND registry_source_machine IS NOT NULL
                    $unresolved $cursor
                ORDER BY rowid DESC LIMIT ?
            """.trimIndent()).use { statement ->
                statement.setString(1, queueEntryId)
                if (before != null) statement.setLong(2, before)
                statement.setInt(if (before == null) 2 else 3, limit)
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) add(RegistryWork(
                            rows.getLong(1), rows.getString(2), rows.getString(3), rows.getString(4)
                        ))
                    }
                }
            }
        }
    }

    fun findAttempt(id: UUID): Attempt? {
        if (Files.notExists(database)) return null
        return readConnection().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'move_cleanup_attempts'"
                ).use { if (!it.next()) return null }
            }
            val sourceMachine = if (hasColumn(connection, "registry_source_machine")) "registry_source_machine" else "NULL"
            val parentKey = if (hasColumn(connection, "source_parent_key")) "source_parent_key" else "NULL"
            val changeTime = if (hasColumn(connection, "source_change_time")) "source_change_time" else "NULL"
            val reconciledAt = if (hasColumn(connection, "registry_reconciled_at")) "registry_reconciled_at" else "NULL"
            val unixFsCid = if (hasColumn(connection, "unixfs_cid")) "unixfs_cid" else "NULL"
            val destinationOrigin = if (hasColumn(connection, "destination_origin")) "destination_origin" else "NULL"
            val stageParentKey = if (hasColumn(connection, "stage_parent_key")) "stage_parent_key" else "NULL"
            connection.prepareStatement(
                """
                SELECT attempt_id, queue_entry_id, source_path, source_file_key, source_size, source_mtime,
                       source_sha256, destination_machine, destination_path, authorized_at, outcome, finished_at,
                       $sourceMachine, $parentKey, $changeTime, $reconciledAt, $unixFsCid, $destinationOrigin, $stageParentKey
                FROM move_cleanup_attempts WHERE attempt_id = ?
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, id.toString())
                statement.executeQuery().use { rows ->
                    if (!rows.next()) return null
                    Attempt(
                        rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4),
                        rows.getLong(5), rows.getString(6), rows.getString(7), rows.getString(8),
                        rows.getString(9), rows.getString(10), rows.getString(11), rows.getString(12),
                        rows.getString(13), rows.getString(14), rows.getString(15), rows.getString(16), rows.getString(17),
                        rows.getString(18), rows.getString(19)
                    )
                }
            }
        }
    }

    private fun connection(): Connection {
        Files.createDirectories(database.parent)
        val connection = DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath()}")
        try {
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout=5000")
                statement.execute("PRAGMA synchronous=FULL")
                statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS move_cleanup_attempts (
                        attempt_id TEXT PRIMARY KEY,
                        queue_entry_id TEXT,
                        source_path TEXT NOT NULL,
                        source_file_key TEXT NOT NULL,
                        source_size INTEGER NOT NULL,
                        source_mtime TEXT NOT NULL,
                        source_sha256 TEXT NOT NULL,
                        destination_machine TEXT NOT NULL,
                        destination_path TEXT NOT NULL,
                        authorized_at TEXT NOT NULL,
                        outcome TEXT,
                        finished_at TEXT,
                        registry_source_machine TEXT,
                        source_parent_key TEXT,
                        source_change_time TEXT,
                        registry_reconciled_at TEXT,
                        unixfs_cid TEXT,
                        destination_origin TEXT,
                        stage_parent_key TEXT
                    )
                    """.trimIndent()
                )
                statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS move_cleanup_restorations (
                        attempt_id TEXT PRIMARY KEY,
                        restored_file_key TEXT NOT NULL,
                        restored_at TEXT NOT NULL
                    )
                """.trimIndent())
                statement.executeUpdate("""
                    CREATE INDEX IF NOT EXISTS idx_move_cleanup_queue_entry
                    ON move_cleanup_attempts(queue_entry_id)
                """.trimIndent())
            }
            for (column in listOf("registry_source_machine", "source_parent_key", "source_change_time", "registry_reconciled_at",
                    "unixfs_cid", "destination_origin", "stage_parent_key")) {
                if (hasColumn(connection, column)) continue
                try {
                    connection.createStatement().use {
                        it.executeUpdate("ALTER TABLE move_cleanup_attempts ADD COLUMN $column TEXT")
                    }
                } catch (error: SQLException) {
                    if (!hasColumn(connection, column)) throw error
                }
            }
            return connection
        } catch (error: SQLException) {
            connection.close()
            throw error
        }
    }

    fun missingSourceDetail(queueEntryId: String): String? {
        return try {
            readConnection().use { connection ->
                connection.prepareStatement(
                    """
                    SELECT attempt_id, outcome FROM move_cleanup_attempts
                    WHERE queue_entry_id = ? ORDER BY rowid DESC LIMIT 1
                    """.trimIndent()
                ).use { statement ->
                    statement.setString(1, queueEntryId)
                    statement.executeQuery().use { rows ->
                        if (!rows.next()) return null
                        val attempt = rows.getString(1)
                        when (rows.getString(2)) {
                            "REMOVAL_CONFIRMED" -> "Source absent after recorded removal. Inspect with choam move-cleanup $attempt."
                            "ABSENCE_RECONCILED" -> "Source absence was reconciled after interruption. Inspect with choam move-cleanup $attempt."
                            else -> "Source absent with unconfirmed removal. Inspect with choam move-cleanup $attempt."
                        }
                    }
                }
            }
        } catch (_: SQLException) {
            null
        }
    }

    fun latestQueueCleanupAttempt(queueEntryId: String): String? = connection().use { connection ->
        connection.prepareStatement(
            "SELECT attempt_id FROM move_cleanup_attempts WHERE queue_entry_id = ? ORDER BY rowid DESC LIMIT 1"
        ).use { statement ->
            statement.setString(1, queueEntryId)
            statement.executeQuery().use { if (it.next()) it.getString(1) else null }
        }
    }

    /** Records observed absence after an interruption, without attributing the original unlink. */
    fun reconcileInterruptedAbsence(attempt: Attempt): Boolean {
        val path = Path.of(attempt.sourcePath)
        if (!path.isAbsolute || attempt.sourceParentKey == null || attempt.outcome != null) return false
        return connection().use { connection ->
            connection.prepareStatement("""
                UPDATE move_cleanup_attempts SET outcome = 'ABSENCE_RECONCILED', finished_at = ?
                WHERE attempt_id = ? AND outcome IS NULL AND source_parent_key = ? AND stage_parent_key IS ?
            """.trimIndent()).use { statement ->
                statement.setString(1, Instant.now().toString())
                statement.setString(2, attempt.id)
                statement.setString(3, attempt.sourceParentKey)
                statement.setString(4, attempt.stageParentKey)
                moveCleanupSourceAbsent(path, attempt.id, attempt.sourceParentKey, attempt.stageParentKey) &&
                    statement.executeUpdate() == 1
            }
        }
    }

    /** Restore the staged inode without displacing an existing file at the original name. */
    fun restoreStaged(attempt: Attempt): VerifyResult {
        val source = Path.of(attempt.sourcePath).toAbsolutePath()
        val parentKey = attempt.sourceParentKey
        if (source != source.normalize() || parentKey == null || moveSourceParentKey(source) != parentKey ||
            attempt.outcome in setOf("REMOVAL_CONFIRMED", "ABSENCE_RECONCILED")
        ) return VerifyResult(false, "The original directory or interrupted cleanup could not be established")

        val staged = moveCleanupStage(source, attempt.id)
        return try {
            val recordedKey = connection().use { connection ->
                connection.prepareStatement(
                    "SELECT restored_file_key FROM move_cleanup_restorations WHERE attempt_id = ?"
                ).use { statement ->
                    statement.setString(1, attempt.id)
                    statement.executeQuery().use { if (it.next()) it.getString(1) else null }
                }
            }
            if (Files.notExists(staged, NOFOLLOW_LINKS)) {
                return if (recordedKey == attempt.sourceFileKey && regularFileKey(source) == recordedKey) {
                    VerifyResult(true, "Staged source already restored")
                } else VerifyResult(false, "No staged source could be confirmed")
            }

            val stageParent = moveSourceParentKey(staged)
                ?: return VerifyResult(false, "The staging directory identity could not be established")
            if (attempt.stageParentKey != null && stageParent != attempt.stageParentKey) {
                return VerifyResult(false, "The staging directory differs from the cleanup receipt.")
            }
            val privatePermissions = PosixFilePermissions.fromString("rwx------")
            if (Files.getPosixFilePermissions(staged.parent, NOFOLLOW_LINKS) != privatePermissions) {
                return VerifyResult(false, "The staging directory is no longer private")
            }
            val stagedKey = regularFileKey(staged)
                ?: return VerifyResult(false, "The staged source lacks a regular-file identity")
            if (stagedKey != attempt.sourceFileKey) {
                return VerifyResult(false, "The staged file is not the authorized source inode. Both paths were preserved.")
            }
            if (recordedKey != null && recordedKey != stagedKey) {
                return VerifyResult(false, "The staged source differs from the recorded restoration")
            }
            if (moveSourceParentKey(source) != parentKey || moveSourceParentKey(staged) != stageParent) {
                return VerifyResult(false, "The original or staging directory changed")
            }
            if (Files.notExists(source, NOFOLLOW_LINKS)) Files.createLink(source, staged)
            if (regularFileKey(source) != stagedKey || regularFileKey(staged) != stagedKey) {
                return VerifyResult(false, "The original name is occupied or the staged file changed. No names removed.")
            }
            if (recordedKey == null) {
                connection().use { connection ->
                    connection.prepareStatement("""
                        INSERT INTO move_cleanup_restorations (attempt_id, restored_file_key, restored_at)
                        VALUES (?, ?, ?)
                    """.trimIndent()).use { statement ->
                        statement.setString(1, attempt.id)
                        statement.setString(2, stagedKey)
                        statement.setString(3, Instant.now().toString())
                        check(statement.executeUpdate() == 1)
                    }
                }
            }
            if (moveSourceParentKey(source) != parentKey || moveSourceParentKey(staged) != stageParent ||
                regularFileKey(source) != stagedKey || regularFileKey(staged) != stagedKey
            ) return VerifyResult(false, "Restoration was recorded but filesystem identity changed. Staged file retained.")
            VerifyResult(true, "Source name restored. The staged link remains at $staged")
        } catch (error: Exception) {
            VerifyResult(false, "Restoration did not finish. Inspect the original and staged paths (${error.message})")
        }
    }

    private fun regularFileKey(path: Path): String? = runCatching {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        attributes.fileKey()?.toString()?.takeIf { attributes.isRegularFile }
    }.getOrNull()

    data class CleanupResult(val removal: VerifyResult, val registry: VerifyResult?)

    /** Record completion only after the separate registry transaction commits. */
    fun recordRegistryResult(attempt: String, result: VerifyResult): VerifyResult {
        val recorded = result.passed && try {
            connection().use { connection ->
                connection.prepareStatement("""
                    UPDATE move_cleanup_attempts
                    SET registry_reconciled_at = COALESCE(registry_reconciled_at, ?)
                    WHERE attempt_id = ? AND registry_source_machine IS NOT NULL
                      AND outcome IN ('REMOVAL_CONFIRMED', 'ABSENCE_RECONCILED')
                """.trimIndent()).use { statement ->
                    statement.setString(1, Instant.now().toString())
                    statement.setString(2, attempt)
                    statement.executeUpdate() == 1
                }
            }
        } catch (_: SQLException) {
            false
        } catch (_: IOException) {
            false
        }
        if (recorded) return result
        val detail = if (result.passed) "Registry updated but its journal receipt could not be recorded" else result.detail
        return VerifyResult(false, "$detail. Inspect with choam move-cleanup $attempt.")
    }

    /** The caller has freshly verified the exact destination. Keep registry evidence separate from removal. */
    fun removeAndReconcile(
        guard: SourceGuard, sourceMachine: String?, destinationMachine: String, destinationPath: String,
        queueEntryId: String? = null,
        reverifyDestination: () -> Boolean,
    ): CleanupResult {
        if (isMoveCleanupStagedPath(Path.of(guard.sourcePath))) {
            return CleanupResult(VerifyResult(false, MOVE_STAGED_SOURCE_REFUSAL), null)
        }
        val destination = if (destinationPath.endsWith("/")) {
            destinationPath + Path.of(guard.sourcePath).fileName
        } else destinationPath
        val registry = database.resolveSibling("unified_registry.db")
        var unixFsCid: String? = null
        val observed = sourceMachine?.let { machine ->
            fun checkLocations(alias: String?): VerifyResult {
                val destinationEvidence = MoveRegistryReconciler.observeDestination(
                    registry, destinationMachine, destination, guard.fingerprint, alias
                )
                if (!destinationEvidence.passed) return destinationEvidence
                return MoveRegistryReconciler.verifySourceLocations(
                    registry, machine, guard.sourcePath, guard.fingerprint, alias
                )
            }
            val initial = checkLocations(null)
            if (initial.detail == MoveRegistryReconciler.DESTINATION_CONFLICT ||
                initial.detail == MoveRegistryReconciler.SOURCE_CONFLICT
            ) {
                unixFsCid = MoveUnixFsProof.capture(guard)
            }
            if (unixFsCid != null && !reverifyDestination()) {
                return CleanupResult(VerifyResult(false, "Destination could not be reverified after UnixFS import. Source retained."), null)
            }
            val checked = unixFsCid?.let(::checkLocations) ?: initial
            if (!checked.passed) {
                return CleanupResult(
                    VerifyResult(false, "Source retained pending registry reconciliation."),
                    checked,
                )
            }
            checked
        }
        val attempt = UUID.randomUUID()
        val removal = remove(guard, destinationMachine, destination, queueEntryId, sourceMachine, attempt.toString(), unixFsCid, reverifyDestination)
        val registryResult = if (removal.passed && sourceMachine != null) {
            val receipt = runCatching { findAttempt(attempt) }.getOrNull()
            fun sourceAbsent() = receipt?.outcome == "REMOVAL_CONFIRMED" &&
                receipt.sourceParentKey != null && receipt.stageParentKey != null &&
                moveCleanupSourceAbsent(Path.of(receipt.sourcePath), receipt.id, receipt.sourceParentKey, receipt.stageParentKey)
            val result = if (sourceAbsent()) {
                MoveRegistryReconciler.reconcile(
                    registry, sourceMachine, guard.sourcePath, destinationMachine, destination, guard.fingerprint, unixFsCid,
                    sourceAbsent = ::sourceAbsent,
                )
            } else {
                VerifyResult(false, "Could not reconfirm source absence before registry update.")
            }
            recordRegistryResult(attempt.toString(), result)
        } else observed
        return CleanupResult(removal, registryResult)
    }

    /** Verify the destination again after staging, before removing the guarded file. */
    fun remove(
        guard: SourceGuard,
        destinationMachine: String,
        destinationPath: String,
        queueEntryId: String? = null,
        registrySourceMachine: String? = null,
        reverifyDestination: (() -> Boolean)? = null,
    ): VerifyResult = remove(
        guard, destinationMachine, destinationPath, queueEntryId, registrySourceMachine, UUID.randomUUID().toString(), null,
        reverifyDestination,
    )

    private fun remove(
        guard: SourceGuard,
        destinationMachine: String,
        destinationPath: String,
        queueEntryId: String?,
        registrySourceMachine: String?,
        attempt: String,
        unixFsCid: String?,
        reverifyDestination: (() -> Boolean)?,
    ): VerifyResult {
        if (reverifyDestination == null) return VerifyResult(false, "Cleanup requires destination verification after staging")
        val fingerprint = guard.fingerprint
        val digest = fingerprint.sha256 ?: return VerifyResult(false, "Missing cleanup source digest")
        val fileKey = fingerprint.fileKey ?: return VerifyResult(false, "Missing cleanup source identity")
        val source = Path.of(guard.sourcePath).toAbsolutePath()
        if (source != source.normalize()) return VerifyResult(false, "Cleanup requires a normalized source path")
        if (isMoveCleanupStagedPath(source)) {
            return VerifyResult(false, MOVE_STAGED_SOURCE_REFUSAL)
        }
        val sourceParentKey = moveSourceParentKey(source)
            ?: return VerifyResult(false, "Could not establish cleanup parent identity. Source retained.")
        try {
            connection().use { connection ->
                connection.prepareStatement(
                    """
                    INSERT INTO move_cleanup_attempts
                        (attempt_id, queue_entry_id, source_path, source_file_key, source_size, source_mtime,
                         source_sha256, destination_machine, destination_path, authorized_at, registry_source_machine,
                         source_parent_key, source_change_time, unixfs_cid, destination_origin)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent()
                ).use { statement ->
                    statement.setString(1, attempt)
                    statement.setString(2, queueEntryId)
                    statement.setString(3, guard.sourcePath)
                    statement.setString(4, fileKey.toString())
                    statement.setLong(5, fingerprint.size)
                    statement.setString(6, fingerprint.mtime.toString())
                    statement.setString(7, digest)
                    statement.setString(8, destinationMachine)
                    val destination = if (destinationPath.endsWith("/")) {
                        destinationPath + Path.of(guard.sourcePath).fileName
                    } else destinationPath
                    statement.setString(9, destination)
                    statement.setString(10, Instant.now().toString())
                    statement.setString(11, registrySourceMachine)
                    statement.setString(12, sourceParentKey)
                    statement.setString(13, fingerprint.changeTime?.toString())
                    statement.setString(14, unixFsCid)
                    statement.setString(15, destinationOrigins[destinationMachine])
                    check(statement.executeUpdate() == 1)
                }
            }
        } catch (error: Exception) {
            return VerifyResult(false, "Could not persist cleanup authorization. Source retained.")
        }

        val staged = moveCleanupStage(source, attempt)
        val removal = guard.removeVerifiedMoveSource(staged, sourceParentKey, reverifyDestination) { stageParent ->
            connection().use { connection ->
                connection.prepareStatement("""
                    UPDATE move_cleanup_attempts SET stage_parent_key = ?
                    WHERE attempt_id = ? AND outcome IS NULL AND stage_parent_key IS NULL
                """.trimIndent()).use { statement ->
                    statement.setString(1, stageParent)
                    statement.setString(2, attempt)
                    statement.executeUpdate() == 1
                }
            }
        }
        try {
            connection().use { connection ->
                connection.prepareStatement(
                    "UPDATE move_cleanup_attempts SET outcome = ?, finished_at = ? WHERE attempt_id = ? AND outcome IS NULL"
                ).use { statement ->
                    statement.setString(1, if (removal.passed) "REMOVAL_CONFIRMED" else "REMOVAL_UNCONFIRMED")
                    statement.setString(2, Instant.now().toString())
                    statement.setString(3, attempt)
                    check(statement.executeUpdate() == 1)
                }
            }
        } catch (error: Exception) {
            return VerifyResult(false, "Cleanup outcome could not be recorded. Inspect with choam move-cleanup $attempt.")
        }
        return if (removal.passed) removal else VerifyResult(
            false, "${removal.detail} Inspect with choam move-cleanup $attempt."
        )
    }
}

internal fun moveHostsOverlap(source: MachineProfile, destination: MachineProfile): Boolean =
    source == destination || source.name == destination.name ||
        (source.hostname.isNotBlank() && source.hostname.trimEnd('.').equals(destination.hostname.trimEnd('.'), ignoreCase = true)) ||
        (source.tailscaleIp?.isNotBlank() == true && source.tailscaleIp == destination.tailscaleIp)

private const val MOVE_CLEANUP_STAGE_PREFIX = ".choam-move-"
internal const val MOVE_STAGED_SOURCE_REFUSAL = "MOVE recovery files require explicit staged-source restoration."

internal fun isMoveCleanupStagedPath(path: Path): Boolean =
    path.toAbsolutePath().normalize().any { it.toString().startsWith(MOVE_CLEANUP_STAGE_PREFIX) }

internal fun moveCleanupStage(source: Path, attemptId: String): Path =
    source.toAbsolutePath().normalize().parent.resolve("$MOVE_CLEANUP_STAGE_PREFIX$attemptId").resolve("source")

internal fun moveCleanupSourceAbsent(
    source: Path, attemptId: String, sourceParentKey: String?, stageParentKey: String?,
): Boolean {
    val staged = moveCleanupStage(source, attemptId)
    return moveCleanupPathsAbsent(source, staged, sourceParentKey, stageParentKey)
}

internal fun moveCleanupPathsAbsent(source: Path, staged: Path, sourceParentKey: String?, stageParentKey: String?): Boolean {
    if (sourceParentKey == null || staged.parent.parent != source.parent ||
        moveSourceParentKey(source) != sourceParentKey) return false
    fun SecureDirectoryStream<Path>.key(): String? =
        getFileAttributeView(BasicFileAttributeView::class.java).readAttributes().fileKey()?.toString()

    fun SecureDirectoryStream<Path>.absent(name: Path): Boolean = try {
        getFileAttributeView(name, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()
        false
    } catch (_: NoSuchFileException) {
        true
    }

    return runCatching {
        Files.newDirectoryStream(source.parent).use { stream ->
            val original = stream as? SecureDirectoryStream<Path> ?: return false
            if (original.key() != sourceParentKey || !original.absent(source.fileName)) return false
            val stageName = staged.parent.fileName
            val stageAbsent = if (original.absent(stageName)) {
                original.absent(source.fileName) && original.absent(stageName)
            } else {
                if (stageParentKey == null) return false
                original.newDirectoryStream(stageName, NOFOLLOW_LINKS).use { stage ->
                    stage.key() == stageParentKey && original.absent(source.fileName) &&
                        stage.absent(staged.fileName) && moveSourceParentKey(staged) == stageParentKey
                }
            }
            stageAbsent && moveSourceParentKey(source) == sourceParentKey
        }
    }.getOrDefault(false)
}

internal fun moveSourceParentKey(source: Path): String? {
    val parent = source.toAbsolutePath().normalize().parent ?: return null
    return runCatching {
        if (parent != parent.toRealPath()) return null
        val attributes = Files.readAttributes(parent, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        attributes.fileKey()?.toString()?.takeIf { attributes.isDirectory }
    }.getOrNull()
}
