package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.parameters.arguments.argument
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.TimeUnit
import kotlin.system.measureTimeMillis

@Serializable
private data class MaintenanceConfiguration(
    val format: Int,
    val sietchExecutable: String,
    val indexPath: String,
    val sshConfigPath: String,
    val enrollmentPaths: List<String>,
    val peers: List<PeerCatalog>,
    val scanSeconds: Long = 60,
    val maxEntries: Long = 10_000,
    val maxHashBytes: Long = 1_610_612_736,
    val totalSeconds: Long = 110,
)

@Serializable
private data class PeerCatalog(val host: String, val origin: String, val root: String)

internal class OfflineMaintenanceCommand : CliktCommand(name = "maintain", help = "Run one bounded offline catalog maintenance cycle") {
    private val configPath by argument("configuration-file")

    override fun run() {
        val file = Path.of(configPath).toRealPath()
        val config = Files.newInputStream(file).use {
            val bytes = it.readNBytes(16_385)
            require(bytes.size <= 16_384) { "Maintenance configuration is too large" }
            Json.decodeFromString<MaintenanceConfiguration>(bytes.decodeToString(throwOnInvalidSequence = true))
        }
        validate(config)
        val lockPath = Path.of(config.indexPath).parent.resolve("maintenance.lock")
        FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
            val lock = channel.tryLock() ?: throw CliktError("Catalog maintenance is already active")
            lock.use { maintain(config) }
        }
    }

    private fun validate(config: MaintenanceConfiguration) {
        require(config.format == 1 && config.enrollmentPaths.size in 1..4 && config.peers.size in 1..4)
        require(config.enrollmentPaths.distinct().size == config.enrollmentPaths.size && config.peers.distinct().size == config.peers.size)
        val paths = config.enrollmentPaths + listOf(config.sietchExecutable, config.indexPath, config.sshConfigPath)
        require(paths.all { Path.of(it).isAbsolute }) { "Maintenance paths must be absolute" }
        require(config.scanSeconds in 1..120 && config.maxEntries in 1..20_000 &&
            config.maxHashBytes in 0..2_147_483_648L && config.totalSeconds in 1..300)
    }

    private fun maintain(config: MaintenanceConfiguration) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(config.totalSeconds)
        val choam = listOf(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("java.class.path"), "vision.salient.choam.MainKt", "offline-catalog",
        )
        var failures = 0
        var permissionRequired = false
        for ((position, enrollment) in config.enrollmentPaths.withIndex()) {
            val scan = listOf(
                config.sietchExecutable, "observe", "--max-seconds", config.scanSeconds.toString(),
                "--max-entries", config.maxEntries.toString(), "--max-hash-bytes", config.maxHashBytes.toString(),
                enrollment,
            )
            val scanStatus = stage("scan ${position + 1}", scan, config.scanSeconds + 12, deadline)
            if (scanStatus == 77) permissionRequired = true
            if (scanStatus != 0 ||
                stage("publish ${position + 1}", choam + listOf("publish", enrollment, config.indexPath), 8, deadline) != 0
            ) failures++
        }
        for ((position, peer) in config.peers.withIndex()) {
            val pull = choam + listOf(
                "pull", "--ssh-config", config.sshConfigPath,
                peer.host, peer.origin, peer.root, config.indexPath,
            )
            if (stage("pull ${position + 1}", pull, 34, deadline) != 0) failures++
        }
        if (permissionRequired) {
            throw CliktError("$failures maintenance stages did not complete. Restore the scheduled scanner's volume and state access.",
                statusCode = 77)
        }
        if (failures != 0) throw CliktError("$failures maintenance stages did not complete")
    }

    private fun stage(label: String, command: List<String>, seconds: Long, deadline: Long): Int? {
        var status: Int? = null
        val elapsed = measureTimeMillis {
            val remaining = minOf(TimeUnit.SECONDS.toNanos(seconds), deadline - System.nanoTime())
            if (remaining <= 0) return null
            runCatching {
                val process = ProcessBuilder(listOf("/usr/bin/nice", "-n", "19") + command).inheritIO().start()
                try {
                    if (process.waitFor(remaining, TimeUnit.NANOSECONDS)) status = process.exitValue()
                } finally {
                    if (process.isAlive) {
                        process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                        process.destroyForcibly()
                    }
                }
            }.onFailure { echo("$label could not complete: ${it.javaClass.simpleName}", err = true) }
        }
        echo("$label elapsedMs=$elapsed exit=${status ?: "timeout-or-launch-failure"}", err = true)
        return status
    }
}
