package org.aircastify.app.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/**
 * A slider from 0 to 1. Not Material's, which in version 1.5.0 can freeze TalkBack while a video moves it along.
 * [onDrag] gets the spot under the finger, or null when the drag ends. [onDone] gets the chosen spot.
 */
@Composable
fun SeekBar(
    value: Float, label: String, spoken: String, onDone: (Float) -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true, onDrag: (Float?) -> Unit = {},
) {
    var dragging by remember { mutableStateOf(false) }
    var spot by remember { mutableFloatStateOf(0f) }
    val done by rememberUpdatedState(onDone)
    val drag by rememberUpdatedState(onDrag)
    val thumb by animateDpAsState(if (dragging) 13.dp else 8.dp, label = "thumb")
    val shown = if (dragging) spot else value.coerceIn(0f, 1f)

    Canvas(
        modifier
            .fillMaxWidth()
            .height(48.dp)
            .systemGestureExclusion() // so a drag from the screen's edge isn't taken for "back"
            .semantics {
                contentDescription = label
                stateDescription = spoken
                progressBarRangeInfo = ProgressBarRangeInfo(shown, 0f..1f)
                if (enabled) setProgress { done(it.coerceIn(0f, 1f)); true } else disabled()
            }
            .then(if (!enabled) Modifier else Modifier
                .pointerInput(Unit) { detectTapGestures { done((it.x / size.width).coerceIn(0f, 1f)) } }
                .pointerInput(Unit) {
                    fun stop() { dragging = false; drag(null) }
                    detectHorizontalDragGestures(
                        onDragStart = { spot = (it.x / size.width).coerceIn(0f, 1f); dragging = true; drag(spot) },
                        onDragEnd = { done(spot); stop() },
                        onDragCancel = ::stop,
                    ) { change, _ ->
                        change.consume()
                        spot = (change.position.x / size.width).coerceIn(0f, 1f)
                        drag(spot)
                    }
                }),
    ) {
        val color = if (enabled) Brand.Teal else Brand.Quiet.copy(alpha = .35f)
        val x = size.width * shown
        fun line(end: Float, color: Color) = drawLine(color, Offset(0f, center.y), Offset(end, center.y), 6.dp.toPx(), StrokeCap.Round)
        line(size.width, Brand.High)
        if (x > 0) line(x, color)
        if (enabled) drawCircle(Brand.Text, thumb.toPx(), Offset(x, center.y))
    }
}
