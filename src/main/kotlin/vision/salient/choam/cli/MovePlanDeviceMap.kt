package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktError
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import vision.salient.choam.sync.SendPreflight
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

/** Operator-assigned physical identity bound to currently observed mount metadata. */
@Serializable
internal data class MovePlanDeviceMap(val schema: Int, private val repositories: Map<String, Binding>) {
    @Serializable
    data class Root(val path: String, val device: String, val inode: String, val physicalDevice: String) {
        fun scope(): Path {
            val root = Path.of(path)
            require(root.isAbsolute && root.parent != null && root.normalize() == root)
            require(device.matches(Regex("-?[0-9]{1,20}")) && inode.matches(Regex("-?[0-9]{1,20}")))
            require(UUID.fromString(physicalDevice).toString() == physicalDevice)
            return root
        }
    }

    @Serializable
    data class Binding(val source: Root, val destination: Root, val destinationMachine: String) {
        fun requireSource(directory: Path) {
            val root = source.scope()
            val matched = runCatching {
                val attrs = Files.readAttributes(root, "unix:dev,ino,isDirectory", NOFOLLOW_LINKS)
                val device = Files.getAttribute(directory, "unix:dev", NOFOLLOW_LINKS)
                directory.startsWith(root) && directory.toRealPath() == directory && root.toRealPath() == root &&
                    attrs["isDirectory"] == true && attrs["dev"].toString() == source.device &&
                    attrs["ino"].toString() == source.inode && device.toString() == source.device
            }.getOrDefault(false)
            if (!matched) throw CliktError("Could not establish mapped source device identity.")
        }

        fun remoteScope(directory: Path): SendPreflight.DestinationDeviceScope {
            if (!directory.startsWith(destination.scope())) throw CliktError("Destination is outside the mapped root.")
            return SendPreflight.DestinationDeviceScope(
                destinationMachine, destination.path, destination.device, destination.inode,
            )
        }
    }

    operator fun get(name: String): Binding? = repositories[name]

    companion object {
        fun read(path: Path): MovePlanDeviceMap = try {
            require(Files.isRegularFile(path, NOFOLLOW_LINKS))
            val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(65_537) }
            require(bytes.size <= 65_536)
            Json.decodeFromString(serializer(), bytes.decodeToString(throwOnInvalidSequence = true)).also {
                require(it.schema == 1 && it.repositories.size in 1..8)
                for (binding in it.repositories.values) {
                    binding.source.scope()
                    binding.destination.scope()
                    require(UUID.fromString(binding.destinationMachine).toString() == binding.destinationMachine)
                }
            }
        } catch (_: Exception) {
            throw CliktError("Could not read a valid MOVE plan device mapping.")
        }
    }
}
