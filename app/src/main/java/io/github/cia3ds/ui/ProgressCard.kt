package io.github.cia3ds.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.cia3ds.jni.DecryptResult

@Composable
fun ProgressCard(
    percent: Int,
    statusMessage: String,
    isRunning: Boolean,
    lastResult: DecryptResult?,
    modifier: Modifier = Modifier,
    idleText: String = "Ready",
) {
    val targetFraction = (percent.coerceIn(0, 100)) / 100f
    val animated by animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = tween(durationMillis = 300),
        label = "decryptProgress",
    )

    // One rounded pill that is always on screen: it fills left to
    // right with the job and its single line of text says where things
    // stand -- idleText while idle ("Pick a file to start" or "Ready"), "42% · <step>" while running, the
    // outcome when the job ends (then the pill is full in that
    // outcome's colour).
    val scheme = MaterialTheme.colorScheme
    val (fillColor, fill, label) = when {
        lastResult is DecryptResult.Success -> Triple(scheme.primary, 1f, "Done")
        lastResult is DecryptResult.AlreadyDecrypted -> Triple(scheme.tertiary, 1f, "Already decrypted")
        lastResult is DecryptResult.Failure -> Triple(
            scheme.error,
            1f,
            if (statusMessage.isNotEmpty()) "Failed · $statusMessage" else "Failed",
        )
        isRunning -> Triple(
            scheme.primary,
            animated,
            if (statusMessage.isNotEmpty()) "$percent% · $statusMessage" else "$percent%",
        )
        else -> Triple(scheme.primary, 0f, idleText)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(scheme.surfaceVariant),
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(fill)
                .background(fillColor.copy(alpha = 0.35f)),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 16.dp),
        )
    }
}
