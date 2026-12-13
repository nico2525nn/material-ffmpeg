package dev.materialffmpeg.app

import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** Material Symbols "terminal" (Apache 2.0) */
val TerminalIcon: ImageVector = ImageVector.Builder("Terminal", 24.dp, 24.dp, 24f, 24f).addPath(
    pathData = PathParser().parsePathString(
        "M4,20Q3.175,20 2.588,19.413Q2,18.825 2,18V6Q2,5.175 2.588,4.588Q3.175,4 4,4H20Q20.825,4 21.413,4.588" +
            "Q22,5.175 22,6V18Q22,18.825 21.413,19.413Q20.825,20 20,20ZM4,18H20V8H4ZM8,17L6.6,15.6L9.175,13" +
            "L6.575,10.4L8,9L12,13ZM12,17V15H18V17Z",
    ).toNodes(),
    fill = SolidColor(androidx.compose.ui.graphics.Color.Black),
).build()
