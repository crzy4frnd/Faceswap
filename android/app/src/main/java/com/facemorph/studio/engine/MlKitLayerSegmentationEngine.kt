package com.facemorph.studio.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import com.facemorph.studio.model.CutoutLayerKind
import com.facemorph.studio.model.CutoutObjectLayer
import com.facemorph.studio.model.DetectedFaceData
import com.facemorph.studio.model.LayerSegmentationSummary
import com.facemorph.studio.model.SegmentedTargetLayers
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Adaptive ML Kit Segmentation + Facial Contour Object-Scanning Pipeline.
 * Automatically scans target faces for overlapping occluders (forehead/crown, hair strands,
 * jewelry/veil/glasses/maang tikka/bindi, hands/fingers, and external foreground props),
 * runs connected-component clustering, and dynamically creates 2 base layers + K object cutout layers ordered by z-depth.
 */
object MlKitLayerSegmentationEngine {

    private const val CAT_NONE = 0
    private const val CAT_FOREHEAD = 1
    private const val CAT_HAIR = 2
    private const val CAT_HAND_FINGER = 3
    private const val CAT_ACCESSORY = 4
    private const val CAT_OBJECT = 5

    private val singleImageSegmenter by lazy {
        val opts = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .build()
        Segmentation.getClient(opts)
    }

    private data class RawPersonMask(
        val width: Int,
        val height: Int,
        val confidence: FloatArray
    )

    private data class RawCluster(
        val cat: Int,
        val pixels: IntArray,
        val sumX: Long,
        val sumY: Long
    )

    private suspend fun runSelfieSegmentation(bitmap: Bitmap): RawPersonMask? {
        return suspendCancellableCoroutine { cont ->
            try {
                val input = InputImage.fromBitmap(bitmap, 0)
                singleImageSegmenter.process(input)
                    .addOnSuccessListener { mask ->
                        val mw = mask.width
                        val mh = mask.height
                        val total = mw * mh
                        if (total <= 0) {
                            if (cont.isActive) cont.resume(null)
                            return@addOnSuccessListener
                        }
                        val buf = mask.buffer
                        buf.rewind()
                        val data = FloatArray(total)
                        for (i in 0 until total) {
                            data[i] = if (buf.hasRemaining()) buf.float.coerceIn(0f, 1f) else 0f
                        }
                        if (cont.isActive) cont.resume(RawPersonMask(mw, mh, data))
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume(null)
                    }
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private fun sampleBilinearConfidence(
        mask: RawPersonMask?,
        imgX: Int,
        imgY: Int,
        imgW: Int,
        imgH: Int
    ): Float {
        if (mask == null || mask.width <= 1 || mask.height <= 1) return 1f
        val mx = (imgX.toFloat() / max(1, imgW - 1)) * (mask.width - 1)
        val my = (imgY.toFloat() / max(1, imgH - 1)) * (mask.height - 1)
        val x0 = mx.toInt().coerceIn(0, mask.width - 1)
        val y0 = my.toInt().coerceIn(0, mask.height - 1)
        val x1 = (x0 + 1).coerceAtMost(mask.width - 1)
        val y1 = (y0 + 1).coerceAtMost(mask.height - 1)
        val fx = mx - x0
        val fy = my - y0
        val mw = mask.width
        val c00 = mask.confidence[y0 * mw + x0]
        val c10 = mask.confidence[y0 * mw + x1]
        val c01 = mask.confidence[y1 * mw + x0]
        val c11 = mask.confidence[y1 * mw + x1]
        val top = c00 + (c10 - c00) * fx
        val bot = c01 + (c11 - c01) * fx
        return top + (bot - top) * fy
    }

    private fun sampleBilinearArray(
        arr: FloatArray?,
        mw: Int,
        mh: Int,
        imgX: Int,
        imgY: Int,
        imgW: Int,
        imgH: Int
    ): Float {
        if (arr == null || mw <= 1 || mh <= 1) return 0f
        val mx = (imgX.toFloat() / max(1, imgW - 1)) * (mw - 1)
        val my = (imgY.toFloat() / max(1, imgH - 1)) * (mh - 1)
        val x0 = mx.toInt().coerceIn(0, mw - 1)
        val y0 = my.toInt().coerceIn(0, mh - 1)
        val x1 = (x0 + 1).coerceAtMost(mw - 1)
        val y1 = (y0 + 1).coerceAtMost(mh - 1)
        val fx = mx - x0
        val fy = my - y0
        val v00 = arr[y0 * mw + x0]
        val v10 = arr[y0 * mw + x1]
        val v01 = arr[y1 * mw + x0]
        val v11 = arr[y1 * mw + x1]
        val top = v00 + (v10 - v00) * fx
        val bot = v01 + (v11 - v01) * fx
        return (top + (bot - top) * fy).coerceIn(0f, 1f)
    }

    private fun categoryKind(cat: Int): Pair<CutoutLayerKind, Int> = when (cat) {
        CAT_FOREHEAD -> CutoutLayerKind.FOREHEAD to 10
        CAT_HAIR -> CutoutLayerKind.HAIR to 20
        CAT_ACCESSORY -> CutoutLayerKind.ACCESSORY to 30
        CAT_HAND_FINGER -> CutoutLayerKind.HAND_FINGER to 40
        else -> CutoutLayerKind.OBJECT to 50
    }

    suspend fun extractTargetSceneLayers(
        targetBitmap: Bitmap,
        faces: List<DetectedFaceData>,
        autoMaskHair: Boolean,
        autoMaskAccessories: Boolean,
        autoMaskObjects: Boolean,
        preserveTargetLayers: Boolean = true,
        sensitivity: Int = 72,
        foreheadCutShift: Float = 0f,
        foreheadSoftness: Float = 0.50f
    ): SegmentedTargetLayers {
        val w = targetBitmap.width
        val h = targetBitmap.height

        val backgroundLayer = targetBitmap.copy(Bitmap.Config.ARGB_8888, false)
        backgroundLayer.setHasAlpha(true)

        val foreLayer = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setHasAlpha(true)
        }

        val rawMask = if (preserveTargetLayers && faces.isNotEmpty()) {
            runSelfieSegmentation(targetBitmap)
        } else {
            null
        }
        val aiFaceMasks = if (preserveTargetLayers && faces.isNotEmpty() && LocalNeuralSegmenter.isReady() && (autoMaskHair || autoMaskAccessories)) {
            withContext(Dispatchers.Default) {
                LocalNeuralSegmenter.segmentFaceProtection(targetBitmap)
            }
        } else {
            null
        }

        var hasHairLayer = false
        var hasForeheadLayer = false
        var hasForegroundObjects = false
        var totalForePixels = 0
        var totalFacePixels = 0
        var handObjectCount = 0
        var hairLayerCount = 0
        val objectLayers = ArrayList<CutoutObjectLayer>(10)

        if (faces.isEmpty() || !preserveTargetLayers) {
            return SegmentedTargetLayers(
                backgroundLayer = backgroundLayer,
                foreLayer = foreLayer,
                summary = LayerSegmentationSummary(
                    hasHairLayer = false,
                    hasForeheadLayer = false,
                    hasForegroundObjects = false,
                    foregroundCoveragePct = 0,
                    segmentWidth = rawMask?.width ?: 0,
                    segmentHeight = rawMask?.height ?: 0,
                    totalLayerCount = 2,
                    objectLayerCount = 0,
                    decisionNote = if (preserveTargetLayers) "2 Base Layers" else "2 Base Layers (Stack Off)"
                ),
                objectLayers = emptyList()
            )
        }

        val forePixels = IntArray(w * h)
        val srcPixels = IntArray(w * h)
        val scratchLayerPixels = IntArray(w * h)
        targetBitmap.getPixels(srcPixels, 0, w, 0, 0, w, h)

        val thresholdBias = (sensitivity - 70) * 0.35f
        val dx4 = intArrayOf(-1, 1, 0, 0)
        val dy4 = intArrayOf(0, 0, -1, 1)
        val dx8 = intArrayOf(-1, 1, 0, 0, -1, 1, -1, 1)
        val dy8 = intArrayOf(0, 0, -1, 1, -1, -1, 1, 1)

        faces.forEachIndexed { faceIndex, face ->
            if (!face.enabled) return@forEachIndexed

            val lm = face.landmarks
            val (viewerLeft, viewerRight) = if (lm.leftEye.x <= lm.rightEye.x) {
                lm.leftEye to lm.rightEye
            } else {
                lm.rightEye to lm.leftEye
            }
            val eyeMidX = (viewerLeft.x + viewerRight.x) * 0.5f
            val eyeMidY = (viewerLeft.y + viewerRight.y) * 0.5f
            val eyeDist = max(
                18f,
                hypot(
                    (viewerRight.x - viewerLeft.x).toDouble(),
                    (viewerRight.y - viewerLeft.y).toDouble()
                ).toFloat()
            )

            val bw = max(36f, face.boxRight - face.boxLeft)
            val bh = max(44f, face.boxBottom - face.boxTop)
            // Expand ROI generously above forehead & temples to capture crown hair, bangs & forehead jewelry
            val rx0 = (face.boxLeft - bw * 0.28f).toInt().coerceIn(0, w - 1)
            val ry0 = (face.boxTop - bh * 0.36f).toInt().coerceIn(0, h - 1)
            val rx1 = (face.boxRight + bw * 0.28f).toInt().coerceIn(rx0 + 1, w)
            val ry1 = (face.boxBottom + bh * 0.20f).toInt().coerceIn(ry0 + 1, h)
            val rw = rx1 - rx0
            val rh = ry1 - ry0
            if (rw < 16 || rh < 16) return@forEachIndexed

            val cheekRgb = NativeFaceSwapEngine.sampleFacialSkinOnlyRgb(
                bmp = targetBitmap,
                cx = lm.nose.x.toInt(),
                cy = (eyeMidY + (lm.nose.y - eyeMidY) * 0.55f).toInt(),
                radiusX = max(6, (bw * 0.24f).toInt()),
                radiusY = max(6, (bh * 0.16f).toInt())
            )
            val skinR = cheekRgb.first
            val skinG = cheekRgb.second
            val skinB = cheekRgb.third
            val skinLum = 0.299f * skinR + 0.587f * skinG + 0.114f * skinB

            // Head-roll rotation so forehead & brow cuts tilt accurately with tilted faces
            val rollRad = Math.toRadians((-face.rollDeg).toDouble()).toFloat()
            val cosR = cos(rollRad)
            val sinR = sin(rollRad)

            fun toHeadRot(imgX: Float, imgY: Float): Pair<Float, Float> {
                val dx = imgX - eyeMidX
                val dy = imgY - eyeMidY
                return (dx * cosR - dy * sinR) to (dx * sinR + dy * cosR)
            }

            val (leftEyeRotX, _) = toHeadRot(viewerLeft.x, viewerLeft.y)
            val (rightEyeRotX, _) = toHeadRot(viewerRight.x, viewerRight.y)
            val (noseRotX, _) = toHeadRot(lm.nose.x, lm.nose.y)
            val leftEyeToNose = max(1f, noseRotX - leftEyeRotX)
            val rightEyeToNose = max(1f, rightEyeRotX - noseRotX)
            val noseAsym = (leftEyeToNose - rightEyeToNose) / max(1f, eyeDist)
            val sideYawFactor = max(abs(noseAsym) * 1.65f, abs(face.yawDeg) / 42f).coerceIn(0f, 1f)
            val earSideSign = if (sideYawFactor > 0.14f) {
                if (leftEyeToNose >= rightEyeToNose) -1f else 1f
            } else {
                0f
            }

            val clampedCutShift = foreheadCutShift.coerceIn(-0.14f, 0.14f)
            val leftBrowRotPts = face.leftBrowTop.map { toHeadRot(it.x, it.y) }
            val rightBrowRotPts = face.rightBrowTop.map { toHeadRot(it.x, it.y) }
            val browRotPts = leftBrowRotPts + rightBrowRotPts
            val highestBrowRotY = if (browRotPts.isNotEmpty()) {
                browRotPts.minOf { it.second }
            } else {
                -eyeDist * 0.30f
            }
            val foreCutRotY = (highestBrowRotY - eyeDist * (0.16f - clampedCutShift * 1.15f))
                .coerceIn(-bh * 0.50f, -eyeDist * 0.12f)

            val faceHalfWRot = max(18f, bw * 0.52f)
            val browLutSpanX = faceHalfWRot * 1.35f
            val browLutBins = 65
            val browCeilingLut = FloatArray(browLutBins) { highestBrowRotY }
            if (browRotPts.isNotEmpty()) {
                val spreadX = eyeDist * 0.22f
                for (b in 0 until browLutBins) {
                    val binRotX = -browLutSpanX + (2f * browLutSpanX) * (b.toFloat() / (browLutBins - 1))
                    var minY = Float.MAX_VALUE
                    for (pt in browRotPts) {
                        if (abs(pt.first - binRotX) <= spreadX && pt.second < minY) {
                            minY = pt.second
                        }
                    }
                    if (minY < Float.MAX_VALUE) {
                        browCeilingLut[b] = minY
                    } else {
                        val edgeLift = (abs(binRotX) / max(1f, faceHalfWRot) - 0.65f).coerceAtLeast(0f) * eyeDist * 0.08f
                        browCeilingLut[b] = highestBrowRotY + edgeLift
                    }
                }
            }
            fun lookupBrowCeiling(rotX: Float): Float {
                val u = ((rotX + browLutSpanX) / max(1f, 2f * browLutSpanX)).coerceIn(0f, 1f)
                val idx = (u * (browLutBins - 1)).toInt().coerceIn(0, browLutBins - 1)
                return browCeilingLut[idx]
            }

            // Brow centers in head-rotated space: keep outer brow & arch shielded while leaving glabella center open for bindi/tikka
            val lbCx = if (leftBrowRotPts.isNotEmpty()) {
                leftBrowRotPts.map { it.first }.average().toFloat().coerceAtMost(-eyeDist * 0.38f)
            } else -eyeDist * 0.48f
            val lbCy = if (leftBrowRotPts.isNotEmpty()) {
                leftBrowRotPts.map { it.second }.average().toFloat()
            } else -eyeDist * 0.24f
            val rbCx = if (rightBrowRotPts.isNotEmpty()) {
                rightBrowRotPts.map { it.first }.average().toFloat().coerceAtLeast(eyeDist * 0.38f)
            } else eyeDist * 0.48f
            val rbCy = if (rightBrowRotPts.isNotEmpty()) {
                rightBrowRotPts.map { it.second }.average().toFloat()
            } else -eyeDist * 0.24f

            // Lip & nostril geometry in head-rotated space so Nath/nose-ring extraction never touches natural lips or nostrils
            val allLipRotPts = (face.upperLipContour + face.lowerLipContour).map { toHeadRot(it.x, it.y) }
            val (lipCenterRotX, lipCenterRotY) = if (allLipRotPts.isNotEmpty()) {
                (allLipRotPts.map { it.first }.average().toFloat()) to (allLipRotPts.map { it.second }.average().toFloat())
            } else {
                toHeadRot(lm.lips.x, lm.lips.y)
            }
            val lipHalfWRot = if (allLipRotPts.size >= 4) {
                val minX = allLipRotPts.minOf { it.first }
                val maxX = allLipRotPts.maxOf { it.first }
                max(eyeDist * 0.30f, (maxX - minX) * 0.56f)
            } else eyeDist * 0.42f
            val lipHalfHRot = if (allLipRotPts.size >= 4) {
                val minY = allLipRotPts.minOf { it.second }
                val maxY = allLipRotPts.maxOf { it.second }
                max(eyeDist * 0.14f, (maxY - minY) * 0.62f)
            } else eyeDist * 0.18f
            val (_, noseBaseRotY) = toHeadRot(lm.nose.x, lm.nose.y)

            val roiTotal = rw * rh
            val roiLum = FloatArray(roiTotal)
            val roiPersonConf = FloatArray(roiTotal)
            val roiRNorm = FloatArray(roiTotal)
            val roiRotX = FloatArray(roiTotal)
            val roiRotY = FloatArray(roiTotal)
            val roiAlpha = FloatArray(roiTotal)
            val roiCat = IntArray(roiTotal)

            val faceCenterX = (face.boxLeft + face.boxRight) * 0.5f
            val faceCenterY = (face.boxTop + face.boxBottom) * 0.5f
            val (centerRotX, centerRotY) = toHeadRot(faceCenterX, faceCenterY)
            val invRx = 1f / max(18f, bw * 0.54f)
            val invRy = 1f / max(22f, bh * 0.56f)

            var hairSumR = 0L
            var hairSumG = 0L
            var hairSumB = 0L
            var hairSampleCount = 0

            for (ly in 0 until rh) {
                val imgY = ry0 + ly
                val rowOff = ly * rw
                val imgRow = imgY * w
                for (lx in 0 until rw) {
                    val imgX = rx0 + lx
                    val c = srcPixels[imgRow + imgX]
                    val idx = rowOff + lx
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    val lum = 0.299f * r + 0.587f * g + 0.114f * b
                    val conf = sampleBilinearConfidence(rawMask, imgX, imgY, w, h)
                    roiLum[idx] = lum
                    roiPersonConf[idx] = conf

                    val (rxHead, ryHead) = toHeadRot(imgX.toFloat(), imgY.toFloat())
                    roiRotX[idx] = rxHead
                    roiRotY[idx] = ryHead

                    val relX = rxHead - centerRotX
                    val relY = ryHead - centerRotY
                    val ny = relY * invRy
                    val jawTaper = if (ny > 0.12f) (1f - (ny - 0.12f) * 0.16f).coerceIn(0.82f, 1f) else 1f
                    val nx = (relX * invRx) / jawTaper
                    roiRNorm[idx] = hypot(nx.toDouble(), ny.toDouble()).toFloat()

                    // Sample target hair color in crown above forehead OR ear/temple hair rim (preferring ear side on side faces)
                    val isCrownBand = ryHead < foreCutRotY - eyeDist * 0.14f
                    val isEarTempleBand = if (earSideSign != 0f) {
                        (rxHead * earSideSign) > bw * 0.36f && ryHead < eyeDist * 0.45f
                    } else {
                        abs(rxHead) > bw * 0.44f && ryHead < eyeDist * 0.45f
                    }
                    if (conf > 0.25f && Color.alpha(c) > 40 && (isCrownBand || isEarTempleBand)) {
                        val skinDist = abs(r - skinR) + abs(g - skinG) + abs(b - skinB)
                        if (skinDist > 34f || lum < skinLum * 0.74f) {
                            hairSumR += r
                            hairSumG += g
                            hairSumB += b
                            hairSampleCount++
                        }
                    }
                }
            }

            val hasHairSample = hairSampleCount >= 14
            val hairRefR = if (hasHairSample) hairSumR.toFloat() / hairSampleCount else 32f
            val hairRefG = if (hasHairSample) hairSumG.toFloat() / hairSampleCount else 28f
            val hairRefB = if (hasHairSample) hairSumB.toFloat() / hairSampleCount else 26f
            val hairRefLum = 0.299f * hairRefR + 0.587f * hairRefG + 0.114f * hairRefB

            val darkHairCutoff = min(94f, skinLum * 0.65f + thresholdBias * 0.35f)
            val brightJewelCutoff = max(182f, skinLum + 20f - thresholdBias * 0.3f)

            val visited = BooleanArray(roiTotal)
            val queue = IntArray(roiTotal)
            var qHead = 0
            var qTail = 0
            var faceAreaPixels = 0

            val clampedSoftness = foreheadSoftness.coerceIn(0.15f, 1.0f)
            val fadeBandY = max(5f, eyeDist * (0.08f + clampedSoftness * 0.26f))

            for (ly in 0 until rh) {
                val rowOff = ly * rw
                val yUp = if (ly > 0) (ly - 1) * rw else rowOff
                val yDn = if (ly < rh - 1) (ly + 1) * rw else rowOff
                val imgRow = (ry0 + ly) * w

                for (lx in 0 until rw) {
                    val idx = rowOff + lx
                    val rotX = roiRotX[idx]
                    val rotY = roiRotY[idx]
                    val rVal = roiRNorm[idx]
                    val isEarSideMargin = earSideSign != 0f && (rotX * earSideSign) > 0f && rotY < eyeDist * 0.95f
                    val maxRAllowed = if (isEarSideMargin) 1.28f else 1.18f
                    if (rVal > maxRAllowed) continue

                    val c = srcPixels[imgRow + rx0 + lx]
                    if (Color.alpha(c) < 25) continue

                    val uAbs = abs(rotX / faceHalfWRot)
                    val colBrowCeiling = lookupBrowCeiling(rotX)
                    val isUpperHairOrCrown = rotY < foreCutRotY - eyeDist * 0.05f
                    if (rVal <= 1.04f) {
                        faceAreaPixels++
                        totalFacePixels++
                    } else if (!isUpperHairOrCrown && !isEarSideMargin && uAbs < 0.85f) {
                        continue
                    }

                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    val tLum = roiLum[idx]
                    val pConf = roiPersonConf[idx]

                    val xL = if (lx > 0) lx - 1 else lx
                    val xR = if (lx < rw - 1) lx + 1 else lx
                    val tGrad = (abs(roiLum[rowOff + xR] - roiLum[rowOff + xL]) +
                        abs(roiLum[yDn + lx] - roiLum[yUp + lx])) * 0.5f

                    val archedCutRotY = min(
                        foreCutRotY - uAbs * (eyeDist * 0.055f),
                        colBrowCeiling - eyeDist * 0.08f
                    )

                    // Smooth elliptical inner-face T-zone + eyebrow shields (keeps glabella open for bindi/maang tikka!)
                    val noseLipCy = eyeDist * 0.56f
                    val noseLipRx = max(12f, eyeDist * 0.62f)
                    val noseLipRy = max(16f, eyeDist * 0.72f)
                    val dNoseLip = hypot(((rotX) / noseLipRx).toDouble(), ((rotY - noseLipCy) / noseLipRy).toDouble()).toFloat()

                    val leftEyeDx = (rotX + eyeDist * 0.50f) / max(10f, eyeDist * 0.44f)
                    val rightEyeDx = (rotX - eyeDist * 0.50f) / max(10f, eyeDist * 0.44f)
                    val eyeDy = (rotY - eyeDist * 0.03f) / max(8f, eyeDist * 0.30f)
                    val dLeftEye = hypot(leftEyeDx.toDouble(), eyeDy.toDouble()).toFloat()
                    val dRightEye = hypot(rightEyeDx.toDouble(), eyeDy.toDouble()).toFloat()

                    val browRx = max(12f, eyeDist * 0.32f)
                    val browRy = max(8f, eyeDist * 0.18f)
                    val dLeftBrow = hypot(((rotX - lbCx) / browRx).toDouble(), ((rotY - lbCy) / browRy).toDouble()).toFloat()
                    val dRightBrow = hypot(((rotX - rbCx) / browRx).toDouble(), ((rotY - rbCy) / browRy).toDouble()).toFloat()

                    val dLip = hypot(
                        ((rotX - lipCenterRotX) / lipHalfWRot).toDouble(),
                        ((rotY - lipCenterRotY) / lipHalfHRot).toDouble()
                    ).toFloat()
                    val dNostril = hypot(
                        ((abs(rotX - noseRotX) - eyeDist * 0.12f).coerceAtLeast(0f) / max(6f, eyeDist * 0.12f)).toDouble(),
                        ((rotY - (noseBaseRotY + eyeDist * 0.02f)) / max(6f, eyeDist * 0.12f)).toDouble()
                    ).toFloat()

                    val coreDist = min(min(dNoseLip, min(dLeftEye, dRightEye)), min(dLeftBrow, dRightBrow))
                    val coreShield = if (coreDist <= 0.96f) {
                        1f
                    } else if (coreDist < 1.36f) {
                        val st = ((1.36f - coreDist) / 0.40f).coerceIn(0f, 1f)
                        st * st * (3f - 2f * st)
                    } else {
                        0f
                    }

                    val maxC = max(r, max(g, b))
                    val minC = min(r, min(g, b))
                    val sat = if (maxC > 0) (maxC - minC).toFloat() / maxC else 0f
                    val colorDist = abs(r - skinR) + abs(g - skinG) + abs(b - skinB)

                    // Scan lower face / nostril / cheek / jaw ONLY for connected Nath nose-rings, cheek chains, pearls & gem drops
                    // Strictly suppresses specular nose-tip skin shine so Nath/Jewel never triggers on faces without nose jewelry.
                    val inNoseTipMidline = abs(rotX - noseRotX) < eyeDist * 0.24f &&
                        rotY in (eyeDist * 0.08f)..(noseBaseRotY + eyeDist * 0.08f)
                    val inNathZone = autoMaskAccessories &&
                        rotY in (eyeDist * 0.12f)..(eyeDist * 1.48f) &&
                        rVal <= 1.18f &&
                        dLeftEye > 1.20f &&
                        dRightEye > 1.20f &&
                        dLeftBrow > 1.20f &&
                        dRightBrow > 1.20f

                    var nathReveal = 0f
                    if (inNathZone) {
                        val minPearlGrad = if (inNoseTipMidline) 15.5f else 10.5f
                        val minPearlColorDist = if (inNoseTipMidline) 36f else 28f
                        val isWarmGoldTone = (r - b) > 26f && (g - b) > 12f && (r - g) < 42f
                        val isBrightPearl = tLum > max(188f, skinLum + 26f) &&
                            tGrad > minPearlGrad &&
                            colorDist > minPearlColorDist &&
                            (dLip > 1.08f || tGrad > 16f)
                        val isMetallicNathGold = r > skinR * 0.78f &&
                            isWarmGoldTone &&
                            colorDist > 28f &&
                            tLum > 74f &&
                            (tGrad > 9.5f || (sat > 0.36f && (r - b) > 32f && tLum > skinLum * 0.84f)) &&
                            (dLip > 1.02f || tGrad > 13f)
                        val isSilverNathFiligree = sat < 0.22f &&
                            tLum > skinLum + 22f &&
                            tGrad > (if (inNoseTipMidline) 14.5f else 9.5f) &&
                            colorDist > 28f &&
                            dLip > 1.10f &&
                            dNostril > 1.12f
                        val isNathGemDrop = sat > 0.44f &&
                            colorDist > 48f &&
                            tGrad > 9.5f &&
                            dLip > 1.16f &&
                            dNostril > 1.14f
                        val isFiligreeNathArc = tGrad > 14f &&
                            colorDist > 36f &&
                            tLum > skinLum * 0.78f &&
                            dLip > 1.08f &&
                            dNostril > 1.12f

                        if (isBrightPearl || isMetallicNathGold || isSilverNathFiligree || isNathGemDrop || isFiligreeNathArc) {
                            nathReveal = when {
                                isBrightPearl -> ((tLum - (skinLum + 18f)) / 28f).coerceIn(0.76f, 1f)
                                isMetallicNathGold -> (max(tGrad / 20f, colorDist / 54f)).coerceIn(0.76f, 1f)
                                isSilverNathFiligree -> (tGrad / 20f).coerceIn(0.74f, 0.98f)
                                isNathGemDrop -> (colorDist / 62f).coerceIn(0.78f, 1f)
                                else -> (tGrad / 22f).coerceIn(0.72f, 0.96f)
                            }
                        }
                    }

                    // Do NOT lock bottom jaw / chin / lower cheeks / eyes onto the donor face unless genuine Nath/cheek jewelry sits there
                    val lowerFaceClearZone = rotY > eyeDist * 0.14f && coreDist < 1.38f
                    if ((coreShield >= 0.92f || lowerFaceClearZone) && nathReveal <= 0.04f) {
                        continue
                    }

                    var reveal = 0f
                    var cat = CAT_NONE

                    if (nathReveal > 0.04f) {
                        reveal = nathReveal
                        cat = CAT_ACCESSORY
                    }

                    val aiAccConf = if (aiFaceMasks != null) {
                        sampleBilinearArray(aiFaceMasks.accessories, aiFaceMasks.width, aiFaceMasks.height, rx0 + lx, ry0 + ly, w, h)
                    } else 0f
                    val aiHairConf = if (aiFaceMasks != null) {
                        sampleBilinearArray(aiFaceMasks.hair, aiFaceMasks.width, aiFaceMasks.height, rx0 + lx, ry0 + ly, w, h)
                    } else 0f

                    // PRIORITY 1: Forehead/crown/glabella jewelry & ornaments (maang tikka, bindi, matha patti, crown/veil, glasses rims)
                    // Glabella center stays strictly above brow-bridge so shadows between brows never become brown blotches.
                    val inGlabellaOrnament = rotY < min(highestBrowRotY + eyeDist * 0.04f, -eyeDist * 0.14f) && uAbs < 0.14f
                    if (cat == CAT_NONE && autoMaskAccessories && (coreShield < 0.26f || inGlabellaOrnament) && rVal <= 1.18f) {
                        val inUpperForeZone = rotY < (archedCutRotY + eyeDist * 0.08f) && uAbs < 0.90f
                        val inOuterEarJewelry = rVal > 0.94f && coreDist > 1.34f && rotY < eyeDist * 1.15f &&
                            (earSideSign == 0f || (rotX * earSideSign) > 0f)
                        val isRealAiAccessory = aiAccConf > 0.64f && (inUpperForeZone || inGlabellaOrnament) && colorDist > 38f
                        if (isRealAiAccessory) {
                            reveal = ((aiAccConf - 0.42f) / 0.42f).coerceIn(0.65f, 1f)
                            cat = CAT_ACCESSORY
                        } else if (inUpperForeZone || inGlabellaOrnament || inOuterEarJewelry) {
                            val isBrightJewel = tLum > brightJewelCutoff && tGrad > 9.5f && colorDist > 38f
                            val isGoldMetal = r > skinR * 0.80f && (r - b) > 30f && (g - b) > 12f && (r - g) < 42f &&
                                colorDist > 34f && ((sat > 0.36f && (r - b) > 38f) || tGrad > 10.5f)
                            val isColoredGemOrBindi = sat > 0.40f && colorDist > 46f && (inGlabellaOrnament || rotY < archedCutRotY + eyeDist * 0.06f)
                            val isDarkBindi = inGlabellaOrnament && uAbs < 0.12f &&
                                rotY > (archedCutRotY - eyeDist * 0.12f) &&
                                tLum < skinLum * 0.54f && colorDist > 48f && tGrad > 8.5f
                            val isFiligreeChain = (inGlabellaOrnament || (rotY < archedCutRotY + eyeDist * 0.02f && uAbs < 0.78f)) &&
                                colorDist > 42f && tGrad > 12f && tLum > 44f &&
                                !(hasHairSample && abs(r - hairRefR) + abs(g - hairRefG) + abs(b - hairRefB) < 38f)

                            if (isBrightJewel || isGoldMetal || isColoredGemOrBindi || isDarkBindi || isFiligreeChain) {
                                val jewelStrength = when {
                                    isBrightJewel -> ((tLum - (brightJewelCutoff - 10f)) / 30f).coerceIn(0.72f, 1f)
                                    isColoredGemOrBindi -> (colorDist / 66f).coerceIn(0.78f, 1f)
                                    isDarkBindi -> ((skinLum * 0.70f - tLum) / 34f).coerceIn(0.82f, 1f)
                                    isGoldMetal -> (colorDist / 58f).coerceIn(0.75f, 1f)
                                    else -> (tGrad / 20f).coerceIn(0.72f, 0.98f)
                                }
                                reveal = if (jewelStrength > 0.82f) 1f else jewelStrength
                                cat = CAT_ACCESSORY
                            }
                        }
                    }

                    // Smooth skin guard: warm shaded cheek/temple skin is NEVER misclassified as hair or dupatta
                    val isWarmSkinShadow = r >= g && g >= b && (r - b) in 8..98 && sat in 0.10f..0.54f && tGrad < 13.5f

                    // PRIORITY 2: Hair, veil/dupatta & ear-side outer frame (strictly above eyebrow peaks at crown, or strictly outside facial core)
                    if (cat == CAT_NONE && autoMaskHair && coreShield < 0.18f && coreDist > 1.24f) {
                        val isEarSidePixel = earSideSign != 0f && (rotX * earSideSign) > eyeDist * 0.42f
                        val isFrontProfileRim = earSideSign != 0f && (rotX * earSideSign) < -eyeDist * 0.08f
                        val inUpperHair = rotY < (colBrowCeiling - eyeDist * 0.04f)
                        val inSideTempleHair = when {
                            isEarSidePixel -> rotY < eyeDist * 1.38f && rVal > 0.93f && coreDist > 1.32f
                            isFrontProfileRim -> rotY < (colBrowCeiling - eyeDist * 0.05f) || (rVal > 0.98f && rotY < eyeDist * 0.12f)
                            else -> rotY < eyeDist * 0.55f && rVal > 0.95f && coreDist > 1.32f
                        }
                        val inUpperOrTempleHair = inUpperHair || inSideTempleHair
                        val passHairPerson = pConf > 0.14f || rVal <= 0.98f || aiHairConf > 0.50f
                        // Reject bright background fringe bleeding through wispy hair while preserving white/cream bridal hijabs
                        val isBrightBgHalo = rVal > 0.88f && tLum > 200f && pConf < 0.28f && aiHairConf < 0.52f
                        if (inUpperOrTempleHair && passHairPerson && !isBrightBgHalo) {
                            val hairDist = if (hasHairSample) {
                                abs(r - hairRefR) + abs(g - hairRefG) + abs(b - hairRefB)
                            } else 999f
                            val isAiHair = aiHairConf > 0.52f && colorDist > 26f && (inUpperHair || !isWarmSkinShadow)
                            val isDarkHair = tLum < darkHairCutoff && colorDist > 28f && (inUpperHair || rVal > 0.94f)
                            val matchesTargetHair = hasHairSample &&
                                hairDist < 76f &&
                                hairDist < colorDist * 0.86f &&
                                colorDist > 28f &&
                                (inUpperHair || !isWarmSkinShadow) &&
                                !(tLum > 196f && sat < 0.18f && hairRefLum > 180f)
                            val isOuterVeilOrDrape = (rVal > 0.95f || inUpperHair) &&
                                coreDist > 1.32f &&
                                pConf > 0.18f &&
                                colorDist > 46f &&
                                !isWarmSkinShadow
                            val isColoredOrLitHair = colorDist > 44f &&
                                !isWarmSkinShadow &&
                                (tLum < skinLum - 16f || (tLum > skinLum + 26f && tLum < 208f)) &&
                                (rotY < colBrowCeiling - eyeDist * 0.04f || rVal > 0.94f) &&
                                sat < 0.58f &&
                                (tLum < skinLum - 18f || tGrad > 9f || rVal > 0.94f)

                            if (isAiHair || isDarkHair || matchesTargetHair || isOuterVeilOrDrape || isColoredOrLitHair) {
                                val ha = when {
                                    isAiHair -> ((aiHairConf - 0.32f) / 0.48f).coerceIn(0.68f, 1f)
                                    isDarkHair -> ((darkHairCutoff + 8f - tLum) / 32f).coerceIn(0.68f, 1f)
                                    matchesTargetHair -> ((80f - hairDist) / 42f).coerceIn(0.66f, 1f)
                                    isOuterVeilOrDrape -> (colorDist / 68f).coerceIn(0.68f, 0.98f)
                                    else -> (colorDist / 72f).coerceIn(0.60f, 0.96f)
                                }
                                reveal = ha
                                cat = CAT_HAIR
                            }
                        }
                    }

                    // PRIORITY 3: Genuine high-contrast foreign props crossing outer rim (only distinct non-skin props, NO skin gradient false positives)
                    if (cat == CAT_NONE && autoMaskObjects && coreShield < 0.15f && coreDist > 1.34f && rVal in 0.92f..1.05f && rotY < eyeDist * 0.45f) {
                        val isForeignNonSkin = colorDist > (84f - thresholdBias * 0.4f) &&
                            !isWarmSkinShadow &&
                            !(r >= g && (r - b) > 6 && tLum in 55f..230f)
                        if (isForeignNonSkin) {
                            visited[idx] = true
                            queue[qTail++] = idx
                            reveal = 0.88f
                            cat = if (tLum < darkHairCutoff) CAT_HAIR else CAT_OBJECT
                        }
                    }

                    // PRIORITY 4: Softly feathered Forehead skin / hijab cap strictly above eyebrows + outer ear-side frame outside cheek/jaw
                    val inForeheadSpan = rVal <= 1.08f || (uAbs < 0.92f && rotY > foreCutRotY - bh * 0.42f)
                    val passForePerson = pConf > 0.12f || rVal <= 0.98f
                    val inEarSideFrame = earSideSign != 0f &&
                        (rotX * earSideSign) > faceHalfWRot * 0.90f &&
                        rotY in (colBrowCeiling - eyeDist * 0.12f)..(eyeDist * 0.72f) &&
                        rVal in 0.96f..1.24f &&
                        coreDist > 1.36f &&
                        passForePerson
                    if (cat == CAT_NONE && inForeheadSpan && rotY < archedCutRotY && passForePerson) {
                        val ft = ((archedCutRotY - rotY) / fadeBandY).coerceIn(0f, 1f)
                        val smoothFt = ft * ft * (3f - 2f * ft)
                        val fa = if (ft >= 0.72f) 1f else smoothFt
                        if (fa > 0.03f) {
                            reveal = fa
                            cat = CAT_FOREHEAD
                        }
                    } else if (cat == CAT_NONE && inEarSideFrame && coreShield < 0.12f) {
                        val earEdgeT = (((rotX * earSideSign) - faceHalfWRot * 0.90f) / max(8f, eyeDist * 0.22f)).coerceIn(0f, 1f)
                        val rEdgeT = ((rVal - 0.96f) / 0.10f).coerceIn(0f, 1f)
                        val vertFade = (1f - ((rotY - eyeDist * 0.44f) / max(8f, eyeDist * 0.28f)).coerceIn(0f, 1f))
                        val outerFade = (1f - ((rVal - 1.14f) / 0.10f).coerceIn(0f, 1f))
                        val fa = (earEdgeT * rEdgeT) * vertFade * outerFade * 0.92f
                        if (fa > 0.04f) {
                            reveal = fa
                            cat = CAT_FOREHEAD
                        }
                    }

                    if (coreShield > 0.02f && reveal > 0f && cat != CAT_FOREHEAD && cat != CAT_ACCESSORY) {
                        reveal *= (1f - coreShield)
                    }
                    roiAlpha[idx] = reveal
                    roiCat[idx] = if (reveal > 0.04f) cat else CAT_NONE
                }
            }

            // Conservative BFS only for genuine non-skin foreground props at upper/outer rim
            if (autoMaskObjects) {
                while (qHead < qTail) {
                    val cur = queue[qHead++]
                    val cx = cur % rw
                    val cy = cur / rw
                    val cPix = srcPixels[(ry0 + cy) * w + rx0 + cx]
                    val cR = Color.red(cPix)
                    val cG = Color.green(cPix)
                    val cB = Color.blue(cPix)
                    val cVal = roiAlpha[cur]
                    val cCat = roiCat[cur].let { if (it == CAT_NONE) CAT_OBJECT else it }

                    for (d in 0..3) {
                        val nx = cx + dx4[d]
                        val ny = cy + dy4[d]
                        if (nx < 0 || nx >= rw || ny < 0 || ny >= rh) continue
                        val nIdx = ny * rw + nx
                        if (visited[nIdx]) continue

                        val nr = roiRNorm[nIdx]
                        if (nr < 0.62f || nr > 1.04f) continue

                        val nRotX = roiRotX[nIdx]
                        val nRotY = roiRotY[nIdx]
                        if (nRotY > eyeDist * 0.48f) continue
                        val dCenter = hypot((nRotX / max(12f, eyeDist * 0.64f)).toDouble(), ((nRotY - eyeDist * 0.45f) / max(16f, eyeDist * 0.72f)).toDouble()).toFloat()
                        if (dCenter < 1.05f) continue

                        val nPix = srcPixels[(ry0 + ny) * w + rx0 + nx]
                        if (Color.alpha(nPix) < 25) continue
                        val nR = Color.red(nPix)
                        val nG = Color.green(nPix)
                        val nB = Color.blue(nPix)
                        val stepDiff = abs(nR - cR) + abs(nG - cG) + abs(nB - cB)
                        val skinDist = abs(nR - skinR) + abs(nG - skinG) + abs(nB - skinB)

                        if (stepDiff < 34f && skinDist > 64f) {
                            visited[nIdx] = true
                            queue[qTail++] = nIdx
                            val decayed = (cVal * 0.96f).coerceIn(0f, 0.92f)
                            if (decayed > roiAlpha[nIdx]) {
                                roiAlpha[nIdx] = decayed
                                roiCat[nIdx] = cCat
                            }
                        }
                    }
                }
            }

            // Feather roiAlpha smoothly (2-pass separable box blur on alpha) so top layers NEVER have hard pixelated seams!
            val featheredAlpha = FloatArray(roiTotal)
            val tempAlpha = FloatArray(roiTotal)
            for (y in 0 until rh) {
                val rOff = y * rw
                for (x in 0 until rw) {
                    var sum = 0f
                    var cnt = 0
                    for (kx in -2..2) {
                        val nx = (x + kx).coerceIn(0, rw - 1)
                        val wK = if (kx == 0) 2f else 1f
                        sum += roiAlpha[rOff + nx] * wK
                        cnt += if (kx == 0) 2 else 1
                    }
                    tempAlpha[rOff + x] = sum / cnt
                }
            }
            val blurredCats = roiCat.copyOf()
            for (y in 0 until rh) {
                val rOff = y * rw
                for (x in 0 until rw) {
                    val idx = rOff + x
                    val orig = roiAlpha[idx]
                    val blurA = tempAlpha[idx].let { _ ->
                        var sum = 0f
                        var cnt = 0
                        for (ky in -2..2) {
                            val ny = (y + ky).coerceIn(0, rh - 1)
                            val wK = if (ky == 0) 2f else 1f
                            sum += tempAlpha[ny * rw + x] * wK
                            cnt += if (ky == 0) 2 else 1
                        }
                        sum / cnt
                    }
                    var nextA = if (orig > 0.85f && blurA > 0.72f) orig else blurA
                    var nextCat = blurredCats[idx]
                    if (nextCat == CAT_NONE && nextA > 0.04f) {
                        var foundCat = CAT_NONE
                        loopCat@ for (dy in -2..2) {
                            val ny = (y + dy).coerceIn(0, rh - 1)
                            for (dx in -2..2) {
                                val nx = (x + dx).coerceIn(0, rw - 1)
                                val cNear = roiCat[ny * rw + nx]
                                if (cNear != CAT_NONE) {
                                    foundCat = cNear
                                    break@loopCat
                                }
                            }
                        }
                        nextCat = foundCat
                    }
                    // Post-blur guard: never allow forehead/hair blur to bleed downward onto swapped face eyebrows
                    if (nextCat == CAT_FOREHEAD || nextCat == CAT_HAIR) {
                        val rxP = roiRotX[idx]
                        val ryP = roiRotY[idx]
                        val ceilP = lookupBrowCeiling(rxP)
                        val uP = abs(rxP / faceHalfWRot)
                        if (nextCat == CAT_FOREHEAD && ryP >= ceilP - eyeDist * 0.02f) {
                            nextA = 0f
                            nextCat = CAT_NONE
                        } else if (nextCat == CAT_HAIR && uP < 0.78f && ryP >= ceilP - eyeDist * 0.01f) {
                            nextA = 0f
                            nextCat = CAT_NONE
                        }
                    }
                    featheredAlpha[idx] = nextA
                    blurredCats[idx] = nextCat
                }
            }
            for (i in 0 until roiTotal) {
                roiAlpha[i] = featheredAlpha[i]
                roiCat[i] = blurredCats[i]
            }

            // Stamp merged foreLayer pixels
            for (ly in 0 until rh) {
                val rowOff = ly * rw
                val imgRow = (ry0 + ly) * w
                for (lx in 0 until rw) {
                    val idx = rowOff + lx
                    val a = (roiAlpha[idx] * 255f).toInt().coerceIn(0, 255)
                    if (a > 6 && roiCat[idx] != CAT_NONE) {
                        val imgIdx = imgRow + rx0 + lx
                        val sc = srcPixels[imgIdx]
                        val existingA = Color.alpha(forePixels[imgIdx])
                        if (a >= existingA) {
                            forePixels[imgIdx] = Color.argb(a, Color.red(sc), Color.green(sc), Color.blue(sc))
                            totalForePixels++
                        }
                    }
                }
            }

            // 3) Connected-Component Object Clustering -> Dynamic N-Layer Materialization
            val minObjPixels = max(64, (faceAreaPixels * 0.012f).toInt())
            val minHairPixels = max(24, (faceAreaPixels * 0.0024f).toInt())
            val minAccessoryPixels = max(10, (faceAreaPixels * 0.0005f).toInt())
            val minForeheadPixels = max(20, minObjPixels / 2)
            val cclVisited = BooleanArray(roiTotal)
            val cclQueue = IntArray(roiTotal)
            val foreheadPixels = ArrayList<Int>(roiTotal / 4)
            val rawClusters = ArrayList<RawCluster>(16)

            for (i in 0 until roiTotal) {
                val cat = roiCat[i]
                if (cat == CAT_NONE || roiAlpha[i] <= 0.05f) continue
                if (cat == CAT_FOREHEAD) {
                    foreheadPixels.add(i)
                    continue
                }
                if (cclVisited[i]) continue

                var cHead = 0
                var cTail = 0
                cclQueue[cTail++] = i
                cclVisited[i] = true
                val comp = ArrayList<Int>(256)
                var sumX = 0L
                var sumY = 0L

                while (cHead < cTail) {
                    val cur = cclQueue[cHead++]
                    comp.add(cur)
                    val cx = cur % rw
                    val cy = cur / rw
                    sumX += cx
                    sumY += cy

                    for (d in 0..7) {
                        val nx = cx + dx8[d]
                        val ny = cy + dy8[d]
                        if (nx < 0 || nx >= rw || ny < 0 || ny >= rh) continue
                        val nIdx = ny * rw + nx
                        if (!cclVisited[nIdx] && roiCat[nIdx] == cat && roiAlpha[nIdx] > 0.05f) {
                            cclVisited[nIdx] = true
                            cclQueue[cTail++] = nIdx
                        }
                    }
                }

                val requiredMin = when (cat) {
                    CAT_ACCESSORY -> minAccessoryPixels
                    CAT_HAIR -> minHairPixels
                    else -> minObjPixels
                }
                if (comp.size >= requiredMin) {
                    rawClusters.add(RawCluster(cat, comp.toIntArray(), sumX, sumY))
                }
            }

            fun buildCutoutBitmap(pixelIndices: IntArray): Pair<Bitmap, RectF> {
                val bmpOut = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                    setHasAlpha(true)
                }
                var minX = w.toFloat()
                var minY = h.toFloat()
                var maxX = 0f
                var maxY = 0f
                for (roiIdx in pixelIndices) {
                    val a = (roiAlpha[roiIdx] * 255f).toInt().coerceIn(0, 255)
                    if (a > 6) {
                        val lx = roiIdx % rw
                        val ly = roiIdx / rw
                        val imgX = rx0 + lx
                        val imgY = ry0 + ly
                        if (imgX < minX) minX = imgX.toFloat()
                        if (imgY < minY) minY = imgY.toFloat()
                        if (imgX + 1f > maxX) maxX = imgX + 1f
                        if (imgY + 1f > maxY) maxY = imgY + 1f
                        val imgIdx = imgY * w + imgX
                        val sc = srcPixels[imgIdx]
                        scratchLayerPixels[imgIdx] = Color.argb(a, Color.red(sc), Color.green(sc), Color.blue(sc))
                    }
                }
                if (maxX <= minX) {
                    minX = 0f; maxX = w.toFloat()
                    minY = 0f; maxY = h.toFloat()
                }
                bmpOut.setPixels(scratchLayerPixels, 0, w, 0, 0, w, h)
                for (roiIdx in pixelIndices) {
                    val lx = roiIdx % rw
                    val ly = roiIdx / rw
                    scratchLayerPixels[(ry0 + ly) * w + rx0 + lx] = 0
                }
                return bmpOut to RectF(minX, minY, maxX, maxY)
            }

            val safeDenom = max(1, faceAreaPixels)
            val prefix = if (faces.size > 1) "P${faceIndex + 1} · " else ""

            // Consolidate Layer 1 ("Forehead & Side"): Forehead + Crown/Tikka + Upper & Ear-Side Hair/Veil
            // Consolidate Layer 2 ("Nath / Jewel"): Lower nose-ring, cheek chain & face-center jewelry as an independent layer
            val foreAndSideFramePixels = ArrayList<Int>(foreheadPixels.size + 512).apply {
                addAll(foreheadPixels)
            }
            val remainingClusters = ArrayList<RawCluster>(rawClusters.size)
            val lowerJewelryPixels = ArrayList<Int>(256)
            var lowerJSumX = 0L
            var lowerJSumY = 0L
            var mergedHairFrame = false

            for (cl in rawClusters) {
                when (cl.cat) {
                    CAT_HAIR -> {
                        mergedHairFrame = true
                        hasHairLayer = true
                        hairLayerCount++
                        cl.pixels.forEach { foreAndSideFramePixels.add(it) }
                    }
                    CAT_ACCESSORY -> {
                        val cyNorm = cl.sumY.toFloat() / max(1, cl.pixels.size * rh)
                        val cxImg = rx0 + (cl.sumX.toFloat() / max(1, cl.pixels.size))
                        val isOuterEarRimJewelry = abs(cxImg - eyeMidX) > bw * 0.42f && cyNorm > 0.35f
                        if (cyNorm < 0.48f || isOuterEarRimJewelry) {
                            hasForegroundObjects = true
                            cl.pixels.forEach { foreAndSideFramePixels.add(it) }
                        } else {
                            cl.pixels.forEach { lowerJewelryPixels.add(it) }
                            lowerJSumX += cl.sumX
                            lowerJSumY += cl.sumY
                        }
                    }
                    else -> remainingClusters.add(cl)
                }
            }

            if (foreAndSideFramePixels.size >= minForeheadPixels) {
                hasForeheadLayer = true
                val fhArr = foreAndSideFramePixels.toIntArray()
                val covPct = ((fhArr.size * 100f) / safeDenom).toInt().coerceIn(1, 100)
                val (fhBmp, fhRect) = buildCutoutBitmap(fhArr)
                objectLayers.add(
                    CutoutObjectLayer(
                        id = "layer-f$faceIndex-forehead",
                        name = if (mergedHairFrame || earSideSign != 0f) "${prefix}Forehead & Side" else "${prefix}Forehead",
                        kind = CutoutLayerKind.FOREHEAD,
                        zOrder = 10,
                        coveragePct = covPct,
                        pixelCount = fhArr.size,
                        bitmap = fhBmp,
                        boundsLeft = fhRect.left,
                        boundsTop = fhRect.top,
                        boundsRight = fhRect.right,
                        boundsBottom = fhRect.bottom,
                        pivotX = fhRect.centerX(),
                        pivotY = fhRect.centerY()
                    )
                )
            }

            if (lowerJewelryPixels.size >= max(18, (faceAreaPixels * 0.0012f).toInt())) {
                remainingClusters.add(RawCluster(CAT_ACCESSORY, lowerJewelryPixels.toIntArray(), lowerJSumX, lowerJSumY))
            }

            remainingClusters.sortByDescending { it.pixels.size }
            val catCounts = IntArray(6)
            for (cl in remainingClusters) {
                val limit = when (cl.cat) {
                    CAT_ACCESSORY -> 2
                    CAT_HAND_FINGER -> 2
                    else -> 3
                }
                val count = catCounts[cl.cat] + 1
                if (count > limit) continue
                catCounts[cl.cat] = count

                val (kind, zBase) = categoryKind(cl.cat)
                val name = when (cl.cat) {
                    CAT_HAND_FINGER -> {
                        hasForegroundObjects = true
                        handObjectCount++
                        if (count == 1) "${prefix}Hand/Finger" else "${prefix}Hand/Finger #$count"
                    }
                    CAT_ACCESSORY -> {
                        hasForegroundObjects = true
                        if (count == 1) "${prefix}Nath / Jewel" else "${prefix}Nath / Jewel #$count"
                    }
                    else -> {
                        hasForegroundObjects = true
                        if (count == 1) "${prefix}Object" else "${prefix}Object #$count"
                    }
                }

                val covPct = ((cl.pixels.size * 100f) / safeDenom).toInt().coerceIn(1, 100)
                val (objBmp, objRect) = buildCutoutBitmap(cl.pixels)
                objectLayers.add(
                    CutoutObjectLayer(
                        id = "layer-f$faceIndex-${kind.name.lowercase()}-$count",
                        name = name,
                        kind = kind,
                        zOrder = zBase + count,
                        coveragePct = covPct,
                        pixelCount = cl.pixels.size,
                        bitmap = objBmp,
                        boundsLeft = objRect.left,
                        boundsTop = objRect.top,
                        boundsRight = objRect.right,
                        boundsBottom = objRect.bottom,
                        pivotX = objRect.centerX(),
                        pivotY = objRect.centerY()
                    )
                )
            }
        }

        objectLayers.sortBy { it.zOrder }
        foreLayer.setPixels(forePixels, 0, w, 0, 0, w, h)
        val pct = if (totalFacePixels > 0) ((totalForePixels * 100f) / totalFacePixels).toInt().coerceIn(0, 100) else 0
        val totalLayerCount = 2 + objectLayers.size
        val summaryParts = ArrayList<String>(4).apply {
            if (hasForeheadLayer) add("Forehead")
            if (hairLayerCount > 0) add("$hairLayerCount Hair")
            if (handObjectCount > 0) add("$handObjectCount Hand/Finger")
            val otherObj = objectLayers.count { it.kind == CutoutLayerKind.ACCESSORY || it.kind == CutoutLayerKind.OBJECT }
            if (otherObj > 0) add("$otherObj Obj/Jewel")
        }
        val decisionNote = if (objectLayers.isNotEmpty()) {
            "$totalLayerCount Layers · ${summaryParts.joinToString(" + ")}"
        } else {
            "2 Base Layers · Clean Face"
        }

        return SegmentedTargetLayers(
            backgroundLayer = backgroundLayer,
            foreLayer = foreLayer,
            summary = LayerSegmentationSummary(
                hasHairLayer = hasHairLayer,
                hasForeheadLayer = hasForeheadLayer,
                hasForegroundObjects = hasForegroundObjects,
                foregroundCoveragePct = pct,
                segmentWidth = rawMask?.width ?: w,
                segmentHeight = rawMask?.height ?: h,
                totalLayerCount = totalLayerCount,
                objectLayerCount = objectLayers.size,
                handObjectCount = handObjectCount,
                hairLayerCount = hairLayerCount,
                decisionNote = decisionNote
            ),
            objectLayers = objectLayers
        )
    }
}

