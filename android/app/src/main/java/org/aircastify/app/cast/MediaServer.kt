package org.aircastify.app.cast

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Content that can be read from any byte, by several connections at once. */
interface FileSource {
    val size: Long
    val contentType: String
    fun open(offset: Long): InputStream
}

/** Content produced while the TV plays it. Each connection starts its own stream. */
fun interface LiveSource {
    fun start(): LiveStream
}

/** Closing must kill the producer without waiting for it, and end a read that is in progress. */
interface LiveStream : Closeable {
    val input: InputStream
}

/**
 * Small HTTP server the TV reads from. Paths contain a random token, so other devices cannot guess them.
 * With [address] it only listens there, for example on 127.0.0.1 for programs on this phone.
 */
class MediaServer(private val address: InetAddress? = null) : Closeable {
    data class Published(val video: String, val subtitles: String?)

    private sealed interface Content
    private class File(val source: FileSource) : Content
    private class Live(val source: LiveSource) : Content
    private class Connection(val socket: Socket, var live: LiveStream? = null)

    // One thread per connection: a paused TV can block its thread for hours. All fields below are guarded by `this`.
    private val threads = ThreadPoolExecutor(0, MAX_CONNECTIONS, 10, TimeUnit.SECONDS, SynchronousQueue()) {
        Thread(it, "media-server").apply { isDaemon = true }
    }
    private var listener: ServerSocket? = null
    private var contents = mapOf<String, Content>()
    private var captionURL: String? = null
    private val connections = mutableSetOf<Connection>()

    @Synchronized
    private fun start(): Int {
        listener?.let { return it.localPort }
        val listener = try { ServerSocket(0, 50, address) } catch (_: IOException) { throw CastError("Could not open a network socket.") }
        this.listener = listener
        thread(name = "media-server-accept", isDaemon = true) {
            while (!listener.isClosed) {
                try {
                    accept(listener.accept())
                } catch (_: IOException) {
                    Thread.sleep(100)  // closed, or out of file handles for a moment
                }
            }
        }
        return listener.localPort
    }

    suspend fun publish(video: FileSource, subtitles: FileSource?, host: String): Published {
        val base = "http://$host:${withContext(Dispatchers.IO) { start() }}"
        val token = UUID.randomUUID()
        val published = Published("$base/$token/video.mkv", subtitles?.let { "$base/$token/subtitles.srt" })
        val new = mutableMapOf<String, Content>("/$token/video.mkv" to File(video))
        if (subtitles != null) new["/$token/subtitles.srt"] = File(subtitles)
        replace(new, published.subtitles)
        return published
    }

    /** Offers one more file next to what is there already, until [unpublish]. [name] ends the address, since ffmpeg looks at the extension. */
    suspend fun add(file: FileSource, name: String, host: String): String {
        val port = withContext(Dispatchers.IO) { start() }
        val path = "/${UUID.randomUUID()}/${name.map { if (it.isAsciiLetterOrDigit() || it == '.') it else '_' }.joinToString("")}"
        synchronized(this) { contents = contents + (path to File(file)) }
        return "http://$host:$port$path"
    }

    /** Publishes a stream that is produced while the TV plays it. It cannot be rewound, only restarted. */
    suspend fun publishLive(source: LiveSource, host: String): String {
        val port = withContext(Dispatchers.IO) { start() }
        val path = "/${UUID.randomUUID()}/video.mkv"
        replace(mapOf(path to Live(source)), null)
        return "http://$host:$port$path"
    }

    /** Also ends the streams and connections that are still open. The port stays the same. */
    fun unpublish() = replace(emptyMap(), null)

    override fun close() {
        synchronized(this) { listener }?.close()
        unpublish()
        threads.shutdown()
    }

    private fun replace(new: Map<String, Content>, captions: String?) {
        val old = synchronized(this) {
            contents = new
            captionURL = captions
            connections.toList().also { connections.clear() }
        }
        old.forEach(::end)
    }

    /** Only called by whoever took the connection out of `connections`, so a stream is closed once. */
    private fun end(connection: Connection) {
        runCatching { connection.live?.close() }
        runCatching { connection.socket.close() }
    }

    private fun accept(socket: Socket) {
        val connection = Connection(socket)
        synchronized(this) { connections += connection }
        try {
            threads.execute {
                // A source can fail in any way, and an uncaught exception would end the app
                runCatching { respond(connection) }
                drop(connection)
            }
        } catch (_: RejectedExecutionException) {
            drop(connection)
        }
    }

    private fun drop(connection: Connection) {
        if (synchronized(this) { connections.remove(connection) }) end(connection)
    }

    private fun respond(connection: Connection) {
        val socket = connection.socket
        socket.tcpNoDelay = true
        val lines = (readHead(socket) ?: return).split("\r\n")
        val start = lines[0].split(" ").filter { it.isNotEmpty() }
        if (start.size < 2 || start[0] !in listOf("GET", "HEAD")) return finish(socket, "405 Method Not Allowed")
        val get = start[0] == "GET"
        val range = lines.firstOrNull { it.startsWith("range:", ignoreCase = true) }?.drop(6)?.trim()
        val (content, captions) = synchronized(this) { contents[start[1]] to captionURL }
        when (content) {
            is File -> sendFile(socket, content.source, range, captions, get)
            is Live -> sendLive(connection, content.source, range, get)
            null -> finish(socket, "404 Not Found")
        }
    }

    /** The time limit is for the request only. Nothing limits sending, because a paused TV stops reading. */
    private fun readHead(socket: Socket): String? {
        val buffer = ByteArray(16_384)
        val deadline = System.nanoTime() + 10_000_000_000
        var count = 0
        while (count < buffer.size) {
            socket.soTimeout = ((deadline - System.nanoTime()) / 1_000_000).toInt().coerceAtLeast(1)
            val got = try { socket.getInputStream().read(buffer, count, buffer.size - count) } catch (_: SocketTimeoutException) { return null }
            if (got < 0) return null
            count += got
            val text = String(buffer, 0, count)
            val end = text.indexOf("\r\n\r\n")
            if (end >= 0) return text.substring(0, end)
        }
        return null
    }

    private fun sendFile(socket: Socket, source: FileSource, range: String?, captions: String?, get: Boolean) {
        val size = try { source.size } catch (_: Exception) { return finish(socket, "404 Not Found") }
        var wanted = 0 until size
        var status = "200 OK"
        val headers = mutableListOf(
            "Content-Type: ${source.contentType}",
            "Accept-Ranges: bytes",
            "transferMode.dlna.org: Streaming",
            "contentFeatures.dlna.org: ${Dlna.features(live = false)}",
        )
        if (captions != null) headers += "CaptionInfo.sec: $captions"
        if (range != null) {
            wanted = parseRange(range, size) ?: return finish(socket, "416 Range Not Satisfiable", "Content-Range: bytes */$size")
            status = "206 Partial Content"
            headers += "Content-Range: bytes ${wanted.first}-${wanted.last}/$size"
        }
        var left = wanted.last - wanted.first + 1
        headers += "Content-Length: $left"
        val output = socket.getOutputStream()
        if (!get) return output.write(head(status, headers))
        val input = try { source.open(wanted.first) } catch (_: Exception) { return finish(socket, "404 Not Found") }
        input.use {
            output.write(head(status, headers))
            val buffer = ByteArray(BUFFER)
            while (left > 0) {
                val count = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (count < 0) break
                output.write(buffer, 0, count)
                left -= count
            }
        }
    }

    private fun sendLive(connection: Connection, source: LiveSource, range: String?, get: Boolean) {
        val socket = connection.socket
        if (range != null && range != "bytes=0-") return finish(socket, "416 Range Not Satisfiable")
        val head = head("200 OK", listOf("Content-Type: video/x-matroska", "transferMode.dlna.org: Streaming",
                                         "contentFeatures.dlna.org: ${Dlna.features(live = true)}"))
        if (!get) return socket.getOutputStream().write(head)
        val live = try { source.start() } catch (_: Exception) { return finish(socket, "500 Internal Server Error") }
        val current = synchronized(this) { (connection in connections).also { if (it) connection.live = live } }
        if (!current) return live.close()  // unpublished while it was starting
        val output = socket.getOutputStream()
        output.write(head)
        val buffer = ByteArray(BUFFER)
        while (true) {
            val count = live.input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
        }
    }

    private fun head(status: String, headers: List<String>) =
        (listOf("HTTP/1.1 $status") + headers + listOf("Connection: close", "", "")).joinToString("\r\n").toByteArray()

    private fun finish(socket: Socket, status: String, vararg headers: String) =
        socket.getOutputStream().write(head(status, headers.toList() + "Content-Length: 0"))

    private fun Char.isAsciiLetterOrDigit() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

    companion object {
        private const val MAX_CONNECTIONS = 32
        private const val BUFFER = 1 shl 17

        /** null means the range cannot be satisfied. */
        internal fun parseRange(header: String, size: Long): LongRange? {
            if (size <= 0 || !header.startsWith("bytes=")) return null
            val parts = header.drop(6).split("-")
            if (parts.size != 2) return null
            if (parts[0].isEmpty()) {
                val count = parts[1].toLongOrNull()?.takeIf { it > 0 } ?: return null
                return size - minOf(count, size) until size
            }
            val start = parts[0].toLongOrNull()?.takeIf { it < size } ?: return null
            if (parts[1].isEmpty()) return start until size
            val end = parts[1].toLongOrNull()?.takeIf { it >= start } ?: return null
            return start..minOf(end, size - 1)
        }
    }
}
