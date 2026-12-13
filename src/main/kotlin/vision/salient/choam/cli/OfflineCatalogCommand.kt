package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.long
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.sqlite.ProgressHandler
import vision.salient.sietch.core.ObservationSummary
import vision.salient.sietch.core.ObservationSourceKind
import vision.salient.sietch.core.PublishedObservationValidation
import vision.salient.sietch.core.readPublishedObservationValidation
import java.nio.file.Files
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val MAX_SNAPSHOT_BYTES = 8 * 1024 * 1024
private const val PAGED_CATALOG_FORMAT = 3
private const val MAX_CATALOG_PAGE_BYTES = 1024 * 1024
private const val MAX_CATALOG_PAGES = 4096
private const val MAX_PAGES_PREPARED_PER_PULL = 8
private const val MAX_ROOT_INDEX_BATCHES_PER_CYCLE = 8
private const val MAX_PAGED_CATALOG_BYTES = 512L * 1024 * 1024
internal const val CATALOG_DEFERRED_STATUS = 75
private val enrollmentJson = Json { ignoreUnknownKeys = true }
private val sha256Pattern = Regex("[a-f0-9]{64}")
private const val MAX_SCAN_RECEIPT_BYTES = 1024
private fun SQLException.isIndexContention(): Boolean = (errorCode and 0xff) in setOf(5, 6)

@Serializable
private data class CatalogScanReceipt(
    val origin: String, val root: String, val revision: Long, val digest: String, val observedAt: String, val validatedAt: String,
    val snapshotKind: String? = null,
    val verityFiles: Boolean = false,
)

@Serializable
internal data class SharedLocation(val path: String, val sha256: String, val size: Long, val verifiedAt: String)

@Serializable
private data class SharedCatalog(
    val origin: String,
    val root: String,
    val revision: Long,
    val observedAt: String,
    val withdrawn: Boolean,
    val locations: List<SharedLocation>,
)

@Serializable
private data class SnapshotEnvelope(val format: Int, val digest: String, val payload: String)

@Serializable
private data class PendingCatalogActivation(
    val peer: String, val envelope: SnapshotEnvelope, val scanReceipt: CatalogScanReceipt? = null,
    val initialIndex: Boolean = false,
)

@Serializable
private data class CatalogPageRef(val digest: String, val bytes: Int, val entries: Int)

@Serializable
private data class PagedCatalog(
    val origin: String, val root: String, val revision: Long, val observedAt: String,
    val count: Int, val pages: List<CatalogPageRef>,
)

@Serializable
private data class CatalogDelta(
    val origin: String,
    val root: String,
    val baseRevision: Long,
    val baseDigest: String,
    val revision: Long,
    val snapshotDigest: String,
    val observedAt: String,
    val withdrawn: Boolean,
    val removed: List<String>,
    val changed: List<SharedLocation>,
)

@Serializable
private data class SharedEnrollment(val format: Int, val originId: String, val rootId: String)

@Serializable
private data class LocalCatalogPublication(val observationIdentity: String, val sharedDigest: String)

internal fun catalogObservationIdentity(path: Path): String? = try {
    val attributes = Files.readAttributes(path, "unix:dev,ino,ctime,lastModifiedTime,size,isRegularFile", NOFOLLOW_LINKS)
    if (attributes["isRegularFile"] != true) null else {
        listOf("dev", "ino", "ctime", "lastModifiedTime", "size").joinToString(":") { attributes.getValue(it).toString() }
    }
} catch (_: java.io.IOException) {
    null
} catch (_: UnsupportedOperationException) {
    null
}

class OfflineCatalogCommand : CliktCommand(name = "offline-catalog") {
    init { subcommands(PublishCatalog(), PullCatalog(), OfflineMaintenanceCommand(), OfflineReconcileCommand()) }
    override fun run() = Unit
}

private class PublishCatalog : CliktCommand(name = "publish") {
    private val enrollment by argument()
    private val index by argument()
    private val withdraw by option("--withdraw").flag()
    private val maxSeconds by option("--max-seconds", help = "Time allowance for scheduled publication").long()
    private var deadline: Long? = null

    override fun run() {
        deadline = maxSeconds?.let {
            require(it in 1..300)
            System.nanoTime() + TimeUnit.SECONDS.toNanos(it)
        }
        try {
            val enrollmentPath = Path.of(enrollment).toAbsolutePath()
            val scope = enrollmentJson.decodeFromString<SharedEnrollment>(readBounded(enrollmentPath))
            require(scope.format == 1)
            checkUuid(scope.originId)
            checkUuid(scope.rootId)
            val observationPath = enrollmentPath.parent.resolve(scope.rootId).resolve("observation.json")
            val observationIdentity = catalogObservationIdentity(observationPath)
            openCatalogObservation(observationPath, ::checkPublishTime).use { local ->
                val summary = ObservationSummary(local.originId, local.rootId, local.revision, local.observedAt, local.count)
                publish(local, scope, observationPath, observationIdentity,
                    if (withdraw) null else readPublishedObservationValidation(observationPath, summary))
            }
        } catch (failure: SQLException) {
            // Match the primary SQLite result code, including extended busy/locked results.
            if (!failure.isIndexContention()) throw failure
            throw CliktError("Catalog index is busy. Publication deferred.", statusCode = CATALOG_DEFERRED_STATUS)
        } catch (failure: FileSystemException) {
            if (failure !is AccessDeniedException &&
                failure.reason !in setOf("Permission denied", "Operation not permitted")
            ) throw failure
            throw CliktError("Catalog publication requires access to its enrollment, observation and index.", statusCode = 77)
        }
    }

    private fun checkPublishTime() {
        if (deadline?.let { System.nanoTime() - it >= 0 } == true) {
            throw CliktError("Catalog publication deferred at its time budget.", statusCode = CATALOG_DEFERRED_STATUS)
        }
    }

    private fun installFirstLocalIndex(
        indexPath: Path, directory: Path, manifest: PagedCatalog, digest: String, receipt: CatalogScanReceipt?,
    ): Boolean {
        if (deadline == null || !Files.notExists(indexPath, NOFOLLOW_LINKS)) return false
        val stage = catalogPageStage(indexPath)
        Files.createDirectories(stage)
        require(Files.isDirectory(stage, NOFOLLOW_LINKS))
        Files.setPosixFilePermissions(stage, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        val name = "${manifest.root}.local-seed.$digest.db"
        val fallback = stage.resolve("${manifest.root}.local-seed-fallback")
        if (Files.isRegularFile(fallback, NOFOLLOW_LINKS) && readBounded(fallback) == digest) return false
        val seed = stage.resolve(name)
        retireSupersededPreparation(stage, manifest.root, name, kind = "local-seed")
        if (!prepareInitialCatalog(seed, directory, manifest, digest, receipt, ::checkPublishTime, peer = false)) {
            throw CliktError("First local catalog index is still being staged.", statusCode = CATALOG_DEFERRED_STATUS)
        }
        checkPublishTime()
        if (installInitialCatalog(indexPath, seed)) return true
        writePublication(fallback, digest)
        discardInitialCatalogStage(seed)
        return false
    }

    private fun activateLocalPages(
        indexPath: Path, directory: Path, manifest: PagedCatalog, digest: String, receipt: CatalogScanReceipt?,
    ) {
        if (installFirstLocalIndex(indexPath, directory, manifest, digest, receipt)) return
        val stage = catalogPageStage(indexPath)
        Files.createDirectories(stage)
        require(Files.isDirectory(stage, NOFOLLOW_LINKS))
        Files.setPosixFilePermissions(stage, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        // The publication lock serializes this stage. Peer pulls use a separate stage name and lock.
        val name = "${manifest.root}.local-prepared.$digest.db"
        val prepared = stage.resolve(name)
        retireSupersededPreparation(stage, manifest.root, name, kind = "local-prepared")
        val pages = prepareCatalogPages(prepared, directory, manifest, digest, ::checkPublishTime, discardInvalid = false)
        if (pages < manifest.pages.size) throw CliktError(
            "Prepared $pages/${manifest.pages.size} local catalog pages. Active revision preserved.",
            statusCode = CATALOG_DEFERRED_STATUS,
        )
        activateVerifiedPages(indexPath, manifest, digest, prepared, deadline, ::checkPublishTime) { db ->
            if (receipt != null) recordCatalogFreshness(db, receipt, Instant.parse(receipt.validatedAt), peer = false)
        }
        Files.deleteIfExists(prepared)
    }

    private fun publish(
        local: CatalogObservation, scope: SharedEnrollment, observationPath: Path,
        observationIdentity: String?, validation: PublishedObservationValidation?,
    ) {
        require(local.originId == scope.originId && local.rootId == scope.rootId)
        val directory = Path.of(System.getProperty("user.home"), ".sietch", "shared")
        Files.createDirectories(directory)
        val path = directory.resolve("${local.rootId}.json")
        val localReceipt = observationPath.resolveSibling("choam-publication-receipt.json")
        val packingPath = observationPath.resolveSibling("choam-page-packing.json")
        fun rememberPublication(digest: String) {
            if (withdraw || observationIdentity == null || catalogObservationIdentity(observationPath) != observationIdentity) return
            writePublication(localReceipt, Json.encodeToString(LocalCatalogPublication.serializer(), LocalCatalogPublication(observationIdentity, digest)))
        }
        fun scanReceipt(digest: String): CatalogScanReceipt? = validation?.let {
            CatalogScanReceipt(
                local.originId, local.rootId, local.revision, digest, local.observedAt,
                it.validatedAt.toString(), it.snapshotKind?.name, it.verityFiles,
            )
        }
        fun saveLocalReceipt(digest: String): (Connection) -> Unit {
            val receipt = scanReceipt(digest)
            return { db ->
                if (receipt != null) recordCatalogFreshness(db, receipt, requireNotNull(validation).validatedAt, peer = false)
            }
        }
        fun publishFreshness(digest: String, refreshIndex: Boolean = false) {
            val receipt = scanReceipt(digest) ?: return
            if (refreshIndex) {
                recordCatalogFreshness(Path.of(index), receipt, requireNotNull(validation).validatedAt, peer = false)
            }
            val scanPath = directory.resolve("${local.rootId}.scan")
            val content = Json.encodeToString(CatalogScanReceipt.serializer(), receipt)
            if (Files.notExists(scanPath) || Files.size(scanPath) != content.length.toLong() || readBounded(scanPath) != content) {
                writePublication(scanPath, content)
            }
        }
        java.nio.channels.FileChannel.open(
            directory.resolve("${local.rootId}.lock"),
            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE,
        ).use { channel ->
            channel.lock().use {
                val publishedEnvelope = if (Files.exists(path)) decodeEnvelope(readBounded(path)) else null
                val previousPages = publishedEnvelope?.takeIf { it.format == PAGED_CATALOG_FORMAT }
                    ?.let(::decodePagedCatalog)
                val previous = previousPages?.header() ?: publishedEnvelope?.let(::decodeSnapshotEnvelope)
                require(previous == null || previous.origin == local.originId && previous.root == local.rootId)
                if (previous?.withdrawn == true) {
                    require(withdraw) { "Withdrawn roots must be enrolled under a new root ID" }
                    val digest = requireNotNull(publishedEnvelope).digest
                    activateSnapshot(Path.of(index), previous, digest)
                    reapRetiredCatalogRows(Path.of(index), previous.origin, previous.root)
                    writePublication(directory.resolve("${previous.root}.head"), "${previous.revision} $digest")
                    return
                }
                val revision = if (withdraw) Math.addExact(maxOf(local.revision, previous?.revision ?: 0L), 1L)
                    else local.revision
                val header = SharedCatalog(
                    local.originId, local.rootId, revision,
                    if (withdraw) Instant.now().toString() else local.observedAt, withdraw, emptyList(),
                )
                validate(header)
                val count = if (withdraw) 0 else local.count
                val locations = if (withdraw) emptySequence() else local.locations()
                if (previous != null && previous.revision >= revision) {
                    val publishedCount = previousPages?.count ?: previous.locations.size
                    require(previous.copy(locations = emptyList()) == header && publishedCount == count) {
                        "Publication would overwrite a current revision"
                    }
                    val existingDigest = requireNotNull(publishedEnvelope).digest
                    val saved = if (observationIdentity == null || !Files.isRegularFile(localReceipt, NOFOLLOW_LINKS)) null else {
                        runCatching {
                            Files.newInputStream(localReceipt, NOFOLLOW_LINKS).use { input ->
                                val bytes = input.readNBytes(4097)
                                if (bytes.size > 4096) null else Json.decodeFromString<LocalCatalogPublication>(bytes.decodeToString())
                            }
                        }.getOrNull()
                    }
                    val publicationMatches = saved != null && saved.observationIdentity == observationIdentity &&
                        saved.sharedDigest == existingDigest && catalogObservationIdentity(observationPath) == observationIdentity
                    val localIndex = Path.of(index)
                    val active = readCursor(localIndex, header.origin, header.root)
                    if (!publicationMatches) {
                        val publishedLocations = previousPages?.let { pagedLocations(it, directory) }
                            ?: previous.locations.asSequence()
                        val observed = locations.iterator()
                        var compared = 0
                        for (published in publishedLocations) {
                            checkPublishTime()
                            require(observed.hasNext() && published == observed.next()) {
                                "Publication would overwrite a current revision"
                            }
                            compared++
                        }
                        require(compared == count && !observed.hasNext()) { "Published and observed row counts differ" }
                        rememberPublication(existingDigest)
                    }
                    val alreadyActive = active == CatalogCursor(revision, existingDigest, false)
                    if (!alreadyActive) {
                        val replay = if (previousPages != null && active != null) {
                            readPublishedPagedDelta(directory, header, existingDigest, active)
                        } else null
                        if (replay != null) {
                            activateDelta(localIndex, replay, deadline, saveLocalReceipt(existingDigest))
                        } else if (previousPages != null) {
                            activateLocalPages(localIndex, directory, previousPages, existingDigest, scanReceipt(existingDigest))
                        } else {
                            activateSnapshot(localIndex, header, existingDigest, locations, count, deadline = deadline,
                                beforeCommit = saveLocalReceipt(existingDigest))
                        }
                    } else {
                        reapRetiredCatalogRows(localIndex, header.origin, header.root)
                    }
                    publishFreshness(existingDigest, refreshIndex = alreadyActive)
                    val head = directory.resolve("${header.root}.head")
                    val expected = "$revision $existingDigest"
                    if (Files.notExists(head) || Files.size(head) != expected.length.toLong() ||
                        readBounded(head) != expected
                    ) {
                        writePublication(head, expected)
                    }
                    echo("Catalog unchanged at revision $revision")
                    return
                }
                val packing = if (withdraw) null else readPackingProgress(packingPath, observationIdentity)
                val snapshot = if (packing != null) null else try {
                    legacyCatalog(header, locations, count, ::checkPublishTime)
                } catch (deferred: CliktError) {
                    if (!withdraw && observationIdentity != null && deferred.statusCode == CATALOG_DEFERRED_STATUS) {
                        savePackingProgress(packingPath, CatalogPackingProgress(observationIdentity, true, null, emptyList()))
                    }
                    throw deferred
                }
                val payload = snapshot?.let { Json.encodeToString(SharedCatalog.serializer(), it) }
                val envelope = payload?.let { encodeEnvelope(1, it) }
                if (snapshot == null || payload == null || envelope == null || envelope.toByteArray().size > MAX_SNAPSHOT_BYTES) {
                    val paged = publishPages(directory, header, local, observationIdentity, packingPath, packing, ::checkPublishTime)
                    val published = decodeEnvelope(paged)
                    val manifest = decodePagedCatalog(published)
                    val delta = previousPages?.let {
                        createPagedDelta(directory, it, requireNotNull(publishedEnvelope).digest, manifest, published.digest)
                    }
                    val encodedDelta = delta?.let { encodeEnvelope(2, Json.encodeToString(CatalogDelta.serializer(), it)) }
                    val incremental = delta?.takeIf { encodedDelta != null && encodedDelta.toByteArray().size <= 1024 * 1024 }
                    if (incremental != null) {
                        val name = pagedDeltaName(header.root, incremental.baseRevision, incremental.baseDigest)
                        writePublication(directory.resolve(name), requireNotNull(encodedDelta))
                    } else if (previous != null && revision - previous.revision == 1L) {
                        val name = pagedDeltaName(header.root, previous.revision, requireNotNull(publishedEnvelope).digest)
                        Files.deleteIfExists(directory.resolve(name))
                    }
                    if (previous != null && revision - previous.revision == 1L) {
                        Files.deleteIfExists(directory.resolve("${header.root}.${previous.revision}.delta"))
                    }
                    val pagedDigest = published.digest
                    rememberPublication(pagedDigest)
                    writePublication(path, paged)
                    Files.deleteIfExists(packingPath)
                    writePublication(directory.resolve("${header.root}.head"), "$revision $pagedDigest")
                    pruneDeltas(directory, header.root, revision)
                    prunePublishedPages(directory, header.root, publishedEnvelope, published)
                    val localIndex = Path.of(index)
                    if (incremental != null && readCursor(localIndex, header.origin, header.root) ==
                        CatalogCursor(incremental.baseRevision, incremental.baseDigest, false)
                    ) {
                        activateDelta(localIndex, incremental, deadline, saveLocalReceipt(pagedDigest))
                    } else {
                        activateLocalPages(localIndex, directory, manifest, pagedDigest, scanReceipt(pagedDigest))
                    }
                    publishFreshness(pagedDigest)
                    echo("Published paged catalog revision $revision")
                    return
                }
                val delta = previous?.takeIf { !snapshot.withdrawn && publishedEnvelope?.format == 1 }
                    ?.let { createDelta(it, snapshot, digest(payload)) }
                if (delta != null) {
                    val encoded = encodeEnvelope(2, Json.encodeToString(CatalogDelta.serializer(), delta))
                    if (encoded.toByteArray().size < envelope.toByteArray().size) {
                        writePublication(directory.resolve("${snapshot.root}.${delta.baseRevision}.delta"), encoded)
                    }
                }
                val snapshotDigest = digest(payload)
                rememberPublication(snapshotDigest)
                writePublication(path, envelope)
                Files.deleteIfExists(packingPath)
                writePublication(directory.resolve("${snapshot.root}.head"), "$revision $snapshotDigest")
                pruneDeltas(directory, snapshot.root, revision)
                prunePublishedPages(directory, snapshot.root, publishedEnvelope, null)
                val localIndex = Path.of(index)
                if (delta != null && readCursor(localIndex, snapshot.origin, snapshot.root) ==
                    CatalogCursor(delta.baseRevision, delta.baseDigest, false)
                ) {
                    val changed = activateDelta(localIndex, delta, deadline, saveLocalReceipt(snapshotDigest))
                    echo("Changed $changed local locations")
                } else {
                    activateSnapshot(localIndex, snapshot, snapshotDigest, deadline = deadline,
                        beforeCommit = saveLocalReceipt(snapshotDigest))
                }
                if (snapshot.withdrawn) reapRetiredCatalogRows(localIndex, snapshot.origin, snapshot.root)
                publishFreshness(snapshotDigest)
                echo("Published revision $revision")
            }
        }
    }
}

private fun recordCatalogFreshness(path: Path, receipt: CatalogScanReceipt, validatedAt: Instant, peer: Boolean) {
    DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->
        db.autoCommit = false
        db.createStatement().use { it.execute("PRAGMA busy_timeout=3000") }
        recordCatalogFreshness(db, receipt, validatedAt, peer)
        db.commit()
    }
}

private fun recordCatalogFreshness(db: Connection, receipt: CatalogScanReceipt, validatedAt: Instant, peer: Boolean) =
    db.run {
        createStatement().use { statement ->
            statement.executeUpdate("""
                CREATE TABLE IF NOT EXISTS offline_scan_receipts (
                    origin TEXT NOT NULL, root TEXT NOT NULL, revision INTEGER NOT NULL,
                    recorded_at TEXT NOT NULL, digest TEXT NOT NULL,
                    peer INTEGER NOT NULL CHECK(peer IN (0, 1)), validated_at_ms INTEGER NOT NULL,
                    PRIMARY KEY(origin, root, peer)
                )
            """.trimIndent())
            statement.executeUpdate("""
                CREATE TABLE IF NOT EXISTS offline_scan_snapshot_kinds (
                    origin TEXT NOT NULL, root TEXT NOT NULL, peer INTEGER NOT NULL,
                    digest TEXT NOT NULL, validated_at_ms INTEGER NOT NULL, snapshot_kind TEXT NOT NULL,
                    PRIMARY KEY(origin, root, peer)
                )
            """.trimIndent())
        }
        db.prepareStatement("""
            INSERT INTO offline_scan_receipts(origin, root, revision, recorded_at, digest, peer, validated_at_ms)
            SELECT origin, root, revision, observed_at, digest, ?, ? FROM offline_roots
            WHERE origin=? AND root=? AND revision=? AND observed_at=? AND withdrawn=0 AND digest=?
            ON CONFLICT(origin, root, peer) DO UPDATE SET revision=excluded.revision, recorded_at=excluded.recorded_at,
                digest=excluded.digest,
                validated_at_ms=excluded.validated_at_ms
            WHERE offline_scan_receipts.revision <> excluded.revision OR
                  offline_scan_receipts.recorded_at <> excluded.recorded_at OR
                  offline_scan_receipts.digest <> excluded.digest OR
                  offline_scan_receipts.validated_at_ms < excluded.validated_at_ms
        """.trimIndent()).use {
            it.setInt(1, if (peer) 1 else 0)
            it.setLong(2, validatedAt.toEpochMilli())
            it.setString(3, receipt.origin)
            it.setString(4, receipt.root)
            it.setLong(5, receipt.revision)
            it.setString(6, receipt.observedAt)
            it.setString(7, receipt.digest)
            it.executeUpdate()
        }
        // This relation carries the validation label for an exact receipt.
        // A real snapshot takes precedence over sealed files on a live root.
        val validationKind = ObservationSourceKind.entries.firstOrNull { it.name == receipt.snapshotKind }?.name
            ?: "FS_VERITY_FILES".takeIf { receipt.verityFiles }
        if (validationKind != null) {
            db.prepareStatement("""
                INSERT INTO offline_scan_snapshot_kinds(origin, root, peer, digest, validated_at_ms, snapshot_kind)
                SELECT origin, root, peer, digest, validated_at_ms, ? FROM offline_scan_receipts
                WHERE origin=? AND root=? AND peer=? AND digest=? AND validated_at_ms=?
                ON CONFLICT(origin, root, peer) DO UPDATE SET digest=excluded.digest,
                    validated_at_ms=excluded.validated_at_ms, snapshot_kind=excluded.snapshot_kind
            """.trimIndent()).use {
                it.setString(1, validationKind)
                it.setString(2, receipt.origin)
                it.setString(3, receipt.root)
                it.setInt(4, if (peer) 1 else 0)
                it.setString(5, receipt.digest)
                it.setLong(6, validatedAt.toEpochMilli())
                it.executeUpdate()
            }
        }
    }

private class PullCatalog : CliktCommand(name = "pull") {
    private val peer by argument()
    private val expectedOrigin by argument()
    private val expectedRoot by argument()
    private val index by argument()
    private val sshConfig by option("--ssh-config", help = "Private OpenSSH configuration for this exchange")
    private val maxSeconds by option("--max-seconds", help = "Time budget for a scheduled pull").long()
    private val preparedOnly by option("--prepared-only", help = "Retry a staged catalog locally without connecting to its peer").flag()
    private val recheckPeerNextCycle by option(
        "--recheck-peer-next-cycle", help = "After one local-only retry, permit the next maintenance cycle to recheck the peer",
    ).flag()
    private var deadline: Long? = null

    private fun checkPullTime() {
        if (deadline?.let { System.nanoTime() - it >= 0 } == true) throw catalogPullDeferred()
    }

    override fun run() {
        deadline = maxSeconds?.let {
            require(it in 1..300) { "Pull time budget must be between 1 and 300 seconds" }
            System.nanoTime() + TimeUnit.SECONDS.toNanos(it)
        }
        require(peer.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.@-]*"))) { "Invalid SSH destination" }
        require(!recheckPeerNextCycle || preparedOnly) { "Peer recheck scheduling requires --prepared-only" }
        checkUuid(expectedOrigin)
        checkUuid(expectedRoot)
        val localIndex = Path.of(index)
        if ((deadline != null || preparedOnly) && resumePreparedActivation(localIndex)) return
        if (preparedOnly) throw CliktError("No prepared catalog is ready for local activation.", statusCode = CATALOG_DEFERRED_STATUS)
        val current = readCursor(localIndex, expectedOrigin, expectedRoot)
        val base = "\"\$HOME/.sietch/shared/$expectedRoot"
        val remote = if (current == null) {
            "nice -n 19 /bin/cat ${base}.json\""
        } else {
            val localRevision = current.revision
            val next = Math.addExact(localRevision, 1L)
            require(current.digest.matches(sha256Pattern))
            val exactDelta = "\"\$HOME/.sietch/shared/${pagedDeltaName(expectedRoot, localRevision, current.digest)}\""
            "head=''; if test -r ${base}.head\"; then head=\$(nice -n 19 /bin/cat ${base}.head\"); fi; " +
                "case \"\$head\" in " +
                "'$localRevision ${current.digest}') printf 'unchanged';; " +
                "'$next '*) if test -r $exactDelta; then nice -n 19 /bin/cat $exactDelta; " +
                "elif test -r ${base}.$localRevision.delta\"; then nice -n 19 /bin/cat ${base}.$localRevision.delta\"; " +
                "else nice -n 19 /bin/cat ${base}.json\"; fi;; " +
                "*) nice -n 19 /bin/cat ${base}.json\";; esac"
        }
        val prefix = "scan=''; if test -f ${base}.scan\"; then scan=\$(nice -n 19 /usr/bin/head -c ${MAX_SCAN_RECEIPT_BYTES + 1} ${base}.scan\" | /usr/bin/tr '\\n\\r' '  '); fi; " +
            "printf '%s\\n' \"\$scan\"; "
        val bytes = fetch(prefix + remote, MAX_SNAPSHOT_BYTES + MAX_SCAN_RECEIPT_BYTES + 2)
        val separator = bytes.indexOf('\n'.code.toByte())
        require(separator in 0..(MAX_SCAN_RECEIPT_BYTES + 1)) { "Invalid catalog scan receipt framing" }
        val payload = bytes.copyOfRange(separator + 1, bytes.size)
        require(payload.size <= MAX_SNAPSHOT_BYTES)
        val receipt = if (separator in 1..MAX_SCAN_RECEIPT_BYTES) {
            runCatching {
                enrollmentJson.decodeFromString<CatalogScanReceipt>(bytes.decodeToString(0, separator, throwOnInvalidSequence = true))
            }.getOrNull()?.takeIf { peerReceiptTime(it) != null }
        } else null
        val activatedWithReceipt = applyResponse(localIndex, current, payload, bytes.size, receipt)
        if (!activatedWithReceipt && receipt != null) {
            peerReceiptTime(receipt)?.let { recordCatalogFreshness(localIndex, receipt, it, peer = true) }
        }
    }

    private fun peerReceiptTime(receipt: CatalogScanReceipt): Instant? {
        if (receipt.origin != expectedOrigin || receipt.root != expectedRoot ||
            receipt.revision <= 0 || !receipt.digest.matches(sha256Pattern)
        ) return null
        return runCatching { Instant.parse(receipt.validatedAt) }.getOrNull()
            ?.takeIf { it > Instant.EPOCH && !it.isAfter(Instant.now()) }
    }

    private fun activateReceipt(receipt: CatalogScanReceipt?, revision: Long, digest: String): (Connection) -> Unit {
        val matching = receipt?.takeIf { it.revision == revision && it.digest == digest }
        val time = matching?.let(::peerReceiptTime)
        return { db ->
            if (matching != null && time != null) recordCatalogFreshness(db, matching, time, peer = true)
        }
    }

    private fun applyResponse(
        localIndex: Path, current: CatalogCursor?, bytes: ByteArray, receivedBytes: Int, receipt: CatalogScanReceipt?,
    ): Boolean {
        val response = bytes.decodeToString(throwOnInvalidSequence = true)
        if (response == "unchanged" && current != null) {
            reapRetiredCatalogRows(localIndex, expectedOrigin, expectedRoot)
            echo("Local index unchanged at revision ${current.revision}, received $receivedBytes bytes")
            return false
        }
        val envelope = decodeEnvelope(response)
        if (envelope.format == 2) {
            val delta = Json.decodeFromString<CatalogDelta>(envelope.payload)
            require(delta.origin == expectedOrigin && delta.root == expectedRoot) { "Delta outside enrolled scope" }
            val rowsChanged = activateDelta(localIndex, delta, deadline,
                activateReceipt(receipt, delta.revision, delta.snapshotDigest))
            echo("Local index at revision ${delta.revision}, received $receivedBytes bytes, changed $rowsChanged locations")
            return true
        }
        if (envelope.format == PAGED_CATALOG_FORMAT) {
            val manifest = decodePagedCatalog(envelope)
            require(manifest.origin == expectedOrigin && manifest.root == expectedRoot) { "Manifest outside enrolled scope" }
            if (current != null && current.revision == manifest.revision && current.digest == envelope.digest) {
                reapRetiredCatalogRows(localIndex, expectedOrigin, expectedRoot)
                echo("Local index unchanged at revision ${current.revision}")
                return false
            }
            require(current == null || !current.withdrawn && manifest.revision > current.revision) {
                "Stale, conflicting, or withdrawn paged snapshot"
            }
            pullPages(localIndex, manifest, envelope, receivedBytes, receipt)
            return true
        }
        val snapshot = decodeSnapshotEnvelope(envelope)
        require(snapshot.origin == expectedOrigin && snapshot.root == expectedRoot) { "Snapshot outside enrolled scope" }
        activateSnapshot(localIndex, snapshot, envelope.digest, deadline = deadline,
            beforeCommit = activateReceipt(receipt, snapshot.revision, envelope.digest))
        echo("Local index at revision ${snapshot.revision}, received $receivedBytes bytes (snapshot)")
        return true
    }

    private fun fetch(remote: String, limit: Int): ByteArray {
        checkPullTime()
        val command = mutableListOf("/usr/bin/ssh")
        sshConfig?.let { command.addAll(listOf("-F", Path.of(it).toAbsolutePath().toString())) }
        command.addAll(listOf(
            "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes", "-o", "ClearAllForwardings=yes",
            "-o", "ConnectTimeout=5", "-o", "ServerAliveInterval=5", "-o", "ServerAliveCountMax=2", peer,
            remote,
        ))
        val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val timer = java.util.Timer(true)
        timer.schedule(object : java.util.TimerTask() {
            override fun run() { process.destroyForcibly() }
        }, deadline?.let { TimeUnit.NANOSECONDS.toMillis(it - System.nanoTime()).coerceIn(1, 30_000) } ?: 30_000)
        val bytes = try {
            val received = process.inputStream.use { it.readNBytes(limit + 1) }
            require(received.size <= limit)
            val waitMillis = deadline?.let { TimeUnit.NANOSECONDS.toMillis(it - System.nanoTime()).coerceIn(1, 2_000) } ?: 2_000L
            val completed = process.waitFor(waitMillis, TimeUnit.MILLISECONDS)
            check(completed && process.exitValue() == 0) { "Snapshot SSH read failed" }
            checkPullTime()
            received
        } finally {
            timer.cancel()
            if (process.isAlive) process.destroyForcibly()
        }
        return bytes
    }

    private fun resumePreparedActivation(indexPath: Path): Boolean {
        val stage = catalogPageStage(indexPath)
        val marker = stage.resolve("$expectedRoot.ready.json")
        if (!Files.isDirectory(stage, NOFOLLOW_LINKS) || !Files.isRegularFile(marker, NOFOLLOW_LINKS)) return false
        java.nio.channels.FileChannel.open(stage.resolve("$expectedRoot.lock"),
            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { channel ->
            channel.lock().use {
                if (!Files.isRegularFile(marker, NOFOLLOW_LINKS)) return false
                val pending = runCatching { Json.decodeFromString<PendingCatalogActivation>(readBounded(marker)) }.getOrNull()
                val envelope = pending?.envelope
                val manifest = envelope?.takeIf { it.digest == digest(it.payload) }
                    ?.let { runCatching { decodePagedCatalog(it) }.getOrNull() }
                if (pending == null || envelope == null || manifest == null) {
                    Files.deleteIfExists(marker)
                    return false
                }
                val kind = if (pending.initialIndex) "seed" else "prepared"
                val preparedIndex = stage.resolve("$expectedRoot.$kind.${envelope.digest}.db")
                if (pending.peer != peer || manifest.origin != expectedOrigin || manifest.root != expectedRoot ||
                    !Files.isRegularFile(preparedIndex, NOFOLLOW_LINKS)
                ) {
                    Files.deleteIfExists(marker)
                    return false
                }
                if (pending.initialIndex) {
                    checkPullTime()
                    if (Files.notExists(indexPath, NOFOLLOW_LINKS) &&
                        readCursor(preparedIndex, expectedOrigin, expectedRoot) == CatalogCursor(manifest.revision, envelope.digest, false) &&
                        installInitialCatalog(indexPath, preparedIndex)
                    ) {
                        Files.deleteIfExists(marker)
                        echo("Resumed installation of initial catalog revision ${manifest.revision}")
                        return true
                    }
                    abandonInitialCatalog(stage, expectedRoot, envelope.digest, preparedIndex, marker)
                    return false
                }
                val current = try {
                    readCursor(indexPath, expectedOrigin, expectedRoot)
                } catch (failure: SQLException) {
                    if (!failure.isIndexContention()) throw failure
                    throw CliktError("Catalog index is busy. Prepared activation retained.", statusCode = CATALOG_DEFERRED_STATUS)
                }
                if (current != null && (current.withdrawn || current.revision >= manifest.revision)) {
                    Files.deleteIfExists(marker)
                    return false
                }
                // Scheduled retries give the next cycle a chance to observe
                // a new manifest or a withdrawal. Explicit offline retries
                // can keep advancing verified work without transport.
                val retainOnDeferral = preparedOnly && !recheckPeerNextCycle
                if (!retainOnDeferral) Files.deleteIfExists(marker)
                try {
                    activatePrepared(indexPath, manifest, envelope.digest, preparedIndex, marker, pending.scanReceipt)
                } catch (failure: Exception) {
                    if (retainOnDeferral && (failure !is CliktError || failure.statusCode != CATALOG_DEFERRED_STATUS)) {
                        runCatching { Files.deleteIfExists(marker) }.exceptionOrNull()?.let(failure::addSuppressed)
                    }
                    throw failure
                }
                echo("Resumed local activation of catalog revision ${manifest.revision}")
                return true
            }
        }
    }

    private fun activatePrepared(
        indexPath: Path, manifest: PagedCatalog, digest: String, preparedIndex: Path,
        marker: Path, receipt: CatalogScanReceipt?,
    ) {
        try {
            activateVerifiedPages(indexPath, manifest, digest, preparedIndex, deadline, ::checkPullTime,
                activateReceipt(receipt, manifest.revision, digest))
        } catch (failure: SQLException) {
            if (!failure.isIndexContention()) throw failure
            throw CliktError("Catalog index is busy. Verified pages retained.", statusCode = CATALOG_DEFERRED_STATUS)
        }
        Files.deleteIfExists(marker)
        Files.deleteIfExists(preparedIndex)
    }

    private fun pullPages(
        indexPath: Path, manifest: PagedCatalog, envelope: SnapshotEnvelope, manifestBytes: Int, receipt: CatalogScanReceipt?,
    ) {
        val manifestDigest = envelope.digest
        val stage = catalogPageStage(indexPath)
        Files.createDirectories(stage)
        require(Files.isDirectory(stage, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        Files.setPosixFilePermissions(stage, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        val root = manifest.root
        java.nio.channels.FileChannel.open(
            stage.resolve("$root.lock"),
            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE,
            NOFOLLOW_LINKS,
        ).use { channel ->
            channel.lock().use {
                val preparedIndex = stage.resolve("$root.prepared.$manifestDigest.db")
                val marker = stage.resolve("$root.ready.json")
                fun finishPreparation(receivedBytes: Int) {
                    val pending = PendingCatalogActivation(peer, envelope, receipt)
                    writePublication(marker, Json.encodeToString(PendingCatalogActivation.serializer(), pending))
                    activatePrepared(indexPath, manifest, manifestDigest, preparedIndex, marker, receipt)
                    echo("Local index at revision ${manifest.revision}, received $receivedBytes bytes (paged snapshot)")
                }
                // A peer recheck can return the same manifest after a local-only retry.
                // The verified SQLite stage can outlive both that retry and its page cache.
                checkPullTime()
                if (Files.isRegularFile(preparedIndex, NOFOLLOW_LINKS)) {
                    val ready = try {
                        DriverManager.getConnection("jdbc:sqlite:${preparedIndex.toAbsolutePath().toUri()}?mode=ro").use {
                            hasCompletePreparedRows(it, manifest, manifestDigest)
                        }
                    } catch (failure: SQLException) {
                        if (!failure.isIndexContention()) throw failure
                        throw CliktError("Catalog preparation is busy.", statusCode = CATALOG_DEFERRED_STATUS)
                    }
                    if (ready) {
                        finishPreparation(manifestBytes)
                        return
                    }
                }
                val seed = stage.resolve("$root.seed.$manifestDigest.db")
                val cacheHead = stage.resolve("$root.cache-head")
                if (!Files.isRegularFile(cacheHead, NOFOLLOW_LINKS) || readBounded(cacheHead) != manifestDigest) {
                    retireSupersededPreparation(stage, root, preparedIndex.fileName.toString())
                    retireSupersededPreparation(stage, root, seed.fileName.toString(), kind = "seed")
                    val wanted = manifest.pages.map { pageName(root, it.digest) }.toSet()
                    Files.newDirectoryStream(stage, "$root.page.*.json").use { paths ->
                        paths.filter { it.fileName.toString() !in wanted }.forEach { Files.delete(it) }
                    }
                    writePublication(cacheHead, manifestDigest)
                }
                val fallback = stage.resolve("$root.seed-fallback")
                val useSeed = Files.notExists(indexPath, NOFOLLOW_LINKS) &&
                    (!Files.isRegularFile(fallback, NOFOLLOW_LINKS) || readBounded(fallback) != manifestDigest)
                val prepared = try {
                    preparedPageOffset(if (useSeed) seed else preparedIndex, manifest, manifestDigest, useSeed)
                } catch (failure: SQLException) {
                    if (!failure.isIndexContention()) throw failure
                    throw CliktError("Catalog preparation is busy.", statusCode = CATALOG_DEFERRED_STATUS)
                }
                var fetched = 0
                var totalBytes = manifestBytes
                val candidates = manifest.pages.asSequence().drop(prepared).take(MAX_PAGES_PREPARED_PER_PULL)
                for ((offset, page) in candidates.withIndex()) {
                    checkPullTime()
                    val name = pageName(root, page.digest)
                    val path = stage.resolve(name)
                    // This only counts downloaded candidates. Preparation verifies every page digest.
                    val alreadyStaged = Files.isRegularFile(path, NOFOLLOW_LINKS) &&
                        Files.size(path) == page.bytes.toLong()
                    if (alreadyStaged) continue
                    // Commit the cached prefix before starting network work that could consume
                    // the rest of this cycle. Only fetch when there is no prefix to prepare.
                    if (fetched == 0 && offset > 0) break
                    if (fetched >= 4 || totalBytes + page.bytes > MAX_SNAPSHOT_BYTES) break
                    val received = fetch("nice -n 19 /bin/cat \"\$HOME/.sietch/shared/$name\"", page.bytes)
                    val payload = received.decodeToString(throwOnInvalidSequence = true)
                    decodePage(page, payload)
                    writePublication(path, payload)
                    totalBytes += received.size
                    fetched++
                }
                if (useSeed) {
                    val ready = prepareInitialCatalog(seed, stage, manifest, manifestDigest, receipt, ::checkPullTime)
                    if (!ready) throw CliktError("Initial catalog index is still being staged. Received $totalBytes bytes.",
                        statusCode = CATALOG_DEFERRED_STATUS)
                    val pending = PendingCatalogActivation(peer, envelope, receipt, initialIndex = true)
                    writePublication(marker, Json.encodeToString(PendingCatalogActivation.serializer(), pending))
                    checkPullTime()
                    if (installInitialCatalog(indexPath, seed)) {
                        Files.deleteIfExists(marker)
                        echo("Local index at revision ${manifest.revision}, received $totalBytes bytes (initial paged catalog)")
                        return
                    }
                    abandonInitialCatalog(stage, root, manifestDigest, seed, marker)
                }
                Files.deleteIfExists(seed)
                val preparedPages = prepareCatalogPages(preparedIndex, stage, manifest, manifestDigest, ::checkPullTime)
                if (preparedPages < manifest.pages.size) {
                    throw CliktError(
                        "Prepared $preparedPages/${manifest.pages.size} pages, received $totalBytes bytes. Active revision preserved.",
                        statusCode = CATALOG_DEFERRED_STATUS)
                }
                finishPreparation(totalBytes)
            }
        }
    }
}

private fun catalogPageStage(indexPath: Path): Path = indexPath.toAbsolutePath().let {
    it.resolveSibling(".${it.fileName}.catalog-pages")
}

private fun preparedPageOffset(path: Path, manifest: PagedCatalog, digest: String, seed: Boolean): Int {
    if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return 0
    val table = if (seed) "initial_catalog_progress" else "prepared_catalog"
    return DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath().toUri()}?mode=ro").use { db ->
        val exists = db.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?").use {
            it.setString(1, table)
            it.executeQuery().use { rows -> rows.next() }
        }
        if (!exists) return@use 0
        db.createStatement().use { statement ->
            statement.executeQuery("SELECT digest, pages FROM $table WHERE id=1").use row@{
                if (!it.next()) return@row 0
                val pages = it.getInt(2)
                require(it.getString(1) == digest && pages in 0..manifest.pages.size) { "Invalid catalog download cursor" }
                pages
            }
        }
    }
}

internal fun hasPreparedCatalogActivation(indexPath: Path, root: String): Boolean {
    checkUuid(root)
    val stage = catalogPageStage(indexPath)
    return Files.isDirectory(stage, NOFOLLOW_LINKS) && Files.isRegularFile(stage.resolve("$root.ready.json"), NOFOLLOW_LINKS)
}

private fun catalogPullDeferred() = CliktError("Catalog pull reached its time budget. Active revision preserved.",
    statusCode = CATALOG_DEFERRED_STATUS)

private fun retireSupersededPreparation(directory: Path, root: String, active: String, kind: String = "prepared") {
    val prefix = "$root.$kind."
    val activeFiles = setOf(active, "$active-journal")
    Files.newDirectoryStream(directory, "$prefix*").use { files ->
        for (file in files) {
            val name = file.fileName.toString()
            val databaseName = name.removeSuffix("-journal")
            if (name in activeFiles || !databaseName.endsWith(".db")) continue
            val digest = databaseName.removePrefix(prefix).removeSuffix(".db")
            if ((databaseName == "$root.prepared.db" || digest.matches(sha256Pattern)) &&
                Files.isRegularFile(file, NOFOLLOW_LINKS)
            ) Files.deleteIfExists(file)
        }
    }
}

private fun installInitialCatalog(indexPath: Path, seed: Path): Boolean {
    if (Files.exists(seed.resolveSibling("${seed.fileName}-journal"), NOFOLLOW_LINKS) ||
        Files.exists(seed.resolveSibling("${seed.fileName}-wal"), NOFOLLOW_LINKS)
    ) return false
    try {
        // Hard link creation is atomic and cannot replace a concurrently
        // created index. The staging directory is a sibling of the live file.
        Files.createLink(indexPath, seed)
    } catch (_: FileAlreadyExistsException) {
        return false
    } catch (_: UnsupportedOperationException) {
        return false
    } catch (_: FileSystemException) {
        return false
    }
    // An error unlinking the private name cannot undo the successful installation.
    runCatching { Files.deleteIfExists(seed) }
    return true
}

private fun abandonInitialCatalog(directory: Path, root: String, digest: String, seed: Path, marker: Path) {
    writePublication(directory.resolve("$root.seed-fallback"), digest)
    Files.deleteIfExists(marker)
    discardInitialCatalogStage(seed)
}

private fun discardInitialCatalogStage(seed: Path) {
    Files.deleteIfExists(seed)
    Files.deleteIfExists(seed.resolveSibling("${seed.fileName}-journal"))
    Files.deleteIfExists(seed.resolveSibling("${seed.fileName}-wal"))
    Files.deleteIfExists(seed.resolveSibling("${seed.fileName}-shm"))
}

private fun prepareInitialCatalog(
    path: Path, directory: Path, manifest: PagedCatalog, manifestDigest: String,
    receipt: CatalogScanReceipt?, checkTime: () -> Unit, peer: Boolean = true,
): Boolean {
    checkTime()
    require(Files.notExists(path, NOFOLLOW_LINKS) || Files.isRegularFile(path, NOFOLLOW_LINKS) &&
        (Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) as Number).toInt() == 1
    ) { "Initial catalog stage is unavailable or still linked to another index" }
    return DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery("PRAGMA journal_mode=DELETE").use {
                require(it.next() && it.getString(1).equals("delete", ignoreCase = true))
            }
        }
        db.autoCommit = false
        ensureOfflineCatalogTables(db)
        ensurePathSearchIndex(db)
        db.createStatement().use {
            it.execute("""
                CREATE TABLE IF NOT EXISTS initial_catalog_progress (
                    id INTEGER PRIMARY KEY, digest TEXT NOT NULL, pages INTEGER NOT NULL, last_path TEXT
                )
            """.trimIndent())
        }
        val active = cursor(db, manifest.origin, manifest.root)
        if (active != null) {
            require(active == CatalogCursor(manifest.revision, manifestDigest, false)) { "Initial catalog stage identity changed" }
            return@use true
        }
        val progress = db.createStatement().use { statement ->
            statement.executeQuery("SELECT digest, pages, last_path FROM initial_catalog_progress WHERE id=1").use {
                if (!it.next()) null else {
                    require(it.getString(1) == manifestDigest)
                    it.getInt(2) to it.getString(3)
                }
            }
        }
        var pages = progress?.first ?: 0
        var lastPath = progress?.second
        require(pages in 0..manifest.pages.size && (pages == 0) == (lastPath == null))
        for (page in manifest.pages.asSequence().drop(pages).take(MAX_PAGES_PREPARED_PER_PULL)) {
            checkTime()
            val cached = directory.resolve(pageName(manifest.root, page.digest))
            if (Files.notExists(cached, NOFOLLOW_LINKS)) break
            val entries = readVerifiedPage(cached, page, discardInvalid = peer)
            db.prepareStatement("INSERT INTO offline_locations VALUES (?,?,?,?,?,?)").use { statement ->
                for (entry in entries) {
                    validateLocation(entry)
                    require(lastPath?.let { it < entry.path } != false) { "Catalog pages repeat or reorder paths" }
                    statement.setString(1, manifest.origin)
                    statement.setString(2, manifest.root)
                    statement.setString(3, entry.path)
                    statement.setString(4, entry.sha256)
                    statement.setLong(5, entry.size)
                    statement.setString(6, entry.verifiedAt)
                    statement.addBatch()
                    lastPath = entry.path
                }
                statement.executeBatch()
            }
            db.prepareStatement("INSERT OR REPLACE INTO initial_catalog_progress VALUES (1,?,?,?)").use {
                it.setString(1, manifestDigest)
                it.setInt(2, ++pages)
                it.setString(3, lastPath)
                check(it.executeUpdate() == 1)
            }
            checkTime()
            db.commit()
        }
        if (pages != manifest.pages.size) return@use false
        checkTime()
        writeActiveCatalogRoot(db, manifest.header(), manifestDigest)
        if (receipt != null && receipt.origin == manifest.origin && receipt.root == manifest.root &&
            receipt.revision == manifest.revision && receipt.digest == manifestDigest
        ) {
            val time = runCatching { Instant.parse(receipt.validatedAt) }.getOrNull()
            if (time != null && time > Instant.EPOCH && !time.isAfter(Instant.now())) {
                recordCatalogFreshness(db, receipt, time, peer)
            }
        }
        db.createStatement().use { it.execute("DROP TABLE initial_catalog_progress") }
        checkTime()
        db.commit()
        true
    }
}

private fun prepareCatalogPages(
    path: Path, directory: Path, manifest: PagedCatalog, manifestDigest: String, checkTime: () -> Unit,
    discardInvalid: Boolean = true,
): Int {
    checkTime()
    require(Files.notExists(path, NOFOLLOW_LINKS) || Files.isRegularFile(path, NOFOLLOW_LINKS)) {
        "Prepared catalog path is not a regular file"
    }
    return DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->
        db.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS prepared_catalog (id INTEGER PRIMARY KEY, digest TEXT NOT NULL, pages INTEGER NOT NULL, last_path TEXT)")
            statement.executeUpdate("""
                CREATE TABLE IF NOT EXISTS prepared_row_checkpoint (
                    id INTEGER PRIMARY KEY, pages INTEGER NOT NULL, rows INTEGER NOT NULL
                )
            """.trimIndent())
            statement.executeUpdate("""
                CREATE TABLE IF NOT EXISTS incoming_locations (
                    path TEXT PRIMARY KEY, sha256 TEXT NOT NULL, size INTEGER NOT NULL, verified_at TEXT NOT NULL
                ) WITHOUT ROWID
            """.trimIndent())
        }
        db.autoCommit = false
        val checkpoint = db.createStatement().use { statement ->
            statement.executeQuery("SELECT digest, pages, last_path FROM prepared_catalog WHERE id=1").use { row ->
                if (row.next()) {
                    require(row.getString(1) == manifestDigest) { "Prepared catalog belongs to another manifest" }
                    row.getInt(2) to row.getString(3)
                } else null
            }
        }
        var pages = checkpoint?.first ?: 0
        var lastPath = checkpoint?.second
        // Older versions can advance the page cursor without updating the row checkpoint.
        var preparedRows = db.prepareStatement("""
                SELECT COALESCE((SELECT rows FROM prepared_row_checkpoint WHERE id=1 AND pages=?),
                                (SELECT COUNT(*) FROM incoming_locations))
        """.trimIndent()).use { statement ->
            statement.setInt(1, pages)
            statement.executeQuery().use { row ->
                check(row.next())
                row.getLong(1)
            }
        }
        require(preparedRows == manifest.pages.asSequence().take(pages).sumOf { it.entries.toLong() }) {
            "Prepared catalog row count does not match its page cursor"
        }
        if (checkpoint == null) {
            db.createStatement().use { statement ->
                statement.executeQuery("SELECT 1 FROM incoming_locations LIMIT 1").use {
                    require(!it.next()) { "Prepared catalog rows have no checkpoint" }
                }
            }
            db.prepareStatement("INSERT INTO prepared_catalog VALUES (1, ?, 0, NULL)").use {
                it.setString(1, manifestDigest)
                it.executeUpdate()
            }
            db.commit()
        }
        require(pages in 0..manifest.pages.size && (pages == 0) == (lastPath == null)) { "Invalid prepared catalog cursor" }
        for (page in manifest.pages.asSequence().drop(pages).take(MAX_PAGES_PREPARED_PER_PULL)) {
            checkTime()
            val cached = directory.resolve(pageName(manifest.root, page.digest))
            if (discardInvalid && Files.notExists(cached, NOFOLLOW_LINKS)) break
            val entries = readVerifiedPage(cached, page, discardInvalid)
            db.prepareStatement("INSERT INTO incoming_locations VALUES (?,?,?,?)").use { statement ->
                for (entry in entries) {
                    validateLocation(entry)
                    require(lastPath?.let { it < entry.path } != false) { "Catalog pages repeat or reorder paths" }
                    statement.setString(1, entry.path)
                    statement.setString(2, entry.sha256)
                    statement.setLong(3, entry.size)
                    statement.setString(4, entry.verifiedAt)
                    statement.addBatch()
                    lastPath = entry.path
                }
                statement.executeBatch()
            }
            db.prepareStatement("UPDATE prepared_catalog SET pages=?, last_path=? WHERE id=1").use {
                it.setInt(1, ++pages)
                it.setString(2, lastPath)
                check(it.executeUpdate() == 1)
            }
            preparedRows += entries.size
            db.prepareStatement("INSERT OR REPLACE INTO prepared_row_checkpoint VALUES (1, ?, ?)").use {
                it.setInt(1, pages)
                it.setLong(2, preparedRows)
                check(it.executeUpdate() == 1)
            }
            db.commit()
        }
        pages
    }
}

private fun readBounded(path: Path): String = Files.newInputStream(path).use {
    val bytes = it.readNBytes(MAX_SNAPSHOT_BYTES + 1)
    require(bytes.size <= MAX_SNAPSHOT_BYTES)
    bytes.decodeToString(throwOnInvalidSequence = true)
}

private fun checkUuid(value: String) {
    require(UUID.fromString(value).toString().equals(value, ignoreCase = true))
}

private fun digest(payload: String): String = MessageDigest.getInstance("SHA-256")
    .digest(payload.toByteArray()).joinToString("") { "%02x".format(it) }

private fun encodeEnvelope(format: Int, payload: String): String =
    Json.encodeToString(SnapshotEnvelope.serializer(), SnapshotEnvelope(format, digest(payload), payload))

private fun decodeEnvelope(input: String): SnapshotEnvelope {
    val envelope = Json.decodeFromString<SnapshotEnvelope>(input)
    require(envelope.digest == digest(envelope.payload)) { "Invalid catalog envelope" }
    return envelope
}

private fun decodeSnapshotEnvelope(envelope: SnapshotEnvelope): SharedCatalog {
    require(envelope.format == 1) { "Unsupported catalog snapshot format" }
    val snapshot = Json.decodeFromString<SharedCatalog>(envelope.payload)
    validate(snapshot)
    return snapshot
}

private val pageSerializer = ListSerializer(SharedLocation.serializer())

private fun pageName(root: String, digest: String): String = "$root.page.$digest.json"

private fun prunePublishedPages(directory: Path, root: String, previous: SnapshotEnvelope?, current: SnapshotEnvelope?) {
    if (previous?.format != PAGED_CATALOG_FORMAT && current?.format != PAGED_CATALOG_FORMAT) return
    val keep = listOfNotNull(previous, current).filter { it.format == PAGED_CATALOG_FORMAT }
        .flatMap { decodePagedCatalog(it).pages }.map { pageName(root, it.digest) }.toSet()
    Files.newDirectoryStream(directory, "$root.page.*.json").use { paths ->
        for (path in paths) {
            val name = path.fileName.toString()
            val hash = name.removePrefix("$root.page.").removeSuffix(".json")
            if (hash.matches(sha256Pattern) && name !in keep) Files.deleteIfExists(path)
        }
    }
}

private fun validatePagedCatalog(manifest: PagedCatalog) {
    checkUuid(manifest.origin)
    checkUuid(manifest.root)
    require(manifest.revision > 0 && manifest.pages.size in 1..MAX_CATALOG_PAGES)
    Instant.parse(manifest.observedAt)
    require(manifest.pages.all {
        it.digest.matches(sha256Pattern) && it.bytes in 1..MAX_CATALOG_PAGE_BYTES && it.entries in 1..512
    })
    require(manifest.pages.map { it.digest }.toSet().size == manifest.pages.size)
    require(manifest.pages.sumOf { it.bytes.toLong() } <= MAX_PAGED_CATALOG_BYTES)
    require(manifest.pages.sumOf { it.entries } == manifest.count)
}

private fun decodePagedCatalog(envelope: SnapshotEnvelope): PagedCatalog {
    require(envelope.format == PAGED_CATALOG_FORMAT)
    return Json.decodeFromString<PagedCatalog>(envelope.payload).also(::validatePagedCatalog)
}

private fun decodePage(page: CatalogPageRef, payload: String): List<SharedLocation> {
    require(payload.toByteArray().size == page.bytes && digest(payload) == page.digest) { "Catalog page digest mismatch" }
    return Json.decodeFromString(pageSerializer, payload).also { require(it.size == page.entries) }
}

private fun PagedCatalog.header(): SharedCatalog =
    SharedCatalog(origin, root, revision, observedAt, false, emptyList())

private fun readVerifiedPage(path: Path, page: CatalogPageRef, discardInvalid: Boolean): List<SharedLocation> = try {
    require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Catalog page is not a regular file" }
    val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(page.bytes + 1) }
    decodePage(page, bytes.decodeToString(throwOnInvalidSequence = true))
} catch (error: Exception) {
    if (discardInvalid) runCatching { Files.deleteIfExists(path) }.exceptionOrNull()?.let(error::addSuppressed)
    throw error
}

private fun pagedLocations(manifest: PagedCatalog, directory: Path): Sequence<SharedLocation> = sequence {
    var previousPath: String? = null
    for (page in manifest.pages) {
        val path = directory.resolve(pageName(manifest.root, page.digest))
        val entries = readVerifiedPage(path, page, discardInvalid = false)
        for (entry in entries) {
            validateLocation(entry)
            require(previousPath?.let { it < entry.path } != false) { "Catalog pages repeat or reorder paths" }
            previousPath = entry.path
            yield(entry)
        }
    }
}

private fun legacyCatalog(
    header: SharedCatalog, locations: Sequence<SharedLocation>, count: Int, checkTime: () -> Unit,
): SharedCatalog? {
    if (count > MAX_SNAPSHOT_BYTES / 64) return null
    val entries = mutableListOf<SharedLocation>()
    var remaining = MAX_SNAPSHOT_BYTES
    for (location in locations) {
        if (entries.size % 256 == 0) checkTime()
        remaining -= Json.encodeToString(SharedLocation.serializer(), location).toByteArray().size + 1
        if (remaining <= 0) return null
        entries.add(location)
    }
    return header.copy(locations = entries)
}

@Serializable
private data class PackedPage(val ref: CatalogPageRef, val fileIdentity: String)

@Serializable
private data class CatalogPackingProgress(
    val observationIdentity: String, val stableBoundaries: Boolean, val lastPath: String?, val pages: List<PackedPage>,
)

private fun readPackingProgress(path: Path, observationIdentity: String?): CatalogPackingProgress? {
    if (observationIdentity == null || !Files.isRegularFile(path, NOFOLLOW_LINKS) ||
        Files.size(path) > 2 * 1024 * 1024
    ) return null
    return runCatching { Json.decodeFromString<CatalogPackingProgress>(readBounded(path)) }
        .getOrNull()?.takeIf { it.observationIdentity == observationIdentity }
}

private fun savePackingProgress(path: Path, progress: CatalogPackingProgress) {
    writePublication(path, Json.encodeToString(CatalogPackingProgress.serializer(), progress))
}

private fun publishPages(
    directory: Path, snapshot: SharedCatalog, observation: CatalogObservation, observationIdentity: String?,
    checkpointPath: Path, packing: CatalogPackingProgress?, checkTime: () -> Unit,
): String {
    val saved = packing?.takeIf { progress ->
        progress.pages.size <= MAX_CATALOG_PAGES && (progress.lastPath == null) == progress.pages.isEmpty() &&
            progress.pages.all { page ->
                page.ref.digest.matches(sha256Pattern) && page.ref.entries in 1..512 &&
                    page.ref.bytes in 1..MAX_CATALOG_PAGE_BYTES &&
                    catalogObservationIdentity(directory.resolve(pageName(snapshot.root, page.ref.digest))) == page.fileIdentity
            }
    }
    fun save(stable: Boolean, lastPath: String?, pages: List<PackedPage>) {
        if (observationIdentity == null) return
        savePackingProgress(checkpointPath, CatalogPackingProgress(observationIdentity, stable, lastPath, pages))
    }
    if (saved == null) save(true, null, emptyList())
    val manifest = try {
        packCatalogPages(directory, snapshot, observation, saved, saved?.stableBoundaries ?: true, checkTime, ::save)
    } catch (_: CatalogPageBudgetExceeded) {
        if (saved?.stableBoundaries == false) throw CatalogPageBudgetExceeded()
        // Preserve the capacity of the fixed-boundary layout for dense catalogs.
        save(false, null, emptyList())
        packCatalogPages(directory, snapshot, observation, null, false, checkTime, ::save)
    }
    return encodeEnvelope(PAGED_CATALOG_FORMAT, Json.encodeToString(PagedCatalog.serializer(), manifest))
}

private class CatalogPageBudgetExceeded : IllegalArgumentException("Catalog exceeds the paged publication budget")

private fun packCatalogPages(
    directory: Path, snapshot: SharedCatalog, observation: CatalogObservation, saved: CatalogPackingProgress?,
    stableBoundaries: Boolean, checkTime: () -> Unit,
    save: (Boolean, String?, List<PackedPage>) -> Unit,
): PagedCatalog {
    val count = observation.count
    val pages = saved?.pages.orEmpty().toMutableList()
    var bytes = pages.sumOf { it.ref.bytes.toLong() }
    var lastPath = saved?.lastPath
    var savedPageCount = pages.size
    fun addPage(entries: List<SharedLocation>) {
        checkTime()
        val payload = Json.encodeToString(pageSerializer, entries)
        val size = payload.toByteArray().size
        if (size <= MAX_CATALOG_PAGE_BYTES) {
            bytes += size
            if (pages.size >= MAX_CATALOG_PAGES || bytes > MAX_PAGED_CATALOG_BYTES) throw CatalogPageBudgetExceeded()
            val page = CatalogPageRef(digest(payload), size, entries.size)
            val path = directory.resolve(pageName(snapshot.root, page.digest))
            if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
                Files.size(path) != page.bytes.toLong() || readBounded(path) != payload
            ) writePublication(path, payload)
            val identity = catalogObservationIdentity(path) ?: error("Packed catalog page identity is unavailable")
            pages.add(PackedPage(page, identity))
        } else {
            require(entries.size > 1) { "One catalog entry exceeds page capacity" }
            val midpoint = entries.size / 2
            addPage(entries.subList(0, midpoint))
            addPage(entries.subList(midpoint, entries.size))
        }
    }
    fun finishGroup(entries: List<SharedLocation>) {
        val previousSize = pages.size
        try {
            addPage(entries)
        } catch (deferred: CliktError) {
            while (pages.size > previousSize) pages.removeAt(pages.lastIndex)
            throw deferred
        }
        lastPath = entries.last().path
        if (pages.size - savedPageCount >= 16) {
            save(stableBoundaries, lastPath, pages)
            savedPageCount = pages.size
        }
    }
    val locations = observation.locations(lastPath, pages.sumOf { it.ref.entries })
    try {
        if (stableBoundaries) {
            // A suitable path lets adjacent revisions align again after an edit.
            val minimum = maxOf(256, (count.toLong() + MAX_CATALOG_PAGES - 1) / MAX_CATALOG_PAGES).toInt()
            val pending = ArrayList<SharedLocation>(512)
            for (location in locations) {
                pending.add(location)
                val hash = location.path.hashCode()
                val anchorsPage = ((hash xor (hash ushr 16)) and 127) == 0
                if (pending.size == 512 || pending.size >= minimum && anchorsPage) {
                    finishGroup(pending)
                    pending.clear()
                }
            }
            if (pending.isNotEmpty()) finishGroup(pending)
        } else {
            locations.chunked(512).forEach(::finishGroup)
        }
    } catch (deferred: CliktError) {
        if (deferred.statusCode == CATALOG_DEFERRED_STATUS && pages.size != savedPageCount) {
            save(stableBoundaries, lastPath, pages)
        }
        throw deferred
    }
    val manifest = PagedCatalog(
        snapshot.origin, snapshot.root, snapshot.revision, snapshot.observedAt,
        count, pages.map { it.ref },
    )
    validatePagedCatalog(manifest)
    if (pages.size != savedPageCount) save(stableBoundaries, lastPath, pages)
    return manifest
}

private fun writePublication(target: Path, contents: String) {
    require(contents.toByteArray().size <= MAX_SNAPSHOT_BYTES)
    val staged = Files.createTempFile(target.parent, "catalog-", ".tmp")
    try {
        Files.writeString(staged, contents)
        Files.move(staged, target, REPLACE_EXISTING, ATOMIC_MOVE)
    } finally {
        Files.deleteIfExists(staged)
    }
}

private fun pruneDeltas(directory: Path, root: String, revision: Long) {
    Files.newDirectoryStream(directory, "$root.*.delta").use { paths ->
        for (path in paths) {
            val base = path.fileName.toString().removePrefix("$root.").removeSuffix(".delta").substringBefore('.').toLongOrNull()
            if (base != null && base < revision - 14) Files.deleteIfExists(path)
        }
    }
}

private fun pagedDeltaName(root: String, baseRevision: Long, baseDigest: String): String =
    "$root.$baseRevision.$baseDigest.delta"

private fun readPublishedPagedDelta(
    directory: Path, target: SharedCatalog, digest: String, base: CatalogCursor,
): CatalogDelta? {
    if (base.withdrawn || !base.digest.matches(sha256Pattern) || target.revision - base.revision != 1L) return null
    val path = directory.resolve(pagedDeltaName(target.root, base.revision, base.digest))
    if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) > 1024 * 1024) return null
    return runCatching {
        val envelope = decodeEnvelope(readBounded(path))
        require(envelope.format == 2)
        Json.decodeFromString<CatalogDelta>(envelope.payload).takeIf {
            it.origin == target.origin && it.root == target.root && it.baseRevision == base.revision &&
                it.baseDigest == base.digest && it.revision == target.revision && it.snapshotDigest == digest &&
                it.observedAt == target.observedAt && it.withdrawn == target.withdrawn
        }
    }.getOrNull()
}

private fun createDelta(previous: SharedCatalog, next: SharedCatalog, snapshotDigest: String): CatalogDelta {
    val before = previous.locations.associateBy(SharedLocation::path)
    val after = next.locations.associateBy(SharedLocation::path)
    return CatalogDelta(
        next.origin, next.root, previous.revision,
        digest(Json.encodeToString(SharedCatalog.serializer(), previous)),
        next.revision, snapshotDigest, next.observedAt, next.withdrawn,
        before.keys.filter { it !in after }.sorted(),
        next.locations.filter { before[it.path] != it },
    )
}

private fun createPagedDelta(
    directory: Path, previous: PagedCatalog, previousDigest: String, next: PagedCatalog, nextDigest: String,
): CatalogDelta? {
    if (next.revision - previous.revision != 1L) return null
    val beforeDigests = previous.pages.map { it.digest }.toSet()
    val afterDigests = next.pages.map { it.digest }.toSet()
    val beforePages = previous.pages.filter { it.digest !in afterDigests }
    val afterPages = next.pages.filter { it.digest !in beforeDigests }
    if ((beforePages + afterPages).sumOf { it.bytes.toLong() } > MAX_SNAPSHOT_BYTES) return null
    return try {
        // Matching page digests establish the same ordered rows in both revisions.
        // Changes can move between pages, so compare the differing pages by full path.
        val before = pagedLocations(previous.copy(pages = beforePages), directory).associateBy(SharedLocation::path)
        val after = pagedLocations(next.copy(pages = afterPages), directory).associateBy(SharedLocation::path)
        CatalogDelta(
            next.origin, next.root, previous.revision, previousDigest, next.revision, nextDigest,
            next.observedAt, withdrawn = false,
            removed = before.keys.filter { it !in after }.sorted(),
            changed = after.values.filter { before[it.path] != it },
        )
    } catch (_: java.io.IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun validate(catalog: SharedCatalog) {
    checkUuid(catalog.origin)
    checkUuid(catalog.root)
    require(catalog.revision > 0 && (!catalog.withdrawn || catalog.locations.isEmpty()))
    Instant.parse(catalog.observedAt)
    val paths = mutableSetOf<String>()
    for (file in catalog.locations) {
        require(paths.add(file.path))
        validateLocation(file)
    }
}

internal fun validateLocation(file: SharedLocation) {
    require(isShareablePath(file.path))
    require(file.size >= 0 && file.sha256.matches(sha256Pattern))
    Instant.parse(file.verifiedAt)
}

private fun isShareablePath(path: String): Boolean = '\u0000' !in path &&
    path.split('/').all { it.isNotEmpty() && it != "." && it != ".." && it != ".sietchignore" }

private data class CatalogCursor(val revision: Long, val digest: String, val withdrawn: Boolean)

private fun cursor(db: Connection, origin: String, root: String, attached: Boolean = false): CatalogCursor? =
    db.prepareStatement("SELECT revision, digest, withdrawn FROM ${if (attached) "active." else ""}offline_roots WHERE origin=? AND root=?").use {
        it.setString(1, origin)
        it.setString(2, root)
        it.executeQuery().use { rows ->
            if (rows.next()) CatalogCursor(rows.getLong(1), rows.getString(2), rows.getInt(3) != 0) else null
        }
    }

private fun readCursor(path: Path, origin: String, root: String): CatalogCursor? {
    if (Files.notExists(path)) return null
    return DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath().toUri()}?mode=ro").use { db ->
        val exists = db.createStatement().use {
            it.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='offline_roots'").use { rows -> rows.next() }
        }
        if (exists) cursor(db, origin, root) else null
    }
}

private enum class ComparisonPhase { UPSERTS, REMOVALS, READY }

private data class CatalogComparison(val phase: ComparisonPhase, val after: String)

private fun hasCompletePreparedRows(
    db: Connection, manifest: PagedCatalog, digest: String, attached: Boolean = false,
): Boolean =
    db.createStatement().use { statement ->
        val schema = if (attached) "prepared" else "main"
        val exists = statement.executeQuery("""
            SELECT COUNT(*) FROM $schema.sqlite_master
            WHERE type='table' AND name IN ('prepared_catalog', 'prepared_row_checkpoint')
        """.trimIndent()).use { it.next() && it.getInt(1) == 2 }
        if (!exists) return@use false
        statement.executeQuery("""
            SELECT p.digest, p.pages, c.rows
            FROM $schema.prepared_catalog p JOIN $schema.prepared_row_checkpoint c ON c.id=p.id AND c.pages=p.pages
            WHERE p.id=1
        """.trimIndent()).use {
            it.next() && it.getString(1) == digest &&
                it.getInt(2) == manifest.pages.size && it.getLong(3) == manifest.count.toLong()
        }
    }

private fun activateVerifiedPages(
    indexPath: Path, manifest: PagedCatalog, digest: String, preparedIndex: Path,
    deadline: Long?, checkTime: () -> Unit, beforeCommit: (Connection) -> Unit,
) {
    if (Files.isRegularFile(indexPath, NOFOLLOW_LINKS) &&
        readCursor(indexPath, manifest.origin, manifest.root) == null &&
        activateCatalogInBatches(indexPath, manifest, digest, preparedIndex, null, deadline, checkTime, beforeCommit)
    ) return
    val comparison = comparePreparedCatalog(indexPath, preparedIndex, manifest, digest, deadline, checkTime)
    if (comparison != null && comparison.large &&
        activateCatalogInBatches(indexPath, manifest, digest, preparedIndex, comparison.base, deadline, checkTime, beforeCommit)
    ) return
    activateSnapshot(indexPath, manifest.header(), digest,
        expectedCount = manifest.count, preparedIndex = preparedIndex, expectedPages = manifest.pages.size,
        deadline = deadline, comparisonBase = comparison?.base, beforeCommit = beforeCommit)
}

private data class PendingRootRows(val revision: Long, val digest: String, val after: String, val rows: Int)

private fun generationSlot(root: String, digest: String) = "generation/$root/$digest"

private fun activateCatalogInBatches(
    indexPath: Path, manifest: PagedCatalog, digest: String, preparedIndex: Path,
    base: CatalogCursor?, deadline: Long?, checkTime: () -> Unit, beforeCommit: (Connection) -> Unit,
): Boolean {
    checkTime()
    DriverManager.getConnection("jdbc:sqlite:${indexPath.toAbsolutePath().toUri()}?mode=rw").use { db ->
        // Older indexes take the existing bulk path to establish the FTS schema.
        val indexed = db.createStatement().use {
            it.executeQuery("SELECT 1 FROM sqlite_master WHERE name='offline_path_insert' AND type='trigger'").use { rows -> rows.next() }
        }
        if (!indexed) return false
        db.prepareStatement("ATTACH DATABASE ? AS prepared").use {
            it.setString(1, "${preparedIndex.toAbsolutePath().toUri()}?mode=ro")
            it.execute()
        }
        db.createStatement().use { it.execute("PRAGMA busy_timeout=0") }
        repeat(MAX_ROOT_INDEX_BATCHES_PER_CYCLE) {
            checkTime()
            db.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            try {
                if (deadline != null) ProgressHandler.setHandler(db, 1_000, object : ProgressHandler() {
                    override fun progress(): Int = if (System.nanoTime() - deadline >= 0) 1 else 0
                })
                val current = cursor(db, manifest.origin, manifest.root)
                if (current != base || !hasCompletePreparedRows(db, manifest, digest, attached = true)) {
                    if (deadline != null) ProgressHandler.clearHandler(db)
                    db.createStatement().use { it.execute("ROLLBACK") }
                    if (base != null && current != base) throw catalogPullDeferred()
                    return false
                }
                if (base != null) enableCatalogGenerations(db)
                val done = stageCatalogRoot(db, manifest, digest, replacing = base != null, beforeCommit = beforeCommit)
                checkTime()
                db.createStatement().use { it.execute("COMMIT") }
                if (done) return true
            } catch (failure: Exception) {
                if (deadline != null) ProgressHandler.clearHandler(db)
                runCatching { db.createStatement().use { it.execute("ROLLBACK") } }
                    .exceptionOrNull()?.let(failure::addSuppressed)
                if (failure is SQLException && failure.errorCode == 9) checkTime()
                throw failure
            } finally {
                if (deadline != null) ProgressHandler.clearHandler(db)
            }
        }
    }
    throw CliktError(
        "Catalog root is still being indexed. The new revision remains unpublished.", statusCode = CATALOG_DEFERRED_STATUS,
    )
}

private fun stageCatalogRoot(
    db: Connection, manifest: PagedCatalog, digest: String, replacing: Boolean, beforeCommit: (Connection) -> Unit,
): Boolean {
    db.createStatement().use {
        it.execute("""
            CREATE TABLE IF NOT EXISTS offline_pending_roots (
                origin TEXT NOT NULL, root TEXT NOT NULL, revision INTEGER NOT NULL, digest TEXT NOT NULL,
                after_path TEXT NOT NULL, rows INTEGER NOT NULL, PRIMARY KEY(origin, root)
            )
        """.trimIndent())
    }
    val pending = readPendingRoot(db, manifest.origin, manifest.root)
    requireCompatiblePendingRoot(pending, manifest.revision, digest)
    val storage = locationStorage(db)
    val activeSlot = storageRoot(db, storage, manifest.origin, manifest.root)
    val targetSlot = if (replacing) generationSlot(manifest.root, digest) else manifest.root
    if (replacing) {
        check(activeSlot != targetSlot)
        if (retireCatalogBatch(db, manifest.origin, manifest.root)) return false
        if (pending != null && pending.digest != digest) {
            val obsolete = generationSlot(manifest.root, pending.digest)
            check(obsolete != activeSlot)
            recordRetiredCatalogSlot(db, manifest.origin, manifest.root, obsolete)
            savePendingRoot(db, manifest.header(), digest, "", -1)
            return false
        }
    }
    val previous = pending?.takeIf { it.digest == digest && it.rows >= 0 }
    if (previous == null) {
        // Rows without a published root are invisible to catalog readers. A superseded
        // upload discards only that root's unpublished rows, in bounded batches.
        val removed = purgePendingRootBatch(db, manifest.origin, targetSlot)
        if (removed != 0) {
            // Mark the staged rows as invalid before cleanup can be interrupted or superseded.
            savePendingRoot(db, manifest.header(), digest, "", -1)
            return false
        }
    }
    val after = previous?.after.orEmpty()
    val last = db.prepareStatement("""
        SELECT max(path) FROM (
            SELECT path FROM prepared.incoming_locations WHERE path>? ORDER BY path LIMIT 512
        )
    """.trimIndent()).use {
        it.setString(1, after)
        it.executeQuery().use { row ->
            check(row.next())
            row.getString(1)
        }
    }
    val inserted = if (last == null) 0 else db.prepareStatement("""
        INSERT INTO $storage(origin,root,path,sha256,size,verified_at)
        SELECT ?,?,path,sha256,size,verified_at FROM prepared.incoming_locations WHERE path>? AND path<=?
    """.trimIndent()).use {
        it.setString(1, manifest.origin)
        it.setString(2, targetSlot)
        it.setString(3, after)
        it.setString(4, last)
        it.executeUpdate()
    }
    val total = Math.addExact(previous?.rows ?: 0, inserted)
    require(total <= manifest.count)
    if (total < manifest.count) {
        require(inserted > 0 && last != null) { "Prepared catalog is missing rows" }
        savePendingRoot(db, manifest.header(), digest, last, total)
        return false
    }
    if (replacing) selectCatalogGeneration(db, manifest.origin, manifest.root, targetSlot, activeSlot)
    writeActiveCatalogRoot(db, manifest.header(), digest, clearPending = true)
    beforeCommit(db)
    return true
}

private fun hasPendingRootTable(db: Connection): Boolean = db.createStatement().use {
    it.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='offline_pending_roots'").use { rows -> rows.next() }
}

private fun readPendingRoot(db: Connection, origin: String, root: String): PendingRootRows? =
    db.prepareStatement("""
        SELECT revision, digest, after_path, rows FROM offline_pending_roots WHERE origin=? AND root=?
    """.trimIndent()).use {
        it.setString(1, origin)
        it.setString(2, root)
        it.executeQuery().use { row ->
            if (row.next()) PendingRootRows(row.getLong(1), row.getString(2), row.getString(3), row.getInt(4)) else null
        }
    }

private fun requireCompatiblePendingRoot(pending: PendingRootRows?, revision: Long, digest: String) {
    require(pending == null || revision > pending.revision || revision == pending.revision && digest == pending.digest) {
        "Catalog activation would replace newer or conflicting pending evidence"
    }
}

private fun purgePendingRootBatch(db: Connection, origin: String, root: String): Int {
    val storage = locationStorage(db)
    return db.prepareStatement("""
        DELETE FROM $storage WHERE origin=? AND root=? AND path IN (
            SELECT path FROM $storage WHERE origin=? AND root=? ORDER BY path LIMIT 512
        )
    """.trimIndent()).use {
        it.setString(1, origin)
        it.setString(2, root)
        it.setString(3, origin)
        it.setString(4, root)
        it.executeUpdate()
    }
}

private fun savePendingRoot(
    db: Connection, snapshot: SharedCatalog, digest: String, after: String, rows: Int,
) {
    db.prepareStatement("INSERT OR REPLACE INTO offline_pending_roots VALUES (?,?,?,?,?,?)").use {
        it.setString(1, snapshot.origin)
        it.setString(2, snapshot.root)
        it.setLong(3, snapshot.revision)
        it.setString(4, digest)
        it.setString(5, after)
        it.setInt(6, rows)
        it.executeUpdate()
    }
}

private data class PreparedComparison(val base: CatalogCursor, val large: Boolean)

private fun comparePreparedCatalog(
    indexPath: Path, preparedIndex: Path, manifest: PagedCatalog, digest: String,
    deadline: Long?, checkTime: () -> Unit,
): PreparedComparison? {
    checkTime()
    val base = readCursor(indexPath, manifest.origin, manifest.root) ?: return null
    if (base.withdrawn || base.revision >= manifest.revision) return null
    require(Files.isRegularFile(preparedIndex, NOFOLLOW_LINKS)) { "Prepared catalog is missing" }
    return DriverManager.getConnection("jdbc:sqlite:${preparedIndex.toAbsolutePath()}").use { db ->
        db.prepareStatement("ATTACH DATABASE ? AS active").use {
            it.setString(1, "${indexPath.toAbsolutePath().toUri()}?mode=ro")
            it.execute()
        }
        db.createStatement().use {
            it.execute("PRAGMA busy_timeout=0")
            it.execute("""
                CREATE TABLE IF NOT EXISTS prepared_comparison (
                    id INTEGER PRIMARY KEY, base_revision INTEGER, base_digest TEXT, target_digest TEXT,
                    phase TEXT, after_path TEXT
                )
            """.trimIndent())
            it.execute("CREATE TABLE IF NOT EXISTS prepared_changes (path TEXT PRIMARY KEY, removed INTEGER NOT NULL)")
        }
        db.autoCommit = false
        if (cursor(db, manifest.origin, manifest.root, attached = true) != base) throw catalogPullDeferred()
        if (!hasCompletePreparedRows(db, manifest, digest)) return@use null
        // Resolve the exact active slot inside the same read snapshot as the cursor.
        val storage = locationStorage(db, attached = true)
        val slot = storageRoot(db, storage, manifest.origin, manifest.root, attached = true)
        val stored = db.prepareStatement("""
            SELECT phase, after_path FROM prepared_comparison
            WHERE id=1 AND base_revision=? AND base_digest=? AND target_digest=? AND phase<>'FULL_MERGE'
        """.trimIndent()).use {
            it.setLong(1, base.revision)
            it.setString(2, base.digest)
            it.setString(3, digest)
            it.executeQuery().use { row ->
                if (row.next()) CatalogComparison(ComparisonPhase.valueOf(row.getString(1)), row.getString(2)) else null
            }
        }
        if (stored == null) db.createStatement().use { it.executeUpdate("DELETE FROM prepared_changes") }
        var progress = stored ?: CatalogComparison(ComparisonPhase.UPSERTS, "")
        for (batch in 0 until 8) {
            if (progress.phase == ComparisonPhase.READY) break
            // Keep completed batches when the remaining time cannot admit another one.
            if (deadline != null && System.nanoTime() - deadline >= 0) break
            progress = compareCatalogBatch(db, manifest.origin, storage, slot, progress)
        }
        db.prepareStatement("""
            INSERT OR REPLACE INTO prepared_comparison (id, base_revision, base_digest, target_digest, phase, after_path)
            VALUES (1,?,?,?,?,?)
        """.trimIndent()).use {
            it.setLong(1, base.revision)
            it.setString(2, base.digest)
            it.setString(3, digest)
            it.setString(4, progress.phase.name)
            it.setString(5, progress.after)
            it.executeUpdate()
        }
        db.commit()
        if (progress.phase == ComparisonPhase.UPSERTS || progress.phase == ComparisonPhase.REMOVALS) throw CliktError(
            "Catalog comparison is still in progress. Active revision preserved.", statusCode = CATALOG_DEFERRED_STATUS,
        )
        checkTime()
        val large = db.createStatement().use {
            it.executeQuery("SELECT 1 FROM prepared_changes LIMIT 1 OFFSET 8192").use { row -> row.next() }
        }
        PreparedComparison(base, large)
    }
}

private fun compareCatalogBatch(
    db: Connection, origin: String, storage: String, slot: String, progress: CatalogComparison,
): CatalogComparison {
    val removing = progress.phase == ComparisonPhase.REMOVALS
    val query = if (removing) """
        SELECT a.path, p.path IS NULL
        FROM active.$storage a LEFT JOIN incoming_locations p ON p.path=a.path
        WHERE a.origin=? AND a.root=? AND a.path>? ORDER BY a.path LIMIT 512
    """ else """
        SELECT p.path, a.path IS NULL OR a.sha256<>p.sha256 OR a.size<>p.size OR a.verified_at<>p.verified_at
        FROM incoming_locations p LEFT JOIN active.$storage a
          ON a.origin=? AND a.root=? AND a.path=p.path
        WHERE p.path>? ORDER BY p.path LIMIT 512
    """
    var lastPath = progress.after
    var rowsRead = 0
    db.prepareStatement(query).use { queryStatement ->
        queryStatement.setString(1, origin)
        queryStatement.setString(2, slot)
        queryStatement.setString(3, lastPath)
        queryStatement.executeQuery().use { rows ->
            db.prepareStatement("INSERT INTO prepared_changes VALUES (?,?)").use { insert ->
                while (rows.next()) {
                    rowsRead++
                    lastPath = rows.getString(1)
                    if (rows.getInt(2) == 0) continue
                    insert.setString(1, lastPath)
                    insert.setInt(2, if (removing) 1 else 0)
                    insert.executeUpdate()
                }
            }
        }
    }
    val next = if (removing) ComparisonPhase.READY else ComparisonPhase.REMOVALS
    return if (rowsRead < 512) CatalogComparison(next, "")
    else CatalogComparison(progress.phase, lastPath)
}

private fun activateDelta(
    path: Path, delta: CatalogDelta, deadline: Long?, beforeCommit: (Connection) -> Unit = {},
): Int {
    validate(SharedCatalog(delta.origin, delta.root, delta.revision, delta.observedAt, delta.withdrawn, delta.changed))
    require(delta.baseRevision > 0 && delta.revision > delta.baseRevision &&
        delta.baseDigest.matches(sha256Pattern) && delta.snapshotDigest.matches(sha256Pattern))
    val removals = delta.removed.toSet()
    require(removals.size == delta.removed.size && removals.all(::isShareablePath) &&
        delta.changed.none { it.path in removals })

    fun expired() = deadline?.let { System.nanoTime() - it >= 0 } == true
    if (expired()) throw catalogPullDeferred()
    return DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->
        val busyMillis = deadline?.let { TimeUnit.NANOSECONDS.toMillis(it - System.nanoTime()).coerceIn(0, 3000) } ?: 3000
        db.createStatement().use {
            it.execute("PRAGMA busy_timeout=$busyMillis")
            it.execute("BEGIN IMMEDIATE")
        }
        try {
            if (deadline != null) ProgressHandler.setHandler(db, 1_000, object : ProgressHandler() {
                override fun progress(): Int = if (expired()) 1 else 0
            })
            val current = cursor(db, delta.origin, delta.root) ?: error("Missing base revision")
            val duplicate = current.revision == delta.revision && current.digest == delta.snapshotDigest
            val changed = if (duplicate) 0 else {
                require(!current.withdrawn && current.revision == delta.baseRevision && current.digest == delta.baseDigest) {
                    "Delta base revision or digest does not match"
                }
                applyLocationChanges(db, delta)
            }
            ensurePathSearchIndex(db)
            beforeCommit(db)
            if (expired()) throw catalogPullDeferred()
            db.createStatement().use { it.execute("COMMIT") }
            changed
        } catch (failure: Exception) {
            if (deadline != null) ProgressHandler.clearHandler(db)
            runCatching { db.createStatement().use { it.execute("ROLLBACK") } }
                .exceptionOrNull()?.let(failure::addSuppressed)
            if (failure is SQLException && failure.errorCode == 9 && expired()) throw catalogPullDeferred()
            throw failure
        }
    }
}

private fun ensurePathSearchIndex(db: Connection) {
    db.createStatement().use { sql ->
        val exists = sql.executeQuery("SELECT 1 FROM sqlite_master WHERE name='offline_path_fts'").use { it.next() }
        if (exists) return
        // Explicit IDs remain stable even when SQLite repacks offline_locations.
        sql.execute("""
            CREATE TABLE offline_path_keys (
                id INTEGER PRIMARY KEY, origin TEXT NOT NULL, root TEXT NOT NULL, path TEXT NOT NULL,
                UNIQUE(origin, root, path)
            )
        """.trimIndent())
        sql.execute("INSERT INTO offline_path_keys(origin, root, path) SELECT origin, root, path FROM offline_locations")
        sql.execute("""
            CREATE VIRTUAL TABLE offline_path_fts USING fts5(
                path, content='offline_path_keys', content_rowid='id', tokenize='trigram'
            )
        """.trimIndent())
        sql.execute("INSERT INTO offline_path_fts(offline_path_fts) VALUES ('rebuild')")
        sql.execute("""
            CREATE TRIGGER offline_path_insert AFTER INSERT ON offline_locations BEGIN
                INSERT INTO offline_path_keys(origin, root, path) VALUES(new.origin, new.root, new.path);
                INSERT INTO offline_path_fts(rowid, path) VALUES(last_insert_rowid(), new.path);
            END
        """.trimIndent())
        sql.execute("""
            CREATE TRIGGER offline_path_delete AFTER DELETE ON offline_locations BEGIN
                INSERT INTO offline_path_fts(offline_path_fts, rowid, path)
                SELECT 'delete', id, path FROM offline_path_keys
                WHERE origin=old.origin AND root=old.root AND path=old.path;
                DELETE FROM offline_path_keys WHERE origin=old.origin AND root=old.root AND path=old.path;
            END
        """.trimIndent())
        sql.execute("""
            CREATE TRIGGER offline_path_update AFTER UPDATE OF origin, root, path ON offline_locations
            WHEN old.origin<>new.origin OR old.root<>new.root OR old.path<>new.path
            BEGIN
                INSERT INTO offline_path_fts(offline_path_fts, rowid, path)
                SELECT 'delete', id, path FROM offline_path_keys
                WHERE origin=old.origin AND root=old.root AND path=old.path;
                UPDATE offline_path_keys SET origin=new.origin, root=new.root, path=new.path
                WHERE origin=old.origin AND root=old.root AND path=old.path;
                INSERT INTO offline_path_fts(rowid, path)
                SELECT id, path FROM offline_path_keys WHERE origin=new.origin AND root=new.root AND path=new.path;
            END
        """.trimIndent())
    }
}

private fun ensureOfflineCatalogTables(db: Connection) {
    val storage = locationStorage(db)
    db.createStatement().use {
        it.execute("""
            CREATE TABLE IF NOT EXISTS offline_roots (
                origin TEXT NOT NULL, root TEXT NOT NULL, revision INTEGER NOT NULL,
                observed_at TEXT NOT NULL, exchanged_at TEXT NOT NULL, digest TEXT NOT NULL,
                withdrawn INTEGER NOT NULL, PRIMARY KEY(origin, root)
            )
        """.trimIndent())
        it.execute("""
            CREATE TABLE IF NOT EXISTS $storage (
                origin TEXT NOT NULL, root TEXT NOT NULL, path TEXT NOT NULL, sha256 TEXT NOT NULL,
                size INTEGER NOT NULL, verified_at TEXT NOT NULL, PRIMARY KEY(origin, root, path)
            )
        """.trimIndent())
        it.execute("CREATE INDEX IF NOT EXISTS offline_locations_content ON $storage(sha256)")
    }
}

private const val GENERATION_STORAGE = "offline_location_rows"

private fun locationStorage(db: Connection, attached: Boolean = false): String = db.createStatement().use {
    val schema = if (attached) "active" else "main"
    it.executeQuery("SELECT 1 FROM $schema.sqlite_master WHERE type='table' AND name='$GENERATION_STORAGE'").use { rows ->
        if (rows.next()) GENERATION_STORAGE else "offline_locations"
    }
}

private fun storageRoot(db: Connection, storage: String, origin: String, root: String, attached: Boolean = false): String {
    if (storage != GENERATION_STORAGE) return root
    val schema = if (attached) "active" else "main"
    return db.prepareStatement("SELECT slot FROM $schema.offline_root_slots WHERE origin=? AND root=?").use {
        it.setString(1, origin)
        it.setString(2, root)
        it.executeQuery().use { row -> if (row.next()) row.getString(1) else root }
    }
}

private fun enableCatalogGenerations(db: Connection) {
    if (locationStorage(db) == GENERATION_STORAGE) return
    db.createStatement().use {
        it.execute("ALTER TABLE offline_locations RENAME TO $GENERATION_STORAGE")
        it.execute("ALTER TABLE offline_path_keys RENAME TO offline_path_key_rows")
        it.execute("""
            CREATE TABLE offline_root_slots (
                origin TEXT NOT NULL, root TEXT NOT NULL, slot TEXT NOT NULL,
                PRIMARY KEY(origin, root), UNIQUE(origin, slot)
            )
        """.trimIndent())
        it.execute("""
            CREATE TABLE offline_retired_root_slots (
                origin TEXT NOT NULL, root TEXT NOT NULL, slot TEXT NOT NULL, PRIMARY KEY(origin, root)
            )
        """.trimIndent())
        // Keep the original relation and column names for catalog and FTS readers.
        it.execute("""
            CREATE VIEW offline_locations AS
            SELECT p.rowid AS rowid,p.origin,r.root,p.path,p.sha256,p.size,p.verified_at
            FROM offline_roots r LEFT JOIN offline_root_slots s ON s.origin=r.origin AND s.root=r.root
            JOIN $GENERATION_STORAGE p ON p.origin=r.origin AND p.root=coalesce(s.slot,r.root)
        """.trimIndent())
        it.execute("""
            CREATE VIEW offline_path_keys AS
            SELECT p.id,p.origin,
                CASE WHEN selected.root IS NOT NULL THEN selected.root
                     WHEN legacy.root IS NOT NULL AND replacement.root IS NULL THEN p.root
                     ELSE 'inactive/' || p.root END AS root,
                p.path
            FROM offline_path_key_rows p
            LEFT JOIN offline_root_slots selected ON selected.origin=p.origin AND selected.slot=p.root
            LEFT JOIN offline_roots legacy ON legacy.origin=p.origin AND legacy.root=p.root
            LEFT JOIN offline_root_slots replacement ON replacement.origin=p.origin AND replacement.root=p.root
        """.trimIndent())
    }
}

private fun selectCatalogGeneration(db: Connection, origin: String, root: String, slot: String, retired: String) {
    recordRetiredCatalogSlot(db, origin, root, retired)
    writeCatalogSlot(db, origin, root, slot)
}

private fun writeCatalogSlot(db: Connection, origin: String, root: String, slot: String) {
    db.prepareStatement("INSERT OR REPLACE INTO offline_root_slots VALUES (?,?,?)").use {
        it.setString(1, origin)
        it.setString(2, root)
        it.setString(3, slot)
        it.executeUpdate()
    }
}

private fun recordRetiredCatalogSlot(db: Connection, origin: String, root: String, retired: String) {
    db.prepareStatement("INSERT INTO offline_retired_root_slots VALUES (?,?,?)").use {
        it.setString(1, origin)
        it.setString(2, root)
        it.setString(3, retired)
        it.executeUpdate()
    }
}

/** Return true when this transaction removed a batch from an inactive slot. */
private fun retireCatalogBatch(db: Connection, origin: String, root: String): Boolean =
    retireCatalogBatchFrom(db, origin, root, "offline_retired_root_slots") ||
        hasWithdrawalSlots(db) && retireCatalogBatchFrom(db, origin, root, "offline_withdrawal_slots")

private fun retireCatalogBatchFrom(db: Connection, origin: String, root: String, table: String): Boolean {
    val retired = db.prepareStatement("SELECT slot FROM $table WHERE origin=? AND root=?").use {
        it.setString(1, origin)
        it.setString(2, root)
        it.executeQuery().use { row -> if (row.next()) row.getString(1) else null }
    } ?: return false
    check(retired != storageRoot(db, GENERATION_STORAGE, origin, root)) { "Cannot prune an active catalog slot" }
    if (purgePendingRootBatch(db, origin, retired) != 0) return true
    db.prepareStatement("DELETE FROM $table WHERE origin=? AND root=?").use {
        it.setString(1, origin)
        it.setString(2, root)
        it.executeUpdate()
    }
    return false
}

private fun hasWithdrawalSlots(db: Connection): Boolean = db.createStatement().use {
    it.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='offline_withdrawal_slots'").use { rows -> rows.next() }
}

private fun retireWithdrawnCatalog(
    db: Connection, snapshot: SharedCatalog, digest: String, storage: String, slot: String,
): Boolean {
    if (storage != GENERATION_STORAGE) {
        val indexed = db.createStatement().use {
            it.executeQuery("SELECT 1 FROM sqlite_master WHERE type='trigger' AND name='offline_path_insert'").use { rows -> rows.next() }
        }
        if (!indexed) return false
        val large = db.prepareStatement("SELECT 1 FROM $storage WHERE origin=? AND root=? LIMIT 1 OFFSET 8192").use {
            it.setString(1, snapshot.origin)
            it.setString(2, slot)
            it.executeQuery().use { rows -> rows.next() }
        }
        if (!large) return false
        enableCatalogGenerations(db)
    }
    // A withdrawal can arrive while another slot is still being retired.
    db.createStatement().use {
        it.execute("""
            CREATE TABLE IF NOT EXISTS offline_withdrawal_slots (
                origin TEXT NOT NULL, root TEXT NOT NULL, slot TEXT NOT NULL, PRIMARY KEY(origin, root)
            )
        """.trimIndent())
    }
    db.prepareStatement("INSERT INTO offline_withdrawal_slots VALUES (?,?,?)").use {
        it.setString(1, snapshot.origin)
        it.setString(2, snapshot.root)
        it.setString(3, slot)
        it.executeUpdate()
    }
    writeCatalogSlot(db, snapshot.origin, snapshot.root, generationSlot(snapshot.root, digest))
    writeActiveCatalogRoot(db, snapshot, digest, clearPending = false)
    return true
}

private fun reapRetiredCatalogRows(path: Path, origin: String, root: String) {
    try {
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath().toUri()}?mode=rw").use { db ->
            if (locationStorage(db) != GENERATION_STORAGE) return
            db.createStatement().use {
                it.execute("PRAGMA busy_timeout=0")
                it.execute("BEGIN IMMEDIATE")
            }
            try {
                if (!retireCatalogBatch(db, origin, root) && hasPendingRootTable(db)) {
                    val current = cursor(db, origin, root)
                    val pending = readPendingRoot(db, origin, root)
                    if (current != null && pending != null && (current.withdrawn || current.revision >= pending.revision)) {
                        val slot = generationSlot(root, pending.digest)
                        check(slot != storageRoot(db, GENERATION_STORAGE, origin, root))
                        if (purgePendingRootBatch(db, origin, slot) == 0) clearPendingRoot(db, origin, root)
                    }
                }
                db.createStatement().use { it.execute("COMMIT") }
            } catch (failure: Exception) {
                runCatching { db.createStatement().use { it.execute("ROLLBACK") } }
                    .exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }
    } catch (failure: SQLException) {
        if (!failure.isIndexContention()) throw failure
        // A later maintenance cycle can reclaim these inactive rows.
    }
}

private fun writeActiveCatalogRoot(db: Connection, snapshot: SharedCatalog, digest: String, clearPending: Boolean = true) {
    db.prepareStatement("INSERT OR REPLACE INTO offline_roots VALUES (?,?,?,?,?,?,?)").use {
        it.setString(1, snapshot.origin)
        it.setString(2, snapshot.root)
        it.setLong(3, snapshot.revision)
        it.setString(4, snapshot.observedAt)
        it.setString(5, Instant.now().toString())
        it.setString(6, digest)
        it.setInt(7, if (snapshot.withdrawn) 1 else 0)
        it.executeUpdate()
    }
    if (clearPending && hasPendingRootTable(db)) {
        clearPendingRoot(db, snapshot.origin, snapshot.root)
    }
}

private fun clearPendingRoot(db: Connection, origin: String, root: String) {
    db.prepareStatement("DELETE FROM offline_pending_roots WHERE origin=? AND root=?").use {
        it.setString(1, origin)
        it.setString(2, root)
        it.executeUpdate()
    }
}

private fun applyLocationChanges(db: Connection, delta: CatalogDelta): Int {
    val storage = locationStorage(db)
    val slot = storageRoot(db, storage, delta.origin, delta.root)
    var changed = 0
    db.prepareStatement("DELETE FROM $storage WHERE origin=? AND root=? AND path=?").use {
        for (path in delta.removed) {
            it.setString(1, delta.origin)
            it.setString(2, slot)
            it.setString(3, path)
            check(it.executeUpdate() == 1) { "Delta removes a missing location" }
            changed++
        }
    }
    db.prepareStatement("""
        INSERT INTO $storage VALUES (?,?,?,?,?,?)
        ON CONFLICT(origin, root, path) DO UPDATE SET
        sha256=excluded.sha256, size=excluded.size, verified_at=excluded.verified_at
        WHERE $storage.sha256 <> excluded.sha256
           OR $storage.size <> excluded.size
           OR $storage.verified_at <> excluded.verified_at
    """.trimIndent()).use {
        for (file in delta.changed) {
            it.setString(1, delta.origin)
            it.setString(2, slot)
            it.setString(3, file.path)
            it.setString(4, file.sha256)
            it.setLong(5, file.size)
            it.setString(6, file.verifiedAt)
            changed += it.executeUpdate()
        }
    }
    if (delta.withdrawn) {
        db.prepareStatement("SELECT 1 FROM $storage WHERE origin=? AND root=? LIMIT 1").use {
            it.setString(1, delta.origin)
            it.setString(2, slot)
            it.executeQuery().use { rows -> require(!rows.next()) { "Withdrawal left a location indexed" } }
        }
    }
    db.prepareStatement("""
        UPDATE offline_roots SET revision=?, observed_at=?, exchanged_at=?, digest=?, withdrawn=?
        WHERE origin=? AND root=?
    """.trimIndent()).use {
        it.setLong(1, delta.revision)
        it.setString(2, delta.observedAt)
        it.setString(3, Instant.now().toString())
        it.setString(4, delta.snapshotDigest)
        it.setInt(5, if (delta.withdrawn) 1 else 0)
        it.setString(6, delta.origin)
        it.setString(7, delta.root)
        check(it.executeUpdate() == 1)
    }
    return changed
}

private fun activateSnapshot(
    path: Path,
    snapshot: SharedCatalog,
    digest: String,
    locations: Sequence<SharedLocation> = snapshot.locations.asSequence(),
    expectedCount: Int = snapshot.locations.size,
    preparedIndex: Path? = null,
    expectedPages: Int = 0,
    deadline: Long? = null,
    comparisonBase: CatalogCursor? = null,
    beforeCommit: (Connection) -> Unit = {},
) {
    fun expired() = deadline?.let { System.nanoTime() - it >= 0 } == true
    if (expired()) throw catalogPullDeferred()
    var deferredAfterPurge = false
    DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->
        val busyMillis = deadline?.let { TimeUnit.NANOSECONDS.toMillis(it - System.nanoTime()).coerceIn(0, 3000) } ?: 3000
        db.createStatement().use { it.execute("PRAGMA busy_timeout=$busyMillis") }
        if (preparedIndex != null) {
            db.prepareStatement("ATTACH DATABASE ? AS prepared").use {
                it.setString(1, preparedIndex.toAbsolutePath().toString())
                it.execute()
            }
        }
        db.createStatement().use {
            if (expired()) throw catalogPullDeferred()
            it.execute("PRAGMA temp_store=FILE")
            it.execute("BEGIN IMMEDIATE")
        }
        try {
            if (deadline != null) ProgressHandler.setHandler(db, 1_000, object : ProgressHandler() {
                override fun progress(): Int = if (expired()) 1 else 0
            })
            ensureOfflineCatalogTables(db)
            val storage = locationStorage(db)
            val slot = storageRoot(db, storage, snapshot.origin, snapshot.root)
            val current = cursor(db, snapshot.origin, snapshot.root)
            val alreadyActive = current != null && current.revision == snapshot.revision && current.digest == digest
            require(current == null || alreadyActive || snapshot.revision > current.revision && !current.withdrawn) {
                "Stale, conflicting, or withdrawn snapshot"
            }
            val pending = if (current == null && hasPendingRootTable(db)) readPendingRoot(db, snapshot.origin, snapshot.root) else null
            requireCompatiblePendingRoot(pending, snapshot.revision, digest)
            if (!alreadyActive && snapshot.withdrawn && retireWithdrawnCatalog(db, snapshot, digest, storage, slot)) {
                beforeCommit(db)
                if (expired()) throw catalogPullDeferred()
                db.createStatement().use { it.execute("COMMIT") }
                return
            }
            if (pending != null && purgePendingRootBatch(db, snapshot.origin, snapshot.root) != 0) {
                savePendingRoot(db, snapshot, digest, "", -1)
                if (expired()) throw catalogPullDeferred()
                db.createStatement().use { it.execute("COMMIT") }
                deferredAfterPurge = true
                return@use
            }
            if (alreadyActive) {
                ensurePathSearchIndex(db)
                beforeCommit(db)
                if (expired()) throw catalogPullDeferred()
                db.createStatement().use { it.execute("COMMIT") }
                return
            }
            if (comparisonBase != null) {
                if (current != comparisonBase) throw catalogPullDeferred()
                db.prepareStatement("""
                    SELECT 1 FROM prepared.prepared_comparison
                    WHERE id=1 AND base_revision=? AND base_digest=? AND target_digest=? AND phase='READY'
                """.trimIndent()).use {
                    it.setLong(1, comparisonBase.revision)
                    it.setString(2, comparisonBase.digest)
                    it.setString(3, digest)
                    it.executeQuery().use { rows -> require(rows.next()) { "Prepared comparison does not match its base" } }
                }
            }
            if (preparedIndex == null) {
                db.createStatement().use { statement ->
                    statement.execute("""
                        CREATE TEMP TABLE incoming_locations (
                            path TEXT PRIMARY KEY, sha256 TEXT NOT NULL,
                            size INTEGER NOT NULL, verified_at TEXT NOT NULL
                        ) WITHOUT ROWID
                    """.trimIndent())
                }
                db.prepareStatement("INSERT INTO incoming_locations VALUES (?,?,?,?)").use {
                    var inserted = 0
                    for (file in locations) {
                        it.setString(1, file.path)
                        it.setString(2, file.sha256)
                        it.setLong(3, file.size)
                        it.setString(4, file.verifiedAt)
                        it.addBatch()
                        inserted++
                        if (inserted % 512 == 0) {
                            it.executeBatch()
                            it.clearBatch()
                        }
                    }
                    require(inserted == expectedCount) { "Catalog location count did not match manifest" }
                    if (inserted % 512 != 0) it.executeBatch()
                }
            } else {
                db.createStatement().use { statement ->
                    val hasRecordedCount = statement.executeQuery(
                        "SELECT 1 FROM prepared.sqlite_master WHERE type='table' AND name='prepared_row_checkpoint'",
                    ).use { it.next() }
                    val count = if (hasRecordedCount) """
                        COALESCE((SELECT rows FROM prepared.prepared_row_checkpoint
                                  WHERE id=1 AND pages=prepared_catalog.pages),
                                 (SELECT COUNT(*) FROM prepared.incoming_locations))
                    """.trimIndent() else "(SELECT COUNT(*) FROM prepared.incoming_locations)"
                    statement.executeQuery("SELECT digest, pages, $count FROM prepared.prepared_catalog WHERE id=1").use {
                        require(it.next() && it.getString(1) == digest && it.getInt(2) == expectedPages && it.getLong(3) == expectedCount.toLong()) {
                            "Prepared catalog does not match its manifest"
                        }
                    }
                    statement.execute("CREATE TEMP VIEW incoming_locations AS SELECT path, sha256, size, verified_at FROM prepared.incoming_locations")
                }
            }
            val removalFilter = if (comparisonBase != null) {
                "path IN (SELECT path FROM prepared.prepared_changes WHERE removed=1)"
            } else {
                "NOT EXISTS (SELECT 1 FROM incoming_locations WHERE incoming_locations.path=$storage.path)"
            }
            db.prepareStatement("DELETE FROM $storage WHERE origin=? AND root=? AND $removalFilter").use {
                it.setString(1, snapshot.origin)
                it.setString(2, slot)
                it.executeUpdate()
            }
            val upserts = if (comparisonBase != null) {
                """
                    SELECT ?, ?, i.path, i.sha256, i.size, i.verified_at
                    FROM prepared.prepared_changes c CROSS JOIN incoming_locations i
                    WHERE c.removed=0 AND i.path=c.path
                """.trimIndent()
            } else {
                "SELECT ?, ?, path, sha256, size, verified_at FROM incoming_locations WHERE 1"
            }
            db.prepareStatement("""
                INSERT INTO $storage(origin, root, path, sha256, size, verified_at)
                $upserts
                ON CONFLICT(origin, root, path) DO UPDATE SET
                    sha256=excluded.sha256, size=excluded.size, verified_at=excluded.verified_at
                WHERE $storage.sha256 <> excluded.sha256
                   OR $storage.size <> excluded.size
                   OR $storage.verified_at <> excluded.verified_at
            """.trimIndent()).use {
                it.setString(1, snapshot.origin)
                it.setString(2, slot)
                it.executeUpdate()
            }
            writeActiveCatalogRoot(db, snapshot, digest, clearPending = current == null)
            // For a new index, populate the search index in bulk after loading
            // the active rows. Existing indexes are maintained by their triggers.
            ensurePathSearchIndex(db)
            beforeCommit(db)
            if (expired()) throw catalogPullDeferred()
            db.createStatement().use { it.execute("COMMIT") }
        } catch (failure: Exception) {
            if (deadline != null) ProgressHandler.clearHandler(db)
            runCatching { db.createStatement().use { it.execute("ROLLBACK") } }
                .exceptionOrNull()?.let(failure::addSuppressed)
            if (failure is java.sql.SQLException && failure.errorCode == 9 && expired()) throw catalogPullDeferred()
            throw failure
        }
    }
    if (deferredAfterPurge) throw CliktError(
        "Superseded unpublished catalog rows are still being cleared.", statusCode = CATALOG_DEFERRED_STATUS,
    )
}
