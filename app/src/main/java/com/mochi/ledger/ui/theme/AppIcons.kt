package com.mochi.ledger.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

object AppIcons {
    private fun strokeIcon(paths: List<String>): ImageVector {
        val b = ImageVector.Builder(
            defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f
        )
        for (p in paths) {
            b.addPath(pathData = addPathNodes(p), stroke = SolidColor(Color.Black), strokeLineWidth = 1.9f, strokeLineCap = androidx.compose.ui.graphics.StrokeCap.Round, strokeLineJoin = androidx.compose.ui.graphics.StrokeJoin.Round)
        }
        return b.build()
    }

    val Home = strokeIcon(listOf("M4 11l8-7 8 7v8a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2v-8z", "M9 21v-6h6v6"))
    val Stats = strokeIcon(listOf("M4 20V11", "M10 20V4", "M16 20v-7", "M3 20h18"))
    val Wallet = strokeIcon(listOf("M3 7.5A2.5 2.5 0 0 1 5.5 5h12A2.5 2.5 0 0 1 20 7.5V18a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z", "M3 9h18", "M16 14h1"))
    val User = strokeIcon(listOf("M12 12a4 4 0 1 0 0-8 4 4 0 0 0 0 8z", "M5 21c0-4 3-6.5 7-6.5s7 2.5 7 6.5"))

    fun category(icon: String): ImageVector = when (icon) {
        "drink" -> strokeIcon(listOf("M4 9h12v6a4 4 0 0 1-4 4H8a4 4 0 0 1-4-4V9z", "M16 10h2a2.5 2.5 0 0 1 0 5h-2", "M8 5v1.5", "M12 4v2.5"))
        "food" -> strokeIcon(listOf("M3 11h18a9 9 0 0 1-18 0z", "M5 20h14", "M9 7c0-1.5 1.5-2 1.5-3.5", "M14 7c0-1.5 1.5-2 1.5-3.5"))
        "shopping" -> strokeIcon(listOf("M6 8h12l1 12H5L6 8z", "M9 8a3 3 0 0 1 6 0"))
        "transport" -> strokeIcon(listOf("M6 4h12a2 2 0 0 1 2 2v11a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z", "M4 11h16", "M7.5 15h.01", "M16.5 15h.01", "M7 19l-2 3", "M17 19l2 3"))
        "housing" -> strokeIcon(listOf("M4 10l8-6 8 6v9a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1z", "M10 20v-6h4v6"))
        "entertainment" -> strokeIcon(listOf("M7 8h10a4 4 0 0 1 4 4v3a3 3 0 0 1-5 2l-1.5-1.5h-5L8 17a3 3 0 0 1-5-2v-3a4 4 0 0 1 4-4z", "M8 11v4", "M6 13h4", "M15 11.5h.01", "M17.5 13.5h.01"))
        "medical" -> strokeIcon(listOf("M4 7h16a1 1 0 0 1 1 1v12H3V8a1 1 0 0 1 1-1z", "M9 7V4h6v3", "M12 10v6", "M9 13h6"))
        "pet" -> strokeIcon(listOf("M12 14c-3 0-5 2-5 4 0 1.5 1.5 2 5 2s5-.5 5-2c0-2-2-4-5-4z", "M6.5 11a1.5 1.5 0 1 0 0-3 1.5 1.5 0 0 0 0 3z", "M10.5 8a1.5 1.5 0 1 0 0-3 1.5 1.5 0 0 0 0 3z", "M14.5 8a1.5 1.5 0 1 0 0-3 1.5 1.5 0 0 0 0 3z", "M17.5 11a1.5 1.5 0 1 0 0-3 1.5 1.5 0 0 0 0 3z"))
        "social" -> strokeIcon(listOf("M4 6h16v13H4z", "M12 6v13", "M4 10h16", "M9 3c0 2 3 3 3 3s3-1 3-3"))
        "salary" -> strokeIcon(listOf("M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18z", "M9 9l3 3 3-3", "M12 12v5", "M9 13h6"))
        else -> strokeIcon(listOf("M12 12m-8 0a8 8 0 1 0 16 0a8 8 0 1 0-16 0", "M12 8h.01", "M12 12h.01", "M12 16h.01"))
    }
}
