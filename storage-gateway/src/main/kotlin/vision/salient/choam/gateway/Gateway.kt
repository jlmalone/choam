package vision.salient.choam.gateway

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

const val BLOCK = 4 * 1024 * 1024
private fun digest() = MessageDigest.getInstance("SHA-256")
private fun ByteArray.hex() = HexFormat.of().formatHex(this)
private fun FileChannel.block(index: Int, size: Int): ByteArray {
    val buffer = ByteBuffer.allocate(size)
    position(index.toLong() * BLOCK)
    while (buffer.hasRemaining()) if (read(buffer) <= 0) throw IOException("Short read")
    return buffer.array()
}

// A manifest must come from a trusted owner. Generate once during healthy ingestion.
class Content(val size: Long, val id: String, private val hashes: List<String>) {
    init {
        require(size in 1..BLOCK.toLong() * 1_000_000 && hashes.size.toLong() == (size - 1) / BLOCK + 1)
        val sha = Regex("[0-9a-f]{64}")
        require(sha.matches(id) && hashes.all(sha::matches))
    }
    val indices get() = hashes.indices
    fun length(i: Int) = minOf(BLOCK.toLong(), size - i.toLong() * BLOCK).toInt()
    fun verify(i: Int, bytes: ByteArray) {
        if (bytes.size != length(i) || digest().digest(bytes).hex() != hashes[i])
            throw IOException("Invalid block $i")
    }
    companion object {
        fun load(path: Path): Content {
            require(Files.size(path) <= 66_000_100)
            val lines = Files.readAllLines(path)
            require(lines.first() == "CHOAM-RANGE-1")
            return Content(lines[1].toLong(), lines[2], lines.drop(3))
        }
        fun index(source: Path, output: Path) {
            require(Files.isRegularFile(source))
            FileChannel.open(source, READ).use { input ->
                val size = input.size()
                require(size in 1..BLOCK.toLong() * 1_000_000)
                val whole = digest()
                val hashes = (0..((size - 1) / BLOCK).toInt()).map { i ->
                    val data = input.block(i, minOf(size - i.toLong() * BLOCK, BLOCK.toLong()).toInt())
                    whole.update(data)
                    digest().digest(data).hex()
                }
                check(input.size() == size)
                Files.write(output, listOf("CHOAM-RANGE-1", size.toString(), whole.digest().hex()) + hashes, CREATE_NEW)
            }
        }
    }
}

enum class Protection(val minimumCopies: Int) { REPLACEABLE(1), IMPORTANT(2), PRECIOUS(3) }

data class Retention(val protection: Protection, val pinned: Boolean, val lastAccess: Instant) {
    val expires: Instant? get() = if (pinned || protection == Protection.PRECIOUS) null
        else lastAccess.plus(30, ChronoUnit.DAYS)
    fun reviewEligible(now: Instant, verifiedIndependentSurvivors: Int, active: Boolean): Boolean =
        !active && verifiedIndependentSurvivors >= protection.minimumCopies &&
            expires?.let { !now.isBefore(it) } == true
}

// One writer per object. Cache hits never open the source. A fault latches until explicit reopen.
class Gateway(val content: Content, private val source: Path, cache: Path) : AutoCloseable {
    private val root = cache.resolve(content.id)
    private val lock = ReentrantLock(true)
    private val metadata = ReentrantLock()
    private val owner: FileChannel
    @Volatile var paused = false
        private set
    @Volatile var verified = false
        private set
    init {
        require(Files.isDirectory(cache) && !Files.isSymbolicLink(cache))
        if (!Files.exists(root)) Files.createDirectory(root)
        require(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
        owner = FileChannel.open(root.resolve("owner"), CREATE, WRITE, LinkOption.NOFOLLOW_LINKS)
        try { check(owner.tryLock() != null) { "Promotion already owned" } }
        catch (e: Exception) { owner.close(); throw e }
    }
    private fun publish(name: String, bytes: ByteArray) {
        val tmp = Files.createTempFile(root, ".incoming-", ".tmp")
        FileChannel.open(tmp, WRITE).use { out ->
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) out.write(buf)
            out.force(true)
        }
        Files.move(tmp, root.resolve(name), StandardCopyOption.ATOMIC_MOVE)
    }
    fun request(protection: Protection, pin: Boolean): Retention = metadata.withLock {
        check(owner.isOpen)
        val path = root.resolve("retention")
        val old = if (Files.exists(path)) Files.readString(path).split(" ") else null
        val policy = Retention(maxOf(protection, old?.let { Protection.valueOf(it[0]) } ?: protection),
            pin || old?.get(1)?.toBooleanStrict() == true, Instant.now())
        publish("retention", "${policy.protection} ${policy.pinned} ${policy.lastAccess}".toByteArray())
        policy
    }
    private fun cached(file: Path, i: Int): ByteArray {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != content.length(i).toLong())
            throw IOException("Invalid cached block $i")
        return Files.readAllBytes(file).also { content.verify(i, it) }
    }
    fun read(i: Int): ByteArray {
        require(i in content.indices)
        check(owner.isOpen)
        val file = root.resolve("$i.block")
        try {
            // A stalled source must not block an already cached range.
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return cached(file, i)
            return lock.withLock {
                check(owner.isOpen)
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return cached(file, i)
                fetch(i, file)
            }
        } catch (e: IOException) {
            paused = true
            verified = false
            throw e
        }
    }
    private fun fetch(i: Int, file: Path): ByteArray {
        try {
            if (paused || verified) throw IOException("Recall paused")
            if (Files.getFileStore(root).usableSpace < BLOCK + 64L * 1024 * 1024)
                throw IOException("Cache reserve reached")
            val data = FileChannel.open(source, READ, LinkOption.NOFOLLOW_LINKS).use {
                if (it.size() != content.size) throw IOException("Source size changed")
                it.block(i, content.length(i))
            }
            content.verify(i, data)
            publish("$i.block", data)
            return cached(file, i)
        } catch (e: IOException) {
            paused = true
            verified = false
            throw e
        }
    }
    fun promote() {
        val whole = digest()
        for (i in content.indices) whole.update(read(i))
        lock.withLock {
            if (paused || whole.digest().hex() != content.id) {
                paused = true
                throw IOException("Promotion incomplete")
            }
            verified = true
        }
    }
    override fun close() = lock.withLock { metadata.withLock { owner.close() } }
}
