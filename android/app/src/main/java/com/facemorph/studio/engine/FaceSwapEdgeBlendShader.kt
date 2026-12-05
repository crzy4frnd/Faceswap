package com.facemorph.studio.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import com.facemorph.studio.model.Point2D
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 3-Layer PicsArt-Grade Contour Cutout, Occlusion Extraction & Edge-Blending Shader.
 *
 * Implements the manual multi-layer workflow automatically:
 * - Preserves the donor face's exact natural contour and aspect silhouette (zero edge-stretch distortion).
 * - Keeps the core facial features (brows, eyes, nose, lips) 100% crisp without smearing target lashes into skin.
 * - Automatically extracts target foreground layers (forehead/hairline/maang tikka above brows,
 *   dark hair strands, jewelry/veil, glasses, and perimeter-invading hands/objects) to render ON TOP.
 */
object FaceSwapEdgeBlendShader {

    fun applyContrastAwareEdgeBlend(
        patch: Bitmap,
        targetSource: Bitmap,
        swapMatrix: Matrix,
        featherRatio: Float,
        smartBlend: Boolean = true,
        blendIntensity: Float = 0.78f,
        preserveHighContrastOcclusions: Boolean = true,
        donorContourNorm: List<Point2D> = emptyList(),
        foreheadCutYRatio: Float = 0.23f,
        preserveTargetLayers: Boolean = true,
        returnForegroundPunch: Boolean = false,
        foreheadCutShift: Float = 0f,
        foreheadSoftness: Float = 0.50f,
        foreheadToneHarmonize: Float = 0.65f,
        targetForeheadSkinRgb: Triple<Float, Float, Float>? = null,
        skinTextureMatch: Float = 0.45f,
        donorCenterX: Float = 0.50f,
        donorCenterY: Float = 0.52f,
        earSideSign: Float = 0f,
        sideYawFactor: Float = 0f
    ): Bitmap? {
        val w = patch.width
        val h = patch.height
        if (w < 12 || h < 12) return null

        val invMatrix = Matrix()
        if (!swapMatrix.invert(invMatrix)) {
            applyFallbackShaderFeather(patch, featherRatio, smartBlend)
            return null
        }

        val underlay = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val uCanvas = Canvas(underlay)
        uCanvas.drawBitmap(targetSource, invMatrix, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))

        val total = w * h
        val patchPixels = IntArray(total)
        val targetPixels = IntArray(total)
        patch.getPixels(patchPixels, 0, w, 0, 0, w, h)
        underlay.getPixels(targetPixels, 0, w, 0, 0, w, h)
        underlay.recycle()

        val targetLum = FloatArray(total)
        val patchLum = FloatArray(total)
        for (i in 0 until total) {
            val tc = targetPixels[i]
            targetLum[i] = 0.299f * Color.red(tc) + 0.587f * Color.green(tc) + 0.114f * Color.blue(tc)
            val pc = patchPixels[i]
            patchLum[i] = 0.299f * Color.red(pc) + 0.587f * Color.green(pc) + 0.114f * Color.blue(pc)
        }

        // Estimate clean mid-cheek skin reference (R, G, B, Lum) from destination underlay
        var skinRSum = 0f
        var skinGSum = 0f
        var skinBSum = 0f
        var skinLumSum = 0f
        var skinCount = 0
        val cy0 = (h * 0.44f).toInt().coerceIn(0, h - 1)
        val cy1 = (h * 0.72f).toInt().coerceIn(cy0, h - 1)
        val cx0 = (w * 0.26f).toInt().coerceIn(0, w - 1)
        val cx1 = (w * 0.74f).toInt().coerceIn(cx0, w - 1)
        for (y in cy0..cy1 step max(1, (cy1 - cy0) / 8)) {
            val row = y * w
            for (x in cx0..cx1 step max(1, (cx1 - cx0) / 8)) {
                val tc = targetPixels[row + x]
                if (Color.alpha(tc) > 200) {
                    val r = Color.red(tc)
                    val g = Color.green(tc)
                    val b = Color.blue(tc)
                    val l = targetLum[row + x]
                    if (r >= g && (r - b) > 6 && l in 52f..238f) {
                        skinRSum += r
                        skinGSum += g
                        skinBSum += b
                        skinLumSum += l
                        skinCount++
                    }
                }
            }
        }
        val targetSkinR = if (skinCount >= 6) skinRSum / skinCount else 188f
        val targetSkinG = if (skinCount >= 6) skinGSum / skinCount else 146f
        val targetSkinB = if (skinCount >= 6) skinBSum / skinCount else 124f
        val targetSkinLum = if (skinCount >= 6) skinLumSum / skinCount else 155f

        val cxAnchor = donorCenterX.coerceIn(0.28f, 0.72f)
        val cyAnchor = donorCenterY.coerceIn(0.36f, 0.64f)
        val contourLut = buildContourRadiusLut(donorContourNorm, cxAnchor, cyAnchor)

        // Directional blending: keep cheeks/chin/jaw solid ON target while blending smoothly at Forehead & (on side faces) Ear side
        val featherNorm = featherRatio.coerceIn(0.10f, 0.90f)
        val baseCore = (0.93f - featherNorm * 0.06f - if (smartBlend) 0.01f else 0f).coerceIn(0.84f, 0.95f)
        val halfW = w * cxAnchor
        val halfH = h * cyAnchor
        val rxInv = 1f / max(1f, w * 0.49f)
        val ryInv = 1f / max(1f, h * 0.49f)
        val wInv = 1f / max(1, w - 1)
        val hInv = 1f / max(1, h - 1)
        val clampedBlend = blendIntensity.coerceIn(0f, 1f)
        val clampedSideYaw = sideYawFactor.coerceIn(0f, 1f)

        // Normalized radius grid [0..1+], precomputed around donor's true contour anchor
        val rNormGrid = FloatArray(total)
        for (y in 0 until h) {
            val ny = (y - halfH) * ryInv
            val jawTaper = if (ny > 0.14f) (1f - (ny - 0.14f) * 0.14f).coerceIn(0.84f, 1f) else 1f
            val vPos = y * hInv
            val uY = vPos - cyAnchor
            val borderY = min(vPos, 1f - vPos)
            val row = y * w
            for (x in 0 until w) {
                val uPos = x * wInv
                val borderMin = min(min(uPos, 1f - uPos), borderY)
                // Always feather cleanly to alpha=0 before hitting the rectangular bitmap boundary
                val borderR = (1f - (borderMin - 0.025f) / 0.065f).coerceIn(0f, 1.2f)
                val contourR = if (contourLut != null) {
                    val uX = uPos - cxAnchor
                    val dist = hypot(uX.toDouble(), uY.toDouble()).toFloat()
                    var angDeg = Math.toDegrees(atan2(uY.toDouble(), uX.toDouble())).toFloat()
                    if (angDeg < 0f) angDeg += 360f
                    val bin = ((angDeg / 360f) * LUT_BINS).toInt().coerceIn(0, LUT_BINS - 1)
                    val maxRad = contourLut[bin]
                    dist / max(0.18f, maxRad)
                } else {
                    val nx = ((x - halfW) * rxInv) / jawTaper
                    sqrt(nx * nx + ny * ny)
                }
                rNormGrid[row + x] = max(contourR, borderR)
            }
        }

        // Forehead-to-Brow Seamless Tone Harmonizer:
        // Match donor upper brow-ridge & temple skin tone/luminance into target forehead lighting
        // while keeping dark eyebrows, irises, and mid-face contrast untouched.
        val harmStrength = foreheadToneHarmonize.coerceIn(0f, 1f)
        val effectiveForeCut = (foreheadCutYRatio - foreheadCutShift.coerceIn(-0.14f, 0.14f) * 0.45f).coerceIn(0.06f, 0.36f)
        if (harmStrength > 0.02f) {
            var browRSum = 0f
            var browGSum = 0f
            var browBSum = 0f
            var browCnt = 0
            val by0 = (effectiveForeCut * h).toInt().coerceIn(0, h - 1)
            val by1 = ((effectiveForeCut + 0.14f) * h).toInt().coerceIn(by0, h - 1)
            val bx0 = (w * 0.26f).toInt().coerceIn(0, w - 1)
            val bx1 = (w * 0.74f).toInt().coerceIn(bx0, w - 1)
            for (y in by0..by1 step max(1, (by1 - by0) / 6)) {
                val row = y * w
                for (x in bx0..bx1 step max(1, (bx1 - bx0) / 8)) {
                    val pc = patchPixels[row + x]
                    if (Color.alpha(pc) > 180) {
                        val pr = Color.red(pc)
                        val pg = Color.green(pc)
                        val pb = Color.blue(pc)
                        val pl = patchLum[row + x]
                        if (pr >= pg && (pr - pb) >= 2 && pl > 58f) {
                            browRSum += pr
                            browGSum += pg
                            browBSum += pb
                            browCnt++
                        }
                    }
                }
            }
            val refForeR = targetForeheadSkinRgb?.first ?: targetSkinR
            val refForeG = targetForeheadSkinRgb?.second ?: targetSkinG
            val refForeB = targetForeheadSkinRgb?.third ?: targetSkinB
            if (browCnt >= 4) {
                val dBrowR = browRSum / browCnt
                val dBrowG = browGSum / browCnt
                val dBrowB = browBSum / browCnt
                val deltaR = (refForeR - dBrowR).coerceIn(-20f, 20f)
                val deltaG = (refForeG - dBrowG).coerceIn(-20f, 20f)
                val deltaB = (refForeB - dBrowB).coerceIn(-20f, 20f)
                val endY = ((effectiveForeCut + 0.14f + foreheadSoftness.coerceIn(0.15f, 1f) * 0.07f) * h)
                    .toInt().coerceIn(2, h)
                val bandSpan = max(8f, endY - effectiveForeCut * h * 0.4f)
                for (y in 0 until endY) {
                    val row = y * w
                    val yt = ((endY - y) / bandSpan).coerceIn(0f, 1f)
                    val wVert = (yt * yt * (3f - 2f * yt)) * harmStrength * 0.45f
                    if (wVert <= 0.01f) continue
                    for (x in 0 until w) {
                        val idx = row + x
                        val pc = patchPixels[idx]
                        val pA = Color.alpha(pc)
                        if (pA < 10) continue
                        val pr = Color.red(pc)
                        val pg = Color.green(pc)
                        val pb = Color.blue(pc)
                        val pl = patchLum[idx]
                        // Protect dark eyebrow hairs & lashes from washing out
                        val skinWeight = ((pl - 44f) / 48f).coerceIn(0f, 1f)
                        if (skinWeight <= 0.02f) continue
                        val k = wVert * skinWeight
                        val nr = (pr + deltaR * k).toInt().coerceIn(0, 255)
                        val ng = (pg + deltaG * k).toInt().coerceIn(0, 255)
                        val nb = (pb + deltaB * k).toInt().coerceIn(0, 255)
                        patchPixels[idx] = Color.argb(pA, nr, ng, nb)
                        patchLum[idx] = 0.299f * nr + 0.587f * ng + 0.114f * nb
                    }
                }
            }
        }

        // Real Skin Pore & Grain Matching (anti-plastic realism):
        // Measure target camera skin micro-grain on clean skin pixels and match it across donor skin midtones
        // while keeping eyes, brows, lashes, and lip contours crisp.
        val texStrength = skinTextureMatch.coerceIn(0f, 1f)
        if (texStrength > 0.02f) {
            var grainSum = 0f
            var grainCount = 0
            for (y in cy0..cy1 step max(1, (cy1 - cy0) / 10)) {
                val row = y * w
                val yUp = if (y > 0) (y - 1) * w else row
                val yDn = if (y < h - 1) (y + 1) * w else row
                for (x in cx0..cx1 step max(1, (cx1 - cx0) / 10)) {
                    val idx = row + x
                    val tc = targetPixels[idx]
                    if (Color.alpha(tc) > 200) {
                        val tr = Color.red(tc)
                        val tg = Color.green(tc)
                        val tb = Color.blue(tc)
                        if (tr >= tg && (tr - tb) > 4 && targetLum[idx] in 50f..238f) {
                            val xL = if (x > 0) x - 1 else x
                            val xR = if (x < w - 1) x + 1 else x
                            val localBlur = (targetLum[row + xL] + targetLum[row + xR] + targetLum[yUp + x] + targetLum[yDn + x]) * 0.25f
                            val hf = abs(targetLum[idx] - localBlur)
                            if (hf < 9.5f) {
                                grainSum += hf
                                grainCount++
                            }
                        }
                    }
                }
            }
            val targetGrainAmp = if (grainCount >= 6) (grainSum / grainCount).coerceIn(0.6f, 6.5f) else 2.2f
            for (y in 1 until h - 1) {
                val row = y * w
                val yUp = (y - 1) * w
                val yDn = (y + 1) * w
                for (x in 1 until w - 1) {
                    val idx = row + x
                    if (rNormGrid[idx] > 0.94f) continue
                    val pc = patchPixels[idx]
                    val pA = Color.alpha(pc)
                    if (pA < 120) continue
                    val pl = patchLum[idx]
                    if (pl !in 52f..236f) continue
                    val pr = Color.red(pc)
                    val pg = Color.green(pc)
                    val pb = Color.blue(pc)
                    if (pr < pg) continue

                    val pGrad = (abs(patchLum[row + x + 1] - patchLum[row + x - 1]) +
                        abs(patchLum[yDn + x] - patchLum[yUp + x])) * 0.5f
                    // Protect sharp eye/brow/lip edges
                    if (pGrad > 13.5f) continue

                    val smoothMask = ((13.5f - pGrad) / 9f).coerceIn(0f, 1f)
                    val tc = targetPixels[idx]
                    val tDetail = if (Color.alpha(tc) > 180 &&
                        Color.red(tc) >= Color.green(tc) &&
                        (abs(Color.red(tc) - targetSkinR) + abs(Color.green(tc) - targetSkinG) + abs(Color.blue(tc) - targetSkinB)) < 75f
                    ) {
                        val tBlur = (targetLum[row + x - 1] + targetLum[row + x + 1] + targetLum[yUp + x] + targetLum[yDn + x]) * 0.25f
                        (targetLum[idx] - tBlur).coerceIn(-6.5f, 6.5f)
                    } else 0f

                    val hash = (((x * 73856093) xor (y * 19349663)) and 0xFF) / 127.5f - 1.0f
                    val grainDelta = ((hash * targetGrainAmp * 1.15f + tDetail * 0.45f) * texStrength * smoothMask)
                        .coerceIn(-11f, 11f)
                    if (abs(grainDelta) > 0.35f) {
                        val nr = (pr + grainDelta).toInt().coerceIn(0, 255)
                        val ng = (pg + grainDelta).toInt().coerceIn(0, 255)
                        val nb = (pb + grainDelta).toInt().coerceIn(0, 255)
                        patchPixels[idx] = Color.argb(pA, nr, ng, nb)
                        patchLum[idx] = 0.299f * nr + 0.587f * ng + 0.114f * nb
                    }
                }
            }
        }

        // Sheer Bridal Veil (Ghoonghat) & Sequin Sparkle Detector:
        // If target face sits behind a tinted translucent veil sprinkled with sequins, preserve
        // that delicate sheer color tint & glitter highlights IN FRONT of the swapped face.
        var sequinCount = 0
        var veilSatSum = 0f
        var veilCnt = 0
        val veilY0 = (effectiveForeCut * h).toInt().coerceIn(1, h - 2)
        val veilY1 = (h * 0.80f).toInt().coerceIn(veilY0 + 1, h - 1)
        val veilX0 = (w * 0.18f).toInt().coerceIn(1, w - 2)
        val veilX1 = (w * 0.82f).toInt().coerceIn(veilX0 + 1, w - 1)
        for (y in veilY0 until veilY1 step max(1, (veilY1 - veilY0) / 36)) {
            val row = y * w
            val yU = (y - 1) * w
            val yD = (y + 1) * w
            for (x in veilX0 until veilX1 step max(1, (veilX1 - veilX0) / 36)) {
                val idx = row + x
                if (rNormGrid[idx] > 0.84f) continue
                val tc = targetPixels[idx]
                if (Color.alpha(tc) < 200) continue
                val tr = Color.red(tc)
                val tg = Color.green(tc)
                val tb = Color.blue(tc)
                val mx = max(tr, max(tg, tb))
                val mn = min(tr, min(tg, tb))
                if (mx > 40) {
                    veilSatSum += (mx - mn).toFloat() / mx
                    veilCnt++
                }
                val tG = (abs(targetLum[row + x + 1] - targetLum[row + x - 1]) +
                    abs(targetLum[yD + x] - targetLum[yU + x])) * 0.5f
                if (targetLum[idx] > targetSkinLum + 26f && tG in 11f..92f) {
                    sequinCount++
                }
            }
        }
        val avgVeilSat = if (veilCnt > 0) veilSatSum / veilCnt else 0f
        val hasSheerVeil = (sequinCount >= 5 && avgVeilSat > 0.30f) || (sequinCount >= 10 && avgVeilSat > 0.24f)
        if (hasSheerVeil) {
            for (y in 1 until h - 1) {
                val row = y * w
                val yU = (y - 1) * w
                val yD = (y + 1) * w
                for (x in 1 until w - 1) {
                    val idx = row + x
                    if (rNormGrid[idx] >= 0.99f) continue
                    val pc = patchPixels[idx]
                    val pA = Color.alpha(pc)
                    if (pA < 10) continue
                    val tc = targetPixels[idx]
                    if (Color.alpha(tc) < 120) continue
                    val pr = Color.red(pc).toFloat()
                    val pg = Color.green(pc).toFloat()
                    val pb = Color.blue(pc).toFloat()
                    val tr = Color.red(tc).toFloat()
                    val tg = Color.green(tc).toFloat()
                    val tb = Color.blue(tc).toFloat()
                    val tG = (abs(targetLum[row + x + 1] - targetLum[row + x - 1]) +
                        abs(targetLum[yD + x] - targetLum[yU + x])) * 0.5f
                    val isSequinSparkle = targetLum[idx] > targetSkinLum + 22f && tG > 9.5f
                    val glaze = if (isSequinSparkle) {
                        ((targetLum[idx] - (targetSkinLum + 16f)) / 42f).coerceIn(0.45f, 0.88f)
                    } else {
                        0.22f
                    }
                    val nr = (pr + (tr - pr) * glaze).toInt().coerceIn(0, 255)
                    val ng = (pg + (tg - pg) * glaze).toInt().coerceIn(0, 255)
                    val nb = (pb + (tb - pb) * glaze).toInt().coerceIn(0, 255)
                    patchPixels[idx] = Color.argb(pA, nr, ng, nb)
                    patchLum[idx] = 0.299f * nr + 0.587f * ng + 0.114f * nb
                }
            }
        }

        // Layer 3 foreground occlusion mask (0..1 -> higher means reveal original target foreground ON TOP)
        val occlusionMask = if (preserveTargetLayers || preserveHighContrastOcclusions) {
            detectForegroundOcclusionMask(
                w = w,
                h = h,
                targetPixels = targetPixels,
                targetLum = targetLum,
                rNormGrid = rNormGrid,
                targetSkinR = targetSkinR,
                targetSkinG = targetSkinG,
                targetSkinB = targetSkinB,
                targetSkinLum = targetSkinLum,
                foreheadCutYRatio = effectiveForeCut,
                foreheadSoftness = foreheadSoftness,
                preserveTargetLayers = preserveTargetLayers,
                preserveHighContrastOcclusions = preserveHighContrastOcclusions,
                centerX = cxAnchor,
                earSideSign = earSideSign,
                sideYawFactor = clampedSideYaw
            )
        } else {
            null
        }

        val earSpanDenom = if (earSideSign < 0f) max(0.18f, cxAnchor) else max(0.18f, 1f - cxAnchor)
        for (y in 0 until h) {
            val row = y * w
            val yUp = if (y > 0) (y - 1) * w else row
            val yDown = if (y < h - 1) (y + 1) * w else row
            val vPos = y * hInv
            // Forehead top blend weight: keep eyebrows 100% opaque below effectiveForeCut, fade only at/above brow cut
            val foreBlendW = ((effectiveForeCut + 0.03f - vPos) / 0.09f).coerceIn(0f, 1f).let {
                it * it * (3f - 2f * it)
            }
            // Lower-jaw protection: keep chin & bottom jawline crisp so profile face sits ON target
            val jawLowerSuppress = ((vPos - 0.68f) / 0.22f).coerceIn(0f, 1f)

            for (x in 0 until w) {
                val idx = row + x
                val r = rNormGrid[idx]

                if (r >= 1.0f) {
                    patchPixels[idx] = Color.TRANSPARENT
                    continue
                }

                val pc = patchPixels[idx]
                val pA = Color.alpha(pc)
                if (pA == 0) continue

                val uPos = x * wInv
                val dxFromCenter = uPos - cxAnchor
                // Ear-side soft blend on side faces only (leaves opposite front outer profile edge sharp!)
                val earSideReach = if (clampedSideYaw > 0.12f && earSideSign != 0f) {
                    ((dxFromCenter * earSideSign) / earSpanDenom).coerceIn(0f, 1f)
                } else 0f
                val earVertSpan = if (vPos < 0.78f) {
                    1f
                } else {
                    (1f - ((vPos - 0.78f) / 0.20f)).coerceIn(0f, 1f)
                }
                val earBlendW = earSideReach * earVertSpan * clampedSideYaw

                val localCore = (baseCore -
                    foreBlendW * (0.04f + featherNorm * 0.08f) -
                    earBlendW * (0.06f + featherNorm * 0.14f)).coerceIn(0.60f, 0.94f)

                val tc = targetPixels[idx]
                val tcAlpha = Color.alpha(tc)
                val xL = if (x > 0) x - 1 else x
                val xR = if (x < w - 1) x + 1 else x

                val pGx = patchLum[row + xR] - patchLum[row + xL]
                val pGy = patchLum[yDown + x] - patchLum[yUp + x]
                val patchGrad = (abs(pGx) + abs(pGy)) * 0.5f

                val targetGrad = if (tcAlpha > 25 &&
                    Color.alpha(targetPixels[row + xL]) > 25 &&
                    Color.alpha(targetPixels[row + xR]) > 25 &&
                    Color.alpha(targetPixels[yUp + x]) > 25 &&
                    Color.alpha(targetPixels[yDown + x]) > 25
                ) {
                    val tGx = targetLum[row + xR] - targetLum[row + xL]
                    val tGy = targetLum[yDown + x] - targetLum[yUp + x]
                    (abs(tGx) + abs(tGy)) * 0.5f
                } else {
                    patchGrad
                }

                val occReveal = occlusionMask?.get(idx) ?: 0f

                if (r <= localCore) {
                    if (occReveal > 0.03f) {
                        val outA = (pA * (1f - occReveal)).toInt().coerceIn(0, 255)
                        if (outA < 3) {
                            patchPixels[idx] = Color.TRANSPARENT
                        } else {
                            patchPixels[idx] = Color.argb(outA, Color.red(pc), Color.green(pc), Color.blue(pc))
                        }
                    }
                    continue
                }

                val t = ((r - localCore) / max(0.01f, 1.0f - localCore)).coerceIn(0f, 1f)
                val contrastEnergy = max(targetGrad, targetGrad * 0.62f + patchGrad * 0.38f)
                val contrastFactor = (contrastEnergy / 30f).coerceIn(0f, 1f)

                val pR = Color.red(pc)
                val pG = Color.green(pc)
                val pB = Color.blue(pc)
                val tR = Color.red(tc)
                val tG = Color.green(tc)
                val tB = Color.blue(tc)

                val baseHermite = 1f - (t * t * (3f - 2f * t))
                val contrastExponent = 1.06f + (1f - contrastFactor) * 0.30f - contrastFactor * 0.14f
                var borderAlpha = baseHermite.pow(contrastExponent) * (1f - occReveal)

                // Gently soften upper forehead/ear-temple hair rim without eating front cheek or jaw edge
                val allowUpperHairSoften = foreBlendW > 0.25f || earBlendW > 0.25f || clampedSideYaw < 0.15f
                if (preserveHighContrastOcclusions && allowUpperHairSoften && y < h * 0.48f && tcAlpha > 25 && r > 0.86f && targetGrad > 16f && targetGrad > patchGrad * 1.2f) {
                    val occlusionWeight = ((targetGrad - 16f) / 34f).coerceIn(0f, 0.72f)
                    val rimFactor = ((r - 0.86f) / 0.14f).coerceIn(0f, 1f)
                    borderAlpha *= (1f - occlusionWeight * rimFactor * 0.62f)
                }

                val outAlpha = (pA * borderAlpha).toInt().coerceIn(0, 255)
                if (outAlpha < 2) {
                    patchPixels[idx] = Color.TRANSPARENT
                    continue
                }

                // Directional rim integration ONLY at Forehead & Ear side (never stains crisp front profile edge or lower jaw!)
                val rOut: Int
                val gOut: Int
                val bOut: Int
                val isTargetSkinLike = tcAlpha > 180 &&
                    targetLum[idx] > 48f &&
                    tR >= tG &&
                    (abs(tR - targetSkinR) + abs(tG - targetSkinG) + abs(tB - targetSkinB)) < 110f

                val dirRimAllow = max(foreBlendW, max(earBlendW, (1f - clampedSideYaw * 0.85f) * 0.55f)) *
                    (1f - jawLowerSuppress * 0.90f)
                if (smartBlend && clampedBlend > 0.01f && isTargetSkinLike && t > 0.32f && dirRimAllow > 0.08f) {
                    val rimT = ((t - 0.32f) / 0.68f).coerceIn(0f, 1f)
                    val pullStrength = (rimT * rimT * (1f - contrastFactor * 0.55f) * 0.24f * clampedBlend * dirRimAllow)
                        .coerceIn(0f, 0.24f)
                    rOut = (pR + (tR - pR) * pullStrength).toInt().coerceIn(0, 255)
                    gOut = (pG + (tG - pG) * pullStrength).toInt().coerceIn(0, 255)
                    bOut = (pB + (tB - pB) * pullStrength).toInt().coerceIn(0, 255)
                } else {
                    rOut = pR
                    gOut = pG
                    bOut = pB
                }

                patchPixels[idx] = Color.argb(outAlpha, rOut, gOut, bOut)
            }
        }

        patch.setPixels(patchPixels, 0, w, 0, 0, w, h)

        if (!returnForegroundPunch || occlusionMask == null) {
            return null
        }

        val punchPixels = IntArray(total)
        for (i in 0 until total) {
            val a = (occlusionMask[i] * 255f).toInt().coerceIn(0, 255)
            punchPixels[i] = if (a > 6) Color.argb(a, 255, 255, 255) else Color.TRANSPARENT
        }
        return Bitmap.createBitmap(punchPixels, w, h, Bitmap.Config.ARGB_8888).apply {
            setHasAlpha(true)
        }
    }

    /**
     * Automatically builds Layer 3 (Foreground Target Reveal Matte) combining:
     * 1) Forehead / Hairline / Maang Tikka layer cleanly starting just above the eyebrows,
     * 2) Dark hair strands & bangs, bright veil / jewelry / glasses,
     * 3) Perimeter-seeded foreign foreground objects (hands, fingers, flowers, props) crossing cheeks/chin.
     */
    private fun detectForegroundOcclusionMask(
        w: Int,
        h: Int,
        targetPixels: IntArray,
        targetLum: FloatArray,
        rNormGrid: FloatArray,
        targetSkinR: Float,
        targetSkinG: Float,
        targetSkinB: Float,
        targetSkinLum: Float,
        foreheadCutYRatio: Float,
        foreheadSoftness: Float,
        preserveTargetLayers: Boolean,
        preserveHighContrastOcclusions: Boolean,
        centerX: Float = 0.50f,
        earSideSign: Float = 0f,
        sideYawFactor: Float = 0f
    ): FloatArray {
        val total = w * h
        val mask = FloatArray(total)
        val visited = BooleanArray(total)
        val queue = IntArray(total)
        var qHead = 0
        var qTail = 0

        val foreCut = foreheadCutYRatio.coerceIn(0.06f, 0.36f)
        val foreFadeBand = (0.03f + foreheadSoftness.coerceIn(0.15f, 1.0f) * 0.13f)
        val darkHairCutoff = min(92f, targetSkinLum * 0.64f)
        val brightJewelCutoff = max(182f, targetSkinLum + 20f)
        val hInv = 1f / max(1, h - 1)
        val wInv = 1f / max(1, w - 1)

        // Sample dominant hair tone from crown above forehead
        var hSumR = 0L
        var hSumG = 0L
        var hSumB = 0L
        var hCnt = 0
        val crownMaxY = ((foreCut - 0.03f).coerceAtLeast(0.05f) * h).toInt().coerceIn(2, h - 1)
        for (y in 0 until crownMaxY) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (rNormGrid[idx] > 1.03f) continue
                val tc = targetPixels[idx]
                if (Color.alpha(tc) < 40) continue
                val tr = Color.red(tc)
                val tg = Color.green(tc)
                val tb = Color.blue(tc)
                val sDist = abs(tr - targetSkinR) + abs(tg - targetSkinG) + abs(tb - targetSkinB)
                if (sDist > 38f || targetLum[idx] < targetSkinLum * 0.72f) {
                    hSumR += tr; hSumG += tg; hSumB += tb; hCnt++
                }
            }
        }
        val hasCrownHairRef = hCnt >= 10
        val hairRefR = if (hasCrownHairRef) hSumR.toFloat() / hCnt else 32f
        val hairRefG = if (hasCrownHairRef) hSumG.toFloat() / hCnt else 28f
        val hairRefB = if (hasCrownHairRef) hSumB.toFloat() / hCnt else 26f

        for (y in 0 until h) {
            val v = y * hInv
            val row = y * w
            val yUp = if (y > 0) (y - 1) * w else row
            val yDown = if (y < h - 1) (y + 1) * w else row

            for (x in 0 until w) {
                val idx = row + x
                val r = rNormGrid[idx]
                if (r > 1.03f) continue

                val tc = targetPixels[idx]
                if (Color.alpha(tc) < 30) continue

                val uSigned = x * wInv - centerX
                val uAbs = abs(uSigned) * 2f // 0 at donor midline, ~1 at outer span
                val archedCut = foreCut - uAbs * 0.035f

                // Smooth elliptical inner-face T-zone + eyebrow shields (keeps glabella open for bindi/tikka!)
                val dNoseMouth = hypot((uSigned / 0.30f).toDouble(), ((v - (foreCut + 0.34f)) / 0.36f).toDouble()).toFloat()
                val dLeftEye = hypot(((uSigned + 0.19f) / 0.16f).toDouble(), ((v - (foreCut + 0.14f)) / 0.11f).toDouble()).toFloat()
                val dRightEye = hypot(((uSigned - 0.19f) / 0.16f).toDouble(), ((v - (foreCut + 0.14f)) / 0.11f).toDouble()).toFloat()
                val dLeftBrow = hypot(((uSigned + 0.21f) / 0.12f).toDouble(), ((v - (foreCut + 0.03f)) / 0.06f).toDouble()).toFloat()
                val dRightBrow = hypot(((uSigned - 0.21f) / 0.12f).toDouble(), ((v - (foreCut + 0.03f)) / 0.06f).toDouble()).toFloat()
                val dLip = hypot((uSigned / 0.22f).toDouble(), ((v - 0.74f) / 0.10f).toDouble()).toFloat()
                val coreDist = min(min(dNoseMouth, min(dLeftEye, dRightEye)), min(dLeftBrow, dRightBrow))
                val coreShield = if (coreDist <= 0.88f) {
                    1f
                } else if (coreDist < 1.26f) {
                    val st = ((1.26f - coreDist) / 0.38f).coerceIn(0f, 1f)
                    st * st * (3f - 2f * st)
                } else {
                    0f
                }

                val tR = Color.red(tc)
                val tG = Color.green(tc)
                val tB = Color.blue(tc)
                val tLum = targetLum[idx]
                val maxC = max(tR, max(tG, tB))
                val minC = min(tR, min(tG, tB))
                val tSat = if (maxC > 0) (maxC - minC).toFloat() / maxC else 0f
                val colorDist = abs(tR - targetSkinR) + abs(tG - targetSkinG) + abs(tB - targetSkinB)
                val xL = if (x > 0) x - 1 else x
                val xR = if (x < w - 1) x + 1 else x
                val tGrad = (abs(targetLum[row + xR] - targetLum[row + xL]) +
                    abs(targetLum[yDown + x] - targetLum[yUp + x])) * 0.5f

                // Lower-face Nath / nose-ring & cheek-chain detector (protecting eyes, brows, and natural lips)
                var nathReveal = 0f
                val inNathZone = preserveHighContrastOcclusions &&
                    v in (foreCut + 0.18f)..0.96f &&
                    r <= 1.04f &&
                    dLeftEye > 1.15f &&
                    dRightEye > 1.15f &&
                    dLeftBrow > 1.15f &&
                    dRightBrow > 1.15f
                if (inNathZone) {
                    val isBrightPearl = tLum > max(188f, targetSkinLum + 26f) && tGrad > 11.5f && colorDist > 28f && (dLip > 1.08f || tGrad > 16f)
                    val isGoldNath = tR > targetSkinR * 0.80f && (tR - tB) > 30f && colorDist > 30f && tLum > 78f && (tGrad > 10.5f || (tSat > 0.34f && tLum > targetSkinLum * 0.84f)) && (dLip > 1.08f || tGrad > 14f)
                    val isGemDrop = tSat > 0.44f && colorDist > 48f && tGrad > 9.5f && dLip > 1.18f
                    val isFiligreeArc = tGrad > 14f && colorDist > 38f && tLum > targetSkinLum * 0.78f && dLip > 1.12f
                    if (isBrightPearl || isGoldNath || isGemDrop || isFiligreeArc) {
                        nathReveal = max(tGrad / 22f, colorDist / 60f).coerceIn(0.74f, 1f)
                    }
                }

                // Keep lower face / jaw / chin clear unless genuine Nath / cheek jewelry sits there
                val lowerClear = v > (foreCut + 0.24f) && coreDist < 1.32f
                if ((coreShield >= 0.96f || lowerClear) && nathReveal <= 0.04f) continue

                var reveal = nathReveal
                var revealIsAccessory = nathReveal > 0.04f

                // 1) Automatic Forehead / Hairline top layer softly fading above donor eyebrows
                if (preserveTargetLayers) {
                    if (v < archedCut) {
                        val ft = ((archedCut - v) / max(0.04f, foreFadeBand)).coerceIn(0f, 1f)
                        val smoothFt = ft * ft * (3f - 2f * ft)
                        reveal = max(reveal, if (ft >= 0.72f) 1f else smoothFt)
                    }
                }

                val inGlabellaOrnament = v < (foreCut + 0.12f) && uAbs < 0.16f
                if (preserveHighContrastOcclusions && (coreShield < 0.45f || inGlabellaOrnament)) {
                    // 2a) Forehead/crown/glabella jewelry (maang tikka, bindi, matha patti, crown/veil, glasses rims)
                    val inUpperZone = v < (foreCut + 0.08f) && uAbs < 0.88f
                    if (inUpperZone || inGlabellaOrnament || (r > 0.86f && v < 0.45f)) {
                        val isBrightJewel = tLum > brightJewelCutoff && (tGrad > 8f || tSat < 0.24f || colorDist > 38f)
                        val isGoldMetal = tR > targetSkinR * 0.78f && (tR - tB) > 26f && colorDist > 32f &&
                            ((tSat > 0.32f && (tR - tB) > 36f) || tGrad > 9.5f)
                        val isColoredGemOrBindi = tSat > 0.36f && colorDist > 42f && (inGlabellaOrnament || v < foreCut + 0.06f)
                        val isDarkBindi = inGlabellaOrnament && uAbs < 0.14f && v > (foreCut - 0.10f) &&
                            tLum < targetSkinLum * 0.62f && colorDist > 40f
                        val isFiligree = (inGlabellaOrnament || v < foreCut + 0.04f) && colorDist > 42f && tGrad > 11f && tLum > 42f &&
                            !(hasCrownHairRef && abs(tR - hairRefR) + abs(tG - hairRefG) + abs(tB - hairRefB) < 38f)
                        if (isBrightJewel || isGoldMetal || isColoredGemOrBindi || isDarkBindi || isFiligree) {
                            val sStr = when {
                                isBrightJewel -> ((tLum - (brightJewelCutoff - 8f)) / 32f).coerceIn(0.70f, 1f)
                                isColoredGemOrBindi -> (colorDist / 66f).coerceIn(0.75f, 1f)
                                isDarkBindi -> ((targetSkinLum * 0.72f - tLum) / 34f).coerceIn(0.80f, 1f)
                                isGoldMetal -> (colorDist / 58f).coerceIn(0.72f, 1f)
                                else -> (tGrad / 20f).coerceIn(0.70f, 0.96f)
                            }
                            if (sStr > reveal) {
                                reveal = sStr
                                revealIsAccessory = true
                            }
                        }
                    }

                    // 2b) Hair strands strictly above eyebrow ceiling + ear-side temple hair (never eyebrows or front edge!)
                    val isEarSide = sideYawFactor > 0.12f && earSideSign != 0f && (uSigned * earSideSign) > 0.10f
                    val isFrontRim = sideYawFactor > 0.12f && earSideSign != 0f && (uSigned * earSideSign) < -0.06f
                    val inHairPerimeter = v < (foreCut - 0.02f) ||
                        (v < 0.48f && when {
                            isEarSide -> (uAbs > 0.66f || r > 0.80f)
                            isFrontRim -> r > 0.94f && v < 0.36f
                            else -> (uAbs > 0.78f || r > 0.86f)
                        })
                    if (inHairPerimeter && coreShield < 0.28f) {
                        val hairDist = if (hasCrownHairRef) {
                            abs(tR - hairRefR) + abs(tG - hairRefG) + abs(tB - hairRefB)
                        } else 999f
                        val isDarkHair = tLum < darkHairCutoff && colorDist > 26f
                        val matchesHair = hasCrownHairRef && hairDist < 78f && hairDist < colorDist * 0.88f && colorDist > 26f
                        val isLitHair = colorDist > 40f && (tLum < targetSkinLum - 14f || tLum > targetSkinLum + 24f) &&
                            (v < foreCut - 0.01f || r > 0.86f) && tSat < 0.58f &&
                            (tLum < targetSkinLum - 16f || tGrad > 8f || r > 0.88f)
                        if (isDarkHair || matchesHair || isLitHair) {
                            val hStr = when {
                                isDarkHair -> ((darkHairCutoff + 8f - tLum) / 32f).coerceIn(0.68f, 1f)
                                matchesHair -> ((80f - hairDist) / 42f).coerceIn(0.66f, 1f)
                                else -> (colorDist / 72f).coerceIn(0.60f, 0.96f)
                            }
                            reveal = max(reveal, hStr)
                        }
                    }

                    // 3) Distinct non-skin upper/side foreground prop seeding
                    if (preserveTargetLayers && coreShield < 0.20f && r in 0.88f..1.02f && v < 0.55f) {
                        val isForeignNonSkin = colorDist > 82f && !(tR >= tG && (tR - tB) > 6 && tLum in 55f..230f)
                        if (isForeignNonSkin) {
                            visited[idx] = true
                            queue[qTail++] = idx
                            reveal = max(reveal, 0.86f)
                        }
                    }
                }

                if (coreShield > 0.02f && reveal > 0f && v >= archedCut && !revealIsAccessory) {
                    reveal *= (1f - coreShield)
                }
                if (reveal > 0.03f) {
                    mask[idx] = reveal
                }
            }
        }

        // Conservative BFS only along distinctly non-skin props outside center & lower face
        val dx4 = intArrayOf(-1, 1, 0, 0)
        val dy4 = intArrayOf(0, 0, -1, 1)
        while (qHead < qTail) {
            val cur = queue[qHead++]
            val cx = cur % w
            val cy = cur / w
            val cPix = targetPixels[cur]
            val cR = Color.red(cPix)
            val cG = Color.green(cPix)
            val cB = Color.blue(cPix)
            val cVal = mask[cur]

            for (dir in 0..3) {
                val nx = cx + dx4[dir]
                val ny = cy + dy4[dir]
                if (nx < 0 || nx >= w || ny < 0 || ny >= h) continue
                val nIdx = ny * w + nx
                if (visited[nIdx]) continue

                val nr = rNormGrid[nIdx]
                if (nr < 0.62f || nr > 1.02f) continue

                val nv = ny * hInv
                if (nv > 0.58f) continue
                val nuSigned = nx * wInv - 0.50f
                val dCenter = hypot((nuSigned / 0.30f).toDouble(), ((nv - (foreCut + 0.34f)) / 0.36f).toDouble()).toFloat()
                if (dCenter < 1.05f) continue

                val nPix = targetPixels[nIdx]
                if (Color.alpha(nPix) < 30) continue
                val nR = Color.red(nPix)
                val nG = Color.green(nPix)
                val nB = Color.blue(nPix)
                val stepDiff = abs(nR - cR) + abs(nG - cG) + abs(nB - cB)
                val skinDist = abs(nR - targetSkinR) + abs(nG - targetSkinG) + abs(nB - targetSkinB)

                if (stepDiff < 34f && skinDist > 64f) {
                    visited[nIdx] = true
                    queue[qTail++] = nIdx
                    val decayed = (cVal * 0.96f).coerceIn(0f, 0.92f)
                    if (decayed > mask[nIdx]) {
                        mask[nIdx] = decayed
                    }
                }
            }
        }

        // Smooth 2-pass separable alpha feathering on occlusion mask so boundaries never show sharp pixel steps
        val tmpMask = FloatArray(total)
        for (y in 0 until h) {
            val rOff = y * w
            for (x in 0 until w) {
                var sum = 0f
                var cnt = 0
                for (kx in -2..2) {
                    val nx = (x + kx).coerceIn(0, w - 1)
                    val wk = if (kx == 0) 2 else 1
                    sum += mask[rOff + nx] * wk
                    cnt += wk
                }
                tmpMask[rOff + x] = sum / cnt
            }
        }
        val smoothMask = FloatArray(total)
        for (y in 0 until h) {
            val rOff = y * w
            for (x in 0 until w) {
                var sum = 0f
                var cnt = 0
                for (ky in -2..2) {
                    val ny = (y + ky).coerceIn(0, h - 1)
                    val wk = if (ky == 0) 2 else 1
                    sum += tmpMask[ny * w + x] * wk
                    cnt += wk
                }
                val blurV = sum / cnt
                val origV = mask[rOff + x]
                smoothMask[rOff + x] = if (origV > 0.85f && blurV > 0.72f) origV else blurV
            }
        }

        return smoothMask
    }

    private const val LUT_BINS = 144

    private fun buildContourRadiusLut(
        contourNorm: List<Point2D>,
        centerX: Float = 0.50f,
        centerY: Float = 0.50f
    ): FloatArray? {
        if (contourNorm.size < 12) return null
        val angles = FloatArray(contourNorm.size)
        val radii = FloatArray(contourNorm.size)
        for (i in contourNorm.indices) {
            val dx = contourNorm[i].x - centerX
            val dy = contourNorm[i].y - centerY
            var ang = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
            if (ang < 0f) ang += 360f
            angles[i] = ang
            radii[i] = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceIn(0.18f, 0.485f)
        }

        // Sort points by angle around contour anchor so linear angular interpolation works on any vertex order
        val order = contourNorm.indices.sortedBy { angles[it] }
        val sortedA = FloatArray(order.size)
        val sortedR = FloatArray(order.size)
        for (i in order.indices) {
            sortedA[i] = angles[order[i]]
            sortedR[i] = radii[order[i]]
        }

        val lut = FloatArray(LUT_BINS)
        val n = sortedA.size
        for (b in 0 until LUT_BINS) {
            val deg = (b + 0.5f) * (360f / LUT_BINS)
            var idx = 0
            while (idx < n && sortedA[idx] < deg) idx++
            val p0 = (idx - 1 + n) % n
            val p1 = idx % n
            var a0 = sortedA[p0]
            var a1 = sortedA[p1]
            if (p1 == 0 && p0 == n - 1) {
                a1 += 360f
            } else if (a1 < a0) {
                a1 += 360f
            }
            var q = deg
            if (q < a0) q += 360f
            val span = max(1e-3f, a1 - a0)
            val t = ((q - a0) / span).coerceIn(0f, 1f)
            lut[b] = (sortedR[p0] + (sortedR[p1] - sortedR[p0]) * t) * 0.96f
        }
        return lut
    }

    /**
     * Radial feather fallback when swap matrix inversion is degenerate.
     */
    fun applyFallbackShaderFeather(
        patch: Bitmap,
        featherRatio: Float,
        smartBlend: Boolean
    ) {
        val w = patch.width
        val h = patch.height
        val canvas = Canvas(patch)
        val innerStop = (0.82f - featherRatio * 0.16f - if (smartBlend) 0.03f else 0f).coerceIn(0.62f, 0.85f)
        val gradient = RadialGradient(
            0f,
            0f,
            1f,
            intArrayOf(Color.WHITE, Color.WHITE, Color.argb(180, 255, 255, 255), Color.TRANSPARENT),
            floatArrayOf(0f, innerStop, (innerStop + 1f) * 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        gradient.setLocalMatrix(
            Matrix().apply {
                setScale(w * 0.49f, h * 0.49f)
                postTranslate(w * 0.5f, h * 0.5f)
            }
        )
        val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = gradient
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        canvas.drawRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), shaderPaint)
    }
}
