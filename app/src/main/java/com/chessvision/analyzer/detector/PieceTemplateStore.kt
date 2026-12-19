package com.chessvision.analyzer.detector

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.chessvision.analyzer.data.DiagnosticStatus
import com.chessvision.analyzer.data.PieceType
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class NormalizedShapeFeatures(
    val mask48: FloatArray,         // 48x48 cell-relative alpha/binary mask (0..1)
    val normMask32: FloatArray,     // 32x32 tight-bbox-normalized mask (0..1)
    val normGray32: FloatArray,     // 32x32 zero-mean unit-norm interior shading
    val fgAreaRatio: Float,         // fraction of 48x48 cell occupied by foreground
    val bboxWidthRatio: Float,      // tight bbox width / 48
    val bboxHeightRatio: Float,     // tight bbox height / 48
    val topWidthRatio: Float,       // active horizontal span in top 25% of tight bbox (0..1)
    val bandDensities: FloatArray   // 4 horizontal band fill densities inside tight bbox
)

data class PieceTemplate(
    val pieceType: PieceType,
    val size: Int,
    val alphaMask: FloatArray,
    val grayFeatures: FloatArray,
    val fgAreaRatio: Float,
    val coreMeanLuma: Float,
    val shape: NormalizedShapeFeatures
)

data class CoreLuminanceStats(
    val medianLuma: Float,
    val trimmedMeanLuma: Float,
    val sampleCount: Int
)

data class TemplateHealthResult(
    val isHealthy: Boolean,
    val issues: List<String>
)

interface TemplateProvider {
    fun isReady(): Boolean
    fun getTemplatesForSide(isWhite: Boolean): List<PieceTemplate>
    fun getSideCoreLumaReference(isWhite: Boolean): Float
}

class PieceTemplateStore(private val context: Context) : TemplateProvider {

    @Volatile
    private var templates: Map<PieceType, PieceTemplate> = emptyMap()

    @Volatile
    var templateSource: String = "Belum ada"
        private set

    @Volatile
    var missingFiles: List<String> = PieceType.entries.map { "${it.code}.png" }
        private set

    @Volatile
    var healthIssues: List<String> = emptyList()
        private set

    fun reload(): DiagnosticStatus {
        val loaded = mutableMapOf<PieceType, PieceTemplate>()
        val missing = mutableListOf<String>()
        val localDir = File(context.filesDir, FILES_SUBDIR)
        val schemaFile = File(localDir, SCHEMA_FILE_NAME)

        val localVersion = if (schemaFile.exists()) {
            schemaFile.readText().trim().toIntOrNull() ?: 0
        } else {
            0
        }
        val hasLocalPngs = localDir.exists() && PieceType.entries.any { File(localDir, "${it.code}.png").exists() }
        val localSchemaValid = localVersion >= TEMPLATE_SCHEMA_VERSION

        var fromLocalCount = 0
        var fromAssetsCount = 0

        for (piece in PieceType.entries) {
            val fileName = "${piece.code}.png"
            val localFile = File(localDir, fileName)
            val bitmap: Bitmap? = when {
                localSchemaValid && localFile.exists() -> {
                    fromLocalCount++
                    BitmapFactory.decodeFile(localFile.absolutePath)
                }
                else -> {
                    try {
                        context.assets.open("$ASSETS_DIR/$fileName").use { stream ->
                            fromAssetsCount++
                            BitmapFactory.decodeStream(stream)
                        }
                    } catch (_: Exception) {
                        null
                    }
                }
            }

            if (bitmap != null) {
                loaded[piece] = buildTemplate(piece, bitmap)
                bitmap.recycle()
            } else {
                missing.add(fileName)
            }
        }

        val health = if (loaded.size == PieceType.entries.size) {
            validateTemplatesHealth(loaded)
        } else {
            TemplateHealthResult(isHealthy = false, issues = emptyList())
        }
        healthIssues = health.issues

        val outdatedLocalWarning = hasLocalPngs && !localSchemaValid && loaded.size < PieceType.entries.size
        val unhealthy = loaded.size == PieceType.entries.size && !health.isHealthy

        templates = if (unhealthy) emptyMap() else loaded
        missingFiles = if (unhealthy) health.issues else missing

        templateSource = when {
            outdatedLocalWarning ->
                "Template lokal lama (v$localVersion < v$TEMPLATE_SCHEMA_VERSION) dinonaktifkan. Ekstrak ulang 12 template Neo."
            unhealthy ->
                "Template tidak sehat: ${health.issues.joinToString("; ")}"
            loaded.size == PieceType.entries.size && fromLocalCount > 0 && fromAssetsCount == 0 ->
                "Ekstrak Lokal v$localVersion (${localDir.absolutePath})"
            loaded.size == PieceType.entries.size && fromAssetsCount > 0 && fromLocalCount == 0 ->
                "Assets Bawaan (assets/$ASSETS_DIR)"
            loaded.size == PieceType.entries.size ->
                "Campuran Lokal & Assets"
            loaded.isNotEmpty() ->
                "Sebagian (${loaded.size}/12)"
            else -> "Tidak ditemukan"
        }

        return DiagnosticStatus(
            templatesAvailable = templates.size == PieceType.entries.size,
            templateSource = templateSource,
            missingTemplates = missingFiles
        )
    }

    fun clearLocalTemplates(): DiagnosticStatus {
        val localDir = File(context.filesDir, FILES_SUBDIR)
        if (localDir.exists()) {
            localDir.listFiles()?.forEach { runCatching { it.delete() } }
            runCatching { localDir.delete() }
        }
        return reload()
    }

    override fun getTemplatesForSide(isWhite: Boolean): List<PieceTemplate> {
        return templates.values.filter { it.pieceType.isWhite == isWhite }
    }

    override fun getSideCoreLumaReference(isWhite: Boolean): Float {
        val sideTemplates = getTemplatesForSide(isWhite)
        if (sideTemplates.isEmpty()) return if (isWhite) 232f else 66f
        var sum = 0f
        for (t in sideTemplates) sum += t.coreMeanLuma
        return sum / sideTemplates.size
    }

    override fun isReady(): Boolean = templates.size == PieceType.entries.size

    fun localTemplateDir(): File = File(context.filesDir, FILES_SUBDIR)

    companion object {
        const val TEMPLATE_SIZE = 48
        const val NORM_SIZE = 32
        const val TEMPLATE_SCHEMA_VERSION = 2
        const val SCHEMA_FILE_NAME = ".schema_version"

        private const val ASSETS_DIR = "templates/neo"
        private const val FILES_SUBDIR = "templates/neo"

        fun validateTemplatesHealth(templates: Map<PieceType, PieceTemplate>): TemplateHealthResult {
            val issues = mutableListOf<String>()
            for (piece in PieceType.entries) {
                val tmpl = templates[piece]
                if (tmpl == null) {
                    issues.add("${piece.code}.png hilang")
                    continue
                }
                if (tmpl.fgAreaRatio < 0.08f || tmpl.fgAreaRatio > 0.68f) {
                    issues.add("${piece.code}.png area tidak wajar (${String.format("%.2f", tmpl.fgAreaRatio)})")
                }
                if (tmpl.shape.bboxWidthRatio < 0.20f || tmpl.shape.bboxHeightRatio < 0.26f) {
                    issues.add("${piece.code}.png terlalu kecil/kosong")
                }
                if (piece.isWhite && tmpl.coreMeanLuma < 150f) {
                    issues.add("${piece.code}.png inti terlalu gelap (${tmpl.coreMeanLuma.roundToInt()})")
                }
                if (!piece.isWhite && tmpl.coreMeanLuma > 135f) {
                    issues.add("${piece.code}.png inti terlalu terang (${tmpl.coreMeanLuma.roundToInt()})")
                }
            }

            // Pastikan pasangan paling kritis (wp vs wr dan bp vs br) tidak korup / tertukar / identik
            checkPawnVsRookDistinct(templates[PieceType.WP], templates[PieceType.WR], "wp", "wr", issues)
            checkPawnVsRookDistinct(templates[PieceType.BP], templates[PieceType.BR], "bp", "br", issues)

            return TemplateHealthResult(isHealthy = issues.isEmpty(), issues = issues)
        }

        private fun checkPawnVsRookDistinct(
            pawn: PieceTemplate?,
            rook: PieceTemplate?,
            pawnName: String,
            rookName: String,
            issues: MutableList<String>
        ) {
            if (pawn == null || rook == null) return
            val rawIou = computeMaskIoU(pawn.shape.mask48, rook.shape.mask48)
            val normIou = computeMaskIoU(pawn.shape.normMask32, rook.shape.normMask32)
            val areaDiff = abs(rook.fgAreaRatio - pawn.fgAreaRatio)
            val topWidthDiff = abs(rook.shape.topWidthRatio - pawn.shape.topWidthRatio)
            if (rawIou > 0.88f && normIou > 0.90f && areaDiff < 0.03f && topWidthDiff < 0.08f) {
                issues.add("$pawnName/$rookName terlalu mirip (rawIoU=${String.format("%.2f", rawIou)})")
            }
        }

        fun computeMaskIoU(a: FloatArray, b: FloatArray): Float {
            var inter = 0f
            var uni = 0f
            val n = min(a.size, b.size)
            for (i in 0 until n) {
                inter += min(a[i], b[i])
                uni += max(a[i], b[i])
            }
            return if (uni > 1e-4f) inter / uni else 0f
        }

        fun buildTemplate(pieceType: PieceType, source: Bitmap): PieceTemplate {
            val scaled = if (source.width == TEMPLATE_SIZE && source.height == TEMPLATE_SIZE) {
                source
            } else {
                Bitmap.createScaledBitmap(source, TEMPLATE_SIZE, TEMPLATE_SIZE, true)
            }

            val total = TEMPLATE_SIZE * TEMPLATE_SIZE
            val pixels = IntArray(total)
            scaled.getPixels(pixels, 0, TEMPLATE_SIZE, 0, 0, TEMPLATE_SIZE, TEMPLATE_SIZE)
            if (scaled !== source) {
                scaled.recycle()
            }

            return buildTemplateFromPixels(pieceType, pixels)
        }

        fun buildTemplateFromPixels(pieceType: PieceType, pixels: IntArray): PieceTemplate {
            val total = TEMPLATE_SIZE * TEMPLATE_SIZE
            val alphaMask = FloatArray(total)
            val luma01 = FloatArray(total)
            var fgCount = 0
            var lumaSum = 0f

            for (i in 0 until total) {
                val p = pixels[i]
                val a = ((p ushr 24) and 0xFF) / 255f
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                val y = (0.299f * r + 0.587f * g + 0.114f * b) / 255f

                alphaMask[i] = a
                luma01[i] = y
                if (a > 0.25f) {
                    fgCount++
                    lumaSum += y
                }
            }

            val mean = if (fgCount > 0) lumaSum / fgCount else 0f
            val grayFeatures = FloatArray(total)
            var normSq = 0f
            for (i in 0 until total) {
                if (alphaMask[i] > 0.25f) {
                    val v = (luma01[i] - mean) * alphaMask[i]
                    grayFeatures[i] = v
                    normSq += v * v
                }
            }
            val norm = sqrt(normSq.toDouble()).toFloat()
            if (norm > 1e-5f) {
                for (i in 0 until total) {
                    grayFeatures[i] /= norm
                }
            }

            val coreStats = computeErodedCoreStats(alphaMask, luma01, TEMPLATE_SIZE)
            val shape = computeNormalizedShapeFeatures(alphaMask, luma01, TEMPLATE_SIZE)

            return PieceTemplate(
                pieceType = pieceType,
                size = TEMPLATE_SIZE,
                alphaMask = alphaMask,
                grayFeatures = grayFeatures,
                fgAreaRatio = shape.fgAreaRatio,
                coreMeanLuma = coreStats.trimmedMeanLuma,
                shape = shape
            )
        }

        /**
         * Menghasilkan fitur bentuk ternormalisasi ke bounding box ketat foreground (32x32),
         * rasio ukuran (area/lebar/tinggi terhadap petak 48x48), lebar puncak (top 25%),
         * serta kepadatan 4 pita horizontal untuk memisahkan pion (kepala bulat sempit)
         * dari benteng (mahkota kotak lebar & datar).
         */
        fun computeNormalizedShapeFeatures(
            mask48: FloatArray,
            luma01: FloatArray,
            size: Int = TEMPLATE_SIZE
        ): NormalizedShapeFeatures {
            var minX = size
            var maxX = -1
            var minY = size
            var maxY = -1
            var fgCount = 0

            for (y in 0 until size) {
                val row = y * size
                for (x in 0 until size) {
                    if (mask48[row + x] > 0.35f) {
                        fgCount++
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }

            val normTotal = NORM_SIZE * NORM_SIZE
            if (fgCount == 0 || maxX < minX || maxY < minY) {
                return NormalizedShapeFeatures(
                    mask48 = mask48,
                    normMask32 = FloatArray(normTotal),
                    normGray32 = FloatArray(normTotal),
                    fgAreaRatio = 0f,
                    bboxWidthRatio = 0f,
                    bboxHeightRatio = 0f,
                    topWidthRatio = 0f,
                    bandDensities = FloatArray(4)
                )
            }

            val bw = maxX - minX + 1
            val bh = maxY - minY + 1

            val normMask32 = FloatArray(normTotal)
            val normLuma32 = FloatArray(normTotal)
            var normFgCount = 0
            var normLumaSum = 0f

            for (ny in 0 until NORM_SIZE) {
                val sy = (minY + ((ny + 0.5f) * bh / NORM_SIZE).toInt()).coerceIn(0, size - 1)
                val srcRow = sy * size
                val dstRow = ny * NORM_SIZE
                for (nx in 0 until NORM_SIZE) {
                    val sx = (minX + ((nx + 0.5f) * bw / NORM_SIZE).toInt()).coerceIn(0, size - 1)
                    val m = mask48[srcRow + sx]
                    val l = luma01[srcRow + sx]
                    normMask32[dstRow + nx] = m
                    normLuma32[dstRow + nx] = l
                    if (m > 0.35f) {
                        normFgCount++
                        normLumaSum += l
                    }
                }
            }

            val meanL = if (normFgCount > 0) normLumaSum / normFgCount else 0f
            val normGray32 = FloatArray(normTotal)
            var normSq = 0f
            for (i in 0 until normTotal) {
                if (normMask32[i] > 0.35f) {
                    val v = (normLuma32[i] - meanL) * normMask32[i]
                    normGray32[i] = v
                    normSq += v * v
                }
            }
            val vecNorm = sqrt(normSq.toDouble()).toFloat()
            if (vecNorm > 1e-5f) {
                for (i in 0 until normTotal) normGray32[i] /= vecNorm
            }

            // Hitung kepadatan 4 pita horizontal (0=atas 0..25%, 3=bawah 75..100%)
            val bandDensities = FloatArray(4)
            val bandH = NORM_SIZE / 4
            for (b in 0..3) {
                var sum = 0f
                val y0 = b * bandH
                val y1 = y0 + bandH
                for (y in y0 until y1) {
                    val row = y * NORM_SIZE
                    for (x in 0 until NORM_SIZE) {
                        sum += normMask32[row + x]
                    }
                }
                bandDensities[b] = sum / (bandH * NORM_SIZE)
            }

            // Hitung rata-rata lebar horizontal aktif pada pita atas (0..25% tinggi bidak)
            var topSpanSum = 0f
            var topActiveRows = 0
            for (y in 0 until bandH) {
                val row = y * NORM_SIZE
                var rowMinX = NORM_SIZE
                var rowMaxX = -1
                for (x in 0 until NORM_SIZE) {
                    if (normMask32[row + x] > 0.35f) {
                        if (x < rowMinX) rowMinX = x
                        if (x > rowMaxX) rowMaxX = x
                    }
                }
                if (rowMaxX >= rowMinX) {
                    topSpanSum += (rowMaxX - rowMinX + 1).toFloat() / NORM_SIZE
                    topActiveRows++
                }
            }
            val topWidthRatio = if (topActiveRows > 0) topSpanSum / topActiveRows else 0f

            return NormalizedShapeFeatures(
                mask48 = mask48,
                normMask32 = normMask32,
                normGray32 = normGray32,
                fgAreaRatio = fgCount.toFloat() / (size * size),
                bboxWidthRatio = bw.toFloat() / size,
                bboxHeightRatio = bh.toFloat() / size,
                topWidthRatio = topWidthRatio,
                bandDensities = bandDensities
            )
        }

        /**
         * Menghitung median & trimmed mean (kuartil tengah 25%..75%) pada piksel INTI bidak
         * setelah erosi 1-2 piksel sehingga piksel anti-aliasing maupun outline luar tidak
         * mengacaukan deteksi Putih vs Hitam.
         */
        fun computeErodedCoreStats(
            mask: FloatArray,
            luma01: FloatArray,
            size: Int
        ): CoreLuminanceStats {
            val binary = BooleanArray(size * size) { mask[it] > 0.45f }
            val eroded1 = erodeOnce(binary, size)
            val eroded2 = erodeOnce(eroded1, size)

            var activeMask = eroded2
            var activeCount = countTrue(activeMask)
            if (activeCount < 16) {
                activeMask = eroded1
                activeCount = countTrue(activeMask)
            }
            if (activeCount < 8) {
                activeMask = binary
                activeCount = countTrue(activeMask)
            }
            if (activeCount == 0) {
                return CoreLuminanceStats(128f, 128f, 0)
            }

            val coreLumas = FloatArray(activeCount)
            var idx = 0
            for (i in activeMask.indices) {
                if (activeMask[i]) {
                    coreLumas[idx++] = luma01[i] * 255f
                }
            }
            coreLumas.sort()

            val median = coreLumas[activeCount / 2]
            val lowIdx = (activeCount * 0.25f).toInt().coerceIn(0, activeCount - 1)
            val highIdx = (activeCount * 0.75f).toInt().coerceIn(lowIdx + 1, activeCount)
            var sum = 0f
            for (k in lowIdx until highIdx) {
                sum += coreLumas[k]
            }
            val trimmedMean = sum / (highIdx - lowIdx).coerceAtLeast(1)

            return CoreLuminanceStats(
                medianLuma = median,
                trimmedMeanLuma = trimmedMean,
                sampleCount = activeCount
            )
        }

        fun getErodedCoreMask(mask: FloatArray, size: Int): BooleanArray {
            val binary = BooleanArray(size * size) { mask[it] > 0.45f }
            val eroded1 = erodeOnce(binary, size)
            val eroded2 = erodeOnce(eroded1, size)
            return when {
                countTrue(eroded2) >= 16 -> eroded2
                countTrue(eroded1) >= 8 -> eroded1
                else -> binary
            }
        }

        private fun erodeOnce(src: BooleanArray, size: Int): BooleanArray {
            val dst = BooleanArray(size * size)
            for (y in 1 until size - 1) {
                val row = y * size
                for (x in 1 until size - 1) {
                    val idx = row + x
                    if (src[idx] &&
                        src[idx - 1] &&
                        src[idx + 1] &&
                        src[idx - size] &&
                        src[idx + size]
                    ) {
                        dst[idx] = true
                    }
                }
            }
            return dst
        }

        private fun countTrue(arr: BooleanArray): Int {
            var c = 0
            for (b in arr) if (b) c++
            return c
        }
    }
}
