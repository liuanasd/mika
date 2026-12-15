package com.wangzan101.mika.capsule

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import com.wangzan101.mika.ui.components.LocalOverlayVote
import com.wangzan101.mika.ui.components.PacingWorkload
import com.wangzan101.mika.ui.components.WindowVote
import com.wangzan101.mika.ui.theme.MikaTheme

/** The island shares the underlying WindowManager vote, not a competing one
 * on its Compose child. Only a transition (not the open state) boosts. */
@Composable
internal fun Modifier.islandFrameRate(open: Boolean, ambient: Boolean, voice: Boolean): Modifier {
    val vote = LocalOverlayVote.current ?: return this
    val reduced = MikaTheme.reduceMotion
    val scroll = remember(vote) { IslandScroll(vote, open) }
    DisposableEffect(vote) {
        onDispose { vote.base(PacingWorkload.IDLE) }
    }
    SideEffect {
        vote.base(when {
            voice -> PacingWorkload.STREAMING
            ambient && !reduced -> PacingWorkload.AMBIENT
            else -> PacingWorkload.IDLE
        })
        if (open != scroll.open && !reduced) vote.interaction(ISLAND_INTERACTION_BOOST_MS)
        scroll.open = open
    }
    return nestedScroll(scroll)
}

internal const val ISLAND_INTERACTION_BOOST_MS = 500L

private class IslandScroll(private val vote: WindowVote, var open: Boolean) : NestedScrollConnection {
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (available != Offset.Zero) vote.interaction(ISLAND_INTERACTION_BOOST_MS)
        return Offset.Zero
    }
}
