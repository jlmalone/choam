package vision.salient.choam.sync

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager

/** Reconcile one exact, verified SHA-256 location in the existing unified registry. */
internal object MoveRegistryReconciler {
    fun reconcile(
        registry: Path,
        sourceMachine: String,
        sourcePath: String,
        destinationMachine: String,
        destinationPath: String,
        fingerprint: SourceFingerprint
    ): VerifyResult {
        if (sourceMachine == destinationMachine && sourcePath == destinationPath) {
            return VerifyResult(false, "Source and destination refer to the same registry location")
        }
        if (Files.notExists(registry, NOFOLLOW_LINKS)) return VerifyResult(true, "No unified registry")
        val digest = fingerprint.sha256 ?: return VerifyResult(false, "Registry requires a verified source digest")
        val cid = "sha256:$digest"
        val source = Path.of(sourcePath)
        val database = "jdbc:sqlite:${registry.toAbsolutePath().toUri()}?mode=rw"
        return try {
            DriverManager.getConnection(database).use { connection ->
                connection.createStatement().use { it.execute("PRAGMA busy_timeout=5000") }
                connection.autoCommit = false
                connection.prepareStatement(
                    """
                    INSERT OR IGNORE INTO content_locations
                        (cid, machine_name, file_path, file_size, verified_at, registered_at, last_synced_at)
                    SELECT cid, ?, ?, ?, datetime('now'), registered_at, datetime('now')
                    FROM content_locations
                    WHERE machine_name = ? AND file_path = ? AND cid = ?
                      AND (file_size IS NULL OR file_size = ?)
                      AND NOT EXISTS (
                          SELECT 1 FROM content_locations
                          WHERE machine_name = ? AND file_path = ? AND
                            (cid <> ? OR (file_size IS NOT NULL AND file_size <> ?))
                      )
                    """.trimIndent()
                ).use { statement ->
                    statement.setString(1, destinationMachine)
                    statement.setString(2, destinationPath)
                    statement.setLong(3, fingerprint.size)
                    statement.setString(4, sourceMachine)
                    statement.setString(5, sourcePath)
                    statement.setString(6, cid)
                    statement.setLong(7, fingerprint.size)
                    statement.setString(8, destinationMachine)
                    statement.setString(9, destinationPath)
                    statement.setString(10, cid)
                    statement.setLong(11, fingerprint.size)
                    statement.executeUpdate()
                }
                val removed = connection.prepareStatement(
                    """
                    DELETE FROM content_locations
                    WHERE machine_name = ? AND file_path = ? AND cid = ?
                      AND (file_size IS NULL OR file_size = ?)
                      AND EXISTS (
                          SELECT 1 FROM content_locations
                          WHERE machine_name = ? AND file_path = ? AND cid = ?
                            AND (file_size IS NULL OR file_size = ?)
                      )
                      AND NOT EXISTS (
                          SELECT 1 FROM content_locations
                          WHERE machine_name = ? AND file_path = ? AND
                            (cid <> ? OR (file_size IS NOT NULL AND file_size <> ?))
                      )
                    """.trimIndent()
                ).use { statement ->
                    statement.setString(1, sourceMachine)
                    statement.setString(2, sourcePath)
                    statement.setString(3, cid)
                    statement.setLong(4, fingerprint.size)
                    statement.setString(5, destinationMachine)
                    statement.setString(6, destinationPath)
                    statement.setString(7, cid)
                    statement.setLong(8, fingerprint.size)
                    statement.setString(9, destinationMachine)
                    statement.setString(10, destinationPath)
                    statement.setString(11, cid)
                    statement.setLong(12, fingerprint.size)
                    if (Files.notExists(source, NOFOLLOW_LINKS)) statement.executeUpdate() else 0
                }
                if (removed == 1 && Files.notExists(source, NOFOLLOW_LINKS)) {
                    val remaining = hasSourceLocations(connection, sourceMachine, sourcePath)
                    if (!Files.notExists(source, NOFOLLOW_LINKS)) {
                        connection.rollback()
                        return VerifyResult(false, "Source reappeared during registry reconciliation")
                    }
                    connection.commit()
                    if (remaining) {
                        VerifyResult(false, "SHA-256 location reconciled; other source registry locations require evidence")
                    } else VerifyResult(true, "Exact SHA-256 registry location reconciled")
                } else {
                    connection.rollback()
                    val alreadyReconciled = connection.prepareStatement(
                        """
                        SELECT 1 WHERE NOT EXISTS (
                            SELECT 1 FROM content_locations WHERE machine_name = ? AND file_path = ? AND cid = ?
                        ) AND EXISTS (
                            SELECT 1 FROM content_locations WHERE machine_name = ? AND file_path = ? AND cid = ?
                              AND (file_size IS NULL OR file_size = ?)
                        ) AND NOT EXISTS (
                            SELECT 1 FROM content_locations WHERE machine_name = ? AND file_path = ?
                              AND (cid <> ? OR (file_size IS NOT NULL AND file_size <> ?))
                        )
                        """.trimIndent()
                    ).use { statement ->
                        statement.setString(1, sourceMachine)
                        statement.setString(2, sourcePath)
                        statement.setString(3, cid)
                        statement.setString(4, destinationMachine)
                        statement.setString(5, destinationPath)
                        statement.setString(6, cid)
                        statement.setLong(7, fingerprint.size)
                        statement.setString(8, destinationMachine)
                        statement.setString(9, destinationPath)
                        statement.setString(10, cid)
                        statement.setLong(11, fingerprint.size)
                        statement.executeQuery().use { it.next() }
                    }
                    if (alreadyReconciled && Files.notExists(source, NOFOLLOW_LINKS)) {
                        if (hasSourceLocations(connection, sourceMachine, sourcePath)) {
                            VerifyResult(false, "SHA-256 location already reconciled; other source registry locations require evidence")
                        } else VerifyResult(true, "Exact SHA-256 registry location already reconciled")
                    } else VerifyResult(false, "No unambiguous SHA-256 registry change was established")
                }
            }
        } catch (_: Exception) {
            VerifyResult(false, "Unified registry reconciliation could not be recorded")
        }
    }

    private fun hasSourceLocations(connection: Connection, machine: String, path: String): Boolean =
        connection.prepareStatement(
            "SELECT 1 FROM content_locations WHERE machine_name = ? AND file_path = ? LIMIT 1"
        ).use { statement ->
            statement.setString(1, machine)
            statement.setString(2, path)
            statement.executeQuery().use { it.next() }
        }
}
