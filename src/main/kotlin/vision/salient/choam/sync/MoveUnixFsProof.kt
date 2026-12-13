package vision.salient.choam.sync

import vision.salient.choam.lowPriority
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Kubo's catalog importer configuration, checked against the guarded file identity. */
internal object MoveUnixFsProof {
    private val format = Regex("bafyb[a-z2-7]{54}")

    fun accepts(cid: String): Boolean = format.matches(cid)

    fun capture(guard: SourceGuard): String? {
        val path = Path.of(guard.sourcePath)
        val expected = guard.fingerprint.copy(sha256 = null)
        var process: Process? = null
        return try {
            if (SourceGuard.moveIdentity(path) != expected) return null
            val importer = ProcessBuilder(lowPriority(listOf(
                "ipfs", "--offline", "add", "--only-hash", "--cid-version=1", "-Q", "--", path.toString()
            ))).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            process = importer
            importer.outputStream.close()
            if (!importer.waitFor(20, TimeUnit.SECONDS) || importer.exitValue() != 0) return null
            val output = importer.inputStream.use { it.readNBytes(128) }
            if (output.size == 128 || SourceGuard.moveIdentity(path) != expected) return null
            output.toString(Charsets.US_ASCII).trim().takeIf(::accepts)
        } catch (_: IOException) {
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } finally {
            if (process?.isAlive == true) process.destroyForcibly()
            runCatching { process?.inputStream?.close() }
        }
    }
}
