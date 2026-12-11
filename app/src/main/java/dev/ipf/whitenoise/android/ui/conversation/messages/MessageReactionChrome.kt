@file:Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.ReactionTally
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.FollowedPersonAvatarFrame
import dev.ipf.whitenoise.android.ui.common.rememberDurableAvatar
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.reactions.ReactionPillRow
import kotlin.math.roundToInt

internal val MessageBubbleBottomAlignmentLine = HorizontalAlignmentLine { old, new -> minOf(old, new) }

/** Resolves sender avatar sources while suppressing remote fetches on pending invites and blocked senders. */
@Composable
@Suppress("LongParameterList")
internal fun RowScope.ConversationMessageSenderAvatarSlot(
    showSenderAvatar: Boolean,
    sender: String,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    enabled: Boolean,
    alignToBubbleBottom: Boolean,
    rowOwnsSemantics: Boolean,
    onClick: () -> Unit,
) {
    val allowRemoteFetch = !controller.automaticMediaBlockedFor(sender)
    MessageSenderAvatarSlot(
        showSenderAvatar = showSenderAvatar,
        title = appState.displayName(sender),
        seed = sender,
        pictureUrl = appState.contactAvatarSource(sender),
        picture =
            if (showSenderAvatar) {
                rememberDurableAvatar(
                    appState,
                    controller.window.frame
                        ?.identities
                        ?.get(sender)
                        ?.avatarAsset,
                    domain =
                        dev.ipf.whitenoise.android.media.MediaTrustDomain
                            .publicProfiles(controller.boundAccountRef),
                    acquireMissing = allowRemoteFetch,
                )
            } else {
                null
            },
        enabled = enabled,
        alignToBubbleBottom = alignToBubbleBottom,
        rowOwnsSemantics = rowOwnsSemantics,
        allowRemoteFetch = allowRemoteFetch,
        onClick = onClick,
    )
}

/** Sender avatar slot beside incoming bubbles, shown at the end of a sender run. */
@Composable
@Suppress("LongParameterList")
internal fun RowScope.MessageSenderAvatarSlot(
    showSenderAvatar: Boolean,
    title: String,
    seed: String,
    pictureUrl: String?,
    enabled: Boolean,
    alignToBubbleBottom: Boolean,
    onClick: () -> Unit,
    // Decoded bytes MarmotKit stores for the sender (0.10.1); when present the URL is not fetched.
    picture: ImageBitmap? = null,
    // The merged message row offers Open profile instead of a separate avatar stop (#3603).
    rowOwnsSemantics: Boolean = false,
    allowRemoteFetch: Boolean = true,
) {
    val avatarAlignment =
        if (alignToBubbleBottom) {
            Modifier.alignBy { it.measuredHeight }
        } else {
            Modifier.align(Alignment.Bottom)
        }
    Box(
        modifier =
            Modifier
                .size(30.dp)
                .then(avatarAlignment),
    ) {
        if (showSenderAvatar) {
            // [seed] is the sender's key; the clip shapes the profile ripple, so the followed badge sits outside it.
            FollowedPersonAvatarFrame(seed, 30.dp) {
                Box(
                    modifier =
                        Modifier
                            .clip(CircleShape)
                            .messageRowChrome(rowOwnsSemantics)
                            .clickable(enabled = enabled, onClick = onClick),
                ) {
                    Avatar(
                        title = title,
                        seed = seed,
                        size = 30.dp,
                        pictureUrl =
                            pictureUrl.takeIf {
                                picture == null ||
                                    dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
                                        .isPrivate(it)
                            },
                        picture = picture,
                        pictureDomain = AvatarImageLoader.publicProfiles(),
                        allowRemoteFetch = allowRemoteFetch,
                    )
                }
            }
        }
    }
    Spacer(Modifier.width(6.dp))
}

/** Reaction summary chips under a bubble. */
@Composable
// Keep the coordinated host enter/exit and local-flight guards in one layout owner.
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
internal fun ColumnScope.MessageReactionSummary(
    tallies: List<ReactionTally>,
    mine: Boolean,
    visibilityState: MutableTransitionState<Boolean>? = null,
    enabled: Boolean = true,
    onClick: (String?) -> Unit,
    localMotion: dev.ipf.whitenoise.android.ui.conversation.reactions.LocalReactionMotion? = null,
    // In a merged message row the pills read as one summary and View reactions is a row action (#3603).
    rowOwnsSemantics: Boolean = false,
) {
    val reactionChipPadding = reactionChipPadding(mine)
    val targetVisible = tallies.isNotEmpty()
    val defaultVisibilityState = remember { MutableTransitionState(targetVisible) }
    val resolvedVisibilityState = visibilityState ?: defaultVisibilityState
    resolvedVisibilityState.targetState = targetVisible
    var lastTallies by remember { mutableStateOf(tallies) }
    if (targetVisible) {
        SideEffect { lastTallies = tallies }
    }
    val displayTallies = if (targetVisible) tallies else lastTallies
    if (!targetVisible && resolvedVisibilityState.isIdle && localMotion?.effect?.origin == null) {
        // Most bubbles have no reactions: the settled hidden host skips the transition; a first reaction starts it.
        Box(reactionHostModifier(mine, reactionChipPadding, Modifier) { 0f }.messageRowChrome(rowOwnsSemantics))
        return
    }
    val motion = rememberReactionHostMotion(resolvedVisibilityState)
    val hostAnimating = motion.animating
    val flying = localMotion?.effect?.origin != null
    val hostGraphicsModifier =
        if (hostAnimating) reactionHostGraphics(flying, { motion.alpha.value }, { motion.scale.value }) else Modifier
    val hostClipModifier = reactionHostClipModifier(hostAnimating, flying)
    Box(
        modifier =
            reactionHostModifier(
                mine = mine,
                padding = reactionChipPadding,
                clipModifier = hostClipModifier,
                sizeFraction = { motion.sizeFraction.value },
            ).messageRowChrome(
                rowOwnsSemantics,
                description =
                    if (rowOwnsSemantics && targetVisible) messageReactionSummaryDescription(displayTallies) else null,
            ),
    ) {
        if (targetVisible || motion.visible) {
            ReactionPillRow(
                tallies = displayTallies,
                enabled = enabled,
                onOpenDetails = onClick,
                modifier = hostGraphicsModifier,
                localMotion = localMotion,
                allowHostClipping = hostAnimating,
            )
        }
    }
}

private class ReactionHostMotion(
    val alpha: State<Float>,
    val scale: State<Float>,
    val sizeFraction: State<Float>,
    val animating: Boolean,
    val visible: Boolean,
)

@Composable
private fun rememberReactionHostMotion(visibilityState: MutableTransitionState<Boolean>): ReactionHostMotion {
    val motionEnabled = rememberSystemAnimationsEnabled()
    val transition = rememberTransition(visibilityState, label = "messageReactionHost")
    val alpha =
        transition.animateFloat(
            transitionSpec = {
                if (motionEnabled) tween(durationMillis = REACTION_HOST_FADE_DURATION_MILLIS) else snap()
            },
            label = "messageReactionHostAlpha",
        ) { if (it) 1f else 0f }
    val scale =
        transition.animateFloat(
            transitionSpec = {
                if (motionEnabled) tween(durationMillis = REACTION_HOST_SCALE_DURATION_MILLIS) else snap()
            },
            label = "messageReactionHostScale",
        ) { if (it) 1f else 0.92f }
    val sizeFraction =
        transition.animateFloat(
            transitionSpec = {
                if (motionEnabled) tween(durationMillis = REACTION_HOST_SIZE_DURATION_MILLIS) else snap()
            },
            label = "messageReactionHostSize",
        ) { if (it) 1f else 0f }
    return ReactionHostMotion(
        alpha = alpha,
        scale = scale,
        sizeFraction = sizeFraction,
        animating = transition.currentState != transition.targetState || transition.isRunning,
        visible = transition.currentState || transition.isRunning,
    )
}

/** Preserves the 8.5dp upward bubble overlap while clipping the expanding/collapsing reaction host. */
private fun reactionHostClipModifier(
    hostAnimating: Boolean,
    flying: Boolean,
): Modifier =
    if (hostAnimating && !flying) {
        Modifier.drawWithContent {
            clipRect(top = -REACTION_ROW_OVERLAP.toPx()) {
                this@drawWithContent.drawContent()
            }
        }
    } else {
        Modifier
    }

/** Fades and scales the pills while the host animates, reading both values at draw time. */
private fun reactionHostGraphics(
    flying: Boolean,
    alpha: () -> Float,
    scale: () -> Float,
): Modifier =
    Modifier.graphicsLayer {
        this.alpha = alpha()
        // A flying emoji targets measured text; scaling its ancestor would move that
        // endpoint while the separate draw layer travels toward it.
        scaleX = if (flying) 1f else scale()
        scaleY = if (flying) 1f else scale()
    }

/** Edge inset of the reaction row for the bubble direction. */
private fun reactionChipPadding(mine: Boolean): PaddingValues =
    if (mine) {
        PaddingValues(start = REACTION_ROW_EDGE_INSET)
    } else {
        PaddingValues(end = REACTION_ROW_EDGE_INSET)
    }

// Keep the chip tucked onto the bubble's lower outer edge while its
// reported height expands or contracts with the visibility transition.

/** Modifier hosting the reaction row under the bubble. */
private fun ColumnScope.reactionHostModifier(
    mine: Boolean,
    padding: PaddingValues,
    clipModifier: Modifier,
    sizeFraction: () -> Float,
): Modifier =
    Modifier
        .align(if (mine) Alignment.Start else Alignment.End)
        .padding(padding)
        .then(clipModifier)
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            val overlap = REACTION_ROW_OVERLAP.roundToPx()
            // Report the pills' visible protrusion, not the touch row's. The 48 dp row centres 23 dp
            // pills, so its lower half is empty slop; reporting it pushed the next row — and, for the
            // last message, the composer — away from the reacted bubble by more than the chips show.
            val visibleHeight = placeable.height - REACTION_ROW_TRAILING_SLOP.roundToPx()
            val expandedHeight = (visibleHeight - overlap).coerceAtLeast(0)
            val height = (expandedHeight * sizeFraction()).roundToInt()
            layout(
                width = placeable.width,
                height = height,
                alignmentLines = mapOf(MessageBubbleBottomAlignmentLine to 0),
            ) {
                placeable.place(0, -overlap)
            }
        }

private const val REACTION_HOST_FADE_DURATION_MILLIS = 150

// The prototype's metadata row: 12dp in from the bubble edge, and its 48dp touch row pulled up so the 23dp pills
// overlap the bubble's bottom edge by 9dp ((48 - 23) / 2 + 9).
private val REACTION_ROW_EDGE_INSET = 12.dp
private val REACTION_ROW_OVERLAP = 21.dp

// The 48dp touch row is centred on 23dp pills, so (48 - 23) / 2 of it is empty below them.
private val REACTION_PILL_HEIGHT = 23.dp
private val REACTION_TOUCH_ROW_HEIGHT = 48.dp
private val REACTION_ROW_TRAILING_SLOP = (REACTION_TOUCH_ROW_HEIGHT - REACTION_PILL_HEIGHT) / 2
private const val REACTION_HOST_SCALE_DURATION_MILLIS = 200
private const val REACTION_HOST_SIZE_DURATION_MILLIS = 200
