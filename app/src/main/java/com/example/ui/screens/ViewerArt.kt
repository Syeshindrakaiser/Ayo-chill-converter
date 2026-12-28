package com.example.ui.screens

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.sin

/** A fan of documents that opens as you arrive, then drifts. Tap anywhere to pick a file. */
@Composable
internal fun ViewerArt(modifier: Modifier, pick: () -> Unit) {
    val spread = remember { Animatable(0f) }
    LaunchedEffect(Unit) { spread.animateTo(1f, spring(dampingRatio = 0.6f, stiffness = 120f)) }
    val loop = rememberInfiniteTransition(label = "drift")
    val phase by loop.animateFloat(0f, 6.2832f, infiniteRepeatable(tween(4000, easing = LinearEasing)), label = "phase")
    val measurer = rememberTextMeasurer()
    val style = TextStyle(color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    val labels = remember { listOf("PDF", "DOCX", "XLSX", "PPTX").map { measurer.measure(it, style) } }
    val tints = listOf(Color(0xFFE5484D), Color(0xFF2F80ED), Color(0xFF12A366), Color(0xFFF5A300))

    Box(modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = pick)) {
        Canvas(Modifier.fillMaxSize()) {
            val inset = 2.dp.toPx()
            drawRoundRect(Color(0xFF7C3AED).copy(alpha = 0.35f), Offset(inset, inset),
                Size(size.width - inset * 2, size.height - inset * 2), CornerRadius(16.dp.toPx()),
                style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(
                    floatArrayOf(10.dp.toPx(), 8.dp.toPx()), phase / 6.2832f * 18.dp.toPx())))

            val w = minOf(size.width * 0.27f, size.height * 0.36f)
            val h = w * 1.35f
            for (i in listOf(0, 3, 1, 2)) {
                val k = i - 1.5f
                val centre = Offset(size.width / 2 + k * w * 0.72f * spread.value,
                    size.height * 0.45f + k * k * 8.dp.toPx() * spread.value + sin(phase + i * 1.3f) * 6.dp.toPx())
                val top = centre - Offset(w / 2, h / 2)
                rotate(k * 9f * spread.value, centre) {
                    val round = CornerRadius(w * 0.1f)
                    drawRoundRect(Color.Black.copy(alpha = 0.12f), top + Offset(0f, 6.dp.toPx()), Size(w, h), round)
                    drawRoundRect(Color.White, top, Size(w, h), round)
                    drawRoundRect(tints[i], top, Size(w, h * 0.27f), round)
                    drawText(labels[i], topLeft = top + Offset((w - labels[i].size.width) / 2,
                        (h * 0.27f - labels[i].size.height) / 2))
                    val soft = tints[i].copy(alpha = 0.45f)
                    fun bar(x: Float, y: Float, bw: Float, bh: Float) =
                        drawRoundRect(soft, top + Offset(w * x, h * y), Size(w * bw, h * bh), CornerRadius(w * 0.02f))
                    when (i) {
                        2 -> repeat(4) { r -> repeat(3) { c -> bar(0.13f + c * 0.26f, 0.39f + r * 0.13f, 0.22f, 0.09f) } }
                        3 -> repeat(3) { c -> bar(0.17f + c * 0.25f, 0.72f - c * 0.11f, 0.16f, 0.14f + c * 0.11f) }
                        else -> repeat(5) { r -> bar(0.15f, 0.39f + r * 0.1f, if (r == 4) 0.4f else 0.7f, 0.045f) }
                    }
                }
            }
        }
        Text("Tap to pick a file", Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp),
            color = Color(0xFF7C3AED), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}
