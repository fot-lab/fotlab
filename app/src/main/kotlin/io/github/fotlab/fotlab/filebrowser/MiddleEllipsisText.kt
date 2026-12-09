package io.github.fotlab.fotlab.filebrowser

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints

/**
 * Single-line text that truncates the **middle** (`head…tail`) so both the start of the name and its
 * trailing suffix (the file extension) stay visible. The standard `TextOverflow.Ellipsis` keeps only
 * the head, which would hide the extension — for file names that is the one part worth keeping.
 *
 * The string is recomputed against the real available width on every layout, so it grows back to the
 * full name when the container widens.
 *
 * Shared by the listing pane and the recycle-bin list: a file name has to read the same way in both,
 * and one implementation means the truncation rule cannot drift between them.
 */
@Composable
fun MiddleEllipsisText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    style: TextStyle = LocalTextStyle.current,
    ellipsis: String = "…",
) {
    val resolvedStyle = LocalTextStyle.current.merge(style)
    val textMeasurer = rememberTextMeasurer()
    var displayText by remember(text) { mutableStateOf(text) }

    val measure: (String) -> Int = { str ->
        textMeasurer.measure(
            text = str,
            style = resolvedStyle,
            constraints = Constraints(maxWidth = Int.MAX_VALUE),
        ).size.width
    }

    Text(
        text = displayText,
        modifier = modifier,
        color = color,
        style = resolvedStyle,
        softWrap = false,
        overflow = TextOverflow.Visible,
        maxLines = 1,
        onTextLayout = { layoutResult ->
            val maxWidthPx = layoutResult.layoutInput.constraints.maxWidth
            if (maxWidthPx == Constraints.Infinity) return@Text

            if (!layoutResult.didOverflowWidth) {
                // Fits now; prefer the full name when it would also fit after a resize.
                if (displayText != text && measure(text) <= maxWidthPx) displayText = text
                return@Text
            }
            val fitted = middleTruncated(text, maxWidthPx, ellipsis, measure)
            if (fitted != displayText) displayText = fitted
        },
    )
}

/** Middle-truncate [text] to [maxWidthPx], keeping the extension (or a short tail) whole. */
private fun middleTruncated(
    text: String,
    maxWidthPx: Int,
    ellipsis: String,
    measure: (String) -> Int,
): String {
    if (measure(text) <= maxWidthPx) return text
    val ellipsisWidth = measure(ellipsis)
    val (head, tail) = splitFileTail(text)
    val tailWidth = measure(tail)
    val availableForHead = (maxWidthPx - ellipsisWidth - tailWidth).coerceAtLeast(0)

    var lo = 0
    var hi = head.length
    while (lo < hi) {
        val mid = (lo + hi + 1) / 2
        if (measure(head.take(mid)) <= availableForHead) lo = mid else hi = mid - 1
    }
    return if (lo == 0) {
        val fallback = ellipsis + tail
        if (measure(fallback) <= maxWidthPx) fallback else ellipsis
    } else {
        head.take(lo) + ellipsis + tail
    }
}

/** Split [text] into (head, tail): the extension when there is one, otherwise a short tail. */
private fun splitFileTail(text: String): Pair<String, String> {
    val dot = text.lastIndexOf('.')
    return if (dot in 1 until text.length - 1) {
        text.substring(0, dot) to text.substring(dot)
    } else {
        val tailLen = minOf(4, text.length)
        text.dropLast(tailLen) to text.takeLast(tailLen)
    }
}