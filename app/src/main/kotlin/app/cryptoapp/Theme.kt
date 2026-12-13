package app.cryptoapp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Design direction A, "Midnight": dark and photo-first. */
object Mid {
    val Bg = Color(0xFF0A0E1A)
    val Surface = Color(0xFF141A2B)
    val Tile = Color(0xFF1E2740)
    val Line = Color(0xFF2A3450)
    val Text = Color(0xFFE8ECF5)
    val Muted = Color(0xFF8E9AB5)
    val Soft = Color(0xFFC9D2E6)
    val Accent = Color(0xFF2563EB)
    val AccentSoft = Color(0xFF9AB8FF)
    val Error = Color(0xFFFF8A8A)
    val Overlay = Color(0x8C000000) // black at 55%, over media
    val OverlayText = Color(0xFFB8C2D6)
}

/** Headings. One variable font file (OFL, see licenses/), bold instance. */
val Grotesk = FontFamily(
    Font(R.font.space_grotesk, FontWeight.Bold, variationSettings = FontVariation.Settings(FontVariation.weight(700))),
)

@Composable
fun MidnightTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = darkColorScheme(
        primary = Mid.Accent, onPrimary = Color.White,
        background = Mid.Bg, onBackground = Mid.Text, surface = Mid.Bg, onSurface = Mid.Text,
        surfaceVariant = Mid.Surface, onSurfaceVariant = Mid.Muted, outline = Mid.Line, error = Mid.Error,
    ),
    content = content,
)

/** 24x24 icon from SVG path data, stroked (outline style) or filled; tinted by Icon(). */
private fun icon(stroke: Boolean, vararg paths: String) = ImageVector.Builder(
    defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f,
).apply {
    for (p in paths) {
        if (stroke) addPath(addPathNodes(p), stroke = SolidColor(Color.White), strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
        else addPath(addPathNodes(p), fill = SolidColor(Color.White))
    }
}.build()

object Glyph {
    val Lock = icon(true, "M7 11h10a2 2 0 0 1 2 2v5a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2v-5a2 2 0 0 1 2-2z", "M8 11V8a4 4 0 0 1 8 0v3")
    val Server = icon(true, "M5 4h14a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z",
        "M5 13h14a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-3a2 2 0 0 1 2-2z")
    val Image = icon(true, "M5 4h14a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z",
        "M11 10a2 2 0 1 1-4 0a2 2 0 1 1 4 0z", "M21 16l-5-5-9 9")
    val Folder = icon(true, "M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z")
    val File = icon(true, "M7 3h7l5 5v11a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z", "M14 3v5h5")
    val Back = icon(true, "M15 6l-6 6 6 6")
    val Close = icon(true, "M6 6l12 12", "M18 6L6 18")
    val Play = icon(false, "M8 5v14l11-7z")
    val Pause = icon(false, "M7 5h3v14H7z", "M14 5h3v14h-3z")
    val Plus = icon(true, "M12 5v14", "M5 12h14")
    val Sort = icon(true, "M4 7h16", "M7 12h10", "M10 17h4")
    val Repeat = icon(true, "M17 2l4 4-4 4", "M3 11V9a3 3 0 0 1 3-3h15", "M7 22l-4-4 4-4", "M21 13v2a3 3 0 0 1-3 3H3")
    val Edit = icon(true, "M4 20h4L19 9l-4-4L4 16v4z", "M13.5 6.5l4 4")
}

/** Round-cornered square holding an icon, as in the design's list rows and connection card. */
@Composable
fun IconTile(glyph: ImageVector, tint: Color) = Box(
    Modifier.size(40.dp).background(Mid.Tile, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center,
) { Icon(glyph, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp)) }

/** Filter / choice pill: light when selected. */
@Composable
fun Pill(label: String, selected: Boolean, onClick: () -> Unit) = Surface(
    selected = selected, onClick = onClick, shape = RoundedCornerShape(18.dp),
    color = if (selected) Mid.Text else Mid.Surface, contentColor = if (selected) Mid.Bg else Mid.Soft,
    modifier = Modifier.height(36.dp),
) {
    Box(Modifier.padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
        Text(label, fontSize = 13.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium)
    }
}
