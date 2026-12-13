package vision.salient.choam.sync

import vision.salient.sietch.core.ipfs.RawCid
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.HexFormat

/** Reconcile only registry identities established by the verified whole-file digest. */
internal object MoveRegistryReconciler {
    private val digestFormat = Regex("[0-9a-f]{64}")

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
        val digest = fingerprint.sha256?.takeIf(digestFormat::matches)
            ?: return VerifyResult(false, "Registry requires a verified SHA-256 digest")
        val sha256 = "sha256:$digest"
        val rawCid = RawCid.fromSha256(HexFormat.of().parseHex(digest))
        val source = Path.of(sourcePath)
        val database = "jdbc:sqlite:${registry.toAbsolutePath().toUri()}?mode=rw"
        return try {
            DriverManager.getConnection(database).use { connection ->
                connection.createStatement().use { it.execute("PRAGMA busy_timeout=5000") }
                connection.autoCommit = false
                if (!Files.notExists(source, NOFOLLOW_LINKS)) {
                    return VerifyResult(false, "Source absence could not be established")
                }

                // A different CID or a conflicting size must be reconciled independently.
                val destinationConflict = connection.prepareStatement("""
                    SELECT 1 FROM content_locations
                    WHERE machine_name = ? AND file_path = ?
                      AND (cid NOT IN (?, ?) OR (file_size IS NOT NULL AND file_size <> ?))
                    LIMIT 1
                """.trimIndent()).use { statement ->
                    statement.setString(1, destinationMachine)
                    statement.setString(2, destinationPath)
                    statement.setString(3, sha256)
                    statement.setString(4, rawCid)
                    statement.setLong(5, fingerprint.size)
                    statement.executeQuery().use { it.next() }
                }
                if (destinationConflict) return VerifyResult(false, "Destination registry location has conflicting evidence")

                val copied = connection.prepareStatement("""
                    INSERT INTO content_locations
                        (cid, machine_name, file_path, file_size, verified_at, registered_at, last_synced_at)
                    SELECT cid, ?, ?, ?, datetime('now'), registered_at, datetime('now')
                    FROM content_locations
                    WHERE machine_name = ? AND file_path = ? AND cid IN (?, ?)
                      AND (file_size IS NULL OR file_size = ?)
                    ON CONFLICT(cid, machine_name, file_path) DO UPDATE SET
                        file_size = excluded.file_size, verified_at = excluded.verified_at,
                        last_synced_at = excluded.last_synced_at
                """.trimIndent()).use { statement ->
                    statement.setString(1, destinationMachine)
                    statement.setString(2, destinationPath)
                    statement.setLong(3, fingerprint.size)
                    statement.setString(4, sourceMachine)
                    statement.setString(5, sourcePath)
                    statement.setString(6, sha256)
                    statement.setString(7, rawCid)
                    statement.setLong(8, fingerprint.size)
                    statement.executeUpdate()
                }
                val removed = connection.prepareStatement("""
                    DELETE FROM content_locations
                    WHERE machine_name = ? AND file_path = ? AND cid IN (?, ?)
                      AND (file_size IS NULL OR file_size = ?)
                """.trimIndent()).use { statement ->
                    statement.setString(1, sourceMachine)
                    statement.setString(2, sourcePath)
                    statement.setString(3, sha256)
                    statement.setString(4, rawCid)
                    statement.setLong(5, fingerprint.size)
                    statement.executeUpdate()
                }
                check(removed == copied) { "Registry copy and cleanup row counts differ" }
                val sourceRemains = hasLocation(connection, sourceMachine, sourcePath)
                val destinationExists = copied > 0 || hasLocation(connection, destinationMachine, destinationPath)
                if (!Files.notExists(source, NOFOLLOW_LINKS)) {
                    connection.rollback()
                    return VerifyResult(false, "Source reappeared during registry reconciliation")
                }
                connection.commit()
                when {
                    sourceRemains -> VerifyResult(false, "Other source registry locations require independent evidence")
                    !destinationExists -> VerifyResult(false, "No verified registry location was found")
                    copied == 0 -> VerifyResult(true, "Verified registry locations already reconciled")
                    else -> VerifyResult(true, "Verified registry locations reconciled")
                }
            }
        } catch (_: Exception) {
            VerifyResult(false, "Unified registry reconciliation could not be recorded")
        }
    }

    private fun hasLocation(connection: Connection, machine: String, path: String): Boolean =
        connection.prepareStatement(
            "SELECT 1 FROM content_locations WHERE machine_name = ? AND file_path = ? LIMIT 1"
        ).use { statement ->
            statement.setString(1, machine)
            statement.setString(2, path)
            statement.executeQuery().use { it.next() }
        }
}
