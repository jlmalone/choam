package vision.salient.choam.sync

import vision.salient.sietch.core.ipfs.RawCid
import vision.salient.choam.catalog.CatalogMerger
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.HexFormat

/** Reconcile only registry identities established by the verified whole-file digest. */
internal object MoveRegistryReconciler {
    const val DESTINATION_CONFLICT = "Destination registry location has conflicting evidence"
    const val SOURCE_CONFLICT = "Source registry location has unproven content identity"
    private val digestFormat = Regex("[0-9a-f]{64}")

    fun verifySourceLocations(
        registry: Path, sourceMachine: String, sourcePath: String, fingerprint: SourceFingerprint, unixFsCid: String? = null,
    ): VerifyResult {
        val digest = fingerprint.sha256?.takeIf(digestFormat::matches)
            ?: return VerifyResult(false, "Registry requires a verified SHA-256 digest")
        val rawCid = RawCid.fromSha256(HexFormat.of().parseHex(digest))
        val database = "jdbc:sqlite:${registry.toAbsolutePath().toUri()}?mode=ro"
        return try {
            DriverManager.getConnection(database).use { connection ->
                connection.createStatement().use { it.execute("PRAGMA busy_timeout=5000") }
                if (hasConflictingLocation(connection, sourceMachine, sourcePath, "sha256:$digest", rawCid, unixFsCid ?: rawCid, fingerprint.size)) {
                    VerifyResult(false, SOURCE_CONFLICT)
                } else VerifyResult(true, "Source registry locations agree with the guarded fingerprint")
            }
        } catch (_: SQLException) {
            VerifyResult(false, "Source registry locations could not be checked")
        }
    }

    /** Record a freshly verified destination even if source cleanup later fails. */
    fun observeDestination(
        registry: Path, destinationMachine: String, destinationPath: String, fingerprint: SourceFingerprint, unixFsCid: String? = null,
    ): VerifyResult {
        val digest = fingerprint.sha256?.takeIf(digestFormat::matches)
            ?: return VerifyResult(false, "Registry requires a verified SHA-256 digest")
        val sha256 = "sha256:$digest"
        val rawCid = RawCid.fromSha256(HexFormat.of().parseHex(digest))
        return try {
            val create = Files.notExists(registry, NOFOLLOW_LINKS)
            if (create) Files.createDirectories(registry.toAbsolutePath().parent)
            val mode = if (create) "rwc" else "rw"
            val database = "jdbc:sqlite:${registry.toAbsolutePath().toUri()}?mode=$mode"
            DriverManager.getConnection(database).use { connection ->
                connection.createStatement().use { it.execute("PRAGMA busy_timeout=5000") }
                if (create) CatalogMerger.ensureUnifiedSchema(connection)
                val syncColumn = syncColumn(connection)
                val changed = connection.prepareStatement("""
                    INSERT INTO content_locations
                        (cid, machine_name, file_path, file_size, verified_at${syncColumn.column})
                    SELECT ?, ?, ?, ?, datetime('now')${syncColumn.value}
                    WHERE NOT EXISTS (
                        SELECT 1 FROM content_locations WHERE machine_name = ? AND file_path = ?
                          AND (cid NOT IN (?, ?, ?) OR (file_size IS NOT NULL AND file_size <> ?))
                    )
                    ON CONFLICT(cid, machine_name, file_path) DO UPDATE SET
                        file_size = excluded.file_size, verified_at = excluded.verified_at${syncColumn.update}
                """.trimIndent()).use { statement ->
                    statement.setString(1, sha256)
                    statement.setString(2, destinationMachine)
                    statement.setString(3, destinationPath)
                    statement.setLong(4, fingerprint.size)
                    statement.setString(5, destinationMachine)
                    statement.setString(6, destinationPath)
                    statement.setString(7, sha256)
                    statement.setString(8, rawCid)
                    statement.setString(9, unixFsCid ?: rawCid)
                    statement.setLong(10, fingerprint.size)
                    statement.executeUpdate()
                }
                if (changed == 1) VerifyResult(true, "Verified destination location recorded")
                else VerifyResult(false, DESTINATION_CONFLICT)
            }
        } catch (_: Exception) {
            VerifyResult(false, "Verified destination location could not be recorded")
        }
    }

    private data class SyncColumn(val column: String = "", val value: String = "", val update: String = "")

    private fun syncColumn(connection: Connection): SyncColumn = connection.createStatement().use { statement ->
        statement.executeQuery("PRAGMA table_info(content_locations)").use { rows ->
            while (rows.next()) {
                if (rows.getString("name") == "last_synced_at") {
                    return SyncColumn(", last_synced_at", ", datetime('now')", ", last_synced_at = excluded.last_synced_at")
                }
            }
            SyncColumn()
        }
    }

    fun reconcile(
        registry: Path,
        sourceMachine: String,
        sourcePath: String,
        destinationMachine: String,
        destinationPath: String,
        fingerprint: SourceFingerprint,
        unixFsCid: String? = null,
        sourceAbsent: () -> Boolean = { Files.notExists(Path.of(sourcePath), NOFOLLOW_LINKS) },
    ): VerifyResult {
        if (sourceMachine == destinationMachine && sourcePath == destinationPath) {
            return VerifyResult(false, "Source and destination refer to the same registry location")
        }
        if (Files.notExists(registry, NOFOLLOW_LINKS)) return VerifyResult(false, "No unified registry")
        val digest = fingerprint.sha256?.takeIf(digestFormat::matches)
            ?: return VerifyResult(false, "Registry requires a verified SHA-256 digest")
        val sha256 = "sha256:$digest"
        val rawCid = RawCid.fromSha256(HexFormat.of().parseHex(digest))
        val database = "jdbc:sqlite:${registry.toAbsolutePath().toUri()}?mode=rw"
        return try {
            DriverManager.getConnection(database).use { connection ->
                connection.createStatement().use { it.execute("PRAGMA busy_timeout=5000") }
                connection.autoCommit = false
                if (!sourceAbsent()) {
                    return VerifyResult(false, "Source absence could not be established")
                }

                // A different CID or a conflicting size must be reconciled independently.
                if (hasConflictingLocation(connection, destinationMachine, destinationPath, sha256, rawCid, unixFsCid ?: rawCid, fingerprint.size)) {
                    return VerifyResult(false, "Destination registry location has conflicting evidence")
                }

                val syncColumn = syncColumn(connection)
                val copied = connection.prepareStatement("""
                    INSERT INTO content_locations
                        (cid, machine_name, file_path, file_size, verified_at, registered_at${syncColumn.column})
                    SELECT cid, ?, ?, ?, datetime('now'), registered_at${syncColumn.value}
                    FROM content_locations
                    WHERE machine_name = ? AND file_path = ? AND cid IN (?, ?, ?)
                      AND (file_size IS NULL OR file_size = ?)
                    ON CONFLICT(cid, machine_name, file_path) DO UPDATE SET
                        file_size = excluded.file_size, verified_at = excluded.verified_at${syncColumn.update}
                """.trimIndent()).use { statement ->
                    statement.setString(1, destinationMachine)
                    statement.setString(2, destinationPath)
                    statement.setLong(3, fingerprint.size)
                    statement.setString(4, sourceMachine)
                    statement.setString(5, sourcePath)
                    statement.setString(6, sha256)
                    statement.setString(7, rawCid)
                    statement.setString(8, unixFsCid ?: rawCid)
                    statement.setLong(9, fingerprint.size)
                    statement.executeUpdate()
                }
                val removed = connection.prepareStatement("""
                    DELETE FROM content_locations
                    WHERE machine_name = ? AND file_path = ? AND cid IN (?, ?, ?)
                      AND (file_size IS NULL OR file_size = ?)
                """.trimIndent()).use { statement ->
                    statement.setString(1, sourceMachine)
                    statement.setString(2, sourcePath)
                    statement.setString(3, sha256)
                    statement.setString(4, rawCid)
                    statement.setString(5, unixFsCid ?: rawCid)
                    statement.setLong(6, fingerprint.size)
                    statement.executeUpdate()
                }
                check(removed == copied) { "Registry copy and cleanup row counts differ" }
                val sourceRemains = hasLocation(connection, sourceMachine, sourcePath)
                val destinationExists = copied > 0 || hasLocation(connection, destinationMachine, destinationPath)
                if (!sourceAbsent()) {
                    connection.rollback()
                    return VerifyResult(false, "Source absence could not be reconfirmed during registry reconciliation")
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

    private fun hasConflictingLocation(
        connection: Connection, machine: String, path: String, sha256: String, rawCid: String, unixFsCid: String, size: Long,
    ): Boolean = connection.prepareStatement("""
        SELECT 1 FROM content_locations
        WHERE machine_name = ? AND file_path = ?
          AND (cid NOT IN (?, ?, ?) OR (file_size IS NOT NULL AND file_size <> ?))
        LIMIT 1
    """.trimIndent()).use { statement ->
        statement.setString(1, machine)
        statement.setString(2, path)
        statement.setString(3, sha256)
        statement.setString(4, rawCid)
        statement.setString(5, unixFsCid)
        statement.setLong(6, size)
        statement.executeQuery().use { it.next() }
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
