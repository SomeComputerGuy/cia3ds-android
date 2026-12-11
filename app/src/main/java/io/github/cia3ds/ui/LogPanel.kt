package io.github.cia3ds.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

// The log box itself, with no heading row above it: its top edge lines
// up with the controls card beside it. Save and Copy live in the top
// bar's log menu (MainActivity LogMenu).
@Composable
fun LogPanel(
    lines: List<String>,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    var previousSize by remember { mutableStateOf(0) }

    // Pin to the bottom only when the reader already is there:
    // judged against the size before this append (the new last
    // line sits below the viewport, so a reader at the bottom
    // still shows the old last line), a reader scrolled up to
    // read earlier output keeps their place. A first display and
    // a replaced (shorter) log go to the bottom as before.
    LaunchedEffect(lines.size) {
        if (lines.isEmpty()) {
            previousSize = 0
            return@LaunchedEffect
        }
        val wasAtBottom = lines.size < previousSize ||
            previousSize == 0 ||
            listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
                ?.let { it >= previousSize - 1 } ?: true
        previousSize = lines.size
        if (wasAtBottom) {
            listState.animateScrollToItem(lines.size - 1)
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        ) {
            itemsIndexed(lines) { _, line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = colorForLine(line),
                )
            }
        }
    }
}

@Composable
private fun colorForLine(line: String) = when {
    line.startsWith("ERR") -> MaterialTheme.colorScheme.error
    line.startsWith("WARN") -> MaterialTheme.colorScheme.tertiary
    line.startsWith("$") || line.startsWith("==") -> MaterialTheme.colorScheme.primary
    line.startsWith("[") -> MaterialTheme.colorScheme.secondary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
