package com.example.snaphq

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.BitmapRegionDecoder
import android.media.ExifInterface
import android.media.MediaScannerConnection
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.min
import kotlin.math.roundToInt


/**
 * Pure, JVM-testable ISO 21496-1 GainMap parameter handling. The shader consumes
 * inverse gamma and logarithmic ratios produced here; gain samples stay linear
 * scalar data and must never pass through an sRGB transfer function.
 */
internal object PhotoHdrMath {
    data class GainMapParams(
        val inverseGamma: FloatArray,
        val logRatioMin: FloatArray,
        val logRatioMax: FloatArray,
        val epsilonSdr: FloatArray,
        val epsilonHdr: FloatArray,
        val virtualSdrHeadroom: Float
    )

    fun sanitizeGainMap(
        gamma: FloatArray, ratioMin: FloatArray, ratioMax: FloatArray,
        epsilonSdr: FloatArray, epsilonHdr: FloatArray,
        hdrHeadroom: Float, sdrHeadroom: Float
    ): GainMapParams {
        require(gamma.size == 3 && ratioMin.size == 3 && ratioMax.size == 3)
        require(epsilonSdr.size == 3 && epsilonHdr.size == 3)
        val inv = FloatArray(3)
        val lo = FloatArray(3)
        val hi = FloatArray(3)
        val es = FloatArray(3)
        val eh = FloatArray(3)
        for (i in 0..2) {
            val g = gamma[i].takeIf { it.isFinite() }?.coerceIn(0.1f, 4f) ?: 1f
            val rawMin = ratioMin[i].takeIf { it.isFinite() }?.coerceIn(1f / 64f, 64f) ?: 1f
            val rawMax = ratioMax[i].takeIf { it.isFinite() }?.coerceIn(1f / 64f, 64f) ?: rawMin
            // Normalize malformed/reversed metadata by ordering the bounded endpoints.
            val rMin = minOf(rawMin, rawMax)
            val rMax = maxOf(rawMin, rawMax)
            inv[i] = 1f / g
            lo[i] = kotlin.math.ln(rMin)
            hi[i] = kotlin.math.ln(rMax)
            es[i] = epsilonSdr[i].takeIf { it.isFinite() }?.coerceIn(0f, 0.1f) ?: 0f
            eh[i] = epsilonHdr[i].takeIf { it.isFinite() }?.coerceIn(0f, 0.1f) ?: 0f
        }
        val denominator = hdrHeadroom - sdrHeadroom
        val w = if (!denominator.isFinite() || denominator < 1e-4f) 0f
            else (2f - sdrHeadroom) / denominator
        return GainMapParams(inv, lo, hi, es, eh, w.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f)
    }

    fun shouldUseGainMap(hasGainMap: Boolean, sdkInt: Int): Boolean = hasGainMap && sdkInt >= 34

    data class DetailParams(val uAF: Float, val uAC: Float, val uToeA: Float, val uSigma0: Float)

    fun detailParams(iso: Int, pixelCount: Long): DetailParams = DetailParams(
        uAF = 0.22f.coerceIn(0f, 0.55f),
        uAC = if (pixelCount > 26_000_000L) 0f else 0.30f.coerceIn(0f, 0.80f),
        uToeA = 0.006f.coerceIn(0f, 0.012f),
        uSigma0 = (0.0025f + 3.0e-6f * iso.coerceAtLeast(0)).coerceIn(0.003f, 0.016f)
    )

    /** Expands ALPHA_8 scalar pixels to opaque grayscale RGBA bytes, honoring row stride. */
    fun expandAlpha8ToRgba(alpha: ByteArray, width: Int, height: Int, rowStride: Int): ByteArray {
        require(width > 0 && height > 0 && rowStride >= width && alpha.size >= rowStride * height)
        val out = ByteArray(width * height * 4)
        var p = 0
        for (y in 0 until height) for (x in 0 until width) {
            val v = alpha[y * rowStride + x]
            out[p++] = v; out[p++] = v; out[p++] = v; out[p++] = 0xff.toByte()
        }
        return out
    }
}

object PhotoOptimizer {


    private const val TILE_THRESHOLD_PIXELS = 26_000_000L
    private const val TILE_APRON = 48

    fun optimize(
        context: Context,
        sourceUri: Uri,
        preset: ColorPreset,
        onProgress: (Int) -> Unit = {},
        photoParityV2: Boolean = false
    ): Uri {
        onProgress(3)
        val iso = readIso(context, sourceUri)
        val bounds = readBounds(context, sourceUri)
        require(bounds.first > 0 && bounds.second > 0) { "تعذر قراءة أبعاد الصورة" }
        val scene = computeSceneStats(context, sourceUri, bounds.first, bounds.second, iso)
        onProgress(12)

        val orientation = readExifOrientation(context, sourceUri)
        val outBitmap = if (
            bounds.first.toLong() * bounds.second.toLong() > TILE_THRESHOLD_PIXELS
        ) {
            processTiledSource(context, sourceUri, bounds.first, bounds.second, orientation, iso, scene, preset, onProgress, photoParityV2)
        } else {
            val decoded = decodeSource(context, sourceUri)
            try {
                val dstW = decoded.bitmap.width and -2
                val dstH = decoded.bitmap.height and -2
                require(dstW >= 2 && dstH >= 2) { "أبعاد الصورة غير صالحة" }
                PhotoGlSession(
                    srcBitmap = decoded.bitmap,
                    isP3 = decoded.isP3,
                    dstW = dstW,
                    dstH = dstH,
                    iso = iso,
                    scene = scene,
                    preset = preset,
                    onProgress = onProgress,
                    gainMap = decoded.gainMap,
                    photoParityV2 = photoParityV2
                ).execute()
            } finally {
                if (!decoded.bitmap.isRecycled) decoded.bitmap.recycle()
            }
        }

        val savedUri = try {
            saveBitmapJpegToGallery(context, outBitmap)
        } finally {
            if (!outBitmap.isRecycled) outBitmap.recycle()
        }
        onProgress(100)
        return savedUri
    }

    data class SceneStats(
        val lAvg: Float = 0.45f,
        val l05: Float = 0.04f,
        val l95: Float = 0.92f,
        val iso: Int = 100
    )

    private fun readBounds(context: Context, uri: Uri): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        return options.outWidth to options.outHeight
    }

    private fun readExifOrientation(context: Context, uri: Uri): Int = try {
        context.contentResolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
    } catch (_: Exception) { ExifInterface.ORIENTATION_NORMAL }

    /**
     * Normalize all decoder outputs before they can reach the upload path.
     */
    private fun ensureArgb8888(bmp: Bitmap): Bitmap {
        if (bmp.config == Bitmap.Config.ARGB_8888) return bmp

        // Read/retain the HDR metadata before copying or recycling the source bitmap.
        val gainMap = if (Build.VERSION.SDK_INT >= 34) {
            try { bmp.gainmap } catch (t: Throwable) {
                android.util.Log.w("SnapHD", "Unable to read source GainMap before ARGB_8888 conversion", t)
                null
            }
        } else null

        val safe = bmp.copy(Bitmap.Config.ARGB_8888, false)
            ?: throw IllegalStateException("تعذر تحويل الصورة إلى ARGB_8888")

        if (gainMap != null && Build.VERSION.SDK_INT >= 34) {
            try {
                safe.gainmap = gainMap
            } catch (t: Throwable) {
                android.util.Log.w("SnapHD", "GainMap could not be attached to the ARGB_8888 copy; SDR processing will continue", t)
            }
        }
        if (!bmp.isRecycled) bmp.recycle()
        return safe
    }

    private fun computeSceneStats(
        context: Context, uri: Uri, width: Int, height: Int, iso: Int
    ): SceneStats {
        val needed = kotlin.math.ceil(maxOf(width, height) / 256.0).toInt().coerceAtLeast(1)
        val sample = if (needed <= 1) 1 else Integer.highestOneBit(needed - 1) shl 1
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decodedProxy = try {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        } catch (_: Exception) { null } ?: return SceneStats(iso = iso)
        val proxy = ensureArgb8888(decodedProxy)
        try {
            val values = FloatArray(proxy.width * proxy.height)
            var sum = 0.0
            var n = 0
            for (y in 0 until proxy.height) for (x in 0 until proxy.width) {
                val c = proxy.getPixel(x, y)
                val r = android.graphics.Color.red(c) / 255f
                val g = android.graphics.Color.green(c) / 255f
                val b = android.graphics.Color.blue(c) / 255f
                fun eotf(v: Float) = if (v <= 0.04045f) v / 12.92f else Math.pow(((v + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
                val l = 0.2126f * eotf(r) + 0.7152f * eotf(g) + 0.0722f * eotf(b)
                values[n++] = l
                sum += l
            }
            java.util.Arrays.sort(values)
            fun percentile(p: Float) = values[((values.size - 1) * p).toInt().coerceIn(0, values.size - 1)]
            return SceneStats((sum / n.coerceAtLeast(1)).toFloat(), percentile(0.05f), percentile(0.95f), iso)
        } finally {
            proxy.recycle()
        }
    }

    private fun processTiledSource(
        context: Context, uri: Uri, width: Int, height: Int, orientation: Int, iso: Int,
        scene: SceneStats, preset: ColorPreset, onProgress: (Int) -> Unit,
        photoParityV2: Boolean = false
    ): Bitmap {
        val rawWidth = width and -2
        val rawHeight = height and -2
        require(rawWidth >= 2 && rawHeight >= 2) { "أبعاد الصورة غير صالحة" }
        // Keep the four 50MP tiles in raw sensor coordinates. EXIF is applied
        // exactly once, after every tile core has been assembled.
        val output = Bitmap.createBitmap(rawWidth, rawHeight, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(output)
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("تعذر فتح الصورة للمعالجة المجزأة")
        val decoder = try { BitmapRegionDecoder.newInstance(stream, false) } finally { stream.close() }
            ?: throw IllegalStateException("صيغة الصورة لا تدعم فك المناطق")
        try {
            val midX = (rawWidth / 2) and -2
            val midY = (rawHeight / 2) and -2
            val cores = listOf(
                android.graphics.Rect(0, 0, midX, midY),
                android.graphics.Rect(midX, 0, rawWidth, midY),
                android.graphics.Rect(0, midY, midX, rawHeight),
                android.graphics.Rect(midX, midY, rawWidth, rawHeight)
            )
            cores.forEachIndexed { index, core ->
                val left = (core.left - TILE_APRON).coerceAtLeast(0)
                val top = (core.top - TILE_APRON).coerceAtLeast(0)
                val right = (core.right + TILE_APRON).coerceAtMost(width)
                val bottom = (core.bottom + TILE_APRON).coerceAtMost(height)
                val region = android.graphics.Rect(left, top, right, bottom)
                val decodedTile = decoder.decodeRegion(region, BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }) ?: throw IllegalStateException("تعذر فك جزء من الصورة")
                val tile = ensureArgb8888(decodedTile)
                var processed: Bitmap? = null
                try {
                    val tileP3 = Build.VERSION.SDK_INT >= 26 && tile.colorSpace?.isWideGamut == true
                    processed = PhotoGlSession(
                        srcBitmap = tile,
                        isP3 = tileP3,
                        dstW = tile.width,
                        dstH = tile.height,
                        iso = iso,
                        scene = scene,
                        preset = preset,
                        onProgress = { onProgress(18 + index * 17 + it.coerceIn(0, 10)) },
                        forceNoClarity = true,
                        photoParityV2 = photoParityV2
                    ).execute()
                    val save = canvas.save()
                    canvas.clipRect(core)
                    canvas.drawBitmap(processed, left.toFloat(), top.toFloat(), null)
                    canvas.restoreToCount(save)
                } finally {
                    if (processed != null && !processed.isRecycled) processed.recycle()
                    if (!tile.isRecycled) tile.recycle()
                }
            }
        } catch (t: Throwable) {
            if (!output.isRecycled) output.recycle()
            throw t
        } finally {
            decoder.recycle()
        }

        val oriented = try {
            applyExifOrientation(output, orientation)
        } catch (t: Throwable) {
            if (!output.isRecycled) output.recycle()
            throw t
        }
        if (oriented !== output && !output.isRecycled) output.recycle()
        return oriented
    }

    private fun safelyHasGainMap(bitmap: Bitmap): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        return try {
            bitmap.gainmap != null
        } catch (t: Throwable) {
            android.util.Log.w("SnapHD", "GainMap unavailable; using SDR soft-shoulder fallback", t)
            false
        }
    }

    internal data class GainMapInput(
        val contents: Bitmap,
        val inverseGamma: FloatArray,
        val logRatioMin: FloatArray,
        val logRatioMax: FloatArray,
        val epsilonSdr: FloatArray,
        val epsilonHdr: FloatArray,
        val virtualSdrHeadroom: Float
    )

    private fun extractGainMap(bitmap: Bitmap): GainMapInput? {
        if (Build.VERSION.SDK_INT < 34) return null
        return try {
            val gainmap = bitmap.gainmap ?: return null
            val contents = gainmap.gainmapContents ?: return null
            val params = PhotoHdrMath.sanitizeGainMap(
                gamma = gainmap.gamma, ratioMin = gainmap.ratioMin, ratioMax = gainmap.ratioMax,
                epsilonSdr = gainmap.epsilonSdr, epsilonHdr = gainmap.epsilonHdr,
                hdrHeadroom = gainmap.displayRatioForFullHdr,
                sdrHeadroom = gainmap.minDisplayRatioForHdrTransition
            )
            GainMapInput(contents, params.inverseGamma, params.logRatioMin, params.logRatioMax,
                params.epsilonSdr, params.epsilonHdr, params.virtualSdrHeadroom)
        } catch (t: Throwable) {
            android.util.Log.w("SnapHD", "GainMap unavailable; using SDR soft shoulder", t)
            null
        }
    }

    private data class DecodedPhoto(
        val bitmap: Bitmap,
        val isP3: Boolean,
        val gainMap: GainMapInput? = null
    )

    private fun readIso(context: Context, uri: Uri): Int {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                val rawIso = exif.getAttribute("PhotographicSensitivity")
                    ?: exif.getAttribute("ISOSpeedRatings")
                rawIso?.trim()?.split(',', ' ')?.firstOrNull()?.toIntOrNull()?.coerceAtLeast(50) ?: 100
            } ?: 100
        } catch (_: Exception) {
            100
        }
    }

    private fun decodeSource(context: Context, uri: Uri): DecodedPhoto {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val p3Space = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
            val srgbSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            var isP3 = false
            val src = ImageDecoder.createSource(context.contentResolver, uri)
            // ImageDecoder applies EXIF orientation automatically; do not rotate this bitmap again.
            val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setMemorySizePolicy(ImageDecoder.MEMORY_POLICY_LOW_RAM)
                decoder.isMutableRequired = false
                val cs = info.colorSpace
                if (cs == p3Space) {
                    isP3 = true
                } else {
                    decoder.setTargetColorSpace(srgbSpace)
                    isP3 = false
                }
            }
            val gainMap = extractGainMap(bmp)
            Log.i("SnapHD-photo", "isP3=$isP3 hasGainMap=${gainMap != null} w=${bmp.width} h=${bmp.height}")
            val finalBmp = ensureArgb8888(bmp)
            return DecodedPhoto(finalBmp, isP3, gainMap)
        } else {
            val orientation = try {
                context.contentResolver.openInputStream(uri)?.use { s ->
                    ExifInterface(s).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                } ?: ExifInterface.ORIENTATION_NORMAL
            } catch (_: Exception) {
                ExifInterface.ORIENTATION_NORMAL
            }
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = context.contentResolver.openInputStream(uri)?.use { s ->
                BitmapFactory.decodeStream(s, null, opts)
            } ?: throw IllegalStateException("تعذر قراءة الصورة")
            val rotated = applyExifOrientation(raw, orientation)
            if (rotated !== raw) raw.recycle()
            return DecodedPhoto(ensureArgb8888(rotated), false)
        }
    }

    private fun applyExifOrientation(src: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.preScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.postRotate(90f)
                m.preScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.postRotate(270f)
                m.preScale(-1f, 1f)
            }
            else -> return src
        }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, false)
    }

    private fun evenDim(v: Int): Int = (v and -2).coerceAtLeast(2)

    private fun saveBitmapJpegToGallery(context: Context, bitmap: Bitmap): Uri {
        val now = System.currentTimeMillis()
        val displayName = "SnapHD_Photo_$now.jpg"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/SnapHD")
                put(MediaStore.Images.Media.DATE_TAKEN, now)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("فشل إنشاء سجل الصورة")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, out)) { "فشل ترميز JPEG" }
                } ?: throw IllegalStateException("فشل فتح ملف الصورة")
                resolver.update(uri, ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }, null, null)
                return uri
            } catch (e: Exception) {
                try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val picsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            val outDir = File(picsDir, "SnapHD").apply { if (!exists()) mkdirs() }
            val outFile = File(outDir, displayName)
            FileOutputStream(outFile).use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, it)) { "فشل ترميز JPEG" }
            }
            MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf("image/jpeg"), null)
            return Uri.fromFile(outFile)
        }
    }

    private fun saveJpegToGallery(context: Context, bytes: ByteArray): Uri {
        val now = System.currentTimeMillis()
        val displayName = "SnapHD_Photo_$now.jpg"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/SnapHD")
                put(MediaStore.Images.Media.DATE_TAKEN, now)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("فشل إنشاء سجل الصورة")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                } ?: throw IllegalStateException("فشل حفظ الصورة")
                val done = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
                return uri
            } catch (e: Exception) {
                try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val picsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            val outDir = File(picsDir, "SnapHD").apply { if (!exists()) mkdirs() }
            val outFile = File(outDir, displayName)
            FileOutputStream(outFile).use { it.write(bytes) }
            MediaScannerConnection.scanFile(
                context,
                arrayOf(outFile.absolutePath),
                arrayOf("image/jpeg"),
                null
            )
            return Uri.fromFile(outFile)
        }
    }
}

private class PhotoGlSession(
    private val srcBitmap: Bitmap,
    private val isP3: Boolean,
    private val dstW: Int,
    private val dstH: Int,
    private val iso: Int,
    private val scene: PhotoOptimizer.SceneStats,
    private val preset: ColorPreset,
    private val onProgress: (Int) -> Unit,
    private val gainMap: PhotoOptimizer.GainMapInput? = null,
    private val forceNoClarity: Boolean = false,
    private val photoParityV2: Boolean = false
) {

    private companion object {
        const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
    }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var lanczosProg = 0
    private var colorConvProg = 0
    private var wienerProg = 0
    private var gaussProg = 0
    private var finalGradeProg = 0
    private var detailProg = 0

    private val textures = IntArray(9)
    private val fbos = IntArray(9)
    private var allocatedCount = 0
    private var maxTextureSize = 0
    private var maxViewportWidth = 0
    private var maxViewportHeight = 0

    private val quadVerts: FloatBuffer = createFloatBuffer(
        floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    )
    private val quadTex: FloatBuffer = createFloatBuffer(
        floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
    )

    fun execute(): Bitmap {
        try {
            initEgl()
            queryGlLimits()
            validateGlDimensions(srcBitmap.width, srcBitmap.height, "source bitmap")
            validateGlDimensions(dstW, dstH, "destination")
            compilePrograms()
            onProgress(40)

            val srcW = srcBitmap.width
            val srcH = srcBitmap.height

            val srcTex = uploadSourceSrgb(srcBitmap)
            val gainTex = gainMap?.let { uploadGainMapTexture(it.contents) }
            if (!srcBitmap.isRecycled) srcBitmap.recycle()
            val workBase = allocFbo(2, dstW, dstH, halfFloat = true)
            val sameSize = srcW == dstW && srcH == dstH
            val colorInputTex: Int
            if (sameSize) {
                colorInputTex = srcTex
            } else {
                val tmpH = allocFbo(0, dstW, srcH, halfFloat = true)
                val linearResampled = allocFbo(1, dstW, dstH, halfFloat = true)
                runLanczosPass(srcTex, tmpH.fbo, dstW, srcH, axis = 0, srcLen = srcW, ratio = srcW.toFloat() / dstW)
                runLanczosPass(tmpH.tex, linearResampled.fbo, dstW, dstH, axis = 1, srcLen = srcH, ratio = srcH.toFloat() / dstH)
                GLES30.glDeleteTextures(1, intArrayOf(srcTex), 0)
                deleteFboSlot(0)
                colorInputTex = linearResampled.tex
            }
            onProgress(55)

            val toOkLab = if (preset == ColorPreset.SNAPHD_VIVID) 1 else 0
            runColorConvertPass(colorInputTex, workBase.fbo, dstW, dstH,
                isP3 = if (isP3) 1 else 0, toOkLab = 0, gainTex = gainTex, gain = gainMap)
            if (gainTex != null) GLES30.glDeleteTextures(1, intArrayOf(gainTex), 0)
            if (sameSize) GLES30.glDeleteTextures(1, intArrayOf(srcTex), 0) else deleteFboSlot(1)
            onProgress(65)

            val detailOut = allocFbo(8, dstW, dstH, halfFloat = true)
            val detailParams = PhotoHdrMath.detailParams(iso, dstW.toLong() * dstH.toLong())
            val clarityAllowed = !forceNoClarity && dstW.toLong() * dstH.toLong() <= 26_000_000L
            if (clarityAllowed) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, workBase.tex)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
                GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
                checkGlError("generate fused-image clarity mipmaps")
            }
            runRestrainedDetailPass(workBase.tex, detailOut.fbo, dstW, dstH,
                detailParams.uAF, if (clarityAllowed) detailParams.uAC else 0f,
                detailParams.uToeA, detailParams.uSigma0,
                if (clarityAllowed) (kotlin.math.ln(maxOf(dstW, dstH).toFloat() / 500f) / kotlin.math.ln(2f)).coerceIn(2f,4f) else 0f,
                toOkLab = toOkLab)
            val outTarget = allocFbo(3, dstW, dstH, halfFloat = false)

            if (preset == ColorPreset.NATURAL) {
                runFinalOutputPass(
                    g0Tex = detailOut.tex,
                    g1Tex = detailOut.tex,
                    g2Tex = detailOut.tex,
                    g3Tex = detailOut.tex,
                    dstFbo = outTarget.fbo,
                    vivid = false
                )
            } else {
                val wienerOut = allocFbo(4, dstW, dstH, halfFloat = true)
                runWienerPass(detailOut.tex, wienerOut.fbo, dstW, dstH, iso)
                onProgress(72)

                val w1 = ((dstW + 1) / 2).coerceAtLeast(1)
                val h1 = ((dstH + 1) / 2).coerceAtLeast(1)
                val w2 = ((w1 + 1) / 2).coerceAtLeast(1)
                val h2 = ((h1 + 1) / 2).coerceAtLeast(1)
                val w3 = ((w2 + 1) / 2).coerceAtLeast(1)
                val h3 = ((h2 + 1) / 2).coerceAtLeast(1)

                val g1 = allocFbo(5, w1, h1, halfFloat = true)
                val g2 = allocFbo(6, w2, h2, halfFloat = true)
                val g3 = allocFbo(7, w3, h3, halfFloat = true)

                runGaussReduce2D(wienerOut.tex, g1.fbo, w1, h1)
                runGaussReduce2D(g1.tex, g2.fbo, w2, h2)
                runGaussReduce2D(g2.tex, g3.fbo, w3, h3)
                onProgress(80)

                runFinalOutputPass(
                    g0Tex = wienerOut.tex,
                    g1Tex = g1.tex,
                    g2Tex = g2.tex,
                    g3Tex = g3.tex,
                    dstFbo = outTarget.fbo,
                    vivid = true
                )
            }

            deleteFboSlot(2)
            deleteFboSlot(8)
            if (preset != ColorPreset.NATURAL) {
                deleteFboSlot(4)
                deleteFboSlot(5)
                deleteFboSlot(6)
                deleteFboSlot(7)
            }
            onProgress(86)
            return readBackBitmap(outTarget.fbo, dstW, dstH)
        } finally {
            release()
        }
    }

    private fun deleteFboSlot(slot: Int) {
        if (fbos[slot] != 0) GLES30.glDeleteFramebuffers(1, fbos, slot)
        if (textures[slot] != 0) GLES30.glDeleteTextures(1, textures, slot)
        fbos[slot] = 0
        textures[slot] = 0
    }

    private data class FboSlot(val tex: Int, val fbo: Int)

    private fun allocFbo(slot: Int, w: Int, h: Int, halfFloat: Boolean): FboSlot {
        validateGlDimensions(w, h, "FBO texture allocation")
        require(slot in textures.indices) { "Invalid FBO slot: $slot" }
        checkGlError("before FBO allocation")
        val tArr = IntArray(1)
        val fArr = IntArray(1)
        GLES30.glGenTextures(1, tArr, 0)
        GLES30.glGenFramebuffers(1, fArr, 0)
        val tex = tArr[0]
        val fbo = fArr[0]
        textures[slot] = tex
        fbos[slot] = fbo
        if (slot + 1 > allocatedCount) allocatedCount = slot + 1

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        if (halfFloat) {
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0,
                GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null
            )
        } else {
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, tex, 0
        )
        if (halfFloat && GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
        }
        val framebufferStatus = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        check(framebufferStatus == GLES30.GL_FRAMEBUFFER_COMPLETE) {
            "Allocated framebuffer incomplete for ${w}x${h}: 0x${Integer.toHexString(framebufferStatus)}"
        }
        checkGlError("FBO allocation ${w}x${h}")
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return FboSlot(tex, fbo)
    }

    /**
     * Uploads any Android bitmap format through a known software ARGB_8888 pixel buffer.
     * This avoids Android's bitmap-to-GL bridge, which rejects some HDR, alpha-only,
     * and hardware bitmap configurations.
     */
    private fun uploadBitmapToRgba8Texture(textureId: Int, src: Bitmap) {
        // ALPHA_8 is a scalar plane (not an RGBA bitmap). Canvas compositing it
        // onto ARGB_8888 can produce black RGB, so expand its bytes explicitly.
        val software = if (src.config == Bitmap.Config.HARDWARE) {
            src.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw IllegalStateException("Unable to copy HARDWARE bitmap to software")
        } else src
        val ownsSoftware = software !== src
        try {
            val w = software.width
            val h = software.height
            val rgba = ByteBuffer.allocateDirect(Math.multiplyExact(Math.multiplyExact(w, h), 4))
                .order(ByteOrder.nativeOrder())
            if (software.config == Bitmap.Config.ALPHA_8) {
                val stride = software.rowBytes
                val alpha = ByteBuffer.allocateDirect(Math.multiplyExact(stride, h))
                software.copyPixelsToBuffer(alpha)
                alpha.rewind()
                for (y in 0 until h) for (x in 0 until w) {
                    val a = alpha.get(y * stride + x)
                    rgba.put(a).put(a).put(a).put(0xff.toByte())
                }
            } else {
                val safeBmp = if (software.config == Bitmap.Config.ARGB_8888) software
                    else software.copy(Bitmap.Config.ARGB_8888, false)
                        ?: throw IllegalStateException("Unable to convert bitmap to ARGB_8888")
                val ownsSafe = safeBmp !== software
                try {
                    safeBmp.copyPixelsToBuffer(rgba)
                } finally {
                    if (ownsSafe && !safeBmp.isRecycled) safeBmp.recycle()
                }
            }
            rgba.rewind()
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rgba
            )
            checkGlError("RGBA bitmap upload")
        } finally {
            if (ownsSoftware && !software.isRecycled) software.recycle()
        }
    }

    private fun uploadGainMapTexture(bitmap: Bitmap): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val texture = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        validateGlDimensions(bitmap.width, bitmap.height, "GainMap texture")
        uploadBitmapToRgba8Texture(texture, bitmap)
        checkGlError("GainMap raw UNORM upload")
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return texture
    }

    private fun uploadSourceSrgb(bitmap: Bitmap): Int {
        val texArr = IntArray(1)
        GLES30.glGenTextures(1, texArr, 0)
        val tex = texArr[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        validateGlDimensions(bitmap.width, bitmap.height, "source texture")
        uploadBitmapToRgba8Texture(tex, bitmap)
        checkGlError("bitmap texture upload")
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return tex
    }

    private fun runLanczosPass(
        srcTex: Int,
        dstFbo: Int,
        w: Int,
        h: Int,
        axis: Int,
        srcLen: Int,
        ratio: Float
    ) {
        validateGlDimensions(w, h, "render target")
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dstFbo)
        checkGlError("bind render FBO")
        GLES30.glViewport(0, 0, w, h)
        checkGlError("glViewport")
        GLES20.glUseProgram(lanczosProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
        setUniform1i(lanczosProg, "uSrc", 0)
        setUniform1i(lanczosProg, "uAxis", axis)
        setUniform1i(lanczosProg, "uSrcLen", srcLen)
        setUniform1f(lanczosProg, "uRatio", ratio)
        checkGlError("Lanczos uniform binding")
        drawQuad(lanczosProg)
    }

    private fun runColorConvertPass(
        srcTex: Int, dstFbo: Int, w: Int, h: Int, isP3: Int, toOkLab: Int,
        gainTex: Int?, gain: PhotoOptimizer.GainMapInput?
    ) {
        validateGlDimensions(w, h, "render target")
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dstFbo)
        checkGlError("bind render FBO")
        GLES30.glViewport(0, 0, w, h)
        checkGlError("glViewport")
        GLES20.glUseProgram(colorConvProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
        setUniform1i(colorConvProg, "uSdr", 0)
        setUniform1i(colorConvProg, "uIsP3", isP3)
        setUniform1i(colorConvProg, "uToOkLab", toOkLab)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, gainTex ?: srcTex)
        setUniform1i(colorConvProg, "uGain", 1)
        setUniform1i(colorConvProg, "uHasGain", if (gain != null && gainTex != null) 1 else 0)
        setUniform3fv(colorConvProg, "uInvGamma", gain?.inverseGamma ?: floatArrayOf(1f,1f,1f))
        setUniform3fv(colorConvProg, "uLogMin", gain?.logRatioMin ?: floatArrayOf(0f,0f,0f))
        setUniform3fv(colorConvProg, "uLogMax", gain?.logRatioMax ?: floatArrayOf(0f,0f,0f))
        setUniform3fv(colorConvProg, "uEpsSdr", gain?.epsilonSdr ?: floatArrayOf(0f,0f,0f))
        setUniform3fv(colorConvProg, "uEpsHdr", gain?.epsilonHdr ?: floatArrayOf(0f,0f,0f))
        setUniform1f(colorConvProg, "uW", gain?.virtualSdrHeadroom ?: 0f)
        setUniform1f(colorConvProg, "uKnee", 0.72f)
        setUniform1f(colorConvProg, "uK", 0f)
        setUniform1f(colorConvProg, "uGainMono", 0f)
        setUniform1f(colorConvProg, "uGuideLod", 0f)
        setUniformMatrix3(colorConvProg, "uBaseToLinearSRGB", if (isP3 == 1) floatArrayOf(
            1.2249401f,-0.0420569f,-0.0196376f, -0.2249404f,1.0420571f,-0.0786361f, 0f,0f,1.0982735f
        ) else floatArrayOf(1f,0f,0f, 0f,1f,0f, 0f,0f,1f))
        checkGlError("color conversion uniform binding")
        drawQuad(colorConvProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    private fun runRestrainedDetailPass(srcTex: Int, dstFbo: Int, w: Int, h: Int,
        uAF: Float, uAC: Float, uToeA: Float, uSigma0: Float, clarityLod: Float, toOkLab: Int) {
        validateGlDimensions(w, h, "restrained detail target")
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dstFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES20.glUseProgram(detailProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
        setUniform1i(detailProg, "uSrc", 0)
        setUniform2f(detailProg, "uTexel", 1f / w, 1f / h)
        setUniform1f(detailProg, "uAF", uAF)
        setUniform1f(detailProg, "uAC", uAC)
        setUniform1f(detailProg, "uToeA", uToeA)
        setUniform1f(detailProg, "uSigma0", uSigma0)
        setUniform1f(detailProg, "uClarityLod", clarityLod.coerceIn(0f, 4f))
        setUniform1i(detailProg, "uToOkLab", toOkLab)
        checkGlError("restrained detail uniforms")
        drawQuad(detailProg)
    }

    private fun runWienerPass(srcTex: Int, dstFbo: Int, w: Int, h: Int, iso: Int) {
        val isoFactor = when {
            iso <= 120 -> 0.50f
            iso <= 300 -> 0.90f
            iso <= 600 -> 1.35f
            iso <= 1200 -> 1.85f
            else -> 2.40f
        }
        val nightFactor = ((0.42f - scene.lAvg) / 0.34f).coerceIn(0f, 1f)
        val adaptiveNoise = 1f + nightFactor * 0.55f
        val sigmaL = 0.0032f * isoFactor * adaptiveNoise
        val sigmaC = sigmaL * 1.40f
        val mixL = (if (iso <= 120) 0.22f else 0.45f) + nightFactor * 0.12f
        val mixC = 0.42f + nightFactor * 0.10f

        validateGlDimensions(w, h, "render target")
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dstFbo)
        checkGlError("bind render FBO")
        GLES30.glViewport(0, 0, w, h)
        checkGlError("glViewport")
        GLES20.glUseProgram(wienerProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
        setUniform1i(wienerProg, "uSrc", 0)
        setUniform1f(wienerProg, "uSigmaL", sigmaL)
        setUniform1f(wienerProg, "uSigmaC", sigmaC)
        setUniform1f(wienerProg, "uMixL", mixL)
        setUniform1f(wienerProg, "uMixC", mixC)
        checkGlError("Wiener uniform binding")
        drawQuad(wienerProg)
    }

    private fun runGaussReduce2D(srcTex: Int, dstFbo: Int, w: Int, h: Int) {
        validateGlDimensions(w, h, "render target")
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dstFbo)
        checkGlError("bind render FBO")
        GLES30.glViewport(0, 0, w, h)
        checkGlError("glViewport")
        GLES20.glUseProgram(gaussProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
        setUniform1i(gaussProg, "uSrc", 0)
        checkGlError("Gaussian uniform binding")
        drawQuad(gaussProg)
    }

    private fun runFinalOutputPass(
        g0Tex: Int,
        g1Tex: Int,
        g2Tex: Int,
        g3Tex: Int,
        dstFbo: Int,
        vivid: Boolean
    ) {
        validateGlDimensions(dstW, dstH, "final render target")
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dstFbo)
        checkGlError("bind final output FBO")
        GLES30.glViewport(0, 0, dstW, dstH)
        checkGlError("final glViewport")
        GLES20.glUseProgram(finalGradeProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, g0Tex)
        setUniform1i(finalGradeProg, "uG0", 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, g1Tex)
        setUniform1i(finalGradeProg, "uG1", 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, g2Tex)
        setUniform1i(finalGradeProg, "uG2", 2)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, g3Tex)
        setUniform1i(finalGradeProg, "uG3", 3)
        setUniform1i(finalGradeProg, "uVivid", if (vivid) 1 else 0)
        setUniform1i(finalGradeProg, "uPhotoParityV2", if (vivid && photoParityV2) 1 else 0)
        setUniform1f(finalGradeProg, "uLAvg", scene.lAvg)
        setUniform1f(finalGradeProg, "uL05", scene.l05)
        setUniform1f(finalGradeProg, "uL95", scene.l95)
        setUniform1f(finalGradeProg, "uIso", scene.iso.toFloat())
        checkGlError("final grade uniform binding")
        drawQuad(finalGradeProg)
        for (i in 3 downTo 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        }
    }

    private fun readBackBitmap(fbo: Int, w: Int, h: Int): Bitmap {
        validateGlDimensions(w, h, "readback")
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        check(status == GLES30.GL_FRAMEBUFFER_COMPLETE) {
            "Output framebuffer incomplete: 0x${Integer.toHexString(status)}"
        }
        checkGlError("output FBO bind and completeness check")

        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
        GLES30.glPixelStorei(GLES30.GL_PACK_ROW_LENGTH, 0)
        GLES30.glPixelStorei(GLES30.GL_PACK_SKIP_PIXELS, 0)
        GLES30.glPixelStorei(GLES30.GL_PACK_SKIP_ROWS, 0)
        checkGlError("readback pack state")
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val rowPixels = IntArray(w)
        val capacityLong = w.toLong() * 128L * 4L
        require(capacityLong in 1..Int.MAX_VALUE.toLong()) { "Readback chunk exceeds buffer limit" }
        val chunkBuffer = ByteBuffer.allocateDirect(capacityLong.toInt()).order(ByteOrder.nativeOrder())
        var row = 0
        try {
            while (row < h) {
                val chunkHeight = minOf(128, h - row)
                if (w <= 0 || chunkHeight <= 0) break
                val glY = row
                require(glY >= 0) {
                    "Invalid glY=$glY (height=$h, row=$row, chunkHeight=$chunkHeight)"
                }
                require(row >= 0 && row + chunkHeight <= h) {
                    "Invalid readback chunk (height=$h, row=$row, chunkHeight=$chunkHeight)"
                }
                chunkBuffer.clear()
                chunkBuffer.limit(w * chunkHeight * 4)
                GLES30.glReadPixels(0, glY, w, chunkHeight, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, chunkBuffer)
                val glError = GLES30.glGetError()
                check(glError == GLES30.GL_NO_ERROR) {
                    "glReadPixels failed: 0x${Integer.toHexString(glError)} at row $row (glY=$glY)"
                }
                // The fullscreen quad preserves the uploaded top-origin row order.
                // Copy each readback row directly to the same bitmap Y coordinate.
                for (rowInChunk in 0 until chunkHeight) {
                    val bitmapY = glReadbackBitmapY(h, glY, rowInChunk)
                    val byteRowOffset = rowInChunk * w * 4
                    for (x in 0 until w) {
                        val offset = byteRowOffset + x * 4
                        val red = chunkBuffer.get(offset).toInt() and 0xff
                        val green = chunkBuffer.get(offset + 1).toInt() and 0xff
                        val blue = chunkBuffer.get(offset + 2).toInt() and 0xff
                        val alpha = chunkBuffer.get(offset + 3).toInt() and 0xff
                        rowPixels[x] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
                    }
                    out.setPixels(rowPixels, 0, w, 0, bitmapY, w, 1)
                }
                row += chunkHeight
            }
        } catch (t: Throwable) {
            out.recycle()
            throw t
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        }
        return out
    }

    private fun drawQuad(program: Int) {
        checkGlError("before shader draw pass")
        val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        val maxAttribs = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_MAX_VERTEX_ATTRIBS, maxAttribs, 0)
        checkGlError("query vertex attribute limit")
        check(posLoc >= 0 && posLoc < maxAttribs[0]) { "Invalid aPosition attribute location: $posLoc" }
        val positionSize = 2
        val strideBytes = 8
        check(positionSize in 1..4 && strideBytes >= 0) { "Invalid vertex attribute layout" }
        quadVerts.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        checkGlError("enable aPosition attribute")
        GLES20.glVertexAttribPointer(posLoc, positionSize, GLES20.GL_FLOAT, false, strideBytes, quadVerts)
        checkGlError("set aPosition pointer")
        val drawCount = 4
        check(drawCount > 0) { "Invalid draw vertex count: $drawCount" }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, drawCount)
        checkGlError("glDrawArrays GL_TRIANGLE_STRIP count=$drawCount")
        GLES20.glDisableVertexAttribArray(posLoc)
        checkGlError("disable vertex attributes")
    }

    private fun queryGlLimits() {
        val textureLimit = IntArray(1)
        val viewportLimits = IntArray(2)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, textureLimit, 0)
        GLES30.glGetIntegerv(GLES30.GL_MAX_VIEWPORT_DIMS, viewportLimits, 0)
        checkGlError("query GL dimension limits")
        maxTextureSize = textureLimit[0]
        maxViewportWidth = viewportLimits[0]
        maxViewportHeight = viewportLimits[1]
        check(maxTextureSize > 0 && maxViewportWidth > 0 && maxViewportHeight > 0) {
            "Invalid GL limits: texture=$maxTextureSize viewport=${maxViewportWidth}x${maxViewportHeight}"
        }
    }

    private fun validateGlDimensions(w: Int, h: Int, stage: String) {
        require(w > 0 && h > 0) { "$stage dimensions must be positive: ${w}x${h}" }
        require(w <= maxTextureSize && h <= maxTextureSize &&
            w <= maxViewportWidth && h <= maxViewportHeight) {
            "$stage dimensions ${w}x${h} exceed GL limits: texture=$maxTextureSize viewport=${maxViewportWidth}x${maxViewportHeight}"
        }
    }

    private fun setUniform2f(program: Int, name: String, x: Float, y: Float) {
        val location = GLES20.glGetUniformLocation(program, name)
        check(location >= 0) { "Uniform '$name' is unavailable in program $program" }
        GLES20.glUniform2f(location, x, y)
    }

    private fun setUniform3fv(program: Int, name: String, values: FloatArray) {
        val location = GLES20.glGetUniformLocation(program, name)
        check(location >= 0 && values.size == 3) { "Invalid vec3 uniform '$name'" }
        GLES20.glUniform3fv(location, 1, values, 0)
    }

    private fun setUniformMatrix3(program: Int, name: String, values: FloatArray) {
        val location = GLES20.glGetUniformLocation(program, name)
        check(location >= 0 && values.size == 9) { "Invalid mat3 uniform '$name'" }
        GLES20.glUniformMatrix3fv(location, 1, false, values, 0)
    }

    private fun setUniform1i(program: Int, name: String, value: Int) {
        val location = GLES20.glGetUniformLocation(program, name)
        check(location >= 0) { "Uniform '$name' is unavailable in program $program" }
        if (name == "uSrc" || name.startsWith("uG")) {
            require(value in 0..3) { "Sampler '$name' must use a texture unit index (0..3), got $value" }
        }
        GLES20.glUniform1i(location, value)
    }

    private fun setUniform1f(program: Int, name: String, value: Float) {
        val location = GLES20.glGetUniformLocation(program, name)
        check(location >= 0) { "Uniform '$name' is unavailable in program $program" }
        GLES20.glUniform1f(location, value)
    }

    private fun checkGlError(stage: String) {
        val errors = ArrayList<Int>()
        while (true) {
            val error = GLES30.glGetError()
            if (error == GLES30.GL_NO_ERROR) break
            errors.add(error)
        }
        check(errors.isEmpty()) {
            "$stage GL error(s): ${errors.joinToString { "0x" + Integer.toHexString(it) }}"
        }
    }

    private fun initEgl() {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) throw RuntimeException("No EGL display")
        eglDisplay = display
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) throw RuntimeException("eglInitialize failed")

        val cfgAttribs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val numCfg = IntArray(1)
        if (!EGL14.eglChooseConfig(display, cfgAttribs, 0, cfgs, 0, 1, numCfg, 0) || numCfg[0] <= 0) {
            throw RuntimeException("No EGL ES3 config")
        }
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        val ctx = EGL14.eglCreateContext(display, cfgs[0]!!, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (ctx == EGL14.EGL_NO_CONTEXT) throw RuntimeException("eglCreateContext failed")
        eglContext = ctx

        val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        val surf = EGL14.eglCreatePbufferSurface(display, cfgs[0]!!, pbufAttribs, 0)
        if (surf == EGL14.EGL_NO_SURFACE) throw RuntimeException("eglCreatePbufferSurface failed")
        eglSurface = surf

        if (!EGL14.eglMakeCurrent(display, surf, surf, ctx)) {
            throw RuntimeException("eglMakeCurrent failed")
        }
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun compilePrograms() {
        lanczosProg = createProgram(VERTEX_SHADER, LANCZOS_SHADER)
        colorConvProg = createProgram(VERTEX_SHADER, COLOR_CONVERT_SHADER)
        wienerProg = createProgram(VERTEX_SHADER, OKLAB_WIENER_SHADER)
        gaussProg = createProgram(VERTEX_SHADER, GAUSS_REDUCE_2D_SHADER)
        finalGradeProg = createProgram(VERTEX_SHADER, FINAL_GRADE_SHADER)
        detailProg = createProgram(VERTEX_SHADER, RESTRAINED_DETAIL_SHADER)
        validateUniformTypes(lanczosProg, mapOf(
            "uSrc" to GLES20.GL_SAMPLER_2D, "uAxis" to GLES20.GL_INT,
            "uSrcLen" to GLES20.GL_INT, "uRatio" to GLES20.GL_FLOAT
        ))
        validateUniformTypes(colorConvProg, mapOf(
            "uSdr" to GLES20.GL_SAMPLER_2D, "uGain" to GLES20.GL_SAMPLER_2D,
            "uIsP3" to GLES20.GL_INT, "uToOkLab" to GLES20.GL_INT, "uHasGain" to GLES20.GL_INT,
            "uInvGamma" to GLES20.GL_FLOAT_VEC3, "uLogMin" to GLES20.GL_FLOAT_VEC3,
            "uLogMax" to GLES20.GL_FLOAT_VEC3, "uEpsSdr" to GLES20.GL_FLOAT_VEC3,
            "uEpsHdr" to GLES20.GL_FLOAT_VEC3, "uW" to GLES20.GL_FLOAT,
            "uKnee" to GLES20.GL_FLOAT, "uK" to GLES20.GL_FLOAT,
            "uGainMono" to GLES20.GL_FLOAT, "uGuideLod" to GLES20.GL_FLOAT,
            "uBaseToLinearSRGB" to GLES20.GL_FLOAT_MAT3
        ))
        validateUniformTypes(detailProg, mapOf(
            "uSrc" to GLES20.GL_SAMPLER_2D, "uTexel" to GLES20.GL_FLOAT_VEC2,
            "uAF" to GLES20.GL_FLOAT, "uAC" to GLES20.GL_FLOAT, "uToeA" to GLES20.GL_FLOAT,
            "uSigma0" to GLES20.GL_FLOAT, "uClarityLod" to GLES20.GL_FLOAT,
            "uToOkLab" to GLES20.GL_INT
        ))
        validateUniformTypes(wienerProg, mapOf(
            "uSrc" to GLES20.GL_SAMPLER_2D, "uSigmaL" to GLES20.GL_FLOAT,
            "uSigmaC" to GLES20.GL_FLOAT, "uMixL" to GLES20.GL_FLOAT,
            "uMixC" to GLES20.GL_FLOAT
        ))
        validateUniformTypes(gaussProg, mapOf("uSrc" to GLES20.GL_SAMPLER_2D))
        validateUniformTypes(finalGradeProg, mapOf(
            "uG0" to GLES20.GL_SAMPLER_2D, "uG1" to GLES20.GL_SAMPLER_2D,
            "uG2" to GLES20.GL_SAMPLER_2D, "uG3" to GLES20.GL_SAMPLER_2D,
            "uVivid" to GLES20.GL_INT, "uLAvg" to GLES20.GL_FLOAT,
            "uL05" to GLES20.GL_FLOAT, "uL95" to GLES20.GL_FLOAT,
            "uIso" to GLES20.GL_FLOAT
        ))
    }

    private fun validateUniformTypes(program: Int, expected: Map<String, Int>) {
        val count = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_ACTIVE_UNIFORMS, count, 0)
        val active = HashMap<String, Int>()
        for (index in 0 until count[0]) {
            val size = IntArray(1)
            val type = IntArray(1)
            val name = GLES20.glGetActiveUniform(program, index, size, 0, type, 0)
            active[name.removeSuffix("[0]")] = type[0]
        }
        for ((name, expectedType) in expected) {
            val location = GLES20.glGetUniformLocation(program, name)
            check(location >= 0) { "Required GLSL uniform missing or optimized out: $name" }
            val actualType = active[name]
            check(actualType == expectedType) {
                "GLSL uniform type mismatch for $name: expected 0x${Integer.toHexString(expectedType)}, got ${actualType?.let { "0x" + Integer.toHexString(it) } ?: "missing"}"
            }
        }
    }

    private fun createProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, ok, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (ok[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw RuntimeException("Shader link failed: $log")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val sh = GLES20.glCreateShader(type)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(sh)
            GLES20.glDeleteShader(sh)
            throw RuntimeException("Shader compile failed: $log")
        }
        return sh
    }

    private fun createFloatBuffer(values: FloatArray): FloatBuffer {
        return ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(values)
                position(0)
            }
    }

    private fun release() {
        try {
            val progs = intArrayOf(lanczosProg, colorConvProg, wienerProg, gaussProg, finalGradeProg, detailProg)
            for (p in progs) if (p != 0) GLES20.glDeleteProgram(p)
            if (allocatedCount > 0) {
                GLES30.glDeleteFramebuffers(allocatedCount, fbos, 0)
                GLES30.glDeleteTextures(allocatedCount, textures, 0)
            }
        } catch (_: Exception) {}
        try {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(eglDisplay)
            }
        } catch (_: Exception) {}
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
    }
}

private val VERTEX_SHADER = """
#version 300 es
in vec4 aPosition;
void main() {
    gl_Position = aPosition;
}
""".trimIndent()

private val LANCZOS_SHADER = """
#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uSrc;
uniform int uAxis;
uniform int uSrcLen;
uniform float uRatio;
out vec4 fragColor;

float lz(float x) {
    x = abs(x);
    if (x < 1e-4) return 1.0;
    if (x >= 3.0) return 0.0;
    float p = 3.14159265 * x;
    return 3.0 * sin(p) * sin(p / 3.0) / (p * p);
}

void main() {
    ivec2 dst = ivec2(gl_FragCoord.xy);
    int dstPos = (uAxis == 0) ? dst.x : dst.y;
    float f = max(uRatio, 1.0);
    if (abs(uRatio - 1.0) < 1e-3) {
        ivec2 maxC = textureSize(uSrc, 0) - 1;
        fragColor = vec4(texelFetch(uSrc, clamp(dst, ivec2(0), maxC), 0).rgb, 1.0);
        return;
    }

    float c = (float(dstPos) + 0.5) * uRatio - 0.5;
    int R = min(int(ceil(3.0 * f)), 24);
    int centerI = int(floor(c));

    vec3 acc = vec3(0.0);
    vec3 lo = vec3(1e9);
    vec3 hi = vec3(-1e9);
    float ws = 0.0;

    for (int k = -24; k <= 24; ++k) {
        if (k < -R || k > R) continue;
        int i = centerI + k;
        float dist = float(i) - c;
        float w = lz(dist / f);
        int ci = clamp(i, 0, uSrcLen - 1);
        ivec2 p = (uAxis == 0) ? ivec2(ci, dst.y) : ivec2(dst.x, ci);
        vec3 s = texelFetch(uSrc, p, 0).rgb;
        acc += s * w;
        ws += w;
        if (abs(dist) < f) {
            lo = min(lo, s);
            hi = max(hi, s);
        }
    }
    vec3 res = clamp(acc / max(ws, 1e-6), lo, hi);
    fragColor = vec4(res, 1.0);
}
""".trimIndent()

private val COLOR_CONVERT_SHADER = """
#version 300 es
precision highp float;
precision highp int;
uniform sampler2D uSdr; uniform sampler2D uGain;
uniform int uIsP3; uniform int uToOkLab; uniform int uHasGain;
uniform vec3 uInvGamma; uniform vec3 uLogMin; uniform vec3 uLogMax;
uniform vec3 uEpsSdr; uniform vec3 uEpsHdr; uniform float uW;
uniform float uKnee; uniform float uK; uniform float uGainMono; uniform float uGuideLod;
uniform mat3 uBaseToLinearSRGB;
out vec4 fragColor;
const vec3 LW=vec3(0.2126,0.7152,0.0722);
vec3 eotf(vec3 c){return mix(c/12.92,pow((c+0.055)/1.055,vec3(2.4)),step(vec3(0.04045),c));}
float gy(vec3 c){return dot(c,LW);}
float max3(vec3 c){return max(c.r,max(c.g,c.b));}
float guidedGain(vec2 uv,float Ys){
 ivec2 gs=textureSize(uGain,0), bs=textureSize(uSdr,0);
 vec2 gp=uv*vec2(gs)-0.5; ivec2 p=ivec2(floor(gp)); vec2 f=fract(gp);
 float sum=0.0,ws=0.0;
 for(int j=0;j<2;j++)for(int i=0;i<2;i++){
  ivec2 q=clamp(p+ivec2(i,j),ivec2(0),gs-1);
  vec2 guv=(vec2(q)+0.5)/vec2(gs);
  ivec2 bp=clamp(ivec2(guv*vec2(bs)),ivec2(0),bs-1);
  float guide=exp(-24.0*abs(gy(texelFetch(uSdr,bp,0).rgb)-Ys));
  float spatial=(i==0?1.0-f.x:f.x)*(j==0?1.0-f.y:f.y);
  float w=guide*spatial; sum+=texelFetch(uGain,q,0).r*w; ws+=w;
 }
 float filtered=sum/max(ws,1e-6);
 float smoothGain=textureLod(uGain,uv,uGuideLod).r;
 return mix(filtered,smoothGain,clamp(uGainMono,0.0,1.0));
}
vec3 shoulder(vec3 c){
 float y=max(dot(c,LW),0.0); float yo=y<=uKnee?y:uKnee+(y-uKnee)/(1.0+1.5*(y-uKnee));
 return c*(yo/max(y,1e-5));
}
vec3 compressHighlights(vec3 c){
 float Y=max(dot(c,LW),0.0);
 float Hin=clamp(exp(uW*dot(uLogMax,LW)),1.05,3.0);
 if(Hin<1.02||Y<=uKnee)return c;
 float k=uK>0.0?uK:(Hin-1.0)/max((1.0-uKnee)*(Hin-uKnee),1e-5);
 float Yo=uKnee+(Y-uKnee)/(1.0+k*(Y-uKnee));
 c*=Yo/max(Y,1e-5); float m=max3(c);
 if(m>1.0)c=vec3(Yo)+(c-vec3(Yo))*((1.0-Yo)/max(m-Yo,1e-5));
 return max(c,vec3(0.0));
}
float cb(float x){return sign(x)*pow(abs(x),1.0/3.0);}
vec3 toLab(vec3 c){
 float l=cb(dot(c,vec3(0.4122214708,0.5363325363,0.0514459929)));
 float m=cb(dot(c,vec3(0.2119034982,0.6806995451,0.1073969566)));
 float s=cb(dot(c,vec3(0.0883024619,0.2817188376,0.6299787005)));
 return vec3(0.2104542553*l+0.7936177850*m-0.0040720468*s,
 1.9779984951*l-2.4285922050*m+0.4505937099*s,
 0.0259040371*l+0.7827717662*m-0.8086757660*s);
}
void main(){
 ivec2 p=ivec2(gl_FragCoord.xy), sz=textureSize(uSdr,0);
 vec2 uv=(vec2(p)+0.5)/vec2(sz); vec3 enc=texelFetch(uSdr,clamp(p,ivec2(0),sz-1),0).rgb;
 vec3 lin=eotf(enc);
 if(uIsP3==1) lin=uBaseToLinearSRGB*lin;
 if(uHasGain==1){
  float G=guidedGain(uv,gy(enc));
  vec3 lb=mix(uLogMin,uLogMax,pow(max(vec3(G),vec3(0.0)),uInvGamma));
  lb=mix(lb,vec3(dot(lb,LW)),clamp(uGainMono,0.0,1.0));
  float lbY=max(dot(lb,LW),-0.105);
  float wm=smoothstep(0.18,0.50,dot(lin,LW));
  float B=exp(lbY*uW*wm);
  lin=compressHighlights(max((lin+uEpsSdr)*B-uEpsHdr,vec3(0.0)));
 }else lin=shoulder(lin);
 fragColor=vec4(uToOkLab==1?toLab(lin):lin,1.0);
}
""".trimIndent()

private val RESTRAINED_DETAIL_SHADER = """
#version 300 es
precision highp float;
uniform sampler2D uSrc; uniform vec2 uTexel;
uniform float uAF,uAC,uToeA,uSigma0,uClarityLod;
uniform int uToOkLab;
out vec4 fragColor;
const vec3 LW=vec3(0.2126,0.7152,0.0722);
float Y(vec3 c){return dot(c,LW);}
float gy(vec3 c){vec3 g=mix(c*12.92,1.055*pow(max(c,vec3(0.0)),vec3(1.0/2.4))-0.055,step(vec3(0.0031308),c));return Y(g);}
float M(vec3 c){return max(c.r,max(c.g,c.b));}
float cb(float x){return sign(x)*pow(abs(x),1.0/3.0);}
vec3 toLab(vec3 c){
 float l=cb(dot(c,vec3(.4122214708,.5363325363,.0514459929)));
 float m=cb(dot(c,vec3(.2119034982,.6806995451,.1073969566)));
 float s=cb(dot(c,vec3(.0883024619,.2817188376,.6299787005)));
 return vec3(.2104542553*l+.7936177850*m-.0040720468*s,
 1.9779984951*l-2.4285922050*m+.4505937099*s,
 .0259040371*l+.7827717662*m-.8086757660*s);
}
void main(){
 vec2 uv=gl_FragCoord.xy*uTexel; vec3 c0=texture(uSrc,uv).rgb; float y0=Y(c0);
 float b1=0.25*(Y(texture(uSrc,uv+uTexel*vec2(-.5,-.5)).rgb)+Y(texture(uSrc,uv+uTexel*vec2(.5,-.5)).rgb)+Y(texture(uSrc,uv+uTexel*vec2(-.5,.5)).rgb)+Y(texture(uSrc,uv+uTexel*vec2(.5,.5)).rgb));
 float a=gy(texture(uSrc,uv+uTexel*vec2(-1,-1)).rgb), b=gy(texture(uSrc,uv+uTexel*vec2(0,-1)).rgb), c=gy(texture(uSrc,uv+uTexel*vec2(1,-1)).rgb);
 float d=gy(texture(uSrc,uv+uTexel*vec2(-1,0)).rgb), e=gy(c0), f=gy(texture(uSrc,uv+uTexel*vec2(1,0)).rgb);
 float g=gy(texture(uSrc,uv+uTexel*vec2(-1,1)).rgb), h=gy(texture(uSrc,uv+uTexel*vec2(0,1)).rgb), i=gy(texture(uSrc,uv+uTexel*vec2(1,1)).rgb);
 float q0=(b-a)*(d-a),q1=(c-b)*(f-b),q2=(h-g)*(d-g),q3=(i-h)*(f-h);
 float jxx=(b-a)*(b-a)+(c-b)*(c-b)+(h-g)*(h-g)+(i-h)*(i-h);
 float jyy=(d-a)*(d-a)+(f-b)*(f-b)+(d-g)*(d-g)+(f-h)*(f-h);
 float jxy=q0+q1+q2+q3,trace=jxx+jyy;
 float disc=sqrt(max((jxx-jyy)*(jxx-jyy)+4.0*jxy*jxy,0.0));
 float coherenceGate=smoothstep(.35,.72,disc/max(trace,1e-8));
 float gx=(-a+c-2.0*d+2.0*f-g+i)/8.0,gyy=(-a-2.0*b-c+g+2.0*h+i)/8.0;
 float grad=length(vec2(gx,gyy));
 float sg=uSigma0*(1.0+1.5*(1.0-smoothstep(0.0,.3,b1)));
 float D0=y0-b1,q=D0/(1.6*sg); D0*=q*q/(1.0+q*q);
 float ge=smoothstep(max(2.0*sg,.010),max(6.0*sg,.040),grad);
 float gl=smoothstep(.06,.28,b1)*(1.0-.7*smoothstep(.88,.98,b1));
 float dF=uAF*ge*gl*coherenceGate*D0;
 vec3 mip=textureLod(uSrc,uv,uClarityLod).rgb; float b2=Y(mip),D1=b1-b2;
 float dC=uAC*D1*exp(-(D1*D1)/.0064)*smoothstep(.04,.25,b1);
 float delta=clamp(dF+dC,max(-.04,-.35*y0),.05);
 float xp=Y(texture(uSrc,uv+vec2(uTexel.x,0)).rgb),xm=Y(texture(uSrc,uv-vec2(uTexel.x,0)).rgb);
 float yp=Y(texture(uSrc,uv+vec2(0,uTexel.y)).rgb),ym=Y(texture(uSrc,uv-vec2(0,uTexel.y)).rgb);
 float yt=clamp(y0+delta,max(-.04,max(-.35*y0,min(min(xp,xm),min(yp,ym))-.012)),max(y0,max(max(xp,xm),max(yp,ym))+.012));
 vec3 rgb=c0*clamp(yt/max(y0,1e-3),.8,1.25);
 float toe=clamp(1.0-4.0*M(rgb),0.0,1.0);
 rgb*=1.0+uToeA*27.0*toe*toe; rgb/=max(1.0,M(rgb));
 fragColor=vec4(uToOkLab==1?toLab(max(rgb,vec3(0.0))):max(rgb,vec3(0.0)),1.0);
}
""".trimIndent()

private val OKLAB_WIENER_SHADER = """
#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uSrc;
uniform float uSigmaL;
uniform float uSigmaC;
uniform float uMixL;
uniform float uMixC;
out vec4 fragColor;

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 maxC = textureSize(uSrc, 0) - 1;
    vec3 center = texelFetch(uSrc, clamp(coord, ivec2(0), maxC), 0).rgb;

    vec3 sum = vec3(0.0);
    vec3 sumSq = vec3(0.0);
    for (int dy = -1; dy <= 1; ++dy) {
        float wy = (dy == 0) ? 2.0 : 1.0;
        for (int dx = -1; dx <= 1; ++dx) {
            float wx = (dx == 0) ? 2.0 : 1.0;
            float w = wx * wy;
            vec3 s = texelFetch(uSrc, clamp(coord + ivec2(dx, dy), ivec2(0), maxC), 0).rgb;
            sum += s * w;
            sumSq += (s * s) * w;
        }
    }
    vec3 mean = sum * 0.0625;
    vec3 var = max(sumSq * 0.0625 - mean * mean, vec3(0.0));

    float wL = max(var.x - uSigmaL * uSigmaL, 0.0) / max(var.x, 1e-6);
    float outL = mix(center.x, mean.x + wL * (center.x - mean.x), uMixL);

    vec2 sigC2 = vec2(uSigmaC * uSigmaC);
    vec2 wC = max(var.yz - sigC2, vec2(0.0)) / max(var.yz, vec2(1e-6));
    vec2 outAB = mix(center.yz, mean.yz + wC * (center.yz - mean.yz), uMixC);

    fragColor = vec4(outL, outAB, 1.0);
}
""".trimIndent()

private val GAUSS_REDUCE_2D_SHADER = """
#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uSrc;
out vec4 fragColor;

void main() {
    ivec2 dst = ivec2(gl_FragCoord.xy);
    ivec2 maxC = textureSize(uSrc, 0) - 1;
    ivec2 base = dst * 2;
    const float w[5] = float[5](0.0625, 0.25, 0.375, 0.25, 0.0625);

    float acc = 0.0;
    for (int ky = -2; ky <= 2; ++ky) {
        float wy = w[ky + 2];
        for (int kx = -2; kx <= 2; ++kx) {
            float wx = w[kx + 2];
            ivec2 p = clamp(base + ivec2(kx, ky), ivec2(0), maxC);
            acc += (wx * wy) * texelFetch(uSrc, p, 0).x;
        }
    }
    fragColor = vec4(acc, 0.0, 0.0, 1.0);
}
""".trimIndent()

private val FINAL_GRADE_SHADER = """
#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uG0;
uniform sampler2D uG1;
uniform sampler2D uG2;
uniform sampler2D uG3;
uniform int uVivid;
uniform int uPhotoParityV2;
uniform float uLAvg;
uniform float uL05;
uniform float uL95;
uniform float uIso;
out vec4 fragColor;

const float SKIN_H = 0.8726646;

float expandL(sampler2D tex, ivec2 dstCoord) {
    ivec2 m = dstCoord >> 1;
    ivec2 p = dstCoord & 1;
    ivec2 maxC = textureSize(tex, 0) - 1;
    vec3 wx = (p.x == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);
    vec3 wy = (p.y == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);

    float acc = 0.0;
    for (int ky = -1; ky <= 1; ++ky) {
        float wyk = wy[ky + 1];
        if (wyk == 0.0) continue;
        for (int kx = -1; kx <= 1; ++kx) {
            float wxk = wx[kx + 1];
            if (wxk == 0.0) continue;
            acc += (wxk * wyk) * texelFetch(tex, clamp(m + ivec2(kx, ky), ivec2(0), maxC), 0).x;
        }
    }
    return acc;
}

float remapBand(float d, float gain, float tau, float L, float skin) {
    float a = d / tau;
    float g = 1.0 + (gain - 1.0) * exp(-a * a);
    g *= smoothstep(0.04, 0.14, L) * (1.0 - smoothstep(0.88, 0.99, L));
    g = 1.0 + (g - 1.0) * (1.0 - 0.55 * skin);
    return clamp(d * (g - 1.0), -0.095, 0.095);
}

vec3 okLabToLinear(vec3 c) {
    float l = c.x + 0.3963377774 * c.y + 0.2158037573 * c.z;
    float m = c.x - 0.1055613458 * c.y - 0.0638541728 * c.z;
    float s = c.x - 0.0894841775 * c.y - 1.2914855480 * c.z;
    l = l * l * l; m = m * m * m; s = s * s * s;
    return vec3(
         4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
        -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
        -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s
    );
}

vec3 gamutCompress(vec3 c) {
    float Y  = clamp(dot(c, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0);
    float mn = min(c.r, min(c.g, c.b));
    float mx = max(c.r, max(c.g, c.b));
    float t = 1.0;
    if (mn < 0.0) t = min(t, Y / max(Y - mn, 1e-6));
    if (mx > 1.0) t = min(t, (1.0 - Y) / max(mx - Y, 1e-6));
    return clamp(vec3(Y) + (c - vec3(Y)) * t, 0.0, 1.0);
}

vec3 srgbOetf(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c));
}

float ign(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

float tanhSafe(float x) {
    float e = exp(-2.0 * min(abs(x), 10.0));
    return sign(x) * (1.0 - e) / (1.0 + e);
}

float smoothCap(float d, float posCap, float negCap) {
    return (d >= 0.0)
        ? (posCap * tanhSafe(d / max(posCap, 1e-6)))
        : (negCap * tanhSafe(d / max(negCap, 1e-6)));
}

bool inGamutStrict(vec3 c) {
    return all(greaterThanEqual(c, vec3(0.0))) && all(lessThanEqual(c, vec3(1.0)));
}

vec3 gamutClipOKLabStrict(vec3 lab) {
    lab.x = clamp(lab.x, 0.0, 1.0);
    vec3 rgb = okLabToLinear(lab);
    if (inGamutStrict(rgb)) return rgb;
    float low = 0.0;
    float high = 1.0;
    for (int i = 0; i < 10; ++i) {
        float mid = 0.5 * (low + high);
        vec3 candidate = okLabToLinear(vec3(lab.x, lab.yz * mid));
        if (inGamutStrict(candidate)) low = mid;
        else high = mid;
    }
    return okLabToLinear(vec3(lab.x, lab.yz * low));
}

float srgbOetfScalar(float c) {
    c = clamp(c, 0.0, 1.0);
    return (c < 0.0031308) ? (12.92 * c) : (1.055 * pow(c, 1.0 / 2.4) - 0.055);
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 max0 = textureSize(uG0, 0) - 1;
    vec3 g0 = texelFetch(uG0, clamp(coord, ivec2(0), max0), 0).rgb;

    vec3 linearRgb;
    if (uVivid == 0) {
        linearRgb = g0;
    } else {
        float L = g0.x;
        vec2 ab = g0.yz;
        float C = length(ab);
        float h = atan(ab.y, ab.x + 1e-7);

        float hueD = abs(atan(sin(h - SKIN_H), cos(h - SKIN_H)));
        float skin = (1.0 - smoothstep(0.32, 0.78, hueD))
                   * smoothstep(0.02, 0.05, C) * (1.0 - smoothstep(0.14, 0.21, C))
                   * smoothstep(0.28, 0.44, L);

        float g1Up = expandL(uG1, coord);
        float g2Up = expandL(uG2, coord >> 1);
        float g3Up = expandL(uG3, coord >> 2);

        float b0 = L - g1Up;
        float b1 = g1Up - g2Up;
        float b2 = g2Up - g3Up;

        float daylight = 1.0 - clamp((0.42 - uLAvg) / 0.35, 0.0, 1.0);
        float shadowTail = 1.0 - smoothstep(0.025, 0.12, uL05);
        if (uPhotoParityV2 == 0) {
            float dL = remapBand(b0, mix(1.24, 1.56, daylight), 0.070, L, skin)
                     + remapBand(b1, mix(1.16, 1.34, daylight), 0.105, L, skin)
                     + remapBand(b2, 1.14, 0.150, L, skin);
            float gx = texelFetch(uG0, clamp(coord + ivec2(1,0), ivec2(0), max0), 0).x - texelFetch(uG0, clamp(coord - ivec2(1,0), ivec2(0), max0), 0).x;
            float gy = texelFetch(uG0, clamp(coord + ivec2(0,1), ivec2(0), max0), 0).x - texelFetch(uG0, clamp(coord - ivec2(0,1), ivec2(0), max0), 0).x;
            dL *= smoothstep(0.0025, 0.018, length(vec2(gx, gy)));

            // تعميق الظلال وإزالة الطبقة الرمادية الباهتة بدون طمس السواد
            float night = clamp((0.34 - uLAvg) / 0.30, 0.0, 1.0) * clamp((uIso - 100.0) / 900.0 + 0.35, 0.0, 1.0);
            float shadowDepth = -mix(0.048, 0.018, night) * (1.0 - 0.55 * shadowTail) * smoothstep(0.02, 0.14, L) * (1.0 - smoothstep(0.24, 0.46, L));
            // إبراز الميدتون بوضوح مع حماية الإضاءة العالية من الحرق
            float midPop = mix(0.018, 0.036, daylight) * smoothstep(0.42, 0.62, L) * (1.0 - smoothstep(0.76, 0.95, L));
            float Lout = clamp(L + dL + shadowDepth + midPop, 0.0, 1.0);

            // تشبع ذكي يعوض فقدان P3 ويحمي ألوان البشرة
            float neutralGuard = 1.0 - smoothstep(0.008, 0.035, C);
            float vib = 0.12 + 0.38 * (1.0 - smoothstep(0.14, 0.36, C));
            vib *= (1.0 - 0.82 * skin) * (1.0 - 0.96 * neutralGuard);
            vib *= (1.0 - smoothstep(0.89, 0.99, Lout));

            vec2 abOut = ab * (1.0 + vib);
            linearRgb = gamutCompress(okLabToLinear(vec3(Lout, abOut)));
        } else {
            float hueD = abs(atan(sin(h - SKIN_H), cos(h - SKIN_H)));
            float hueOffset = hueD / radians(24.0);
            float hueSkin = exp(-hueOffset * hueOffset);
            float cW = smoothstep(0.025, 0.05, C) * (1.0 - smoothstep(0.10, 0.145, C));
            float lW = smoothstep(0.34, 0.50, L) * (1.0 - smoothstep(0.93, 0.99, L));
            float skinV2 = hueSkin * cW * lW;

            float dL = remapBand(b0, mix(1.24, 1.56, daylight), 0.070, L, skinV2)
                     + remapBand(b1, mix(1.16, 1.34, daylight), 0.105, L, skinV2)
                     + remapBand(b2, 1.14, 0.150, L, skinV2);
            float gx = texelFetch(uG0, clamp(coord + ivec2(1,0), ivec2(0), max0), 0).x - texelFetch(uG0, clamp(coord - ivec2(1,0), ivec2(0), max0), 0).x;
            float gy = texelFetch(uG0, clamp(coord + ivec2(0,1), ivec2(0), max0), 0).x - texelFetch(uG0, clamp(coord - ivec2(0,1), ivec2(0), max0), 0).x;
            dL *= smoothstep(0.0025, 0.018, length(vec2(gx, gy)));

            float night = clamp((0.34 - uLAvg) / 0.30, 0.0, 1.0) * clamp((uIso - 100.0) / 900.0 + 0.35, 0.0, 1.0);
            float shadowDepth = -mix(0.048, 0.018, night) * (1.0 - 0.55 * shadowTail) * smoothstep(0.02, 0.14, L) * (1.0 - smoothstep(0.24, 0.46, L));
            float midPop = mix(0.018, 0.036, daylight) * smoothstep(0.42, 0.62, L) * (1.0 - smoothstep(0.76, 0.95, L));

            float pIn = srgbOetfScalar(clamp(L * L * L, 0.0, 1.0));
            float hiBlend = smoothstep(0.65, 0.88, pIn);
            float shBlend = 1.0 - smoothstep(0.10, 0.28, pIn);
            vec2 caps = mix(vec2(0.040, 0.028), vec2(0.012, 0.006), shBlend);
            caps = mix(caps, vec2(0.008, 0.012), hiBlend);
            caps = mix(caps, vec2(0.022, 0.012), skinV2);
            dL = smoothCap(dL, caps.x, caps.y);
            float Lout = clamp(L + dL + shadowDepth + midPop, 0.0, 1.0);

            float pOut = srgbOetfScalar(clamp(Lout * Lout * Lout, 0.0, 1.0));
            float hsGuard = smoothstep(0.03, 0.14, pOut) * (1.0 - smoothstep(0.84, 0.97, pOut));
            float neutralGuard = 1.0 - smoothstep(0.008, 0.035, C);
            float rawVib = (0.12 + 0.38 * (1.0 - smoothstep(0.14, 0.36, C))) * hsGuard * (1.0 - 0.96 * neutralGuard);
            float vib = rawVib * mix(1.0, 0.05, skinV2);
            linearRgb = gamutClipOKLabStrict(vec3(Lout, ab * (1.0 + vib)));
        }
    }

    float yLinear = dot(linearRgb, vec3(0.2126, 0.7152, 0.0722));
    float shoulderStart = mix(0.78, 0.66, smoothstep(0.72, 0.97, uL95));
    float shoulder = max(0.0, yLinear - shoulderStart);
    float shoulderSpan = 1.0 - shoulderStart;
    float mappedY = yLinear <= shoulderStart ? yLinear : shoulderStart + shoulderSpan * (1.0 - exp(-shoulder / max(shoulderSpan, 0.02)));
    linearRgb *= mappedY / max(yLinear, 1e-5);
    vec3 outSrgb = srgbOetf(linearRgb);
    float luma = dot(outSrgb, vec3(0.2126, 0.7152, 0.0722));
    float grad = length(vec2(dFdx(luma), dFdy(luma)));
    float smoothMask = 1.0 - smoothstep(0.004, 0.02, grad);
    float tpdf = ign(vec2(coord)) + ign(vec2(coord) + vec2(17.3, 29.1)) - 1.0;
    float amp = (uVivid == 1) ? 0.36 : 0.25;
    outSrgb = clamp(outSrgb + vec3(tpdf * amp * smoothMask / 255.0), 0.0, 1.0);

    fragColor = vec4(outSrgb, 1.0);
}
""".trimIndent()


/** FBO row coordinates already match the uploaded top-origin bitmap rows. */
internal fun glReadbackBitmapY(fboHeight: Int, glY: Int, rowInChunk: Int): Int {
    require(fboHeight > 0 && glY >= 0 && rowInChunk >= 0 && glY + rowInChunk < fboHeight)
    return glY + rowInChunk
}

/** Maps raw sensor pixel coordinates to the destination after EXIF 90/270 rotation. */
internal fun exifRotatedPixel(
    x: Int, y: Int, width: Int, height: Int, orientation: Int
): Pair<Int, Int> = when (orientation) {
    6 -> (height - 1 - y) to x       // ORIENTATION_ROTATE_90
    8 -> y to (width - 1 - x)        // ORIENTATION_ROTATE_270
    else -> x to y
}
