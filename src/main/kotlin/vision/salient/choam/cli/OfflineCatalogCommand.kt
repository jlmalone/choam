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
private data class SharedEnrollment(val format: Int, val originId: String, val rootId: String)

class OfflineCatalogCommand : CliktCommand(name = "offline-catalog") {
    init { subcommands(PublishCatalog(), PullCatalog()) }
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
                val previous = if (Files.exists(path)) decodeSnapshot(readBounded(path)).first else null
                require(previous == null || previous.origin == local.originId)
                if (previous?.withdrawn == true) {
                    require(withdraw) { "Withdrawn roots must be enrolled under a new root ID" }
                    val (_, digest) = decodeSnapshot(readBounded(path))
                    activateSnapshot(Path.of(index), previous, digest)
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
                    activateSnapshot(Path.of(index), snapshot, digest(payload))
                    return
                }
                val envelope = Json.encodeToString(SnapshotEnvelope.serializer(), SnapshotEnvelope(1, digest(payload), payload))
                require(envelope.toByteArray().size <= MAX_SNAPSHOT_BYTES)
                val staged = Files.createTempFile(directory, "snapshot-", ".tmp")
                try {
                    Files.writeString(staged, envelope)
                    Files.move(staged, path, REPLACE_EXISTING, ATOMIC_MOVE)
                } finally {
                    Files.deleteIfExists(staged)
                }
                activateSnapshot(Path.of(index), snapshot, digest(payload))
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
        val command = mutableListOf("/usr/bin/ssh")
        sshConfig?.let { command.addAll(listOf("-F", Path.of(it).toAbsolutePath().toString())) }
        command.addAll(listOf(
            "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes", "-o", "ClearAllForwardings=yes",
            "-o", "ConnectTimeout=5", "-o", "ServerAliveInterval=5", "-o", "ServerAliveCountMax=2", peer,
            "nice -n 19 /bin/cat \"\$HOME/.sietch/shared/$expectedRoot.json\"",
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
        val (snapshot, digest) = decodeSnapshot(bytes.decodeToString(throwOnInvalidSequence = true))
        require(snapshot.origin == expectedOrigin && snapshot.root == expectedRoot) { "Snapshot outside enrolled scope" }
        activateSnapshot(Path.of(index), snapshot, digest)
        echo("Local index at revision ${snapshot.revision}")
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

private fun decodeSnapshot(input: String): Pair<SharedCatalog, String> {
    val envelope = Json.decodeFromString<SnapshotEnvelope>(input)
    require(envelope.format == 1 && envelope.digest == digest(envelope.payload)) { "Invalid snapshot envelope" }
    val snapshot = Json.decodeFromString<SharedCatalog>(envelope.payload)
    validate(snapshot)
    return snapshot to envelope.digest
}

private fun validate(catalog: SharedCatalog) {
    checkUuid(catalog.origin)
    checkUuid(catalog.root)
    require(catalog.revision > 0 && (!catalog.withdrawn || catalog.locations.isEmpty()))
    Instant.parse(catalog.observedAt)
    val paths = mutableSetOf<String>()
    for (file in catalog.locations) {
        val components = file.path.split('/')
        require(components.all { it.isNotEmpty() && it != "." && it != ".." && it != ".sietchignore" }
            && '\u0000' !in file.path && paths.add(file.path))
        require(file.size >= 0 && file.sha256.matches(sha256Pattern))
        Instant.parse(file.verifiedAt)
    }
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
