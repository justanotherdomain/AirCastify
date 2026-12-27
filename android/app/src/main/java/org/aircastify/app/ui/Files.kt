package org.aircastify.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.aircastify.app.CasterActions

/** Adds files that were picked, opened or shared. Torrent files are told apart by type or name. */
suspend fun CasterActions.open(context: Context, uris: List<Uri>) {
    val (torrents, videos) = withContext(Dispatchers.IO) {
        uris.forEach { uri ->
            // Without this, a queued video can't be read once the app has been closed. Shared files don't offer it.
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        uris.partition { isTorrent(context, it) }
    }
    if (videos.isNotEmpty()) addVideos(videos.map(Uri::toString))
    torrents.forEach { addTorrentFile(it.toString()) }
}

private fun isTorrent(context: Context, uri: Uri): Boolean = runCatching {
    context.contentResolver.getType(uri) == "application/x-bittorrent" ||
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { it.moveToFirst() && it.getString(0).orEmpty().endsWith(".torrent", ignoreCase = true) } == true
}.getOrDefault(false)
