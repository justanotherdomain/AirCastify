package org.aircastify.app.media

import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.aircastify.app.CastOptions
import org.aircastify.app.MediaInfo
import org.aircastify.app.SubtitleChoice
import org.aircastify.app.Track
import org.aircastify.app.cast.CastError
import org.aircastify.app.cast.LiveStream
import org.json.JSONObject

class PreparedMedia(val video: File, val subtitles: File?)

/** The phone filled up. Casting can go on without a copy of the video. */
class OutOfSpace : Exception()

/** Runs the bundled ffmpeg and ffprobe. [program] gives the path of each, [folder] takes their logs. */
class FFmpeg(private val folder: File, private val program: (String) -> String) {
    private class Failure(val log: String) : Exception()

    private fun start(tool: String, arguments: List<String>, log: File): Process {
        folder.mkdirs()
        return ProcessBuilder(listOf(program(tool)) + arguments)
            .redirectInput(File("/dev/null"))
            .redirectError(log) // to a file, so a chatty tool cannot fill a pipe and hang
            .start()
    }

    /** Returns what the tool wrote to stdout. Cancelling kills it. */
    private suspend fun run(tool: String, arguments: List<String>): ByteArray {
        folder.mkdirs()
        val log = File.createTempFile(tool, ".log", folder)
        var process: Process? = null
        try {
            // Kept here and not returned, because a cancelled caller never gets what withContext returns
            withContext(NonCancellable + Dispatchers.IO) { process = start(tool, arguments, log) }
            val running = process!!
            val data = coroutineScope {
                val output = async(Dispatchers.IO) { running.inputStream.readBytes().also { running.waitFor() } }
                try { output.await() } finally { running.destroyForcibly() }
            }
            val text = log.readText()
            // When reading breaks off, for example with a USB stick, ffmpeg ends as if the video were complete
            if (running.exitValue() != 0 || CUT_OFF in text) throw Failure(text)
            return data
        } finally {
            process?.destroyForcibly()
            log.delete()
        }
    }

    suspend fun probe(input: String): MediaInfo = try {
        parse(String(run("ffprobe", probeArguments(input))))
    } catch (failure: Failure) {
        throw CastError("This video could not be read. The file may be damaged, or not a video.")
    }

    /** Writes an MKV holding only the chosen tracks, so the TV has nothing else to pick and can seek freely. */
    suspend fun prepare(input: String, options: CastOptions, subtitleFile: String?, output: File): PreparedMedia {
        output.mkdirs()
        val video = File(output, "video.mkv")
        val srt = File(output, "subtitles.srt")
        try {
            run("ffmpeg", prepareArguments(input, options, subtitleFile, video.path, srt.path))
        } catch (failure: Failure) {
            throw if (NO_SPACE in failure.log) OutOfSpace() else CastError(explain(failure.log))
        }
        return PreparedMedia(video, srt.takeIf { it.exists() })
    }

    /** The same MKV while it is being made, for videos that are still downloading or too big to copy. */
    fun live(input: String, options: CastOptions, subtitleFile: String?, from: Double, failed: (String) -> Unit): LiveStream {
        folder.mkdirs()
        val log = File.createTempFile("live", ".log", folder)
        val process = try { start("ffmpeg", liveArguments(input, options, subtitleFile, from), log) } catch (error: IOException) {
            log.delete()
            throw error
        }
        return object : LiveStream {
            @Volatile private var closed = false
            override val input: InputStream = object : FilterInputStream(process.inputStream) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val count = super.read(buffer, offset, length)
                    if (count < 0 && process.waitFor() != 0 && !closed) failed(explain(log.readText()))
                    return count
                }
            }

            override fun close() {
                closed = true
                process.destroyForcibly()
                log.delete()
            }
        }
    }

    /** A still as PNG, or null. */
    suspend fun frame(input: String, seconds: Double): ByteArray? =
        try { run("ffmpeg", frameArguments(input, seconds)).takeIf { it.isNotEmpty() } } catch (_: Failure) { null }

    companion object {
        private const val NO_SPACE = "No space left on device"

        private const val CUT_OFF = "Stream ends prematurely"

        internal fun explain(log: String): String {
            System.err.println("ffmpeg: ${log.takeLast(2000)}") // Android puts this in the system log
            return when {
                NO_SPACE in log -> "The phone ran out of free space."
                Regex("$CUT_OFF|Error during demuxing|Invalid data found|moov atom not found").containsMatchIn(log) -> "The video could not be read to the end. The file may be damaged."
                "ubtitle" in log -> "These subtitles could not be used. Try other subtitles, or none."
                else -> "This video could not be prepared for the TV."
            }
        }

        internal fun probeArguments(input: String) = listOf("-v", "error", "-of", "json", "-show_streams", "-show_format", input)

        internal fun parse(json: String): MediaInfo {
            val output = JSONObject(json)
            val streams = output.optJSONArray("streams")
            return MediaInfo(
                duration = output.optJSONObject("format")?.optString("duration")?.toDoubleOrNull() ?: 0.0,
                tracks = List(streams?.length() ?: 0) {
                    val stream = streams!!.getJSONObject(it)
                    val tags = stream.optJSONObject("tags") ?: JSONObject()
                    Track(stream.getInt("index"), stream.optString("codec_type"), stream.optString("codec_name"),
                          tags.optString("language").takeIf { code -> code != "und" }.orEmpty(), tags.optString("title"))
                },
            )
        }

        private val CastOptions.hasImageSubtitles get() = (subtitles as? SubtitleChoice.Embedded)?.track?.isImageSubtitle == true

        /** Never like 1.0E-4, which ffmpeg does not take for a time */
        private fun number(value: Double) = value.toBigDecimal().toPlainString()

        /** Input, track and codec arguments shared by both ways of casting. Video is never re-encoded. */
        private fun trackArguments(source: String, options: CastOptions, subtitleFile: String?, start: Double): Pair<List<String>, String?> {
            val seek = if (start > 0) listOf("-ss", number(start)) else emptyList()
            // Old AVI files do not say when to show each picture, and an MKV has to
            val video = listOf("-fflags", "+genpts", "-i", source)
            val inputs = (seek + video).toMutableList()
            var count = 1
            // Reading the file a second time lets a delay move one track without the others
            fun delayed(input: List<String>, delay: Double): Int {
                inputs += seek + listOf("-itsoffset", number(delay)) + input
                return count++
            }

            val output = mutableListOf("-map", "0:v:0", "-c:v", "copy")
            options.audio?.let { audio ->
                val index = if (options.audioDelay == 0.0) 0 else delayed(video, options.audioDelay)
                output += listOf("-map", "$index:${audio.id}", "-disposition:a:0", "default")
                // Many TVs, Samsung included, cannot decode these
                val unsupported = audio.codec in listOf("dts", "truehd")
                output += when {
                    options.stereo -> listOf("-c:a", "aac", "-ac", "2", "-b:a", "256k")
                    unsupported || options.volume != 1.0 -> listOf("-c:a", "ac3", "-b:a", "640k")
                    else -> listOf("-c:a", "copy")
                }
                if (options.volume != 1.0) output += listOf("-filter:a", "volume=${number(options.volume)}")
            }
            val subtitleMap = when (val choice = options.subtitles) {
                SubtitleChoice.None -> null
                is SubtitleChoice.Embedded -> "${if (options.subtitleDelay == 0.0) 0 else delayed(video, options.subtitleDelay)}:${choice.track.id}"
                is SubtitleChoice.File -> "${delayed(listOf("-i", subtitleFile ?: choice.uri), options.subtitleDelay)}:0"
            }
            if (subtitleMap != null) {
                output += listOf("-map", subtitleMap, "-c:s", if (options.hasImageSubtitles) "copy" else "srt", "-disposition:s:0", "default")
            }
            return listOf("-v", "error", "-nostdin", "-y") + inputs + output to subtitleMap
        }

        internal fun prepareArguments(input: String, options: CastOptions, subtitleFile: String?, video: String, srt: String): List<String> {
            val (arguments, subtitles) = trackArguments(input, options, subtitleFile, 0.0)
            val separate = if (subtitles == null || options.hasImageSubtitles) emptyList() else listOf("-map", subtitles, "-c:s", "srt", srt)
            return arguments + video + separate
        }

        internal fun liveArguments(input: String, options: CastOptions, subtitleFile: String?, start: Double) =
            trackArguments(input, options, subtitleFile, start).first +
                // Or a stream from the middle claims to be as long as the whole video
                (if (start > 0) listOf("-metadata:s", "DURATION=") else emptyList()) + listOf("-f", "matroska", "pipe:1")

        internal fun frameArguments(input: String, seconds: Double) =
            listOf("-v", "error", "-nostdin", "-ss", number(seconds), "-i", input, "-map", "0:v:0", "-frames:v", "1",
                   "-vf", "scale=720:-2", "-c:v", "png", "-f", "image2pipe", "pipe:1")

        fun size(bytes: Long): String = String.format(Locale.getDefault(), "%.1f GB", bytes / 1e9)
    }
}
