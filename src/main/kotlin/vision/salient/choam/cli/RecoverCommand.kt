package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.options.*
import com.github.ajalt.clikt.parameters.types.int
import vision.salient.choam.DEFAULT_BWLIMIT_KBPS
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.*
import java.time.Instant
import java.util.Properties
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class RecoverCommand : CliktCommand(name = "recover", help = "Pull missing regular files from read-only Linux storage to macOS.") {
    private val job by option("--job", help = "Absolute private properties file in a dedicated state directory").required()
    private val preflight by option("--check", help = "Validate mounts and transport only").flag()
    private val verify by option("--verify", help = "Read both trees for checksum differences without copying").flag()
    private val limit by option("--bwlimit", help = "KiB/s, default $DEFAULT_BWLIMIT_KBPS").int().default(DEFAULT_BWLIMIT_KBPS)

    override fun run() {
        require(limit > 0 && !(preflight && verify))
        val file = File(job)
        require(file.isAbsolute && file.isFile)
        val props = Properties().apply { file.inputStream().use { load(it) } }
        fun token(key: String) = props.getProperty(key).also {
            require(it != null && it.matches(Regex("[A-Za-z0-9_.][A-Za-z0-9_.-]*")) && it !in listOf(".", "..")) { "Invalid $key" }
        }
        fun path(key: String) = props.getProperty(key).also {
            require(it != null && it.startsWith("/") && it.drop(1).split('/').all { part ->
                part.matches(Regex("[A-Za-z0-9_.-]+")) && part !in listOf(".", "..")
            }) { "Invalid $key" }
        }
        val root = file.parentFile
        val disk = File(path("mount"))
        val target = File(disk, token("target"))
        val partial = File(disk, token("partial"))
        val host = token("host")
        val source = path("source")
        val ssh = "/usr/bin/ssh -a -oBatchMode=yes -oConnectTimeout=8 -oServerAliveInterval=20 -oServerAliveCountMax=3 " +
            "-oStrictHostKeyChecking=yes -oProxyCommand=none -b ${token("bind")} -oHostName=${token("address")}"
        val device = path("device")
        val guard = "test $device -ef \"\$(nice -n 19 findmnt -rn -o SOURCE -M $source)\" && " +
            "test \"\$(nice -n 19 findmnt -rn -o UUID -M $source)\" = ${token("uuid")} && " +
            "nice -n 19 findmnt -rn -o VFS-OPTIONS -M $source | nice -n 19 grep -Eq '^ro(,|$)'"
        val rsync = "/opt/homebrew/bin/rsync"
        require(File(rsync).canExecute())
        fun validate() {
            val p = ProcessBuilder("/usr/sbin/diskutil", "info", disk.path).start()
            val info = p.inputStream.bufferedReader().readLines().associate { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
            check(p.waitFor() == 0 && info["Volume UUID"] == token("volume") && info["Mount Point"] == disk.path)
            check(listOf(disk, target, partial).all { it.isDirectory && it.canonicalFile == it })
            check(!Files.isSameFile(target.toPath(), partial.toPath()) && target.canWrite() && partial.canWrite())
            check(ProcessBuilder(ssh.split(" ") + listOf(host, guard)).inheritIO().start().waitFor() == 0) { "Source guard failed" }
        }
        if (preflight) {
            validate()
            echo("Recovery preflight passed")
            return
        }
        FileChannel.open(root.resolve("lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            checkNotNull(channel.tryLock()) { "Job already running" }.use {
                fun event(message: String) = root.resolve("events.log").appendText("${Instant.now()} $message\n")
                fun status(message: String, record: Boolean = true) {
                    val line = "${Instant.now()} $message\n"
                    val tmp = Files.createTempFile(root.toPath(), "status", ".tmp")
                    Files.writeString(tmp, line)
                    Files.move(tmp, root.resolve("status").toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    if (record) root.resolve("events.log").appendText(line)
                }
                val phase = if (verify) "verify" else "copy"
                val kernelLog = if (verify) null else RecoveryKernelLog(ssh.split(" ") + listOf("-n", host), source, device, ::event)
                fun kernelSummary() = kernelLog?.let { " [${it.summary()}]" }.orEmpty()
                try {
                    validate()
                    val args = listOf(rsync, "-r", "--timeout=300", "--bwlimit=$limit", "--outbuf=L", "--stats",
                        "--rsync-path=$guard && nice -n 19 /usr/bin/rsync", "-e", ssh) +
                        (if (verify) listOf("--dry-run", "--checksum", "--out-format=DIFFERENCE %i %n")
                        else listOf("--ignore-existing", "--times", "--omit-dir-times", "--partial-dir=$partial", "--info=progress2,name0")) +
                        listOf("$host:$source/", "./")
                    status("CHOAM starting $phase limit=$limit KiB/s")
                    kernelLog?.baseline()
                    val errors = root.resolve("choam-errors.log")
                    val before = errors.length()
                    val p = ProcessBuilder(args).directory(target).redirectError(ProcessBuilder.Redirect.appendTo(errors)).start()
                    val hook = thread(start = false) { p.destroy() }
                    Runtime.getRuntime().addShutdownHook(hook)
                    var differences = 0L
                    val watchdog = thread(isDaemon = true) {
                        var ticks = 0
                        while (!p.waitFor(1, TimeUnit.SECONDS)) {
                            if (errors.length() > before) p.destroy()
                            if (!verify && ++ticks % 60 == 0) ProcessBuilder("/bin/sync").start().waitFor()
                        }
                    }
                    val observer = kernelLog?.start()
                    try {
                        var last = 0L
                        p.inputStream.bufferedReader().useLines { lines -> lines.forEach { line ->
                            if (!verify && '%' in line) {
                                kernelLog?.progress?.set(line.trim().take(256))
                                if (System.currentTimeMillis() - last >= 15000) {
                                    status("copy ${line.trim()}", false)
                                    last = System.currentTimeMillis()
                                }
                            } else if (line.isNotBlank()) {
                                if (line.startsWith("DIFFERENCE ")) differences++
                                root.resolve("choam-$phase.log").appendText("$line\n")
                            }
                        } }
                    } finally {
                        if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroy()
                        p.waitFor()
                        watchdog.join()
                        Runtime.getRuntime().removeShutdownHook(hook)
                        if (observer != null) kernelLog.finish(observer)
                        if (!verify) check(ProcessBuilder("/bin/sync").start().waitFor() == 0)
                    }
                    check(p.exitValue() == 0 && errors.length() == before && differences == 0L) {
                        "$phase exit=${p.exitValue()} differences=$differences"
                    }
                    validate()
                    status(if (verify) "Checksum comparison clean for regular files"
                    else "Missing-file pass finished. Verification pending.${kernelSummary()}")
                } catch (e: Exception) {
                    status("STOPPED CHOAM $phase ${e.message}${kernelSummary()}")
                    throw e
                }
            }
        }
    }
}
