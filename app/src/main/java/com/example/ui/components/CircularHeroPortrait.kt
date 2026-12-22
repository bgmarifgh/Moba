package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.ui.theme.CrimsonAccent
import com.example.ui.theme.GraphiteElevated
import com.example.ui.theme.HairlineBorderStrong

@Composable
fun CircularHeroPortrait(
    imageUrl: String?,
    heroName: String,
    size: Dp,
    modifier: Modifier = Modifier,
    borderWidth: Dp = 1.dp,
    borderColor: Color = HairlineBorderStrong,
    initialsStyle: TextStyle = if (size >= 72.dp) {
        MaterialTheme.typography.headlineSmall
    } else {
        MaterialTheme.typography.labelLarge
    }
) {
    val cleanUrl = imageUrl?.trim().takeIf { !it.isNullOrEmpty() }
    var imageFailed by remember(cleanUrl) { mutableStateOf(false) }

    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(GraphiteElevated)
            .border(borderWidth, borderColor, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        if (cleanUrl == null || imageFailed) {
            Text(
                text = heroName.trim().take(2).uppercase().ifBlank { "?" },
                style = initialsStyle,
                color = CrimsonAccent
            )
        } else {
            // Show initials underneath while Coil loads so there is never an empty flash.
            Text(
                text = heroName.trim().take(2).uppercase().ifBlank { "?" },
                style = initialsStyle,
                color = CrimsonAccent.copy(alpha = 0.55f)
            )
            AsyncImage(
                model = cleanUrl,
                contentDescription = "$heroName portrait",
                contentScale = ContentScale.Crop,
                alignment = Alignment.Center,
                onError = { imageFailed = true },
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
            )
        }
    }
}
