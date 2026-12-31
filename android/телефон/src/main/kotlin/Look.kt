package work.maister.gitstudio

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

@Immutable
class Tones(val dark: Boolean, val ground: Color, val card: Color, val raised: Color, val ink: Color, val soft: Color, val accent: Color, val onAccent: Color, val bad: Color)

private val night = Tones(true, Color(0xFF0F1113), Color(0xFF1A1D21), Color(0xFF262A30), Color(0xFFECEAE6), Color(0xFF9DA1A8), Color(0xFFF0B45B), Color(0xFF241703), Color(0xFFFF9080))
private val day = Tones(false, Color(0xFFF7F5F1), Color(0xFFFFFFFF), Color(0xFFE9E5DD), Color(0xFF1B1C1E), Color(0xFF63666C), Color(0xFF8F5600), Color(0xFFFFFFFF), Color(0xFFB3261E))
val LocalTones = staticCompositionLocalOf { night }

@Composable
fun Look(content: @Composable () -> Unit) {
    val t = if (isSystemInDarkTheme()) night else day
    val base = if (t.dark) darkColorScheme() else lightColorScheme()
    MaterialTheme(base.copy(primary = t.accent, onPrimary = t.onAccent, background = t.ground, onBackground = t.ink, surface = t.ground, onSurface = t.ink,
        surfaceContainer = t.raised, surfaceContainerHigh = t.raised, surfaceContainerLow = t.card, onSurfaceVariant = t.soft, surfaceVariant = t.raised, error = t.bad)) {
        CompositionLocalProvider(LocalTones provides t, LocalContentColor provides t.ink,
            LocalTextSelectionColors provides TextSelectionColors(t.accent, t.accent.copy(.35f)), content = content)
    }
}

/** Значки одной рукой: сетка 24, линия 1,8, скруглённые концы. */
object Icons {
    private fun line(d: String, fill: Boolean = false) = ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .addPath(addPathNodes(d), fill = if (fill) SolidColor(Color.Black) else null, stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round).build()
    val search = line("M18,11a7,7 0,1 1,-14 0a7,7 0,1 1,14 0M20.5,20.5l-4.4,-4.4")
    val sort = line("M4,7h16M7,12h10M10,17h4")
    val importFile = line("M12,3v13M7,11l5,5l5,-5M5,20h14")
    val back = line("M15,5l-7,7l7,7")
    val repos = line("M4,5h16v14H4zM8,5v14M12,9h5M12,13h5")
    val profile = line("M16,8a4,4 0,1 1,-8 0a4,4 0,1 1,8 0M4,21v-2a8,8 0,0 1,16 0v2")
    val archive = line("M4,5h16v4H4zM5,9v11h14V9M10,13h4")
    val branch = line("M6,5v15M6,12c7,0 11,-3 11,-8M6,5h.01M17,4h.01M6,20h.01")
    val tag = line("M3,4h9l9,9l-8,8l-10,-10zM8,9h.01")
    val clock = line("M21,12a9,9 0,1 1,-18 0a9,9 0,1 1,18 0M12,6v6l4,2")
    val check = line("M5,12l4,4l10,-10")
    val info = line("M21,12a9,9 0,1 1,-18 0a9,9 0,1 1,18 0M12,7h.01M12,11v6")
    val close = line("M6,6l12,12M18,6L6,18")
}
