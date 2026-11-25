package dev.pocketinput.ui.pointer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.pocketinput.R

@Composable
internal fun PointerTargetDiagram(
    display: PointerDisplay,
    accepted: List<PointerPoint>,
    target: PointerAnchor?,
    plotHeight: Dp,
) {
    val colors = MaterialTheme.colorScheme
    val description = stringResource(
        if (target != null) R.string.pointer_diagram_target else R.string.pointer_diagram_accepted, accepted.size,
    )
    Surface(
        modifier = Modifier.fillMaxWidth().height(plotHeight).semantics { contentDescription = description },
        color = colors.surfaceContainerHigh,
        shape = MaterialTheme.shapes.large,
    ) {
        Canvas(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 18.dp)) {
            val foot = 10.dp.toPx()
            if (size.height <= foot || size.width <= 0f || display.width < 2 || display.height < 2) return@Canvas
            val aspect = display.width.toFloat() / display.height
            val width = minOf(size.width, (size.height - foot) * aspect)
            val height = width / aspect
            val origin = Offset((size.width - width) / 2f, (size.height - foot - height) / 2f)
            val screen = Size(width, height)
            val standTop = Offset(size.width / 2f, origin.y + height)
            val standBottom = standTop + Offset(0f, foot)
            val standHalfWidth = minOf(18.dp.toPx(), width / 3f)
            val stroke = 1.5.dp.toPx()
            drawRoundRect(
                color = colors.outline, topLeft = origin, size = screen,
                cornerRadius = CornerRadius(6.dp.toPx()), style = Stroke(stroke),
            )
            drawLine(colors.outline, standTop, standBottom, stroke, StrokeCap.Round)
            drawLine(
                colors.outline, standBottom - Offset(standHalfWidth, 0f), standBottom + Offset(standHalfWidth, 0f),
                stroke, StrokeCap.Round,
            )

            fun at(point: PointerPoint) = origin + Offset(
                (point.x / (display.width - 1) * width).toFloat(),
                (point.y / (display.height - 1) * height).toFloat(),
            )

            accepted.forEach { point ->
                val position = at(point)
                drawCircle(colors.primary, 6.dp.toPx(), position)
            }
            if (target != null) {
                val position = at(target.point)
                val inner = 8.dp.toPx()
                val outer = 14.dp.toPx()
                drawCircle(colors.primary, 5.dp.toPx(), position, style = Stroke(2.dp.toPx()))
                fun arm(from: Offset, to: Offset) =
                    drawLine(colors.primary, position + from, position + to, 2.dp.toPx(), StrokeCap.Round)
                arm(Offset(-outer, 0f), Offset(-inner, 0f))
                arm(Offset(inner, 0f), Offset(outer, 0f))
                arm(Offset(0f, -outer), Offset(0f, -inner))
                arm(Offset(0f, inner), Offset(0f, outer))
            }
        }
    }
}
