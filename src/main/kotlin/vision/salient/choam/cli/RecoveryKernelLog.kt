package vision.salient.choam.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Best-effort observations. Nothing here controls the rsync process. */
internal class RecoveryKernelLog(
    private val ssh: List<String>,
    private val source: String,
    private val device: String,
    private val event: (String) -> Unit,
) {
    val progress = AtomicReference("awaiting rsync progress")
    private val finished = CountDownLatch(1)
    private var anchor: Anchor? = null
    private var sampled = false
    private var incomplete = false
    private var readErrors = 0L

    fun baseline() {
        val initial = snapshot(null)
        anchor = initial?.entries?.singleOrNull()?.let { Anchor(initial.identity, it.cursor) }
        if (anchor == null) unavailable()
    }

    fun start() = thread(isDaemon = true, name = "recovery-kernel-log") {
        if (anchor != null) {
            while (anchor != null && !finished.await(30, TimeUnit.SECONDS)) poll()
            poll()
        }
    }

    fun finish(worker: Thread) {
        finished.countDown()
        worker.join()
    }

    fun summary(): String {
        val covered = sampled && !incomplete
        val coverage = if (!covered) "kernel read telemetry unavailable or incomplete"
        else "kernel journal sampled"
        val result = if (readErrors > 0) "WARNING: $readErrors source kernel read error(s) observed; "
        else if (covered) "no source kernel read errors observed; " else ""
        return "$result$coverage"
    }

    private fun unavailable() {
        if (!incomplete) runCatching { event("Source kernel read telemetry unavailable or incomplete") }
        incomplete = true
    }

    private fun poll() {
        val previous = anchor ?: return
        val current = snapshot(previous.cursor)
        if (current == null) {
            unavailable()
            return
        }
        // An inclusive cursor proves continuity. A truncated or expired window cannot do so.
        if (current.identity != previous.identity || current.entries.firstOrNull()?.cursor != previous.cursor) {
            unavailable()
            anchor = null
            return
        }
        sampled = true
        if (current.entries.size >= JOURNAL_RECORD_LIMIT) unavailable()
        val observedProgress = progress.get()
        for (entry in current.entries.distinctBy { it.cursor }.drop(1)) {
            if (!isRecoveryReadError(entry.message, current.identity.devices)) continue
            readErrors++
            if (runCatching { event("WARNING: source kernel read error kernelTime=${entry.time} " +
                    "progress=[$observedProgress] ${entry.message.replace(Regex("\\p{Cntrl}"), " ").take(512)}") }.isFailure) {
                unavailable()
            }
        }
        anchor = Anchor(current.identity, current.entries.last().cursor)
    }

    private data class Identity(val boot: String, val mount: String, val sysPath: String, val devices: Set<String>)
    private data class Anchor(val identity: Identity, val cursor: String)
    private data class Entry(val cursor: String, val time: Instant, val message: String)
    private data class Snapshot(val identity: Identity, val entries: List<Entry>)

    private fun snapshot(cursor: String?): Snapshot? = runCatching {
        // The paths have already passed RecoverCommand's restricted absolute-path validation.
        val selection = if (cursor == null) "-n 1" else "-n $JOURNAL_RECORD_LIMIT --cursor='$cursor'"
        val script = """
            set -eu
            export LC_ALL=C
            mount=${'$'}(findmnt --kernel -rn -o ID,MAJ:MIN -M $source)
            block=${'$'}(readlink -e "/sys/dev/block/${'$'}{mount##* }")
            name=${'$'}{block##*/}
            test /dev/"${'$'}name" -ef $device
            parent=${'$'}name
            if test -f "${'$'}block/partition"; then
                parent=${'$'}{block%/*}
                parent=${'$'}{parent##*/}
            fi
            boot=${'$'}(cat /proc/sys/kernel/random/boot_id)
            printf '%s\t%s\t%s\t%s\t%s\n' "${'$'}boot" "${'$'}mount" "${'$'}block" "${'$'}name" "${'$'}parent"
            exec journalctl -q -k -b --no-pager -o json --output-fields=MESSAGE $selection
        """.trimIndent()
        val command = "exec nice -n 19 timeout 5s sh -c '" + script.replace("'", "'\"'\"'") + "'"
        val process = ProcessBuilder(ssh + command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            val cap = 768 * 1024
            val output = FutureTask { process.inputStream.use { it.readNBytes(cap + 1) } }
            thread(isDaemon = true, name = "recovery-kernel-log-output") { output.run() }
            check(process.waitFor(6, TimeUnit.SECONDS) && process.exitValue() == 0)
            val bytes = output.get(1, TimeUnit.SECONDS)
            check(bytes.size <= cap)
            parseSnapshot(bytes.decodeToString())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }.getOrNull()

    private fun parseSnapshot(output: String): Snapshot {
        val lines = output.lineSequence().iterator()
        val header = lines.next().split('\t')
        require(header.size == 5 && header[1].matches(Regex("[0-9]+ [0-9]+:[0-9]+")))
        require(header[2].startsWith("/sys/devices/") && header.drop(3).all { it.matches(Regex("[A-Za-z0-9_.!-]+")) })
        val identity = Identity(header[0], header[1], header[2], header.drop(3).toSet())
        val entries = lines.asSequence().filter { it.isNotBlank() }.map { line ->
            val json = Json.parseToJsonElement(line) as JsonObject
            fun field(name: String) = (json[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val cursor = requireNotNull(field("__CURSOR"))
            require(cursor.matches(Regex("[a-zA-Z0-9;=_-]{1,512}")))
            require(field("_BOOT_ID") == identity.boot.replace("-", ""))
            val micros = requireNotNull(field("__REALTIME_TIMESTAMP")).toLong()
            Entry(cursor, Instant.ofEpochSecond(micros / 1_000_000, micros % 1_000_000 * 1_000),
                requireNotNull(field("MESSAGE")))
        }.toList()
        return Snapshot(identity, entries)
    }
}

private const val JOURNAL_RECORD_LIMIT = 129
private val blockReadError = Regex("(?:I/O|critical medium|critical target) error, dev ([^, ]+),.*\\bop 0x0:\\(READ\\)")
private val bufferReadError = Regex("Buffer I/O error on dev ([^, ]+),.*\\basync page read\\b")
private val scsiReadError = Regex("^sd [0-9:]+: \\[([^] ]+)] .*\\b(?:Unrecovered read error|Read retries exhausted)\\b", RegexOption.IGNORE_CASE)

internal fun isRecoveryReadError(message: String, devices: Set<String>): Boolean =
    sequenceOf(blockReadError, bufferReadError, scsiReadError).any { pattern ->
        pattern.find(message)?.groupValues?.get(1) in devices
    }
