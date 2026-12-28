package org.aircastify.app.media

import java.io.File
import java.util.Locale
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.aircastify.app.CastOptions
import org.aircastify.app.MediaInfo
import org.aircastify.app.SubtitleChoice
import org.aircastify.app.Track
import org.aircastify.app.cast.CastError
import org.aircastify.app.cast.MediaServer
import org.aircastify.app.cast.get
import org.aircastify.app.carriedTo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The ffmpeg under test. AIRCASTIFY_FFMPEG can point at the folder of a trimmed build like the one in the app. */
internal fun tool(name: String) = File(System.getenv("AIRCASTIFY_FFMPEG") ?: "/usr/local/bin", name).path

/** Makes test videos, which needs a full ffmpeg. */
internal fun make(vararg arguments: String) {
    val process = ProcessBuilder(listOf("/usr/local/bin/ffmpeg", "-v", "error", "-nostdin", "-y") + arguments).redirectErrorStream(true).start()
    val log = process.inputStream.reader().readText()
    assertEquals(log, 0, process.waitFor())
}

/** Italian and English sound, English subtitles. */
internal fun video(file: File, seconds: Int = 3, vararg codecs: String = arrayOf("-c:a", "ac3")): File {
    val srt = File(file.path + ".srt").apply { writeText("1\n00:00:00,500 --> 00:00:01,500\nHello\n") }
    make("-f", "lavfi", "-i", "testsrc=d=$seconds:s=320x240:r=10", "-f", "lavfi", "-i", "sine=d=$seconds", "-f", "lavfi", "-i", "sine=f=880:d=$seconds", "-i", srt.path,
         "-map", "0", "-map", "1", "-map", "2", "-map", "3", "-c:v", "mpeg4", "-g", "10", *codecs, "-c:s", "srt",
         "-metadata:s:a:0", "language=ita", "-metadata:s:a:1", "language=eng", "-metadata:s:s:0", "language=eng", file.path)
    srt.delete()
    return file
}

class FFmpegTest {
    @get:Rule val folder = TemporaryFolder()
    private val ffmpeg by lazy { FFmpeg(folder.newFolder("logs"), ::tool) }

    private fun audio(id: Int, codec: String = "ac3", language: String = "") = Track(id, "audio", codec, language, "")
    private fun subtitle(id: Int, codec: String = "subrip", language: String = "") = Track(id, "subtitle", codec, language, "")

    // The expected commands are what Media.swift builds, plus +genpts

    @Test fun copiesByDefault() {
        assertEquals("-v error -nostdin -y -fflags +genpts -i in.mkv -map 0:v:0 -c:v copy -map 0:2 -disposition:a:0 default -c:a copy v.mkv",
            FFmpeg.prepareArguments("in.mkv", CastOptions(audio(2)), null, "v.mkv", "s.srt").joinToString(" "))
        assertEquals("-v error -nostdin -y -fflags +genpts -i in.mkv -map 0:v:0 -c:v copy -f matroska pipe:1",
            FFmpeg.liveArguments("in.mkv", CastOptions(), null, 0.0).joinToString(" "))
    }

    @Test fun convertsWhatTelevisionsCannotPlay() {
        for (codec in listOf("dts", "truehd")) {
            assertEquals("-v error -nostdin -y -ss 600.0 -fflags +genpts -i in.mkv -map 0:v:0 -c:v copy -map 0:1 -disposition:a:0 default -c:a ac3 -b:a 640k -metadata:s DURATION= -f matroska pipe:1",
                FFmpeg.liveArguments("in.mkv", CastOptions(audio(1, codec)), null, 600.0).joinToString(" "))
        }
        assertTrue("stereo wins", FFmpeg.liveArguments("in.mkv", CastOptions(audio(1, "dts"), stereo = true), null, 0.0).containsAll(listOf("aac", "256k")))
    }

    @Test fun delaysAndVolumeInOneCommand() {
        val options = CastOptions(audio(1), stereo = true, volume = 1.5, audioDelay = 0.5, subtitles = SubtitleChoice.Embedded(subtitle(3)), subtitleDelay = -1.0)
        assertEquals("-v error -nostdin -y -ss 2.5 -fflags +genpts -i u -ss 2.5 -itsoffset 0.5 -fflags +genpts -i u -ss 2.5 -itsoffset -1.0 -fflags +genpts -i u -map 0:v:0 -c:v copy " +
            "-map 1:1 -disposition:a:0 default -c:a aac -ac 2 -b:a 256k -filter:a volume=1.5 -map 2:3 -c:s srt -disposition:s:0 default -metadata:s DURATION= -f matroska pipe:1",
            FFmpeg.liveArguments("u", options, null, 2.5).joinToString(" "))
    }

    @Test fun subtitleFilesAndPictures() {
        assertEquals("-v error -nostdin -y -fflags +genpts -i in.mkv -itsoffset 0.0 -i sub -map 0:v:0 -c:v copy -map 0:1 -disposition:a:0 default -c:a ac3 -b:a 640k -filter:a volume=2.0 " +
            "-map 1:0 -c:s srt -disposition:s:0 default v.mkv -map 1:0 -c:s srt s.srt",
            FFmpeg.prepareArguments("in.mkv", CastOptions(audio(1), volume = 2.0, subtitles = SubtitleChoice.File("content://x", "x.srt")), "sub", "v.mkv", "s.srt").joinToString(" "))
        assertEquals("-v error -nostdin -y -fflags +genpts -i in.mkv -map 0:v:0 -c:v copy -map 0:4 -c:s copy -disposition:s:0 default v.mkv",
            FFmpeg.prepareArguments("in.mkv", CastOptions(subtitles = SubtitleChoice.Embedded(subtitle(4, "hdmv_pgs_subtitle"))), null, "v.mkv", "s.srt").joinToString(" "))
    }

    @Test fun neverWritesTimesFfmpegMisreads() {
        assertTrue("0.00010" in FFmpeg.liveArguments("u", CastOptions(), null, 1e-4))
        assertEquals("-v error -nostdin -ss 10.0 -i u -map 0:v:0 -frames:v 1 -vf scale=720:-2 -c:v png -f image2pipe pipe:1", FFmpeg.frameArguments("u", 10.0).joinToString(" "))
    }

    @Test fun readsProbeOutput() {
        val info = FFmpeg.parse("""{"streams":[{"index":0,"codec_name":"hevc","codec_type":"video"},{"index":1,"codec_type":"audio","codec_name":"dts","tags":{"language":"und","title":"Director"}},
            {"index":2,"codec_type":"subtitle","codec_name":"subrip","tags":{"language":"ita"}},{"index":3,"codec_type":"attachment"}],"format":{"duration":"5400.120000"}}""")
        assertEquals(MediaInfo(5400.12, listOf(Track(0, "video", "hevc", "", ""), Track(1, "audio", "dts", "", "Director"), Track(2, "subtitle", "subrip", "ita", ""), Track(3, "attachment", "", "", ""))), info)
        assertEquals(MediaInfo(0.0, emptyList()), FFmpeg.parse("{}"))
    }

    @Test fun carriesChoicesToTheNextEpisode() {
        val before = CastOptions(audio(1, language = "ita"), stereo = true, volume = 1.5, audioDelay = 1.0, subtitles = SubtitleChoice.Embedded(subtitle(3, language = "eng")), subtitleDelay = 2.0)
        val next = MediaInfo(1.0, listOf(audio(1, language = "eng"), audio(2, "dts", "ita"), subtitle(3, language = "fre"), subtitle(5, language = "eng")))
        assertEquals(CastOptions(audio(2, "dts", "ita"), stereo = true, volume = 1.5, subtitles = SubtitleChoice.Embedded(subtitle(5, language = "eng"))), before.carriedTo(next))
        val other = MediaInfo(1.0, listOf(audio(1, language = "jpn"), audio(2, language = "eng")))
        assertEquals("falls back to the phone's language", CastOptions(audio(2, language = "eng"), stereo = true, volume = 1.5), before.carriedTo(other))
        assertEquals(SubtitleChoice.None, CastOptions(subtitles = SubtitleChoice.File("content://x", "x")).carriedTo(next).subtitles)
        assertNull(before.carriedTo(MediaInfo(1.0, emptyList())).audio)
    }

    @Test fun knowsEveryFormOfALanguage() {
        for ((code, short) in mapOf("ger" to "de", "deu" to "de", "de" to "de", "GER" to "de", "de-AT" to "de", "fre" to "fr", "dut" to "nl", "chi" to "zh", "cze" to "cs", "rum" to "ro",
            "gre" to "el", "per" to "fa", "slo" to "sk", "ice" to "is", "mac" to "mk", "ita" to "it", "eng" to "en", "heb" to "he", "iw" to "he", "ind" to "id", "in" to "id", "nor" to "no", "nb" to "no", "nob" to "no", "fil" to "fil", "" to "")) {
            assertEquals(code, short, Track.normalised(code))
        }
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertTrue(audio(1, language = "ger").matchesSystemLanguage)
            assertEquals("Deutsch · AC3", audio(1, language = "ger").label)
            assertFalse(audio(1, language = "dut").matchesSystemLanguage || audio(1).matchesSystemLanguage)
        } finally {
            Locale.setDefault(before)
        }
        val dubbed = MediaInfo(1.0, listOf(audio(1, language = "eng"), audio(2, language = "ger")))
        assertEquals("another file may write it differently", 2, CastOptions(audio(5, language = "deu")).carriedTo(dubbed).audio!!.id)
    }

    @Test fun decodesSubtitles() {
        fun check(text: String, encoding: String, locale: String = "en") = assertEquals(encoding, text, decodeSubtitles(text.toByteArray(charset(encoding)), Locale.forLanguageTag(locale)))
        for (encoding in listOf("UTF-8", "UTF-16", "UTF-16LE", "UTF-16BE")) check("1\nПривет, perché, 你好", encoding)
        assertEquals("no mark is left", "Hé", decodeSubtitles("\uFEFFHé".toByteArray()))
        assertEquals("", decodeSubtitles(ByteArray(0)))
        check("Perché “sì”…", "windows-1252", "it")
        check("Привет", "windows-1251", "ru")
        check("Zażółć gęślą jaźń", "windows-1250", "pl")
        check("Γειά σου", "windows-1253", "el")
        check("Şimdi değil", "windows-1254", "tr")
        check("你好，世界", "GB18030", "zh-CN")
        check("你好，世界", "Big5", "zh-TW")
        check("こんにちは", "Shift_JIS", "ja")
        check("Perché", "windows-1252", "ja") // not valid Japanese
    }

    // The rest runs ffmpeg, like the Mac app's --self-check

    @Test fun keepsTheChosenTracksAndDelaysSubtitles() = runBlocking {
        val source = video(folder.newFile("source.mkv"))
        val info = ffmpeg.probe(source.path)
        assertEquals(listOf("ita", "eng"), info.audio.map { it.language })
        assertEquals(3.0, info.duration, 0.2)
        val options = CastOptions(info.audio[1], subtitles = SubtitleChoice.Embedded(info.subtitles.single()), subtitleDelay = 1.0)
        val prepared = ffmpeg.prepare(source.path, options, null, File(folder.root, "out"))
        val result = ffmpeg.probe(prepared.video.path)
        assertEquals(listOf("eng"), result.audio.map { it.language })
        assertEquals(1, result.subtitles.size)
        val text = prepared.subtitles!!.readText()
        assertTrue(text, Regex("00:00:01,50. --> 00:00:02,50.").containsMatchIn(text)) // sound can begin a few milliseconds before the picture
        assertEquals("no logs are left", 0, File(folder.root, "logs").list()!!.size)
    }

    @Test fun streamsLiveFromAWebAddress() = runBlocking {
        val source = video(folder.newFile("source.mkv"))
        val info = ffmpeg.probe(source.path)
        val options = CastOptions(info.audio[1], stereo = true, volume = 1.5, audioDelay = 0.5, subtitles = SubtitleChoice.Embedded(info.subtitles[0]))
        MediaServer().use { local ->
            MediaServer().use { tv ->
                val remote = local.add(OwnFile(source, "application/octet-stream"), "source.mkv", "127.0.0.1")
                suspend fun stream(start: Double) = tv.publishLive({ ffmpeg.live(remote, options, null, start) { fail(it) } }, "127.0.0.1")
                val whole = get(stream(0.0)).body
                val saved = folder.newFile("live.mkv").apply { writeBytes(whole) }
                val streamed = ffmpeg.probe(saved.path)
                assertEquals(listOf("eng" to "aac"), streamed.audio.map { it.language to it.codec })
                assertEquals(1, streamed.subtitles.size)
                val later = stream(2.0)
                val tail = get(later).body
                assertTrue(tail.isNotEmpty() && tail.size < whole.size)
                assertEquals("says how long the whole video is", 3.0, streamed.duration, 0.2)
                assertEquals("does not claim to be that long", 0.0, ffmpeg.probe(folder.newFile("tail.mkv").apply { writeBytes(tail) }.path).duration, 0.0)
                assertEquals(416, get(later, range = "bytes=500-").status)
            }
        }
    }

    @Test fun readsOldAviFiles() = runBlocking<Unit> {
        // DivX and Xvid films have pictures without times
        val avi = folder.newFile("old.avi")
        make("-f", "lavfi", "-i", "testsrc=d=20:s=320x240:r=25", "-f", "lavfi", "-i", "sine=d=20", "-c:v", "mpeg4", "-bf", "2", "-g", "50", "-c:a", "mp3", avi.path)
        val options = CastOptions(ffmpeg.probe(avi.path).audio.single(), audioDelay = .5)
        assertEquals(20.0, ffmpeg.probe(ffmpeg.prepare(avi.path, options, null, File(folder.root, "out")).video.path).duration, 1.0)
        MediaServer().use { tv ->
            for ((start, length) in listOf(0.0 to 20.0, 10.0 to 10.0)) {
                val saved = folder.newFile("live-$start.mkv").apply { writeBytes(get(tv.publishLive({ ffmpeg.live(avi.path, options, null, start) { fail(it) } }, "127.0.0.1")).body) }
                val pictures = File(folder.root, "pictures-$start.txt").also { make("-i", saved.path, "-map", "0:v", "-c", "copy", "-f", "framecrc", it.path) }.readLines().filter { !it.startsWith("#") }
                assertEquals(length * 25, pictures.size.toDouble(), 50.0)
            }
        }
    }

    @Test fun normalFilesStayTheSame() = runBlocking<Unit> {
        fun packets(file: File) = File(folder.root, "packets.txt").also { make("-i", file.path, "-map", "0", "-c", "copy", "-f", "framehash", it.path) }.readText()
        val mkv = folder.newFile("normal.mkv")
        make("-f", "lavfi", "-i", "testsrc=d=6:s=320x240:r=25", "-f", "lavfi", "-i", "sine=d=6", "-c:v", "libx264", "-bf", "3", "-g", "25", "-c:a", "ac3", mkv.path)
        for (kind in listOf("mkv", "mp4", "ts")) {
            val source = if (kind == "mkv") mkv else folder.newFile("normal.$kind").also { make("-i", mkv.path, "-c", "copy", it.path) }
            val options = CastOptions(ffmpeg.probe(source.path).audio.single())
            val plain = File(folder.root, "plain.mkv")
            val command = FFmpeg.prepareArguments(source.path, options, null, plain.path, "")
            assertEquals(0, ProcessBuilder(listOf(tool("ffmpeg")) + command.filter { it != "-fflags" && it != "+genpts" }).redirectErrorStream(true).start().waitFor())
            assertEquals(packets(plain), packets(ffmpeg.prepare(source.path, options, null, File(folder.root, "out")).video))
        }
    }

    /** android/ffmpeg.sh writes these, so they are missing until it has run. */
    @Test fun creditsWhatFfmpegIncludes() {
        val notices = File("src/main/assets/licenses/ffmpeg.txt")
        assumeTrue(notices.exists())
        for (part in listOf("based in part on the work of the Independent JPEG Group", "# License", "GNU LESSER GENERAL PUBLIC LICENSE")) assertTrue(part, part in notices.readText())
    }

    @Test fun convertsSurroundSound() = runBlocking {
        for ((codec, layout) in listOf("dca" to "5.1(side)", "truehd" to "5.1(side)")) {
            val source = video(folder.newFile("$codec.mkv"), 2, "-c:a", codec, "-strict", "-2", "-ar", "48000", "-channel_layout", layout)
            val track = ffmpeg.probe(source.path).audio[0]
            val prepared = ffmpeg.prepare(source.path, CastOptions(track), null, File(folder.root, "out-$codec"))
            assertEquals("ac3", ffmpeg.probe(prepared.video.path).audio.single().codec)
        }
    }

    @Test fun makesPictures() = runBlocking {
        val source = video(folder.newFile("source.mkv"))
        assertArrayEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47), ffmpeg.frame(source.path, 1.0)!!.copyOf(4))
        // Phones film sideways and turn the picture with a note in the file
        val turned = folder.newFile("turned.mp4")
        make("-display_rotation", "90", "-i", source.path, "-map", "0:v", "-c", "copy", turned.path)
        val png = ffmpeg.frame(turned.path, 0.0)!!
        assertEquals("720 x 960", "${(png[18].toInt() and 255) * 256 + (png[19].toInt() and 255)} x ${(png[22].toInt() and 255) * 256 + (png[23].toInt() and 255)}")
        assertNull(ffmpeg.frame(folder.newFile("empty.mkv").path, 0.0))
    }

    @Test fun explainsFailuresPlainly() = runBlocking {
        val bad = folder.newFile("bad.mkv").apply { writeText("not a video at all") }
        try { fail("read ${ffmpeg.probe(bad.path)}") } catch (error: CastError) {
            assertEquals("This video could not be read. The file may be damaged, or not a video.", error.message)
        }
        val source = video(folder.newFile("source.mkv"))
        val track = ffmpeg.probe(source.path).audio[0]
        val choice = CastOptions(track, subtitles = SubtitleChoice.File("content://x", "x.srt"))
        try { fail("${ffmpeg.prepare(source.path, choice, bad.path, File(folder.root, "out")).video}") } catch (error: CastError) {
            assertFalse(error.message!!, "x.srt" in error.message!! || "bad.mkv" in error.message!!)
        }
        if (File("/dev/full").exists()) {
            val full = File(folder.root, "full").apply { mkdirs() }
            java.nio.file.Files.createSymbolicLink(File(full, "video.mkv").toPath(), File("/dev/full").toPath())
            try { fail("${ffmpeg.prepare(source.path, CastOptions(track), null, full)}") } catch (_: OutOfSpace) {}
        }
    }

    @Test fun cancellingKillsTheProgram() = runBlocking {
        val script = folder.newFile("slow").apply { writeText("#!/bin/sh\nexec sleep 60\n"); setExecutable(true) }
        val slow = FFmpeg(folder.newFolder("slow-logs")) { script.path }
        val before = ProcessHandle.current().children().map { it.pid() }.toList()
        val job = launch { slow.probe("x") }
        delay(500)
        val child = ProcessHandle.current().children().filter { it.pid() !in before }.findFirst().orElse(null)
        assertNotNull(child)
        job.cancelAndJoin()
        delay(200)
        assertFalse(child.isAlive)
        // Also in the moment when it starts
        for (wait in 0..40L) launch { slow.probe("x") }.also { delay(wait) }.cancelAndJoin()
        delay(200)
        assertEquals(emptyList<Long>(), ProcessHandle.current().children().map { it.pid() }.filter { it !in before }.toList())
        assertEquals(0, File(folder.root, "slow-logs").list()!!.size)
    }
}
