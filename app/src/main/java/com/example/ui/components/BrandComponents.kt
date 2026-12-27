package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.converter.FileCategory
import com.example.ui.theme.FormatCsvColor
import com.example.ui.theme.FormatDocxColor
import com.example.ui.theme.FormatImageColor
import com.example.ui.theme.FormatPdfColor
import com.example.ui.theme.FormatPptxColor
import com.example.ui.theme.FormatTxtColor
import com.example.ui.theme.FormatXlsxColor
import com.example.ui.theme.HydrogenTealLight
import com.example.ui.theme.SlateNavy

@Composable
fun HydrogenBrandMark(
    size: Dp = 28.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val cx = w / 2f
        val cy = h / 2f
        val r = w * 0.42f
        val stroke = Stroke(width = w * 0.095f, cap = StrokeCap.Round, join = StrokeJoin.Round)

        val diamond = Path().apply {
            moveTo(cx, cy - r)
            lineTo(cx + r, cy)
            lineTo(cx, cy + r)
            lineTo(cx - r, cy)
            close()
        }
        drawPath(path = diamond, color = HydrogenTealLight, style = stroke)

        val inner = r * 0.36f
        val core = Path().apply {
            moveTo(cx, cy - inner)
            lineTo(cx + inner, cy)
            lineTo(cx, cy + inner)
            lineTo(cx - inner, cy)
            close()
        }
        drawPath(path = core, color = Color.White)
    }
}

@Composable
fun BrandHeaderBar(
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(SlateNavy),
                contentAlignment = Alignment.Center
            ) {
                HydrogenBrandMark(size = 24.dp)
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column {
                Text(
                    text = "Ayo Converter",
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp
                    ),
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "OFFLINE CONVERTER",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.primaryContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "OFFLINE",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
    }
}

fun formatAccentColor(categoryOrExt: String): Color {
    return when (categoryOrExt.uppercase()) {
        "PDF" -> FormatPdfColor
        "DOCX", "DOC" -> FormatDocxColor
        "XLSX", "XLS" -> FormatXlsxColor
        "PPTX", "PPT" -> FormatPptxColor
        "TXT" -> FormatTxtColor
        "CSV" -> FormatCsvColor
        "JPG", "JPEG", "PNG", "WEBP", "BMP", "IMAGE", "IMG" -> FormatImageColor
        else -> FormatTxtColor
    }
}

fun formatAccentColor(category: FileCategory): Color = formatAccentColor(category.label)

@Composable
fun FormatExtensionBadge(
    label: String,
    accentColor: Color = formatAccentColor(label),
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(8.dp),
        color = accentColor.copy(alpha = 0.13f),
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.28f))
    ) {
        Text(
            text = label.uppercase().take(4),
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
            color = accentColor,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
        )
    }
}

fun Modifier.labGridOverlay(lineColor: Color = Color.White.copy(alpha = 0.045f)): Modifier =
    this.then(
        Modifier.background(Color.Transparent)
    )

@Composable
fun PrecisionGridCanvas(
    lineColor: Color = Color.White.copy(alpha = 0.055f),
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val step = 28.dp.toPx()
        var x = 0f
        while (x <= size.width) {
            drawLine(lineColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
            x += step
        }
        var y = 0f
        while (y <= size.height) {
            drawLine(lineColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
            y += step
        }
    }
}
