package org.aircastify.app

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.aircastify.app.cast.Dlna
import org.aircastify.app.cast.Television
import org.aircastify.app.cast.get

/** A TV on this computer that downloads what it is sent and plays it [speed] times too fast. It stops at the end, like a real one. */
class PlayingTv(private val folder: File, @Volatile var speed: Double = 20.0) : AutoCloseable {
    /** One video the TV was given. [file] is what it downloaded. */
    class Showing(val url: String, val metadata: String, val file: File) {
        val live = "DLNA.ORG_OP=00" in metadata
        @Volatile var length = 0.0
        @Volatile var subtitles: String? = null
    }

    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val sockets = CopyOnWriteArrayList<Socket>()
    val television = "http://127.0.0.1:${server.localPort}".let { Television("$it/dmr", "Den", "$it/control", "$it/volume") }
    val actions = CopyOnWriteArrayList<String>()
    val showings = CopyOnWriteArrayList<Showing>()
    @Volatile var volume = 20
    @Volatile var refuseSeeks = 0
    private var state = "NO_MEDIA_PRESENT"
    private var position = 0.0
    private var since = 0L

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                sockets += socket
                thread(isDaemon = true) { runCatching { socket.use(::serve) }; sockets -= socket }
            }
        }
    }

    private fun serve(socket: Socket) {
        val input = socket.getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { if (it < 0) return }.toChar())
        val body = readFully(input, Regex("Content-Length: (\\d+)").find(head)!!.groupValues[1].toInt())
        val action = Regex("#(\\w+)\"").find(head)!!.groupValues[1]
        val xml = Dlna.parse(body)!!
        fun argument(name: String) = xml.getElementsByTagName(name).item(0).textContent
        val reply = answer(action, ::argument)
        val (status, content) = if (reply != null) 200 to "<r>$reply</r>" else 500 to "<r><errorDescription>Transition not available</errorDescription></r>"
        socket.getOutputStream().write("HTTP/1.1 $status X\r\nContent-Length: ${content.length}\r\n\r\n$content".toByteArray())
    }

    private fun readFully(input: InputStream, count: Int) = ByteArray(count).also { var at = 0; while (at < count) at += input.read(it, at, count - at) }

    @Synchronized
    private fun answer(action: String, argument: (String) -> String): String? {
        if (!action.startsWith("Get")) actions += if (action == "Seek") "Seek ${argument("Target")}" else action
        when (action) {
            "SetAVTransportURI" -> {
                val showing = Showing(argument("CurrentURI"), argument("CurrentURIMetaData"), File(folder, "tv-${showings.size}.mkv"))
                state = "STOPPED"
                position = 0.0
                showings += showing
            }
            "Play" -> if (state == "PAUSED_PLAYBACK") move("PLAYING") else {
                move("TRANSITIONING")
                val showing = showings.last()
                thread(isDaemon = true) { download(showing) }
            }
            "Pause" -> move("PAUSED_PLAYBACK")
            "Stop" -> move("STOPPED")
            "Seek" -> if (refuseSeeks > 0) { refuseSeeks--; return null } else { move(state); position = Dlna.seconds(argument("Target"))!! }
            "GetTransportInfo" -> { move(state); return "<CurrentTransportState>$state</CurrentTransportState>" }
            "GetPositionInfo" -> { move(state); return "<RelTime>${Dlna.clock(position)}</RelTime>" }
            "GetVolume" -> return "<CurrentVolume>$volume</CurrentVolume>"
            "SetVolume" -> volume = argument("DesiredVolume").toInt()
        }
        return ""
    }

    /** Lets the time since the last change count, then changes the state. */
    private fun move(to: String) {
        val time = System.nanoTime()
        if (state == "PLAYING") position += (time - since) / 1e9 * speed
        since = time
        state = to
        val length = showings.lastOrNull()?.length ?: 0.0
        if (state == "PLAYING" && position >= length) state = "STOPPED"
    }

    private fun download(showing: Showing) {
        val head = get(showing.url, "HEAD")
        showing.subtitles = head.headers["captioninfo.sec"]?.let { String(get(it).body) }
        // A file is fetched in two parts, as TVs do
        val content = if (showing.live) get(showing.url).body else {
            val half = head.headers["content-length"]!!.toLong() / 2
            get(showing.url, range = "bytes=0-${half - 1}").body + get(showing.url, range = "bytes=$half-").body
        }
        showing.file.writeBytes(content)
        val probe = ProcessBuilder("/usr/local/bin/ffmpeg", "-v", "error", "-progress", "-", "-i", showing.file.path, "-map", "0:v", "-c", "copy", "-f", "null", "-").redirectErrorStream(true).start()
        val end = Regex("out_time_us=(\\d+)").findAll(probe.inputStream.reader().readText()).lastOrNull()
        showing.length = (end?.groupValues?.get(1)?.toDouble() ?: 0.0) / 1e6
        synchronized(this) { if (showings.last() === showing && state == "TRANSITIONING") move(if (showing.length > 0) "PLAYING" else "STOPPED") }
    }

    /** What the remote's stop button does. */
    @Synchronized fun stop() = move("STOPPED")

    /** Like pulling the plug. */
    override fun close() {
        server.close()
        sockets.forEach { it.close() }
    }
}
