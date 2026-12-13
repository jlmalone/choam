package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import vision.salient.choam.dag.ConfigResolver
import vision.salient.choam.network.NetworkDetector
import vision.salient.choam.sync.MoveCleanupJournal
import vision.salient.choam.sync.MoveRegistryReconciler
import vision.salient.choam.sync.MoveUnixFsProof
import vision.salient.choam.sync.PostTransferVerifier
import vision.salient.choam.sync.QueueRunLock
import vision.salient.choam.sync.SourceFingerprint
import vision.salient.choam.sync.moveCleanupStage
import vision.salient.choam.sync.moveCleanupSourceAbsent
import vision.salient.choam.sync.moveHostsOverlap
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.sql.SQLException
import java.time.Instant
import java.util.UUID

class MoveCleanupCommand : CliktCommand(
    name = "move-cleanup",
    help = "Inspect a local MOVE cleanup attempt or list unresolved registry work for a queue entry."
) {
    private val attemptId by argument(help = "Cleanup attempt UUID from a MOVE diagnostic").optional()
    private val queueEntry by option("--queue-entry", help = "List receipts without recorded registry completion for this exact queue entry.")
    private val before by option("--before", help = "Continuation cursor from the previous registry work page.")
    private val applyRegistry by option(
        "--apply-registry", help = "Recheck the destination and reconcile the exact unified registry location."
    ).flag()
    private val restoreStaged by option(
        "--restore-staged", help = "Restore a retained staged file to an unoccupied original name."
    ).flag()

    override fun run() {
        if (applyRegistry && restoreStaged) throw CliktError("Choose either registry replay or staged restoration.")
        val journal = MoveCleanupJournal()
        val entry = queueEntry
        if (entry != null) {
            if (entry.isBlank() || attemptId != null || applyRegistry || restoreStaged) {
                throw CliktError("Supply one queue entry ID for read-only lookup.")
            }
            val cursor = before?.let {
                it.toLongOrNull()?.takeIf { value -> value > 0 }
                    ?: throw CliktError("Expected a positive continuation cursor.")
            }
            val rows = try {
                journal.unresolvedRegistryWork(entry, cursor, 101)
            } catch (_: SQLException) {
                throw CliktError("Could not read the local MOVE cleanup journal.")
            }
            if (rows.isEmpty()) echo("No receipts without recorded registry completion for this queue entry.")
            for (row in rows.take(100)) {
                echo("${row.attemptId}  ${row.outcome ?: "PENDING"}  ${row.sourcePath}")
            }
            if (rows.size > 100) echo("Request the next page for this queue entry with --before ${rows[99].cursor}.")
            return
        }
        if (before != null) throw CliktError("--before requires --queue-entry.")
        val requestedId = attemptId ?: throw CliktError("Supply a cleanup attempt UUID or --queue-entry.")
        val id = try {
            UUID.fromString(requestedId)
        } catch (_: IllegalArgumentException) {
            throw CliktError("Expected a cleanup attempt UUID.")
        }
        if (!id.toString().equals(requestedId, ignoreCase = true)) {
            throw CliktError("Expected a cleanup attempt UUID.")
        }
        val attempt = try {
            journal.findAttempt(id)
        } catch (_: SQLException) {
            throw CliktError("Could not read the local MOVE cleanup journal.")
        } ?: throw CliktError("No cleanup attempt found for $id.")

        val sourceCondition = try {
            val attributes = Files.readAttributes(
                Path.of(attempt.sourcePath), BasicFileAttributes::class.java, NOFOLLOW_LINKS
            )
            val changeTime = attempt.sourceChangeTime?.let {
                (Files.getAttribute(Path.of(attempt.sourcePath), "unix:ctime", NOFOLLOW_LINKS) as? FileTime)
                    ?.toInstant()?.toString()
            }
            if (attributes.isRegularFile && attributes.fileKey()?.toString() == attempt.sourceFileKey &&
                attributes.size() == attempt.sourceSize &&
                attributes.lastModifiedTime().toInstant().toString() == attempt.sourceMtime &&
                changeTime == attempt.sourceChangeTime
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
        attempt.destinationOrigin?.let { echo("  Bound catalog origin: $it") }
        echo("  Verified bytes: ${attempt.sourceSize}")
        echo("  Verified SHA-256: ${attempt.sourceSha256}")
        attempt.unixFsCid?.let { echo("  UnixFS identity recorded: $it") }
        echo("  Cleanup authorized: ${attempt.authorizedAt}")
        echo("  Recorded outcome: ${attempt.outcome ?: "PENDING"}")
        val staged = moveCleanupStage(Path.of(attempt.sourcePath), attempt.id)
        if (!Files.notExists(staged, NOFOLLOW_LINKS)) echo("  Staged source may remain: $staged")
        attempt.finishedAt?.let { echo("  Outcome recorded: $it") }
        if (attempt.registrySourceMachine != null) {
            echo("  Registry reconciliation recorded: ${attempt.registryReconciledAt ?: "unknown"}")
        }
        if (applyRegistry) reconcile(journal, attempt)
        if (restoreStaged) {
            val lock = QueueRunLock()
            if (!lock.tryAcquire()) throw CliktError("Another queue processor is active.")
            lock.use {
                val current = journal.findAttempt(UUID.fromString(attempt.id))
                    ?: throw CliktError("Cleanup receipt is unavailable.")
                val result = journal.restoreStaged(current)
                if (!result.passed) throw CliktError(result.detail)
                echo(result.detail)
            }
        }
    }

    private fun reconcile(journal: MoveCleanupJournal, attempt: MoveCleanupJournal.Attempt) {
        val sourceMachine = attempt.registrySourceMachine
            ?: throw CliktError("This attempt has no recorded registry source authority.")
        val source = Path.of(attempt.sourcePath)
        val interrupted = attempt.outcome == null && attempt.finishedAt == null
        val recorded = attempt.outcome in setOf("REMOVAL_CONFIRMED", "ABSENCE_RECONCILED") && attempt.finishedAt != null
        val unconfirmed = attempt.outcome == "REMOVAL_UNCONFIRMED" && attempt.finishedAt != null
        if (!recorded && !unconfirmed && !(interrupted && source.isAbsolute && attempt.sourceParentKey != null)) {
            throw CliktError("Registry replay requires a recorded cleanup outcome or an interrupted attempt with source parent evidence.")
        }
        val destinationOnly = unconfirmed || attempt.sourceParentKey == null
        fun requireSourceAbsence() {
            if (!moveCleanupSourceAbsent(source, attempt.id, attempt.sourceParentKey, attempt.stageParentKey)) {
                throw CliktError("The original and staged source must both be absent, and any remaining parent directories must match the receipt.")
            }
        }
        val config = ConfigResolver.resolve()
        val local = TargetResolver(config).findLocalMachine()
        val remote = config.machines.values.distinct().singleOrNull { it.name == attempt.destinationMachine }
        if (local == null || local.name != sourceMachine || remote == null || moveHostsOverlap(local, remote)) {
            throw CliktError("Configured source or destination does not match the recorded attempt.")
        }
        val fingerprint = SourceFingerprint(
            Instant.parse(attempt.sourceMtime), attempt.sourceSize, attempt.sourceSha256
        )
        val lock = QueueRunLock()
        if (!lock.tryAcquire()) throw CliktError("Another queue processor is active.")
        lock.use {
            if (journal.findAttempt(UUID.fromString(attempt.id)) != attempt) {
                throw CliktError("The cleanup receipt changed. Inspect the current receipt before retrying.")
            }
            if (!destinationOnly) requireSourceAbsence()
            val route = NetworkDetector().detectBestRoute(local, remote)
            if (!PostTransferVerifier.verifySingleFile(
                    Path.of(attempt.sourcePath).toFile(), attempt.destinationPath, remote, route, fingerprint
                )
            ) throw CliktError("Current destination bytes could not be verified.")
            if (!destinationOnly) requireSourceAbsence()
            if (interrupted) {
                val reconciled = try {
                    journal.reconcileInterruptedAbsence(attempt)
                } catch (_: SQLException) {
                    false
                }
                if (!reconciled) throw CliktError("Interrupted cleanup absence could not be recorded.")
                echo("Recorded current source absence. The original unlink remains unconfirmed.")
            }
            val registry = Path.of(System.getProperty("user.home"), ".choam", "unified_registry.db")
            val unixFsCid = attempt.unixFsCid?.takeIf(MoveUnixFsProof::accepts)
            val observed = MoveRegistryReconciler.observeDestination(registry, remote.name, attempt.destinationPath, fingerprint, unixFsCid)
            if (!observed.passed) throw CliktError(observed.detail)
            if (destinationOnly) {
                val reason = if (unconfirmed) "removal was unconfirmed" else "the receipt has no source parent identity"
                echo("Verified destination location recorded. Source location retained because $reason.")
                return
            }
            requireSourceAbsence()
            val reconciliation = MoveRegistryReconciler.reconcile(
                registry,
                sourceMachine, attempt.sourcePath, remote.name, attempt.destinationPath, fingerprint, unixFsCid,
            ) { moveCleanupSourceAbsent(source, attempt.id, attempt.sourceParentKey, attempt.stageParentKey) }
            val result = journal.recordRegistryResult(attempt.id, reconciliation)
            if (!result.passed) throw CliktError(result.detail)
            echo(result.detail)
        }
    }
}
