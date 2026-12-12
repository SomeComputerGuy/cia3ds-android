package io.github.cia3ds.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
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
//
// listState and previousSize are held by the caller (DecryptUiState),
// not remembered here: this panel leaves composition on every trip
// to Settings/About and on every side-by-side/stacked layout switch,
// and a composition-local holder would reset the reading position
// (and, via a zeroed previousSize, jump to the bottom) on each
// return. Held above the screen switch, the same list state and
// last-seen size survive both, so a mid-log reader stays mid-log.
@Composable
fun LogPanel(
    lines: List<String>,
    listState: LazyListState,
    previousSize: MutableState<Int>,
    modifier: Modifier = Modifier,
) {
    var sizeBefore by previousSize
    // Whether this composition has already judged its first size:
    // the first pass after a return/recreation restores the held
    // position instantly instead of animating a replay to the
    // bottom.
    var restored by remember { mutableStateOf(false) }

    // Pin to the bottom only when the reader already is there:
    // judged against the size before this append (the new last
    // line sits below the viewport, so a reader at the bottom
    // still shows the old last line), a reader scrolled up to
    // read earlier output keeps their place. A first display and
    // a replaced (shorter) log go to the bottom as before.
    LaunchedEffect(lines.size) {
        if (lines.isEmpty()) {
            sizeBefore = 0
            restored = true
            return@LaunchedEffect
        }
        // Restored pass with nothing appended while away: the held
        // list state already sits at the reading position (index
        // and within-item offset), so there is nothing to do --
        // scrolling to the first visible index would drop the
        // held offset and jump a mid-line reader to the item top.
        val isRestorePass = !restored
        restored = true
        if (isRestorePass && sizeBefore == lines.size) {
            return@LaunchedEffect
        }
        val wasAtBottom = lines.size < sizeBefore ||
            sizeBefore == 0 ||
            listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
                ?.let { it >= sizeBefore - 1 } ?: true
        sizeBefore = lines.size
        if (wasAtBottom) {
            // A restore that must land at the bottom after lines
            // grew while away goes there instantly; only an append
            // while on screen animates.
            if (isRestorePass) {
                listState.scrollToItem(lines.size - 1)
            } else {
                listState.animateScrollToItem(lines.size - 1)
            }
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
