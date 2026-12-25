/*
 * Part of iTune, licensed under GPL-3.0. See the project LICENSE file.
 */
package com.darkxvenom.itune.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.toArgb
import com.darkxvenom.itune.ui.timetravel.rememberArtworkColors
import androidx.compose.foundation.background
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape

/** Soft top sheen, layered over a glass or frosted surface. */
fun Modifier.glassRim(shape: Shape): Modifier = this
    .background(
        Brush.verticalGradient(0f to Color.White.copy(alpha = 0.12f), 0.55f to Color.Transparent),
        shape,
    )

/** The most colourful shade of the current artwork, cross-faded between songs. */
@Composable
fun rememberSongTint(artworkUrl: String?): Color {
    val colors = rememberArtworkColors(artworkUrl).colors
    val target = if (artworkUrl.isNullOrBlank()) Color.Transparent else {
        colors.maxByOrNull {
            val hsv = FloatArray(3)
            android.graphics.Color.colorToHSV(it.toArgb(), hsv)
            hsv[1] * hsv[2]
        } ?: Color.Transparent
    }
    val tint by animateColorAsState(target, tween(600), label = "songTint")
    return tint
}

/** Song-coloured wash plus the glass sheen. */
fun Modifier.songGlass(tint: Color, shape: Shape): Modifier {
    if (tint.alpha == 0f) return glassRim(shape)
    return background(
        Brush.horizontalGradient(
            listOf(tint.copy(alpha = 0.48f), tint.copy(alpha = 0.18f), tint.copy(alpha = 0.34f)),
        ),
        shape,
    ).glassRim(shape)
}
