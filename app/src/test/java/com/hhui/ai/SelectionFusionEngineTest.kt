package com.hhui.ai

import com.hhui.ai.SelectionFusionEngine.PixelRect
import com.hhui.ai.SelectionFusionEngine.PixelSize
import com.hhui.ai.SelectionFusionEngine.Rgb
import com.hhui.ai.SelectionFusionEngine.RgbOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SelectionFusionEngineTest {

    @Test
    fun computePaddedRect_uniformExpansionPreservesAspectRatio() {
        val bounds = PixelSize(2000, 2000)
        val rect = PixelRect(500, 600, 400, 200) // 2:1
        val padded = SelectionFusionEngine.computePaddedRect(rect, bounds, 0.1f)

        // 1 + 2 * 0.1 = 1.2x
        assertEquals(480, padded.w)
        assertEquals(240, padded.h)
        // Centered around rect
        assertEquals(460, padded.x)
        assertEquals(580, padded.y)
        // Aspect ratio strictly preserved
        assertTrue(SelectionFusionEngine.ratioMatches(
            SelectionFusionEngine.rectRatio(rect),
            SelectionFusionEngine.rectRatio(padded)
        ))
        // Padded fully contains rect
        assertTrue(padded.x <= rect.x && padded.y <= rect.y)
        assertTrue(padded.x + padded.w >= rect.x + rect.w)
        assertTrue(padded.y + padded.h >= rect.y + rect.h)
    }

    @Test
    fun computePaddedRect_nearEdgesSlidesInsideWithoutSquashingRatio() {
        val bounds = PixelSize(1000, 1000)
        // Top-left corner selection (16:9-ish: 320x180)
        val topLeft = PixelRect(0, 0, 320, 180)
        val paddedTL = SelectionFusionEngine.computePaddedRect(topLeft, bounds, 0.1f)

        assertEquals(0, paddedTL.x)
        assertEquals(0, paddedTL.y)
        assertEquals(384, paddedTL.w)
        assertEquals(216, paddedTL.h)
        assertTrue(SelectionFusionEngine.ratioMatches(
            SelectionFusionEngine.rectRatio(topLeft),
            SelectionFusionEngine.rectRatio(paddedTL)
        ))

        // Bottom-right corner selection
        val bottomRight = PixelRect(680, 820, 320, 180)
        val paddedBR = SelectionFusionEngine.computePaddedRect(bottomRight, bounds, 0.1f)

        assertEquals(1000 - 384, paddedBR.x)
        assertEquals(1000 - 216, paddedBR.y)
        assertEquals(384, paddedBR.w)
        assertEquals(216, paddedBR.h)
        assertTrue(paddedBR.x >= 0 && paddedBR.y >= 0)
        assertTrue(paddedBR.x + paddedBR.w <= bounds.w)
        assertTrue(paddedBR.y + paddedBR.h <= bounds.h)
        assertTrue(paddedBR.x <= bottomRight.x && paddedBR.y <= bottomRight.y)
    }

    @Test
    fun computeCenterAlignCrop_alignsRatioMismatchByCenterCropping() {
        val target = PixelRect(100, 100, 480, 270) // 16:9 (1.777...)
        // Model returns slightly taller 3:2 image (1500x1000)
        val crop = SelectionFusionEngine.computeCenterAlignCrop(PixelSize(1500, 1000), target)

        assertEquals(1500, crop.w)
        assertEquals(844, crop.h)
        assertEquals(0, crop.x)
        assertEquals(78, crop.y)
        assertTrue(SelectionFusionEngine.ratioMatches(
            SelectionFusionEngine.rectRatio(crop),
            SelectionFusionEngine.rectRatio(target)
        ))

        // Within 1% tolerance -> no crop needed
        val exact = SelectionFusionEngine.computeCenterAlignCrop(PixelSize(960, 540), target)
        assertEquals(PixelRect(0, 0, 960, 540), exact)
    }

    @Test
    fun ringColorMatch_excludesInnerAndClampsTo24PreservingAlpha() {
        val w = 10
        val h = 10
        val inner = PixelRect(2, 2, 6, 6)

        // Original: ring = (100, 150, 200), inner = (0, 0, 0) (must be ignored!)
        val orig = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x in 2 until 8 && y in 2 until 8) 0xFF000000.toInt()
            else (0xFF shl 24) or (100 shl 16) or (150 shl 8) or 200
        }
        // Patch: ring = (40, 210, 190), inner = (255, 255, 255), alpha = 0x80
        val patch = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x in 2 until 8 && y in 2 until 8) (0x80 shl 24) or (255 shl 16) or (255 shl 8) or 255
            else (0x80 shl 24) or (40 shl 16) or (210 shl 8) or 190
        }

        val origMean = SelectionFusionEngine.ringMeanArgb(orig, w, h, inner)
        val patchMean = SelectionFusionEngine.ringMeanArgb(patch, w, h, inner)
        assertEquals(100.0, origMean.r, 1e-6)
        assertEquals(150.0, origMean.g, 1e-6)
        assertEquals(200.0, origMean.b, 1e-6)
        assertEquals(40.0, patchMean.r, 1e-6)
        assertEquals(210.0, patchMean.g, 1e-6)
        assertEquals(190.0, patchMean.b, 1e-6)

        // Diff = (+60, -60, +10) -> clamped to (+24, -24, +10)
        val offset = SelectionFusionEngine.limitedColorOffset(origMean, patchMean, 24)
        assertEquals(RgbOffset(24, -24, 10), offset)

        SelectionFusionEngine.applyColorOffsetInPlace(patch, offset)
        // Check a ring pixel: (40+24=64, 210-24=186, 190+10=200), alpha stays 0x80
        val p0 = patch[0]
        assertEquals(0x80, (p0 ushr 24) and 0xFF)
        assertEquals(64, (p0 ushr 16) and 0xFF)
        assertEquals(186, (p0 ushr 8) and 0xFF)
        assertEquals(200, p0 and 0xFF)
        // Check an inner pixel clamped at 255: (255, 231, 255), alpha stays 0x80
        val pInner = patch[3 * w + 3]
        assertEquals(0x80, (pInner ushr 24) and 0xFF)
        assertEquals(255, (pInner ushr 16) and 0xFF)
        assertEquals(231, (pInner ushr 8) and 0xFF)
        assertEquals(255, pInner and 0xFF)
    }

    @Test
    fun featherMask_keepsInnerOpaqueAndTapersRingSmoothly() {
        val padded = PixelSize(120, 120)
        val inner = PixelRect(10, 10, 100, 100)
        val mask = SelectionFusionEngine.featherMaskAlpha(padded, inner, applyBlur = true)

        // Every pixel inside inner MUST stay strictly 255
        for (y in inner.y until inner.y + inner.h) {
            for (x in inner.x until inner.x + inner.w) {
                assertEquals("Inner pixel ($x,$y) must be opaque", 255, mask[y * padded.w + x])
            }
        }
        // Outer corner must be near 0
        assertTrue(mask[0] <= 5)
        // Mid-ring pixel (x=5, y=60) should be around smoothstep(0.5) = 0.5 -> ~128
        val mid = mask[60 * padded.w + 5]
        assertTrue("Mid ring alpha should be ~128, got $mid", abs(mid - 128) <= 8)
    }

    @Test
    fun fitRectToRatio_shrinksOnlyAndKeepsCenter() {
        val r = PixelRect(100, 100, 400, 400)
        val fitted = SelectionFusionEngine.fitRectToRatio(r, 16.0 / 9.0)
        assertEquals(400, fitted.w)
        assertEquals(225, fitted.h)
        assertEquals(100, fitted.x)
        assertEquals(188, fitted.y)
        assertFalse(fitted.w > r.w || fitted.h > r.h)
    }
}
