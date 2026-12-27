package org.aircastify.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.aircastify.app.cast.Television
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.sin

/** The real screen with a pretend engine. */
class DemoActivity : MainActivity() {
    override val caster: CasterActions get() = demo

    companion object { var demo: CasterActions = DemoCaster(Demo.ready) }
}

object Demo {
    val livingRoom = Television("1", "Living Room", "", null)
    val bedroom = Television("2", "Samsung 7 Series (55)", "", null)
    val sail = QueueItem("demo:1", "Evening Sail")
    val harbour = QueueItem("demo:2", "Harbour.at.Dawn.S01E02.The.Long.Way.Round.the.Island.2160p.WEB-DL.x265-GRP")
    val storm = QueueItem("demo:3", "Before the Storm", isTorrent = true)
    val english = Track(1, "audio", "ac3", "en", "Surround")
    val media = MediaInfo(2520.0, listOf(
        english, Track(2, "audio", "aac", "fr", ""), Track(3, "audio", "eac3", "de", "Audio description for blind viewers"),
        Track(4, "subtitle", "subrip", "en", ""), Track(5, "subtitle", "subrip", "nl", ""),
    ))
    val empty = CasterState(televisions = listOf(livingRoom), television = livingRoom)
    val ready = CasterState(
        listOf(sail, harbour, storm), sail, media, CastOptions(english, subtitles = SubtitleChoice.Embedded(media.subtitles[0])),
        televisions = listOf(livingRoom, bedroom), television = livingRoom,
    )
    val casting = ready.copy(castOptions = ready.options, casting = true, position = 873.0, tvVolume = 24)
}

/** Finds the [nearby] TVs after a moment. With none, tests keep the state they set. */
class DemoCaster(start: CasterState, private val nearby: List<Television> = Demo.ready.televisions) : CasterActions {
    override val state = MutableStateFlow(start)
    val calls = mutableListOf<String>()
    private val scope = MainScope()
    private var show: Job? = null

    private fun change(call: String, new: CasterState.() -> CasterState) { calls += call; state.update(new) }

    override fun addVideos(uris: List<String>) = change("addVideos") {
        val new = uris.map { QueueItem(it, it.substringAfterLast('/')) } - queue.toSet()
        copy(queue = queue + new, selected = selected ?: new.firstOrNull(), media = media ?: Demo.media, options = if (media == null) Demo.ready.options else options)
    }
    override fun addTorrentFile(uri: String) = change("addTorrentFile") { copy(openingTorrents = openingTorrents + 1) }
    override fun addLink(text: String) = change("addLink $text") { copy(openingTorrents = openingTorrents + 1) }
    override fun cancelTorrents() = change("cancelTorrents") { copy(openingTorrents = 0) }
    override fun remove(item: QueueItem) = change("remove ${item.name}") { (queue - item).let { left -> copy(queue = left, selected = if (selected == item) left.firstOrNull() else selected) } }
    override fun select(item: QueueItem) = change("select ${item.name}") { copy(selected = item, position = 0.0) }
    override fun play(item: QueueItem) {
        if (item != state.value.selected) select(item)
        calls += "play ${item.name}"
        cast()
    }

    override fun setOptions(options: CastOptions) = change("setOptions") { copy(options = options) }
    override fun useSubtitleFile(uri: String) = change("useSubtitleFile") { copy(options = options.copy(subtitles = SubtitleChoice.File(uri, uri.substringAfterLast('/')))) }
    override fun search() {
        change("search") { copy(searching = searching || nearby.isNotEmpty()) }
        if (nearby.isEmpty()) return
        scope.launch {
            delay(3000)
            state.update { it.copy(searching = false, televisions = nearby, television = it.television ?: nearby[0]) }
        }
    }
    override fun choose(television: Television) = change("choose ${television.name}") { copy(television = television) }

    override fun cast() {
        change("cast") { copy(preparing = true, casting = false) }
        show?.cancel()
        show = scope.launch {
            delay(2000)
            state.update { it.copy(preparing = false, casting = true, paused = false, castOptions = it.options, tvVolume = 24) }
            while (true) {
                delay(1000)
                state.update { if (it.paused) it else it.copy(position = (it.position + 1).coerceAtMost(it.duration)) }
            }
        }
    }
    override fun playPause() = if (state.value.casting) change("playPause") { copy(paused = !paused) } else cast()
    override fun seek(seconds: Double) = change("seek ${seconds.toInt()}") { copy(position = seconds.coerceIn(0.0, duration)) }
    override fun stop() { show?.cancel(); change("stop") { copy(casting = false, preparing = false, paused = false, castOptions = null, tvVolume = null) } }
    override fun setTvVolume(percent: Int) = change("setTvVolume $percent") { copy(tvVolume = percent) }
    override fun dismissError() = change("dismissError") { copy(error = null) }
    override suspend fun frame(seconds: Double): ByteArray? =
        if (state.value.selected?.isTorrent == true) null else withContext(Dispatchers.Default) { sunset((seconds / 2520).toFloat()) }
}

/** The boat of the Mac app's screenshot. It sails on and the sun sets as [t] goes from 0 to 1. */
private fun sunset(t: Float): ByteArray {
    val (w, h) = 720f to 405f
    val bitmap = Bitmap.createBitmap(w.toInt(), h.toInt(), Bitmap.Config.ARGB_8888)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    fun Canvas.shape(color: Int, vararg points: Float) = drawPath(Path().apply {
        moveTo(points[0], points[1]); for (i in 2 until points.size step 2) lineTo(points[i], points[i + 1]); close()
    }, paint.apply { shader = null; this.color = color })
    with(Canvas(bitmap)) {
        val sea = h * .68f
        paint.shader = LinearGradient(0f, 0f, 0f, sea, intArrayOf(0xFF5B3A78.toInt(), 0xFFB4557F.toInt(), 0xFFF98C6A.toInt(), 0xFFFFC98A.toInt()), null, Shader.TileMode.CLAMP)
        drawRect(0f, 0f, w, sea, paint)
        val (sunX, sunY) = w * .65f to h * (.3f + .45f * t)
        paint.shader = RadialGradient(sunX, sunY, 210f, 0xB0FFF3C8.toInt(), 0x00FFF3C8, Shader.TileMode.CLAMP)
        drawRect(0f, 0f, w, sea, paint)
        paint.shader = null; paint.color = 0xFFFFF3D0.toInt()
        drawCircle(sunX, sunY, 32f, paint)
        for ((color, height, wave, shift) in listOf(listOf(0xFF80507F, 90, 150, 1), listOf(0xFF54406F, 62, 110, 4), listOf(0xFF2B2A4D, 34, 95, 2))) {
            paint.color = color.toInt()
            drawPath(Path().apply {
                moveTo(0f, sea)
                for (x in 0..w.toInt() step 6) lineTo(x.toFloat(), sea - height.toInt() * (.65f + .35f * sin(x / wave.toDouble() * PI / 1.6 + shift.toInt()).toFloat()))
                lineTo(w, sea); close()
            }, paint)
        }
        paint.shader = LinearGradient(0f, sea, 0f, h, 0xFFA5615F.toInt(), 0xFF1B1430.toInt(), Shader.TileMode.CLAMP)
        drawRect(0f, sea, w, h, paint)
        paint.shader = null; paint.color = 0x66FFD9A0; paint.strokeWidth = 3f
        for (i in 0..40) (sunX + 70 * sin(i * 2.4f)).let { x -> drawLine(x, sea + 6 + i * 2.8f, x + 14 + i % 5 * 5, sea + 6 + i * 2.8f, paint) }
        translate(w * (.08f + .7f * t), sea - 60)
        shape(0xFFFFD27A.toInt(), 44f, 8f, 44f, 82f, 14f, 78f)
        shape(0xFFF98A3C.toInt(), 49f, -4f, 96f, 78f, 49f, 82f)
        shape(0xFF101528.toInt(), 6f, 88f, 92f, 88f, 78f, 106f, 20f, 106f)
    }
    return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
}
