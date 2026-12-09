package sk.tvhclient.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints

/**
 * Text(text, style, color, maxLines = 1, overflow = TextOverflow.Ellipsis) whose layout comes from a
 * guide's shared text measurer (GuideRowKit) — for the selected block of a canvas row (ModernGridBlock).
 *
 * WHY: the selected block is composed anew on every D-pad step (a step to the side: a new block in the
 * same row; a step up or down: a block in the next row), and each of its Text composables made its own
 * text layout inside the frame of the step — two for the card alone. The very same texts (the same
 * string, style and width) were laid out a moment before by the row canvas, which drew that block
 * while it was not selected, and they are in the shared cache: here they are a lookup.
 *
 * The same layout as Text: laid out for the width it is given (the cache key is that width alone,
 * as the canvas asks for it — the height does not change a one-line layout), the node as large as the
 * text within its constraints, the text drawn at the node's origin; a text wider than its node is cut
 * by drawText itself, one taller than its node is cut to the node's height, as Text cuts what
 * overflows. The draw pass reads the layout of the last measure; a new text, style or colour makes a
 * new node (key), and a new width changes the node's size and with it the drawing.
 */
@Composable
internal fun GuideCachedLine(
    text: String,
    style: TextStyle,
    color: Color,
    measurer: TextMeasurer,
    modifier: Modifier = Modifier
) {
    key(text, style, color) {
        val holder = remember { arrayOfNulls<TextLayoutResult>(1) }
        Layout(
            modifier = modifier
                .semantics { this.text = AnnotatedString(text) }
                .drawBehind {
                    val t = holder[0] ?: return@drawBehind
                    if (size.height < t.size.height) {
                        clipRect(0f, 0f, size.width, size.height) { drawText(t, color = color) }
                    } else {
                        drawText(t, color = color)
                    }
                },
            measurePolicy = MeasurePolicy { _, constraints ->
                val t = measurer.measure(
                    text = text,
                    style = style,
                    overflow = TextOverflow.Ellipsis,
                    softWrap = true,
                    maxLines = 1,
                    constraints = Constraints(maxWidth = constraints.maxWidth)
                )
                holder[0] = t
                layout(
                    t.size.width.coerceIn(constraints.minWidth, constraints.maxWidth),
                    t.size.height.coerceIn(constraints.minHeight, constraints.maxHeight)
                ) {}
            }
        )
    }
}
