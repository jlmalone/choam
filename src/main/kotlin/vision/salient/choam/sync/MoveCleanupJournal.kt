package vision.salient.choam.sync

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import java.util.UUID

/** Private cleanup evidence. An incomplete record never authorizes a retry to unlink a file. */
internal class MoveCleanupJournal(
    private val database: Path = Path.of(System.getProperty("user.home"), ".choam", "transfer_queue.db")
) {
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
                        finished_at TEXT
                    )
                    """.trimIndent()
                )
            }
            return connection
        } catch (error: SQLException) {
            connection.close()
            throw error
        }
    }

    fun missingSourceDetail(queueEntryId: String): String? {
        return try {
            DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath()}").use { connection ->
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
                        if (rows.getString(2) == "REMOVAL_CONFIRMED") {
                            "Source absent after recorded removal. Reconcile MOVE attempt $attempt."
                        } else {
                            "Source absent with unconfirmed removal. Reconcile MOVE attempt $attempt."
                        }
                    }
                }
            }
        } catch (_: SQLException) {
            null
        }
    }

    /** The caller must supply a freshly verified destination for this guarded fingerprint. */
    fun remove(
        guard: SourceGuard,
        destinationMachine: String,
        destinationPath: String,
        queueEntryId: String? = null
    ): VerifyResult {
        val fingerprint = guard.fingerprint
        val digest = fingerprint.sha256 ?: return VerifyResult(false, "Missing cleanup source digest")
        val fileKey = fingerprint.fileKey ?: return VerifyResult(false, "Missing cleanup source identity")
        val attempt = UUID.randomUUID().toString()
        try {
            connection().use { connection ->
                connection.prepareStatement(
                    """
                    INSERT INTO move_cleanup_attempts
                        (attempt_id, queue_entry_id, source_path, source_file_key, source_size, source_mtime,
                         source_sha256, destination_machine, destination_path, authorized_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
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
                    check(statement.executeUpdate() == 1)
                }
            }
        } catch (error: Exception) {
            return VerifyResult(false, "Could not persist cleanup authorization. Source retained.")
        }

        val removal = guard.removeVerifiedMoveSource()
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
            return VerifyResult(false, "Cleanup outcome could not be recorded. Reconcile attempt $attempt.")
        }
        return removal
    }
}
