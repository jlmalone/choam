package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import vision.salient.sietch.core.RootObservation
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val MAX_SNAPSHOT_BYTES = 8 * 1024 * 1024
private val enrollmentJson = Json { ignoreUnknownKeys = true }
private val sha256Pattern = Regex("[a-f0-9]{64}")

@Serializable
private data class SharedLocation(val path: String, val sha256: String, val size: Long, val verifiedAt: String)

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

class OfflineCatalogCommand : CliktCommand(name = "offline-catalog") {
    init { subcommands(PublishCatalog(), PullCatalog(), OfflineMaintenanceCommand()) }
    override fun run() = Unit
}

private class PublishCatalog : CliktCommand(name = "publish") {
    private val enrollment by argument()
    private val index by argument()
    private val withdraw by option("--withdraw").flag()

    override fun run() {
        val enrollmentPath = Path.of(enrollment).toAbsolutePath()
        val scope = enrollmentJson.decodeFromString<SharedEnrollment>(readBounded(enrollmentPath))
        require(scope.format == 1)
        checkUuid(scope.originId)
        checkUuid(scope.rootId)
        val local = Json.decodeFromString<RootObservation>(
            readBounded(enrollmentPath.parent.resolve(scope.rootId).resolve("observation.json")),
        )
        require(local.originId == scope.originId && local.rootId == scope.rootId)
        val directory = Path.of(System.getProperty("user.home"), ".sietch", "shared")
        Files.createDirectories(directory)
        val path = directory.resolve("${local.rootId}.json")
        java.nio.channels.FileChannel.open(
            directory.resolve("${local.rootId}.lock"),
            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE,
        ).use { channel ->
            channel.lock().use {
                val published = if (Files.exists(path)) decodeSnapshot(readBounded(path)) else null
                val previous = published?.first
                require(previous == null || previous.origin == local.originId)
                if (previous?.withdrawn == true) {
                    require(withdraw) { "Withdrawn roots must be enrolled under a new root ID" }
                    val digest = requireNotNull(published).second
                    activateSnapshot(Path.of(index), previous, digest)
                    writePublication(directory.resolve("${previous.root}.head"), "${previous.revision} $digest")
                    return
                }
                val revision = if (withdraw) Math.addExact(maxOf(local.revision, previous?.revision ?: 0L), 1L)
                    else local.revision
                val snapshot = SharedCatalog(
                    local.originId, local.rootId, revision,
                    if (withdraw) Instant.now().toString() else local.observedAt, withdraw,
                    if (withdraw) emptyList() else local.files.map {
                        SharedLocation(it.relativePath, it.sha256, it.size, it.verifiedAt)
                    },
                )
                validate(snapshot)
                val payload = Json.encodeToString(SharedCatalog.serializer(), snapshot)
                if (previous != null && previous.revision >= revision) {
                    require(previous == snapshot) { "Publication would overwrite a current revision" }
                    val existingDigest = requireNotNull(published).second
                    activateSnapshot(Path.of(index), previous, existingDigest)
                    val head = directory.resolve("${snapshot.root}.head")
                    val expected = "$revision $existingDigest"
                    if (Files.notExists(head) || Files.size(head) != expected.length.toLong() ||
                        readBounded(head) != expected
                    ) {
                        writePublication(head, expected)
                    }
                    echo("Catalog unchanged at revision $revision")
                    return
                }
                val envelope = encodeEnvelope(1, payload)
                val delta = previous?.let { createDelta(it, snapshot, digest(payload)) }
                if (delta != null) {
                    val encoded = encodeEnvelope(2, Json.encodeToString(CatalogDelta.serializer(), delta))
                    if (encoded.toByteArray().size < envelope.toByteArray().size) {
                        writePublication(directory.resolve("${snapshot.root}.${delta.baseRevision}.delta"), encoded)
                    }
                }
                writePublication(path, envelope)
                writePublication(directory.resolve("${snapshot.root}.head"), "$revision ${digest(payload)}")
                pruneDeltas(directory, snapshot.root, revision)
                val localIndex = Path.of(index)
                if (delta != null && readCursor(localIndex, snapshot.origin, snapshot.root)?.revision == delta.baseRevision) {
                    val changed = activateDelta(localIndex, delta)
                    echo("Changed $changed local locations")
                } else {
                    activateSnapshot(localIndex, snapshot, digest(payload))
                }
                echo("Published revision $revision")
            }
        }
    }
}

private class PullCatalog : CliktCommand(name = "pull") {
    private val peer by argument()
    private val expectedOrigin by argument()
    private val expectedRoot by argument()
    private val index by argument()
    private val sshConfig by option("--ssh-config", help = "Private OpenSSH configuration for this exchange")

    override fun run() {
        require(peer.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.@-]*"))) { "Invalid SSH destination" }
        checkUuid(expectedOrigin)
        checkUuid(expectedRoot)
        val localIndex = Path.of(index)
        val current = readCursor(localIndex, expectedOrigin, expectedRoot)
        val base = "\"\$HOME/.sietch/shared/$expectedRoot"
        val remote = if (current == null) {
            "nice -n 19 /bin/cat ${base}.json\""
        } else {
            val localRevision = current.revision
            val next = Math.addExact(localRevision, 1L)
            require(current.digest.matches(sha256Pattern))
            "head=''; if test -r ${base}.head\"; then head=\$(nice -n 19 /bin/cat ${base}.head\"); fi; " +
                "case \"\$head\" in " +
                "'$localRevision ${current.digest}') printf 'unchanged';; " +
                "'$next '*) if test -r ${base}.$localRevision.delta\"; " +
                "then nice -n 19 /bin/cat ${base}.$localRevision.delta\"; " +
                "else nice -n 19 /bin/cat ${base}.json\"; fi;; " +
                "*) nice -n 19 /bin/cat ${base}.json\";; esac"
        }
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
        }, 30_000)
        val bytes = try {
            val received = process.inputStream.use { it.readNBytes(MAX_SNAPSHOT_BYTES + 1) }
            require(received.size <= MAX_SNAPSHOT_BYTES)
            check(process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() == 0) { "Snapshot SSH read failed" }
            received
        } finally {
            timer.cancel()
            if (process.isAlive) process.destroyForcibly()
        }
        val response = bytes.decodeToString(throwOnInvalidSequence = true)
        if (response == "unchanged" && current != null) {
            echo("Local index unchanged at revision ${current.revision}, received ${bytes.size} bytes")
            return
        }
        val envelope = decodeEnvelope(response)
        if (envelope.format == 2) {
            val delta = Json.decodeFromString<CatalogDelta>(envelope.payload)
            require(delta.origin == expectedOrigin && delta.root == expectedRoot) { "Delta outside enrolled scope" }
            val rowsChanged = activateDelta(localIndex, delta)
            echo("Local index at revision ${delta.revision}, received ${bytes.size} bytes, changed $rowsChanged locations")
            return
        }
        val (snapshot, digest) = decodeSnapshot(response)
        require(snapshot.origin == expectedOrigin && snapshot.root == expectedRoot) { "Snapshot outside enrolled scope" }
        activateSnapshot(localIndex, snapshot, digest)
        echo("Local index at revision ${snapshot.revision}, received ${bytes.size} bytes (snapshot)")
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

private fun decodeSnapshot(input: String): Pair<SharedCatalog, String> {
    val envelope = decodeEnvelope(input)
    require(envelope.format == 1) { "Unsupported catalog snapshot format" }
    val snapshot = Json.decodeFromString<SharedCatalog>(envelope.payload)
    validate(snapshot)
    return snapshot to envelope.digest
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
            val base = path.fileName.toString().removePrefix("$root.").removeSuffix(".delta").toLongOrNull()
            if (base != null && base < revision - 14) Files.deleteIfExists(path)
        }
    }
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

private fun validate(catalog: SharedCatalog) {
    checkUuid(catalog.origin)
    checkUuid(catalog.root)
    require(catalog.revision > 0 && (!catalog.withdrawn || catalog.locations.isEmpty()))
    Instant.parse(catalog.observedAt)
    val paths = mutableSetOf<String>()
    for (file in catalog.locations) {
        require(isShareablePath(file.path) && paths.add(file.path))
        require(file.size >= 0 && file.sha256.matches(sha256Pattern))
        Instant.parse(file.verifiedAt)
    }
}

private fun isShareablePath(path: String): Boolean = '\u0000' !in path &&
    path.split('/').all { it.isNotEmpty() && it != "." && it != ".." && it != ".sietchignore" }

private data class CatalogCursor(val revision: Long, val digest: String, val withdrawn: Boolean)

private fun cursor(db: Connection, origin: String, root: String): CatalogCursor? =
    db.prepareStatement("SELECT revision, digest, withdrawn FROM offline_roots WHERE origin=? AND root=?").use {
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

private fun activateDelta(path: Path, delta: CatalogDelta): Int {
    validate(SharedCatalog(delta.origin, delta.root, delta.revision, delta.observedAt, delta.withdrawn, delta.changed))
    require(delta.baseRevision > 0 && delta.revision > delta.baseRevision &&
        delta.baseDigest.matches(sha256Pattern) && delta.snapshotDigest.matches(sha256Pattern))
    val removals = delta.removed.toSet()
    require(removals.size == delta.removed.size && removals.all(::isShareablePath) &&
        delta.changed.none { it.path in removals })

    return DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->
        db.createStatement().use {
            it.execute("PRAGMA busy_timeout=3000")
            it.execute("BEGIN IMMEDIATE")
        }
        try {
            val current = cursor(db, delta.origin, delta.root) ?: error("Missing base revision")
            val duplicate = current.revision == delta.revision && current.digest == delta.snapshotDigest
            val changed = if (duplicate) 0 else {
                require(!current.withdrawn && current.revision == delta.baseRevision && current.digest == delta.baseDigest) {
                    "Delta base revision or digest does not match"
                }
                applyLocationChanges(db, delta)
            }
            db.createStatement().use { it.execute("COMMIT") }
            changed
        } catch (failure: Exception) {
            runCatching { db.createStatement().use { it.execute("ROLLBACK") } }
                .exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }
}

private fun applyLocationChanges(db: Connection, delta: CatalogDelta): Int {
    var changed = 0
    db.prepareStatement("DELETE FROM offline_locations WHERE origin=? AND root=? AND path=?").use {
        for (path in delta.removed) {
            it.setString(1, delta.origin)
            it.setString(2, delta.root)
            it.setString(3, path)
            check(it.executeUpdate() == 1) { "Delta removes a missing location" }
            changed++
        }
    }
    db.prepareStatement("""
        INSERT INTO offline_locations VALUES (?,?,?,?,?,?)
        ON CONFLICT(origin, root, path) DO UPDATE SET
        sha256=excluded.sha256, size=excluded.size, verified_at=excluded.verified_at
    """.trimIndent()).use {
        for (file in delta.changed) {
            it.setString(1, delta.origin)
            it.setString(2, delta.root)
            it.setString(3, file.path)
            it.setString(4, file.sha256)
            it.setLong(5, file.size)
            it.setString(6, file.verifiedAt)
            changed += it.executeUpdate()
        }
    }
    if (delta.withdrawn) {
        db.prepareStatement("SELECT 1 FROM offline_locations WHERE origin=? AND root=? LIMIT 1").use {
            it.setString(1, delta.origin)
            it.setString(2, delta.root)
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

private fun activateSnapshot(path: Path, snapshot: SharedCatalog, digest: String) {
    DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->
        db.createStatement().use {
            it.execute("PRAGMA busy_timeout=3000")
            it.execute("BEGIN IMMEDIATE")
        }
        try {
            db.createStatement().use {
                it.execute("""
                    CREATE TABLE IF NOT EXISTS offline_roots (
                        origin TEXT NOT NULL, root TEXT NOT NULL, revision INTEGER NOT NULL,
                        observed_at TEXT NOT NULL, exchanged_at TEXT NOT NULL, digest TEXT NOT NULL,
                        withdrawn INTEGER NOT NULL, PRIMARY KEY(origin, root)
                    )
                """.trimIndent())
                it.execute("""
                    CREATE TABLE IF NOT EXISTS offline_locations (
                        origin TEXT NOT NULL, root TEXT NOT NULL, path TEXT NOT NULL, sha256 TEXT NOT NULL,
                        size INTEGER NOT NULL, verified_at TEXT NOT NULL, PRIMARY KEY(origin, root, path)
                    )
                """.trimIndent())
                it.execute("CREATE INDEX IF NOT EXISTS offline_locations_content ON offline_locations(sha256)")
            }
            db.prepareStatement("SELECT revision, digest, withdrawn FROM offline_roots WHERE origin=? AND root=?").use {
                it.setString(1, snapshot.origin)
                it.setString(2, snapshot.root)
                it.executeQuery().use { rows ->
                    if (rows.next()) {
                        val revision = rows.getLong(1)
                        if (snapshot.revision == revision && digest == rows.getString(2)) {
                            db.createStatement().use { statement -> statement.execute("COMMIT") }
                            return
                        }
                        require(snapshot.revision > revision && rows.getInt(3) == 0) {
                            "Stale, conflicting, or withdrawn snapshot"
                        }
                    }
                }
            }
            db.prepareStatement("DELETE FROM offline_locations WHERE origin=? AND root=?").use {
                it.setString(1, snapshot.origin)
                it.setString(2, snapshot.root)
                it.executeUpdate()
            }
            db.prepareStatement("INSERT INTO offline_locations VALUES (?,?,?,?,?,?)").use {
                for (file in snapshot.locations) {
                    it.setString(1, snapshot.origin)
                    it.setString(2, snapshot.root)
                    it.setString(3, file.path)
                    it.setString(4, file.sha256)
                    it.setLong(5, file.size)
                    it.setString(6, file.verifiedAt)
                    it.addBatch()
                }
                it.executeBatch()
            }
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
            db.createStatement().use { it.execute("COMMIT") }
        } catch (failure: Exception) {
            runCatching { db.createStatement().use { it.execute("ROLLBACK") } }
                .exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }
}
