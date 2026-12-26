package com.miswolf.app.ui.components

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.miswolf.app.karaoke.GeometricCoverSpec
import com.miswolf.app.karaoke.GeometricPattern
import com.miswolf.app.karaoke.KaraokeImportValidator
import com.miswolf.app.ui.theme.MiswolfTokens
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val COVER_TARGET_PX = 256
private const val COVER_MAX_DIMENSION_PX = 512
private const val COVER_CACHE_MAX_BYTES = 8 * 1024 * 1024 // 8 MiB
private val WAVE_BAR_HEIGHTS = floatArrayOf(0.35f, 0.62f, 0.48f, 0.74f)

/**
 * Cached song cover entry carrying the exact bitmap allocation byte count for LRU eviction.
 */
data class CachedCover(
    val imageBitmap: ImageBitmap,
    val byteCount: Int,
)

/**
 * In-memory LRU cache for song cover bitmaps (8 MiB cap).
 */
object CoverArtCache {
    private val cache = object : LruCache<String, CachedCover>(COVER_CACHE_MAX_BYTES) {
        override fun sizeOf(key: String, value: CachedCover): Int = maxOf(1, value.byteCount)
    }

    fun get(key: String): ImageBitmap? = cache.get(key)?.imageBitmap

    fun put(key: String, entry: CachedCover) {
        cache.put(key, entry)
    }

    fun evictBySongId(songId: String) {
        val prefix = "$songId|"
        cache.snapshot().keys.forEach { key ->
            if (key.startsWith(prefix)) {
                cache.remove(key)
            }
        }
    }

    fun evictAll() {
        cache.evictAll()
    }
}

/**
 * Decodes `cover.webp` into an aspect-ratio-preserving RGB_565 [CachedCover] on [Dispatchers.IO].
 * Rejects symlinks and non-regular files. Returns `null` if missing or decoding fails.
 */
suspend fun decodeCoverWebp256(file: File): CachedCover? = withContext(Dispatchers.IO) {
    val path = file.toPath()
    if (
        !Files.exists(path, LinkOption.NOFOLLOW_LINKS) ||
        Files.isSymbolicLink(path) ||
        !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
    ) {
        return@withContext null
    }
    runCatching {
        val source = ImageDecoder.createSource(file)
        val decoded = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val srcW = info.size.width.coerceAtLeast(1)
            val srcH = info.size.height.coerceAtLeast(1)
            val (targetW, targetH) = computeAspectPreservingCoverSize(srcW, srcH)
            decoder.setTargetSize(targetW, targetH)
        }
        val rgb565 = if (decoded.config == Bitmap.Config.RGB_565) {
            decoded
        } else {
            val converted = decoded.copy(Bitmap.Config.RGB_565, false)
            if (converted != null && converted !== decoded) {
                decoded.recycle()
            }
            converted ?: decoded
        }
        CachedCover(
            imageBitmap = rgb565.asImageBitmap(),
            byteCount = rgb565.allocationByteCount,
        )
    }.getOrNull()
}

private fun computeAspectPreservingCoverSize(srcWidth: Int, srcHeight: Int): Pair<Int, Int> {
    val shortEdge = minOf(srcWidth, srcHeight).toFloat()
    val scale = COVER_TARGET_PX.toFloat() / shortEdge
    var targetW = (srcWidth * scale).roundToInt().coerceAtLeast(1)
    var targetH = (srcHeight * scale).roundToInt().coerceAtLeast(1)
    val maxEdge = maxOf(targetW, targetH)
    if (maxEdge > COVER_MAX_DIMENSION_PX) {
        val clampScale = COVER_MAX_DIMENSION_PX.toFloat() / maxEdge.toFloat()
        targetW = (targetW * clampScale).roundToInt().coerceAtLeast(1)
        targetH = (targetH * clampScale).roundToInt().coerceAtLeast(1)
    }
    return targetW to targetH
}

/**
 * 1:1 song cover thumbnail (`coverThumb` x `coverThumb`) with `ImageDecoder` + `CoverArtCache`
 * and zero-allocation flat geometric fallback rendered via `drawWithCache`.
 * Decorative only (`contentDescription = null`).
 */
@Composable
fun SongCoverThumbnail(
    songId: String,
    coverFile: File?,
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val radius = MiswolfTokens.radius
    val thumbSize = MiswolfTokens.heights.coverThumb
    val coverPath = coverFile?.path
    val cacheKey = remember(songId, coverPath) {
        if (coverPath != null) "$songId|$coverPath" else null
    }
    val shape = remember(radius.control) { RoundedCornerShape(radius.control) }

    var bitmap by remember(cacheKey) {
        mutableStateOf(cacheKey?.let { CoverArtCache.get(it) })
    }

    LaunchedEffect(cacheKey, coverFile) {
        if (coverFile == null || cacheKey == null) {
            bitmap = null
            return@LaunchedEffect
        }
        val cached = CoverArtCache.get(cacheKey)
        if (cached != null) {
            bitmap = cached
            return@LaunchedEffect
        }
        val decoded = decodeCoverWebp256(coverFile)
        if (decoded != null) {
            CoverArtCache.put(cacheKey, decoded)
            bitmap = decoded.imageBitmap
        } else {
            bitmap = null
        }
    }

    val currentBitmap = bitmap

    if (currentBitmap != null) {
        Image(
            bitmap = currentBitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier
                .size(thumbSize)
                .clip(shape),
        )
    } else {
        val spec = remember(songId) { KaraokeImportValidator.geometricFallbackSpec(songId) }
        val baseColor = colors.surface
        val secondaryColor = colors.surfaceHover
        val shapeColor = pickGeometricAccent(
            spec = spec,
            guideBarFill = colors.guideBarFill,
            guideBarStroke = colors.guideBarStroke,
            brand = colors.brand,
        )

        Box(
            modifier = modifier
                .size(thumbSize)
                .clip(shape)
                .drawWithCache {
                    val w = size.width
                    val h = size.height
                    when (spec.pattern) {
                        GeometricPattern.DIAGONAL_BANDS -> {
                            val bandPath = Path().apply {
                                moveTo(0f, h * 0.65f)
                                lineTo(w * 0.65f, 0f)
                                lineTo(w, 0f)
                                lineTo(0f, h)
                                close()
                            }
                            val stripePath = Path().apply {
                                moveTo(w * 0.35f, h)
                                lineTo(w, h * 0.35f)
                                lineTo(w, h * 0.65f)
                                lineTo(w * 0.65f, h)
                                close()
                            }
                            onDrawBehind {
                                drawRect(color = baseColor)
                                drawPath(bandPath, color = secondaryColor)
                                drawPath(stripePath, color = shapeColor)
                            }
                        }

                        GeometricPattern.CONCENTRIC_ARCS -> {
                            val arcSizeLarge = Size(w * 1.1f, h * 1.1f)
                            val arcSizeSmall = Size(w * 0.6f, h * 0.6f)
                            val arcOffsetLarge = Offset(-w * 0.25f, h * 0.15f)
                            val arcOffsetSmall = Offset(0f, h * 0.4f)
                            onDrawBehind {
                                drawRect(color = baseColor)
                                drawArc(
                                    color = secondaryColor,
                                    startAngle = 180f,
                                    sweepAngle = 180f,
                                    useCenter = true,
                                    topLeft = arcOffsetLarge,
                                    size = arcSizeLarge,
                                )
                                drawArc(
                                    color = shapeColor,
                                    startAngle = 180f,
                                    sweepAngle = 180f,
                                    useCenter = true,
                                    topLeft = arcOffsetSmall,
                                    size = arcSizeSmall,
                                )
                            }
                        }

                        GeometricPattern.GRID_BLOCKS -> {
                            val blockSize = Size(w * 0.36f, h * 0.36f)
                            val blockOffsetA = Offset(w * 0.1f, h * 0.1f)
                            val blockOffsetB = Offset(w * 0.54f, h * 0.54f)
                            val blockOffsetC = Offset(w * 0.54f, h * 0.1f)
                            onDrawBehind {
                                drawRect(color = baseColor)
                                drawRect(color = secondaryColor, topLeft = blockOffsetA, size = blockSize)
                                drawRect(color = secondaryColor, topLeft = blockOffsetB, size = blockSize)
                                drawRect(color = shapeColor, topLeft = blockOffsetC, size = blockSize)
                            }
                        }

                        GeometricPattern.WAVE_BARS -> {
                            val barW = w * 0.14f
                            val barGap = w * 0.08f
                            val barStart = w * 0.14f
                            val barOffsets = Array(WAVE_BAR_HEIGHTS.size) { i ->
                                val bh = h * WAVE_BAR_HEIGHTS[i]
                                Offset(barStart + i * (barW + barGap), h - bh)
                            }
                            val barSizes = Array(WAVE_BAR_HEIGHTS.size) { i ->
                                Size(barW, h * WAVE_BAR_HEIGHTS[i])
                            }
                            onDrawBehind {
                                drawRect(color = baseColor)
                                for (i in WAVE_BAR_HEIGHTS.indices) {
                                    drawRect(
                                        color = if (i % 2 == 0) secondaryColor else shapeColor,
                                        topLeft = barOffsets[i],
                                        size = barSizes[i],
                                    )
                                }
                            }
                        }
                    }
                },
        )
    }
}

private fun pickGeometricAccent(
    spec: GeometricCoverSpec,
    guideBarFill: Color,
    guideBarStroke: Color,
    brand: Color,
): Color = when (spec.accentVariant and 3) {
    0 -> guideBarFill.copy(alpha = 0.24f)
    1 -> guideBarStroke.copy(alpha = 0.32f)
    2 -> brand.copy(alpha = 0.20f)
    else -> guideBarFill.copy(alpha = 0.16f)
}
