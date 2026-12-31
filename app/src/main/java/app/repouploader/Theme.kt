package app.repouploader

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** "Vibrate on press": on by default. */
object Feel { var vibrate by mutableStateOf(true) }

/** Design Language palette: gray backgrounds, the accent is the only loud thing. */
object C {
    val Bg = Color(0xFF1B1B1E)
    val Surface = Color(0xFF26262D)
    val Raised = Color(0xFF2E2E36)
    val Tile = Color(0xFF383842)
    val Outline = Color(0xFF3A3A43)
    val Text = Color(0xFFF5F5F7)
    val Muted = Color(0xFFA0A0AA)
    val OnAccent = Color(0xFF0C0C0E)
    val HeaderBtn = Color(0xFF232328)
    val Track = Color(0xFF4A4A52)
    val Danger = Color(0xFFFF8A8E)
    val ErrorRed = Color(0xFFE5484D)

    var picked by mutableStateOf(Color(0xFF6F9C7E))
    val Accent: Color get() = picked
    /** Accent lightened 20% per channel: the top of the ombre. */
    val AccentTop: Color get() = lighten(picked, 0.2f)
    /** Accent for small text on dark cards. */
    val AccentText: Color get() = lighten(picked, 0.2f)
    fun lighten(c: Color, f: Float) = Color(c.red + (1f - c.red) * f, c.green + (1f - c.green) * f, c.blue + (1f - c.blue) * f)

    val CardBrush = Brush.verticalGradient(listOf(Raised, Surface))
    val RaisedBrush = Brush.verticalGradient(listOf(Tile, Raised))
    val AccentBrush: Brush get() = Brush.verticalGradient(listOf(AccentTop, Accent))
}

/** The shared swatches in the standard order, Sage first and default. */
val AccentSwatches: List<Pair<String, Color>> = listOf(
    "Sage" to Color(0xFF6F9C7E), "Burnt orange" to Color(0xFFCC5500), "Dusty blue" to Color(0xFF7BAFDB), "Gray-green" to Color(0xFF83A2A4),
    "Terracotta" to Color(0xFFB8735C), "Mauve" to Color(0xFFB3838F), "Indigo" to Color(0xFF8C8FC0), "Taupe" to Color(0xFFA89A8C),
)

object T {
    val Screen = TextStyle(fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 26.sp, color = C.Text)
    val Heading = TextStyle(fontWeight = FontWeight.Bold, fontSize = 16.sp, lineHeight = 22.sp, color = C.Text)
    val Body = TextStyle(fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp, color = C.Text)
    val Strong = Body.copy(fontWeight = FontWeight.Medium)
    val Button = Body.copy(fontWeight = FontWeight.Bold)
    val Caption = TextStyle(fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 17.sp, color = C.Muted)
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(background = C.Bg, surface = C.Surface, primary = C.Accent, onPrimary = C.OnAccent, onSurface = C.Text),
        content = content,
    )
}
