package app.nestbox.ui.theme

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit

/** System fonts only: keeps the APK light, no bundled font files. */
val RobotoFlex = FontFamily.Default
val JetBrainsMono = FontFamily.Monospace

fun ui(size: TextUnit, weight: Int = 400, color: androidx.compose.ui.graphics.Color = Nb.Text) =
    TextStyle(fontFamily = RobotoFlex, fontSize = size, fontWeight = FontWeight(weight), color = color)

fun mono(size: TextUnit, weight: Int = 400, color: androidx.compose.ui.graphics.Color = Nb.Text3) =
    TextStyle(fontFamily = JetBrainsMono, fontSize = size, fontWeight = FontWeight(weight), color = color)
