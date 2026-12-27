package org.aircastify.app.ui

import android.graphics.BitmapFactory
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.aircastify.app.CasterState
import org.aircastify.app.R

/** Wide picture from the video with its title and status on top. While scrubbing, the picture and time under the finger. */
@Composable
fun Poster(state: CasterState, scrub: Double?, desk: Desk, insets: WindowInsets, modifier: Modifier = Modifier) {
    var image by remember(state.selected) { mutableStateOf<ImageBitmap?>(null) }
    // Openings are often black, so show a frame from further in until playback starts
    val moment = scrub ?: if (state.position > 0) state.position else state.duration * .1
    LaunchedEffect(state.selected, state.media, scrub != null, (moment / if (scrub == null) 20 else 10).toInt()) {
        if (state.media == null) return@LaunchedEffect
        val data = desk.caster.frame(moment) ?: return@LaunchedEffect
        withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(data, 0, data.size)?.asImageBitmap() }?.let { image = it }
    }

    Box(modifier.background(Brand.Sea)) {
        Crossfade(image, Modifier.fillMaxSize(), tween(150), label = "poster") { picture ->
            if (picture != null) Image(picture, null, Modifier.fillMaxSize().testTag("picture"), contentScale = ContentScale.Crop)
            else Box(Modifier.fillMaxSize().windowInsetsPadding(insets), Alignment.Center) {
                if (scrub == null) Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.size(190.dp).padding(bottom = 24.dp))
            }
        }
        // Fades into the screen below, so picture and controls read as one piece
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(.45f to Color.Transparent, .8f to Brand.Navy.copy(alpha = .7f), 1f to Brand.Navy)))

        if (scrub != null) {
            // The slider already says the time aloud
            Column(Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp).clearAndSetSemantics {}, horizontalAlignment = Alignment.CenterHorizontally) {
                Text(clock(scrub, state.duration), color = Brand.Text, style = MaterialTheme.typography.displayMedium)
                Text("Let go to jump here", color = Brand.Text, style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            Column(
                Modifier.align(Alignment.BottomStart).windowInsetsPadding(insets).fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp).semantics(mergeDescendants = true) {},
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(state.selected?.name.orEmpty(), color = Brand.Text, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(state.status(), color = if (state.isOnTv) Brand.Teal else Brand.Text, style = MaterialTheme.typography.bodyLarge)
            }
        }
        AboutButton(desk, Modifier.align(Alignment.TopEnd).windowInsetsPadding(insets))
    }
}

@Composable
fun AboutButton(desk: Desk, modifier: Modifier) = IconButton({ desk.open(Sheet.About) }, modifier.padding(6.dp).size(48.dp)) {
    Icon(Icons.Info, "About AirCastify", Modifier.background(Brand.Navy.copy(alpha = .45f), CircleShape).padding(6.dp), tint = Brand.Text)
}
