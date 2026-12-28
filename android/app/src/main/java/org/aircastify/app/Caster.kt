package org.aircastify.app

import java.io.File
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.aircastify.app.cast.CastError
import org.aircastify.app.cast.Dlna
import org.aircastify.app.cast.LiveSource
import org.aircastify.app.cast.MediaServer
import org.aircastify.app.cast.NetworkBlocked
import org.aircastify.app.cast.Television
import org.aircastify.app.media.FFmpeg
import org.aircastify.app.media.InMemory
import org.aircastify.app.media.OpenFile
import org.aircastify.app.media.OutOfSpace
import org.aircastify.app.media.OwnFile
import org.aircastify.app.media.decodeSubtitles
import org.aircastify.app.media.readAtMost
import org.aircastify.app.torrent.TorrentSession

/** What the engine needs from the phone. The tests use a computer instead. */
interface Phone {
    /** For copies of videos and torrent downloads. Everything in it is deleted when the app starts. */
    val temporary: File
    val torrentEnvironment: Map<String, String>
    val onLocalNetwork: StateFlow<Boolean> // Wi-Fi or Ethernet
    val onMobileData: StateFlow<Boolean>

    /** The path of a bundled program. */
    fun program(name: String): String

    /** Ends programs left over from an earlier run. */
    fun endStrays() {}
    fun freeSpace(): Long = temporary.usableSpace

    /** The name of a content:// address and its bytes. Throws a CastError when it cannot be read. */
    fun open(uri: String): Pair<String, OpenFile>
    fun forget(uri: String) {}
    suspend fun discover(): List<Television>

    /** Ties a socket to the local network before it is used. */
    fun bind(socket: DatagramSocket) {}

    /** Called before casting begins, so that the phone stays awake while [Caster.active] is true. */
    fun startCasting() {}
}

/** Does all the work behind the screen. Everything runs on [scope]'s single thread, except slow work inside other classes. */
class Caster(private val phone: Phone, private val scope: CoroutineScope, private val tick: Long = 1000) : CasterActions {
    private val mutable = MutableStateFlow(CasterState())
    override val state = mutable.asStateFlow()
    private val now get() = mutable.value

    /** True from the request to cast until the TV stops, including the time between two videos. */
    val active: StateFlow<Boolean> get() = working
    private val working = MutableStateFlow(false)

    private val ffmpeg = FFmpeg(phone.temporary, phone::program)
    private val server = MediaServer()
    private val local = MediaServer(InetAddress.getByName(LOOPBACK)) // for ffmpeg, which cannot open content:// addresses
    private val copies = File(phone.temporary, "cast")
    private val files = mutableMapOf<String, OpenFile>()
    private val inputs = mutableMapOf<String, String>() // where ffmpeg finds each item of the queue
    private val torrents = mutableListOf<Torrent>()
    private val torrentJobs = mutableListOf<Job>()
    private val frames = object : LinkedHashMap<String, ByteArray>(16, .75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, ByteArray>) = size > 24
    }

    /** The videos keep their place in the queue when the helper has to be started again. */
    private class Torrent(var session: TorrentSession) {
        val videos = session.videos
    }

    private var loadJob: Job? = null
    private var castJob: Job? = null
    private var stopJob: Job? = null
    private var statusJob: Job? = null
    private var target: Television? = null
    private var pendingSeek: Double? = null
    private var pendingVolume: Int? = null
    private var volumeJob: Job? = null
    @Volatile private var liveFailure: String? = null

    private val cleaned = scope.launch(Dispatchers.IO) {
        phone.endStrays()
        phone.temporary.deleteRecursively()
        phone.temporary.mkdirs()
    }

    init {
        scope.launch {
            phone.onLocalNetwork.collect { available ->
                val returned = available && now.offline
                update { copy(offline = !available) }
                if (returned && now.televisions.isEmpty()) search()
            }
        }
        scope.launch {
            phone.onMobileData.collect { mobile ->
                torrents.toList().forEach { it.session.pause(mobile) }
                if (mobile && torrents.isNotEmpty()) fail("Torrents only download on Wi-Fi. They go on when the phone is back on it.")
            }
        }
    }

    private inline fun update(change: CasterState.() -> CasterState) = mutable.update { it.change() }
    private fun fail(message: String?) = update { copy(error = message ?: "Something went wrong.") }
    override fun dismissError() = update { copy(error = null) }

    // Queue

    override fun addVideos(uris: List<String>) {
        scope.launch {
            for (uri in uris) attempt {
                if (now.queue.any { it.uri == uri }) return@attempt
                append(listOf(QueueItem(uri, open(uri).substringBeforeLast('.'))))
            }
        }
    }

    /** Opens a content:// address for ffmpeg and returns the file's name. */
    private suspend fun open(uri: String): String {
        cleaned.join()
        val (name, file) = withContext(Dispatchers.IO) { phone.open(uri) }
        files.put(uri, file)?.close()
        inputs[uri] = local.add(file, name, LOOPBACK)
        return name
    }

    override fun addTorrentFile(uri: String) = openTorrent { folder ->
        val (_, file) = phone.open(uri)
        TorrentSession.save(file.use { it.open(0).readAtMost(TorrentSession.LARGEST_FILE) }, folder)
    }

    override fun addLink(text: String) {
        val link = text.trim()
        when (link.substringBefore(':').lowercase()) {
            "magnet" -> openTorrent { "magnet:" + link.substringAfter(':') }
            "http", "https" -> openTorrent { TorrentSession.download(link, it) }
            else -> fail("That isn't a magnet link or the web address of a .torrent file.")
        }
    }

    private fun openTorrent(source: suspend (File) -> String) {
        if (phone.onMobileData.value) return fail("Torrents only download on Wi-Fi. Connect to Wi-Fi and try again.")
        torrentJobs.removeAll { it.isCompleted }
        torrentJobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
            update { copy(openingTorrents = openingTorrents + 1) }
            try {
                attempt {
                    cleaned.join()
                    val session = TorrentSession.open(phone.program(TORRENT), phone.torrentEnvironment, torrentFolder()) { withContext(Dispatchers.IO) { source(it) } }
                    torrents += Torrent(session)
                    session.videos.forEach { inputs[it.uri] = it.uri }
                    if (phone.onMobileData.value) session.pause(true)
                    append(session.videos)
                }
            } finally {
                update { copy(openingTorrents = openingTorrents - 1) }
            }
        }
    }

    private fun torrentFolder() = File(phone.temporary, "torrent-${UUID.randomUUID()}")

    /** Starts the torrent's helper again if it has ended, for example because the phone was full. */
    private suspend fun wake(item: QueueItem) {
        val torrent = torrents.firstOrNull { item in it.videos } ?: return
        if (torrent.session.failure() == null) return
        if (phone.onMobileData.value) throw CastError("Torrents only download on Wi-Fi. Connect to Wi-Fi and try again.")
        torrent.session.close() // gives back the space first
        val session = try { torrent.session.reopen(phone.program(TORRENT), phone.torrentEnvironment, torrentFolder()) } catch (_: CastError) {
            throw CastError("The torrent could not be opened again. Remove it and add it again.")
        }
        torrent.session = session
        if (torrent !in torrents) return session.close() // removed in the meantime
        torrent.videos.zip(session.videos) { old, new -> inputs[old.uri] = new.uri }
    }

    override fun cancelTorrents() = torrentJobs.forEach { it.cancel() }

    private fun append(items: List<QueueItem>) {
        update { copy(queue = (queue + items).distinctBy { it.uri }) }
        if (now.selected == null) items.firstOrNull()?.let(::show)
    }

    override fun remove(item: QueueItem) {
        if (item == now.playing || item == now.selected) stop()
        val following = if (item == now.selected) now.next ?: now.queue.firstOrNull { it != item } else now.selected
        update { copy(queue = queue - item) }
        show(following)
        inputs -= item.uri
        files.remove(item.uri)?.close()
        if (!item.isTorrent) phone.forget(item.uri)
        for (torrent in torrents.filter { torrent -> torrent.videos.none { it in now.queue } }) {
            torrents -= torrent
            scope.launch { torrent.session.close() }
        }
    }

    override fun select(item: QueueItem) {
        if (item in now.queue) show(item)
    }

    /** Selects the item and reads its tracks. */
    private fun show(item: QueueItem?) {
        if (item == now.selected && (item == null || now.media != null || loadJob?.isActive == true)) return
        loadJob?.cancel()
        statusJob?.cancel()
        val previous = now.options
        update { copy(selected = item, media = null, position = 0.0, torrent = null) }
        if (item == null) return
        loadJob = scope.launch {
            attempt {
                wake(item)
                val media = ffmpeg.probe(input(item))
                if (media.tracks.none { it.kind == "video" }) throw CastError("“${item.name}” has no video in it.")
                update { copy(media = media, options = previous.carriedTo(media)) }
            }
        }
        if (item.isTorrent) statusJob = scope.launch {
            while (true) {
                inputs[item.uri]?.let { TorrentSession.status(it) }?.let { update { copy(torrent = it) } }
                delay(2 * tick)
            }
        }
    }

    private fun input(item: QueueItem) = inputs[item.uri] ?: throw CastError("“${item.name}” is no longer in the queue.")

    /** Shows what goes wrong, in plain words. */
    private suspend fun attempt(action: suspend () -> Unit) {
        try {
            action()
        } catch (error: CancellationException) {
            throw error
        } catch (error: CastError) {
            fail(error.message)
        } catch (error: IOException) {
            System.err.println("AirCastify: $error")
            fail(if (phone.freeSpace() < 50_000_000) "The phone ran out of free space." else "Something went wrong with a file on this phone. Try again.")
        }
    }

    // Options

    override fun setOptions(options: CastOptions) = update { copy(options = options) }

    override fun useSubtitleFile(uri: String) {
        val item = now.selected
        scope.launch {
            attempt {
                val (name, data) = withContext(Dispatchers.IO) {
                    val (name, file) = phone.open(uri)
                    name to file.use { it.open(0).readAtMost(LARGEST_SUBTITLES) }
                }
                phone.forget(uri)
                if (data.size > LARGEST_SUBTITLES) throw CastError("That file is too big to be subtitles.")
                inputs[uri] = local.add(InMemory(decodeSubtitles(data).toByteArray(), "text/plain"), name, LOOPBACK)
                if (now.selected == item) update { copy(options = options.copy(subtitles = SubtitleChoice.File(uri, name))) }
            }
        }
    }

    /** Torrents have no stills, because fetching one would download extra parts. */
    override suspend fun frame(seconds: Double): ByteArray? {
        val item = now.selected?.takeIf { !it.isTorrent && now.duration > 0 } ?: return null
        val second = (minOf(seconds, now.duration - 1) / 10).toInt() * 10
        val key = "$second ${item.uri}"
        frames[key]?.let { return it }
        delay(120) // skip frames the finger only passes over
        val picture = try { ffmpeg.frame(inputs[item.uri] ?: return null, second.toDouble()) } catch (_: IOException) { null }
        return picture?.also { frames[key] = it }
    }

    // TVs

    override fun search() {
        if (now.searching) return
        update { copy(searching = true) }
        scope.launch {
            try {
                attempt { find() }
            } finally {
                update { copy(searching = false) }
            }
        }
    }

    private suspend fun find() {
        var refusals = 0
        while (true) {
            phone.onLocalNetwork.first { it }
            val found = try { phone.discover() } catch (_: NetworkBlocked) {
                // Also happens for a moment while the phone joins a network
                if (++refusals == 3) throw CastError("The phone blocked the search for TVs. If you use a VPN, turn it off or let it reach your local network.")
                delay(2 * tick)
                continue
            }
            return update {
                val kept = found.firstOrNull { it.id == television?.id } ?: television.takeIf { casting || preparing }
                copy(televisions = found, television = kept ?: found.firstOrNull())
            }
        }
    }

    override fun choose(television: Television) = update { copy(television = television) }

    // Playback

    override fun cast() {
        if (now.canCast) now.selected?.let(::play)
    }

    override fun play(item: QueueItem) {
        if (item !in now.queue) return
        val tv = now.television
        val previous = castJob
        if (item != (now.playing ?: item)) stop() else previous?.cancel()
        show(item)
        if (tv == null) return
        working.value = true
        phone.startCasting()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            stopJob?.join() // or the TV might take the stop for the new video
            playFrom(item, tv)
        }
        castJob = job
        job.invokeOnCompletion {
            scope.launch { if (castJob == job) working.value = false }
        }
        job.start()
    }

    private suspend fun playFrom(first: QueueItem, tv: Television) {
        var item = first
        while (true) {
            update { copy(preparing = true) }
            try {
                loadJob?.join()
                if (now.selected != item || now.media == null) return
                pendingSeek = null
                if (!run(item, tv, now.position)) return
            } finally {
                update { copy(preparing = false) }
            }
            item = now.queue.getOrNull(now.queue.indexOf(item) + 1).takeIf { item in now.queue } ?: return
            show(item)
        }
    }

    /** Casts one video. Returns true when it ran to its end. */
    private suspend fun run(item: QueueItem, tv: Television, start: Double): Boolean {
        val options = now.options
        val duration = now.duration
        var finished = false
        try {
            attempt {
                liveFailure = null
                wake(item)
                update { copy(playing = item) }
                val live = item.isTorrent || !loadCopy(item, options, tv, start)
                if (live) {
                    if (item.isTorrent) TorrentSession.status(input(item))?.let { checkSpace(it.size - it.done) }
                    target = tv
                    loadLive(item, options, tv, start)
                }
                update { copy(casting = true, castOptions = options, paused = false, preparing = false) }
                finished = follow(item, options, tv, start, duration, live)
                if (!finished) failure(item)?.let { throw CastError(it) }
            }
        } finally {
            target = null
            pendingSeek = null
            pendingVolume = null
            update { copy(casting = false, playing = null, castOptions = null, paused = false, tvVolume = null, position = if (finished && selected == item) 0.0 else position) }
            server.unpublish()
            withContext(NonCancellable + Dispatchers.IO) { copies.deleteRecursively() }
        }
        return finished
    }

    /** Casts a copy of the video, in which the TV can seek by itself. Returns false when there is no space for one. */
    private suspend fun loadCopy(item: QueueItem, options: CastOptions, tv: Television, start: Double): Boolean {
        val size = files[item.uri]?.size ?: 0
        if (phone.freeSpace() < size + SPARE) return false
        val prepared = try { ffmpeg.prepare(input(item), options, subtitleFile(options), copies) } catch (_: OutOfSpace) {
            withContext(Dispatchers.IO) { copies.deleteRecursively() }
            return false
        }
        val (video, subtitles) = server.publish(
            OwnFile(prepared.video, "video/x-matroska"), prepared.subtitles?.let { OwnFile(it, "application/x-subrip") }, Dlna.localAddress(tv, phone::bind))
        target = tv
        Dlna.load(tv, video, subtitles, item.name, live = false)
        if (start > 0 && pendingSeek == null) pendingSeek = start
        return true
    }

    private suspend fun loadLive(item: QueueItem, options: CastOptions, tv: Television, start: Double) {
        val (input, subtitles) = input(item) to subtitleFile(options)
        liveFailure = null
        val url = server.publishLive(LiveSource { ffmpeg.live(input, options, subtitles, start) { liveFailure = it } }, Dlna.localAddress(tv, phone::bind))
        Dlna.load(tv, url, null, item.name, live = true)
    }

    private fun subtitleFile(options: CastOptions) = (options.subtitles as? SubtitleChoice.File)?.let { inputs[it.uri] }

    private fun checkSpace(size: Long) {
        if (phone.freeSpace() < size + SPARE) throw CastError("Not enough free space on the phone. This video needs ${FFmpeg.size(size)} while casting.")
    }

    private fun failure(item: QueueItem) = torrents.firstOrNull { item in it.videos }?.session?.failure() ?: liveFailure

    /** Tracks the TV until it stops. Returns true when the video ran to its end. */
    private suspend fun follow(item: QueueItem, options: CastOptions, tv: Television, start: Double, duration: Double, live: Boolean): Boolean {
        var offset = if (live) start else 0.0 // a live stream's clock starts at 0 wherever it begins
        var (started, last) = false to start
        var (refusals, restarts, ticks) = Triple(0, 0, 0)
        var hopeless = 0
        var heard = System.nanoTime()
        while (true) {
            delay(tick)
            val goal = pendingSeek
            if (goal != null && (live || started)) {
                try {
                    if (live) {
                        loadLive(item, options, tv, goal)
                        offset = goal
                        started = false
                    } else {
                        Dlna.seek(tv, goal)
                    }
                    if (pendingSeek == goal) pendingSeek = null
                    last = goal
                    refusals = 0
                } catch (error: CastError) {
                    // TVs refuse to seek while they are still loading, so try again for a while
                    if (++refusals == 10) {
                        pendingSeek = null
                        refusals = 0
                        fail(error.message)
                    }
                }
                continue
            }
            val status = try { Dlna.status(tv) } catch (_: CastError) {
                // A phone changing access points is away for a few seconds, longer than a Mac on a desk
                if (System.nanoTime() - heard > 20 * tick * 1_000_000) throw CastError("Lost contact with the TV.")
                continue
            }
            heard = System.nanoTime()
            if (ticks++ % 5 == 0) readVolume(tv)
            // The TV can still begin with what it got before the stream broke off
            if (!started && liveFailure != null && ++hopeless == 10) return false
            if (status.state in listOf("STOPPED", "NO_MEDIA_PRESENT")) {
                if (started && duration > 0 && last > duration - 20) return true
                // Android can end a program at any time. Go on from the same place, but not for ever.
                if (started && (liveFailure == null || ++restarts > 3)) return false
                if (started) pendingSeek = last
                continue
            }
            if (status.state == "PLAYING") started = true
            update { copy(paused = status.state == "PAUSED_PLAYBACK") }
            if (!started || pendingSeek != null) continue
            last = offset + status.position
            if (now.selected == item) update { copy(position = minOf(last, duration)) }
        }
    }

    override fun playPause() {
        if (!now.casting) return cast()
        val resume = now.paused
        update { copy(paused = !resume) } // the TV's own answer follows within a second
        command { if (resume) Dlna.play(it) else Dlna.pause(it) }
    }

    override fun seek(seconds: Double) {
        val goal = seconds.coerceIn(0.0, now.duration)
        update { copy(position = goal) }
        if (now.playing == now.selected && now.playing != null) pendingSeek = goal
    }

    override fun stop() {
        command { Dlna.stop(it) }?.let { stopJob = it }
        castJob?.cancel()
    }

    private fun command(action: suspend (Television) -> Unit): Job? {
        val tv = target ?: return null
        return scope.launch { attempt { action(tv) } }
    }

    // Volume

    private suspend fun readVolume(tv: Television) {
        val volume = try { Dlna.volume(tv) } catch (_: CastError) { return }
        if (pendingVolume == null) update { copy(tvVolume = volume?.let { (it * 100).roundToInt() }) }
    }

    override fun setTvVolume(percent: Int) {
        val tv = target ?: return
        if (now.tvVolume == null) return
        val goal = percent.coerceIn(0, 100)
        update { copy(tvVolume = goal) }
        pendingVolume = goal
        if (volumeJob?.isActive == true) return
        // While a finger drags the slider, only the latest value is sent
        volumeJob = scope.launch {
            attempt {
                while (true) {
                    val volume = pendingVolume ?: break
                    try { Dlna.setVolume(tv, volume / 100.0) } finally { if (pendingVolume == volume) pendingVolume = null }
                }
            }
        }
    }

    // End

    /** Stops everything, empties the queue and deletes what was downloaded. The engine can be used again afterwards. */
    fun quit(): Job {
        stop()
        cancelTorrents()
        loadJob?.cancel()
        statusJob?.cancel()
        val sessions = torrents.map { it.session }
        torrents.clear()
        local.unpublish()
        inputs.clear()
        frames.clear()
        files.values.forEach { it.close() }
        files.keys.forEach(phone::forget)
        files.clear()
        update { CasterState(televisions = televisions, television = television, offline = offline, searching = searching, openingTorrents = openingTorrents) }
        return scope.launch { sessions.forEach { it.close() } }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val SPARE = 500_000_000L
        const val LARGEST_SUBTITLES = 10 shl 20
        const val TORRENT = "aircastify_torrent"
    }
}

/** Keeps the languages and sound settings picked for the previous episode. */
internal fun CastOptions.carriedTo(media: MediaInfo) = copy(
    audio = media.audio.firstOrNull { it.languageCode == audio?.languageCode } ?: media.audio.firstOrNull { it.matchesSystemLanguage } ?: media.audio.firstOrNull(),
    subtitles = (subtitles as? SubtitleChoice.Embedded)?.let { old -> media.subtitles.firstOrNull { it.languageCode == old.track.languageCode } }
        ?.let(SubtitleChoice::Embedded) ?: SubtitleChoice.None,
    audioDelay = 0.0,
    subtitleDelay = 0.0,
)
