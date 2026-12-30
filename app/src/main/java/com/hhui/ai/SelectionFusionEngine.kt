package com.hhui.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.graphics.Rect
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 纯 Kotlin 局部选区提取与无损融合引擎（1:1 移植自空界画布 fusionPlan / extractSelection / fusionBlend / fuseNode）。
 * 零第三方依赖：纯几何与像素算法可直接运行于 JVM 单测，位图合成仅使用 Android Bitmap / Canvas。
 */
object SelectionFusionEngine {

    const val FUSION_MAX_PATCHES = 16
    const val FUSION_MIN_EDGE = 32
    const val FUSION_MAX_PIXELS = 100_000_000L
    const val FUSION_PADDING_RATIO = 0.1f
    const val FUSION_RATIO_TOLERANCE = 0.01
    const val FUSION_FEATHER_BLUR_PX = 0.8f
    const val FUSION_COLOR_MATCH_LIMIT = 24

    data class PixelRect(val x: Int, val y: Int, val w: Int, val h: Int) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("x", x)
            put("y", y)
            put("w", w)
            put("h", h)
        }

        companion object {
            fun fromJson(obj: JSONObject): PixelRect = PixelRect(
                x = obj.optInt("x", 0),
                y = obj.optInt("y", 0),
                w = obj.optInt("w", 0),
                h = obj.optInt("h", 0)
            )
        }
    }

    data class PixelSize(val w: Int, val h: Int)

    data class Rgb(val r: Double, val g: Double, val b: Double)

    data class RgbOffset(val r: Int, val g: Int, val b: Int) {
        fun isZero(): Boolean = r == 0 && g == 0 && b == 0

        fun toJson(): JSONObject = JSONObject().apply {
            put("r", r)
            put("g", g)
            put("b", b)
        }
    }

    data class SelectionContext(
        val sourcePath: String,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val rect: PixelRect,
        val paddedRect: PixelRect,
        val paddingRatio: Float = FUSION_PADDING_RATIO
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("sourcePath", sourcePath)
            put("sourceWidth", sourceWidth)
            put("sourceHeight", sourceHeight)
            put("rect", rect.toJson())
            put("paddedRect", paddedRect.toJson())
            put("paddingRatio", paddingRatio.toDouble())
        }

        companion object {
            fun fromJson(obj: JSONObject): SelectionContext = SelectionContext(
                sourcePath = obj.optString("sourcePath", ""),
                sourceWidth = obj.optInt("sourceWidth", 0),
                sourceHeight = obj.optInt("sourceHeight", 0),
                rect = PixelRect.fromJson(obj.getJSONObject("rect")),
                paddedRect = PixelRect.fromJson(obj.getJSONObject("paddedRect")),
                paddingRatio = obj.optDouble("paddingRatio", FUSION_PADDING_RATIO.toDouble()).toFloat()
            )
        }
    }

    data class ExtractResult(
        val cropPath: String,
        val context: SelectionContext
    )

    data class FusionResult(
        val outputPath: String,
        val width: Int,
        val height: Int,
        val colorMatchApplied: Boolean,
        val appliedOffset: RgbOffset
    )

    // ==================== 1. 纯几何算法 (fusionPlan.ts) ====================

    fun rectRatio(rect: PixelRect): Double = if (rect.h > 0) rect.w.toDouble() / rect.h.toDouble() else 1.0

    fun ratioMatches(a: Double, b: Double, tolerance: Double = FUSION_RATIO_TOLERANCE): Boolean {
        if (a <= 0.0 || b <= 0.0) return false
        return abs(a - b) / b <= tolerance
    }

    fun ratioValueOf(label: String?): Double? {
        if (label.isNullOrBlank()) return null
        val m = Regex("^\\s*(\\d+(?:\\.\\d+)?)\\s*[:/]\\s*(\\d+(?:\\.\\d+)?)\\s*$").matchEntire(label)
            ?: return null
        val w = m.groupValues[1].toDoubleOrNull() ?: return null
        val h = m.groupValues[2].toDoubleOrNull() ?: return null
        if (!w.isFinite() || !h.isFinite() || w <= 0.0 || h <= 0.0) return null
        return w / h
    }

    /** 将矩形夹进 [0, bounds]，尺寸不放大、位置平移 */
    fun clampRect(rect: PixelRect, bounds: PixelSize): PixelRect {
        val bw = max(1, bounds.w)
        val bh = max(1, bounds.h)
        val w = max(1, min(rect.w, bw))
        val h = max(1, min(rect.h, bh))
        val x = rect.x.coerceIn(0, max(0, bw - w))
        val y = rect.y.coerceIn(0, max(0, bh - h))
        return PixelRect(x, y, w, h)
    }

    /** 只缩不放、保持中心不动地收缩到指定长宽比 */
    fun fitRectToRatio(rect: PixelRect, ratio: Double): PixelRect {
        if (ratio <= 0.0 || rect.w <= 0 || rect.h <= 0) return rect
        val current = rect.w.toDouble() / rect.h.toDouble()
        if (abs(current - ratio) < 1e-6) return rect
        var w = rect.w.toDouble()
        var h = rect.h.toDouble()
        if (current > ratio) {
            w = rect.h.toDouble() * ratio
        } else {
            h = rect.w.toDouble() / ratio
        }
        return PixelRect(
            x = (rect.x + (rect.w - w) / 2.0).roundToInt(),
            y = (rect.y + (rect.h - h) / 2.0).roundToInt(),
            w = max(1, w.roundToInt()),
            h = max(1, h.roundToInt())
        )
    }

    /**
     * 等比外扩选区（1:1 对齐 fusionPlan.ts 的 paddedRectOf）：
     * 1. 宽高按统一系数 scale = min(1 + 2p, bounds.w/rect.w, bounds.h/rect.h) 等比缩放；
     * 2. max(rect.w, round(rect.w * scale)) 保证窗口完整包含原选区；
     * 3. 靠边时整体平移回图内而不单轴压扁。
     */
    fun computePaddedRect(
        rect: PixelRect,
        bounds: PixelSize,
        paddingRatio: Float = FUSION_PADDING_RATIO
    ): PixelRect {
        val p = paddingRatio.coerceIn(0f, 0.5f).toDouble()
        val clamped = clampRect(rect, bounds)
        if (clamped.w <= 0 || clamped.h <= 0) return clampRect(PixelRect(clamped.x, clamped.y, 1, 1), bounds)

        val desired = 1.0 + 2.0 * p
        val available = min(bounds.w.toDouble() / clamped.w.toDouble(), bounds.h.toDouble() / clamped.h.toDouble())
        val scale = min(desired, available)
        val w = min(bounds.w, max(clamped.w, (clamped.w * scale).roundToInt()))
        val h = min(bounds.h, max(clamped.h, (clamped.h * scale).roundToInt()))

        fun placeAxis(start: Int, length: Int, target: Int, imageLength: Int): Int {
            val ideal = start - floor((target - length) / 2.0).toInt()
            val minimum = max(0, start + length - target)
            val maximum = min(start, imageLength - target)
            return min(max(ideal, minimum), maximum)
        }

        return PixelRect(
            x = placeAxis(clamped.x, clamped.w, w, bounds.w),
            y = placeAxis(clamped.y, clamped.h, h, bounds.h),
            w = w,
            h = h
        )
    }

    /**
     * 当模型返回局部图与 paddedRect 长宽比误差超过 1% 时，按中心微裁出与 paddedRect 等比的源区域，避免拉伸变形。
     */
    fun computeCenterAlignCrop(patchSize: PixelSize, targetRect: PixelRect): PixelRect {
        if (patchSize.w <= 0 || patchSize.h <= 0 || targetRect.w <= 0 || targetRect.h <= 0) {
            return PixelRect(0, 0, max(1, patchSize.w), max(1, patchSize.h))
        }
        val patchRatio = patchSize.w.toDouble() / patchSize.h.toDouble()
        val targetRatio = rectRatio(targetRect)
        if (ratioMatches(patchRatio, targetRatio)) {
            return PixelRect(0, 0, patchSize.w, patchSize.h)
        }
        return fitRectToRatio(PixelRect(0, 0, patchSize.w, patchSize.h), targetRatio)
    }

    // ==================== 2. 色彩匹配与羽化算法 (fusionBlend.ts) ====================

    fun innerRectOf(rect: PixelRect, padded: PixelRect): PixelRect = PixelRect(
        x = rect.x - padded.x,
        y = rect.y - padded.y,
        w = rect.w,
        h = rect.h
    )

    fun smoothstep(t: Double): Double {
        val x = t.coerceIn(0.0, 1.0)
        return x * x * (3.0 - 2.0 * x)
    }

    /**
     * 羽化剖面（1:1 对齐 fusionBlend.ts 的 featherAlpha）：
     * smoothstep(min(wx, wy))，inner 选区内部恒为 1.0。
     */
    fun featherAlpha(x: Int, y: Int, padded: PixelSize, inner: PixelRect): Double {
        val left = inner.x
        val top = inner.y
        val right = inner.x + inner.w
        val bottom = inner.y + inner.h

        val wx: Double = when {
            x < left -> x.toDouble() / max(1, left).toDouble()
            x >= right -> (padded.w - 1 - x).toDouble() / max(1, padded.w - right).toDouble()
            else -> 1.0
        }

        val wy: Double = when {
            y < top -> y.toDouble() / max(1, top).toDouble()
            y >= bottom -> (padded.h - 1 - y).toDouble() / max(1, padded.h - bottom).toDouble()
            else -> 1.0
        }

        return smoothstep(min(wx, wy))
    }

    /** 生成整张羽化 Alpha 遮罩（0..255），含 0.8px 轻微高斯平滑并强制 inner 内部 = 255 */
    fun featherMaskAlpha(padded: PixelSize, inner: PixelRect, applyBlur: Boolean = true): IntArray {
        val w = max(0, padded.w)
        val h = max(0, padded.h)
        val raw = IntArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                raw[row + x] = (255.0 * featherAlpha(x, y, padded, inner)).roundToInt().coerceIn(0, 255)
            }
        }
        if (!applyBlur || w < 3 || h < 3) return raw

        // 0.8px 可分离 3-tap 近似高斯核（sigma ≈ 0.8 -> weights [0.22, 0.56, 0.22]），抹平折线后把 inner 补回 255
        val k0 = 0.22
        val k1 = 0.56
        val tmp = DoubleArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val xm = max(0, x - 1)
                val xp = min(w - 1, x + 1)
                tmp[row + x] = raw[row + xm] * k0 + raw[row + x] * k1 + raw[row + xp] * k0
            }
        }
        val out = IntArray(w * h)
        val left = inner.x
        val top = inner.y
        val right = inner.x + inner.w
        val bottom = inner.y + inner.h
        for (y in 0 until h) {
            val ym = max(0, y - 1) * w
            val y0 = y * w
            val yp = min(h - 1, y + 1) * w
            val insideY = y in top until bottom
            for (x in 0 until w) {
                if (insideY && x in left until right) {
                    out[y0 + x] = 255
                } else {
                    val v = tmp[ym + x] * k0 + tmp[y0 + x] * k1 + tmp[yp + x] * k0
                    out[y0 + x] = v.roundToInt().coerceIn(0, 255)
                }
            }
        }
        return out
    }

    /** 仅采样外扩环带（paddedRect 扣掉 inner）计算 RGB 均值 */
    fun ringMeanArgb(pixels: IntArray, width: Int, height: Int, inner: PixelRect): Rgb {
        var rSum = 0.0
        var gSum = 0.0
        var bSum = 0.0
        var count = 0L
        val left = inner.x
        val top = inner.y
        val right = inner.x + inner.w
        val bottom = inner.y + inner.h
        for (y in 0 until height) {
            val insideY = y in top until bottom
            val row = y * width
            for (x in 0 until width) {
                if (insideY && x in left until right) continue
                val argb = pixels[row + x]
                rSum += (argb ushr 16) and 0xFF
                gSum += (argb ushr 8) and 0xFF
                bSum += argb and 0xFF
                count++
            }
        }
        if (count == 0L) return Rgb(0.0, 0.0, 0.0)
        return Rgb(rSum / count, gSum / count, bSum / count)
    }

    /** 受限色彩偏移：原图均值 − 补丁均值，单通道钳位在 [-limit, +limit]（默认 ±24） */
    fun limitedColorOffset(
        originalMean: Rgb,
        patchMean: Rgb,
        limit: Int = FUSION_COLOR_MATCH_LIMIT
    ): RgbOffset {
        fun clampOffset(v: Double): Int = v.roundToInt().coerceIn(-limit, limit)
        return RgbOffset(
            r = clampOffset(originalMean.r - patchMean.r),
            g = clampOffset(originalMean.g - patchMean.g),
            b = clampOffset(originalMean.b - patchMean.b)
        )
    }

    /** 逐像素应用受限色偏（仅修改 RGB 并钳位 0..255，完全保留原 Alpha） */
    fun applyColorOffsetInPlace(pixels: IntArray, offset: RgbOffset) {
        if (offset.isZero()) return
        for (i in pixels.indices) {
            val argb = pixels[i]
            val a = (argb ushr 24) and 0xFF
            val r = (((argb ushr 16) and 0xFF) + offset.r).coerceIn(0, 255)
            val g = (((argb ushr 8) and 0xFF) + offset.g).coerceIn(0, 255)
            val b = ((argb and 0xFF) + offset.b).coerceIn(0, 255)
            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    /** 将羽化遮罩乘到补丁像素的 Alpha 通道，同时保持 RGB 不变、inner 区域 Alpha = 255 */
    fun applyFeatherMaskInPlace(pixels: IntArray, width: Int, height: Int, inner: PixelRect) {
        val mask = featherMaskAlpha(PixelSize(width, height), inner, applyBlur = true)
        for (i in pixels.indices) {
            val argb = pixels[i]
            val origA = (argb ushr 24) and 0xFF
            val newA = (origA * mask[i] + 127) / 255
            pixels[i] = (newA shl 24) or (argb and 0x00FFFFFF)
        }
    }

    // ==================== 3. Android Bitmap 选区提取与无损融合 ====================

    private fun readExifOrientation(file: File): Int {
        return try {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Throwable) {
            ExifInterface.ORIENTATION_NORMAL
        }
    }

    private fun isSwappedExif(orientation: Int): Boolean {
        return orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
            orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE
    }

    private fun buildExifMatrix(orientation: Int): Matrix {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
        }
        return m
    }

    private fun mapOrientedRectToRaw(r: PixelRect, rawW: Int, rawH: Int, orientation: Int): Rect {
        val x = r.x
        val y = r.y
        val w = r.w
        val h = r.h
        val raw = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> Rect(y, rawH - (x + w), y + h, rawH - x)
            ExifInterface.ORIENTATION_ROTATE_180 -> Rect(rawW - (x + w), rawH - (y + h), rawW - x, rawH - y)
            ExifInterface.ORIENTATION_ROTATE_270 -> Rect(rawW - (y + h), x, rawW - y, x + w)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Rect(rawW - (x + w), y, rawW - x, y + h)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> Rect(x, rawH - (y + h), x + w, rawH - y)
            ExifInterface.ORIENTATION_TRANSPOSE -> Rect(y, x, y + h, x + w)
            ExifInterface.ORIENTATION_TRANSVERSE -> Rect(rawW - (y + h), rawH - (x + w), rawW - y, rawH - x)
            else -> Rect(x, y, x + w, y + h)
        }
        val left = raw.left.coerceIn(0, max(0, rawW - 1))
        val top = raw.top.coerceIn(0, max(0, rawH - 1))
        val right = raw.right.coerceIn(left + 1, rawW)
        val bottom = raw.bottom.coerceIn(top + 1, rawH)
        return Rect(left, top, right, bottom)
    }

    fun extractSelection(
        sourceFile: File,
        rawRect: PixelRect,
        ratioLabel: String? = null,
        paddingRatio: Float = FUSION_PADDING_RATIO,
        outputFile: File
    ): ExtractResult {
        require(sourceFile.exists()) { "原图文件不存在: ${sourceFile.absolutePath}" }
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(sourceFile.absolutePath, boundsOpts)
        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        if (rawW <= 0 || rawH <= 0) {
            throw IllegalStateException("无法解析原图尺寸")
        }
        val orientation = readExifOrientation(sourceFile)
        val orientedW = if (isSwappedExif(orientation)) rawH else rawW
        val orientedH = if (isSwappedExif(orientation)) rawW else rawH
        val bounds = PixelSize(orientedW, orientedH)

        val ratio = ratioValueOf(ratioLabel)
        val locked = if (ratio != null) fitRectToRatio(rawRect, ratio) else rawRect
        val rect = clampRect(locked, bounds)
        val padded = computePaddedRect(rect, bounds, paddingRatio)

        if (min(padded.w, padded.h) < FUSION_MIN_EDGE) {
            throw IllegalArgumentException("选区太小（短边至少 ${FUSION_MIN_EDGE}px），请重新框选")
        }
        if (padded.w.toLong() * padded.h.toLong() > FUSION_MAX_PIXELS) {
            throw IllegalArgumentException("选区面积超出上限，请适当缩小选区")
        }

        val rawCropR = mapOrientedRectToRaw(padded, rawW, rawH, orientation)
        var rawPatch: Bitmap? = null
        var cropBitmap: Bitmap? = null
        var fullSrcBitmap: Bitmap? = null
        try {
            // 直接用 BitmapRegionDecoder 解码原始未旋转区域，再仅旋转这一小块选区（极速、零整图解码）
            rawPatch = try {
                @Suppress("DEPRECATION")
                val decoder = BitmapRegionDecoder.newInstance(sourceFile.absolutePath, false)
                try {
                    val regOpts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
                    decoder?.decodeRegion(rawCropR, regOpts)
                } finally {
                    decoder?.recycle()
                }
            } catch (_: Throwable) {
                null
            }

            if (rawPatch == null) {
                val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
                fullSrcBitmap = BitmapFactory.decodeFile(sourceFile.absolutePath, opts)
                    ?: throw IllegalStateException("无法解码原图文件")
                val tmp = Bitmap.createBitmap(rawCropR.width(), rawCropR.height(), Bitmap.Config.ARGB_8888)
                val canvas = Canvas(tmp)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                canvas.drawBitmap(fullSrcBitmap, rawCropR, Rect(0, 0, rawCropR.width(), rawCropR.height()), paint)
                rawPatch = tmp
            }

            val exifMat = buildExifMatrix(orientation)
            cropBitmap = if (!exifMat.isIdentity) {
                Bitmap.createBitmap(rawPatch, 0, 0, rawPatch.width, rawPatch.height, exifMat, true)
            } else {
                rawPatch
            }

            outputFile.parentFile?.mkdirs()
            FileOutputStream(outputFile).use { fos ->
                if (!cropBitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)) {
                    throw IllegalStateException("选区 PNG 导出失败")
                }
            }

            val ctx = SelectionContext(
                sourcePath = sourceFile.absolutePath,
                sourceWidth = bounds.w,
                sourceHeight = bounds.h,
                rect = rect,
                paddedRect = padded,
                paddingRatio = paddingRatio
            )
            return ExtractResult(cropPath = outputFile.absolutePath, context = ctx)
        } finally {
            if (cropBitmap != null && cropBitmap !== rawPatch) cropBitmap.recycle()
            rawPatch?.recycle()
            fullSrcBitmap?.recycle()
        }
    }

    fun fusePatches(
        sourceFile: File,
        patches: List<Pair<SelectionContext, File>>,
        outputFile: File,
        colorMatch: Boolean = true
    ): FusionResult {
        require(sourceFile.exists()) { "原图文件不存在" }
        require(patches.isNotEmpty()) { "至少需要一张局部修改图" }
        require(patches.size <= FUSION_MAX_PATCHES) { "局部修改图最多支持 $FUSION_MAX_PATCHES 张" }

        val decodeOpts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val mutableDecodeOpts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        val srcOrientation = readExifOrientation(sourceFile)
        val exifMat = buildExifMatrix(srcOrientation)
        val srcBitmap = BitmapFactory.decodeFile(sourceFile.absolutePath, if (exifMat.isIdentity) mutableDecodeOpts else decodeOpts)
            ?: throw IllegalStateException("无法解码原图文件")
        val canvasBitmap = if (!exifMat.isIdentity) {
            val rotated = Bitmap.createBitmap(srcBitmap, 0, 0, srcBitmap.width, srcBitmap.height, exifMat, true)
            srcBitmap.recycle()
            if (rotated.isMutable) rotated else rotated.copy(Bitmap.Config.ARGB_8888, true).also { rotated.recycle() }
        } else if (srcBitmap.isMutable) {
            srcBitmap
        } else {
            srcBitmap.copy(Bitmap.Config.ARGB_8888, true).also { srcBitmap.recycle() }
        }

        var lastOffset = RgbOffset(0, 0, 0)
        try {
            val mainCanvas = Canvas(canvasBitmap)
            val hqPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            for ((ctx, patchFile) in patches) {
                if (!patchFile.exists()) throw IllegalStateException("局部图文件不存在")
                val padded = clampRect(ctx.paddedRect, PixelSize(canvasBitmap.width, canvasBitmap.height))
                if (min(padded.w, padded.h) < FUSION_MIN_EDGE) {
                    throw IllegalArgumentException("选区短边不足 ${FUSION_MIN_EDGE}px，无法融合")
                }

                val patchBitmap = BitmapFactory.decodeFile(patchFile.absolutePath, decodeOpts)
                    ?: throw IllegalStateException("无法解码局部修改图")
                var layerBitmap: Bitmap? = null
                try {
                    // 1. 比例校验：超过 1% 误差时按中心微裁对齐，避免拉伸变形
                    val alignCrop = computeCenterAlignCrop(
                        PixelSize(patchBitmap.width, patchBitmap.height),
                        padded
                    )
                    val srcCropRect = Rect(
                        alignCrop.x,
                        alignCrop.y,
                        alignCrop.x + alignCrop.w,
                        alignCrop.y + alignCrop.h
                    )

                    // 2. 高质量重采样到 paddedRect.w × paddedRect.h
                    layerBitmap = Bitmap.createBitmap(padded.w, padded.h, Bitmap.Config.ARGB_8888)
                    val layerCanvas = Canvas(layerBitmap)
                    layerCanvas.drawBitmap(
                        patchBitmap,
                        srcCropRect,
                        Rect(0, 0, padded.w, padded.h),
                        hqPaint
                    )

                    val inner = innerRectOf(ctx.rect, padded)
                    val patchPixels = IntArray(padded.w * padded.h)
                    layerBitmap.getPixels(patchPixels, 0, padded.w, 0, 0, padded.w, padded.h)

                    // 3. 外扩环带受限色彩匹配（默认开启，±24 钳位）
                    if (colorMatch) {
                        val refPixels = IntArray(padded.w * padded.h)
                        canvasBitmap.getPixels(refPixels, 0, padded.w, padded.x, padded.y, padded.w, padded.h)
                        val offset = limitedColorOffset(
                            ringMeanArgb(refPixels, padded.w, padded.h, inner),
                            ringMeanArgb(patchPixels, padded.w, padded.h, inner),
                            FUSION_COLOR_MATCH_LIMIT
                        )
                        lastOffset = offset
                        if (!offset.isZero()) {
                            applyColorOffsetInPlace(patchPixels, offset)
                        }
                    }

                    // 4. Smoothstep 羽化遮罩（含 0.8px 柔化与 inner 强制 Alpha=255）
                    applyFeatherMaskInPlace(patchPixels, padded.w, padded.h, inner)
                    layerBitmap.setPixels(patchPixels, 0, padded.w, 0, 0, padded.w, padded.h)

                    // 5. 叠加画回原图 (padded.x, padded.y)
                    mainCanvas.drawBitmap(layerBitmap, padded.x.toFloat(), padded.y.toFloat(), hqPaint)
                } finally {
                    layerBitmap?.recycle()
                    patchBitmap.recycle()
                }
            }

            outputFile.parentFile?.mkdirs()
            FileOutputStream(outputFile).use { fos ->
                if (!canvasBitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)) {
                    throw IllegalStateException("融合结果 PNG 导出失败")
                }
            }

            return FusionResult(
                outputPath = outputFile.absolutePath,
                width = canvasBitmap.width,
                height = canvasBitmap.height,
                colorMatchApplied = colorMatch,
                appliedOffset = lastOffset
            )
        } finally {
            canvasBitmap.recycle()
        }
    }
}
