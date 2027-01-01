package com.example.ui.screens

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.example.packettracer.PingEngine
import com.example.packettracer.PtDevice
import com.example.packettracer.PtDeviceCategory
import kotlin.math.cos
import kotlin.math.sin

/** Shared screen-space radius for device icons, link clearances, and labels. */
internal fun deviceIconRadius(scale: Float, denseMap: Boolean = false): Float =
    28f * scale.coerceIn(if (denseMap) 0.34f else 0.72f, 2.2f)

private fun PtDevice.isWallMountNode(): Boolean =
    category == PtDeviceCategory.WALL_MOUNT ||
        "${rawType} ${model.orEmpty()} $name".let {
            it.contains("wall mount", ignoreCase = true) || it.contains("wallmount", ignoreCase = true)
        }

private fun PtDevice.isPowerStripNode(): Boolean =
    category == PtDeviceCategory.POWER_PDU ||
        "${rawType} ${model.orEmpty()}".let {
            it.contains("power distribution", ignoreCase = true) || it.contains("powerdistribution", ignoreCase = true)
        }

/** Effective screen-space radius for a specific device (passive cabling nodes draw slightly smaller so they recede without vanishing under cable bundles). */
internal fun deviceEffectiveRadius(dev: PtDevice, scale: Float, denseMap: Boolean = false): Float {
    val base = deviceIconRadius(scale, denseMap)
    return if (PingEngine.isPassiveWiring(dev)) base * 0.78f else base
}

/** Approximate screen-space half-width/height of a drawn device icon for safe label placement. */
internal fun deviceIconHalfExtent(category: PtDeviceCategory, r: Float): Pair<Float, Float> = when (category) {
    PtDeviceCategory.SWITCH, PtDeviceCategory.MULTILAYER_SWITCH -> (r * 1.32f) to (r * 0.92f)
    PtDeviceCategory.SERVER -> (r * 0.85f) to (r * 1.18f)
    PtDeviceCategory.PC -> (r * 1.05f) to (r * 1.02f)
    PtDeviceCategory.LAPTOP -> (r * 1.18f) to (r * 0.82f)
    PtDeviceCategory.CLOUD -> (r * 1.3f) to (r * 0.92f)
    PtDeviceCategory.ROUTER -> (r * 1.15f) to (r * 1.0f)
    PtDeviceCategory.FIREWALL -> (r * 1.15f) to (r * 0.96f)
    PtDeviceCategory.WIRELESS_ROUTER, PtDeviceCategory.ACCESS_POINT -> (r * 1.12f) to (r * 1.08f)
    PtDeviceCategory.WLC -> (r * 1.3f) to (r * 0.96f)
    PtDeviceCategory.HUB -> (r * 1.25f) to (r * 0.72f)
    PtDeviceCategory.IP_PHONE -> (r * 1.0f) to (r * 0.92f)
    PtDeviceCategory.PRINTER -> (r * 1.08f) to (r * 0.92f)
    PtDeviceCategory.TABLET -> (r * 0.95f) to (r * 1.05f)
    PtDeviceCategory.SMARTPHONE -> (r * 0.65f) to (r * 1.02f)
    PtDeviceCategory.MODEM -> (r * 1.15f) to (r * 0.72f)
    PtDeviceCategory.PATCH_PANEL -> (r * 0.95f) to (r * 0.5f)
    PtDeviceCategory.WALL_MOUNT -> (r * 0.65f) to (r * 0.62f)
    PtDeviceCategory.POWER_PDU -> (r * 1.25f) to (r * 0.55f)
    PtDeviceCategory.MEDIA_CONVERTER -> (r * 1.0f) to (r * 0.65f)
    PtDeviceCategory.TV -> (r * 1.22f) to (r * 0.92f)
    PtDeviceCategory.CAMERA -> (r * 0.92f) to (r * 0.92f)
    PtDeviceCategory.CELL_TOWER -> (r * 0.9f) to (r * 1.2f)
    PtDeviceCategory.CONTROLLER -> (r * 1.18f) to (r * 0.95f)
    PtDeviceCategory.IOT -> (r * 0.88f) to (r * 0.88f)
    PtDeviceCategory.OTHER -> (r * 1.05f) to (r * 0.85f)
}

internal fun deviceVisualHalfExtent(dev: PtDevice, r: Float): Pair<Float, Float> =
    if (PingEngine.isPassiveWiring(dev)) {
        when {
            dev.isWallMountNode() -> (r * 0.68f) to (r * 0.62f)
            dev.isPowerStripNode() -> (r * 1.18f) to (r * 0.52f)
            else -> (r * 0.9f) to (r * 0.5f)
        }
    } else deviceIconHalfExtent(dev.category, r)

internal fun DrawScope.drawEnhancedPtDeviceIcon(
    dev: PtDevice,
    center: Offset,
    r: Float,
    dimAlpha: Float
) {
    drawEnhancedPtDeviceIconCore(dev, center, r, dimAlpha, includePowerBadge = true)
}

internal fun DrawScope.drawEnhancedPtDeviceIconCore(
    dev: PtDevice,
    center: Offset,
    r: Float,
    dimAlpha: Float,
    includePowerBadge: Boolean
) {
    if (PingEngine.isPassiveWiring(dev)) {
        when {
            dev.isWallMountNode() -> drawWallMountIcon(center, r, dimAlpha)
            dev.isPowerStripNode() -> drawPowerDistributionIcon(center, r, dimAlpha)
            else -> drawPassiveCablingIcon(center, r, dimAlpha)
        }
        return
    }
    // Soft ground shadow for crisp 3D elevation on canvas
    val (hw, hh) = deviceIconHalfExtent(dev.category, r)
    drawOval(
        color = Color(0xFF0F172A).copy(alpha = 0.13f * dimAlpha),
        topLeft = Offset(center.x - hw * 0.82f, center.y + hh * 0.72f),
        size = Size(hw * 1.64f, r * 0.34f)
    )

    when (dev.category) {
        PtDeviceCategory.ROUTER -> drawCiscoRouterIcon(center, r, dimAlpha)
        PtDeviceCategory.SWITCH -> drawCiscoSwitchIcon(center, r, dimAlpha, isL3 = false)
        PtDeviceCategory.MULTILAYER_SWITCH -> drawCiscoSwitchIcon(center, r, dimAlpha, isL3 = true)
        PtDeviceCategory.SERVER -> drawCiscoServerIcon(center, r, dimAlpha, dev.name)
        PtDeviceCategory.PC -> drawCiscoPcIcon(center, r, dimAlpha)
        PtDeviceCategory.LAPTOP -> drawCiscoLaptopIcon(center, r, dimAlpha)
        PtDeviceCategory.WIRELESS_ROUTER -> drawCiscoWirelessIcon(center, r, dimAlpha, isRouter = true)
        PtDeviceCategory.ACCESS_POINT -> drawCiscoWirelessIcon(center, r, dimAlpha, isRouter = false)
        PtDeviceCategory.WLC -> drawCiscoWlcIcon(center, r, dimAlpha)
        PtDeviceCategory.CLOUD -> drawCiscoCloudIcon(center, r, dimAlpha)
        PtDeviceCategory.FIREWALL -> drawCiscoFirewallIcon(center, r, dimAlpha)
        PtDeviceCategory.HUB -> drawCiscoHubIcon(center, r, dimAlpha)
        PtDeviceCategory.IP_PHONE -> drawCiscoPhoneIcon(center, r, dimAlpha)
        PtDeviceCategory.PRINTER -> drawCiscoPrinterIcon(center, r, dimAlpha)
        PtDeviceCategory.TABLET -> drawCiscoTabletIcon(center, r, dimAlpha)
        PtDeviceCategory.SMARTPHONE -> drawCiscoSmartphoneIcon(center, r, dimAlpha)
        PtDeviceCategory.MODEM -> drawCiscoModemIcon(center, r, dimAlpha)
        PtDeviceCategory.PATCH_PANEL -> drawPassiveCablingIcon(center, r, dimAlpha)
        PtDeviceCategory.WALL_MOUNT -> drawWallMountIcon(center, r, dimAlpha)
        PtDeviceCategory.POWER_PDU -> drawPowerDistributionIcon(center, r, dimAlpha)
        PtDeviceCategory.MEDIA_CONVERTER -> drawMediaConverterIcon(center, r, dimAlpha)
        PtDeviceCategory.TV -> drawSmartTvIcon(center, r, dimAlpha)
        PtDeviceCategory.CAMERA -> drawIpCameraIcon(center, r, dimAlpha)
        PtDeviceCategory.CELL_TOWER -> drawCellTowerIcon(center, r, dimAlpha)
        PtDeviceCategory.CONTROLLER -> drawControllerIcon(center, r, dimAlpha)
        PtDeviceCategory.IOT -> drawIotNodeIcon(center, r, dimAlpha)
        PtDeviceCategory.OTHER -> drawGenericCiscoIcon(center, r, dimAlpha)
    }

    if (includePowerBadge && !dev.isPoweredOn) {
        drawDevicePowerOffBadge(dev, center, r)
    }
}

internal fun DrawScope.drawDevicePowerOffBadge(dev: PtDevice, center: Offset, r: Float) {
    if (PingEngine.isPassiveWiring(dev)) return
    val (hw, hh) = deviceIconHalfExtent(dev.category, r)
    val badgeCenter = Offset(center.x + hw * 0.78f, center.y - hh * 0.65f)
    drawCircle(Color.White, radius = r * 0.28f, center = badgeCenter)
    drawCircle(Color(0xFFDC2626), radius = r * 0.21f, center = badgeCenter)
}

/** Classic Cisco 3D cylindrical router with crisp opposing arrows on top cap. */
private fun DrawScope.drawCiscoRouterIcon(c: Offset, r: Float, alpha: Float) {
    val rx = r * 1.12f
    val ry = r * 0.56f
    val depth = r * 0.66f
    val topCenter = Offset(c.x, c.y - depth * 0.34f)
    val botCenter = Offset(c.x, topCenter.y + depth)

    // Cylindrical body skirt (side gradient)
    val bodyBrush = Brush.horizontalGradient(
        colors = listOf(
            Color(0xFF0369A1).copy(alpha = alpha),
            Color(0xFF0284C7).copy(alpha = alpha),
            Color(0xFF38BDF8).copy(alpha = alpha),
            Color(0xFF075985).copy(alpha = alpha)
        ),
        startX = c.x - rx,
        endX = c.x + rx
    )
    val bodyPath = Path().apply {
        moveTo(topCenter.x - rx, topCenter.y)
        lineTo(botCenter.x - rx, botCenter.y)
        arcTo(
            rect = androidx.compose.ui.geometry.Rect(
                botCenter.x - rx, botCenter.y - ry,
                botCenter.x + rx, botCenter.y + ry
            ),
            startAngleDegrees = 180f,
            sweepAngleDegrees = -180f,
            forceMoveTo = false
        )
        lineTo(topCenter.x + rx, topCenter.y)
        close()
    }
    drawPath(bodyPath, bodyBrush)
    drawPath(bodyPath, Color(0xFF0C4A6E).copy(alpha = alpha), style = Stroke(width = 1.6f))

    // Top elliptical cap
    val topBrush = Brush.radialGradient(
        colors = listOf(
            Color(0xFF38BDF8).copy(alpha = alpha),
            Color(0xFF0284C7).copy(alpha = alpha),
            Color(0xFF0369A1).copy(alpha = alpha)
        ),
        center = topCenter - Offset(rx * 0.25f, ry * 0.25f),
        radius = rx * 1.4f
    )
    val topTL = Offset(topCenter.x - rx, topCenter.y - ry)
    val topSize = Size(rx * 2f, ry * 2f)
    drawOval(topBrush, topTL, topSize)
    drawOval(Color(0xFFE0F2FE).copy(alpha = 0.65f * alpha), topTL, topSize, style = Stroke(width = 1.2f))

    // 4 Cisco router arrows on elliptical top (2 pointing inward, 2 pointing outward)
    val white = Color.White.copy(alpha = alpha)
    val stroke = maxOf(1.6f, r * 0.1f)
    fun arrowOnTop(angleDeg: Double, inward: Boolean) {
        val rad = Math.toRadians(angleDeg)
        val dx = cos(rad).toFloat()
        val dy = sin(rad).toFloat()
        val outer = Offset(topCenter.x + dx * rx * 0.72f, topCenter.y + dy * ry * 0.72f)
        val inner = Offset(topCenter.x + dx * rx * 0.2f, topCenter.y + dy * ry * 0.2f)
        val head = if (inward) inner else outer
        val tail = if (inward) outer else inner
        drawArrowLine(tail, head, white, stroke, r * 0.17f)
    }
    arrowOnTop(220.0, inward = true)
    arrowOnTop(40.0, inward = true)
    arrowOnTop(140.0, inward = false)
    arrowOnTop(320.0, inward = false)

    // Front status LED
    drawCircle(Color(0xFF4ADE80).copy(alpha = alpha), radius = maxOf(1.8f, r * 0.08f), center = Offset(c.x + rx * 0.45f, botCenter.y + ry * 0.18f))
}

/** Cisco 3D isometric switch (L2 Catalyst 2960 blue, L3 Multilayer teal + star emblem). */
private fun DrawScope.drawCiscoSwitchIcon(c: Offset, r: Float, alpha: Float, isL3: Boolean) {
    val w = r * 2.25f
    val h = if (isL3) r * 1.15f else r * 0.78f
    val skewX = r * 0.42f
    val skewY = r * 0.38f

    val frontTopLeft = Offset(c.x - w / 2f - skewX * 0.22f, c.y - h * 0.2f)
    val fL = frontTopLeft.x
    val fR = frontTopLeft.x + w - skewX * 0.45f
    val fT = frontTopLeft.y
    val fB = frontTopLeft.y + h * 0.72f

    val darkCol = (if (isL3) Color(0xFF0F766E) else Color(0xFF1E3A8A)).copy(alpha = alpha)
    val midCol = (if (isL3) Color(0xFF0D9488) else Color(0xFF1D4ED8)).copy(alpha = alpha)
    val topCol = (if (isL3) Color(0xFF2DD4BF) else Color(0xFF3B82F6)).copy(alpha = alpha)
    val sideCol = (if (isL3) Color(0xFF115E59) else Color(0xFF172554)).copy(alpha = alpha)
    val outline = Color(0xFF0F172A).copy(alpha = 0.5f * alpha)

    // Top parallelogram
    val topPath = Path().apply {
        moveTo(fL, fT)
        lineTo(fL + skewX, fT - skewY)
        lineTo(fR + skewX, fT - skewY)
        lineTo(fR, fT)
        close()
    }
    drawPath(topPath, Brush.linearGradient(listOf(topCol, midCol), Offset(fL, fT - skewY), Offset(fR, fT)))
    drawPath(topPath, outline, style = Stroke(width = 1.4f, join = StrokeJoin.Round))

    // Right side face
    val sidePath = Path().apply {
        moveTo(fR, fT)
        lineTo(fR + skewX, fT - skewY)
        lineTo(fR + skewX, fB - skewY)
        lineTo(fR, fB)
        close()
    }
    drawPath(sidePath, sideCol)
    drawPath(sidePath, outline, style = Stroke(width = 1.4f, join = StrokeJoin.Round))

    // Front bezel
    val frontRectSize = Size(fR - fL, fB - fT)
    drawRect(Brush.verticalGradient(listOf(midCol, darkCol), fT, fB), Offset(fL, fT), frontRectSize)
    drawRect(outline, Offset(fL, fT), frontRectSize, style = Stroke(width = 1.4f))

    // Ethernet port jacks & LEDs along front bezel
    val portCount = 6
    val portW = (frontRectSize.width * 0.68f) / portCount
    val portY = fT + frontRectSize.height * 0.44f
    val portH = frontRectSize.height * 0.34f
    for (i in 0 until portCount) {
        val px = fL + frontRectSize.width * 0.08f + i * portW * 1.12f
        drawRect(Color(0xFF0F172A).copy(alpha = 0.72f * alpha), Offset(px, portY), Size(portW * 0.78f, portH))
        drawCircle(
            color = if (i % 3 == 0) Color(0xFF4ADE80).copy(alpha = alpha) else Color(0xFFFACC15).copy(alpha = 0.9f * alpha),
            radius = maxOf(1.1f, r * 0.045f),
            center = Offset(px + portW * 0.39f, portY - portH * 0.42f)
        )
    }

    // Opposing arrows on top face
    val white = Color.White.copy(alpha = alpha)
    val tCy = fT - skewY * 0.5f
    val tCx = (fL + fR) / 2f + skewX * 0.5f
    val stroke = maxOf(1.4f, r * 0.08f)
    if (isL3) {
        // L3 sunburst circle + 4 radial arrows
        drawCircle(Color(0xFFFDE047).copy(alpha = 0.92f * alpha), radius = r * 0.24f, center = Offset(tCx, tCy))
        drawCircle(darkCol, radius = r * 0.11f, center = Offset(tCx, tCy))
        drawArrowLine(Offset(tCx - r * 0.75f, tCy - r * 0.08f), Offset(tCx - r * 0.25f, tCy - r * 0.08f), white, stroke, r * 0.14f)
        drawArrowLine(Offset(tCx + r * 0.75f, tCy + r * 0.08f), Offset(tCx + r * 0.25f, tCy + r * 0.08f), white, stroke, r * 0.14f)
    } else {
        drawArrowLine(Offset(tCx - r * 0.62f, tCy - skewY * 0.22f), Offset(tCx + r * 0.32f, tCy - skewY * 0.22f), white, stroke, r * 0.15f)
        drawArrowLine(Offset(tCx + r * 0.62f, tCy + skewY * 0.22f), Offset(tCx - r * 0.32f, tCy + skewY * 0.22f), white, stroke, r * 0.15f)
    }
}

/** Sleek 3D Cisco Server tower with drive bays, vents, LEDs, and service accent strip. */
private fun DrawScope.drawCiscoServerIcon(c: Offset, r: Float, alpha: Float, name: String) {
    val w = r * 1.18f
    val h = r * 1.9f
    val skewX = r * 0.36f
    val skewY = r * 0.28f

    val fL = c.x - w * 0.56f
    val fR = fL + w
    val fT = c.y - h * 0.44f
    val fB = fT + h * 0.92f

    val upper = name.uppercase()
    val accent = when {
        "TFTP" in upper || "FTP" in upper -> Color(0xFF0EA5E9)
        "DNS" in upper -> Color(0xFF8B5CF6)
        "DHCP" in upper -> Color(0xFFF59E0B)
        "WEB" in upper || "HTTP" in upper -> Color(0xFF10B981)
        "MAIL" in upper || "SMTP" in upper -> Color(0xFFEC4899)
        else -> Color(0xFF38BDF8)
    }.copy(alpha = alpha)

    // Top face
    val topPath = Path().apply {
        moveTo(fL, fT)
        lineTo(fL + skewX, fT - skewY)
        lineTo(fR + skewX, fT - skewY)
        lineTo(fR, fT)
        close()
    }
    drawPath(topPath, Color(0xFF64748B).copy(alpha = alpha))
    drawPath(topPath, Color(0xFF0F172A).copy(alpha = 0.55f * alpha), style = Stroke(width = 1.3f, join = StrokeJoin.Round))

    // Right side face
    val sidePath = Path().apply {
        moveTo(fR, fT)
        lineTo(fR + skewX, fT - skewY)
        lineTo(fR + skewX, fB - skewY)
        lineTo(fR, fB)
        close()
    }
    drawPath(sidePath, Color(0xFF1E293B).copy(alpha = alpha))
    drawPath(sidePath, Color(0xFF0F172A).copy(alpha = 0.55f * alpha), style = Stroke(width = 1.3f, join = StrokeJoin.Round))

    // Front chassis
    val fSize = Size(fR - fL, fB - fT)
    drawRect(
        Brush.verticalGradient(
            listOf(Color(0xFF334155).copy(alpha = alpha), Color(0xFF0F172A).copy(alpha = alpha)),
            fT, fB
        ),
        Offset(fL, fT), fSize
    )
    drawRect(Color(0xFF0F172A).copy(alpha = 0.7f * alpha), Offset(fL, fT), fSize, style = Stroke(width = 1.4f))

    // Colored service accent bar on top bezel
    drawRect(accent, Offset(fL + 2f, fT + 2f), Size(fSize.width - 4f, maxOf(3f, r * 0.16f)))

    // 3 drive bays with handles
    for (i in 0..2) {
        val by = fT + fSize.height * (0.2f + i * 0.17f)
        val bh = fSize.height * 0.11f
        drawRoundRect(
            Color(0xFF1E293B).copy(alpha = alpha),
            Offset(fL + fSize.width * 0.12f, by),
            Size(fSize.width * 0.76f, bh),
            CornerRadius(2f, 2f)
        )
        drawLine(
            Color(0xFF94A3B8).copy(alpha = alpha),
            Offset(fL + fSize.width * 0.18f, by + bh / 2f),
            Offset(fL + fSize.width * 0.62f, by + bh / 2f),
            strokeWidth = maxOf(1.2f, r * 0.06f),
            cap = StrokeCap.Round
        )
        drawCircle(
            color = if (i == 0) Color(0xFF4ADE80).copy(alpha = alpha) else Color(0xFF38BDF8).copy(alpha = 0.8f * alpha),
            radius = maxOf(1.3f, r * 0.055f),
            center = Offset(fL + fSize.width * 0.78f, by + bh / 2f)
        )
    }

    // Ventilation grille slots at bottom
    for (row in 0..2) {
        val vy = fT + fSize.height * (0.74f + row * 0.065f)
        drawLine(
            Color(0xFF64748B).copy(alpha = 0.75f * alpha),
            Offset(fL + fSize.width * 0.14f, vy),
            Offset(fL + fSize.width * 0.66f, vy),
            strokeWidth = maxOf(1f, r * 0.04f)
        )
    }
    // Power LED bottom-right
    drawCircle(Color(0xFF22C55E).copy(alpha = alpha), radius = maxOf(2f, r * 0.09f), center = Offset(fL + fSize.width * 0.8f, fB - fSize.height * 0.1f))
}

/** Modern desktop PC monitor + stand + keyboard base + glossy screen. */
private fun DrawScope.drawCiscoPcIcon(c: Offset, r: Float, alpha: Float) {
    val mw = r * 1.72f
    val mh = r * 1.18f
    val screenTL = Offset(c.x - mw / 2f, c.y - mh * 0.72f)
    // Outer monitor bezel
    drawRoundRect(
        Brush.verticalGradient(listOf(Color(0xFF475569).copy(alpha = alpha), Color(0xFF1E293B).copy(alpha = alpha)), screenTL.y, screenTL.y + mh),
        screenTL, Size(mw, mh), CornerRadius(r * 0.18f, r * 0.18f)
    )
    drawRoundRect(Color(0xFF0F172A).copy(alpha = 0.65f * alpha), screenTL, Size(mw, mh), CornerRadius(r * 0.18f, r * 0.18f), style = Stroke(width = 1.4f))

    // Inner glossy blue LCD screen
    val pad = maxOf(2.5f, r * 0.14f)
    val lcdTL = screenTL + Offset(pad, pad)
    val lcdSize = Size(mw - pad * 2f, mh - pad * 2.2f)
    drawRoundRect(
        Brush.linearGradient(
            listOf(Color(0xFF0EA5E9).copy(alpha = alpha), Color(0xFF1D4ED8).copy(alpha = alpha)),
            lcdTL, lcdTL + Offset(lcdSize.width, lcdSize.height)
        ),
        lcdTL, lcdSize, CornerRadius(r * 0.09f, r * 0.09f)
    )
    // Subtle diagonal glass highlight
    val sheen = Path().apply {
        moveTo(lcdTL.x, lcdTL.y)
        lineTo(lcdTL.x + lcdSize.width * 0.6f, lcdTL.y)
        lineTo(lcdTL.x + lcdSize.width * 0.25f, lcdTL.y + lcdSize.height)
        lineTo(lcdTL.x, lcdTL.y + lcdSize.height)
        close()
    }
    drawPath(sheen, Color.White.copy(alpha = 0.18f * alpha))

    // Green power LED on bottom bezel
    drawCircle(Color(0xFF4ADE80).copy(alpha = alpha), radius = maxOf(1.2f, r * 0.055f), center = Offset(screenTL.x + mw - pad * 1.4f, screenTL.y + mh - pad * 0.55f))

    // Neck & desk base
    val neckTop = screenTL.y + mh
    val baseY = neckTop + r * 0.34f
    drawRect(Color(0xFF334155).copy(alpha = alpha), Offset(c.x - r * 0.22f, neckTop), Size(r * 0.44f, r * 0.32f))
    val kb = Path().apply {
        moveTo(c.x - r * 0.85f, baseY)
        lineTo(c.x + r * 0.85f, baseY)
        lineTo(c.x + r * 1.02f, baseY + r * 0.28f)
        lineTo(c.x - r * 1.02f, baseY + r * 0.28f)
        close()
    }
    drawPath(kb, Color(0xFF64748B).copy(alpha = alpha))
    drawPath(kb, Color(0xFF1E293B).copy(alpha = 0.6f * alpha), style = Stroke(width = 1.2f, join = StrokeJoin.Round))
    drawLine(Color(0xFFCBD5E1).copy(alpha = alpha), Offset(c.x - r * 0.68f, baseY + r * 0.13f), Offset(c.x + r * 0.68f, baseY + r * 0.13f), strokeWidth = 1.2f)
}

/** Slim modern laptop silhouette. */
private fun DrawScope.drawCiscoLaptopIcon(c: Offset, r: Float, alpha: Float) {
    val mw = r * 1.65f
    val mh = r * 1.0f
    val screenTL = Offset(c.x - mw / 2f, c.y - mh * 0.78f)
    drawRoundRect(Color(0xFF334155).copy(alpha = alpha), screenTL, Size(mw, mh), CornerRadius(r * 0.16f, r * 0.16f))
    val pad = maxOf(2.2f, r * 0.12f)
    drawRoundRect(
        Brush.linearGradient(
            listOf(Color(0xFF38BDF8).copy(alpha = alpha), Color(0xFF2563EB).copy(alpha = alpha)),
            screenTL, screenTL + Offset(mw, mh)
        ),
        screenTL + Offset(pad, pad), Size(mw - pad * 2f, mh - pad * 2f), CornerRadius(r * 0.08f, r * 0.08f)
    )
    // Open keyboard deck
    val deckTop = screenTL.y + mh
    val deck = Path().apply {
        moveTo(screenTL.x, deckTop)
        lineTo(screenTL.x + mw, deckTop)
        lineTo(c.x + r * 1.15f, deckTop + r * 0.42f)
        lineTo(c.x - r * 1.15f, deckTop + r * 0.42f)
        close()
    }
    drawPath(deck, Brush.verticalGradient(listOf(Color(0xFF94A3B8).copy(alpha = alpha), Color(0xFF475569).copy(alpha = alpha)), deckTop, deckTop + r * 0.42f))
    drawPath(deck, Color(0xFF1E293B).copy(alpha = 0.6f * alpha), style = Stroke(width = 1.2f, join = StrokeJoin.Round))
    drawLine(Color(0xFFE2E8F0).copy(alpha = alpha), Offset(c.x - r * 0.25f, deckTop + r * 0.29f), Offset(c.x + r * 0.25f, deckTop + r * 0.29f), strokeWidth = 1.4f, cap = StrokeCap.Round)
}

/** Wireless router / AP with dual antennas and radiating signal arcs. */
private fun DrawScope.drawCiscoWirelessIcon(c: Offset, r: Float, alpha: Float, isRouter: Boolean) {
    val w = r * 1.95f
    val h = r * 0.72f
    val tl = Offset(c.x - w / 2f, c.y + r * 0.05f)
    val baseColor = if (isRouter) Color(0xFF0F766E) else Color(0xFF0284C7)
    // Dual antennas
    drawLine(Color(0xFF1E293B).copy(alpha = alpha), Offset(tl.x + w * 0.22f, tl.y + 2f), Offset(tl.x + w * 0.14f, tl.y - r * 0.75f), strokeWidth = maxOf(2f, r * 0.11f), cap = StrokeCap.Round)
    drawLine(Color(0xFF1E293B).copy(alpha = alpha), Offset(tl.x + w * 0.78f, tl.y + 2f), Offset(tl.x + w * 0.86f, tl.y - r * 0.75f), strokeWidth = maxOf(2f, r * 0.11f), cap = StrokeCap.Round)
    // Signal arcs above center
    for (ring in 1..2) {
        val sr = r * (0.28f + ring * 0.24f)
        drawArc(
            color = baseColor.copy(alpha = (0.85f - ring * 0.22f) * alpha),
            startAngle = 215f,
            sweepAngle = 110f,
            useCenter = false,
            topLeft = Offset(c.x - sr, tl.y - sr * 0.9f),
            size = Size(sr * 2f, sr * 2f),
            style = Stroke(width = maxOf(1.5f, r * 0.09f), cap = StrokeCap.Round)
        )
    }
    // Rounded chassis
    drawRoundRect(
        Brush.verticalGradient(listOf(baseColor.copy(alpha = alpha), Color(0xFF0F172A).copy(alpha = 0.85f * alpha)), tl.y, tl.y + h),
        tl, Size(w, h), CornerRadius(r * 0.25f, r * 0.25f)
    )
    for (i in 0..3) {
        drawCircle(
            if (i == 0) Color(0xFF4ADE80).copy(alpha = alpha) else Color(0xFF38BDF8).copy(alpha = alpha),
            radius = maxOf(1.5f, r * 0.07f),
            center = Offset(tl.x + w * (0.22f + i * 0.16f), tl.y + h * 0.52f)
        )
    }
}

/** 3D isometric Cisco Wireless LAN Controller (WLC-3504 / 2504) with signal waves & controller ports. */
private fun DrawScope.drawCiscoWlcIcon(c: Offset, r: Float, alpha: Float) {
    val w = r * 2.25f
    val h = r * 0.92f
    val skewX = r * 0.42f
    val skewY = r * 0.38f

    val fL = c.x - w / 2f - skewX * 0.22f
    val fR = fL + w - skewX * 0.45f
    val fT = c.y - h * 0.16f
    val fB = fT + h * 0.78f

    val darkCol = Color(0xFF0E7490).copy(alpha = alpha)
    val midCol = Color(0xFF0891B2).copy(alpha = alpha)
    val topCol = Color(0xFF22D3EE).copy(alpha = alpha)
    val sideCol = Color(0xFF155E75).copy(alpha = alpha)
    val outline = Color(0xFF0F172A).copy(alpha = 0.52f * alpha)

    // Subtle wireless signal arcs rising above the controller
    val arcCenter = Offset((fL + fR) / 2f + skewX * 0.45f, fT - skewY * 0.95f)
    for (ring in 1..2) {
        val sr = r * (0.24f + ring * 0.22f)
        drawArc(
            color = Color(0xFF0284C7).copy(alpha = (0.85f - ring * 0.22f) * alpha),
            startAngle = 215f,
            sweepAngle = 110f,
            useCenter = false,
            topLeft = Offset(arcCenter.x - sr, arcCenter.y - sr * 0.55f),
            size = Size(sr * 2f, sr * 2f),
            style = Stroke(width = maxOf(1.5f, r * 0.085f), cap = StrokeCap.Round)
        )
    }

    // Top parallelogram
    val topPath = Path().apply {
        moveTo(fL, fT)
        lineTo(fL + skewX, fT - skewY)
        lineTo(fR + skewX, fT - skewY)
        lineTo(fR, fT)
        close()
    }
    drawPath(topPath, Brush.linearGradient(listOf(topCol, midCol), Offset(fL, fT - skewY), Offset(fR, fT)))
    drawPath(topPath, outline, style = Stroke(width = 1.4f, join = StrokeJoin.Round))

    // Right side face
    val sidePath = Path().apply {
        moveTo(fR, fT)
        lineTo(fR + skewX, fT - skewY)
        lineTo(fR + skewX, fB - skewY)
        lineTo(fR, fB)
        close()
    }
    drawPath(sidePath, sideCol)
    drawPath(sidePath, outline, style = Stroke(width = 1.4f, join = StrokeJoin.Round))

    // Front bezel
    val frontSize = Size(fR - fL, fB - fT)
    drawRect(Brush.verticalGradient(listOf(midCol, darkCol), fT, fB), Offset(fL, fT), frontSize)
    drawRect(outline, Offset(fL, fT), frontSize, style = Stroke(width = 1.4f))

    // Mgmt + 4 GigE ports + status LEDs
    val portCount = 5
    val portW = (frontSize.width * 0.56f) / portCount
    val portY = fT + frontSize.height * 0.42f
    val portH = frontSize.height * 0.36f
    for (i in 0 until portCount) {
        val px = fL + frontSize.width * 0.08f + i * portW * 1.15f
        drawRect(Color(0xFF0F172A).copy(alpha = 0.72f * alpha), Offset(px, portY), Size(portW * 0.78f, portH))
        drawCircle(
            color = if (i == 0) Color(0xFF4ADE80).copy(alpha = alpha) else Color(0xFFBAE6FD).copy(alpha = 0.9f * alpha),
            radius = maxOf(1.1f, r * 0.045f),
            center = Offset(px + portW * 0.39f, portY - portH * 0.4f)
        )
    }
    // Dual status LEDs on right bezel (Power & Alarm)
    drawCircle(Color(0xFF4ADE80).copy(alpha = alpha), radius = maxOf(1.5f, r * 0.06f), center = Offset(fR - frontSize.width * 0.14f, fT + frontSize.height * 0.36f))
    drawCircle(Color(0xFF38BDF8).copy(alpha = alpha), radius = maxOf(1.5f, r * 0.06f), center = Offset(fR - frontSize.width * 0.14f, fT + frontSize.height * 0.68f))

    // Opposing Wi-Fi arrows / broadcast dot on top face
    val tCx = (fL + fR) / 2f + skewX * 0.5f
    val tCy = fT - skewY * 0.5f
    val white = Color.White.copy(alpha = alpha)
    val stroke = maxOf(1.3f, r * 0.075f)
    drawCircle(white, radius = maxOf(1.8f, r * 0.09f), center = Offset(tCx, tCy))
    for (dxSign in listOf(-1f, 1f)) {
        val startAngle = if (dxSign < 0f) 138f else -42f
        drawArc(
            color = white,
            startAngle = startAngle,
            sweepAngle = 84f,
            useCenter = false,
            topLeft = Offset(tCx - r * 0.34f, tCy - r * 0.18f),
            size = Size(r * 0.68f, r * 0.36f),
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
        drawArc(
            color = white.copy(alpha = 0.85f * alpha),
            startAngle = startAngle,
            sweepAngle = 84f,
            useCenter = false,
            topLeft = Offset(tCx - r * 0.58f, tCy - r * 0.28f),
            size = Size(r * 1.16f, r * 0.56f),
            style = Stroke(width = stroke * 0.85f, cap = StrokeCap.Round)
        )
    }
}

/** Brick-wall Cisco Firewall icon. */
private fun DrawScope.drawCiscoFirewallIcon(c: Offset, r: Float, alpha: Float) {
    val w = r * 1.95f
    val h = r * 1.45f
    val tl = Offset(c.x - w / 2f, c.y - h / 2f)
    drawRoundRect(
        Brush.verticalGradient(listOf(Color(0xFFEF4444).copy(alpha = alpha), Color(0xFF991B1B).copy(alpha = alpha)), tl.y, tl.y + h),
        tl, Size(w, h), CornerRadius(r * 0.18f, r * 0.18f)
    )
    val mortar = Color(0xFFFEE2E2).copy(alpha = 0.72f * alpha)
    for (row in 1..2) {
        val ry = tl.y + h * row / 3f
        drawLine(mortar, Offset(tl.x, ry), Offset(tl.x + w, ry), strokeWidth = 1.6f)
    }
    drawLine(mortar, Offset(c.x, tl.y), Offset(c.x, tl.y + h / 3f), strokeWidth = 1.6f)
    drawLine(mortar, Offset(tl.x + w * 0.3f, tl.y + h / 3f), Offset(tl.x + w * 0.3f, tl.y + h * 2f / 3f), strokeWidth = 1.6f)
    drawLine(mortar, Offset(tl.x + w * 0.7f, tl.y + h / 3f), Offset(tl.x + w * 0.7f, tl.y + h * 2f / 3f), strokeWidth = 1.6f)
    drawLine(mortar, Offset(c.x, tl.y + h * 2f / 3f), Offset(c.x, tl.y + h), strokeWidth = 1.6f)
    drawRoundRect(Color(0xFF450A0A).copy(alpha = 0.6f * alpha), tl, Size(w, h), CornerRadius(r * 0.18f, r * 0.18f), style = Stroke(width = 1.5f))
}

/** Multi-puff enterprise cloud icon. */
private fun DrawScope.drawCiscoCloudIcon(c: Offset, r: Float, alpha: Float) {
    val fill = Brush.verticalGradient(
        listOf(Color(0xFFF0F9FF).copy(alpha = alpha), Color(0xFFBAE6FD).copy(alpha = alpha)),
        c.y - r * 0.85f, c.y + r * 0.85f
    )
    val edge = Color(0xFF0284C7).copy(alpha = alpha)
    drawCircle(fill, r * 0.65f, c + Offset(-r * 0.56f, r * 0.14f))
    drawCircle(fill, r * 0.82f, c + Offset(0f, -r * 0.18f))
    drawCircle(fill, r * 0.62f, c + Offset(r * 0.58f, r * 0.14f))
    drawRoundRect(fill, Offset(c.x - r * 0.96f, c.y - r * 0.08f), Size(r * 1.92f, r * 0.86f), CornerRadius(r * 0.42f, r * 0.42f))
    drawRoundRect(edge, Offset(c.x - r * 1.15f, c.y - r * 0.35f), Size(r * 2.3f, r * 1.12f), CornerRadius(r * 0.56f, r * 0.56f), style = Stroke(width = 1.6f))
}

private fun DrawScope.drawCiscoHubIcon(c: Offset, r: Float, alpha: Float) {
    val w = r * 2.1f
    val h = r * 0.9f
    val tl = Offset(c.x - w / 2f, c.y - h / 2f)
    drawRoundRect(Color(0xFF475569).copy(alpha = alpha), tl, Size(w, h), CornerRadius(r * 0.18f, r * 0.18f))
    drawRoundRect(Color(0xFF0F172A).copy(alpha = 0.6f * alpha), tl, Size(w, h), CornerRadius(r * 0.18f, r * 0.18f), style = Stroke(width = 1.4f))
    drawArrowLine(Offset(c.x - w * 0.35f, c.y), Offset(c.x + w * 0.35f, c.y), Color.White.copy(alpha = alpha), maxOf(1.6f, r * 0.1f), r * 0.18f)
    drawArrowLine(Offset(c.x + w * 0.35f, c.y), Offset(c.x - w * 0.35f, c.y), Color.White.copy(alpha = alpha), maxOf(1.6f, r * 0.1f), r * 0.18f)
}

private fun DrawScope.drawCiscoPhoneIcon(c: Offset, r: Float, alpha: Float) {
    val w = r * 1.6f
    val h = r * 1.3f
    val tl = Offset(c.x - w / 2f, c.y - h / 2f)
    drawRoundRect(Color(0xFF1E293B).copy(alpha = alpha), tl, Size(w, h), CornerRadius(r * 0.2f, r * 0.2f))
    drawRoundRect(Color(0xFF38BDF8).copy(alpha = alpha), tl + Offset(r * 0.25f, r * 0.22f), Size(w - r * 0.5f, h * 0.35f), CornerRadius(2f, 2f))
    for (row in 0..1) for (col in 0..2) {
        drawCircle(Color(0xFFCBD5E1).copy(alpha = alpha), maxOf(1.3f, r * 0.065f), Offset(tl.x + w * (0.3f + col * 0.2f), tl.y + h * (0.7f + row * 0.14f)))
    }
}

private fun DrawScope.drawCiscoPrinterIcon(c: Offset, r: Float, alpha: Float) {
    val w = r * 1.75f
    val h = r * 1.0f
    // Top paper sheet
    drawRect(Color.White.copy(alpha = alpha), Offset(c.x - w * 0.3f, c.y - r * 0.85f), Size(w * 0.6f, r * 0.5f))
    drawRect(Color(0xFF94A3B8).copy(alpha = alpha), Offset(c.x - w * 0.3f, c.y - r * 0.85f), Size(w * 0.6f, r * 0.5f), style = Stroke(width = 1.2f))
    // Printer body
    drawRoundRect(Color(0xFF475569).copy(alpha = alpha), Offset(c.x - w / 2f, c.y - r * 0.35f), Size(w, h), CornerRadius(r * 0.16f, r * 0.16f))
    drawRect(Color(0xFF0F172A).copy(alpha = alpha), Offset(c.x - w * 0.34f, c.y + r * 0.22f), Size(w * 0.68f, r * 0.24f))
    drawCircle(Color(0xFF4ADE80).copy(alpha = alpha), maxOf(1.6f, r * 0.08f), Offset(c.x + w * 0.32f, c.y - r * 0.08f))
}

private fun DrawScope.drawCiscoTabletIcon(c: Offset, r: Float, alpha: Float) {
    val w = r * 1.5f
    val h = r * 1.92f
    val tl = Offset(c.x - w / 2f, c.y - h / 2f)
    drawRoundRect(Color(0xFF1E293B).copy(alpha = alpha), tl, Size(w, h), CornerRadius(r * 0.22f, r * 0.22f))
    drawRoundRect(Color(0xFF0F172A).copy(alpha = 0.7f * alpha), tl, Size(w, h), CornerRadius(r * 0.22f, r * 0.22f), style = Stroke(width = 1.4f))
    val pad = maxOf(2.6f, r * 0.14f)
    drawRoundRect(
        Brush.linearGradient(
            listOf(Color(0xFF38BDF8).copy(alpha = alpha), Color(0xFF2563EB).copy(alpha = alpha)),
            tl, tl + Offset(w, h)
        ),
        tl + Offset(pad, pad),
        Size(w - pad * 2f, h - pad * 2.5f),
        CornerRadius(r * 0.1f, r * 0.1f)
    )
    drawCircle(Color(0xFFCBD5E1).copy(alpha = alpha), radius = maxOf(1.5f, r * 0.065f), center = Offset(c.x, tl.y + h - pad * 0.9f))
}

private fun DrawScope.drawCiscoSmartphoneIcon(c: Offset, r: Float, alpha: Float) {
    val w = r * 1.02f
    val h = r * 1.88f
    val tl = Offset(c.x - w / 2f, c.y - h / 2f)
    drawRoundRect(Color(0xFF0F172A).copy(alpha = alpha), tl, Size(w, h), CornerRadius(r * 0.22f, r * 0.22f))
    val pad = maxOf(2f, r * 0.12f)
    drawRoundRect(
        Brush.verticalGradient(
            listOf(Color(0xFF0EA5E9).copy(alpha = alpha), Color(0xFF1D4ED8).copy(alpha = alpha)),
            tl.y, tl.y + h
        ),
        tl + Offset(pad, pad * 1.3f),
        Size(w - pad * 2f, h - pad * 2.8f),
        CornerRadius(r * 0.1f, r * 0.1f)
    )
    drawLine(Color(0xFF94A3B8).copy(alpha = alpha), Offset(c.x - r * 0.16f, tl.y + pad * 0.65f), Offset(c.x + r * 0.16f, tl.y + pad * 0.65f), strokeWidth = 1.4f, cap = StrokeCap.Round)
    drawCircle(Color(0xFFE2E8F0).copy(alpha = alpha), radius = maxOf(1.3f, r * 0.055f), center = Offset(c.x, tl.y + h - pad * 0.75f))
}

private fun DrawScope.drawCiscoModemIcon(c: Offset, r: Float, alpha: Float) {
    val w = r * 2.0f
    val h = r * 0.88f
    val tl = Offset(c.x - w / 2f, c.y - h / 2f)
    drawRoundRect(
        Brush.verticalGradient(listOf(Color(0xFF475569).copy(alpha = alpha), Color(0xFF1E293B).copy(alpha = alpha)), tl.y, tl.y + h),
        tl, Size(w, h), CornerRadius(r * 0.2f, r * 0.2f)
    )
    drawRoundRect(Color(0xFF0F172A).copy(alpha = 0.65f * alpha), tl, Size(w, h), CornerRadius(r * 0.2f, r * 0.2f), style = Stroke(width = 1.4f))
    for (i in 0..3) {
        drawCircle(
            color = if (i < 2) Color(0xFF4ADE80).copy(alpha = alpha) else Color(0xFF38BDF8).copy(alpha = alpha),
            radius = maxOf(1.8f, r * 0.08f),
            center = Offset(tl.x + w * (0.22f + i * 0.18f), c.y)
        )
    }
}

private fun DrawScope.drawGenericCiscoIcon(c: Offset, r: Float, alpha: Float) {
    val tl = Offset(c.x - r, c.y - r * 0.72f)
    drawRoundRect(Color(0xFF64748B).copy(alpha = alpha), tl, Size(r * 2f, r * 1.44f), CornerRadius(r * 0.24f, r * 0.24f))
    drawCircle(Color.White.copy(alpha = alpha), radius = r * 0.28f, center = c)
}

/** Compact, crisp jack-strip glyph for passive Patch Panels so cable junctions stay recognizable. */
private fun DrawScope.drawPassiveCablingIcon(c: Offset, r: Float, alpha: Float) {
    val w = r * 1.66f
    val h = r * 0.98f
    val tl = Offset(c.x - w / 2f, c.y - h / 2f)
    drawRoundRect(
        color = Color(0xFFE2E8F0).copy(alpha = alpha * 0.96f),
        topLeft = tl,
        size = Size(w, h),
        cornerRadius = CornerRadius(r * 0.18f, r * 0.18f)
    )
    drawRoundRect(
        color = Color(0xFF334155).copy(alpha = alpha * 0.92f),
        topLeft = tl,
        size = Size(w, h),
        cornerRadius = CornerRadius(r * 0.18f, r * 0.18f),
        style = Stroke(width = maxOf(1.2f, r * 0.08f))
    )
    val portCount = 4
    val gap = w * 0.07f
    val portW = (w - gap * (portCount + 1)) / portCount
    val portH = h * 0.44f
    val portY = c.y - portH / 2f
    for (i in 0 until portCount) {
        val px = tl.x + gap + i * (portW + gap)
        drawRoundRect(
            color = Color(0xFF1E293B).copy(alpha = alpha * 0.9f),
            topLeft = Offset(px, portY),
            size = Size(portW, portH),
            cornerRadius = CornerRadius(1.2f, 1.2f)
        )
    }
}

/** Compact wall-plate dual-jack icon for Wall Mount outlets. */
private fun DrawScope.drawWallMountIcon(c: Offset, r: Float, alpha: Float) {
    val w = r * 1.34f
    val h = r * 1.24f
    val tl = Offset(c.x - w / 2f, c.y - h / 2f)
    drawRoundRect(Color(0xFFF1F5F9).copy(alpha = alpha * 0.96f), tl, Size(w, h), CornerRadius(r * 0.2f, r * 0.2f))
    drawRoundRect(Color(0xFF334155).copy(alpha = alpha * 0.92f), tl, Size(w, h), CornerRadius(r * 0.2f, r * 0.2f), style = Stroke(width = maxOf(1.2f, r * 0.08f)))
    val jackW = w * 0.24f
    val jackH = h * 0.34f
    drawRoundRect(Color(0xFF1E293B).copy(alpha = alpha * 0.9f), Offset(c.x - jackW - w * 0.06f, c.y - jackH / 2f), Size(jackW, jackH), CornerRadius(1.4f, 1.4f))
    drawRoundRect(Color(0xFF1E293B).copy(alpha = alpha * 0.9f), Offset(c.x + w * 0.06f, c.y - jackH / 2f), Size(jackW, jackH), CornerRadius(1.4f, 1.4f))
    drawCircle(Color(0xFF475569).copy(alpha = alpha * 0.8f), radius = maxOf(1.0f, r * 0.055f), center = Offset(c.x, tl.y + h * 0.16f))
    drawCircle(Color(0xFF475569).copy(alpha = alpha * 0.8f), radius = maxOf(1.0f, r * 0.055f), center = Offset(c.x, tl.y + h * 0.84f))
}

/** Rack-mounted Power Distribution Unit (PDU) bar with outlets & power LED. */
private fun DrawScope.drawPowerDistributionIcon(c: Offset, r: Float, alpha: Float) {
    val w = r * 2.3f
    val h = r * 0.86f
    val tl = Offset(c.x - w / 2f, c.y - h / 2f)
    drawRoundRect(Color(0xFF1E293B).copy(alpha = alpha), tl, Size(w, h), CornerRadius(r * 0.16f, r * 0.16f))
    drawRoundRect(Color(0xFF475569).copy(alpha = alpha), tl, Size(w, h), CornerRadius(r * 0.16f, r * 0.16f), style = Stroke(width = 1.2f))
    // 4 outlet receptacles
    val slotW = w * 0.11f
    val slotH = h * 0.44f
    for (i in 0..3) {
        val ox = tl.x + w * (0.14f + i * 0.18f)
        drawRoundRect(Color(0xFF0F172A).copy(alpha = alpha), Offset(ox, c.y - slotH / 2f), Size(slotW, slotH), CornerRadius(1.5f, 1.5f))
        drawCircle(Color(0xFF94A3B8).copy(alpha = alpha), radius = maxOf(1f, r * 0.045f), center = Offset(ox + slotW / 2f, c.y))
    }
    // Amber/green status LEDs
    drawCircle(Color(0xFF22C55E).copy(alpha = alpha), radius = maxOf(1.6f, r * 0.08f), center = Offset(tl.x + w * 0.89f, c.y))
}

/** Compact Copper/Fiber media converter or coaxial splitter bridge. */
private fun DrawScope.drawMediaConverterIcon(c: Offset, r: Float, alpha: Float) {
    val w = r * 1.85f
    val h = r * 1.08f
    val tl = Offset(c.x - w / 2f, c.y - h / 2f)
    drawRoundRect(Color(0xFF0F766E).copy(alpha = alpha), tl, Size(w, h), CornerRadius(r * 0.2f, r * 0.2f))
    drawRoundRect(Color(0xFF0F172A).copy(alpha = 0.55f * alpha), tl, Size(w, h), CornerRadius(r * 0.2f, r * 0.2f), style = Stroke(width = 1.2f))
    drawArrowLine(Offset(c.x - w * 0.34f, c.y - h * 0.12f), Offset(c.x + w * 0.34f, c.y - h * 0.12f), Color.White.copy(alpha = alpha), maxOf(1.3f, r * 0.08f), r * 0.14f)
    drawCircle(Color(0xFFF59E0B).copy(alpha = alpha), radius = maxOf(1.6f, r * 0.08f), center = Offset(c.x - w * 0.24f, c.y + h * 0.24f))
    drawCircle(Color(0xFF4ADE80).copy(alpha = alpha), radius = maxOf(1.6f, r * 0.08f), center = Offset(c.x + w * 0.24f, c.y + h * 0.24f))
}

/** Sleek Smart TV / display icon. */
private fun DrawScope.drawSmartTvIcon(c: Offset, r: Float, alpha: Float) {
    val w = r * 2.2f
    val h = r * 1.28f
    val tl = Offset(c.x - w / 2f, c.y - h * 0.62f)
    drawRoundRect(Color(0xFF0F172A).copy(alpha = alpha), tl, Size(w, h), CornerRadius(r * 0.12f, r * 0.12f))
    val pad = maxOf(2.2f, r * 0.12f)
    drawRoundRect(
        Brush.linearGradient(listOf(Color(0xFF38BDF8).copy(alpha = alpha), Color(0xFF4F46E5).copy(alpha = alpha)), tl, tl + Offset(w, h)),
        tl + Offset(pad, pad),
        Size(w - pad * 2f, h - pad * 2f),
        CornerRadius(r * 0.06f, r * 0.06f)
    )
    val baseY = tl.y + h
    drawLine(Color(0xFF334155).copy(alpha = alpha), Offset(c.x, baseY), Offset(c.x, baseY + r * 0.28f), strokeWidth = maxOf(2.2f, r * 0.13f))
    drawLine(Color(0xFF334155).copy(alpha = alpha), Offset(c.x - r * 0.56f, baseY + r * 0.28f), Offset(c.x + r * 0.56f, baseY + r * 0.28f), strokeWidth = maxOf(2.2f, r * 0.12f), cap = StrokeCap.Round)
}

/** Security IP camera / webcam icon. */
private fun DrawScope.drawIpCameraIcon(c: Offset, r: Float, alpha: Float) {
    // Dome/camera body
    drawCircle(Color(0xFF334155).copy(alpha = alpha), radius = r * 0.72f, center = Offset(c.x, c.y - r * 0.08f))
    drawCircle(Color(0xFFE2E8F0).copy(alpha = alpha), radius = r * 0.54f, center = Offset(c.x, c.y - r * 0.08f))
    drawCircle(Color(0xFF0F172A).copy(alpha = alpha), radius = r * 0.34f, center = Offset(c.x, c.y - r * 0.08f))
    drawCircle(Color(0xFF38BDF8).copy(alpha = alpha), radius = r * 0.14f, center = Offset(c.x - r * 0.09f, c.y - r * 0.17f))
    drawCircle(Color(0xFFEF4444).copy(alpha = alpha), radius = maxOf(1.6f, r * 0.085f), center = Offset(c.x + r * 0.44f, c.y - r * 0.48f))
    // Base bracket
    drawRoundRect(Color(0xFF475569).copy(alpha = alpha), Offset(c.x - r * 0.52f, c.y + r * 0.62f), Size(r * 1.04f, r * 0.26f), CornerRadius(r * 0.1f, r * 0.1f))
}

/** Cellular tower with radiating signal arcs. */
private fun DrawScope.drawCellTowerIcon(c: Offset, r: Float, alpha: Float) {
    val top = Offset(c.x, c.y - r * 0.85f)
    val bl = Offset(c.x - r * 0.62f, c.y + r * 0.96f)
    val br = Offset(c.x + r * 0.62f, c.y + r * 0.96f)
    val towerColor = Color(0xFF334155).copy(alpha = alpha)
    drawLine(towerColor, top, bl, strokeWidth = maxOf(2f, r * 0.1f), cap = StrokeCap.Round)
    drawLine(towerColor, top, br, strokeWidth = maxOf(2f, r * 0.1f), cap = StrokeCap.Round)
    drawLine(towerColor, Offset(c.x - r * 0.3f, c.y + r * 0.05f), Offset(c.x + r * 0.3f, c.y + r * 0.05f), strokeWidth = maxOf(1.5f, r * 0.08f))
    drawLine(towerColor, Offset(c.x - r * 0.46f, c.y + r * 0.5f), Offset(c.x + r * 0.46f, c.y + r * 0.5f), strokeWidth = maxOf(1.5f, r * 0.08f))
    drawCircle(Color(0xFF0284C7).copy(alpha = alpha), radius = r * 0.16f, center = top)
    for (ring in 1..2) {
        val sr = r * (0.28f + ring * 0.22f)
        drawArc(
            color = Color(0xFF0EA5E9).copy(alpha = (0.85f - ring * 0.22f) * alpha),
            startAngle = 140f,
            sweepAngle = 70f,
            useCenter = false,
            topLeft = Offset(top.x - sr, top.y - sr),
            size = Size(sr * 2f, sr * 2f),
            style = Stroke(width = maxOf(1.4f, r * 0.08f), cap = StrokeCap.Round)
        )
        drawArc(
            color = Color(0xFF0EA5E9).copy(alpha = (0.85f - ring * 0.22f) * alpha),
            startAngle = -30f,
            sweepAngle = 70f,
            useCenter = false,
            topLeft = Offset(top.x - sr, top.y - sr),
            size = Size(sr * 2f, sr * 2f),
            style = Stroke(width = maxOf(1.4f, r * 0.08f), cap = StrokeCap.Round)
        )
    }
}

/** SDN Network Controller / Home Gateway appliance with connected node emblem. */
private fun DrawScope.drawControllerIcon(c: Offset, r: Float, alpha: Float) {
    val w = r * 2.1f
    val h = r * 1.48f
    val tl = Offset(c.x - w / 2f, c.y - h / 2f)
    drawRoundRect(
        Brush.verticalGradient(listOf(Color(0xFF4F46E5).copy(alpha = alpha), Color(0xFF312E81).copy(alpha = alpha)), tl.y, tl.y + h),
        tl, Size(w, h), CornerRadius(r * 0.26f, r * 0.26f)
    )
    drawRoundRect(Color(0xFF1E1B4B).copy(alpha = 0.6f * alpha), tl, Size(w, h), CornerRadius(r * 0.26f, r * 0.26f), style = Stroke(width = 1.4f))
    val hub = Offset(c.x, c.y - r * 0.08f)
    val n1 = Offset(c.x - r * 0.48f, c.y + r * 0.26f)
    val n2 = Offset(c.x + r * 0.48f, c.y + r * 0.26f)
    val n3 = Offset(c.x, c.y - r * 0.42f)
    val white = Color.White.copy(alpha = alpha)
    drawLine(white.copy(alpha = 0.8f * alpha), hub, n1, strokeWidth = maxOf(1.4f, r * 0.07f))
    drawLine(white.copy(alpha = 0.8f * alpha), hub, n2, strokeWidth = maxOf(1.4f, r * 0.07f))
    drawLine(white.copy(alpha = 0.8f * alpha), hub, n3, strokeWidth = maxOf(1.4f, r * 0.07f))
    drawCircle(Color(0xFF38BDF8).copy(alpha = alpha), radius = r * 0.16f, center = hub)
    drawCircle(white, radius = r * 0.12f, center = n1)
    drawCircle(white, radius = r * 0.12f, center = n2)
    drawCircle(white, radius = r * 0.12f, center = n3)
}

/** Smart IoT node / sensor / MCU board icon with glowing green core & pins. */
private fun DrawScope.drawIotNodeIcon(c: Offset, r: Float, alpha: Float) {
    val s = r * 1.46f
    val tl = Offset(c.x - s / 2f, c.y - s / 2f)
    val pinColor = Color(0xFF64748B).copy(alpha = alpha)
    val pinW = maxOf(1.6f, r * 0.11f)
    for (i in -1..1) {
        val off = i * r * 0.38f
        drawLine(pinColor, Offset(c.x + off, tl.y - r * 0.22f), Offset(c.x + off, tl.y + r * 0.05f), strokeWidth = pinW, cap = StrokeCap.Round)
        drawLine(pinColor, Offset(c.x + off, tl.y + s - r * 0.05f), Offset(c.x + off, tl.y + s + r * 0.22f), strokeWidth = pinW, cap = StrokeCap.Round)
        drawLine(pinColor, Offset(tl.x - r * 0.22f, c.y + off), Offset(tl.x + r * 0.05f, c.y + off), strokeWidth = pinW, cap = StrokeCap.Round)
        drawLine(pinColor, Offset(tl.x + s - r * 0.05f, c.y + off), Offset(tl.x + s + r * 0.22f, c.y + off), strokeWidth = pinW, cap = StrokeCap.Round)
    }
    drawRoundRect(
        Brush.verticalGradient(listOf(Color(0xFF10B981).copy(alpha = alpha), Color(0xFF047857).copy(alpha = alpha)), tl.y, tl.y + s),
        tl, Size(s, s), CornerRadius(r * 0.24f, r * 0.24f)
    )
    drawRoundRect(Color(0xFF064E3B).copy(alpha = 0.6f * alpha), tl, Size(s, s), CornerRadius(r * 0.24f, r * 0.24f), style = Stroke(width = 1.2f))
    drawCircle(Color.White.copy(alpha = 0.9f * alpha), radius = r * 0.28f, center = c)
    drawCircle(Color(0xFF059669).copy(alpha = alpha), radius = r * 0.14f, center = c)
}

private fun DrawScope.drawArrowLine(
    start: Offset,
    end: Offset,
    color: Color,
    strokeWidth: Float,
    headLen: Float
) {
    drawLine(color, start, end, strokeWidth = strokeWidth, cap = StrokeCap.Round)
    val dx = end.x - start.x
    val dy = end.y - start.y
    val angle = kotlin.math.atan2(dy, dx)
    val spread = Math.toRadians(32.0)
    val p1 = Offset(end.x - headLen * cos(angle - spread).toFloat(), end.y - headLen * sin(angle - spread).toFloat())
    val p2 = Offset(end.x - headLen * cos(angle + spread).toFloat(), end.y - headLen * sin(angle + spread).toFloat())
    val head = Path().apply {
        moveTo(p1.x, p1.y)
        lineTo(end.x, end.y)
        lineTo(p2.x, p2.y)
    }
    drawPath(head, color, style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** Draw a glowing Cisco Packet Tracer-style ICMP PDU envelope moving across the canvas. */
internal fun DrawScope.drawPduEnvelope(
    center: Offset,
    fillColor: Color,
    isReply: Boolean,
    scale: Float,
    textMeasurer: TextMeasurer,
    textCache: TopologyTextCache? = null,
    scratchPath: Path? = null
) {
    val w = 32f * scale.coerceIn(0.85f, 1.7f)
    val h = 21f * scale.coerceIn(0.85f, 1.7f)
    val tl = Offset(center.x - w / 2f, center.y - h / 2f)

    // Soft glowing aura behind envelope
    drawCircle(fillColor.copy(alpha = 0.28f), radius = w * 0.85f, center = center)
    drawRoundRect(
        color = Color(0xFF0F172A).copy(alpha = 0.2f),
        topLeft = tl + Offset(1.5f, 2.5f),
        size = Size(w, h),
        cornerRadius = CornerRadius(3.5f, 3.5f)
    )
    // Envelope body
    drawRoundRect(fillColor, tl, Size(w, h), CornerRadius(3.5f, 3.5f))
    drawRoundRect(Color.White, tl, Size(w, h), CornerRadius(3.5f, 3.5f), style = Stroke(width = 1.6f))
    // Flap V-line (reuses scratchPath when provided to avoid GC churn)
    val flap = (scratchPath ?: Path()).apply {
        rewind()
        moveTo(tl.x + 1.5f, tl.y + 2f)
        lineTo(center.x, center.y + 1.5f)
        lineTo(tl.x + w - 1.5f, tl.y + 2f)
    }
    drawPath(flap, Color.White, style = Stroke(width = 1.5f, cap = StrokeCap.Round, join = StrokeJoin.Round))

    // Tiny micro label above envelope (cached across frames)
    val label = if (isReply) "REPLY" else "ICMP"
    val measured = textCache?.measure(textMeasurer, label, 8.5f, 30, Color.White) { qSp, col ->
        TextStyle(fontSize = qSp.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = col)
    } ?: textMeasurer.measure(
        label,
        TextStyle(fontSize = 8.5.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = Color.White)
    )
    val badgeTL = Offset(center.x - measured.size.width / 2f - 4f, tl.y - measured.size.height - 5f)
    drawRoundRect(fillColor, badgeTL, Size(measured.size.width + 8f, measured.size.height + 2f), CornerRadius(4f, 4f))
    drawText(measured, topLeft = badgeTL + Offset(4f, 1f))
}

/** Expanding green checkmark / red X / amber ? burst when a packet is received, dropped, or uncertain. */
internal fun DrawScope.drawPacketOutcomeBurst(
    center: Offset,
    progress: Float, // 0..1
    kind: PingOutcomeKind,
    label: String?,
    scale: Float,
    textMeasurer: TextMeasurer,
    textCache: TopologyTextCache? = null,
    scratchPath: Path? = null
) {
    val p = progress.coerceIn(0f, 1f)
    val color = when (kind) {
        PingOutcomeKind.RECEIVED -> Color(0xFF16A34A)
        PingOutcomeKind.LOST -> Color(0xFFDC2626)
        PingOutcomeKind.UNKNOWN -> Color(0xFFD97706)
    }
    val baseR = 30f * scale.coerceIn(0.8f, 1.8f)
    // Expanding pulse ring
    drawCircle(
        color = color.copy(alpha = (1f - p) * 0.7f),
        radius = baseR * (0.7f + p * 1.15f),
        center = center,
        style = Stroke(width = 3.5f * (1f - p * 0.5f))
    )
    // Crisp solid outcome badge at top-right of node
    val badgeCenter = center + Offset(baseR * 0.8f, -baseR * 0.82f)
    val badgeR = 11f * scale.coerceIn(0.85f, 1.25f)
    drawCircle(Color.White, radius = badgeR + 2.2f, center = badgeCenter)
    drawCircle(color, radius = badgeR, center = badgeCenter)

    val stroke = Stroke(width = 2.4f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    when (kind) {
        PingOutcomeKind.RECEIVED -> {
            val check = (scratchPath ?: Path()).apply {
                rewind()
                moveTo(badgeCenter.x - badgeR * 0.45f, badgeCenter.y + badgeR * 0.02f)
                lineTo(badgeCenter.x - badgeR * 0.1f, badgeCenter.y + badgeR * 0.36f)
                lineTo(badgeCenter.x + badgeR * 0.48f, badgeCenter.y - badgeR * 0.34f)
            }
            drawPath(check, Color.White, style = stroke)
        }
        PingOutcomeKind.LOST -> {
            val d = badgeR * 0.38f
            drawLine(Color.White, badgeCenter + Offset(-d, -d), badgeCenter + Offset(d, d), strokeWidth = 2.4f, cap = StrokeCap.Round)
            drawLine(Color.White, badgeCenter + Offset(d, -d), badgeCenter + Offset(-d, d), strokeWidth = 2.4f, cap = StrokeCap.Round)
        }
        PingOutcomeKind.UNKNOWN -> {
            val q = textCache?.measure(textMeasurer, "?", 12f, 31, Color.White) { qSp, col ->
                TextStyle(color = col, fontWeight = FontWeight.ExtraBold, fontSize = qSp.sp)
            } ?: textMeasurer.measure(
                "?",
                TextStyle(color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 12.sp)
            )
            drawText(q, topLeft = Offset(badgeCenter.x - q.size.width / 2f, badgeCenter.y - q.size.height / 2f))
        }
    }

    if (!label.isNullOrBlank()) {
        val clipped = label.take(28)
        val layout = textCache?.measure(textMeasurer, clipped, 10f, 32, Color.White) { qSp, col ->
            TextStyle(fontSize = qSp.sp, fontWeight = FontWeight.Bold, color = col)
        } ?: textMeasurer.measure(clipped, TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color.White))
        val topClearance = maxOf(baseR * 1.15f + 22f, 48f)
        val pillTL = Offset(center.x - layout.size.width / 2f - 7f, center.y - topClearance - layout.size.height)
        drawRoundRect(color, pillTL, Size(layout.size.width + 14f, layout.size.height + 6f), CornerRadius(8f, 8f))
        drawText(layout, topLeft = pillTL + Offset(7f, 3f))
    }
}
