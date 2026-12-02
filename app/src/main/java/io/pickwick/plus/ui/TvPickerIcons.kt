package io.pickwick.plus.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

internal object TvPickerIcons {
    private fun icon(name: String, draw: PathBuilder.() -> Unit) = ImageVector.Builder(
        name = name, defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f
    ).apply {
        path(fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = draw)
    }.build()

    val Catalogs = icon("Channels") {
        moveTo(3f, 3f); lineTo(10f, 3f); lineTo(10f, 10f); lineTo(3f, 10f); close()
        moveTo(14f, 3f); lineTo(21f, 3f); lineTo(21f, 10f); lineTo(14f, 10f); close()
        moveTo(3f, 14f); lineTo(10f, 14f); lineTo(10f, 21f); lineTo(3f, 21f); close()
        moveTo(14f, 14f); lineTo(21f, 14f); lineTo(21f, 21f); lineTo(14f, 21f); close()
    }
    val Sort = icon("Order") {
        moveTo(3f, 5f); lineTo(13f, 5f)
        moveTo(3f, 11f); lineTo(10f, 11f)
        moveTo(3f, 17f); lineTo(7f, 17f)
        moveTo(18f, 4f); lineTo(18f, 20f)
        moveTo(14f, 16f); lineTo(18f, 20f); lineTo(22f, 16f)
    }
    val Filter = icon("Filter") {
        moveTo(3f, 4f); lineTo(21f, 4f); lineTo(14f, 12f); lineTo(14f, 20f)
        lineTo(10f, 18f); lineTo(10f, 12f); close()
    }
}
