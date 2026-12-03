package com.facemorph.studio.engine

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.components.containers.NormalizedKeypoint
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import com.google.mediapipe.tasks.vision.interactivesegmenter.InteractiveSegmenter
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * Offline On-Device Neural AI Segmentation Engine tuned for Android 7.0+ (API 24) & 4 GB RAM devices.
 *
 * Bundled TFLite models (memory-mapped directly from APK assets via CPU XNNPACK):
 * - magic_touch.tflite (6.0 MB): Tap-anywhere interactive object/garment isolation.
 * - selfie_multiclass_256x256.tflite (15.6 MB): 6-class semantic segmentation
 *   (0=Background, 1=Hair, 2=Body Skin, 3=Face Skin, 4=Clothes, 5=Accessories/Others).
 */
object LocalNeuralSegmenter {

    private const val MODEL_MAGIC_TOUCH = "magic_touch.tflite"
    private const val MODEL_SELFIE_MULTICLASS = "selfie_multiclass_256x256.tflite"

    // Capped inference dimensions keep peak memory well below ~65 MB on 4 GB RAM Android 7 phones
    private const val MAX_MAGIC_TOUCH_SIDE = 480
    private const val MAX_MULTICLASS_SIDE = 384

    data class AutoAiMask(
        val width: Int,
        val height: Int,
        val confidence: FloatArray,
        val sourceLabel: String
    )

    data class MulticlassMasks(
        val width: Int,
        val height: Int,
        val foregroundSubject: FloatArray,
        val clothesAndAccessories: FloatArray,
        val hair: FloatArray,
        val accessories: FloatArray,
        val foregroundCoverage: Float,
        val clothesCoverage: Float
    )

    data class FaceAiMasks(
        val width: Int,
        val height: Int,
        val hair: FloatArray,
        val accessories: FloatArray
    )

    private val lock = Any()

    @Volatile
    private var appContext: Context? = null

    private var interactiveSegmenter: InteractiveSegmenter? = null
    private var multiclassSegmenter: ImageSegmenter? = null
    private var interactiveLoadFailed = false
    private var multiclassLoadFailed = false

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
    }

    fun isReady(): Boolean = appContext != null

    fun releaseMemory() {
        synchronized(lock) {
            try {
                interactiveSegmenter?.close()
            } catch (_: Throwable) {
            } finally {
                interactiveSegmenter = null
            }
            try {
                multiclassSegmenter?.close()
            } catch (_: Throwable) {
            } finally {
                multiclassSegmenter = null
            }
        }
    }

    private fun getOrCreateInteractiveSegmenter(): InteractiveSegmenter? {
        val ctx = appContext ?: return null
        interactiveSegmenter?.let { return it }
        if (interactiveLoadFailed) return null
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_MAGIC_TOUCH)
                .setDelegate(Delegate.CPU)
                .build()
            val options = InteractiveSegmenter.InteractiveSegmenterOptions.builder()
                .setBaseOptions(baseOptions)
                .setOutputConfidenceMasks(true)
                .setOutputCategoryMask(false)
                .build()
            InteractiveSegmenter.createFromOptions(ctx, options).also {
                interactiveSegmenter = it
            }
        } catch (_: Throwable) {
            interactiveLoadFailed = true
            null
        }
    }

    private fun getOrCreateMulticlassSegmenter(): ImageSegmenter? {
        val ctx = appContext ?: return null
        multiclassSegmenter?.let { return it }
        if (multiclassLoadFailed) return null
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_SELFIE_MULTICLASS)
                .setDelegate(Delegate.CPU)
                .build()
            val options = ImageSegmenter.ImageSegmenterOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.IMAGE)
                .setOutputConfidenceMasks(true)
                .setOutputCategoryMask(false)
                .build()
            ImageSegmenter.createFromOptions(ctx, options).also {
                multiclassSegmenter = it
            }
        } catch (_: Throwable) {
            multiclassLoadFailed = true
            null
        }
    }

    private fun prepareInferBitmap(source: Bitmap, maxSide: Int): Pair<Bitmap, Boolean> {
        val w = source.width
        val h = source.height
        val scale = if (w > maxSide || h > maxSide) {
            min(maxSide.toFloat() / w, maxSide.toFloat() / h)
        } else 1f
        val nw = max(32, (w * scale).toInt())
        val nh = max(32, (h * scale).toInt())
        return if (nw != w || nh != h) {
            val scaled = Bitmap.createScaledBitmap(source, nw, nh, true)
            val argb = if (scaled.config != Bitmap.Config.ARGB_8888) {
                scaled.copy(Bitmap.Config.ARGB_8888, false).also {
                    if (scaled !== source) scaled.recycle()
                }
            } else scaled
            argb to (argb !== source)
        } else if (source.config != Bitmap.Config.ARGB_8888) {
            source.copy(Bitmap.Config.ARGB_8888, false) to true
        } else {
            source to false
        }
    }

    private fun extractFloatArrayFromMask(maskImage: com.google.mediapipe.framework.image.MPImage): Triple<Int, Int, FloatArray> {
        val mw = maskImage.width
        val mh = maskImage.height
        val total = mw * mh
        val buf = ByteBufferExtractor.extract(maskImage)
        buf.order(ByteOrder.nativeOrder())
        buf.rewind()
        val fbuf = buf.asFloatBuffer()
        val arr = FloatArray(total)
        val count = min(total, fbuf.remaining())
        for (i in 0 until count) {
            arr[i] = fbuf.get(i).coerceIn(0f, 1f)
        }
        return Triple(mw, mh, arr)
    }

    private fun resizeMaskBilinear(
        src: FloatArray,
        sw: Int,
        sh: Int,
        tw: Int,
        th: Int
    ): FloatArray {
        if (sw == tw && sh == th) return src
        val out = FloatArray(tw * th)
        val scaleX = (sw - 1).toFloat() / max(1, tw - 1)
        val scaleY = (sh - 1).toFloat() / max(1, th - 1)
        for (y in 0 until th) {
            val sy = y * scaleY
            val y0 = sy.toInt().coerceIn(0, sh - 1)
            val y1 = min(sh - 1, y0 + 1)
            val fy = sy - y0
            val row0 = y0 * sw
            val row1 = y1 * sw
            val outRow = y * tw
            for (x in 0 until tw) {
                val sx = x * scaleX
                val x0 = sx.toInt().coerceIn(0, sw - 1)
                val x1 = min(sw - 1, x0 + 1)
                val fx = sx - x0
                val v00 = src[row0 + x0]
                val v10 = src[row0 + x1]
                val v01 = src[row1 + x0]
                val v11 = src[row1 + x1]
                val top = v00 + (v10 - v00) * fx
                val bot = v01 + (v11 - v01) * fx
                out[outRow + x] = (top + (bot - top) * fy).coerceIn(0f, 1f)
            }
        }
        return out
    }

    /**
     * Interactive tap-to-segment using MagicTouch on CPU (returns probability 0f..1f aligned to [source]).
     */
    fun segmentInteractiveAt(
        source: Bitmap,
        normX: Float,
        normY: Float
    ): FloatArray? = synchronized(lock) {
        val segmenter = getOrCreateInteractiveSegmenter() ?: return null
        val (inferBmp, shouldRecycle) = prepareInferBitmap(source, MAX_MAGIC_TOUCH_SIDE)
        val mpImg = try {
            BitmapImageBuilder(inferBmp).build()
        } catch (_: Throwable) {
            if (shouldRecycle) inferBmp.recycle()
            return null
        }

        try {
            val roi = InteractiveSegmenter.RegionOfInterest.create(
                NormalizedKeypoint.create(normX.coerceIn(0.01f, 0.99f), normY.coerceIn(0.01f, 0.99f))
            )
            val result = segmenter.segment(mpImg, roi)
            val masksOpt = result.confidenceMasks()
            if (!masksOpt.isPresent) return null
            val masks = masksOpt.get()
            if (masks.isEmpty()) return null

            // MagicTouch confidenceMasks typically has [background, foreground] or single [foreground]
            val fgImg = if (masks.size >= 2) masks[1] else masks[0]
            val (mw, mh, rawFg) = extractFloatArrayFromMask(fgImg)
            for (m in masks) {
                try { m.close() } catch (_: Throwable) {}
            }
            if (mw <= 1 || mh <= 1) return null

            return resizeMaskBilinear(rawFg, mw, mh, source.width, source.height)
        } catch (_: Throwable) {
            return null
        } finally {
            try { mpImg.close() } catch (_: Throwable) {}
            if (shouldRecycle) inferBmp.recycle()
        }
    }

    /**
     * 6-class neural semantic segmentation:
     * 0=Background, 1=Hair, 2=Body Skin, 3=Face Skin, 4=Clothes, 5=Accessories/Others.
     */
    fun segmentMulticlass(source: Bitmap): MulticlassMasks? = synchronized(lock) {
        val segmenter = getOrCreateMulticlassSegmenter() ?: return null
        val (inferBmp, shouldRecycle) = prepareInferBitmap(source, MAX_MULTICLASS_SIDE)
        val mpImg = try {
            BitmapImageBuilder(inferBmp).build()
        } catch (_: Throwable) {
            if (shouldRecycle) inferBmp.recycle()
            return null
        }

        try {
            val result = segmenter.segment(mpImg)
            val masksOpt = result.confidenceMasks()
            if (!masksOpt.isPresent) return null
            val masks = masksOpt.get()
            if (masks.size < 5) {
                for (m in masks) {
                    try { m.close() } catch (_: Throwable) {}
                }
                return null
            }

            val (mw, mh, bgArr) = extractFloatArrayFromMask(masks[0])
            val (_, _, hairArr) = extractFloatArrayFromMask(masks[1])
            val (_, _, clothesArr) = extractFloatArrayFromMask(masks[4])
            val accArr = if (masks.size > 5) extractFloatArrayFromMask(masks[5]).third else FloatArray(mw * mh)
            for (m in masks) {
                try { m.close() } catch (_: Throwable) {}
            }

            val total = mw * mh
            val fgArr = FloatArray(total)
            val outfitArr = FloatArray(total)
            var fgCount = 0
            var clothCount = 0
            for (i in 0 until total) {
                val fg = (1f - bgArr[i]).coerceIn(0f, 1f)
                val outfit = (clothesArr[i] + accArr[i]).coerceIn(0f, 1f)
                fgArr[i] = fg
                outfitArr[i] = outfit
                if (fg > 0.48f) fgCount++
                if (outfit > 0.42f) clothCount++
            }

            return MulticlassMasks(
                width = mw,
                height = mh,
                foregroundSubject = fgArr,
                clothesAndAccessories = outfitArr,
                hair = hairArr,
                accessories = accArr,
                foregroundCoverage = fgCount.toFloat() / max(1, total),
                clothesCoverage = clothCount.toFloat() / max(1, total)
            )
        } catch (_: Throwable) {
            return null
        } finally {
            try { mpImg.close() } catch (_: Throwable) {}
            if (shouldRecycle) inferBmp.recycle()
        }
    }

    /**
     * Lightweight Face Studio helper for Hair & Accessory protection masks.
     */
    fun segmentFaceProtection(source: Bitmap): FaceAiMasks? {
        val multi = segmentMulticlass(source) ?: return null
        return FaceAiMasks(
            width = multi.width,
            height = multi.height,
            hair = multi.hair,
            accessories = multi.accessories
        )
    }

    private var lastAutoCacheKey: Long = 0L
    private var lastAutoCacheMask: AutoAiMask? = null

    /**
     * Automatic foreground neural mask for Cutout Studio:
     * 1. Runs Selfie Multiclass AI — if a person or outfit is detected cleanly, uses subject or outfit-only mask.
     * 2. Otherwise (flat-lay garment, jewelry, prop on table/bed), runs MagicTouch seeded near center.
     */
    fun segmentAutoForeground(
        source: Bitmap,
        clothesOnly: Boolean = false
    ): AutoAiMask? {
        val w = source.width
        val h = source.height
        val cacheKey = (System.identityHashCode(source).toLong() shl 32) xor
            (w.toLong() shl 16) xor h.toLong() xor (if (clothesOnly) 0x9E37L else 0L)
        synchronized(lock) {
            if (lastAutoCacheKey == cacheKey && lastAutoCacheMask != null) {
                return lastAutoCacheMask
            }
        }

        val multi = segmentMulticlass(source)
        if (multi != null) {
            if (clothesOnly && multi.clothesCoverage in 0.025f..0.90f) {
                val res = AutoAiMask(
                    width = w,
                    height = h,
                    confidence = resizeMaskBilinear(multi.clothesAndAccessories, multi.width, multi.height, w, h),
                    sourceLabel = "AI Outfit"
                )
                synchronized(lock) {
                    lastAutoCacheKey = cacheKey
                    lastAutoCacheMask = res
                }
                return res
            }
            if (!clothesOnly && multi.foregroundCoverage in 0.04f..0.92f) {
                val res = AutoAiMask(
                    width = w,
                    height = h,
                    confidence = resizeMaskBilinear(multi.foregroundSubject, multi.width, multi.height, w, h),
                    sourceLabel = "AI Subject"
                )
                synchronized(lock) {
                    lastAutoCacheKey = cacheKey
                    lastAutoCacheMask = res
                }
                return res
            }
        }

        // Flat-lay garment / object photo (no full person detected): probe with MagicTouch near visual center
        val sampleCoords = arrayOf(0.50f to 0.50f, 0.50f to 0.42f, 0.50f to 0.58f)
        for ((nx, ny) in sampleCoords) {
            val magic = segmentInteractiveAt(source, nx, ny) ?: continue
            var active = 0
            for (v in magic) {
                if (v > 0.48f) active++
            }
            val cov = active.toFloat() / max(1, magic.size)
            if (cov in 0.04f..0.86f) {
                val res = AutoAiMask(
                    width = w,
                    height = h,
                    confidence = magic,
                    sourceLabel = "AI Object"
                )
                synchronized(lock) {
                    lastAutoCacheKey = cacheKey
                    lastAutoCacheMask = res
                }
                return res
            }
        }
        return null
    }
}
