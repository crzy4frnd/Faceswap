package com.facemorph.studio.engine

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

object NativeAssetSegmenter {

    private data class RgbCluster(val r: Float, val g: Float, val b: Float, var count: Int)

    fun prepareAlignedBitmap(source: Bitmap, maxSide: Int = 720): Bitmap {
        val scale = if (source.width > maxSide || source.height > maxSide) {
            min(maxSide.toFloat() / source.width, maxSide.toFloat() / source.height)
        } else 1f

        val w = max(20, (source.width * scale).toInt())
        val h = max(20, (source.height * scale).toInt())
        val scaled = if (w != source.width || h != source.height) {
            Bitmap.createScaledBitmap(source, w, h, true)
        } else {
            source.copy(Bitmap.Config.ARGB_8888, false)
        }
        val argb = if (scaled.config != Bitmap.Config.ARGB_8888) {
            scaled.copy(Bitmap.Config.ARGB_8888, false).also {
                if (scaled !== source) scaled.recycle()
            }
        } else {
            scaled
        }
        argb.setHasAlpha(true)
        return argb
    }

    /**
     * Multi-cluster edge-aware foreground segmentation starting from all 4 borders.
     * - Handles uneven, shaded, wood, or textured tabletop/wall backgrounds using up to 10 border clusters.
     * - Guards crisp garment edges with a Sobel luminance + chroma barrier map.
     * - Removes interior enclosed loops (armholes, collar openings, jewelry loops) while protecting white prints.
     * - Strips disconnected stray peripheral objects when removeExtraneousObjects is true.
     * - Decontaminates border fringe pixels against nearest background cluster to eliminate white dotted halos.
     */
    fun extractTransparentAsset(
        source: Bitmap,
        tolerance: Int = 35,
        removeExtraneousObjects: Boolean = true,
        preserveInnerDetails: Boolean = false
    ): Bitmap {
        val aligned = prepareAlignedBitmap(source)
        val uncropped = extractTransparentAssetUncropped(
            alignedSource = aligned,
            tolerance = tolerance,
            removeExtraneousObjects = removeExtraneousObjects,
            preserveInnerDetails = preserveInnerDetails
        )
        return trimTransparentBounds(uncropped).also {
            if (it !== uncropped) uncropped.recycle()
        }
    }

    fun extractTransparentAssetUncropped(
        alignedSource: Bitmap,
        tolerance: Int = 35,
        removeExtraneousObjects: Boolean = true,
        preserveInnerDetails: Boolean = false,
        useLocalAi: Boolean = true,
        clothesOnlyAi: Boolean = false
    ): Bitmap {
        val w = alignedSource.width
        val h = alignedSource.height
        val total = w * h
        val pixels = IntArray(total)
        alignedSource.getPixels(pixels, 0, w, 0, 0, w, h)

        if (useLocalAi && LocalNeuralSegmenter.isReady()) {
            val aiMask = LocalNeuralSegmenter.segmentAutoForeground(
                source = alignedSource,
                clothesOnly = clothesOnlyAi
            )
            if (aiMask != null && aiMask.confidence.size == total) {
                // Map BG Cutoff tolerance (6..80, default 35) to smooth neural threshold band
                val tolNorm = ((tolerance - 6) / 74f).coerceIn(0f, 1f)
                val cutoffLow = (0.54f - tolNorm * 0.40f).coerceIn(0.10f, 0.60f)
                val cutoffHigh = (cutoffLow + 0.24f).coerceIn(cutoffLow + 0.08f, 0.88f)
                val span = max(0.05f, cutoffHigh - cutoffLow)

                val fgKeep = BooleanArray(total)
                val outPixels = IntArray(total)
                for (i in 0 until total) {
                    val srcA = Color.alpha(pixels[i])
                    if (srcA < 10) continue
                    val conf = aiMask.confidence[i]
                    if (conf >= cutoffLow) {
                        val t = ((conf - cutoffLow) / span).coerceIn(0f, 1f)
                        val smoothT = t * t * (3f - 2f * t)
                        val outA = (srcA * smoothT).toInt().coerceIn(0, 255)
                        if (outA >= 12) {
                            fgKeep[i] = true
                            val c = pixels[i]
                            outPixels[i] = Color.argb(outA, Color.red(c), Color.green(c), Color.blue(c))
                        }
                    }
                }

                // Optional stray island removal (cleans small background noise clusters < 0.6% area)
                if (removeExtraneousObjects) {
                    val visited = BooleanArray(total)
                    val stack = IntArray(total)
                    val minComp = max(36, (total * 0.004f).toInt())
                    var bestSize = 0
                    val components = ArrayList<IntArray>(8)
                    for (i in 0 until total) {
                        if (!fgKeep[i] || visited[i]) continue
                        var top = 0
                        visited[i] = true
                        stack[top++] = i
                        val list = ArrayList<Int>(256)
                        while (top > 0) {
                            val cur = stack[--top]
                            list.add(cur)
                            val cx = cur % w
                            val cy = cur / w
                            if (cx > 0) {
                                val ni = cur - 1
                                if (fgKeep[ni] && !visited[ni]) { visited[ni] = true; stack[top++] = ni }
                            }
                            if (cx < w - 1) {
                                val ni = cur + 1
                                if (fgKeep[ni] && !visited[ni]) { visited[ni] = true; stack[top++] = ni }
                            }
                            if (cy > 0) {
                                val ni = cur - w
                                if (fgKeep[ni] && !visited[ni]) { visited[ni] = true; stack[top++] = ni }
                            }
                            if (cy < h - 1) {
                                val ni = cur + w
                                if (fgKeep[ni] && !visited[ni]) { visited[ni] = true; stack[top++] = ni }
                            }
                        }
                        if (list.size > bestSize) bestSize = list.size
                        components.add(list.toIntArray())
                    }
                    val keepFloor = max(minComp, (bestSize * 0.08f).toInt())
                    for (comp in components) {
                        if (comp.size < keepFloor) {
                            for (idx in comp) outPixels[idx] = Color.TRANSPARENT
                        }
                    }
                }

                val aiBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                    setHasAlpha(true)
                    setPixels(outPixels, 0, w, 0, 0, w, h)
                }
                return smoothAndFeatherEdges(aiBitmap, featherRadiusPx = 1, dehaloStrength = 0.55f).also {
                    if (it !== aiBitmap) aiBitmap.recycle()
                }
            }
        }

        // 1. Dominant-Corner & Perimeter Background Clustering (prevents border-touching hair/legs from poisoning BG)
        data class MutableCluster(var r: Float, var g: Float, var b: Float, var count: Int, var cornerHits: Int)
        val rawClusters = mutableListOf<MutableCluster>()
        var totalBorderSamples = 0

        fun addBorderSample(x: Int, y: Int, isCorner: Boolean) {
            val c = pixels[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]
            if (Color.alpha(c) < 25) return
            totalBorderSamples++
            val r = Color.red(c).toFloat()
            val g = Color.green(c).toFloat()
            val b = Color.blue(c).toFloat()
            for (cl in rawClusters) {
                val dSq = (r - cl.r) * (r - cl.r) + (g - cl.g) * (g - cl.g) + (b - cl.b) * (b - cl.b)
                if (dSq < 1150f) {
                    val n = cl.count + 1
                    cl.r = (cl.r * cl.count + r) / n
                    cl.g = (cl.g * cl.count + g) / n
                    cl.b = (cl.b * cl.count + b) / n
                    cl.count = n
                    if (isCorner) cl.cornerHits++
                    return
                }
            }
            if (rawClusters.size < 24) {
                rawClusters.add(MutableCluster(r, g, b, 1, if (isCorner) 1 else 0))
            }
        }

        val stepX = max(1, w / 30)
        val stepY = max(1, h / 30)
        val cornerMarginX = max(6, w / 16)
        val cornerMarginY = max(6, h / 16)
        for (band in 0..2) {
            for (x in 0 until w step stepX) {
                val inCorner = x < cornerMarginX || x >= w - cornerMarginX
                addBorderSample(x, band, inCorner)
                addBorderSample(x, h - 1 - band, inCorner)
            }
            for (y in 0 until h step stepY) {
                val inCorner = y < cornerMarginY || y >= h - cornerMarginY
                addBorderSample(band, y, inCorner)
                addBorderSample(w - 1 - band, y, inCorner)
            }
        }

        val clusters = mutableListOf<RgbCluster>()
        if (rawClusters.isNotEmpty()) {
            // Rank clusters by corner support + perimeter frequency so edge-touching subject limbs never become BG
            rawClusters.sortByDescending { it.cornerHits * 12 + it.count * 2 }
            val dom = rawClusters[0]
            clusters.add(RgbCluster(dom.r, dom.g, dom.b, dom.count))
            val domLuma = 0.299f * dom.r + 0.587f * dom.g + 0.114f * dom.b

            // Check center-subject dominant color so we do not adopt a center garment/skin color as BG
            var centerR = 0f; var centerG = 0f; var centerB = 0f; var centerCnt = 0
            for (y in (h * 0.34f).toInt() until (h * 0.66f).toInt() step max(2, h / 24)) {
                val row = y * w
                for (x in (w * 0.36f).toInt() until (w * 0.64f).toInt() step max(2, w / 24)) {
                    val pc = pixels[row + x]
                    if (Color.alpha(pc) > 40) {
                        centerR += Color.red(pc)
                        centerG += Color.green(pc)
                        centerB += Color.blue(pc)
                        centerCnt++
                    }
                }
            }
            val avgCenterR = if (centerCnt > 0) centerR / centerCnt else 128f
            val avgCenterG = if (centerCnt > 0) centerG / centerCnt else 128f
            val avgCenterB = if (centerCnt > 0) centerB / centerCnt else 128f

            val minSupport = max(3, (totalBorderSamples * 0.12f).toInt())
            for (i in 1 until rawClusters.size) {
                if (clusters.size >= 5) break
                val cl = rawClusters[i]
                val drDom = cl.r - dom.r
                val dgDom = cl.g - dom.g
                val dbDom = cl.b - dom.b
                val distDomSq = drDom * drDom + dgDom * dgDom + dbDom * dbDom
                val clLuma = 0.299f * cl.r + 0.587f * cl.g + 0.114f * cl.b
                val lumaDiff = abs(clLuma - domLuma)

                val drCen = cl.r - avgCenterR
                val dgCen = cl.g - avgCenterG
                val dbCen = cl.b - avgCenterB
                val distCenterSq = drCen * drCen + dgCen * dgCen + dbCen * dbCen

                // Accept secondary cluster ONLY if it's a wall/lighting gradient of dominant BG OR strong corner-backed BG distinct from center
                val isWallGradient = distDomSq < 6400f && lumaDiff < 62f && cl.count >= max(2, minSupport / 2)
                val isStrongCornerBg = cl.count >= minSupport && cl.cornerHits >= 2 && distCenterSq > 2600f
                if (isWallGradient || isStrongCornerBg) {
                    clusters.add(RgbCluster(cl.r, cl.g, cl.b, cl.count))
                }
            }
        } else {
            clusters.add(RgbCluster(255f, 255f, 255f, 1))
        }

        fun nearestBgDistSq(c: Int): Pair<Float, RgbCluster> {
            val r = Color.red(c).toFloat()
            val g = Color.green(c).toFloat()
            val b = Color.blue(c).toFloat()
            var bestSq = Float.MAX_VALUE
            var bestCl = clusters[0]
            for (cl in clusters) {
                val dr = r - cl.r
                val dg = g - cl.g
                val db = b - cl.b
                val dSq = dr * dr + dg * dg + db * db
                if (dSq < bestSq) {
                    bestSq = dSq
                    bestCl = cl
                }
            }
            return bestSq to bestCl
        }

        // 2. Sobel edge magnitude barrier map (luma + color difference)
        val luma = FloatArray(total)
        for (i in 0 until total) {
            val c = pixels[i]
            luma[i] = 0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
        }
        val edgeBarrier = FloatArray(total)
        for (y in 1 until h - 1) {
            val rPrev = (y - 1) * w
            val rCur = y * w
            val rNext = (y + 1) * w
            for (x in 1 until w - 1) {
                val gx = -luma[rPrev + x - 1] + luma[rPrev + x + 1] -
                    2f * luma[rCur + x - 1] + 2f * luma[rCur + x + 1] -
                    luma[rNext + x - 1] + luma[rNext + x + 1]
                val gy = -luma[rPrev + x - 1] - 2f * luma[rPrev + x] - luma[rPrev + x + 1] +
                    luma[rNext + x - 1] + 2f * luma[rNext + x] + luma[rNext + x + 1]
                edgeBarrier[rCur + x] = abs(gx) + abs(gy)
            }
        }

        val maxDist = max(24f, tolerance * 2.0f)
        val maxDistSq = maxDist * maxDist
        val strictDistSq = (maxDist * 0.72f) * (maxDist * 0.72f)
        val neighborStepSq = max(320f, (tolerance * 0.65f) * (tolerance * 0.65f))
        val visited = BooleanArray(total)
        val isBackground = BooleanArray(total)
        val stack = IntArray(total)
        var top = 0

        fun canFloodPixel(idx: Int, fromIdx: Int = -1): Boolean {
            val c = pixels[idx]
            if (Color.alpha(c) < 25) return true
            val (dSq, _) = nearestBgDistSq(c)
            if (dSq <= strictDistSq) return true
            if (dSq <= maxDistSq && edgeBarrier[idx] < 130f) {
                if (fromIdx < 0) return true
                val fc = pixels[fromIdx]
                val dr = Color.red(c) - Color.red(fc)
                val dg = Color.green(c) - Color.green(fc)
                val db = Color.blue(c) - Color.blue(fc)
                val stepSq = (dr * dr + dg * dg + db * db).toFloat()
                return stepSq <= neighborStepSq * 2.4f
            }
            return false
        }

        fun tryPushSeed(idx: Int) {
            if (!visited[idx] && canFloodPixel(idx)) {
                visited[idx] = true
                isBackground[idx] = true
                stack[top++] = idx
            }
        }

        for (x in 0 until w) {
            tryPushSeed(x)
            tryPushSeed((h - 1) * w + x)
        }
        for (y in 1 until h - 1) {
            tryPushSeed(y * w)
            tryPushSeed(y * w + (w - 1))
        }

        while (top > 0) {
            val idx = stack[--top]
            val x = idx % w
            val y = idx / w
            if (x > 0) {
                val ni = idx - 1
                if (!visited[ni] && canFloodPixel(ni, idx)) {
                    visited[ni] = true; isBackground[ni] = true; stack[top++] = ni
                }
            }
            if (x < w - 1) {
                val ni = idx + 1
                if (!visited[ni] && canFloodPixel(ni, idx)) {
                    visited[ni] = true; isBackground[ni] = true; stack[top++] = ni
                }
            }
            if (y > 0) {
                val ni = idx - w
                if (!visited[ni] && canFloodPixel(ni, idx)) {
                    visited[ni] = true; isBackground[ni] = true; stack[top++] = ni
                }
            }
            if (y < h - 1) {
                val ni = idx + w
                if (!visited[ni] && canFloodPixel(ni, idx)) {
                    visited[ni] = true; isBackground[ni] = true; stack[top++] = ni
                }
            }
        }

        // 3. Remove enclosed interior background pockets (armholes, collar loops, necklace handles)
        if (!preserveInnerDetails) {
            // Compute average central subject color to avoid punching through white garments on white BG
            var fgR = 0L; var fgG = 0L; var fgB = 0L; var fgCnt = 0
            val cy0 = (h * 0.28f).toInt(); val cy1 = (h * 0.72f).toInt()
            val cx0 = (w * 0.28f).toInt(); val cx1 = (w * 0.72f).toInt()
            for (y in cy0 until cy1 step 2) {
                val row = y * w
                for (x in cx0 until cx1 step 2) {
                    val idx = row + x
                    if (!isBackground[idx] && Color.alpha(pixels[idx]) > 40) {
                        val c = pixels[idx]
                        fgR += Color.red(c); fgG += Color.green(c); fgB += Color.blue(c); fgCnt++
                    }
                }
            }
            val avgFgR = if (fgCnt > 0) fgR.toFloat() / fgCnt else 120f
            val avgFgG = if (fgCnt > 0) fgG.toFloat() / fgCnt else 120f
            val avgFgB = if (fgCnt > 0) fgB.toFloat() / fgCnt else 120f

            val holeChecked = BooleanArray(total)
            val holeStrictSq = (maxDist * 0.68f) * (maxDist * 0.68f)
            val compIndices = IntArray(total)

            for (i in 0 until total) {
                if (isBackground[i] || holeChecked[i] || Color.alpha(pixels[i]) < 25) continue
                val (bgSq, _) = nearestBgDistSq(pixels[i])
                if (bgSq > holeStrictSq) continue

                var compSize = 0
                var stackTop = 0
                stack[stackTop++] = i
                holeChecked[i] = true
                var sumDrBg = 0.0
                var sumDrFg = 0.0

                while (stackTop > 0) {
                    val cur = stack[--stackTop]
                    compIndices[compSize++] = cur
                    val cc = pixels[cur]
                    val (curBgSq, _) = nearestBgDistSq(cc)
                    sumDrBg += curBgSq
                    val drf = Color.red(cc) - avgFgR
                    val dgf = Color.green(cc) - avgFgG
                    val dbf = Color.blue(cc) - avgFgB
                    sumDrFg += (drf * drf + dgf * dgf + dbf * dbf)

                    val cx = cur % w
                    val cy = cur / w
                    val nbs = intArrayOf(
                        if (cx > 0) cur - 1 else -1,
                        if (cx < w - 1) cur + 1 else -1,
                        if (cy > 0) cur - w else -1,
                        if (cy < h - 1) cur + w else -1
                    )
                    for (ni in nbs) {
                        if (ni >= 0 && !isBackground[ni] && !holeChecked[ni] && Color.alpha(pixels[ni]) >= 25) {
                            val (nBgSq, _) = nearestBgDistSq(pixels[ni])
                            if (nBgSq <= holeStrictSq) {
                                holeChecked[ni] = true
                                stack[stackTop++] = ni
                            }
                        }
                    }
                }

                // Only remove enclosed pocket if it is large enough (>=16 px) AND noticeably closer to BG than center garment
                if (compSize >= 16) {
                    val meanBgSq = sumDrBg / compSize
                    val meanFgSq = sumDrFg / compSize
                    if (meanBgSq < meanFgSq * 0.52 || meanBgSq < 260.0) {
                        for (k in 0 until compSize) {
                            isBackground[compIndices[k]] = true
                        }
                    }
                }
            }
        }

        // 4. Connected-component dominant object isolation (removes detached stray peripheral objects)
        if (removeExtraneousObjects) {
            val compLabel = IntArray(total) { -1 }
            val compSizes = mutableListOf<Int>()
            val compScores = mutableListOf<Float>()
            val midX = w * 0.5f
            val midY = h * 0.5f
            val maxDiag = hypotApprox(midX, midY)

            for (i in 0 until total) {
                if (isBackground[i] || compLabel[i] != -1 || Color.alpha(pixels[i]) < 25) continue
                val id = compSizes.size
                var stackTop = 0
                stack[stackTop++] = i
                compLabel[i] = id
                var count = 0
                var sumCx = 0L
                var sumCy = 0L

                while (stackTop > 0) {
                    val cur = stack[--stackTop]
                    count++
                    val cx = cur % w
                    val cy = cur / w
                    sumCx += cx
                    sumCy += cy

                    if (cx > 0) {
                        val ni = cur - 1
                        if (!isBackground[ni] && compLabel[ni] == -1 && Color.alpha(pixels[ni]) >= 25) {
                            compLabel[ni] = id; stack[stackTop++] = ni
                        }
                    }
                    if (cx < w - 1) {
                        val ni = cur + 1
                        if (!isBackground[ni] && compLabel[ni] == -1 && Color.alpha(pixels[ni]) >= 25) {
                            compLabel[ni] = id; stack[stackTop++] = ni
                        }
                    }
                    if (cy > 0) {
                        val ni = cur - w
                        if (!isBackground[ni] && compLabel[ni] == -1 && Color.alpha(pixels[ni]) >= 25) {
                            compLabel[ni] = id; stack[stackTop++] = ni
                        }
                    }
                    if (cy < h - 1) {
                        val ni = cur + w
                        if (!isBackground[ni] && compLabel[ni] == -1 && Color.alpha(pixels[ni]) >= 25) {
                            compLabel[ni] = id; stack[stackTop++] = ni
                        }
                    }
                }

                val centX = sumCx.toFloat() / count
                val centY = sumCy.toFloat() / count
                val distNorm = (hypotApprox(centX - midX, centY - midY) / maxDiag).coerceIn(0f, 1f)
                val score = count * (0.45f + 0.55f * (1f - distNorm))
                compSizes.add(count)
                compScores.add(score)
            }

            if (compSizes.size > 1) {
                var bestId = 0
                for (id in 1 until compScores.size) {
                    if (compScores[id] > compScores[bestId]) bestId = id
                }
                val bestArea = compSizes[bestId]
                val bestScore = compScores[bestId]
                val keep = BooleanArray(compSizes.size)
                for (id in compSizes.indices) {
                    // Keep primary subject plus large symmetric pairs (e.g. two earrings)
                    if (id == bestId || (compSizes[id] >= bestArea * 0.22f && compScores[id] >= bestScore * 0.18f)) {
                        keep[id] = true
                    }
                }
                for (i in 0 until total) {
                    val id = compLabel[i]
                    if (id >= 0 && !keep[id]) {
                        isBackground[i] = true
                    }
                }
            }
        }

        // 5. Multi-ring fringe color decontamination & vector matte alpha (eliminates white/gray JPEG halos!)
        val ringDist = IntArray(total) { 99 }
        for (i in 0 until total) {
            if (isBackground[i] || Color.alpha(pixels[i]) < 15) {
                ringDist[i] = 0
            }
        }
        // Pass 1: immediate boundary pixels touching background
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (ringDist[idx] == 0) continue
                val touchesBg = (x > 0 && ringDist[idx - 1] == 0) ||
                    (x < w - 1 && ringDist[idx + 1] == 0) ||
                    (y > 0 && ringDist[idx - w] == 0) ||
                    (y < h - 1 && ringDist[idx + w] == 0)
                if (touchesBg) ringDist[idx] = 1
            }
        }
        // Pass 2: 2nd-pixel JPEG compression halo ring
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (ringDist[idx] <= 1) continue
                val touchesRing1 = (x > 0 && ringDist[idx - 1] == 1) ||
                    (x < w - 1 && ringDist[idx + 1] == 1) ||
                    (y > 0 && ringDist[idx - w] == 1) ||
                    (y < h - 1 && ringDist[idx + w] == 1)
                if (touchesRing1) ringDist[idx] = 2
            }
        }

        val outPixels = IntArray(total)
        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                val c = pixels[idx]
                if (ringDist[idx] == 0) {
                    outPixels[idx] = Color.TRANSPARENT
                    continue
                }

                val origAlpha = Color.alpha(c)
                var r = Color.red(c)
                var g = Color.green(c)
                var b = Color.blue(c)
                var finalAlpha = origAlpha

                val distRing = ringDist[idx]
                if (distRing == 1 || distRing == 2) {
                    val (dSq, nearestBg) = nearestBgDistSq(c)
                    val d = sqrt(dSq)

                    // Sample pure interior cloth color from nearby non-fringe pixels (5x5 window)
                    var inR = 0f; var inG = 0f; var inB = 0f; var inCnt = 0
                    val y0 = max(0, y - 2); val y1 = min(h - 1, y + 2)
                    val x0 = max(0, x - 2); val x1 = min(w - 1, x + 2)
                    for (ny in y0..y1) {
                        val nrow = ny * w
                        for (nx in x0..x1) {
                            val nIdx = nrow + nx
                            if (ringDist[nIdx] > 2) {
                                val nc = pixels[nIdx]
                                inR += Color.red(nc)
                                inG += Color.green(nc)
                                inB += Color.blue(nc)
                                inCnt++
                            }
                        }
                    }

                    // Project current pixel color onto [nearestBg -> interiorFg] vector to solve true foreground coverage
                    if (inCnt > 0) {
                        val fgR = inR / inCnt
                        val fgG = inG / inCnt
                        val fgB = inB / inCnt
                        val vR = fgR - nearestBg.r
                        val vG = fgG - nearestBg.g
                        val vB = fgB - nearestBg.b
                        val vLenSq = vR * vR + vG * vG + vB * vB

                        if (vLenSq > 900f) {
                            val pR = r - nearestBg.r
                            val pG = g - nearestBg.g
                            val pB = b - nearestBg.b
                            val projT = ((pR * vR + pG * vG + pB * vB) / vLenSq).coerceIn(0f, 1.25f)

                            if (distRing == 1) {
                                val covAlpha = (projT * 0.92f).coerceIn(0.0f, 0.94f)
                                finalAlpha = (origAlpha * covAlpha).toInt().coerceIn(0, 255)
                                // Pull fringe color strongly toward true pure cloth color to strip white JPEG rim
                                val pull = (1f - projT.coerceIn(0.1f, 0.95f) * 0.65f).coerceIn(0.35f, 0.92f)
                                r = (r + (fgR - r) * pull).toInt().coerceIn(0, 255)
                                g = (g + (fgG - g) * pull).toInt().coerceIn(0, 255)
                                b = (b + (fgB - b) * pull).toInt().coerceIn(0, 255)
                            } else if (projT < 0.78f) {
                                // Ring-2 pixel contaminated by JPEG white compression halo -> decontaminate & soften slightly
                                val covAlpha = (0.45f + projT * 0.68f).coerceIn(0.35f, 1.0f)
                                finalAlpha = (origAlpha * covAlpha).toInt().coerceIn(0, 255)
                                val pull = ((0.85f - projT) * 0.85f).coerceIn(0f, 0.78f)
                                r = (r + (fgR - r) * pull).toInt().coerceIn(0, 255)
                                g = (g + (fgG - g) * pull).toInt().coerceIn(0, 255)
                                b = (b + (fgB - b) * pull).toInt().coerceIn(0, 255)
                            }
                        } else if (distRing == 1) {
                            val blendFactor = (d / (maxDist * 1.25f)).coerceIn(0.08f, 0.88f)
                            finalAlpha = (origAlpha * blendFactor).toInt().coerceIn(0, 255)
                        }
                    } else if (distRing == 1) {
                        val blendFactor = (d / (maxDist * 1.25f)).coerceIn(0.08f, 0.88f)
                        finalAlpha = (origAlpha * blendFactor).toInt().coerceIn(0, 255)
                    }
                }

                if (finalAlpha < 12) {
                    outPixels[idx] = Color.TRANSPARENT
                    continue
                }
                outPixels[idx] = Color.argb(finalAlpha, r, g, b)
                if (finalAlpha > 35) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }

        val work = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        work.setHasAlpha(true)
        work.setPixels(outPixels, 0, w, 0, 0, w, h)
        return work
    }

    fun trimTransparentBounds(bitmap: Bitmap): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 4 || h < 4) return bitmap
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if (Color.alpha(pixels[row + x]) > 25) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        return if (maxX > minX + 12 && maxY > minY + 12) {
            val pad = 6
            val cropX = max(0, minX - pad)
            val cropY = max(0, minY - pad)
            val cropW = min(w - cropX, (maxX - minX) + pad * 2)
            val cropH = min(h - cropY, (maxY - minY) + pad * 2)
            Bitmap.createBitmap(bitmap, cropX, cropY, cropW, cropH).apply { setHasAlpha(true) }
        } else {
            bitmap
        }
    }

    /**
     * Fast dirty-rect radial Brush (Restore from alignedRaw) or Eraser stroke in-place on a mutable ARGB_8888 bitmap.
     * Supports hardnessPct (0f..100f) for smooth feathered vs crisp cutout edges.
     */
    fun paintBrushSegmentInPlace(
        targetMutable: Bitmap,
        alignedRaw: Bitmap,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        radiusPx: Float,
        hardnessPct: Float,
        isRestore: Boolean
    ) {
        val w = targetMutable.width
        val h = targetMutable.height
        if (w != alignedRaw.width || h != alignedRaw.height || w <= 0 || h <= 0) return

        val r = radiusPx.coerceIn(0.6f, 220f)
        val rInt = max(1, r.toInt() + 1)
        val minX = (min(startX, endX) - rInt).toInt().coerceIn(0, w - 1)
        val maxX = (max(startX, endX) + rInt).toInt().coerceIn(0, w - 1)
        val minY = (min(startY, endY) - rInt).toInt().coerceIn(0, h - 1)
        val maxY = (max(startY, endY) + rInt).toInt().coerceIn(0, h - 1)
        val boxW = maxX - minX + 1
        val boxH = maxY - minY + 1
        if (boxW <= 0 || boxH <= 0) return

        val dstPixels = IntArray(boxW * boxH)
        val rawPixels = IntArray(boxW * boxH)
        targetMutable.getPixels(dstPixels, 0, boxW, minX, minY, boxW, boxH)
        alignedRaw.getPixels(rawPixels, 0, boxW, minX, minY, boxW, boxH)

        val segDx = endX - startX
        val segDy = endY - startY
        val segLenSq = segDx * segDx + segDy * segDy
        val hardNorm = (hardnessPct / 100f).coerceIn(0f, 0.99f)
        val effectiveR = max(0.75f, r)
        val rSq = effectiveR * effectiveR

        for (ly in 0 until boxH) {
            val py = (minY + ly).toFloat()
            val rowOffset = ly * boxW
            for (lx in 0 until boxW) {
                val px = (minX + lx).toFloat()
                val t = if (segLenSq > 0.001f) {
                    (((px - startX) * segDx + (py - startY) * segDy) / segLenSq).coerceIn(0f, 1f)
                } else 0f
                val cx = startX + t * segDx
                val cy = startY + t * segDy
                val dx = px - cx
                val dy = py - cy
                val dSq = dx * dx + dy * dy
                if (dSq > rSq) continue

                val distNorm = sqrt(dSq) / effectiveR
                val strength = if (r <= 1.5f) {
                    // Micro 1px-1.5px precision brush hits crisp center without fading to 0
                    (1f - distNorm * 0.35f).coerceIn(0.45f, 1f)
                } else if (distNorm <= hardNorm) {
                    1f
                } else {
                    val u = ((distNorm - hardNorm) / (1f - hardNorm)).coerceIn(0f, 1f)
                    // Smooth cubic feather falloff
                    val s = 1f - u
                    s * s * (3f - 2f * s)
                }
                if (strength <= 0.005f) continue

                val idx = rowOffset + lx
                val cur = dstPixels[idx]
                val curA = Color.alpha(cur)

                if (isRestore) {
                    val raw = rawPixels[idx]
                    val rawA = Color.alpha(raw)
                    val targetA = max(curA, (curA + (rawA - curA) * strength).toInt()).coerceIn(0, 255)
                    val blendRgb = if (curA < 10) 1f else strength
                    val rr = (Color.red(cur) + (Color.red(raw) - Color.red(cur)) * blendRgb).toInt().coerceIn(0, 255)
                    val rg = (Color.green(cur) + (Color.green(raw) - Color.green(cur)) * blendRgb).toInt().coerceIn(0, 255)
                    val rb = (Color.blue(cur) + (Color.blue(raw) - Color.blue(cur)) * blendRgb).toInt().coerceIn(0, 255)
                    dstPixels[idx] = Color.argb(targetA, rr, rg, rb)
                } else {
                    val nextA = (curA * (1f - strength)).toInt().coerceIn(0, 255)
                    dstPixels[idx] = if (nextA < 4) {
                        Color.TRANSPARENT
                    } else {
                        Color.argb(nextA, Color.red(cur), Color.green(cur), Color.blue(cur))
                    }
                }
            }
        }

        targetMutable.setPixels(dstPixels, 0, boxW, minX, minY, boxW, boxH)
    }

    fun invertCutoutBitmap(alignedRaw: Bitmap, currentCutout: Bitmap): Bitmap {
        val w = alignedRaw.width
        val h = alignedRaw.height
        if (w != currentCutout.width || h != currentCutout.height) return currentCutout
        val total = w * h
        val rawPx = IntArray(total)
        val curPx = IntArray(total)
        alignedRaw.getPixels(rawPx, 0, w, 0, 0, w, h)
        currentCutout.getPixels(curPx, 0, w, 0, 0, w, h)
        val outPx = IntArray(total)
        for (i in 0 until total) {
            val invAlpha = (255 - Color.alpha(curPx[i])).coerceIn(0, 255)
            val rc = rawPx[i]
            val finalA = min(Color.alpha(rc), invAlpha)
            outPx[i] = if (finalA < 8) Color.TRANSPARENT else Color.argb(finalA, Color.red(rc), Color.green(rc), Color.blue(rc))
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setHasAlpha(true)
            setPixels(outPx, 0, w, 0, 0, w, h)
        }
    }

    fun createEmptyCutoutBitmap(alignedRaw: Bitmap): Bitmap {
        return Bitmap.createBitmap(alignedRaw.width, alignedRaw.height, Bitmap.Config.ARGB_8888).apply {
            setHasAlpha(true)
        }
    }

    /**
     * Interactive 1-tap Magic Wand removal on an already-segmented bitmap.
     * Strips any connected region (stray object, inner gap, or leftover shadow) matching the tapped pixel.
     */
    fun removeConnectedRegionAt(
        bitmap: Bitmap,
        normX: Float,
        normY: Float,
        tolerance: Int = 36
    ): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 4 || h < 4) return bitmap

        val sx = (normX * w).toInt().coerceIn(0, w - 1)
        val sy = (normY * h).toInt().coerceIn(0, h - 1)
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val seedColor = pixels[sy * w + sx]
        if (Color.alpha(seedColor) < 15) return bitmap

        val sr = Color.red(seedColor)
        val sg = Color.green(seedColor)
        val sb = Color.blue(seedColor)
        val maxDistSq = max(30f, tolerance * 2.1f).let { it * it }

        val total = w * h
        val visited = BooleanArray(total)
        val stack = IntArray(total)
        var top = 0
        val startIdx = sy * w + sx
        visited[startIdx] = true
        stack[top++] = startIdx

        while (top > 0) {
            val cur = stack[--top]
            pixels[cur] = Color.TRANSPARENT

            val cx = cur % w
            val cy = cur / w
            val nbs = intArrayOf(
                if (cx > 0) cur - 1 else -1,
                if (cx < w - 1) cur + 1 else -1,
                if (cy > 0) cur - w else -1,
                if (cy < h - 1) cur + w else -1
            )
            for (ni in nbs) {
                if (ni >= 0 && !visited[ni]) {
                    visited[ni] = true
                    val nc = pixels[ni]
                    if (Color.alpha(nc) >= 15) {
                        val dr = Color.red(nc) - sr
                        val dg = Color.green(nc) - sg
                        val db = Color.blue(nc) - sb
                        if ((dr * dr + dg * dg + db * db).toFloat() <= maxDistSq) {
                            stack[top++] = ni
                        }
                    }
                }
            }
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setHasAlpha(true)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    /**
     * Interactive 1-tap Smart Auto-Select on canvas:
     * Uses perceptual color distance + local Sobel edge barrier so tapping any wall/skin/object region
     * cleanly removes (or isolates when keepOnlyRegion=true) that edge-bounded area.
     */
    fun autoSelectRegionAt(
        workingBitmap: Bitmap,
        alignedRaw: Bitmap,
        normX: Float,
        normY: Float,
        tolerance: Int = 35,
        keepOnlyRegion: Boolean = false,
        useLocalAi: Boolean = true
    ): Bitmap {
        val w = workingBitmap.width
        val h = workingBitmap.height
        if (w < 4 || h < 4 || w != alignedRaw.width || h != alignedRaw.height) return workingBitmap

        val total = w * h
        val workPx = IntArray(total)
        val rawPx = IntArray(total)
        workingBitmap.getPixels(workPx, 0, w, 0, 0, w, h)
        alignedRaw.getPixels(rawPx, 0, w, 0, 0, w, h)

        val sx = (normX * w).toInt().coerceIn(0, w - 1)
        val sy = (normY * h).toInt().coerceIn(0, h - 1)

        if (useLocalAi && LocalNeuralSegmenter.isReady()) {
            val magic = LocalNeuralSegmenter.segmentInteractiveAt(alignedRaw, normX, normY)
            if (magic != null && magic.size == total) {
                val tolNorm = ((tolerance - 6) / 74f).coerceIn(0f, 1f)
                val cutoff = (0.56f - tolNorm * 0.28f).coerceIn(0.24f, 0.62f)
                var hitCount = 0
                for (i in 0 until total) {
                    if (magic[i] >= cutoff) hitCount++
                }
                val cov = hitCount.toFloat() / max(1, total)
                val validAiRegion = if (keepOnlyRegion) cov in 0.006f..0.94f else cov in 0.004f..0.72f
                if (validAiRegion) {
                    val outPx = IntArray(total)
                    val softLow = (cutoff - 0.14f).coerceAtLeast(0.05f)
                    val span = max(0.05f, cutoff + 0.10f - softLow)
                    var changed = false
                    for (i in 0 until total) {
                        val c = magic[i]
                        val weight = when {
                            c <= softLow -> 0f
                            c >= cutoff + 0.10f -> 1f
                            else -> {
                                val u = ((c - softLow) / span).coerceIn(0f, 1f)
                                u * u * (3f - 2f * u)
                            }
                        }
                        if (keepOnlyRegion) {
                            if (weight > 0.04f) {
                                val rc = rawPx[i]
                                val a = (Color.alpha(rc) * weight).toInt().coerceIn(0, 255)
                                if (a >= 10) {
                                    outPx[i] = Color.argb(a, Color.red(rc), Color.green(rc), Color.blue(rc))
                                    changed = true
                                }
                            }
                        } else {
                            val wc = workPx[i]
                            val curA = Color.alpha(wc)
                            val nextA = (curA * (1f - weight)).toInt().coerceIn(0, 255)
                            if (nextA != curA) changed = true
                            outPx[i] = if (nextA < 10) {
                                Color.TRANSPARENT
                            } else {
                                Color.argb(nextA, Color.red(wc), Color.green(wc), Color.blue(wc))
                            }
                        }
                    }
                    if (changed) {
                        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                            setHasAlpha(true)
                            setPixels(outPx, 0, w, 0, 0, w, h)
                        }
                    }
                }
            }
        }

        val seedColor = rawPx[sy * w + sx]
        if (!keepOnlyRegion && Color.alpha(workPx[sy * w + sx]) < 15) return workingBitmap

        val sr = Color.red(seedColor).toFloat()
        val sg = Color.green(seedColor).toFloat()
        val sb = Color.blue(seedColor).toFloat()
        val maxDist = max(20f, tolerance * 1.85f)
        val maxDistSq = maxDist * maxDist
        val stepLimitSq = max(360f, (tolerance * 0.72f) * (tolerance * 0.72f))

        val visited = BooleanArray(total)
        val regionMask = BooleanArray(total)
        val stack = IntArray(total)
        var top = 0
        val startIdx = sy * w + sx
        visited[startIdx] = true
        regionMask[startIdx] = true
        stack[top++] = startIdx

        while (top > 0) {
            val cur = stack[--top]
            val cc = rawPx[cur]
            val cr = Color.red(cc)
            val cg = Color.green(cc)
            val cb = Color.blue(cc)
            val cx = cur % w
            val cy = cur / w

            val nbs = intArrayOf(
                if (cx > 0) cur - 1 else -1,
                if (cx < w - 1) cur + 1 else -1,
                if (cy > 0) cur - w else -1,
                if (cy < h - 1) cur + w else -1
            )
            for (ni in nbs) {
                if (ni >= 0 && !visited[ni]) {
                    visited[ni] = true
                    val nc = rawPx[ni]
                    if (Color.alpha(nc) >= 15) {
                        val nr = Color.red(nc)
                        val ng = Color.green(nc)
                        val nb = Color.blue(nc)
                        val drSeed = nr - sr
                        val dgSeed = ng - sg
                        val dbSeed = nb - sb
                        val distSeedSq = 0.30f * drSeed * drSeed + 0.59f * dgSeed * dgSeed + 0.11f * dbSeed * dbSeed

                        val drStep = nr - cr
                        val dgStep = ng - cg
                        val dbStep = nb - cb
                        val distStepSq = (drStep * drStep + dgStep * dgStep + dbStep * dbStep).toFloat()

                        if (distSeedSq <= maxDistSq * 0.65f && distStepSq <= stepLimitSq) {
                            regionMask[ni] = true
                            stack[top++] = ni
                        }
                    }
                }
            }
        }

        val outPx = IntArray(total)
        if (keepOnlyRegion) {
            for (i in 0 until total) {
                outPx[i] = if (regionMask[i]) rawPx[i] else Color.TRANSPARENT
            }
        } else {
            for (i in 0 until total) {
                outPx[i] = if (regionMask[i]) Color.TRANSPARENT else workPx[i]
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setHasAlpha(true)
            setPixels(outPx, 0, w, 0, 0, w, h)
        }
    }

    /**
     * Global Remove-by-Color or Restore-by-Color across the ENTIRE image (not limited to connected flood-fill).
     * Ideal for clearing lace/chain/mesh holes, repeated studio backdrop tones, or skin tones everywhere in 1 tap.
     */
    fun removeOrRestoreByColorGlobal(
        workingBitmap: Bitmap,
        alignedRaw: Bitmap,
        normX: Float,
        normY: Float,
        tolerance: Int = 30,
        softnessPct: Float = 30f,
        restoreMode: Boolean = false
    ): Bitmap {
        val w = workingBitmap.width
        val h = workingBitmap.height
        if (w < 4 || h < 4 || w != alignedRaw.width || h != alignedRaw.height) return workingBitmap

        val total = w * h
        val workPx = IntArray(total)
        val rawPx = IntArray(total)
        workingBitmap.getPixels(workPx, 0, w, 0, 0, w, h)
        alignedRaw.getPixels(rawPx, 0, w, 0, 0, w, h)

        val sx = (normX * w).toInt().coerceIn(0, w - 1)
        val sy = (normY * h).toInt().coerceIn(0, h - 1)
        val seedColor = if (restoreMode) rawPx[sy * w + sx] else workPx[sy * w + sx]
        if (!restoreMode && Color.alpha(seedColor) < 15) return workingBitmap

        val sr = Color.red(seedColor).toFloat()
        val sg = Color.green(seedColor).toFloat()
        val sb = Color.blue(seedColor).toFloat()

        // Weighted perceptual RGB distance threshold (soft feather band controls anti-aliased edge transition)
        val maxDist = max(8f, tolerance * 1.45f)
        val softFrac = (softnessPct / 100f).coerceIn(0f, 0.72f)
        val hardDist = maxDist * (1f - softFrac * 0.75f)
        val span = max(1f, maxDist - hardDist)

        var changed = false
        for (i in 0 until total) {
            val srcColor = if (restoreMode) rawPx[i] else workPx[i]
            val srcA = Color.alpha(srcColor)
            if (srcA < 10) continue

            val dr = Color.red(srcColor) - sr
            val dg = Color.green(srcColor) - sg
            val db = Color.blue(srcColor) - sb
            val dist = sqrt(0.30f * dr * dr + 0.59f * dg * dg + 0.11f * db * db)

            if (dist <= maxDist) {
                val matchStrength = if (dist <= hardDist) {
                    1f
                } else {
                    val u = ((dist - hardDist) / span).coerceIn(0f, 1f)
                    val s = 1f - u
                    s * s * (3f - 2f * s)
                }

                if (restoreMode) {
                    val cur = workPx[i]
                    val curA = Color.alpha(cur)
                    val targetA = max(curA, (curA + (srcA - curA) * matchStrength).toInt()).coerceIn(0, 255)
                    if (targetA > curA) {
                        val blendRgb = if (curA < 12) 1f else matchStrength
                        val rr = (Color.red(cur) + (Color.red(srcColor) - Color.red(cur)) * blendRgb).toInt().coerceIn(0, 255)
                        val rg = (Color.green(cur) + (Color.green(srcColor) - Color.green(cur)) * blendRgb).toInt().coerceIn(0, 255)
                        val rb = (Color.blue(cur) + (Color.blue(srcColor) - Color.blue(cur)) * blendRgb).toInt().coerceIn(0, 255)
                        workPx[i] = Color.argb(targetA, rr, rg, rb)
                        changed = true
                    }
                } else {
                    val nextA = (srcA * (1f - matchStrength)).toInt().coerceIn(0, 255)
                    if (nextA != srcA) {
                        workPx[i] = if (nextA < 8) {
                            Color.TRANSPARENT
                        } else {
                            Color.argb(nextA, Color.red(srcColor), Color.green(srcColor), Color.blue(srcColor))
                        }
                        changed = true
                    }
                }
            }
        }

        if (!changed) return workingBitmap
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setHasAlpha(true)
            setPixels(workPx, 0, w, 0, 0, w, h)
        }
    }

    /**
     * Smooths jagged cutout silhouettes (1-2px alpha feather) and decontaminates boundary pixels
     * toward nearby solid interior garment/jewelry colors to strip background halo fringes.
     */
    fun smoothAndFeatherEdges(
        source: Bitmap,
        featherRadiusPx: Int = 2,
        dehaloStrength: Float = 0.72f
    ): Bitmap {
        val w = source.width
        val h = source.height
        if (w < 6 || h < 6) return source
        val total = w * h
        val pixels = IntArray(total)
        source.getPixels(pixels, 0, w, 0, 0, w, h)

        val alphaArr = IntArray(total) { Color.alpha(pixels[it]) }
        val rRadius = featherRadiusPx.coerceIn(1, 3)

        // Identify boundary band (foreground pixels adjacent to background within rRadius, or semi-transparent pixels)
        val isBoundary = BooleanArray(total)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                val a = alphaArr[idx]
                if (a in 1..244) {
                    isBoundary[idx] = true
                } else if (a >= 245) {
                    var touchesEmpty = false
                    val y0 = max(0, y - rRadius)
                    val y1 = min(h - 1, y + rRadius)
                    val x0 = max(0, x - rRadius)
                    val x1 = min(w - 1, x + rRadius)
                    loop@ for (ny in y0..y1) {
                        val nrow = ny * w
                        for (nx in x0..x1) {
                            if (alphaArr[nrow + nx] < 24) {
                                touchesEmpty = true
                                break@loop
                            }
                        }
                    }
                    if (touchesEmpty) isBoundary[idx] = true
                }
            }
        }

        val outPixels = pixels.copyOf()
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (!isBoundary[idx]) continue

                var weightedAlpha = 0f
                var weightSum = 0f
                var solidR = 0f
                var solidG = 0f
                var solidB = 0f
                var solidCnt = 0

                val y0 = max(0, y - rRadius)
                val y1 = min(h - 1, y + rRadius)
                val x0 = max(0, x - rRadius)
                val x1 = min(w - 1, x + rRadius)

                for (ny in y0..y1) {
                    val nrow = ny * w
                    val dy = ny - y
                    for (nx in x0..x1) {
                        val dx = nx - x
                        val distSq = dx * dx + dy * dy
                        val weight = 1f / (1f + distSq * 0.85f)
                        val nIdx = nrow + nx
                        val na = alphaArr[nIdx]
                        weightedAlpha += na * weight
                        weightSum += weight
                        if (na >= 215 && !isBoundary[nIdx]) {
                            val nc = pixels[nIdx]
                            solidR += Color.red(nc)
                            solidG += Color.green(nc)
                            solidB += Color.blue(nc)
                            solidCnt++
                        }
                    }
                }

                // Fallback search in 5x5 window for interior pigment if immediate neighbors are also fringe
                if (solidCnt == 0) {
                    val fy0 = max(0, y - 3); val fy1 = min(h - 1, y + 3)
                    val fx0 = max(0, x - 3); val fx1 = min(w - 1, x + 3)
                    for (ny in fy0..fy1) {
                        val nrow = ny * w
                        for (nx in fx0..fx1) {
                            val nIdx = nrow + nx
                            if (alphaArr[nIdx] >= 200) {
                                val nc = pixels[nIdx]
                                solidR += Color.red(nc)
                                solidG += Color.green(nc)
                                solidB += Color.blue(nc)
                                solidCnt++
                            }
                        }
                    }
                }

                val smoothA = (weightedAlpha / max(0.001f, weightSum)).toInt().coerceIn(0, 255)
                // Gently taper edge alpha while preserving center core
                val origA = alphaArr[idx]
                val finalA = if (origA >= 220) {
                    ((origA * 0.45f) + (smoothA * 0.55f)).toInt().coerceIn(0, 255)
                } else {
                    smoothA
                }

                if (finalA < 10) {
                    outPixels[idx] = Color.TRANSPARENT
                } else {
                    val cur = pixels[idx]
                    var rr = Color.red(cur)
                    var rg = Color.green(cur)
                    var rb = Color.blue(cur)
                    if (solidCnt > 0 && finalA < 235) {
                        val pureR = solidR / solidCnt
                        val pureG = solidG / solidCnt
                        val pureB = solidB / solidCnt
                        val pull = (dehaloStrength * (1f - finalA / 255f * 0.55f)).coerceIn(0f, 0.88f)
                        rr = (rr + (pureR - rr) * pull).toInt().coerceIn(0, 255)
                        rg = (rg + (pureG - rg) * pull).toInt().coerceIn(0, 255)
                        rb = (rb + (pureB - rb) * pull).toInt().coerceIn(0, 255)
                    }
                    outPixels[idx] = Color.argb(finalA, rr, rg, rb)
                }
            }
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setHasAlpha(true)
        out.setPixels(outPixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun hypotApprox(dx: Float, dy: Float): Float = sqrt(dx * dx + dy * dy)
}
