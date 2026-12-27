package org.aircastify.app.ui

import org.aircastify.app.CastOptions
import org.aircastify.app.CasterState
import org.aircastify.app.SubtitleChoice
import org.aircastify.app.Track
import java.util.Locale

/** The TV can still be playing one video while another is selected. */
val CasterState.isOnTv get() = casting && (playing == null || playing == selected)

/** Shows hours only when the whole video has them. */
fun clock(seconds: Double, whole: Double = seconds): String {
    val time = seconds.coerceAtLeast(0.0).toInt()
    return if (whole >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", time / 3600, time / 60 % 60, time % 60)
    else String.format(Locale.ROOT, "%d:%02d", time / 60, time % 60)
}

/** A time as TalkBack should say it. */
fun spoken(seconds: Double, precise: Boolean = true): String {
    val time = seconds.coerceAtLeast(0.0).toInt()
    val parts = listOf(time / 3600 to "hour", time / 60 % 60 to "minute", (if (precise) time % 60 else 0) to "second")
    return parts.filter { it.first > 0 }.joinToString(" ") { (n, unit) -> if (n == 1) "1 $unit" else "$n ${unit}s" }
        .ifEmpty { if (precise) "0 seconds" else "0 minutes" }
}

fun CasterState.status(): String {
    val item = selected ?: return tvStatus()
    val now = when {
        isOnTv -> if (paused) "Paused" else "Playing on ${television?.name ?: "TV"}"
        media == null -> "Reading tracks…"
        else -> "Ready"
    }
    val download = torrent?.takeIf { item.isTorrent && it.size > 0 } ?: return now
    return "$now · ${100 * download.done / download.size}% downloaded · ${if (download.peers == 1) "1 peer" else "${download.peers} peers"}"
}

fun CasterState.tvStatus() = when {
    television != null -> "Ready to play on ${television.name}"
    searching -> "Looking for your TV…"
    else -> "No TV found"
}

private fun Track.short() = if (language.isEmpty()) label else Track.languageName(language)

fun CastOptions.summary(): String {
    val subtitles = when (val choice = subtitles) {
        SubtitleChoice.None -> "No subtitles"
        is SubtitleChoice.Embedded -> "${choice.track.short()} subtitles"
        is SubtitleChoice.File -> choice.name
    }
    return "${audio?.short() ?: "No audio"} · $subtitles"
}

/** In the phone's own way of writing numbers. */
fun delay(seconds: Double): String = String.format(Locale.getDefault(), "%.1f s", seconds)
