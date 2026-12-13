package vision.salient.choam.sync

import mu.KotlinLogging
import vision.salient.choam.SSH_PROBE_TIMEOUT_SEC
import vision.salient.choam.config.MachineProfile
import vision.salient.choam.lowPriority
import vision.salient.choam.niceRemote
import vision.salient.choam.network.NetworkRoute
import vision.salient.choam.runBounded
import java.io.File
import java.security.MessageDigest

private val logger = KotlinLogging.logger {}

/**
 * Result of verifying a directory move. Includes hash-mismatch detail.
 */
data class DirectoryVerifyResult(
    val verified: Int,
    val failed: List<String>,
    /** Files where size matched but SHA-256 did not — potential corruption. */
    val hashMismatches: List<String>
)

/**
 * Content-backed post-transfer verification for MOVE operations.
 *
 * Every file is verified by BOTH size AND SHA-256. There is NO fallback to
 * size-only verification. If the remote hash cannot be obtained for any reason
 * (tool missing, SSH failure, unparsable output), the file is NOT verified and
 * the source is kept.
 *
 * Used by both QueueProcessor and SendCommand — one implementation, no drift.
 */
object PostTransferVerifier {

    /**
     * Verify a single remote file by size + SHA-256.
     * Returns true ONLY if both size and hash match.
     * Returns false (source kept) on any failure.
     */
    fun verifySingleFile(
        localFile: File,
        remotePath: String,
        machine: MachineProfile,
        route: NetworkRoute,
        sourceFingerprint: SourceFingerprint? = null
    ): Boolean {
        val user = machine.sshUser ?: run {
            logger.warn { "No SSH user for ${machine.name} — cannot verify" }
            return false
        }
        val host = route.targetAddress
        val port = machine.sshPort

        val remoteFull = if (remotePath.endsWith("/")) "$remotePath${localFile.name}" else remotePath
        val escapedPath = remoteFull.replace("'", "'\\''")

        val portArgs = if (port != 22) listOf("-p", "$port") else emptyList()
        val script = """
            target='$escapedPath'
            stamp() {
                stat -c '%s|%d|%i|%y|%z' "${'$'}1" 2>/dev/null ||
                    stat -f '%z|%d|%i|%m|%c' "${'$'}1" 2>/dev/null
            }
            [ -f "${'$'}target" ] && [ ! -L "${'$'}target" ] || exit 1
            before=${'$'}(stamp "${'$'}target") || exit 1
            HASH=${'$'}(shasum -a 256 < "${'$'}target" 2>/dev/null) ||
                HASH=${'$'}(sha256sum < "${'$'}target" 2>/dev/null) || exit 1
            [ -f "${'$'}target" ] && [ ! -L "${'$'}target" ] || exit 1
            after=${'$'}(stamp "${'$'}target") || exit 1
            [ "${'$'}before" = "${'$'}after" ] || exit 1
            printf '%s|%s\n' "${'$'}{before%%|*}" "${'$'}{HASH%% *}"
        """.trimIndent()

        val cmd = lowPriority(
            listOf("ssh") + portArgs + listOf(
                "-o", "ConnectTimeout=10",
                "-o", "BatchMode=yes",
                "-o", "StrictHostKeyChecking=yes",
                // Keepalives so a session that connects then stalls (saturated relay) is
                // dropped by ssh in ~60s instead of blocking the read forever.
                "-o", "ServerAliveInterval=15",
                "-o", "ServerAliveCountMax=4",
                "$user@$host",
                niceRemote("bash -s")
            )
        )

        return try {
            val res = runBounded(cmd, stdin = script, timeoutSeconds = SSH_PROBE_TIMEOUT_SEC)
            if (res.timedOut) {
                logger.warn { "Single-file verification SSH timed out for ${localFile.name} — source kept" }
                return false
            }
            val output = res.output.trim()
            val exitCode = res.exitCode

            if (exitCode != 0) {
                logger.warn { "Single-file verification SSH failed (exit=$exitCode) for ${localFile.name}" }
                return false
            }

            val parts = output.split("|")
            if (parts.size != 2) {
                logger.warn { "Single-file verification: unparsable output for ${localFile.name}: $output" }
                return false
            }

            val remoteSize = parts[0].toLongOrNull()
            val remoteHash = parts[1].takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }

            if (remoteSize == null) {
                logger.warn { "Single-file verification: invalid remote size for ${localFile.name}: ${parts[0]}" }
                return false
            }
            val expectedSize = sourceFingerprint?.size ?: localFile.length()
            if (remoteSize != expectedSize) {
                logger.warn { "Single-file verification: size mismatch for ${localFile.name}: expected=$expectedSize, remote=$remoteSize" }
                return false
            }
            if (remoteHash == null) {
                logger.warn { "Single-file verification: missing or invalid remote hash for ${localFile.name}: ${parts[1]}" }
                return false
            }

            val localHash = if (sourceFingerprint == null) computeSha256(localFile)
                else sourceFingerprint.sha256 ?: return false
            if (localHash != remoteHash) {
                logger.warn { "HASH MISMATCH for ${localFile.name}: local=$localHash, remote=$remoteHash — possible corruption" }
                return false
            }

            logger.info { "Verified: ${localFile.name} (size=$expectedSize, sha256=${localHash.take(12)}...)" }
            true
        } catch (e: Exception) {
            logger.warn { "Single-file verification failed for ${localFile.name}: ${e.message}" }
            false
        }
    }

    /**
     * Verify all files in a source directory exist on the remote with matching
     * size AND SHA-256. Does NOT delete files — caller handles deletion.
     *
     * @return DirectoryVerifyResult with verified count, failed paths, and hash mismatches
     */
    fun verifyDirectory(
        sourceDir: File,
        remoteDirPath: String,
        machine: MachineProfile,
        route: NetworkRoute
    ): DirectoryVerifyResult {
        val manifest = try {
            DirectoryMoveManifest.capture(sourceDir.toPath())
        } catch (error: java.io.IOException) {
            return DirectoryVerifyResult(0, listOf(error.message ?: "Source manifest unavailable"), emptyList())
        }
        return verifyDirectory(manifest, remoteDirPath, machine, route)
    }

    internal fun verifyDirectory(
        manifest: DirectoryMoveManifest,
        remoteDirPath: String,
        machine: MachineProfile,
        route: NetworkRoute
    ): DirectoryVerifyResult {
        val user = machine.sshUser
            ?: return DirectoryVerifyResult(0, listOf("SSH user not configured"), emptyList())
        val host = route.targetAddress
        val port = machine.sshPort

        val remoteBase = if (remoteDirPath.endsWith("/")) remoteDirPath.dropLast(1) else remoteDirPath
        val relativePaths = manifest.files.keys.toList()

        // Batch SSH: get size + SHA-256 for each remote file
        // Output uses a batch-local index so file names never enter the response grammar.
        val remoteData = mutableMapOf<String, Pair<Long, String?>>() // relPath -> (size, hash?)
        for (batch in relativePaths.chunked(200)) {
            val script = buildString {
                for ((index, relPath) in batch.withIndex()) {
                    val remoteFull = "$remoteBase/$relPath"
                    val escaped = remoteFull.replace("'", "'\\''")
                    appendLine("""
                        if [ -f '$escaped' ] && [ ! -L '$escaped' ] &&
                           { SIZE=${'$'}(stat -c '%s' '$escaped' 2>/dev/null) ||
                             SIZE=${'$'}(stat -f '%z' '$escaped' 2>/dev/null); } &&
                           { HASH=${'$'}(shasum -a 256 < '$escaped' 2>/dev/null) ||
                             HASH=${'$'}(sha256sum < '$escaped' 2>/dev/null); }; then
                            printf '%s|%s|%s\n' '$index' "${'$'}SIZE" "${'$'}{HASH%% *}"
                        else
                            printf '%s|MISSING|NONE\n' '$index'
                        fi
                    """.trimIndent())
                }
            }

            val portArgs = if (port != 22) listOf("-p", "$port") else emptyList()
            val cmd = lowPriority(listOf("ssh") + portArgs + listOf(
                "-o", "ConnectTimeout=10",
                "-o", "BatchMode=yes",
                "-o", "StrictHostKeyChecking=yes",
                "-o", "ServerAliveInterval=15",
                "-o", "ServerAliveCountMax=4",
                "$user@$host",
                niceRemote("bash -s")
            ))

            try {
                val res = runBounded(cmd, stdin = script, timeoutSeconds = SSH_PROBE_TIMEOUT_SEC)
                if (res.timedOut) {
                    logger.warn { "Directory verification batch SSH timed out — failing closed (source kept)" }
                    continue
                }
                val output = res.output
                val exitCode = res.exitCode

                if (exitCode != 0) {
                    logger.warn { "Directory verification batch SSH failed (exit=$exitCode)" }
                    // Don't parse partial output — fail closed
                    continue
                }

                val lines = output.lineSequence().filter { it.isNotBlank() }.toList()
                if (lines.size != batch.size) continue
                val verifiedBatch = mutableMapOf<String, Pair<Long, String?>>()
                var complete = true
                for ((index, line) in lines.withIndex()) {
                    val parts = line.split("|")
                    if (parts.size != 3 || parts[0] != index.toString()) {
                        complete = false
                        break
                    }
                    if (parts[1] == "MISSING" && parts[2] == "NONE") continue
                    val size = parts[1].toLongOrNull()
                    val hash = parts[2].takeIf {
                        it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' }
                    }
                    if (size == null || size < 0 || hash == null) {
                        complete = false
                        break
                    }
                    verifiedBatch[batch[index]] = size to hash
                }
                if (complete) remoteData.putAll(verifiedBatch)
            } catch (e: Exception) {
                logger.warn { "Directory verification batch SSH failed: ${e.message}" }
            }
        }

        val failed = mutableListOf<String>()
        val hashMismatches = mutableListOf<String>()
        for ((path, fingerprint) in manifest.files) {
            val remote = remoteData[path]
            if (remote == null || remote.first != fingerprint.size) {
                failed.add(path)
            } else if (remote.second != fingerprint.sha256) {
                failed.add(path)
                hashMismatches.add(path)
            }
        }
        return DirectoryVerifyResult(manifest.files.size - failed.size, failed, hashMismatches)
    }

    /**
     * Files a MOVE must verify on the destination: every file EXCEPT CHOAM's own
     * manifest. The manifest is never transferred (excluded from rsync in
     * QueueProcessor/SendCommand) and is rewritten on the destination by
     * ManifestWriter, so verifying it against the remote would always fail and wedge
     * an otherwise-complete move as a permanent partial-fail. Any directory that
     * already holds a manifest from a prior CHOAM operation hits this on the normal
     * path, so the verifier MUST mirror the transfer's exclusion. The same applies to
     * volatile junk (.DS_Store, *.tmp, *.part): rsync excludes it, so it is absent at the
     * destination — verifying it would fail closed and wedge every move of a folder that
     * contains one. Exposed for testing.
     */
    fun filesToVerify(sourceDir: File): List<File> =
        sourceDir.walkTopDown().filter { it.isFile && !isExcludedFromTree(it.name) }.toList()

    /**
     * Classify each source file as verified / failed / hash-mismatch against a map of
     * remote (size, hash?) keyed by path relative to [sourceDir]. A file is verified
     * only when BOTH size and SHA-256 match; missing remote data, a size mismatch, or a
     * missing remote hash all fail closed (no size-only fallback). Pure apart from
     * local hashing, so the verification decision is unit-testable without SSH.
     */
    fun classify(
        sourceDir: File,
        allFiles: List<File>,
        remoteData: Map<String, Pair<Long, String?>>
    ): DirectoryVerifyResult {
        val verified = mutableListOf<File>()
        val failed = mutableListOf<String>()
        val hashMismatches = mutableListOf<String>()

        for (file in allFiles) {
            val relPath = file.relativeTo(sourceDir).path
            val remote = remoteData[relPath]

            if (remote == null) {
                // No remote data: file missing or SSH failed
                failed.add(relPath)
                continue
            }

            val (remoteSize, remoteHash) = remote

            if (remoteSize != file.length()) {
                failed.add(relPath)
                logger.warn { "Size mismatch: $relPath local=${file.length()}, remote=$remoteSize" }
                continue
            }

            if (remoteHash == null) {
                // Size matches but no hash: fail closed, do NOT fall back to size-only
                failed.add(relPath)
                logger.warn { "Missing remote hash for $relPath, NOT verified (no size-only fallback)" }
                continue
            }

            val localHash = computeSha256(file)
            if (localHash != remoteHash) {
                hashMismatches.add(relPath)
                failed.add(relPath)
                logger.warn { "HASH MISMATCH: $relPath local=$localHash, remote=$remoteHash, possible corruption" }
                continue
            }

            verified.add(file)
        }

        return DirectoryVerifyResult(verified.size, failed, hashMismatches)
    }

    /** Compute SHA-256 of a local file. */
    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        file.inputStream().buffered().use { stream ->
            var n = stream.read(buffer)
            while (n != -1) {
                digest.update(buffer, 0, n)
                n = stream.read(buffer)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
