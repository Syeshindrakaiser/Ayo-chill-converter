package com.example.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Print
import androidx.compose.material.icons.rounded.Transform
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class ConversionStage {
    IDLE,
    WORKING,
    PREVIEW,
    DONE,
    ERROR
}

data class ConversionCanvasState(
    val stage: ConversionStage = ConversionStage.IDLE,
    val title: String = "Offline Conversion Canvas",
    val sourceLabel: String = "FILE",
    val targetLabel: String = "OUTPUT",
    val detail: String = "Pick a converter below to transform documents, slides, or spreadsheets privately on your device.",
    val outputFileName: String? = null
)

/**
 * Designed blueprint-style studio canvas for file conversions.
 * Replaces plain text status/terminal boxes with a live visual pipeline:
 * [Source Doc] ---> [Offline Engine] ---> [Output Doc], plus step chips and animated progress.
 */
@Composable
fun ConversionDesignCanvas(
    state: ConversionCanvasState,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val surfaceLow = MaterialTheme.colorScheme.surfaceContainerLowest
    val surfaceMid = MaterialTheme.colorScheme.surfaceContainerLow
    val outline = MaterialTheme.colorScheme.outlineVariant
    val onSurface = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant

    val accentColor = when (state.stage) {
        ConversionStage.IDLE -> primary
        ConversionStage.WORKING -> primary
        ConversionStage.PREVIEW -> tertiary
        ConversionStage.DONE -> Color(0xFF059669)
        ConversionStage.ERROR -> MaterialTheme.colorScheme.error
    }

    val infiniteTransition = rememberInfiniteTransition(label = "canvas_flow")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "flow_pulse"
    )
    val dotPhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 28f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "dash_phase"
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(
                Brush.linearGradient(
                    colors = listOf(surfaceLow, surfaceMid)
                )
            )
            .border(
                width = 1.dp,
                color = if (state.stage == ConversionStage.ERROR) {
                    MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
                } else {
                    outline.copy(alpha = 0.75f)
                },
                shape = RoundedCornerShape(20.dp)
            )
            .testTag("conversion_design_canvas")
    ) {
        // Subtle architectural dot-grid + ambient corner halo
        Canvas(modifier = Modifier.matchParentSize()) {
            val step = 22.dp.toPx()
            val dotColor = outline.copy(alpha = 0.35f)
            var x = step / 2f
            while (x < size.width) {
                var y = step / 2f
                while (y < size.height) {
                    drawCircle(color = dotColor, radius = 1.3.dp.toPx(), center = Offset(x, y))
                    y += step
                }
                x += step
            }

            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(accentColor.copy(alpha = 0.14f), Color.Transparent),
                    center = Offset(size.width * 0.85f, size.height * 0.18f),
                    radius = size.width * 0.55f
                ),
                radius = size.width * 0.55f,
                center = Offset(size.width * 0.85f, size.height * 0.18f)
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Top bar: stage badge + offline pill
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = accentColor.copy(alpha = 0.12f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(accentColor)
                        )
                        Text(
                            text = when (state.stage) {
                                ConversionStage.IDLE -> "Ready"
                                ConversionStage.WORKING -> "Converting…"
                                ConversionStage.PREVIEW -> "Print preview ready"
                                ConversionStage.DONE -> "Saved"
                                ConversionStage.ERROR -> "Needs attention"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = accentColor
                        )
                    }
                }
                Text(
                    text = "100% On-device",
                    style = MaterialTheme.typography.labelSmall,
                    color = onSurfaceVariant
                )
            }

            // Centerpiece visual conversion flow artwork
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FormatSheetCard(
                    label = state.sourceLabel,
                    subtitle = "Source",
                    tint = primary,
                    filled = state.stage != ConversionStage.IDLE,
                    modifier = Modifier.weight(1f)
                )

                // Animated dashed connector bridge
                Box(
                    modifier = Modifier
                        .width(56.dp)
                        .height(36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val y = size.height / 2f
                        drawLine(
                            color = accentColor.copy(alpha = 0.55f),
                            start = Offset(2.dp.toPx(), y),
                            end = Offset(size.width - 2.dp.toPx(), y),
                            strokeWidth = 2.dp.toPx(),
                            cap = StrokeCap.Round,
                            pathEffect = PathEffect.dashPathEffect(
                                intervals = floatArrayOf(12f, 10f),
                                phase = if (state.stage == ConversionStage.WORKING) -dotPhase else 0f
                            )
                        )
                        if (state.stage == ConversionStage.WORKING) {
                            val px = 4.dp.toPx() + (size.width - 8.dp.toPx()) * pulse
                            drawCircle(
                                color = accentColor,
                                radius = 4.dp.toPx(),
                                center = Offset(px, y)
                            )
                        }
                    }
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 2.dp,
                        modifier = Modifier
                            .size(28.dp)
                            .border(1.dp, accentColor.copy(alpha = 0.35f), CircleShape)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            val icon = when (state.stage) {
                                ConversionStage.DONE -> Icons.Rounded.CheckCircle
                                ConversionStage.ERROR -> Icons.Rounded.ErrorOutline
                                ConversionStage.PREVIEW -> Icons.Rounded.Print
                                ConversionStage.WORKING -> Icons.Rounded.AutoAwesome
                                ConversionStage.IDLE -> Icons.AutoMirrored.Rounded.ArrowForward
                            }
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = accentColor,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                FormatSheetCard(
                    label = state.targetLabel,
                    subtitle = if (state.stage == ConversionStage.PREVIEW) "Save PDF" else "Result",
                    tint = accentColor,
                    filled = state.stage == ConversionStage.DONE || state.stage == ConversionStage.PREVIEW,
                    modifier = Modifier.weight(1f)
                )
            }

            if (state.stage == ConversionStage.WORKING) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(50)),
                    color = accentColor,
                    trackColor = accentColor.copy(alpha = 0.14f)
                )
            }

            // Title + clean human status copy
            AnimatedContent(
                targetState = state,
                transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                label = "canvas_copy"
            ) { s ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = s.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = s.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = onSurfaceVariant,
                        lineHeight = 18.sp
                    )
                    if (!s.outputFileName.isNullOrBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = accentColor.copy(alpha = 0.1f)
                        ) {
                            Text(
                                text = s.outputFileName,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = accentColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // 3-step visual workflow strip: Pick -> Convert -> Save
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                StepChip(
                    label = "1. Pick",
                    done = state.stage != ConversionStage.IDLE,
                    active = state.stage == ConversionStage.IDLE,
                    accent = accentColor,
                    modifier = Modifier.weight(1f)
                )
                StepChip(
                    label = "2. Convert",
                    done = state.stage == ConversionStage.PREVIEW || state.stage == ConversionStage.DONE,
                    active = state.stage == ConversionStage.WORKING,
                    accent = accentColor,
                    modifier = Modifier.weight(1f)
                )
                StepChip(
                    label = "3. Save",
                    done = state.stage == ConversionStage.DONE,
                    active = state.stage == ConversionStage.PREVIEW,
                    accent = accentColor,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun FormatSheetCard(
    label: String,
    subtitle: String,
    tint: Color,
    filled: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (filled) tint.copy(alpha = 0.1f) else MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = modifier
            .border(
                width = 1.dp,
                color = if (filled) tint.copy(alpha = 0.45f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
                shape = RoundedCornerShape(14.dp)
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(tint.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (label == "OUTPUT" || label == "FILE") Icons.Rounded.Transform else Icons.Rounded.Description,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(17.dp)
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = if (filled) tint else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                textAlign = TextAlign.Center
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun StepChip(
    label: String,
    done: Boolean,
    active: Boolean,
    accent: Color,
    modifier: Modifier = Modifier
) {
    val bg = when {
        done -> accent.copy(alpha = 0.16f)
        active -> MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
        else -> MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.7f)
    }
    val fg = when {
        done -> accent
        active -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = bg,
        modifier = modifier
    ) {
        Text(
            text = label,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (done || active) FontWeight.SemiBold else FontWeight.Medium,
            color = fg,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
    }
}
