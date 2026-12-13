package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.parameters.arguments.argument
import vision.salient.choam.sync.MoveCleanupJournal
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.sql.SQLException
import java.util.UUID

class MoveCleanupCommand : CliktCommand(
    name = "move-cleanup",
    help = "Inspect one local MOVE cleanup attempt and the current source path."
) {
    private val attemptId by argument(help = "Cleanup attempt UUID from a MOVE diagnostic")

    override fun run() {
        val id = try {
            UUID.fromString(attemptId)
        } catch (_: IllegalArgumentException) {
            throw CliktError("Expected a cleanup attempt UUID.")
        }
        if (!id.toString().equals(attemptId, ignoreCase = true)) {
            throw CliktError("Expected a cleanup attempt UUID.")
        }
        val attempt = try {
            MoveCleanupJournal().findAttempt(id)
        } catch (_: SQLException) {
            throw CliktError("Could not read the local MOVE cleanup journal.")
        } ?: throw CliktError("No cleanup attempt found for $id.")

        val sourceCondition = try {
            val attributes = Files.readAttributes(
                Path.of(attempt.sourcePath), BasicFileAttributes::class.java, NOFOLLOW_LINKS
            )
            if (attributes.isRegularFile && attributes.fileKey()?.toString() == attempt.sourceFileKey &&
                attributes.size() == attempt.sourceSize &&
                attributes.lastModifiedTime().toInstant().toString() == attempt.sourceMtime
            ) "Present, recorded identity and metadata match" else "Present, identity or metadata differs"
        } catch (_: NoSuchFileException) {
            "Absent"
        } catch (_: IOException) {
            "Unknown"
        }

        echo("Cleanup attempt ${attempt.id}")
        attempt.queueEntryId?.let { echo("  Queue entry: $it") }
        echo("  Source: ${attempt.sourcePath}")
        echo("  Current source: $sourceCondition")
        echo("  Destination at verification: ${attempt.destinationMachine}:${attempt.destinationPath}")
        echo("  Verified bytes: ${attempt.sourceSize}")
        echo("  Verified SHA-256: ${attempt.sourceSha256}")
        echo("  Cleanup authorized: ${attempt.authorizedAt}")
        echo("  Recorded outcome: ${attempt.outcome ?: "PENDING"}")
        attempt.finishedAt?.let { echo("  Outcome recorded: $it") }
    }
}
