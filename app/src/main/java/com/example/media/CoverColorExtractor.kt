package com.example.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.File
import kotlin.math.roundToInt

/**
 * Palet warna dinamis yang diekstrak dari sampul album lagu
 * untuk menyelaraskan panel pemutar musik & notifikasi media agar tetap kontras di mode gelap.
 */
data class CoverThemePalette(
    val notificationColorArgb: Int,
    val panelTopColorArgb: Int,
    val panelBottomColorArgb: Int,
    val accentColorArgb: Int,
    val isFromCover: Boolean
)

data class CoverResolvedUiColors(
    val backdropTopArgb: Int,
    val backdropBottomArgb: Int,
    val panelTopArgb: Int,
    val panelBottomArgb: Int,
    val accentArgb: Int,
    val isMonochrome: Boolean = false
)

object CoverColorExtractor {

    private const val HUE_BUCKETS = 24

    val DefaultPalette = CoverThemePalette(
        notificationColorArgb = 0xFF1A2842.toInt(),
        panelTopColorArgb = 0xD90A182D.toInt(),
        panelBottomColorArgb = 0xE6050E1D.toInt(),
        accentColorArgb = 0xFF38BDF8.toInt(),
        isFromCover = false
    )

    private val MonochromePalette = CoverThemePalette(
        notificationColorArgb = 0xFF2B2C2E.toInt(),
        panelTopColorArgb = 0xDE18191B.toInt(),
        panelBottomColorArgb = 0xEB0E0E10.toInt(),
        accentColorArgb = 0xFFE2E4E8.toInt(),
        isFromCover = true
    )

    fun resolveForTheme(
        palette: CoverThemePalette,
        isDark: Boolean,
        defaultAccentArgb: Int,
        defaultPanelTopArgb: Int,
        defaultPanelBottomArgb: Int,
        defaultBackdropTopArgb: Int,
        defaultBackdropBottomArgb: Int
    ): CoverResolvedUiColors {
        if (!palette.isFromCover) {
            return if (isDark) {
                CoverResolvedUiColors(
                    backdropTopArgb = 0xEB040B16.toInt(),
                    backdropBottomArgb = 0xEB040B16.toInt(),
                    panelTopArgb = palette.panelTopColorArgb,
                    panelBottomArgb = palette.panelBottomColorArgb,
                    accentArgb = defaultAccentArgb,
                    isMonochrome = false
                )
            } else {
                CoverResolvedUiColors(
                    backdropTopArgb = withAlpha(defaultBackdropTopArgb, 0xF5),
                    backdropBottomArgb = withAlpha(defaultBackdropBottomArgb, 0xF8),
                    panelTopArgb = withAlpha(defaultPanelTopArgb, 0xEC),
                    panelBottomArgb = withAlpha(defaultPanelBottomArgb, 0xE8),
                    accentArgb = defaultAccentArgb,
                    isMonochrome = false
                )
            }
        }

        val accentHsv = FloatArray(3)
        Color.colorToHSV(palette.accentColorArgb, accentHsv)
        val notifHsv = FloatArray(3)
        Color.colorToHSV(palette.notificationColorArgb, notifHsv)
        val isMonochrome = accentHsv[1] < 0.14f && notifHsv[1] < 0.14f

        if (isDark) {
            return CoverResolvedUiColors(
                backdropTopArgb = blendArgb(0xEB040B16.toInt(), palette.panelTopColorArgb, 0.55f),
                backdropBottomArgb = blendArgb(0xF5030710.toInt(), palette.panelBottomColorArgb, 0.65f),
                panelTopArgb = palette.panelTopColorArgb,
                panelBottomArgb = palette.panelBottomColorArgb,
                accentArgb = palette.accentColorArgb,
                isMonochrome = isMonochrome
            )
        }

        if (isMonochrome) {
            return CoverResolvedUiColors(
                backdropTopArgb = 0xF4EAECEF.toInt(),
                backdropBottomArgb = 0xF7DCE0E6.toInt(),
                panelTopArgb = 0xF0F7F8FA.toInt(),
                panelBottomArgb = 0xF4ECEEF2.toInt(),
                accentArgb = 0xFF2B313C.toInt(),
                isMonochrome = true
            )
        }

        val hue = accentHsv[0]
        val baseSat = accentHsv[1]
        val backdropTop = hsvToArgb(
            alpha = 0xF5,
            hue = hue,
            sat = (baseSat * 0.24f).coerceIn(0.08f, 0.22f),
            value = 0.92f
        )
        val backdropBottom = hsvToArgb(
            alpha = 0xF8,
            hue = hue,
            sat = (baseSat * 0.30f).coerceIn(0.11f, 0.28f),
            value = 0.86f
        )
        val panelTop = hsvToArgb(
            alpha = 0xEC,
            hue = hue,
            sat = (baseSat * 0.15f).coerceIn(0.06f, 0.16f),
            value = 0.98f
        )
        val panelBottom = hsvToArgb(
            alpha = 0xF2,
            hue = hue,
            sat = (baseSat * 0.21f).coerceIn(0.09f, 0.22f),
            value = 0.94f
        )
        // Gelapkan aksen pada tema terang agar teks jam, ikon, dan lirik aktif tetap tajam di atas panel pastel cerah
        val accentValue = when {
            hue in 38f..185f -> 0.46f
            hue in 185f..215f -> 0.54f
            else -> 0.62f
        }
        val lightAccent = hsvToArgb(
            alpha = 255,
            hue = hue,
            sat = baseSat.coerceIn(0.55f, 0.90f),
            value = accentValue
        )
        return CoverResolvedUiColors(
            backdropTopArgb = backdropTop,
            backdropBottomArgb = backdropBottom,
            panelTopArgb = panelTop,
            panelBottomArgb = panelBottom,
            accentArgb = lightAccent,
            isMonochrome = false
        )
    }

    private fun withAlpha(argb: Int, alpha: Int): Int {
        return (argb and 0x00FFFFFF) or ((alpha.coerceIn(0, 255) and 0xFF) shl 24)
    }

    private fun blendArgb(c1: Int, c2: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val inv = 1f - t
        val a = (Color.alpha(c1) * inv + Color.alpha(c2) * t).roundToInt().coerceIn(0, 255)
        val r = (Color.red(c1) * inv + Color.red(c2) * t).roundToInt().coerceIn(0, 255)
        val g = (Color.green(c1) * inv + Color.green(c2) * t).roundToInt().coerceIn(0, 255)
        val b = (Color.blue(c1) * inv + Color.blue(c2) * t).roundToInt().coerceIn(0, 255)
        return Color.argb(a, r, g, b)
    }

    fun extractFromFile(coverFile: File?): CoverThemePalette {
        if (coverFile == null || !coverFile.exists() || coverFile.length() <= 0L) {
            return DefaultPalette
        }
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(coverFile.absolutePath, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            if (maxDim <= 0) return DefaultPalette

            var inSample = 1
            while (maxDim / (inSample * 2) >= 64) {
                inSample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = inSample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = BitmapFactory.decodeFile(coverFile.absolutePath, opts) ?: return DefaultPalette
            try {
                extractFromBitmap(bmp)
            } finally {
                bmp.recycle()
            }
        }.getOrDefault(DefaultPalette)
    }

    fun extractFromBitmap(bitmap: Bitmap): CoverThemePalette {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return DefaultPalette

        val stepX = (w / 32).coerceAtLeast(1)
        val stepY = (h / 32).coerceAtLeast(1)
        val halfW = (w - 1).coerceAtLeast(1).toDouble()
        val halfH = (h - 1).coerceAtLeast(1).toDouble()

        val bucketWeights = DoubleArray(HUE_BUCKETS)
        val bucketHueSin = DoubleArray(HUE_BUCKETS)
        val bucketHueCos = DoubleArray(HUE_BUCKETS)
        val bucketSat = DoubleArray(HUE_BUCKETS)
        val bucketVal = DoubleArray(HUE_BUCKETS)

        var totalSamples = 0
        var colorfulSamples = 0
        var totalSaturation = 0.0
        var totalChroma = 0.0
        val hsv = FloatArray(3)

        var y = 0
        while (y < h) {
            val ny = (y.toDouble() / halfH) * 2.0 - 1.0
            var x = 0
            while (x < w) {
                val pixel = bitmap.getPixel(x, y)
                val alpha = Color.alpha(pixel)
                if (alpha >= 128) {
                    Color.colorToHSV(pixel, hsv)
                    val hueDeg = hsv[0]
                    val sat = hsv[1]
                    val value = hsv[2]
                    val chroma = sat * value
                    totalSamples++
                    totalSaturation += sat
                    totalChroma += chroma

                    // Terima warna cerah jenuh hingga value = 1.0 (jangan buang merah/oranye menyala);
                    // hanya saring bayangan sangat gelap atau warna abu/putih pucat.
                    if (value >= 0.09f && sat >= 0.15f && chroma >= 0.07f) {
                        colorfulSamples++
                        val nx = (x.toDouble() / halfW) * 2.0 - 1.0
                        val distSq = nx * nx + ny * ny
                        val spatialWeight = when {
                            distSq <= 0.55 -> 1.45
                            distSq <= 1.05 -> 1.0
                            else -> 0.72
                        }
                        val chromaFactor = 0.15 + chroma * chroma * 4.5 + sat * 0.6
                        val darkPenalty = if (value < 0.28f) {
                            val ratio = (value / 0.28f).toDouble()
                            ratio * ratio
                        } else {
                            1.0
                        }
                        val weight = spatialWeight * chromaFactor * darkPenalty
                        val bucket = ((hueDeg / 360f) * HUE_BUCKETS).toInt().coerceIn(0, HUE_BUCKETS - 1)
                        val rad = Math.toRadians(hueDeg.toDouble())
                        bucketWeights[bucket] += weight
                        bucketHueSin[bucket] += kotlin.math.sin(rad) * weight
                        bucketHueCos[bucket] += kotlin.math.cos(rad) * weight
                        bucketSat[bucket] += sat * weight
                        bucketVal[bucket] += value * weight
                    }
                }
                x += stepX
            }
            y += stepY
        }

        if (totalSamples == 0) return DefaultPalette

        val avgGlobalSat = totalSaturation / totalSamples.toDouble()
        val avgGlobalChroma = totalChroma / totalSamples.toDouble()
        val colorfulRatio = colorfulSamples.toDouble() / totalSamples.toDouble()

        var bestBucket = -1
        var bestClusterScore = 0.0
        for (i in 0 until HUE_BUCKETS) {
            if (bucketWeights[i] <= 0.0) continue
            val prev = (i - 1 + HUE_BUCKETS) % HUE_BUCKETS
            val next = (i + 1) % HUE_BUCKETS
            val clusterScore = bucketWeights[prev] * 0.55 + bucketWeights[i] + bucketWeights[next] * 0.55
            if (clusterScore > bestClusterScore) {
                bestClusterScore = clusterScore
                bestBucket = i
            }
        }

        // Jika sampul monokrom / hitam-putih / sangat pucat, gunakan palet abu-abu netral (bukan kebiruan)
        if (bestBucket < 0 ||
            bestClusterScore <= 0.01 ||
            colorfulRatio < 0.04 ||
            (avgGlobalSat < 0.075 && avgGlobalChroma < 0.045)
        ) {
            return if (avgGlobalSat < 0.14) MonochromePalette else DefaultPalette
        }

        val prevIdx = (bestBucket - 1 + HUE_BUCKETS) % HUE_BUCKETS
        val nextIdx = (bestBucket + 1) % HUE_BUCKETS
        val neighborContrib = 0.65
        var clusterWeightSum = bucketWeights[bestBucket]
        var clusterSin = bucketHueSin[bestBucket]
        var clusterCos = bucketHueCos[bestBucket]
        var clusterSatSum = bucketSat[bestBucket]

        if (bucketWeights[prevIdx] > 0.0) {
            clusterWeightSum += bucketWeights[prevIdx] * neighborContrib
            clusterSin += bucketHueSin[prevIdx] * neighborContrib
            clusterCos += bucketHueCos[prevIdx] * neighborContrib
            clusterSatSum += bucketSat[prevIdx] * neighborContrib
        }
        if (bucketWeights[nextIdx] > 0.0) {
            clusterWeightSum += bucketWeights[nextIdx] * neighborContrib
            clusterSin += bucketHueSin[nextIdx] * neighborContrib
            clusterCos += bucketHueCos[nextIdx] * neighborContrib
            clusterSatSum += bucketSat[nextIdx] * neighborContrib
        }

        var avgHue = Math.toDegrees(kotlin.math.atan2(clusterSin, clusterCos)).toFloat()
        if (avgHue < 0f) avgHue += 360f
        val avgSat = (clusterSatSum / clusterWeightSum).toFloat().coerceIn(0f, 1f)

        val notifValue = if (avgHue in 25f..65f) 0.40f else 0.36f
        // Warna notifikasi: kaya & pekat agar teks dan ikon putih kontras tinggi
        val notifColor = hsvToArgb(
            alpha = 255,
            hue = avgHue,
            sat = avgSat.coerceIn(0.34f, 0.80f),
            value = notifValue
        )
        // Warna panel player dalam aplikasi (glass tinted lembut)
        val panelTop = hsvToArgb(
            alpha = 0xDC,
            hue = avgHue,
            sat = avgSat.coerceIn(0.24f, 0.65f),
            value = 0.22f
        )
        val panelBottom = hsvToArgb(
            alpha = 0xEB,
            hue = avgHue,
            sat = avgSat.coerceIn(0.20f, 0.58f),
            value = 0.13f
        )
        // Warna aksen cerah untuk seekbar, chip aktif, dan garis highlight
        val accent = hsvToArgb(
            alpha = 255,
            hue = avgHue,
            sat = avgSat.coerceIn(0.32f, 0.84f),
            value = 0.94f
        )

        return CoverThemePalette(
            notificationColorArgb = notifColor,
            panelTopColorArgb = panelTop,
            panelBottomColorArgb = panelBottom,
            accentColorArgb = accent,
            isFromCover = true
        )
    }

    private fun hsvToArgb(alpha: Int, hue: Float, sat: Float, value: Float): Int {
        val rgb = Color.HSVToColor(alpha.coerceIn(0, 255), floatArrayOf(hue, sat, value))
        return (rgb and 0x00FFFFFF) or ((alpha.coerceIn(0, 255) and 0xFF) shl 24)
    }

    fun blendForMiniBar(panelColorArgb: Int, fallbackArgb: Int): Int {
        val a = Color.alpha(panelColorArgb).coerceAtLeast(0xEA)
        val r = (Color.red(panelColorArgb).coerceAtLeast((Color.red(fallbackArgb) * 0.4f).roundToInt())).coerceIn(0, 255)
        val g = (Color.green(panelColorArgb).coerceAtLeast((Color.green(fallbackArgb) * 0.4f).roundToInt())).coerceIn(0, 255)
        val b = (Color.blue(panelColorArgb).coerceAtLeast((Color.blue(fallbackArgb) * 0.4f).roundToInt())).coerceIn(0, 255)
        return Color.argb(a, r, g, b)
    }
}
