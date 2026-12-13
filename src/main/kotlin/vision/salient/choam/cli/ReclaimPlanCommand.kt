package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.long
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import vision.salient.choam.dag.ConfigResolver
import vision.salient.choam.sync.alwaysExcludedRsyncPatterns
import vision.salient.choam.sync.moveHostsOverlap
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit

internal class ReclaimPlanCommand : CliktCommand(
    name = "reclaim-plan", help = "Rank read-only MOVE proposals for explicitly selected repositories."
) {
    private val repositories by argument(help = "Up to eight configured repositories").multiple(required = true)
    private val from by option("--from", help = "Configured source machine").required()
    private val to by option("--to", help = "Configured destination machine").required()
    private val targetBytes by option("--target-bytes", help = "Desired free-space increase in bytes").long()
    private val planDevices by option("--plan-devices", help = "Private repository device mapping JSON for bound copy evidence.")

    private enum class ReviewOrder {
        VERIFIED_INDEPENDENT_DESTINATION, VERIFIED_DESTINATION, TRANSFER_AND_VERIFY_FIRST, DESTINATION_CAPACITY_UNKNOWN,
        INSUFFICIENT_REPORTED_CAPACITY, CONFLICTS_REQUIRE_REVIEW, NO_RECLAIMABLE_ALLOCATION_EVIDENCE,
        NO_ELIGIBLE_FILES, EVIDENCE_UNAVAILABLE,
    }

    @Serializable
    private data class Proposal(
        val repository: String,
        val reviewOrder: String,
        val plan: RepositoryMovePlan.Plan?,
        val reason: String?,
        val potentialAllocationMeetsTarget: Boolean?,
    )

    @Serializable
    private data class Report(
        val schema: Int,
        val startedAt: String,
        val finishedAt: String,
        val targetBytes: Long?,
        val proposals: List<Proposal>,
    )

    override fun run() {
        require(repositories.size in 1..8 && repositories.toSet().size == repositories.size) {
            "Specify one to eight distinct repositories"
        }
        require(targetBytes?.let { it > 0 } ?: true) { "Expected a positive space target" }
        val config = try {
            ConfigResolver.resolve()
        } catch (error: Exception) {
            throw CliktError("Could not load CHOAM configuration: ${error.message}")
        }
        val source = config.machines[from] ?: throw CliktError("Source machine is not configured.")
        val destination = config.machines[to] ?: throw CliktError("Destination machine is not configured.")
        if (from == to || moveHostsOverlap(source, destination)) throw CliktError("Source and destination identify the same machine.")
        if (TargetResolver(config).findLocalMachine() != source) throw CliktError("Run the proposal on the configured source machine.")

        val started = Instant.now()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(300)
        val devices = planDevices?.let { MovePlanDeviceMap.read(Path.of(it)) }
        val defaultExclusions = alwaysExcludedRsyncPatterns().toSet()
        val proposals = repositories.map { name ->
            val sourcePath = source.repositories[name]?.let { normalizedRoot(it) }
            val destinationPath = destination.repositories[name]?.let { normalizedRoot(it) }
            val exclusions = (config.repositories[name]?.excludePatterns ?: config.defaultSyncRules.excludePatterns)
                .filterNot(defaultExclusions::contains)
            val plan = try {
                if (deadline - System.nanoTime() <= 0) throw CliktError("Shared planning budget exhausted.")
                if (sourcePath == null || destinationPath == null) {
                    throw CliktError("Repository requires normalized absolute paths on both machines.")
                }
                RepositoryMovePlan.inspect(
                    sourcePath, destinationPath, source, destination, exclusions, deadline, deviceBinding = devices?.get(name),
                )
            } catch (error: CliktError) {
                return@map Proposal(name, ReviewOrder.EVIDENCE_UNAVAILABLE.name, null, error.message, null)
            }
            val freeAfter = plan.projectedAvailableDestinationBytes
            val review = when {
                plan.eligibleFiles == 0 -> ReviewOrder.NO_ELIGIBLE_FILES
                plan.conflictingDestinationFiles > 0 -> ReviewOrder.CONFLICTS_REQUIRE_REVIEW
                plan.possibleReclaimableAllocationBytes == 0L -> ReviewOrder.NO_RECLAIMABLE_ALLOCATION_EVIDENCE
                plan.minimumVerifiedIndependentCopiesPerFile == 1 -> ReviewOrder.VERIFIED_INDEPENDENT_DESTINATION
                plan.verifiedDestinationFiles == plan.eligibleFiles -> ReviewOrder.VERIFIED_DESTINATION
                freeAfter == null -> ReviewOrder.DESTINATION_CAPACITY_UNKNOWN
                freeAfter < 0 -> ReviewOrder.INSUFFICIENT_REPORTED_CAPACITY
                else -> ReviewOrder.TRANSFER_AND_VERIFY_FIRST
            }
            val meetsTarget = targetBytes?.let { target -> plan.possibleReclaimableAllocationBytes?.let { it >= target } }
            val reason = when (review) {
                ReviewOrder.NO_ELIGIBLE_FILES -> "No source files are eligible for this proposal."
                ReviewOrder.NO_RECLAIMABLE_ALLOCATION_EVIDENCE -> "The inspected source files provide no candidate allocation to reclaim."
                else -> null
            }
            Proposal(name, review.name, plan, reason, meetsTarget)
        }.sortedWith(compareBy<Proposal> { ReviewOrder.valueOf(it.reviewOrder).ordinal }
            .thenByDescending { it.plan?.possibleReclaimableAllocationBytes ?: -1L }
            .thenBy { it.repository })
        echo(Json.encodeToString(Report.serializer(), Report(2, started.toString(), Instant.now().toString(), targetBytes, proposals)))
    }

    private fun normalizedRoot(value: String): Path? = runCatching { Path.of(value) }.getOrNull()
        ?.takeIf { it.isAbsolute && it.parent != null && it.normalize() == it }
}
