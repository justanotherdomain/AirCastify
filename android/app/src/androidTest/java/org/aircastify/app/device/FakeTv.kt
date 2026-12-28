package org.aircastify.app.device

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.thread
import org.json.JSONObject

/** Runs a bundled program, and gives its exit code and everything it wrote. */
fun run(programs: File, name: String, vararg arguments: String): Pair<Int, String> {
    val process = ProcessBuilder(File(programs, "lib$name.so").path, *arguments).redirectInput(File("/dev/null")).redirectErrorStream(true).start()
    val output = process.inputStream.use { it.reader().readText() }
    return process.waitFor() to output
}

/**
 * A DLNA TV at this phone's own Wi-Fi address. It answers the search for TVs, downloads what it is told to play
 * and plays it [speed] times too fast. It stops at the end, like a real one. It looks into videos with the app's [programs].
 */
class FakeTv(private val folder: File, address: InetAddress, private val programs: File, @Volatile var speed: Double = 1.0) : Closeable {
    val name = "Living Room TV"

    /** One video the TV was given. [file] is what it downloaded. */
    class Showing(val url: String, val metadata: String, val file: File) {
        val live = "DLNA.ORG_OP=00" in metadata
        @Volatile var subtitles: String? = null
        @Volatile var received = 0L
        @Volatile var streams = emptyList<JSONObject>()
        @Volatile var length = Double.POSITIVE_INFINITY // until all of it has arrived
        val complete get() = length < Double.POSITIVE_INFINITY
        fun kinds() = streams.map { listOf(it.getString("codec_type"), it.getString("codec_name"), it.optJSONObject("tags")?.optString("language").orEmpty()).joinToString(" ").trim() }
    }

    /** The most bytes per second it takes of a live stream. */
    @Volatile var pace = Long.MAX_VALUE
    @Volatile var volume = 20
    val actions = CopyOnWriteArrayList<String>()
    val showings = CopyOnWriteArrayList<Showing>()

    /** When the app asked how far the TV is, in milliseconds. */
    val questions = CopyOnWriteArrayList<Long>()
    @Volatile var searches = 0
    @Volatile private var closed = false
    private var mode = "NO_MEDIA_PRESENT"
    private var place = 0.0
    private var since = 0L
    val state @Synchronized get() = move(mode).run { mode }
    val position @Synchronized get() = move(mode).run { place }

    private val web = Web(address) { request ->
        if (request.path == "/dmr") Triple(200, "Content-Type: text/xml\r\n", description.toByteArray())
        else {
            val reply = answer(request)
            if (reply == null) Triple(500, "", "<r><errorDescription>Transition not available</errorDescription></r>".toByteArray())
            else Triple(200, "", "<r>$reply</r>".toByteArray())
        }
    }
    private val description get() = """<?xml version="1.0"?><root xmlns="urn:schemas-upnp-org:device-1-0"><device>
        <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType><friendlyName>$name</friendlyName><serviceList>
        <service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType><controlURL>/volume</controlURL></service>
        <service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/control</controlURL></service>
        </serviceList></device></root>"""

    private val ssdp = MulticastSocket(1900).apply { joinGroup(InetSocketAddress("239.255.255.250", 1900), NetworkInterface.getByInetAddress(address)) }

    init {
        thread(isDaemon = true) {
            val packet = DatagramPacket(ByteArray(4096), 4096)
            try {
                while (true) {
                    packet.length = 4096
                    ssdp.receive(packet)
                    val query = String(packet.data, 0, packet.length)
                    if (!query.startsWith("M-SEARCH") || "MediaRenderer:1" !in query) continue
                    searches++
                    val reply = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nLOCATION: ${web.url}/dmr\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n".toByteArray()
                    ssdp.send(DatagramPacket(reply, reply.size, packet.socketAddress))
                }
            } catch (_: IOException) {} // closed
        }
    }

    private fun answer(request: Request): String? {
        val action = request.headers.getValue("soapaction").trim('"').substringAfter('#')
        val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(request.body.byteInputStream())
        fun argument(name: String) = xml.getElementsByTagName(name).item(0).textContent
        if (!action.startsWith("Get")) actions += if (action == "Seek") "Seek ${argument("Target")}" else action
        synchronized(this) {
            when (action) {
                "SetAVTransportURI" -> {
                    move("STOPPED")
                    place = 0.0
                    showings += Showing(argument("CurrentURI"), argument("CurrentURIMetaData"), File(folder, "tv-${showings.size}.mkv"))
                }
                "Play" -> if (state == "PAUSED_PLAYBACK") move("PLAYING") else {
                    move("TRANSITIONING")
                    val showing = showings.last()
                    thread(isDaemon = true) { try { download(showing) } catch (error: Exception) { broken(showing, error) } }
                }
                "Pause" -> move("PAUSED_PLAYBACK")
                "Stop" -> move("STOPPED")
                "Seek" -> {
                    if (state !in listOf("PLAYING", "PAUSED_PLAYBACK")) return null
                    val (hours, minutes, seconds) = argument("Target").split(":").map { it.toInt() }
                    place = (hours * 60 + minutes) * 60.0 + seconds
                }
                "GetTransportInfo" -> { questions += System.currentTimeMillis(); return "<CurrentTransportState>$state</CurrentTransportState>" }
                "GetPositionInfo" -> { val at = position.toInt(); return "<RelTime>%02d:%02d:%02d</RelTime>".format(at / 3600, at / 60 % 60, at % 60) }
                "GetVolume" -> return "<CurrentVolume>$volume</CurrentVolume>"
                "SetVolume" -> volume = argument("DesiredVolume").toInt()
            }
        }
        return ""
    }

    /** Lets the time since the last change count, then changes the state. */
    private fun move(to: String) {
        val time = System.nanoTime()
        if (mode == "PLAYING") place += (time - since) / 1e9 * speed
        since = time
        mode = if (to == "PLAYING" && place >= showings.last().length) "STOPPED" else to
    }

    private fun connect(url: String, method: String = "GET", range: String? = null) = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        range?.let { setRequestProperty("Range", "bytes=$it") }
        connectTimeout = 10_000
        readTimeout = 60_000
    }

    /** Part of what the app offers now, asked for the way TVs do in the middle of a video. */
    fun fetch(showing: Showing, range: String): Pair<Int, ByteArray> = connect(showing.url, range = range).run { responseCode to inputStream.use { it.readBytes() } }

    private fun download(showing: Showing) {
        val head = connect(showing.url, "HEAD").apply { responseCode }
        showing.subtitles = head.getHeaderField("CaptionInfo.sec")?.let { address -> connect(address).inputStream.use { String(it.readBytes()) } }
        showing.file.outputStream().use { output ->
            fun take(range: String?) = connect(showing.url, range = range).inputStream.use { input ->
                val buffer = ByteArray(16_384)
                while (wanted(showing)) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    showing.received += count
                    if (showing.live) {
                        if (showing.received > 300_000) begin(showing) // it does not wait for the whole stream
                        if (pace < Long.MAX_VALUE) Thread.sleep(1000L * count / pace)
                    }
                }
            }
            if (showing.live) take(null) else {
                // A file is fetched in two parts, as TVs do
                val half = head.getHeaderField("Content-Length").toLong() / 2
                take("0-${half - 1}")
                take("$half-")
            }
        }
        if (!wanted(showing)) return
        val result = JSONObject(run(programs, "ffprobe", "-v", "error", "-of", "json", "-show_streams", showing.file.path).second)
        showing.streams = result.getJSONArray("streams").let { list -> List(list.length()) { list.getJSONObject(it) } }
        // Counted, because a stream made on the fly does not say it reliably
        showing.length = Regex("out_time_us=(\\d+)").findAll(run(programs, "ffmpeg", "-v", "error", "-progress", "-", "-i", showing.file.path, "-map", "0:v", "-c", "copy", "-f", "matroska", "/dev/null", "-y").second).last().groupValues[1].toDouble() / 1e6
        begin(showing)
    }

    /** Not once the test is over or another video was sent. */
    private fun wanted(showing: Showing) = !closed && showings.last() === showing

    /** What the stop button on the TV's remote does. */
    @Synchronized fun stop() = move("STOPPED")

    @Synchronized private fun begin(showing: Showing) {
        if (showings.last() === showing && state == "TRANSITIONING") move("PLAYING")
    }

    @Synchronized private fun broken(showing: Showing, error: Exception) {
        if (!wanted(showing)) return
        android.util.Log.w("FakeTv", "the download broke off", error)
        if (showings.last() === showing && state == "TRANSITIONING") move("STOPPED")
    }

    override fun close() {
        closed = true
        ssdp.close()
        web.close()
    }
}
