@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package com.arflix.tv.ui.screens.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.arflix.tv.R
import com.arflix.tv.domain.model.PreshowItemKind
import com.arflix.tv.ui.theme.ArflixTypography

/**
 * PreShow Experience overlay: an "N/M" chip identifying the current trailer/intro
 * plus per-item Skip and Skip All buttons (TV remote friendly, mirrors SkipIntroButton).
 */
@Composable
fun PreshowOverlay(
    itemKind: PreshowItemKind,
    itemIndex: Int,
    itemCount: Int,
    skipRevealed: Boolean,
    controlsVisible: Boolean,
    onSkip: () -> Unit,
    onSkipAll: () -> Unit,
    focusRequester: FocusRequester,
    modifier: Modifier = Modifier
) {
    var isFocused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(20.dp)
    val scale by animateFloatAsState(if (isFocused) 1.08f else 1f, label = "preshow_skip_scale")

    // Take focus when the button appears with controls hidden so Enter skips immediately.
    LaunchedEffect(skipRevealed) {
        if (skipRevealed && !controlsVisible) {
            kotlinx.coroutines.delay(160)
            runCatching { focusRequester.requestFocus() }
        }
    }

    AnimatedVisibility(
        visible = true,
        enter = fadeIn(tween(240)),
        exit = fadeOut(tween(160)),
        modifier = modifier
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .background(
                        color = Color.Black.copy(alpha = 0.55f),
                        shape = shape
                    )
                    .border(1.dp, Color.White.copy(alpha = 0.15f), shape)
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                Text(
                    text = when (itemKind) {
                        PreshowItemKind.INTRO -> stringResource(R.string.preshow_intro_label)
                        PreshowItemKind.TRAILER ->
                            stringResource(R.string.preshow_trailer_label, itemIndex + 1, itemCount)
                    },
                    style = ArflixTypography.body.copy(
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.85f)
                    )
                )
            }

            AnimatedVisibility(
                visible = skipRevealed,
                enter = fadeIn(tween(240)) + scaleIn(tween(240), initialScale = 0.88f),
                exit = fadeOut(tween(160)) + scaleOut(tween(160), targetScale = 0.92f)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SkipAllPreshowButton(
                        shape = shape,
                        onSkipAll = onSkipAll
                    )
                    Box(
                        modifier = Modifier
                            .padding(start = 10.dp)
                            .focusRequester(focusRequester)
                            .onFocusChanged { isFocused = it.isFocused }
                            .onKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown) {
                                    when (event.key) {
                                        Key.Enter, Key.DirectionCenter -> {
                                            onSkip()
                                            true
                                        }
                                        else -> false
                                    }
                                } else false
                            }
                            .focusable()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { onSkip() }
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                            }
                            .background(
                                if (isFocused) Color.White else Color.White.copy(alpha = 0.1f),
                                shape
                            )
                            .border(1.dp, Color.White.copy(alpha = 0.2f), shape)
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.preshow_skip),
                            style = ArflixTypography.body.copy(
                                fontSize = 14.sp,
                                fontWeight = if (isFocused) FontWeight.SemiBold else FontWeight.Normal
                            ),
                            color = if (isFocused) Color.Black else Color.White
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SkipAllPreshowButton(
    shape: RoundedCornerShape,
    onSkipAll: () -> Unit
) {
    var isFocused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (isFocused) 1.08f else 1f, label = "preshow_skip_all_scale")
    Box(
        modifier = Modifier
            .onFocusChanged { isFocused = it.isFocused }
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown) {
                    when (event.key) {
                        Key.Enter, Key.DirectionCenter -> {
                            onSkipAll()
                            true
                        }
                        else -> false
                    }
                } else false
            }
            .focusable()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { onSkipAll() }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .background(
                if (isFocused) Color.White.copy(alpha = 0.9f) else Color.Transparent,
                shape
            )
            .border(1.dp, Color.White.copy(alpha = 0.35f), shape)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = stringResource(R.string.preshow_skip_all),
            style = ArflixTypography.body.copy(
                fontSize = 13.sp,
                fontWeight = if (isFocused) FontWeight.SemiBold else FontWeight.Normal
            ),
            color = if (isFocused) Color.Black else Color.White.copy(alpha = 0.8f)
        )
    }
}
