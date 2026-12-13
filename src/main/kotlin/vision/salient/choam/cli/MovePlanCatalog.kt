package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktError
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import vision.salient.choam.sync.SourceFingerprint
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Historical copy evidence on explicitly mapped physical devices. */
internal class MovePlanCatalog private constructor(
    private val index: Path,
    private val otherDeviceRoots: Set<Pair<String, String>>,
) {
    @Serializable
    data class CopyEvidence(
        val filesWithCopyOnOtherMappedDevice: Int,
        val filesWithoutMappedCopyEvidence: Int,
        val filesWithIncompleteLookup: Int,
    )

    private enum class Match { FOUND, NO_EVIDENCE, INCOMPLETE }
    private data class Content(val sha256: String, val size: Long)

    fun inspect(files: Collection<SourceFingerprint>, deadline: Long): CopyEvidence {
        val end = minOf(deadline, System.nanoTime() + TimeUnit.SECONDS.toNanos(5))
        if (end - System.nanoTime() <= 0) return CopyEvidence(0, 0, files.size)
        if (otherDeviceRoots.isEmpty()) return CopyEvidence(0, files.size, 0)
        val results = mutableMapOf<Content, Match>()
        val counts = IntArray(Match.entries.size)
        val now = Instant.now()
        try {
            DriverManager.getConnection("jdbc:sqlite:${index.toUri()}?mode=ro").use { db ->
                db.createStatement().use {
                    it.execute("PRAGMA query_only=ON")
                    it.execute("PRAGMA busy_timeout=500")
                }
                db.autoCommit = false
                db.prepareStatement("""
                    SELECT l.origin, l.root, l.size, l.verified_at, r.withdrawn
                    FROM (
                        SELECT origin, root, size, verified_at
                        FROM offline_locations INDEXED BY offline_locations_content
                        WHERE sha256=?
                        LIMIT 257
                    ) AS l
                    LEFT JOIN offline_roots AS r ON r.origin=l.origin AND r.root=l.root
                """.trimIndent()).use { query ->
                    for (file in files) {
                        val content = file.sha256?.let { Content(it, file.size) }
                        val result = content?.let { results[it] } ?: if (
                            content == null || results.size >= 1_024 || end - System.nanoTime() <= 0
                        ) Match.INCOMPLETE else {
                            query.setString(1, content.sha256)
                            val found = query.executeQuery().use { rows ->
                                var visited = 0
                                var matched = false
                                while (end - System.nanoTime() > 0 && rows.next()) {
                                    if (++visited > 256) break
                                    val withdrawn = rows.getBoolean(5)
                                    if (withdrawn || rows.wasNull() || rows.getLong(3) != content.size ||
                                        (rows.getString(1) to rows.getString(2)) !in otherDeviceRoots
                                    ) continue
                                    val verified = runCatching { Instant.parse(rows.getString(4)) }.getOrNull()
                                    if (verified != null && verified <= now) {
                                        matched = true
                                        break
                                    }
                                }
                                when {
                                    matched -> Match.FOUND
                                    visited > 256 || end - System.nanoTime() <= 0 -> Match.INCOMPLETE
                                    else -> Match.NO_EVIDENCE
                                }
                            }
                            results[content] = found
                            found
                        }
                        counts[result.ordinal]++
                    }
                }
            }
        } catch (_: SQLException) {
            // Database or schema availability cannot establish the absence of copies.
            return CopyEvidence(0, 0, files.size)
        }
        return CopyEvidence(counts[Match.FOUND.ordinal], counts[Match.NO_EVIDENCE.ordinal], counts[Match.INCOMPLETE.ordinal])
    }

    @Serializable
    private data class Config(val index: String, val sourcePhysicalDevice: String, val physicalDevices: List<Binding>)

    @Serializable
    private data class Binding(val origin: String, val root: String, val physicalDevice: String)

    companion object {
        fun read(path: Path): MovePlanCatalog = try {
            require(Files.isRegularFile(path, NOFOLLOW_LINKS))
            val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(65_537) }
            require(bytes.size <= 65_536)
            val config = Json { ignoreUnknownKeys = true }.decodeFromString(Config.serializer(), bytes.decodeToString())
            val index = Path.of(config.index)
            require(index.isAbsolute && index.normalize() == index && config.physicalDevices.size <= 256)
            val source = canonicalUuid(config.sourcePhysicalDevice)
            val mappings = mutableMapOf<Pair<String, String>, String>()
            for (binding in config.physicalDevices) {
                val key = canonicalUuid(binding.origin) to canonicalUuid(binding.root)
                val device = canonicalUuid(binding.physicalDevice)
                val previous = mappings.put(key, device)
                require(previous == null || previous == device)
            }
            require(source in mappings.values)
            MovePlanCatalog(index, mappings.filterValues { it != source }.keys)
        } catch (_: Exception) {
            throw CliktError("Could not read a valid MOVE plan catalog mapping.")
        }

        private fun canonicalUuid(value: String): String =
            UUID.fromString(value).toString().also { require(it.equals(value, ignoreCase = true)) }
    }
}
