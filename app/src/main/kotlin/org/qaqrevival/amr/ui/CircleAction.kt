package org.qaqrevival.amr.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** The line drawings of [CircleAction], on the 24 dp grid the part cards use. */
enum class CircleIcon(internal val path: String, internal val ring: Boolean = false, internal val disc: Boolean = false) {
    /** Not in use and could be: an empty circle. */
    Use("", ring = true),
    /** In use: a filled one with a tick. */
    Current("M7.5 12.2l3.1 3.1 6-6.5", disc = true),
    /** Back to the game's own. */
    Restore("M3.5 4v6h6M4 10a8.5 8.5 0 1 1 .7 6.2M12 7.5V12l3 1.8"),
    Undo("M9 5L4 10l5 5M4.5 10H15a5 5 0 0 1 0 10h-4"),
    /** The next of several: a rotation. */
    Next("M16.5 3.5l3.5 3.5-3.5 3.5M20 7H8.5A4.5 4.5 0 0 0 4 11.5M7.5 20.5L4 17l3.5-3.5M4 17h11.5A4.5 4.5 0 0 0 20 12.5"),
    /** What is there stays. */
    Keep("M6.500 4h11A2.500 2.500 0 0 1 20 6.500v11a2.500 2.500 0 0 1-2.500 2.500h-11A2.500 2.500 0 0 1 4 17.500v-11A2.500 2.500 0 0 1 6.500 4ZM8.200 12.200l2.700 2.700 5-5.400"),
    /** One beside the other. */
    Both("M6 8.500h7.500a2 2 0 0 1 2 2V18a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2v-7.500a2 2 0 0 1 2-2ZM8.500 5.800A2 2 0 0 1 10.400 4H18a2 2 0 0 1 2 2v7.600a2 2 0 0 1-1.800 1.900"),
    Clock("M12 3.500a8.5 8.5 0 1 0 0 17 8.5 8.5 0 0 0 0-17ZM12 7.500V12l3 2"),
    Delete("M4.5 6.500h15M9.5 6.500V4h5v2.500M6.5 6.500l.8 13h9.400l.8-13M10.2 10.500v5M13.8 10.500v5"),
}

/** [TopBarButton][org.qaqrevival.amr.ui.TopBarButton] with a drawing of [AmrIcons]. */
@Composable
fun TopBarButton(icon: ImageVector, label: String, tint: Color = MiuixTheme.colorScheme.onBackground, onClick: () -> Unit) {
    GlassIconButton(onClick = onClick) { Icon(icon, contentDescription = label, tint = tint) }
}

/**
 * An action beside what it acts on: a light circle with a line icon, in a 48 dp touch target.
 *
 * @param onClick null for a mark that only says how things are, or one that is part of something larger to tap: that
 *   hands over its [source], so the circle shows the press.
 */
@Composable
fun CircleAction(
    icon: CircleIcon, label: String, onClick: (() -> Unit)?, modifier: Modifier = Modifier, enabled: Boolean = true,
    tint: Color = when (icon) {
        CircleIcon.Use -> MiuixTheme.colorScheme.primary
        CircleIcon.Current -> AmrColors.Success
        CircleIcon.Delete -> AmrColors.Danger
        else -> MiuixTheme.colorScheme.onSurface
    },
    source: MutableInteractionSource = remember { MutableInteractionSource() },
) {
    val color = if (enabled) tint else tint.copy(alpha = 0.38f)
    val path = remember(icon) { icon.path.takeIf { it.isNotEmpty() }?.let { PathParser().parsePathString(it).toPath() } }
    val plain = tint == MiuixTheme.colorScheme.onSurface
    Box(
        modifier.size(48.dp).semantics { contentDescription = label }.then(if (onClick != null) Modifier.touchTarget(source, enabled, onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(36.dp).clip(CircleShape).background(tint.copy(alpha = if (plain) 0.06f else 0.12f)).pressState(source).padding(7.dp)) {
            scale(size.width / 24f, pivot = Offset.Zero) {
                if (icon.disc) drawCircle(color, radius = 10.5f, center = Offset(12f, 12f))
                if (icon.ring) drawCircle(color, radius = 9.5f, center = Offset(12f, 12f), style = Stroke(2f))
                if (path != null) drawPath(path, if (icon.disc) Color.White else color,
                    style = Stroke(width = if (icon.disc) 2.3f else 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}
