package vision.salient.choam.cli

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.StreamReadConstraints
import com.fasterxml.jackson.core.StreamReadFeature
import vision.salient.sietch.core.PublishedObservationRows
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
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

/** An ephemeral sorted copy of the public fields from one complete local observation. */
internal class CatalogObservationStage private constructor(
    private val database: Path,
    private val connection: Connection,
    override val originId: String,
    override val rootId: String,
    override val revision: Long,
    override val observedAt: String,
    override val count: Int,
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
            Files.deleteIfExists(database)
        }
    }

    companion object {
        private const val MAX_OBSERVATION_BYTES = 1024L * 1024 * 1024
        private const val MAX_ENTRIES = 4096 * 512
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
            val database = Files.createTempFile("choam-catalog-observation-", ".db")
            try {
                val connection = DriverManager.getConnection("jdbc:sqlite:${database.toAbsolutePath()}")
                try {
                    connection.createStatement().use { statement ->
                        statement.execute("PRAGMA page_size=4096")
                        statement.execute("PRAGMA max_page_count=196608")
                        statement.execute("PRAGMA journal_mode=OFF")
                        statement.execute(
                            """
                            CREATE TABLE locations (
                                sort_key BLOB PRIMARY KEY, path TEXT NOT NULL, sha256 TEXT NOT NULL,
                                size INTEGER NOT NULL, verified_at TEXT NOT NULL
                            ) WITHOUT ROWID
                            """.trimIndent()
                        )
                    }
                    connection.autoCommit = false
                    return Files.newInputStream(observation, NOFOLLOW_LINKS).use { input ->
                        parserFactory.createParser(input).use { parser ->
                            readObservation(database, connection, parser, check)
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

        private fun readObservation(
            database: Path, connection: Connection, parser: JsonParser, check: () -> Unit,
        ): CatalogObservationStage {
            require(parser.nextToken() == JsonToken.START_OBJECT) { "Invalid observation object" }
            var origin: String? = null
            var root: String? = null
            var revision: Long? = null
            var observedAt: String? = null
            var count: Int? = null
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                check()
                val field = parser.currentName()
                parser.nextToken()
                when (field) {
                    "originId" -> origin = parser.requiredString()
                    "rootId" -> root = parser.requiredString()
                    "revision" -> revision = parser.requiredLong()
                    "observedAt" -> observedAt = parser.requiredString()
                    "files" -> count = stageLocations(connection, parser, check)
                    else -> error("Unexpected observation field")
                }
            }
            require(parser.currentToken() == JsonToken.END_OBJECT && parser.nextToken() == null) {
                "Incomplete observation or unexpected trailing data"
            }
            return CatalogObservationStage(
                database, connection, requireNotNull(origin), requireNotNull(root), requireNotNull(revision),
                requireNotNull(observedAt), requireNotNull(count),
            )
        }

        private fun stageLocations(connection: Connection, parser: JsonParser, check: () -> Unit): Int {
            require(parser.currentToken() == JsonToken.START_ARRAY) { "Invalid observation files" }
            var count = 0
            connection.prepareStatement("INSERT INTO locations VALUES (?, ?, ?, ?, ?)").use { statement ->
                while (parser.nextToken() == JsonToken.START_OBJECT) {
                    check()
                    require(++count <= MAX_ENTRIES) { "Observation entry limit exceeded" }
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
                }
            }
            require(parser.currentToken() == JsonToken.END_ARRAY) { "Incomplete observation files" }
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
