package vision.salient.choam.cli

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.Instant

/** Cached mount metadata scoped to the catalog's enrolled machine. */
@Serializable
internal data class FleetStorageObservation(
    val state: String,
    val expectedMount: String,
    val observedAt: String? = null,
    val deviceLabel: String? = null,
    val reportedTotalBytes: Long? = null,
    val reportedFreeBytes: Long? = null,
) {
    @Serializable
    private data class Cache(val schema: Int, val machines: List<Machine>)

    @Serializable
    private data class Machine(
        val id: String,
        val machineID: String? = null,
        val observed: Double? = null,
        val drives: List<Drive>,
    )

    @Serializable
    private data class Drive(val device: String, val mount: String, val total: Long, val free: Long)

    companion object {
        private val decoder = Json { ignoreUnknownKeys = true }
        private val dateReference = Instant.parse("2001-01-01T00:00:00Z")
        private const val MAX_BYTES = 256 * 1024

        fun read(path: Path, origin: String, expectedMount: Path): FleetStorageObservation {
            val mount = expectedMount.toString()
            val cache = runCatching {
                require(Files.isRegularFile(path, NOFOLLOW_LINKS))
                val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
                require(bytes.size <= MAX_BYTES)
                decoder.decodeFromString(Cache.serializer(), bytes.decodeToString(throwOnInvalidSequence = true))
                    .also { require(it.schema == 1) }
            }.getOrNull() ?: return FleetStorageObservation("STORAGE_CACHE_UNAVAILABLE", mount)

            val candidates = cache.machines.filter { it.id == "machine:$origin" }
            if (candidates.isEmpty()) return FleetStorageObservation("MACHINE_NOT_OBSERVED_IN_CACHE", mount)
            val machine = candidates.singleOrNull()?.takeIf { it.machineID.equals(origin, ignoreCase = true) }
                ?: return FleetStorageObservation("CACHED_MACHINE_IDENTITY_UNVERIFIED", mount)
            val now = Instant.now()
            val seconds = machine.observed?.takeIf { it.isFinite() && it >= 0 }
                ?: return FleetStorageObservation("CACHED_OBSERVATION_TIME_UNVERIFIED", mount)
            val observed = dateReference.plusMillis((seconds * 1000).toLong())
            if (observed > now) return FleetStorageObservation("CACHED_OBSERVATION_TIME_UNVERIFIED", mount)
            val matches = machine.drives.filter { it.mount == mount }
            if (matches.isEmpty()) return FleetStorageObservation("MOUNT_NOT_LISTED_IN_CACHE", mount, observed.toString())
            val drive = matches.singleOrNull()?.takeIf { it.device.isNotBlank() && it.total > 0 && it.free in 0L..it.total }
                ?: return FleetStorageObservation("CACHED_MOUNT_EVIDENCE_UNVERIFIED", mount, observed.toString())
            return FleetStorageObservation("CACHED_MOUNT_OBSERVED", mount, observed.toString(), drive.device, drive.total, drive.free)
        }
    }
}
