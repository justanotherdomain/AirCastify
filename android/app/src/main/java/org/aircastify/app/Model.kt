package org.aircastify.app

import kotlinx.coroutines.flow.StateFlow
import org.aircastify.app.cast.Television
import java.util.Locale

/** One audio or subtitle track. [id] is ffmpeg's stream index. */
data class Track(val id: Int, val kind: String, val codec: String, val language: String, val title: String) {
    val isImageSubtitle get() = codec in setOf("hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle")

    /** The language in a form that can be compared. */
    val languageCode get() = normalised(language)

    val label: String
        get() = listOf(if (language.isEmpty()) "Track $id" else languageName(language), title, codec.uppercase(Locale.ROOT))
            .filter { it.isNotEmpty() }.joinToString(" · ")

    val matchesSystemLanguage get() = language.isNotEmpty() && languageCode == normalised(Locale.getDefault().language)

    companion object {
        fun languageName(code: String): String = Locale.forLanguageTag(normalised(code)).displayLanguage.ifEmpty { code }

        /** Two letters where they exist: "de" for "deu", for "ger" as MKV files write it, and for "de-AT". */
        internal fun normalised(code: String): String = code.lowercase(Locale.ROOT).substringBefore('-').let { CODES[it] ?: it }

        private val CODES by lazy {
            // Android does not know the second set of three-letter codes, nor that two letters were replaced
            val others = "alb sq arm hy baq eu bur my chi zh cze cs dut nl fre fr geo ka ger de gre el ice is mac mk mao mi may ms per fa rum ro slo sk tib bo wel cy iw he in id ji yi nb no nob no"
            Locale.getISOLanguages().associateBy { Locale.forLanguageTag(it).isO3Language } +
                others.split(" ").chunked(2).associate { (old, new) -> old to new } + mapOf("heb" to "he", "ind" to "id", "yid" to "yi")
        }
    }
}

data class MediaInfo(val duration: Double, val tracks: List<Track>) {
    val audio get() = tracks.filter { it.kind == "audio" }
    val subtitles get() = tracks.filter { it.kind == "subtitle" }
}

sealed interface SubtitleChoice {
    data object None : SubtitleChoice
    data class Embedded(val track: Track) : SubtitleChoice
    data class File(val uri: String, val name: String) : SubtitleChoice
}

data class CastOptions(
    val audio: Track? = null,
    val stereo: Boolean = false,
    val volume: Double = 1.0,
    val audioDelay: Double = 0.0,
    val subtitles: SubtitleChoice = SubtitleChoice.None,
    val subtitleDelay: Double = 0.0,
)

/** [uri] is a content:// address, or a http://127.0.0.1 one served by the torrent helper. */
data class QueueItem(val uri: String, val name: String, val isTorrent: Boolean = false)

data class TorrentStatus(val done: Long, val size: Long, val peers: Int)

/** Everything the screen shows. */
data class CasterState(
    val queue: List<QueueItem> = emptyList(),
    val selected: QueueItem? = null,
    val media: MediaInfo? = null,
    val options: CastOptions = CastOptions(),
    val castOptions: CastOptions? = null, // what the TV is playing now
    val televisions: List<Television> = emptyList(),
    val television: Television? = null,
    val searching: Boolean = false,
    val offline: Boolean = false, // no Wi-Fi or Ethernet to find a TV on
    val openingTorrents: Int = 0,
    val preparing: Boolean = false,
    val casting: Boolean = false,
    val playing: QueueItem? = null, // what the TV shows, which can differ from the selected item
    val paused: Boolean = false,
    val position: Double = 0.0,
    val tvVolume: Int? = null, // 0 to 100, null when the TV doesn't offer it
    val torrent: TorrentStatus? = null, // of the selected item
    val error: String? = null,
) {
    val duration get() = media?.duration ?: 0.0
    val canCast get() = media != null && television != null && !preparing
    val hasNewOptions get() = casting && castOptions != options
    val next get() = queue.getOrNull(queue.indexOf(selected) + 1).takeIf { selected in queue }
}

/** What the screen can ask for. The screen knows nothing about ffmpeg, DLNA or torrents. */
interface CasterActions {
    val state: StateFlow<CasterState>

    fun addVideos(uris: List<String>)
    fun addTorrentFile(uri: String)
    fun addLink(text: String) // magnet link or web address of a .torrent file
    fun cancelTorrents()
    fun remove(item: QueueItem)
    fun select(item: QueueItem)
    fun play(item: QueueItem)

    fun setOptions(options: CastOptions)
    fun useSubtitleFile(uri: String)
    fun search()
    fun choose(television: Television)

    fun cast() // starts at the timeline's position, also applies changed options
    fun playPause()
    fun seek(seconds: Double)
    fun stop()
    fun setTvVolume(percent: Int)
    fun dismissError()

    /** PNG or JPEG still near [seconds], or null. Always null for torrents, since fetching one would download extra parts. */
    suspend fun frame(seconds: Double): ByteArray?
}
