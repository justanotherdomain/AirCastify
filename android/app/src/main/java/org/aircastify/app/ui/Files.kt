package org.aircastify.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.aircastify.app.CasterActions

/** Torrents that came from other apps. They wait here for a yes, also while the screen turns or Android ends the app. */
class Offers(private val saved: SavedStateHandle) : ViewModel() {
    val torrents = saved.getStateFlow("torrents", emptyList<String>())

    fun add(address: String) { saved["torrents"] = ArrayList((torrents.value + address).distinct()) }
    fun answered(address: String) { saved["torrents"] = ArrayList(torrents.value - address) }

    /** Videos go straight to the queue. */
    fun open(caster: CasterActions, context: Context, uris: List<Uri>) {
        val app = context.applicationContext
        viewModelScope.launch { caster.open(app, uris, ::add) }
    }
}

/** Adds files that were picked, opened or shared. Torrent files are told apart by type or name. */
suspend fun CasterActions.open(context: Context, uris: List<Uri>, onTorrent: (String) -> Unit = ::addTorrentFile) {
    val (torrents, videos) = withContext(Dispatchers.IO) {
        uris.forEach { uri ->
            // Without this, a queued video can't be read once the app has been closed. Shared files don't offer it.
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        uris.partition { isTorrent(context, it) }
    }
    if (videos.isNotEmpty()) addVideos(videos.map(Uri::toString))
    torrents.forEach { onTorrent(it.toString()) }
}

private fun isTorrent(context: Context, uri: Uri): Boolean =
    runCatching { context.contentResolver.getType(uri) }.getOrNull() == "application/x-bittorrent" ||
        fileName(context, uri).orEmpty().endsWith(".torrent", ignoreCase = true)

fun fileName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
}.getOrNull()
