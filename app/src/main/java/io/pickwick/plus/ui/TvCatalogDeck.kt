package io.pickwick.plus.ui

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/** Three retained pages, one selectable catalog. The frame loop only moves layers. */
@Composable
internal fun TvCatalogDeck(
    navigation: TvCatalogNavigation,
    titleFor: (String) -> String,
    content: @Composable (String) -> Unit
) {
    val rows = navigation.rows
    val active = rows.indexOf(navigation.currentKey).coerceAtLeast(0)
    LaunchedEffect(rows) { navigation.prune() }
    if (rows.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("No videos in these catalogs yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    BoxWithConstraints(
        Modifier.fillMaxSize().clipToBounds()
            .onFocusChanged { navigation.hasCatalogFocus = it.hasFocus }
            .focusGroup()
            .dpadHeldScrollThrottle()
            .onPreviewKeyEvent { event ->
                val key = event.nativeKeyEvent
                if (key.keyCode == KeyEvent.KEYCODE_BACK) false
                else if (key.action == KeyEvent.ACTION_DOWN) when (key.keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> navigation.move(1)
                    KeyEvent.KEYCODE_DPAD_UP -> navigation.move(-1)
                    else -> navigation.moving
                } else navigation.moving
            }
    ) {
        val pageHeight = (maxHeight - 64.dp).coerceAtLeast(280.dp)
        val stride = with(LocalDensity.current) { (pageHeight + 12.dp).toPx() }
        navigation.pageStridePx = stride
        for (index in (active - 1).coerceAtLeast(0)..(active + 1).coerceAtMost(rows.lastIndex)) {
            key(rows[index]) {
                Box(
                    Modifier.fillMaxWidth().height(pageHeight).align(Alignment.Center)
                        .graphicsLayer {
                            // Preview dimming does not need a full-screen offscreen buffer.
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                            translationY = (index - active) * stride + navigation.translation.value
                            // Edge previews recede without blurring or expensive shadows.
                            val distance = abs(translationY / stride).coerceIn(0f, 1f)
                            alpha = 1f - distance * 0.65f
                        },
                    contentAlignment = Alignment.CenterStart
                ) {
                    content(rows[index])
                }
            }
        }
        val background = MaterialTheme.colorScheme.background
        Column(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().height(32.dp)
                .background(Brush.verticalGradient(listOf(background, background.copy(alpha = 0f))))
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.Top
        ) {
            Text(
                rows.getOrNull(active - 1)?.let { "↑  ${titleFor(it)}" } ?: "↑  Browse menu",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(32.dp)
                .background(Brush.verticalGradient(listOf(Color.Transparent, background)))
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                rows.getOrNull(active + 1)?.let { "↓  ${titleFor(it)}" } ?: "Last catalog",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                "${active + 1} / ${rows.size}   ·   Hold OK for options",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** The same header slot for derived, channel, and topic catalogs. */
@Composable
internal fun TvCatalogHeader(title: String, videoCount: Int, status: String? = null) {
    Row(
        Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        Text(
            title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Text(
            status?.let { "$videoCount videos | $it" }
                ?: "$videoCount ${if (videoCount == 1) "video" else "videos"}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
