package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktError
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.StreamReadConstraints
import com.fasterxml.jackson.core.StreamReadFeature
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import vision.salient.sietch.core.PublishedObservationRows
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.DriverManager

internal interface CatalogObservation : AutoCloseable {
    val originId: String
    val rootId: String
    val revision: Long
    val observedAt: String
    val count: Int
    fun locations(afterPath: String? = null, completedRows: Int = 0): Sequence<SharedLocation>
}

internal fun openCatalogObservation(path: Path, check: () -> Unit = {}): CatalogObservation {
    check()
    return PublishedObservationRows.open(path)?.let(::IndexedCatalogObservation) ?: CatalogObservationStage.open(path, check)
}

private class IndexedCatalogObservation(private val rows: PublishedObservationRows) : CatalogObservation {
    override val originId = rows.summary.originId
    override val rootId = rows.summary.rootId
    override val revision = rows.summary.revision
    override val observedAt = rows.summary.observedAt
    override val count = rows.summary.fileCount

    override fun locations(afterPath: String?, completedRows: Int): Sequence<SharedLocation> = rows.filesAfter(afterPath, completedRows).map {
        SharedLocation(it.relativePath, it.sha256, it.size, it.verifiedAt).also(::validateLocation)
    }

    override fun close() = rows.close()
}

/** A sorted stage of the public fields from one complete local observation. */
internal class CatalogObservationStage private constructor(
    private val database: Path,
    private val connection: Connection,
    override val originId: String,
    override val rootId: String,
    override val revision: Long,
    override val observedAt: String,
    override val count: Int,
    private val stageLock: FileChannel? = null,
) : CatalogObservation {
    override fun locations(afterPath: String?, completedRows: Int): Sequence<SharedLocation> = sequence {
        var after = afterPath?.toByteArray(Charsets.UTF_16BE) ?: ByteArray(0)
        while (true) {
            val batch = connection.prepareStatement(
                "SELECT sort_key, path, sha256, size, verified_at FROM locations WHERE sort_key > ? ORDER BY sort_key LIMIT 512"
            ).use { statement ->
                statement.setBytes(1, after)
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            after = rows.getBytes(1)
                            add(SharedLocation(rows.getString(2), rows.getString(3), rows.getLong(4), rows.getString(5)))
                        }
                    }
                }
            }
            if (batch.isEmpty()) break
            yieldAll(batch)
        }
    }

    override fun close() {
        try {
            connection.close()
        } finally {
            if (stageLock == null) Files.deleteIfExists(database) else stageLock.close()
        }
    }

    companion object {
        private const val MAX_OBSERVATION_BYTES = 1024L * 1024 * 1024
        private const val MAX_ENTRIES = 4096 * 512
        private val resumePrefix = "{\"files\":[{}".encodeToByteArray()

        @Serializable
        private data class Progress(
            val identity: String,
            val offset: Long = 0,
            val count: Int = 0,
            val origin: String? = null,
            val root: String? = null,
            val revision: Long? = null,
            val observedAt: String? = null,
            val complete: Boolean = false,
        )

        private val parserFactory = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(
                StreamReadConstraints.builder()
                    .maxStringLength(1024 * 1024)
                    .maxDocumentLength(MAX_OBSERVATION_BYTES)
                    .build()
            ).build()

        fun open(observation: Path, check: () -> Unit = {}): CatalogObservationStage {
            check()
            val identity = catalogObservationIdentity(observation)
            if (identity != null) return openPersistent(observation, identity, check)
            val database = Files.createTempFile("choam-catalog-observation-", ".db")
            try {
                val connection = DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath()}")
                try {
                    initialize(connection, persistent = false)
                    connection.autoCommit = false
                    return Files.newInputStream(observation, NOFOLLOW_LINKS).use { input ->
                        parserFactory.createParser(input).use { parser ->
                            val result = readObservation(connection, parser, Progress(""), 0, check) {}
                            stage(database, connection, result)
                        }
                    }.also {
                        check()
                        connection.commit()
                        check()
                    }
                } catch (error: Exception) {
                    connection.close()
                    throw error
                }
            } catch (error: Exception) {
                Files.deleteIfExists(database)
                throw error
            }
        }

        private fun initialize(connection: Connection, persistent: Boolean) {
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA page_size=4096")
                statement.execute("PRAGMA max_page_count=196608")
                statement.execute(if (persistent) "PRAGMA journal_mode=DELETE" else "PRAGMA journal_mode=OFF")
                statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS locations (
                        sort_key BLOB PRIMARY KEY, path TEXT NOT NULL, sha256 TEXT NOT NULL,
                        size INTEGER NOT NULL, verified_at TEXT NOT NULL
                    ) WITHOUT ROWID
                    """.trimIndent()
                )
                if (persistent) statement.execute(
                    "CREATE TABLE IF NOT EXISTS progress (id INTEGER PRIMARY KEY CHECK(id=1), state TEXT NOT NULL)"
                )
            }
        }

        private fun stage(database: Path, connection: Connection, progress: Progress, lock: FileChannel? = null) =
            CatalogObservationStage(database, connection, requireNotNull(progress.origin), requireNotNull(progress.root),
                requireNotNull(progress.revision), requireNotNull(progress.observedAt), progress.count, lock)

        private fun openPersistent(observation: Path, identity: String, check: () -> Unit): CatalogObservationStage {
            val database = observation.resolveSibling("choam-legacy-ingestion.db")
            val lockFile = observation.resolveSibling("choam-legacy-ingestion.lock")
            val lock = FileChannel.open(lockFile, CREATE, WRITE, NOFOLLOW_LINKS)
            try {
                if (lock.tryLock() == null) throw CliktError("Legacy observation ingestion is busy.", statusCode = CATALOG_DEFERRED_STATUS)
                if (Files.notExists(database, NOFOLLOW_LINKS)) {
                    Files.createFile(database, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                }
                require(Files.isRegularFile(database, NOFOLLOW_LINKS)) { "Invalid legacy observation stage" }
                val connection = DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath()}")
                try {
                    initialize(connection, persistent = true)
                    connection.autoCommit = false
                    val saved = connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT state FROM progress WHERE id=1").use { rows ->
                            if (rows.next()) runCatching { Json.decodeFromString<Progress>(rows.getString(1)) }.getOrNull() else null
                        }
                    }
                    fun save(progress: Progress) {
                        if (catalogObservationIdentity(observation) != identity) {
                            throw CliktError("Legacy observation changed. Publication deferred.", statusCode = CATALOG_DEFERRED_STATUS)
                        }
                        connection.prepareStatement("INSERT OR REPLACE INTO progress VALUES (1, ?)").use {
                            it.setString(1, Json.encodeToString(Progress.serializer(), progress))
                            it.executeUpdate()
                        }
                        connection.commit()
                    }
                    val result = FileChannel.open(observation, READ, NOFOLLOW_LINKS).use { channel ->
                        val size = channel.size()
                        require(size in 1..MAX_OBSERVATION_BYTES) { "Invalid legacy observation size" }
                        val start = saved?.takeIf { it.identity == identity && it.offset in 1..size &&
                            it.count in 0..MAX_ENTRIES && validCheckpoint(it, channel) }
                            ?: Progress(identity).also {
                                connection.createStatement().use { statement ->
                                    statement.executeUpdate("DELETE FROM progress")
                                    statement.executeUpdate("DELETE FROM locations")
                                }
                                connection.commit()
                            }
                        if (start.complete) start else {
                            channel.position(start.offset)
                            val input = Channels.newInputStream(channel)
                            val stream = if (start.offset == 0L) input else SequenceInputStream(resumePrefix.inputStream(), input)
                            parserFactory.createParser(stream).use { parser ->
                                val adjustment = if (start.offset == 0L) 0 else start.offset - resumePrefix.size
                                readObservation(connection, parser, start, adjustment, check, ::save)
                            }.also(::save)
                        }
                    }
                    check()
                    if (catalogObservationIdentity(observation) != identity) {
                        throw CliktError("Legacy observation changed. Publication deferred.", statusCode = CATALOG_DEFERRED_STATUS)
                    }
                    return stage(database, connection, result, lock)
                } catch (error: Exception) {
                    connection.close()
                    throw error
                }
            } catch (error: Exception) {
                lock.close()
                throw error
            }
        }

        private fun validCheckpoint(progress: Progress, channel: FileChannel): Boolean {
            if (progress.complete) {
                return progress.origin != null && progress.root != null &&
                    progress.revision != null && progress.observedAt != null
            }
            if (progress.count == 0) return false
            val boundary = ByteBuffer.allocate(1)
            return channel.read(boundary, progress.offset - 1) == 1 && boundary.get(0) == '}'.code.toByte()
        }

        private fun readObservation(
            connection: Connection, parser: JsonParser, start: Progress, adjustment: Long,
            check: () -> Unit, save: (Progress) -> Unit,
        ): Progress {
            require(parser.nextToken() == JsonToken.START_OBJECT) { "Invalid observation object" }
            var header = start
            var count: Int? = null
            if (start.offset != 0L) {
                // Recreate the enclosing object and array with one discarded entry.
                require(parser.nextToken() == JsonToken.FIELD_NAME && parser.currentName() == "files")
                require(parser.nextToken() == JsonToken.START_ARRAY)
                require(parser.nextToken() == JsonToken.START_OBJECT && parser.nextToken() == JsonToken.END_OBJECT)
                count = stageLocations(connection, parser, start.count, check) { rows, offset ->
                    save(header.copy(offset = offset + adjustment, count = rows))
                }
            }
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                check()
                val field = parser.currentName()
                parser.nextToken()
                when (field) {
                    "originId" -> {
                        require(header.origin == null)
                        header = header.copy(origin = parser.requiredString())
                    }
                    "rootId" -> {
                        require(header.root == null)
                        header = header.copy(root = parser.requiredString())
                    }
                    "revision" -> {
                        require(header.revision == null)
                        header = header.copy(revision = parser.requiredLong())
                    }
                    "observedAt" -> {
                        require(header.observedAt == null)
                        header = header.copy(observedAt = parser.requiredString())
                    }
                    "files" -> {
                        require(count == null && parser.currentToken() == JsonToken.START_ARRAY)
                        count = stageLocations(connection, parser, 0, check) { rows, offset ->
                            save(header.copy(offset = offset, count = rows))
                        }
                    }
                    else -> error("Unexpected observation field")
                }
            }
            require(parser.currentToken() == JsonToken.END_OBJECT && parser.nextToken() == null) {
                "Incomplete observation or unexpected trailing data"
            }
            require(header.origin != null && header.root != null && header.revision != null && header.observedAt != null)
            return header.copy(offset = parser.currentLocation().byteOffset + adjustment, count = requireNotNull(count), complete = true)
        }

        private fun stageLocations(
            connection: Connection, parser: JsonParser, initialCount: Int, check: () -> Unit, save: (Int, Long) -> Unit,
        ): Int {
            var count = initialCount
            var savedCount = initialCount
            var offset = 0L
            fun saveCompleted() {
                if (count > savedCount && offset > 0) {
                    save(count, offset)
                    savedCount = count
                }
            }
            connection.prepareStatement("INSERT INTO locations VALUES (?, ?, ?, ?, ?)").use { statement ->
                while (true) {
                    try {
                        check()
                    } catch (deferred: CliktError) {
                        if (deferred.statusCode == CATALOG_DEFERRED_STATUS) saveCompleted()
                        throw deferred
                    }
                    if (parser.nextToken() != JsonToken.START_OBJECT) break
                    require(count < MAX_ENTRIES) { "Observation entry limit exceeded" }
                    val location = readLocation(parser)
                    // UTF-16BE byte order matches the Kotlin string order used by published pages.
                    val key = location.path.toByteArray(Charsets.UTF_16BE)
                    require(key.toString(Charsets.UTF_16BE) == location.path) { "Invalid observation path encoding" }
                    statement.setBytes(1, key)
                    statement.setString(2, location.path)
                    statement.setString(3, location.sha256)
                    statement.setLong(4, location.size)
                    statement.setString(5, location.verifiedAt)
                    statement.executeUpdate()
                    count++
                    offset = parser.currentLocation().byteOffset
                    if (count % 256 == 0) saveCompleted()
                }
            }
            require(parser.currentToken() == JsonToken.END_ARRAY) { "Incomplete observation files" }
            saveCompleted()
            return count
        }

        private fun readLocation(parser: JsonParser): SharedLocation {
            var path: String? = null
            var sha256: String? = null
            var size: Long? = null
            var verifiedAt: String? = null
            var fingerprintPresent = false
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                val field = parser.currentName()
                parser.nextToken()
                when (field) {
                    "relativePath" -> path = parser.requiredString()
                    "sha256" -> sha256 = parser.requiredString()
                    "size" -> size = parser.requiredLong()
                    "verifiedAt" -> verifiedAt = parser.requiredString()
                    "fingerprint" -> {
                        parser.requiredString()
                        fingerprintPresent = true
                    }
                    else -> error("Unexpected observation file field")
                }
            }
            require(parser.currentToken() == JsonToken.END_OBJECT && fingerprintPresent)
            return SharedLocation(
                requireNotNull(path), requireNotNull(sha256), requireNotNull(size), requireNotNull(verifiedAt),
            ).also(::validateLocation)
        }

        private fun JsonParser.requiredString(): String {
            require(currentToken() == JsonToken.VALUE_STRING) { "Expected an observation string" }
            return text
        }

        private fun JsonParser.requiredLong(): Long {
            require(currentToken() == JsonToken.VALUE_NUMBER_INT) { "Expected an observation integer" }
            return longValue
        }
    }
}
