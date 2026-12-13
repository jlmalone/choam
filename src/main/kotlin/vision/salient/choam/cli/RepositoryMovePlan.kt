package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktError
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import vision.salient.choam.config.MachineProfile
import vision.salient.choam.lowPriority
import vision.salient.choam.network.NetworkDetector
import vision.salient.choam.network.NetworkRoute
import vision.salient.choam.niceRemote
import vision.salient.choam.runBounded
import vision.salient.choam.sync.DirectoryMoveManifest
import vision.salient.choam.sync.PreflightOutcome
import vision.salient.choam.sync.SendFileStatus
import vision.salient.choam.sync.SendPreflight
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal object RepositoryMovePlan {
    @Serializable
    private data class Plan(
        val schema: Int = 1,
        val eligibleFiles: Int,
        val eligibleLogicalBytes: Long,
        val verifiedDestinationBytes: Long,
        val missingDestinationBytes: Long,
        val conflictingDestinationFiles: Int,
        val conflictingDestinationBytes: Long,
        val reportedAvailableDestinationBytes: Long?,
        val projectedAvailableDestinationBytes: Long?,
    )

    fun create(
        source: Path, destination: Path, local: MachineProfile, remote: MachineProfile, exclusions: List<String>,
    ): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(300)
        val manifest = try {
            DirectoryMoveManifest.capture(source, exclusions, maxEntries = 100_000) {
                if (deadline - System.nanoTime() <= 0) throw IOException("MOVE plan time budget exhausted")
            }
        } catch (error: Exception) {
            throw CliktError("Could not capture MOVE plan: ${error.message}")
        }
        val route = NetworkDetector().detectBestRoute(local, remote)
        val pairs = manifest.files.keys.map { relative -> source.resolve(relative).toFile() to "$destination/$relative" }
        val checked = SendPreflight.checkRemoteFiles(
            listOf(source.toString()), destination.toString(), remote, route, pairs, manifestTimeoutSeconds = 180,
        ) as? PreflightOutcome.Resolved ?: throw CliktError("Could not establish destination evidence for the MOVE plan")
        val byDestination = checked.result.entries.associateBy { it.remotePath }
        if (byDestination.size != manifest.files.size || checked.result.entries.size != manifest.files.size) {
            throw CliktError("Incomplete destination evidence for the MOVE plan")
        }
        var logicalBytes = 0L
        var alreadyVerified = 0L
        var missingBytes = 0L
        var conflicts = 0
        var conflictBytes = 0L
        for ((relative, fingerprint) in manifest.files) {
            val entry = byDestination["$destination/$relative"] ?: throw CliktError("Missing MOVE plan entry")
            if (entry.localSize != fingerprint.size ||
                (entry.localChecksum != null && entry.localChecksum != fingerprint.sha256)
            ) throw CliktError("The source changed during MOVE planning")
            logicalBytes = Math.addExact(logicalBytes, fingerprint.size)
            when (entry.status) {
                SendFileStatus.IDENTICAL ->
                    alreadyVerified = Math.addExact(alreadyVerified, fingerprint.size)
                SendFileStatus.NEW ->
                    missingBytes = Math.addExact(missingBytes, fingerprint.size)
                SendFileStatus.CONFLICT -> {
                    conflicts++
                    conflictBytes = Math.addExact(conflictBytes, fingerprint.size)
                }
            }
        }
        val available = readAvailableBytes(destination, remote, route)
        return Json.encodeToString(Plan.serializer(), Plan(
            eligibleFiles = manifest.files.size, eligibleLogicalBytes = logicalBytes,
            verifiedDestinationBytes = alreadyVerified, missingDestinationBytes = missingBytes,
            conflictingDestinationFiles = conflicts, conflictingDestinationBytes = conflictBytes,
            reportedAvailableDestinationBytes = available,
            projectedAvailableDestinationBytes = available?.takeIf { conflicts == 0 }?.minus(missingBytes),
        ))
    }

    private fun readAvailableBytes(destination: Path, remote: MachineProfile, route: NetworkRoute): Long? {
        val user = remote.sshUser ?: return null
        val path = destination.toString().replace("'", "'\\''")
        val script = """
            path='$path'
            while [ ! -d "${'$'}path" ]; do
                [ "${'$'}path" != / ] || exit 1
                [ ! -e "${'$'}path" ] && [ ! -L "${'$'}path" ] || exit 1
                path="${'$'}{path%/*}"
                [ -n "${'$'}path" ] || path=/
            done
            [ ! -L "${'$'}path" ] || exit 1
            LC_ALL=C df -Pk "${'$'}path"
        """.trimIndent()
        val command = lowPriority(listOf(
            "ssh", "-p", remote.sshPort.toString(), "-o", "BatchMode=yes",
            "-o", "StrictHostKeyChecking=yes", "-o", "ConnectTimeout=5",
            "--", "$user@${route.targetAddress}", niceRemote("sh -s"),
        ))
        return runCatching {
            val result = runBounded(command, stdin = script, timeoutSeconds = 10)
            if (result.timedOut || result.exitCode != 0) return@runCatching null
            val lastRow = result.output.trim().lines().last()
            val match = Regex("^.+?\\s+\\d+\\s+\\d+\\s+(\\d+)\\s+\\d+%\\s+.+$").matchEntire(lastRow)
            match?.groupValues?.get(1)?.toLongOrNull()?.let { Math.multiplyExact(it, 1024L) }
        }.getOrNull()
    }
}
