package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import java.util.UUID

/** Compare one explicitly mapped destination root with a page of local cleanup evidence. */
internal class OfflineReconcileCommand : CliktCommand(
    name = "reconcile", help = "Compare MOVE journal evidence with one published catalog root without changing either database."
) {
    private val index by argument(help = "Local offline catalog index")
    private val origin by argument(help = "Catalog origin UUID")
    private val root by argument(help = "Catalog root UUID")
    private val machine by argument(help = "Exact CHOAM destination machine name for receipts without an enrolled origin")
    private val rootPath by argument(help = "Absolute path corresponding to the catalog root on the destination")
    private val after by option("--after", help = "Continue after the last journal row read").long().default(0L)
    private val limit by option("--limit", help = "Maximum journal rows per page (1–100)").int().default(50)
    private val localRootIdentity by option(
        "--local-root-identity", help = "Probe this local root and its reported paths only when its Unix device:inode matches."
    )
    private val storageObservations by option(
        "--storage-observations", help = "Read a local Server Monitor storage observation cache."
    )
    private val destinationMount by option(
        "--destination-mount", help = "Expected absolute mount path containing the destination catalog root."
    )

    @Serializable
    private data class Finding(
        val attemptId: String, val path: String, val cleanupOutcome: String,
        val catalogEvidence: String,
        val queueEntryId: String?, val verificationRecordedAt: String,
        val cleanupRecordedAt: String?, val registryReconciledAt: String?,
        val identityEvidence: String,
        val catalogContentVerifiedAt: String?, val catalogContentVerificationOrder: String?,
        val expectedSize: Long, val localPathObservation: String?,
        val fleetObservationOrder: String?,
    )

    @Serializable
    private data class Report(
        val schema: Int, val origin: String, val root: String,
        val catalogRevision: Long?, val catalogObservedAt: String?,
        val localRootObservation: String?, val localObservationStartedAt: String?,
        val fleetStorage: FleetStorageObservation?,
        val scanned: Int, val cursor: Long, val more: Boolean, val findings: List<Finding>,
    )

    private data class Row(
        val number: Long, val id: String, val machine: String, val destination: String,
        val sha256: String, val size: Long, val outcome: String?, val finishedAt: String?,
        val queueEntryId: String?, val authorizedAt: String, val registryReconciledAt: String?,
        val destinationOrigin: String?,
    )

    private data class CatalogRoot(val revision: Long, val observedAt: String, val withdrawn: Boolean)
    private data class CatalogComparison(
        val evidence: String, val verifiedAt: String? = null, val verificationOrder: String? = null,
    )

    override fun run() {
        require(after >= 0 && limit in 1..100) { "Invalid journal page bounds" }
        require(UUID.fromString(origin).toString() == origin && UUID.fromString(root).toString() == root) {
            "Expected canonical origin and root UUIDs"
        }
        val scope = Path.of(rootPath)
        require(scope.isAbsolute && scope.normalize() == scope) { "Expected an absolute normalized destination root" }
        val cache = storageObservations?.let { Path.of(it) }
        val mount = destinationMount?.let { Path.of(it) }
        require((cache == null) == (mount == null)) {
            "Supply --storage-observations and --destination-mount together"
        }
        require(cache == null || (cache.isAbsolute && cache.normalize() == cache)) {
            "Expected an absolute normalized storage observation cache path"
        }
        require(mount == null || (mount.isAbsolute && mount.normalize() == mount && scope.startsWith(mount))) {
            "Expected an absolute normalized mount path containing the destination root"
        }
        val fleet = if (cache != null && mount != null) FleetStorageObservation.read(cache, origin, mount) else null
        val fleetTime = fleet?.observedAt?.let(Instant::parse)
        val expectedLocalIdentity = localRootIdentity
        require(expectedLocalIdentity == null || expectedLocalIdentity.matches(Regex("-?[0-9]+:-?[0-9]+"))) {
            "Expected a Unix device:inode identity"
        }
        val localStarted = expectedLocalIdentity?.let { Instant.now().toString() }
        val initialRoot = expectedLocalIdentity?.let { probeRoot(scope, it) }
        val journal = Path.of(System.getProperty("user.home"), ".choam", "transfer_queue.db")
        try {
            val rows = readRows(journal)
            val catalogReport = openReadOnly(Path.of(index)).use { db ->
                db.autoCommit = false
                val catalog = readRoot(db)
                val now = Instant.now()
                val findings = rows.take(limit).mapNotNull { row ->
                    if (row.destinationOrigin?.let { it != origin } ?: (row.machine != machine)) return@mapNotNull null
                    val destination = runCatching { Path.of(row.destination) }.getOrNull()
                    val position = destination?.takeIf { it.isAbsolute && it.normalize() == it && it.startsWith(scope) && it != scope }
                        ?.let(scope::relativize) ?: return@mapNotNull null
                    val relative = position.joinToString("/")
                    val comparison = compare(db, catalog, row, relative, now)
                    Finding(
                        row.id, relative, row.outcome ?: "PENDING", comparison.evidence,
                        row.queueEntryId, row.authorizedAt, row.finishedAt, row.registryReconciledAt,
                        if (row.destinationOrigin != null) "RECORDED_ORIGIN_BINDING" else "REQUESTED_MACHINE_MAPPING",
                        comparison.verifiedAt, comparison.verificationOrder,
                        row.size, null, fleetTime?.let { comparisonOrder(it, row.authorizedAt, now) },
                    )
                }
                Report(
                    schema = 5, origin = origin, root = root,
                    catalogRevision = catalog?.revision, catalogObservedAt = catalog?.observedAt,
                    localRootObservation = initialRoot, localObservationStartedAt = localStarted,
                    fleetStorage = fleet,
                    scanned = minOf(rows.size, limit), cursor = rows.take(limit).lastOrNull()?.number ?: after,
                    more = rows.size > limit, findings = findings,
                )
            }
            val report = if (initialRoot == "ROOT_IDENTITY_MATCHED" && expectedLocalIdentity != null) {
                val expectedDevice = expectedLocalIdentity.substringBefore(':')
                val findings = catalogReport.findings.map {
                    it.copy(localPathObservation = probePath(scope, Path.of(it.path), expectedDevice, it.expectedSize))
                }
                if (probeRoot(scope, expectedLocalIdentity) == initialRoot) catalogReport.copy(findings = findings)
                else catalogReport.copy(localRootObservation = "ROOT_CHANGED_DURING_PROBE")
            } else catalogReport
            echo(Json.encodeToString(Report.serializer(), report))
        } catch (error: SQLException) {
            throw CliktError("Could not read the local MOVE journal or offline catalog index.")
        }
    }

    private fun comparisonOrder(observed: Instant, recordedAt: String, now: Instant): String {
        val recorded = runCatching { Instant.parse(recordedAt) }.getOrNull()
        return when {
            recorded == null || recorded > now || observed == recorded -> "UNKNOWN"
            observed < recorded -> "BEFORE_MOVE_VERIFICATION_RECORD"
            else -> "AFTER_MOVE_VERIFICATION_RECORD"
        }
    }

    private fun probeRoot(scope: Path, expected: String): String = observePath {
        if (scope.toRealPath() != scope) return@observePath "ROOT_PATH_REDIRECTED"
        val attrs = Files.readAttributes(scope, "unix:dev,ino,isDirectory", NOFOLLOW_LINKS)
        if (attrs["isDirectory"] != true) "ROOT_NOT_DIRECTORY"
        else if ("${attrs["dev"]}:${attrs["ino"]}" == expected) "ROOT_IDENTITY_MATCHED"
        else "ROOT_IDENTITY_MISMATCH"
    }

    private fun probePath(scope: Path, relative: Path, expectedDevice: String, expectedSize: Long): String = observePath {
        val path = scope.resolve(relative)
        if (path.toRealPath() != path) return@observePath "PATH_REDIRECTED"
        val attrs = Files.readAttributes(path, "unix:dev,size,isRegularFile", NOFOLLOW_LINKS)
        if (attrs["dev"].toString() != expectedDevice) return@observePath "OTHER_DEVICE"
        if (attrs["isRegularFile"] != true) return@observePath "NOT_REGULAR_FILE"
        if (attrs["size"] != expectedSize) return@observePath "SIZE_DIFFERS"
        "REGULAR_FILE_SIZE_MATCH"
    }

    private inline fun observePath(probe: () -> String): String = try {
        probe()
    } catch (_: NoSuchFileException) {
        "PATH_MISSING"
    } catch (_: AccessDeniedException) {
        "ACCESS_DENIED"
    } catch (_: IOException) {
        "OBSERVATION_UNAVAILABLE"
    } catch (_: UnsupportedOperationException) {
        "OBSERVATION_UNAVAILABLE"
    } catch (_: SecurityException) {
        "ACCESS_DENIED"
    }

    private fun openReadOnly(path: Path): Connection {
        val db = DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath().toUri()}?mode=ro")
        try {
            db.createStatement().use {
                it.execute("PRAGMA query_only=ON")
                it.execute("PRAGMA busy_timeout=1000")
            }
            return db
        } catch (error: SQLException) {
            db.close()
            throw error
        }
    }

    private fun readRows(path: Path): List<Row> = openReadOnly(path).use { db ->
        val columns = db.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info(move_cleanup_attempts)").use { columns ->
                buildSet {
                    while (columns.next()) add(columns.getString("name"))
                }
            }
        }
        val registryEvidence = if ("registry_reconciled_at" in columns) "registry_reconciled_at" else "NULL"
        val destinationOrigin = if ("destination_origin" in columns) "destination_origin" else "NULL"
        db.prepareStatement("""
            SELECT rowid, attempt_id, destination_machine, destination_path, source_sha256, source_size,
                   outcome, finished_at, queue_entry_id, authorized_at, $registryEvidence, $destinationOrigin
            FROM move_cleanup_attempts WHERE rowid > ? ORDER BY rowid LIMIT ?
        """.trimIndent()).use { statement ->
            statement.setLong(1, after)
            statement.setInt(2, limit + 1)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(Row(
                        rows.getLong(1), rows.getString(2), rows.getString(3), rows.getString(4),
                        rows.getString(5), rows.getLong(6), rows.getString(7), rows.getString(8),
                        rows.getString(9), rows.getString(10), rows.getString(11),
                        rows.getString(12),
                    ))
                }
            }
        }
    }

    private fun readRoot(db: Connection): CatalogRoot? =
        db.prepareStatement("SELECT revision, observed_at, withdrawn FROM offline_roots WHERE origin=? AND root=?").use {
            it.setString(1, origin)
            it.setString(2, root)
            it.executeQuery().use { rows ->
                if (rows.next()) CatalogRoot(rows.getLong(1), rows.getString(2), rows.getBoolean(3)) else null
            }
        }

    private fun compare(db: Connection, catalog: CatalogRoot?, row: Row, relative: String, now: Instant): CatalogComparison {
        if (catalog == null) return CatalogComparison("CATALOG_ROOT_UNKNOWN")
        if (catalog.withdrawn) return CatalogComparison("CATALOG_ROOT_WITHDRAWN")
        val verified = runCatching { Instant.parse(row.authorizedAt) }.getOrNull()
        val observed = runCatching { Instant.parse(catalog.observedAt) }.getOrNull()
        if (verified == null || observed == null || verified > now || observed > now || observed == verified) {
            return CatalogComparison("OBSERVATION_ORDER_UNKNOWN")
        }
        if (observed < verified) return CatalogComparison("CATALOG_PRECEDES_VERIFICATION_RECORD")
        return db.prepareStatement("SELECT sha256, size, verified_at FROM offline_locations WHERE origin=? AND root=? AND path=?").use {
            it.setString(1, origin)
            it.setString(2, root)
            it.setString(3, relative)
            it.executeQuery().use result@{ rows ->
                if (!rows.next()) return@result CatalogComparison("MISSING_FROM_PUBLISHED_CATALOG")
                val contentTimestamp = rows.getString(3)
                val contentVerified = runCatching { Instant.parse(contentTimestamp) }.getOrNull()
                val order = when {
                    contentVerified == null || contentVerified > observed || contentVerified == verified -> "UNKNOWN"
                    contentVerified < verified -> "BEFORE_MOVE_VERIFICATION_RECORD"
                    else -> "AFTER_MOVE_VERIFICATION_RECORD"
                }
                val evidence = if (rows.getString(1) == row.sha256 && rows.getLong(2) == row.size) {
                    "MATCHES_PUBLISHED_CATALOG"
                } else "DIFFERS_FROM_PUBLISHED_CATALOG"
                CatalogComparison(evidence, contentTimestamp, order)
            }
        }
    }
}
