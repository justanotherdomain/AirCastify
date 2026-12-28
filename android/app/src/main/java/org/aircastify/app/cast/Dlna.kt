package org.aircastify.app.cast

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.MalformedURLException
import java.net.MulticastSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

/** [id] is the description URL. [control] and [rendering] take the playback and volume commands. */
data class Television(val id: String, val name: String, val control: String, val rendering: String?)

class CastError(message: String) : Exception(message)

/** Android refused local traffic, for example because of a VPN. Being offline looks the same. */
class NetworkBlocked(cause: Throwable) : Exception(cause)

object Dlna {
    data class Status(val state: String, val position: Double)

    private const val TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val RENDERING = "urn:schemas-upnp-org:service:RenderingControl:1"
    private const val TIMEOUT = 8_000
    private const val MAX_REPLY = 1 shl 20

    /** A live stream has no byte seeking (OP=00) and is converted on the fly (CI=1). */
    fun features(live: Boolean) =
        "DLNA.ORG_OP=${if (live) "00" else "01"};DLNA.ORG_CI=${if (live) 1 else 0};DLNA.ORG_FLAGS=01700000000000000000000000000000"

    /** Ties connections to the TV to the Wi-Fi network, for when the phone prefers mobile data or a VPN. */
    @Volatile var bindSocket: (Socket) -> Unit = {}

    // Discovery

    /** Takes about 3 seconds. [bind] can tie the socket to the Wi-Fi network before it is used. It gets a MulticastSocket. */
    suspend fun discover(
        target: InetSocketAddress = InetSocketAddress("239.255.255.250", 1900),
        bind: (DatagramSocket) -> Unit = {},
    ): List<Television> {
        val locations = search(target, bind)
        return coroutineScope {
            locations.map { url ->
                async(Dispatchers.IO) {
                    try { parseDescription(http("GET", url).body, url.toString()) } catch (_: CastError) { null }
                }
            }.awaitAll()
        }.filterNotNull().sortedBy { it.name }
    }

    private suspend fun search(target: InetSocketAddress, bind: (DatagramSocket) -> Unit): Collection<URL> = datagram().io { socket ->
        val query = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n".toByteArray()
        val packet = DatagramPacket(ByteArray(4096), 4096)
        val locations = mutableMapOf<String, URL>()
        try {
            bind(socket)
            socket.soTimeout = 100
            val start = System.nanoTime()
            var sent = 0
            while (locations.size < 64) {
                val elapsed = (System.nanoTime() - start) / 1_000_000
                if (elapsed >= 3000) break
                // Phones on Wi-Fi lose more packets than a Mac, so the query is repeated over the first second
                if (sent < 3 && elapsed >= sent * 500) {
                    socket.send(DatagramPacket(query, query.size, target))
                    sent++
                }
                packet.length = 4096
                try { socket.receive(packet) } catch (_: SocketTimeoutException) { continue }
                val url = location(String(packet.data, 0, packet.length)) ?: continue
                // Only trust a device that describes itself, not one pointing at another host
                if (url.host == packet.address.hostAddress) locations[url.toString()] = url
            }
        } catch (error: IOException) {
            throw NetworkBlocked(error)
        }
        locations.values
    }

    internal fun location(reply: String): URL? =
        reply.split("\r\n").firstOrNull { it.startsWith("location:", ignoreCase = true) }?.let { url(it.drop(9)) }

    internal fun parseDescription(data: ByteArray, id: String): Television? {
        val xml = parse(data) ?: return null
        val base = url(id) ?: return null
        val services = xml.elements("service")
        fun control(type: String) = services.firstOrNull { it.child("serviceType") == type }?.child("controlURL")
            ?.let { url(it, base) }?.takeIf { it.host == base.host }?.toString()
        return Television(id, xml.text("friendlyName")?.ifBlank { null } ?: base.host, control(TRANSPORT) ?: return null, control(RENDERING))
    }

    /** Only plain http addresses that are safe to put in a request line. */
    private fun url(text: String, base: URL? = null): URL? =
        try { URL(base, text.trim()) } catch (_: MalformedURLException) { null }
            ?.takeIf { url -> url.protocol == "http" && url.host.isNotEmpty() && url.port <= 65535 && url.toString().none { it <= ' ' } }

    // Control

    suspend fun load(tv: Television, video: String, subtitles: String?, title: String, live: Boolean) {
        call(tv.control, TRANSPORT, "SetAVTransportURI", "<CurrentURI>${escape(video)}</CurrentURI><CurrentURIMetaData>${escape(metadata(video, subtitles, title, live))}</CurrentURIMetaData>")
        play(tv)
    }

    suspend fun play(tv: Television) { call(tv.control, TRANSPORT, "Play", "<Speed>1</Speed>") }
    suspend fun pause(tv: Television) { call(tv.control, TRANSPORT, "Pause") }
    suspend fun stop(tv: Television) { call(tv.control, TRANSPORT, "Stop") }
    suspend fun seek(tv: Television, seconds: Double) {
        call(tv.control, TRANSPORT, "Seek", "<Unit>REL_TIME</Unit><Target>${clock(seconds)}</Target>")
    }

    suspend fun status(tv: Television): Status {
        val info = call(tv.control, TRANSPORT, "GetTransportInfo")
        val position = call(tv.control, TRANSPORT, "GetPositionInfo")
        return Status(info.text("CurrentTransportState") ?: "", seconds(position.text("RelTime") ?: "") ?: 0.0)
    }

    /** From 0 to 1, or null when the TV does not tell. */
    suspend fun volume(tv: Television): Double? {
        val reply = call(tv.rendering ?: return null, RENDERING, "GetVolume", "<Channel>Master</Channel>")
        return reply.text("CurrentVolume")?.trim()?.toIntOrNull()?.let { it.coerceIn(0, 100) / 100.0 }
    }

    /** [level] goes from 0 to 1. TVs count from 0 to 100. */
    suspend fun setVolume(tv: Television, level: Double) {
        val control = tv.rendering ?: throw CastError("This TV does not allow its volume to be changed.")
        call(control, RENDERING, "SetVolume", "<Channel>Master</Channel><DesiredVolume>${(level.coerceIn(0.0, 1.0) * 100).roundToInt()}</DesiredVolume>")
    }

    private suspend fun call(control: String, service: String, action: String, arguments: String = ""): Document {
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$action xmlns:u=\"$service\"><InstanceID>0</InstanceID>$arguments</u:$action></s:Body></s:Envelope>"
        val reply = http("POST", URL(control), body, "Content-Type: text/xml; charset=\"utf-8\"", "SOAPACTION: \"$service#$action\"")
        val xml = parse(reply.body)
        if (reply.status != 200 || xml == null) {
            throw CastError("The TV refused “$action”: ${xml?.text("errorDescription") ?: "no reason given"}")
        }
        return xml
    }

    internal fun metadata(video: String, subtitles: String?, title: String, live: Boolean): String {
        val captions = subtitles?.let { "<sec:CaptionInfoEx sec:type=\"srt\">${escape(it)}</sec:CaptionInfoEx>" } ?: ""
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns:sec=\"http://www.sec.co.kr/\"><item id=\"1\" parentID=\"0\" restricted=\"1\"><dc:title>${escape(title)}</dc:title><upnp:class>object.item.videoItem.movie</upnp:class><res protocolInfo=\"http-get:*:video/x-matroska:${features(live)}\">${escape(video)}</res>$captions</item></DIDL-Lite>"
    }

    internal fun escape(text: String) =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    internal fun clock(seconds: Double): String {
        val total = seconds.coerceAtLeast(0.0).toInt()
        // Without a fixed locale some phones write other digits than 0-9
        return String.format(Locale.ROOT, "%02d:%02d:%02d", total / 3600, total / 60 % 60, total % 60)
    }

    internal fun seconds(clock: String): Double? {
        val parts = clock.trim().split(":").map { it.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null }
        return if (parts.size == 3) parts.reduce { total, part -> total * 60 + part } else null
    }

    // XML

    /** Refuses a DOCTYPE, which the TV never needs and which could pull in other files or addresses. */
    internal fun parse(data: ByteArray): Document? {
        // Parsing the checked text, not the bytes, so another encoding cannot hide anything
        val text = String(data).trim { it <= ' ' || it == '\uFEFF' }
        if (text.contains("<!DOCTYPE", ignoreCase = true)) return null
        return runCatching {
            DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(InputSource(StringReader(text)))
        }.getOrNull()
    }

    private fun Document.elements(name: String): List<Element> =
        getElementsByTagNameNS("*", name).let { list -> List(list.length) { list.item(it) as Element } }

    private fun Document.text(name: String): String? = getElementsByTagNameNS("*", name).item(0)?.textContent

    private fun Element.child(name: String): String? =
        generateSequence(firstChild, Node::getNextSibling).firstOrNull { it.localName == name }?.textContent?.trim()

    // Sockets

    /** This phone's address as seen from the TV, which matters when a VPN or several networks are active. */
    suspend fun localAddress(tv: Television, bind: (DatagramSocket) -> Unit = {}): String = datagram().io { socket ->
        try {
            bind(socket)
            socket.connect(InetSocketAddress(URL(tv.control).host, 9))
            socket.localAddress.takeUnless { it.isAnyLocalAddress }?.hostAddress
        } catch (_: IOException) {
            null
        } ?: throw CastError("This phone has no network route to the TV.")
    }

    private fun datagram(): DatagramSocket = try { MulticastSocket(0) } catch (_: IOException) { throw CastError("Could not open a network socket.") }

    private class Reply(val status: Int, val body: ByteArray)

    /**
     * Uses a plain socket because HttpURLConnection follows redirects to other hosts, obeys the
     * phone's proxy settings and cannot always be stopped while it connects.
     */
    private suspend fun http(method: String, url: URL, body: String = "", vararg headers: String): Reply {
        val port = if (url.port < 0) 80 else url.port
        val content = body.toByteArray()
        val head = listOf("$method /${url.file.removePrefix("/")} HTTP/1.1", "Host: ${url.host}:$port", *headers, "Content-Length: ${content.size}", "Connection: close", "", "")
        return try {
            withTimeoutOrNull(TIMEOUT.toLong()) {
                Socket().io { socket ->
                    bindSocket(socket)
                    socket.connect(InetSocketAddress(url.host, port), TIMEOUT)
                    socket.getOutputStream().write(head.joinToString("\r\n").toByteArray() + content)
                    read(BufferedInputStream(socket.getInputStream()))
                }
            }
        } catch (_: IOException) {
            null
        } ?: throw CastError("The TV did not answer.")
    }

    private fun read(input: InputStream): Reply {
        val status = line(input).split(" ").getOrNull(1)?.toIntOrNull() ?: throw IOException("Not HTTP")
        val headers = generateSequence { line(input) }.takeWhile { it.isNotEmpty() }.take(100).associate {
            it.substringBefore(":").trim().lowercase(Locale.ROOT) to it.substringAfter(":").trim()
        }
        val body = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        fun take(count: Int): Boolean {
            var left = count
            while (left > 0) {
                val got = input.read(buffer, 0, minOf(left, buffer.size))
                if (got < 0) return false
                if (body.size() + got > MAX_REPLY) throw IOException("Reply too long")
                body.write(buffer, 0, got)
                left -= got
            }
            return true
        }
        if (headers["transfer-encoding"].equals("chunked", ignoreCase = true)) {
            while (true) {
                val size = line(input).substringBefore(";").trim().toIntOrNull(16) ?: throw IOException("Bad chunk")
                if (size == 0 || !take(size)) break
                line(input)
            }
        } else {
            take(headers["content-length"]?.toIntOrNull() ?: Int.MAX_VALUE)
        }
        return Reply(status, body.toByteArray())
    }

    private fun line(input: InputStream): String {
        val line = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte < 0) throw IOException("Reply cut short")
            if (byte == '\n'.code) return line.removeSuffix("\r").toString()
            if (line.length == 8192) throw IOException("Line too long")
            line.append(byte.toChar())
        }
    }

    /** Runs blocking work on a socket. Cancelling closes the socket, which ends the work at once. */
    private suspend fun <S : Closeable, T> S.io(work: (S) -> T): T = coroutineScope {
        val result = async(Dispatchers.IO) {
            try {
                use(work)
            } catch (error: Exception) {
                ensureActive()  // the socket was closed below, which is not a failure
                throw error
            }
        }
        try {
            result.await()
        } catch (error: CancellationException) {
            close()
            throw error
        }
    }
}
