@file:OptIn(ExperimentalSharedTransitionApi::class)

package dev.tuckcue.app.ui

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier

/**
 * Durations for the few authored transitions. Compose scales every animation by the system's animator
 * setting, so "remove animations" is honoured without a check at each call.
 */
object Motion {
    const val SHORT = 150
    const val MEDIUM = 250
}

/** The scopes a shared element needs. Both are absent in the share sheet and in dialogs. */
val LocalSharedScope = compositionLocalOf<SharedTransitionScope?> { null }
val LocalScreenScope = compositionLocalOf<AnimatedVisibilityScope?> { null }

/** Lets an item's picture travel from its row to its own screen. */
@Composable
fun Modifier.sharedPicture(itemId: Long): Modifier {
    val shared = LocalSharedScope.current ?: return this
    val screen = LocalScreenScope.current ?: return this
    return with(shared) { sharedBounds(rememberSharedContentState("picture-$itemId"), screen) }
}

/** Fade through between the main destinations, a shared horizontal axis between a screen and its child. */
fun screenTransition(tabs: Boolean, back: Boolean): ContentTransform = when {
    tabs -> fadeIn(tween(Motion.MEDIUM, delayMillis = Motion.SHORT / 2)) togetherWith fadeOut(tween(Motion.SHORT / 2))
    back -> ContentTransform(
        targetContentEnter = slideInHorizontally(tween(Motion.MEDIUM)) { -it / 8 },
        initialContentExit = slideOutHorizontally(tween(Motion.MEDIUM)) { it } + fadeOut(tween(Motion.MEDIUM)),
        // The screen being left stays on top while it slides away.
        targetContentZIndex = -1f,
    )
    else -> (slideInHorizontally(tween(Motion.MEDIUM)) { it / 8 } + fadeIn(tween(Motion.MEDIUM))) togetherWith
        fadeOut(tween(Motion.MEDIUM))
}
