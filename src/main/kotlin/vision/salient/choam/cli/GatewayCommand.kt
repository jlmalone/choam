package vision.salient.choam.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.*
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import vision.salient.choam.gateway.*
import vision.salient.sietch.core.registry.*
import vision.salient.choam.config.StorageClass
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

class GatewayCommand : CliktCommand(name = "gateway", help = "Index, promote or serve a trusted file from a private cache") {
    private val action by argument("index|promote|serve")
    private val source by option("--source").required()
    private val manifest by option("--manifest").required()
    private val cache by option("--cache")
    private val protection by option("--protection")
    private val registry by option("--registry", help = "Sietch registry containing owner file policy")
    private val driveTier by option("--drive-tier").default("WARM")
    private val pin by option("--pin").flag()
    private val port by option("--port").default("0")

    override fun run() {
        val input = Path.of(source)
        val map = Path.of(manifest)
        if (action == "index") return Content.index(input, map)
        require(action == "serve" || action == "promote")
        val content = Content.load(map)
        val policy = registry?.let {
            val path = Path.of(it)
            require(java.nio.file.Files.isRegularFile(path)) { "Missing registry" }
            val db = ContentLocationRegistry(path)
            try { db.policies.get(content.id) } finally { db.close() }
        } ?: FilePolicy()
        val base = StorageClass.valueOf(driveTier.uppercase())
        val tier = policy.effectiveTier(Placement.valueOf(base.name))
        val minimum = when (policy.value) {
            FileValue.PRECIOUS -> Protection.PRECIOUS
            FileValue.REPLACEABLE -> Protection.REPLACEABLE
            else -> Protection.IMPORTANT
        }
        val level = maxOf(minimum, protection?.let { Protection.valueOf(it.uppercase()) } ?: minimum)
        val keep = pin || policy.tier == Placement.HOT
        echo("placement=$tier protection=$level")
        Gateway(content, input, Path.of(requireNotNull(cache))).use { gateway ->
            if (action == "promote") {
                val retention = gateway.request(level, keep)
                gateway.promote()
                echo("Verified ${gateway.content.id} bytes=${gateway.content.size} review=${retention.expires ?: "never"}")
                return
            }
            val secret = requireNotNull(System.getenv("CHOAM_GATEWAY_TOKEN"))
            require(secret.length >= 32 && secret.none { it.isWhitespace() })
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", port.toInt()), 8)
            val started = AtomicBoolean()
            val workers = ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, ArrayBlockingQueue(8),
                ThreadPoolExecutor.CallerRunsPolicy())
            server.executor = workers
            val url = "/content/${gateway.content.id}"
            server.createContext(url) { exchange ->
                exchange.use { x ->
                    if (x.requestURI.rawPath != url || x.requestHeaders.getFirst("Authorization") != "Bearer $secret") {
                        x.sendResponseHeaders(403, -1)
                    } else try {
                        x.stream(gateway) {
                            gateway.request(level, keep)
                            if (started.compareAndSet(false, true)) Thread.ofPlatform().daemon().start {
                                try {
                                    gateway.promote()
                                    echo("Verified hot copy ${gateway.content.id}")
                                } catch (_: IOException) { echo("Promotion paused. Check storage before restarting.", err = true) }
                            }
                        }
                    } catch (_: IOException) {
                        if (x.responseCode == -1) x.sendResponseHeaders(503, -1)
                    }
                }
            }
            server.start()
            echo("http://127.0.0.1:${server.address.port}$url")
            try { CountDownLatch(1).await() } finally { server.stop(0); workers.shutdownNow() }
        }
    }
}

private fun HttpExchange.stream(gateway: Gateway, onRead: () -> Unit) {
    val size = gateway.content.size
    responseHeaders.set("Accept-Ranges", "bytes")
    responseHeaders.set("Content-Type", "application/octet-stream")
    responseHeaders.set("Cache-Control", "private, no-store")
    if (requestMethod == "HEAD") {
        responseHeaders.set("Content-Length", size.toString())
        return sendResponseHeaders(200, -1)
    }
    if (requestMethod != "GET") return sendResponseHeaders(405, -1)
    val ranges = requestHeaders["Range"]
    var first = 0L
    var last = size - 1
    if (ranges != null) {
        val parts = ranges.singleOrNull()?.let { Regex("bytes=([0-9]{0,18})-([0-9]{0,18})").matchEntire(it) }?.groupValues
        val start = parts?.get(1)?.toLongOrNull()
        val end = parts?.get(2)?.toLongOrNull()
        first = start ?: maxOf(0L, size - (end ?: 0L))
        if (start != null && end != null) last = minOf(last, end)
        if (first > last) {
            responseHeaders.set("Content-Range", "bytes */$size")
            return sendResponseHeaders(416, -1)
        }
    }
    var pos = first
    while (pos <= last) {
        val block = gateway.read((pos / BLOCK).toInt())
        if (pos == first) {
            onRead()
            if (ranges != null) responseHeaders.set("Content-Range", "bytes $first-$last/$size")
            sendResponseHeaders(if (ranges == null) 200 else 206, last - first + 1)
        }
        val offset = (pos % BLOCK).toInt()
        val length = minOf(last - pos + 1, (block.size - offset).toLong()).toInt()
        responseBody.write(block, offset, length)
        pos += length
    }
}
