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
import vision.salient.choam.sync.SourceGuard
import vision.salient.choam.sync.SourceFingerprint
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal object RepositoryMovePlan {
    @Serializable
    private data class Plan(
        val schema: Int,
        val eligibleFiles: Int,
        val eligibleLogicalBytes: Long,
        val verifiedDestinationBytes: Long,
        val missingDestinationBytes: Long,
        val conflictingDestinationFiles: Int,
        val conflictingDestinationBytes: Long,
        val reportedAvailableDestinationBytes: Long?,
        val projectedAvailableDestinationBytes: Long?,
        val distinctSourceFiles: Int,
        val uniqueSourceLogicalBytes: Long,
        val logicalBytesWithRetainedHardLinks: Long,
        val logicalBytesWithUnknownLinkCount: Long,
        val reportedAllocatedSourceBytes: Long?,
        val catalogCopies: MovePlanCatalog.CopyEvidence?,
    )

    fun create(
        source: Path, destination: Path, local: MachineProfile, remote: MachineProfile, exclusions: List<String>,
        catalogConfig: String?,
    ): String {
        val catalog = catalogConfig?.let { MovePlanCatalog.read(Path.of(it)) }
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
        val manifestTimeout = TimeUnit.NANOSECONDS.toSeconds(deadline - System.nanoTime()).coerceAtMost(180)
        if (manifestTimeout < 1) throw CliktError("MOVE plan time budget exhausted")
        val checked = SendPreflight.checkRemoteFiles(
            listOf(source.toString()), destination.toString(), remote, route, pairs, manifestTimeoutSeconds = manifestTimeout,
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
                SendFileStatus.IDENTICAL -> {
                    if (fingerprint.sha256 == null || entry.remoteChecksum != fingerprint.sha256 ||
                        entry.remoteSize != fingerprint.size
                    ) throw CliktError("Destination content evidence did not match the MOVE manifest")
                    alreadyVerified = Math.addExact(alreadyVerified, fingerprint.size)
                }
                SendFileStatus.NEW ->
                    missingBytes = Math.addExact(missingBytes, fingerprint.size)
                SendFileStatus.CONFLICT -> {
                    conflicts++
                    conflictBytes = Math.addExact(conflictBytes, fingerprint.size)
                }
            }
        }
        var uniqueBytes = 0L
        var retainedLinkBytes = 0L
        var unknownLinkBytes = 0L
        val byIdentity = manifest.files.entries.groupBy { it.value.fileKey }
        for (links in byIdentity.values) {
            val fingerprint = links.first().value
            if (links.any { it.value != fingerprint }) throw CliktError("Source links changed during MOVE planning")
            val expectedIdentity = fingerprint.copy(sha256 = null)
            val counts = links.map { (relative, _) ->
                if (deadline - System.nanoTime() <= 0) throw CliktError("MOVE plan time budget exhausted")
                val file = source.resolve(relative)
                val count = runCatching { (Files.getAttribute(file, "unix:nlink", NOFOLLOW_LINKS) as? Number)?.toLong() }.getOrNull()
                if (runCatching { SourceGuard.moveIdentity(file) }.getOrNull() != expectedIdentity) {
                    throw CliktError("The source changed during MOVE planning")
                }
                count
            }.toSet()
            uniqueBytes = Math.addExact(uniqueBytes, fingerprint.size)
            val linkCount = counts.singleOrNull()
            if (linkCount == null || linkCount < links.size.toLong()) {
                unknownLinkBytes = Math.addExact(unknownLinkBytes, fingerprint.size)
            } else if (linkCount > links.size) {
                retainedLinkBytes = Math.addExact(retainedLinkBytes, fingerprint.size)
            }
        }
        val capacityTimeout = TimeUnit.NANOSECONDS.toSeconds(deadline - System.nanoTime()).coerceAtMost(10)
        val available = if (capacityTimeout > 0) readAvailableBytes(destination, remote, route, capacityTimeout) else null
        val representatives = byIdentity.values.map { links ->
            val (relative, fingerprint) = links.first()
            source.resolve(relative) to fingerprint
        }
        val allocated = readAllocatedBytes(representatives, deadline)
        val catalogCopies = catalog?.inspect(manifest.files.values, deadline)
        return Json.encodeToString(Plan.serializer(), Plan(
            schema = 3,
            eligibleFiles = manifest.files.size, eligibleLogicalBytes = logicalBytes,
            verifiedDestinationBytes = alreadyVerified, missingDestinationBytes = missingBytes,
            conflictingDestinationFiles = conflicts, conflictingDestinationBytes = conflictBytes,
            reportedAvailableDestinationBytes = available,
            projectedAvailableDestinationBytes = available?.takeIf { conflicts == 0 }?.minus(missingBytes),
            distinctSourceFiles = byIdentity.size,
            uniqueSourceLogicalBytes = uniqueBytes,
            logicalBytesWithRetainedHardLinks = retainedLinkBytes,
            logicalBytesWithUnknownLinkCount = unknownLinkBytes,
            reportedAllocatedSourceBytes = allocated,
            catalogCopies = catalogCopies,
        ))
    }

    /** Measure filesystem-reported allocation once per inode, without inferring reclaimable space. */
    private fun readAllocatedBytes(files: List<Pair<Path, SourceFingerprint>>, deadline: Long): Long? {
        val platform = System.getProperty("os.name")
        val command = when {
            platform.startsWith("Mac") -> listOf("/usr/bin/stat", "-f", "%b|512|%z|%d|%i")
            platform == "Linux" -> listOf("/usr/bin/stat", "-c", "%b|%B|%s|%d|%i")
            else -> return null
        }
        var total = 0L
        for (batch in files.chunked(48)) {
            val remaining = TimeUnit.NANOSECONDS.toSeconds(deadline - System.nanoTime()).coerceAtMost(10)
            if (remaining < 1) return null
            val paths = batch.map { it.first.toString() }
            if (paths.sumOf { it.toByteArray(Charsets.UTF_8).size + 1 } > 64 * 1024) return null
            val result = runCatching {
                runBounded(lowPriority(command + paths), timeoutSeconds = remaining)
            }.getOrNull() ?: return null
            if (!result.ok) return null
            val rows = result.output.trim().lines()
            if (rows.size != batch.size) return null
            for ((index, row) in rows.withIndex()) {
                if (deadline - System.nanoTime() <= 0) return null
                val (file, fingerprint) = batch[index]
                val fields = row.split('|').map { it.toLongOrNull() ?: return null }
                if (fields.size != 5) return null
                val (blocks, unit, size, device, inode) = fields
                val identity = runCatching {
                    Files.readAttributes(file, "unix:dev,ino", NOFOLLOW_LINKS)
                }.getOrNull() ?: return null
                if (blocks < 0 || unit <= 0) return null
                if (size != fingerprint.size ||
                    (identity["dev"] as? Number)?.toLong() != device ||
                    (identity["ino"] as? Number)?.toLong() != inode ||
                    runCatching { SourceGuard.moveIdentity(file) }.getOrNull() != fingerprint.copy(sha256 = null)
                ) throw CliktError("The source changed during MOVE allocation measurement")
                total = runCatching { Math.addExact(total, Math.multiplyExact(blocks, unit)) }.getOrNull() ?: return null
            }
        }
        return total
    }

    private fun readAvailableBytes(destination: Path, remote: MachineProfile, route: NetworkRoute, timeout: Long): Long? {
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
            val result = runBounded(command, stdin = script, timeoutSeconds = timeout)
            if (result.timedOut || result.exitCode != 0) return@runCatching null
            val lastRow = result.output.trim().lines().last()
            val match = Regex("^.+?\\s+\\d+\\s+\\d+\\s+(\\d+)\\s+\\d+%\\s+.+$").matchEntire(lastRow)
            match?.groupValues?.get(1)?.toLongOrNull()?.let { Math.multiplyExact(it, 1024L) }
        }.getOrNull()
    }
}
