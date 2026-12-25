/*
 * Part of iTune, licensed under GPL-3.0. See the project LICENSE file.
 */
package com.darkxvenom.itune.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/** Soft top sheen and a light-catching edge, layered over a glass or frosted surface. */
fun Modifier.glassRim(shape: Shape): Modifier = this
    .background(
        Brush.verticalGradient(0f to Color.White.copy(alpha = 0.12f), 0.55f to Color.Transparent),
        shape,
    )
    .border(
        1.dp,
        Brush.verticalGradient(
            0f to Color.White.copy(alpha = 0.38f),
            0.5f to Color.White.copy(alpha = 0.06f),
            1f to Color.White.copy(alpha = 0.18f),
        ),
        shape,
    )
