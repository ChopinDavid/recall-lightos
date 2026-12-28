package com.dvdutch.recall.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import com.thelightphone.sdk.ui.LightScrollBarPosition
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.scrollBarGutterUnits

/**
 * How far to move a scroll view's content right, in grid units, while it has no scroll bar.
 *
 * A scroll view keeps its bar's gutter free at the end whether or not there is a bar, so content
 * inset by [start] and [end] has `end + gutter` beside it there: too much, when the gutter is
 * empty. Half the difference makes both sides equal. The content only moves; its width stays the
 * same, because a width that came and went with the bar is what once made an occlusion card
 * flicker forever (see `ScrollBarGutterTest`).
 */
fun centringShiftUnits(start: Float, end: Float): Float =
    (end + scrollBarGutterUnits(LightScrollBarPosition.Outside) - start) / 2f

/**
 * Side padding for a scroll view ([CardScrollView] or the SDK's `LightScrollView`, with this
 * same [scrollState]), in grid units, that centres the content while it all fits on the screen.
 * Once it overflows and gets a scroll bar, the content sits left of the bar's gutter.
 *
 * Whether it overflows is read when the content is placed, which is after it was measured, so
 * a new card is in its place from its first frame.
 */
@Composable
fun Modifier.scrollInsets(scrollState: ScrollState, start: Float, end: Float): Modifier {
    val shift = centringShiftUnits(start, end).gridUnitsAsDp()
    return padding(start = start.gridUnitsAsDp(), end = end.gridUnitsAsDp())
        .layout { measurable, constraints ->
            val content = measurable.measure(constraints)
            layout(content.width, content.height) {
                content.placeRelative(x = if (scrollState.maxValue > 0) 0 else shift.roundToPx(), y = 0)
            }
        }
}
