package org.aircastify.app.torrent

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.aircastify.app.QueueItem
import org.aircastify.app.TorrentStatus
import org.aircastify.app.cast.CastError
import org.aircastify.app.media.readAtMost
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** One open torrent. A bundled helper downloads the parts being read and serves them on this phone only. */
class TorrentSession private constructor(val videos: List<QueueItem>, private val process: Process, private val folder: File, private val source: Source) {
    /** Enough to open the same torrent again: its link, or what was in its file. */
    private class Source(val link: String, val file: ByteArray?)

    /** Opens the same torrent in [folder], for when the helper has ended. */
    suspend fun reopen(program: String, environment: Map<String, String>, folder: File) =
        open(program, environment, folder) { if (source.file == null) source.link else save(source.file, it) }

    /** Why the helper ended by itself, for example because the phone is full, or null while it runs. */
    fun failure(): String? = if (process.isAlive) null else "The torrent stopped. ${reason(folder) ?: "Try again."}"

    /** Pausing keeps the session but stops using the network. */
    suspend fun pause(paused: Boolean) = withContext(Dispatchers.IO) {
        try {
            process.outputStream.run { write((if (paused) "pause\n" else "resume\n").toByteArray()); flush() }
        } catch (_: IOException) {} // it has ended
    }

    /** Stops the download and deletes what was cached. */
    suspend fun close() = withContext<Unit>(NonCancellable + Dispatchers.IO) {
        process.destroyForcibly().waitFor()
        folder.deleteRecursively()
    }

    companion object {
        const val LARGEST_FILE = 10 shl 20
        private const val LOG = "log.txt"

        /**
         * Waits until the torrent's file list is known. Cancelling gives up.
         * [source] gives a magnet link or the path of a .torrent file, and may put that file in [folder].
         */
        suspend fun open(program: String, environment: Map<String, String>, folder: File, source: suspend (File) -> String): TorrentSession {
            var session: TorrentSession? = null
            var process: Process? = null
            try {
                withContext(Dispatchers.IO) { folder.mkdirs() }
                val link = source(folder)
                val origin = Source(link, if (link.startsWith("magnet:")) null else withContext(Dispatchers.IO) { File(link).readBytes() })
                val command = listOf(program, link, folder.path)
                // Its input stays open: the helper exits when that closes, even if the app crashes
                // Kept here and not returned, because a cancelled caller never gets what withContext returns
                withContext(NonCancellable + Dispatchers.IO) {
                    process = ProcessBuilder(command).redirectError(File(folder, LOG)).apply { environment() += environment }.start()
                }
                val running = process!!
                val line = coroutineScope {
                    val line = async(Dispatchers.IO) { running.inputStream.bufferedReader().readLine() }
                    try {
                        line.await()
                    } catch (error: Throwable) {
                        running.destroyForcibly()
                        throw error
                    }
                }
                val videos = try { JSONArray(line.orEmpty()) } catch (_: JSONException) { throw CastError("Could not open the torrent. ${reason(folder) ?: "The link or file may be damaged."}") }
                return TorrentSession(List(videos.length()) {
                    val video = videos.getJSONObject(it)
                    QueueItem(video.getString("url"), video.getString("name").substringBeforeLast('.'), isTorrent = true)
                }, running, folder, origin).also { session = it }
            } finally {
                if (session == null) withContext(NonCancellable + Dispatchers.IO) {
                    process?.destroyForcibly()?.waitFor()
                    folder.deleteRecursively()
                }
            }
        }

        private fun reason(folder: File): String? {
            val log = runCatching { File(folder, LOG).readLines() }.getOrDefault(emptyList()).lastOrNull { it.isNotBlank() }.orEmpty()
            return when {
                "no space left" in log -> "The phone ran out of free space."
                "no video files" in log -> "It has no video files."
                else -> null
            }
        }

        suspend fun status(video: String): TorrentStatus? = withContext(Dispatchers.IO) {
            try {
                val json = JSONObject(connect(URL(URL(video), "status")).inputStream.use { it.reader().readText() })
                TorrentStatus(json.getLong("done"), json.getLong("size"), json.getInt("peers"))
            } catch (_: IOException) {
                null
            } catch (_: JSONException) {
                null
            }
        }

        private fun connect(url: URL): HttpURLConnection =
            (if (url.host == "127.0.0.1") url.openConnection(Proxy.NO_PROXY) else url.openConnection()).let { it as HttpURLConnection }.apply {
                connectTimeout = 15_000
                readTimeout = 15_000
                instanceFollowRedirects = false // it would refuse to go from http to https
            }

        /** Saves a .torrent file from the web to [folder] and returns its path. */
        suspend fun download(address: String, folder: File): String = withContext(Dispatchers.IO) {
            try {
                var url = URL(address)
                repeat(6) {
                    val connection = connect(url)
                    when (connection.responseCode) {
                        200 -> return@withContext connection.inputStream.use { save(it.readAtMost(LARGEST_FILE), folder) }
                        in 301..308 -> url = URL(url, connection.getHeaderField("Location") ?: throw IOException()).also { connection.disconnect() }
                        else -> throw IOException()
                    }
                    if (url.protocol !in listOf("http", "https")) throw IOException()
                }
                throw IOException()
            } catch (_: IOException) {
                throw CastError("The torrent file could not be downloaded.")
            }
        }

        /** Saves a .torrent file to [folder] and returns its path. */
        fun save(data: ByteArray, folder: File): String {
            // Every .torrent file is a dictionary, which starts with a d
            if (data.size > LARGEST_FILE || data.firstOrNull() != 'd'.code.toByte()) throw CastError("That isn't a .torrent file.")
            return File(folder, "source.torrent").apply { writeBytes(data) }.path
        }
    }
}
