package com.example.ui.screens

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.example.packettracer.PtDevice
import com.example.packettracer.PtDeviceCategory
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Offscreen sprite cache for Packet Tracer device icons.
 * Pre-renders each complex 3D vector icon once per (category, serverAccent, bucket) into an ImageBitmap
 * so drawing 150–500+ devices per frame becomes fast GPU texture blits with zero Path/Brush churn.
 */
internal class DeviceIconSpriteCache {
    private data class Key(
        val category: PtDeviceCategory,
        val isPassiveCabling: Boolean,
        val isWallMount: Boolean,
        val serverAccent: Int,
        val bucketRadius: Int
    )

    private data class Entry(
        val bitmap: ImageBitmap,
        val halfPx: Float,
        val baseRadius: Float
    )

    private val entries = HashMap<Key, Entry>(32)
    private val drawScope = CanvasDrawScope()

    fun drawDevice(
        scope: DrawScope,
        dev: PtDevice,
        center: Offset,
        r: Float,
        dimAlpha: Float
    ) {
        // When zoomed way in (few nodes visible), draw pure vectors for infinite sharpness.
        if (r > 54f) {
            with(scope) { drawEnhancedPtDeviceIcon(dev, center, r, dimAlpha) }
            return
        }

        val bucketRadius = when {
            r <= 20f -> 24
            else -> 44
        }
        val isPassive = dev.isPassiveCabling()
        val isWall = isPassive && (
            dev.category == PtDeviceCategory.WALL_MOUNT ||
                "${dev.rawType} ${dev.model.orEmpty()} ${dev.name}".let {
                    it.contains("wall mount", ignoreCase = true) || it.contains("wallmount", ignoreCase = true)
                }
            )
        val serverAccent = if (!isPassive && dev.category == PtDeviceCategory.SERVER) serverAccentBucket(dev.name) else 0
        val key = Key(dev.category, isPassive, isWall, serverAccent, bucketRadius)

        val entry = entries.getOrPut(key) {
            val baseR = bucketRadius.toFloat()
            val half = ceil(baseR * 1.95f).toInt().coerceAtLeast(24)
            val dim = half * 2
            val bmp = ImageBitmap(dim, dim)
            val canvas = Canvas(bmp)
            val proto = PtDevice(
                index = -1,
                name = if (isWall) "Wall Mount" else serverAccentSampleName(serverAccent),
                rawType = if (isPassive && !isWall) "Patch Panel" else if (isWall) "Wall Mount" else dev.category.displayLabel,
                model = null,
                category = dev.category,
                isPoweredOn = true,
                x = 0f,
                y = 0f,
                interfaces = emptyList(),
                vlans = emptyList(),
                gateway = null,
                dnsServer = null,
                runningConfig = null,
                startupConfig = null,
                staticRoutes = emptyList(),
                hasIpRouting = false,
                dynamicRoutingProtocols = emptyList(),
                hasNat = false
            )
            drawScope.draw(
                density = Density(1f, 1f),
                layoutDirection = LayoutDirection.Ltr,
                canvas = canvas,
                size = Size(dim.toFloat(), dim.toFloat())
            ) {
                drawEnhancedPtDeviceIconCore(
                    dev = proto,
                    center = Offset(half.toFloat(), half.toFloat()),
                    r = baseR,
                    dimAlpha = 1f,
                    includePowerBadge = false
                )
            }
            Entry(bitmap = bmp, halfPx = half.toFloat(), baseRadius = baseR)
        }

        val drawScale = r / entry.baseRadius
        val negHalf = -entry.halfPx
        scope.withTransform({
            translate(left = center.x, top = center.y)
            scale(scaleX = drawScale, scaleY = drawScale, pivot = Offset.Zero)
        }) {
            drawImage(
                image = entry.bitmap,
                topLeft = Offset(negHalf, negHalf),
                alpha = dimAlpha
            )
        }
        if (!dev.isPoweredOn && !isPassive) {
            with(scope) { drawDevicePowerOffBadge(dev, center, r) }
        }
    }

    private fun serverAccentBucket(name: String): Int {
        val upper = name.uppercase()
        return when {
            "TFTP" in upper || "FTP" in upper -> 1
            "DNS" in upper -> 2
            "DHCP" in upper -> 3
            "WEB" in upper || "HTTP" in upper -> 4
            "MAIL" in upper || "SMTP" in upper -> 5
            else -> 0
        }
    }

    private fun serverAccentSampleName(bucket: Int): String = when (bucket) {
        1 -> "TFTP"
        2 -> "DNS"
        3 -> "DHCP"
        4 -> "WEB"
        5 -> "MAIL"
        else -> ""
    }
}

/**
 * Lightweight cache for TextMeasurer layouts keyed by text + compact style signature.
 * Pairing this with 0.5sp quantized font sizes keeps panning and pinch-zoom completely free of text re-measurement jank.
 */
internal class TopologyTextCache(private val maxEntries: Int = 1400) {
    private data class Key(
        val text: String,
        val fontSizeHalfSp: Int,
        val styleTag: Int,
        val colorArgb: Long
    )

    private val cache = HashMap<Key, TextLayoutResult>(256)

    fun measure(
        textMeasurer: TextMeasurer,
        text: String,
        fontSizeSp: Float,
        styleTag: Int,
        color: Color,
        styleProvider: (Float, Color) -> TextStyle
    ): TextLayoutResult {
        val halfSp = (fontSizeSp * 2f).roundToInt().coerceAtLeast(10)
        val key = Key(text, halfSp, styleTag, color.value.toLong())
        cache[key]?.let { return it }
        if (cache.size >= maxEntries) {
            cache.clear()
        }
        val quantizedSp = halfSp / 2f
        val layout = textMeasurer.measure(text, styleProvider(quantizedSp, color))
        cache[key] = layout
        return layout
    }
}

/**
 * Fast 2D spatial hash grid for label and port collision checks.
 * Preserves exact overlap checks while turning O(N²) scans into O(1) amortized lookups.
 */
internal class SpatialRectIndex(private val cellSize: Float = 96f) {
    private val rects = ArrayList<Rect>(256)
    private val heavyFlags = ArrayList<Boolean>(256)
    private val cells = HashMap<Long, MutableList<Int>>(256)

    fun clear() {
        rects.clear()
        heavyFlags.clear()
        for (list in cells.values) {
            list.clear()
        }
    }

    fun add(rect: Rect, heavy: Boolean = false) {
        val id = rects.size
        rects.add(rect)
        heavyFlags.add(heavy)
        val minCx = floor(rect.left / cellSize).toInt()
        val maxCx = floor(rect.right / cellSize).toInt()
        val minCy = floor(rect.top / cellSize).toInt()
        val maxCy = floor(rect.bottom / cellSize).toInt()
        for (cx in minCx..maxCx) {
            for (cy in minCy..maxCy) {
                val key = cellKey(cx, cy)
                val bucket = cells.getOrPut(key) { ArrayList(8) }
                bucket.add(id)
            }
        }
    }

    fun hasOverlap(candidate: Rect): Boolean {
        val minCx = floor(candidate.left / cellSize).toInt()
        val maxCx = floor(candidate.right / cellSize).toInt()
        val minCy = floor(candidate.top / cellSize).toInt()
        val maxCy = floor(candidate.bottom / cellSize).toInt()
        for (cx in minCx..maxCx) {
            for (cy in minCy..maxCy) {
                val bucket = cells[cellKey(cx, cy)] ?: continue
                for (i in 0 until bucket.size) {
                    if (rects[bucket[i]].overlaps(candidate)) return true
                }
            }
        }
        return false
    }

    /** Exact weighted overlap penalty (heavy/device rects weighted 6x, port pills 1x) without deduplication overhead unless huge. */
    fun overlapPenalty(candidate: Rect): Float {
        var score = 0f
        var seenCount = 0
        val minCx = floor(candidate.left / cellSize).toInt()
        val maxCx = floor(candidate.right / cellSize).toInt()
        val minCy = floor(candidate.top / cellSize).toInt()
        val maxCy = floor(candidate.bottom / cellSize).toInt()
        // Small inline dedup array avoids scoring the same multi-cell rect twice
        val seenIds = seenScratch
        for (cx in minCx..maxCx) {
            for (cy in minCy..maxCy) {
                val bucket = cells[cellKey(cx, cy)] ?: continue
                for (i in 0 until bucket.size) {
                    val id = bucket[i]
                    val other = rects[id]
                    if (!other.overlaps(candidate)) continue
                    var dup = false
                    for (s in 0 until seenCount) {
                        if (seenIds[s] == id) {
                            dup = true
                            break
                        }
                    }
                    if (dup) continue
                    if (seenCount < seenIds.size) {
                        seenIds[seenCount++] = id
                    }
                    val ix = (minOf(candidate.right, other.right) - maxOf(candidate.left, other.left)).coerceAtLeast(0f)
                    val iy = (minOf(candidate.bottom, other.bottom) - maxOf(candidate.top, other.top)).coerceAtLeast(0f)
                    val weight = if (heavyFlags[id]) 6f else 1f
                    score += ix * iy * weight
                }
            }
        }
        return score
    }

    private val seenScratch = IntArray(64)

    private fun cellKey(cx: Int, cy: Int): Long =
        (cx.toLong() shl 32) or (cy.toLong() and 0xFFFFFFFFL)
}

/** Pre-allocated scratch buffers reused on every topology Canvas draw frame to prevent GC pauses. */
internal class TopologyDrawScratch {
    val path = Path()
    val gridPoints = ArrayList<Offset>(512)
    val highlightedLinks = ArrayList<Triple<Int, Offset, Offset>>(32)
    val labelGrid = SpatialRectIndex(cellSize = 96f)
    val dashEffects = HashMap<Int, PathEffect>(16)

    fun dashEffect(dashPx: Float): PathEffect {
        val bucket = (dashPx * 2f).roundToInt().coerceAtLeast(2)
        return dashEffects.getOrPut(bucket) {
            val d = bucket / 2f
            PathEffect.dashPathEffect(floatArrayOf(d, d * 0.7f))
        }
    }
}
