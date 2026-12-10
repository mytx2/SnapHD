package com.example.snaphq.video

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Arrays
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

enum class ColorPreset(val glMode: Int) {
    NATURAL(0),
    SNAPHD_VIVID(1)
}

enum class ShareMode {
    SAVE_ONLY,
    DIRECT_CHAT_SEND
}

enum class OutputTarget(val glTarget: Int) {
    STREAK_1080P(0),
    STORY_4K(1)
}

const val FPS_AUTO = 0

data class OptimizeOptions(
    val targetFps: Int = 60,
    val colorPreset: ColorPreset = ColorPreset.SNAPHD_VIVID,
    val shareMode: ShareMode = ShareMode.SAVE_ONLY,
    val outputTarget: OutputTarget = OutputTarget.STREAK_1080P
)

class VideoOptimizer(context: Context) {

    interface Callback {
        fun onProgress(percent: Int) {}
        fun onSuccess(savedUri: Uri)
        fun onError(exception: Exception)
    }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SnapHD-Optimizer")
    }

    fun optimize(sourceUri: Uri, callback: Callback) {
        optimize(sourceUri, OptimizeOptions(), callback)
    }

    fun optimize(sourceUri: Uri, options: OptimizeOptions, callback: Callback) {
        executor.execute {
            try {
                val session = TranscodeSession(appContext, sourceUri, options) { percent ->
                    mainHandler.post { callback.onProgress(percent) }
                }
                val savedUri = session.execute()
                val finalUris = Mp4Splitter.splitIfNeeded(appContext, savedUri)
                mainHandler.post { callback.onSuccess(finalUris.first()) }
            } catch (t: Throwable) {
                val error: Exception = if (t is Exception) t else RuntimeException(t)
                mainHandler.post { callback.onError(error) }
            }
        }
    }

    fun optimizeBatch(
        sourceUris: List<Uri>,
        options: OptimizeOptions = OptimizeOptions(),
        onProgress: (videoIndex: Int, total: Int, percent: Int) -> Unit = { _, _, _ -> },
        onItemError: (uri: Uri, error: Exception) -> Unit = { _, _ -> },
        onComplete: (outputs: List<Uri>, failedCount: Int) -> Unit = { _, _ -> }
    ) {
        if (sourceUris.isEmpty()) {
            onComplete(emptyList(), 0)
            return
        }
        executor.execute {
            val allOutputs = ArrayList<Uri>()
            var failedCount = 0
            val total = sourceUris.size

            for ((idx, sourceUri) in sourceUris.withIndex()) {
                val humanIndex = idx + 1
                try {
                    val session = TranscodeSession(appContext, sourceUri, options) { percent ->
                        mainHandler.post { onProgress(humanIndex, total, percent.coerceIn(0, 100)) }
                    }
                    val savedUri = session.execute()
                    val parts = Mp4Splitter.splitIfNeeded(appContext, savedUri)
                    allOutputs.addAll(parts)
                } catch (t: Throwable) {
                    failedCount++
                    val err: Exception = if (t is Exception) t else RuntimeException(t)
                    mainHandler.post { onItemError(sourceUri, err) }
                }
            }

            mainHandler.post {
                if (allOutputs.isNotEmpty() && options.shareMode == ShareMode.DIRECT_CHAT_SEND) {
                    try {
                        if (allOutputs.size == 1) {
                            shareToSnapchat(allOutputs.first())
                        } else {
                            shareMultipleToSnapchat(allOutputs)
                        }
                    } catch (_: Exception) {
                    }
                }
                onComplete(allOutputs.toList(), failedCount)
            }
        }
    }

    fun optimizeAndShareToSnapchat(
        sourceUri: Uri,
        options: OptimizeOptions = OptimizeOptions(),
        onProgress: (Int) -> Unit = {},
        onError: (Exception) -> Unit = {},
        onSuccess: (Uri) -> Unit = {}
    ) {
        optimizeBatch(
            sourceUris = listOf(sourceUri),
            options = options,
            onProgress = { _, _, percent -> onProgress.invoke(percent) },
            onItemError = { _, error -> onError.invoke(error) },
            onComplete = { outputs, _ ->
                if (outputs.isNotEmpty()) {
                    onSuccess.invoke(outputs.first())
                }
            }
        )
    }

    fun shareToSnapchat(videoUri: Uri) {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, videoUri)
            clipData = ClipData.newRawUri("SnapHD", videoUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage(SNAPCHAT_PACKAGE)
        }
        try {
            appContext.startActivity(sendIntent)
        } catch (e: ActivityNotFoundException) {
            val generic = Intent(sendIntent).apply { setPackage(null) }
            val chooser = Intent.createChooser(generic, "SnapHD").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(chooser)
        }
    }

    fun shareMultipleToSnapchat(videoUris: List<Uri>) {
        if (videoUris.isEmpty()) return
        if (videoUris.size == 1) {
            shareToSnapchat(videoUris.first())
            return
        }
        val list = ArrayList<Uri>(videoUris)
        val clip = ClipData.newRawUri("SnapHD", list.first()).apply {
            for (i in 1 until list.size) {
                addItem(ClipData.Item(list[i]))
            }
        }
        val sendIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "video/mp4"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, list)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage(SNAPCHAT_PACKAGE)
        }
        try {
            appContext.startActivity(sendIntent)
        } catch (e: ActivityNotFoundException) {
            val generic = Intent(sendIntent).apply { setPackage(null) }
            val chooser = Intent.createChooser(generic, "SnapHD").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(chooser)
        }
    }

    private companion object {
        const val SNAPCHAT_PACKAGE = "com.snapchat.android"
    }
}

private object Mp4FastStart {

    private const val MAX_FASTSTART_BYTES = 512L * 1024L * 1024L

    private data class AtomInfo(
        val type: String,
        val offset: Long,
        val size: Long,
        val headerSize: Int
    )

    fun relocateMoovIfNeeded(context: Context, uri: Uri) {
        val resolver = context.contentResolver
        var pfd: ParcelFileDescriptor? = null
        var tmpInput: File? = null
        var tmpOutput: File? = null
        try {
            pfd = resolver.openFileDescriptor(uri, "r") ?: return
            val totalSize = pfd.statSize
            if (totalSize <= 16L || totalSize > MAX_FASTSTART_BYTES) {
                pfd.close()
                pfd = null
                return
            }

            tmpInput = File.createTempFile("snaphd_fs_in_", ".mp4", context.cacheDir)
            FileInputStream(pfd.fileDescriptor).use { input ->
                FileOutputStream(tmpInput).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                    }
                }
            }
            pfd.close()
            pfd = null

            val atoms = ArrayList<AtomInfo>()
            RandomAccessFile(tmpInput, "r").use { raf ->
                var pos = 0L
                val fileLen = raf.length()
                val header = ByteArray(16)
                while (pos + 8L <= fileLen) {
                    raf.seek(pos)
                    raf.readFully(header, 0, 8)
                    val size32 = readUInt32(header, 0)
                    val type = String(header, 4, 4, Charsets.US_ASCII)
                    var hdrSize = 8
                    var boxSize = size32
                    if (size32 == 1L) {
                        if (pos + 16L > fileLen) break
                        raf.readFully(header, 8, 8)
                        boxSize = readInt64(header, 8)
                        hdrSize = 16
                    } else if (size32 == 0L) {
                        boxSize = fileLen - pos
                    }
                    if (boxSize < hdrSize.toLong() || pos + boxSize > fileLen) break
                    atoms.add(AtomInfo(type, pos, boxSize, hdrSize))
                    pos += boxSize
                }
            }

            val mdatIdx = atoms.indexOfFirst { it.type == "mdat" }
            val moovIdx = atoms.indexOfFirst { it.type == "moov" }
            if (mdatIdx < 0 || moovIdx < 0 || moovIdx < mdatIdx) return

            val moovAtom = atoms[moovIdx]
            if (moovAtom.size > 32L * 1024L * 1024L) return

            val moovBytes = ByteArray(moovAtom.size.toInt())
            RandomAccessFile(tmpInput, "r").use { raf ->
                raf.seek(moovAtom.offset)
                raf.readFully(moovBytes)
            }

            val delta = moovAtom.size
            if (!patchChunkOffsets(moovBytes, moovAtom.headerSize, moovBytes.size, delta)) {
                return
            }

            tmpOutput = File.createTempFile("snaphd_fs_out_", ".mp4", context.cacheDir)
            RandomAccessFile(tmpInput, "r").use { rafIn ->
                FileOutputStream(tmpOutput).use { out ->
                    for (atom in atoms) {
                        if (atom.type == "ftyp") {
                            copyRange(rafIn, out, atom.offset, atom.size)
                        }
                    }
                    out.write(moovBytes)
                    for (atom in atoms) {
                        if (atom.type == "ftyp" || atom.type == "moov") continue
                        copyRange(rafIn, out, atom.offset, atom.size)
                    }
                }
            }

            val outPfd = resolver.openFileDescriptor(uri, "rwt") ?: return
            outPfd.use { target ->
                FileInputStream(tmpOutput).use { input ->
                    FileOutputStream(target.fileDescriptor).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                        }
                        output.fd.sync()
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try { pfd?.close() } catch (_: Exception) {}
            try { tmpInput?.delete() } catch (_: Exception) {}
            try { tmpOutput?.delete() } catch (_: Exception) {}
        }
    }

    private fun copyRange(raf: RandomAccessFile, out: FileOutputStream, offset: Long, length: Long) {
        raf.seek(offset)
        val buf = ByteArray(64 * 1024)
        var remaining = length
        while (remaining > 0L) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val read = raf.read(buf, 0, toRead)
            if (read <= 0) break
            out.write(buf, 0, read)
            remaining -= read.toLong()
        }
    }

    private fun patchChunkOffsets(buf: ByteArray, start: Int, end: Int, delta: Long): Boolean {
        var pos = start
        while (pos + 8 <= end) {
            val size32 = readUInt32(buf, pos)
            val type = String(buf, pos + 4, 4, Charsets.US_ASCII)
            var hdrSize = 8
            var boxSize = size32
            if (size32 == 1L) {
                if (pos + 16 > end) return false
                boxSize = readInt64(buf, pos + 8)
                hdrSize = 16
            } else if (size32 == 0L) {
                boxSize = (end - pos).toLong()
            }
            if (boxSize < hdrSize.toLong() || pos + boxSize > end) return false
            val boxEnd = pos + boxSize.toInt()
            val bodyStart = pos + hdrSize
            when (type) {
                "trak", "mdia", "minf", "stbl", "edts", "udta", "meta" -> {
                    val containerStart = if (type == "meta") bodyStart + 4 else bodyStart
                    if (containerStart < boxEnd) {
                        if (!patchChunkOffsets(buf, containerStart, boxEnd, delta)) return false
                    }
                }
                "stco" -> {
                    if (bodyStart + 8 > boxEnd) return false
                    val count = readUInt32(buf, bodyStart + 4).toInt()
                    val tableStart = bodyStart + 8
                    if (tableStart + count * 4 > boxEnd) return false
                    for (i in 0 until count) {
                        val entryOff = tableStart + i * 4
                        val oldVal = readUInt32(buf, entryOff)
                        val newVal = oldVal + delta
                        if (newVal > 0xFFFF_FFFFL) return false
                        writeUInt32(buf, entryOff, newVal)
                    }
                }
                "co64" -> {
                    if (bodyStart + 8 > boxEnd) return false
                    val count = readUInt32(buf, bodyStart + 4).toInt()
                    val tableStart = bodyStart + 8
                    if (tableStart + count * 8 > boxEnd) return false
                    for (i in 0 until count) {
                        val entryOff = tableStart + i * 8
                        val oldVal = readInt64(buf, entryOff)
                        writeInt64(buf, entryOff, oldVal + delta)
                    }
                }
            }
            pos = boxEnd
        }
        return true
    }

    private fun readUInt32(buf: ByteArray, off: Int): Long {
        return ((buf[off].toLong() and 0xFFL) shl 24) or
            ((buf[off + 1].toLong() and 0xFFL) shl 16) or
            ((buf[off + 2].toLong() and 0xFFL) shl 8) or
            (buf[off + 3].toLong() and 0xFFL)
    }

    private fun writeUInt32(buf: ByteArray, off: Int, value: Long) {
        buf[off] = ((value ushr 24) and 0xFFL).toByte()
        buf[off + 1] = ((value ushr 16) and 0xFFL).toByte()
        buf[off + 2] = ((value ushr 8) and 0xFFL).toByte()
        buf[off + 3] = (value and 0xFFL).toByte()
    }

    private fun readInt64(buf: ByteArray, off: Int): Long {
        return ((buf[off].toLong() and 0xFFL) shl 56) or
            ((buf[off + 1].toLong() and 0xFFL) shl 48) or
            ((buf[off + 2].toLong() and 0xFFL) shl 40) or
            ((buf[off + 3].toLong() and 0xFFL) shl 32) or
            ((buf[off + 4].toLong() and 0xFFL) shl 24) or
            ((buf[off + 5].toLong() and 0xFFL) shl 16) or
            ((buf[off + 6].toLong() and 0xFFL) shl 8) or
            (buf[off + 7].toLong() and 0xFFL)
    }

    private fun writeInt64(buf: ByteArray, off: Int, value: Long) {
        buf[off] = ((value ushr 56) and 0xFFL).toByte()
        buf[off + 1] = ((value ushr 48) and 0xFFL).toByte()
        buf[off + 2] = ((value ushr 40) and 0xFFL).toByte()
        buf[off + 3] = ((value ushr 32) and 0xFFL).toByte()
        buf[off + 4] = ((value ushr 24) and 0xFFL).toByte()
        buf[off + 5] = ((value ushr 16) and 0xFFL).toByte()
        buf[off + 6] = ((value ushr 8) and 0xFFL).toByte()
        buf[off + 7] = (value and 0xFFL).toByte()
    }
}

private object Mp4Splitter {

    private const val MAX_SEGMENT_US = 59_000_000L
    private const val END_MARGIN_US = 250_000L

    fun splitIfNeeded(context: Context, inputUri: Uri, maxDurationUs: Long = MAX_SEGMENT_US): List<Uri> {
        val probe = MediaExtractor()
        val videoTrackIndex: Int
        val audioTrackIndex: Int
        val videoFormat: MediaFormat
        val audioFormat: MediaFormat?
        val durationUs: Long
        val keyframePtsUs = ArrayList<Long>()

        try {
            probe.setDataSource(context, inputUri, null)
            var vIdx = -1
            var aIdx = -1
            var vFmt: MediaFormat? = null
            var aFmt: MediaFormat? = null

            for (i in 0 until probe.trackCount) {
                val fmt = probe.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (vIdx < 0 && mime.startsWith("video/")) {
                    vIdx = i
                    vFmt = fmt
                } else if (aIdx < 0 && mime.startsWith("audio/")) {
                    aIdx = i
                    aFmt = fmt
                }
            }
            if (vIdx < 0 || vFmt == null) return listOf(inputUri)
            durationUs = if (vFmt.containsKey(MediaFormat.KEY_DURATION)) {
                vFmt.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }
            if (durationUs <= maxDurationUs) return listOf(inputUri)

            videoTrackIndex = vIdx
            audioTrackIndex = aIdx
            videoFormat = vFmt
            audioFormat = aFmt

            probe.selectTrack(videoTrackIndex)
            probe.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            while (true) {
                val pts = probe.sampleTime
                if (pts < 0L) break
                if ((probe.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    keyframePtsUs.add(pts)
                }
                if (!probe.advance()) break
            }
        } finally {
            try { probe.release() } catch (_: Exception) {}
        }

        if (keyframePtsUs.size <= 1) return listOf(inputUri)

        data class Part(val startUs: Long, val endUs: Long)
        val parts = ArrayList<Part>()
        var partStart = keyframePtsUs.first()
        while (partStart < durationUs) {
            val limitUs = partStart + maxDurationUs
            val nextKf = keyframePtsUs.firstOrNull { it > partStart }
            if (nextKf == null) {
                parts.add(Part(partStart, Long.MAX_VALUE))
                break
            }
            val endKf = if (nextKf > limitUs) {
                nextKf
            } else {
                keyframePtsUs.lastOrNull { it > partStart && it <= limitUs } ?: nextKf
            }
            if (endKf >= durationUs - 500_000L) {
                parts.add(Part(partStart, Long.MAX_VALUE))
                break
            }
            parts.add(Part(partStart, endKf))
            partStart = endKf
        }

        if (parts.size <= 1) return listOf(inputUri)

        val createdUris = ArrayList<Uri>()
        val stamp = System.currentTimeMillis()
        try {
            for ((idx, part) in parts.withIndex()) {
                val name = "SnapHD_${stamp}_part${idx + 1}.mp4"
                val partUri = writePart(
                    context, inputUri, videoTrackIndex, audioTrackIndex,
                    videoFormat, audioFormat, part.startUs, part.endUs, name, stamp + idx
                )
                Mp4FastStart.relocateMoovIfNeeded(context, partUri)
                createdUris.add(partUri)
            }
            try {
                context.contentResolver.delete(inputUri, null, null)
            } catch (_: Exception) {
            }
            return createdUris
        } catch (e: Exception) {
            for (uri in createdUris) {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            }
            throw e
        }
    }

    private fun writePart(
        context: Context,
        inputUri: Uri,
        videoTrackIndex: Int,
        audioTrackIndex: Int,
        videoFormat: MediaFormat,
        audioFormat: MediaFormat?,
        startUs: Long,
        endUs: Long,
        displayName: String,
        dateTakenMs: Long
    ): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.DATE_TAKEN, dateTakenMs)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/SnapHD")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore insert failed")

        val extractor = MediaExtractor()
        var pfd: ParcelFileDescriptor? = null
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(context, inputUri, null)
            extractor.selectTrack(videoTrackIndex)
            if (audioTrackIndex >= 0) extractor.selectTrack(audioTrackIndex)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            pfd = resolver.openFileDescriptor(uri, "rw") ?: throw IOException("openFileDescriptor failed")
            muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(0)
            val videoOut = muxer.addTrack(videoFormat)
            val audioOut = if (audioFormat != null && audioTrackIndex >= 0) muxer.addTrack(audioFormat) else -1
            muxer.start()

            val bufferInfo = MediaCodec.BufferInfo()
            val maxInput = if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                maxOf(videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE), 2 * 1024 * 1024)
            } else {
                4 * 1024 * 1024
            }
            val buffer = ByteBuffer.allocateDirect(maxInput)

            while (true) {
                val sampleTime = extractor.sampleTime
                if (sampleTime < 0L) break
                if (endUs != Long.MAX_VALUE && sampleTime >= endUs + END_MARGIN_US) break

                val trackIndex = extractor.sampleTrackIndex
                if (sampleTime < startUs || (endUs != Long.MAX_VALUE && sampleTime >= endUs)) {
                    if (!extractor.advance()) break
                    continue
                }

                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break

                val flags = extractor.sampleFlags
                val shiftedPts = sampleTime - startUs
                val isKey = (flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                bufferInfo.set(0, size, shiftedPts, if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)

                val outTrack = if (trackIndex == videoTrackIndex) videoOut else audioOut
                if (outTrack >= 0) {
                    muxer.writeSampleData(outTrack, buffer, bufferInfo)
                }
                if (!extractor.advance()) break
            }

            muxer.stop()
            muxer.release()
            muxer = null
            pfd.close()
            pfd = null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
            return uri
        } catch (e: Exception) {
            try { muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }
}

private data class StreamStats(
    val stepUs: Double,
    val srcFps: Double,
    val gridClean: Boolean,
    val pBitsP75: Double,
    val firstPtsUs: Long,
    val frames: Int
)

private object StreamScan {
    fun run(context: Context, uri: Uri, track: Int, maxSamples: Int = 3600): StreamStats? {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(context, uri, null)
            ex.selectTrack(track)
            ex.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val pts = LongArray(maxSamples)
            val pSz = IntArray(maxSamples)
            var n = 0
            var pn = 0
            while (n < maxSamples) {
                val sz = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) ex.sampleSize else 0L
                val t = ex.sampleTime
                if (sz < 0L || t < 0L) break
                pts[n++] = t
                if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) == 0 && sz > 0L) {
                    pSz[pn++] = sz.toInt()
                }
                if (!ex.advance()) break
            }
            if (n <= 8) return null
            Arrays.sort(pts, 0, n)

            val steps = LongArray(n - 1) { pts[it + 1] - pts[it] }
            val sorted = steps.copyOf().also { Arrays.sort(it) }
            val median = sorted[sorted.size / 2].toDouble().coerceAtLeast(1.0)
            var sum = 0.0
            var cnt = 0
            for (s in steps) {
                if (abs(s - median) <= 0.12 * median) {
                    sum += s
                    cnt++
                }
            }
            if (cnt == 0) return null
            val stepUs = sum / cnt
            val clean = cnt >= 0.9 * steps.size

            var p75 = 0.0
            if (pn > 0) {
                val ps = pSz.copyOf(pn).also { Arrays.sort(it) }
                p75 = ps[(pn * 3) / 4] * 8.0
            } else {
                p75 = 120_000.0
            }
            return StreamStats(stepUs, 1e6 / stepUs, clean, p75, pts[0], n)
        } catch (_: Exception) {
            return null
        } finally {
            try { ex.release() } catch (_: Exception) {}
        }
    }
}

private class TemporalProbe(private val n: Int = 16) {
    private val ring = ArrayList<FloatArray>(3)
    private val rhos = ArrayList<Float>()
    private val sads = ArrayList<Float>()
    private val lumas = ArrayList<Float>()

    class Result(val rho: Double, val luma: Double, val motion: Double, val sadMedian: Float)

    fun push(rgba: ByteArray) {
        val y = FloatArray(n * n) { (rgba[it * 4].toInt() and 0xFF) / 255f }
        var sum = 0f
        for (v in y) sum += v
        lumas += sum / y.size
        ring += y
        if (ring.size > 3) ring.removeAt(0)
        if (ring.size == 3) {
            val s01 = mad(ring[0], ring[1])
            val s12 = mad(ring[1], ring[2])
            val s02 = mad(ring[0], ring[2])
            if (s02 > 1e-4f) {
                rhos += (((s01 + s12) * 0.5f) / s02).coerceIn(0.5f, 1f)
                sads += (s01 + s12) * 0.5f
            }
        }
    }

    fun result(): Result {
        fun med(l: List<Float>) = if (l.isEmpty()) 0f else l.sorted()[l.size / 2]
        val sadMed = med(sads)
        return Result(
            rho = if (rhos.isEmpty()) 0.75 else med(rhos).toDouble(),
            luma = if (lumas.isEmpty()) 0.35 else med(lumas).toDouble(),
            motion = (sadMed / 0.04f).coerceIn(0f, 1f).toDouble(),
            sadMedian = sadMed
        )
    }

    private fun mad(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += abs(a[i] - b[i])
        return s / a.size
    }
}

private object FpsAuto {
    private const val VIDEO_BPS = 5_800_000.0
    private const val OUT_PIXELS = 1280.0 * 720.0
    private const val QP_PER_DOUBLE = 6.0
    private const val DROP_MIN_QP = 2.5
    private const val JUDDER_QP_MOT = 2.0
    private const val RES_EXP = 0.75
    private const val QUALITY_RELAX = 0.45
    private const val DARK_LUMA = 0.15
    private const val DARK_MAX_BIAS = 0.35

    fun codecFactorFor(mime: String?): Double {
        val m = mime?.lowercase(Locale.ROOT) ?: return 1.0
        return when {
            m.contains("hevc") || m.contains("h265") -> 1.0
            m.contains("avc") || m.contains("h264") -> 0.65
            m.contains("av01") || m.contains("av1") -> 1.15
            m.contains("vp9") -> 0.90
            else -> 1.0
        }
    }

    fun decide(
        stats: StreamStats,
        srcW: Int,
        srcH: Int,
        codecFactor: Double,
        probe: TemporalProbe.Result,
        targetBps: Double = VIDEO_BPS
    ): Int {
        if (stats.srcFps < 50.0) return 30
        if (!stats.gridClean) return 60

        val budget60 = targetBps / 60.0
        val budget30 = targetBps / 30.0

        val dark = if (probe.luma < DARK_LUMA) {
            1.0 + (DARK_LUMA - probe.luma) / DARK_LUMA * DARK_MAX_BIAS
        } else {
            1.0
        }
        val need60 = stats.pBitsP75 * codecFactor *
            (OUT_PIXELS / (srcW.toDouble() * srcH.toDouble()).coerceAtLeast(1.0)).pow(RES_EXP) *
            QUALITY_RELAX * dark

        val rho = probe.rho.coerceIn(0.5, 1.0)
        val need30 = need60 / rho

        val d60 = need60 / budget60
        val d30 = need30 / budget30
        val qp60 = QP_PER_DOUBLE * ln(max(d60, 1.0)) / ln(2.0)
        val qp30 = QP_PER_DOUBLE * ln(max(d30, 1.0)) / ln(2.0)
        val gain = qp60 - qp30

        val judderCost = DROP_MIN_QP + JUDDER_QP_MOT * probe.motion
        return if (gain > judderCost) 30 else 60
    }
}

private class FrameGrid2to1(
    private val basePtsUs: Long,
    private val stepUs: Double,
    private val phase: Int = 0
) {
    class Out(val keep: Boolean, val outPtsUs: Long, val isSecondOfPair: Boolean)

    private var lastSlot = Long.MIN_VALUE

    fun map(srcPtsUs: Long): Out {
        val n = Math.round((srcPtsUs - basePtsUs) / stepUs)
        val e = n - phase
        if (e < 0) return Out(false, -1L, false)
        val slot = Math.floorDiv(e, 2L)
        val second = (e and 1L) == 1L
        if (slot <= lastSlot) return Out(false, -1L, second)
        lastSlot = slot
        return Out(true, (slot * 2.0 * stepUs).toLong(), second)
    }
}

private data class AliasPass(val id: String, val reads: List<String>, val write: String)

private class FboAliasPlan private constructor(
    val slotOf: Map<String, Int>,
    val slotDims: List<IntArray>
) {
    companion object {
        fun build(
            passes: List<AliasPass>,
            dims: Map<String, IntArray>,
            pinned: Set<String> = emptySet()
        ): FboAliasPlan {
            val first = HashMap<String, Int>()
            val last = HashMap<String, Int>()
            passes.forEachIndexed { i, p ->
                require(p.write !in p.reads) { "feedback loop in pass " + p.id }
                if (p.write in dims) {
                    first.putIfAbsent(p.write, i)
                    last[p.write] = maxOf(last[p.write] ?: i, i)
                }
                for (r in p.reads) {
                    if (r in dims) last[r] = maxOf(last[r] ?: i, i)
                }
            }
            for (p in pinned) {
                if (p in dims) {
                    first.putIfAbsent(p, 0)
                    last[p] = Int.MAX_VALUE
                }
            }

            val order = first.keys.sortedWith(
                compareBy<String>({ first[it]!! }, { dims[it]!![0] * dims[it]!![1] })
            )
            val slotLast = ArrayList<Int>()
            val slotDims = ArrayList<IntArray>()
            val slotOf = HashMap<String, Int>()

            for (name in order) {
                val d = dims[name]!!
                val f = first[name]!!
                var best = -1
                for (s in slotDims.indices) {
                    if (slotDims[s][0] != d[0] || slotDims[s][1] != d[1]) continue
                    if (slotLast[s] >= f) continue
                    if (best < 0 || slotLast[s] > slotLast[best]) best = s
                }
                if (best < 0) {
                    best = slotDims.size
                    slotDims += d
                    slotLast += -1
                }
                slotLast[best] = last[name]!!
                slotOf[name] = best
            }
            return FboAliasPlan(slotOf, slotDims)
        }
    }
}

private class FboPool(private val plan: FboAliasPlan) {
    private val n = plan.slotDims.size
    private val tex = IntArray(n)
    private val fbo = IntArray(n)
    private val discard = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0)
    private var created = false

    fun create() {
        if (n == 0) return
        GLES30.glGenTextures(n, tex, 0)
        GLES30.glGenFramebuffers(n, fbo, 0)
        for (s in 0 until n) {
            val w = plan.slotDims[s][0]
            val h = plan.slotDims[s][1]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[s])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0,
                GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null
            )
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[s])
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, tex[s], 0
            )
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                Log.w("SnapHD-v8", "FBO fell back to RGBA8 for ${w}x${h}")
                GLES30.glTexImage2D(
                    GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
                )
                if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                    throw RuntimeException("FBO incomplete for ${w}x${h}")
                }
            }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        created = true
    }

    fun texOf(name: String): Int = tex[plan.slotOf[name]!!]

    fun fboOf(name: String): Int = fbo[plan.slotOf[name]!!]

    fun beginWrite(name: String) {
        val s = plan.slotOf[name]!!
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[s])
        GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, discard, 0)
        GLES30.glViewport(0, 0, plan.slotDims[s][0], plan.slotDims[s][1])
    }

    fun release() {
        if (!created) return
        try { GLES30.glDeleteFramebuffers(n, fbo, 0) } catch (_: Exception) {}
        try { GLES30.glDeleteTextures(n, tex, 0) } catch (_: Exception) {}
        created = false
    }
}

// NOTE: keep all GLSL ES 3.00 shaders ASCII-only (including comments) to avoid driver compile issues.
private val COLOR_VERTEX_SHADER = """
#version 300 es
uniform mat4 uMvpMatrix;
uniform mat4 uTexMatrix;
in vec4 aPosition;
in vec4 aTextureCoord;
out vec2 vTextureCoord;
void main() {
    gl_Position = uMvpMatrix * aPosition;
    vTextureCoord = (uTexMatrix * aTextureCoord).xy;
}
""".trimIndent()

private val SCREEN_VERTEX_SHADER = """
#version 300 es
in vec4 aPosition;
in vec4 aTextureCoord;
out vec2 vTexCoord;
void main() {
    gl_Position = aPosition;
    vTexCoord = aTextureCoord.xy;
}
""".trimIndent()

// Tiny 16x16 nearest probe for TemporalProbe (runs on first 9 frames in FPS_AUTO).
private val TEMPORAL_PROBE_SHADER = """
#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
in vec2 vTexCoord;
out vec4 o;
void main() {
    vec2 uv = (uTexMatrix * vec4(vTexCoord, 0.0, 1.0)).xy;
    vec3 c = texture(uTex, clamp(uv, 0.0, 1.0)).rgb;
    float y = dot(c, vec3(0.2126, 0.7152, 0.0722));
    o = vec4(y, y, y, 1.0);
}
""".trimIndent()

// Pass 0: External OES -> 2x2 downsample + C2 HDR->SDR + optional 2:1 motion-gated shutter blend -> Linear-Light BT.709 (G0).
private val PRE_SDR_FRAGMENT_SHADER = """
#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp int;

in vec2 vTextureCoord;
out vec4 fragColor;

uniform samplerExternalOES sTexture;
uniform sampler2D uHoldTex;
uniform int uHdrType;     // 0 = SDR, 1 = HDR10 PQ, 2 = HLG
uniform int uUseBlend;    // 0 = off, 1 = blend with uHoldTex
uniform vec2 uBlendTau;   // (1.5*sad, 4.0*sad)
uniform vec2 uTexelSize;
uniform float uDownRatio;
uniform vec2 uUvMin;
uniform vec2 uUvMax;

const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);
const mat3 BT2020_TO_709 = mat3(
   1.6605, -0.1246, -0.0182,
  -0.5876,  1.1329, -0.1006,
  -0.0728, -0.0083,  1.1187);

vec3 bt709ToLinear(vec3 c) {
    c = max(c, vec3(0.0));
    vec3 lo = c / 4.5;
    vec3 hi = pow((c + 0.099) / 1.099, vec3(1.0 / 0.45));
    return mix(lo, hi, greaterThanEqual(c, vec3(0.081)));
}

vec3 pqToLinear709(vec3 e) {
    const float m1 = 0.1593017578125;
    const float m2 = 78.84375;
    const float c1 = 0.8359375;
    const float c2 = 18.8515625;
    const float c3 = 18.6875;
    vec3 p = pow(max(e, vec3(0.0)), vec3(1.0 / m2));
    vec3 num = max(p - vec3(c1), vec3(0.0));
    vec3 den = max(vec3(c2) - c3 * p, vec3(1e-5));
    vec3 nits = 10000.0 * pow(num / den, vec3(1.0 / m1));
    return max(BT2020_TO_709 * (nits / 203.0), vec3(0.0));
}

vec3 hlgToLinear709(vec3 e) {
    const float a = 0.17883277;
    const float b = 0.28466892;
    const float c = 0.55991073;
    e = max(e, vec3(0.0));
    vec3 lo = e * e / 3.0;
    vec3 hi = (exp((e - vec3(c)) / a) + vec3(b)) / 12.0;
    vec3 s = mix(hi, lo, step(e, vec3(0.5)));
    float ys = dot(s, vec3(0.2627, 0.6780, 0.0593));
    vec3 nits = 1000.0 * pow(max(ys, 1e-4), 0.2) * s;
    return max(BT2020_TO_709 * (nits / 203.0), vec3(0.0));
}

float toneCurveC2(float x) {
    const float s = 0.85;
    const float m = 1.10;
    const float x0 = 0.10;
    const float y0 = 0.10 * (2.0 * 1.10 + 0.85) / 3.0;
    const float y1 = 0.80;
    const float x1 = x0 + (y1 - y0) / m;
    const float h = 0.96 - y1;
    x = max(x, 0.0);
    float a = (m - s) / x0;
    float xt = min(x, x0);
    float toe = xt * (s + xt * (a - a * xt / (3.0 * x0)));
    float u = max(m * (x - x1) / h, 0.0);
    float sh = h * u * inversesqrt(1.0 + u * u);
    float mid = y0 + m * (min(x, x1) - x0) + sh;
    return (x < x0) ? toe : mid;
}

float shoulderWeight(float x) {
    const float m = 1.10;
    const float x0 = 0.10;
    const float y0 = 0.10 * (2.0 * 1.10 + 0.85) / 3.0;
    const float x1 = x0 + (0.80 - y0) / m;
    const float h = 0.16;
    float u = max(m * (x - x1) / h, 0.0);
    float q = 1.0 + u * u;
    return 1.0 - 1.0 / (q * sqrt(q));
}

vec3 sampleExt(vec2 uv) {
    return texture(sTexture, clamp(uv, uUvMin, uUvMax)).rgb;
}

vec3 fetchLinearHdr(vec2 uv) {
    vec3 raw = sampleExt(uv);
    return (uHdrType == 1) ? pqToLinear709(raw) : hlgToLinear709(raw);
}

void main() {
    vec2 uv = clamp(vTextureCoord, uUvMin, uUvMax);
    vec3 outLin;
    if (uHdrType <= 0) {
        if (uDownRatio > 1.25) {
            vec2 o = uTexelSize * 0.5;
            outLin = (bt709ToLinear(sampleExt(uv + vec2(-o.x, -o.y)))
                    + bt709ToLinear(sampleExt(uv + vec2( o.x, -o.y)))
                    + bt709ToLinear(sampleExt(uv + vec2(-o.x,  o.y)))
                    + bt709ToLinear(sampleExt(uv + vec2( o.x,  o.y)))) * 0.25;
        } else {
            outLin = bt709ToLinear(sampleExt(uv));
        }
    } else {
        vec3 hdr;
        if (uDownRatio > 1.25) {
            vec2 o = uTexelSize * 0.5;
            hdr = (fetchLinearHdr(uv + vec2(-o.x, -o.y))
                 + fetchLinearHdr(uv + vec2( o.x, -o.y))
                 + fetchLinearHdr(uv + vec2(-o.x,  o.y))
                 + fetchLinearHdr(uv + vec2( o.x,  o.y))) * 0.25;
        } else {
            hdr = fetchLinearHdr(uv);
        }

        float L = max(dot(hdr, LUMA709), 1e-6);
        vec2 bd = uTexelSize * (uDownRatio > 1.25 ? 2.5 : 1.75);
        float B = (4.0 * L
                 + 2.0 * dot(fetchLinearHdr(uv + vec2( bd.x, 0.0)), LUMA709)
                 + 2.0 * dot(fetchLinearHdr(uv + vec2(-bd.x, 0.0)), LUMA709)
                 + 2.0 * dot(fetchLinearHdr(uv + vec2(0.0,  bd.y)), LUMA709)
                 + 2.0 * dot(fetchLinearHdr(uv + vec2(0.0, -bd.y)), LUMA709)) * (1.0 / 12.0);
        B = max(B, 1e-6);

        float TL = toneCurveC2(L);
        float TB = toneCurveC2(B);
        float w = shoulderWeight(min(L, B));
        float z = 8.0 * log2(L / B);
        float D = 0.90 * (1.0 - TB) * z * inversesqrt(1.0 + z * z);
        float Y = mix(TL, TB + D, w);

        vec3 o = hdr * (Y / L);
        o = mix(o, vec3(Y), 0.20 * w * w);
        float mx = max(o.r, max(o.g, o.b));
        float t = clamp((1.0 - Y) / max(mx - Y, 1e-5), 0.0, 1.0);
        outLin = mix(vec3(Y), o, t);
    }

    outLin = clamp(outLin, 0.0, 1.0);
    if (uUseBlend > 0) {
        ivec2 coord = ivec2(gl_FragCoord.xy);
        ivec2 maxH = textureSize(uHoldTex, 0) - 1;
        vec3 holdLin = texelFetch(uHoldTex, clamp(coord, ivec2(0), maxH), 0).rgb;
        float d = abs(sqrt(max(dot(outLin, LUMA709), 1e-5)) - sqrt(max(dot(holdLin, LUMA709), 1e-5)));
        float w = 0.5 * (1.0 - smoothstep(uBlendTau.x, uBlendTau.y, d));
        outLin = mix(outLin, holdLin, w);
    }
    fragColor = vec4(outLin, 1.0);
}
""".trimIndent()

// Separable 7-Tap Linear-Light Wiener Pre-Filter (STREAK_1080P SNAPHD_VIVID: G0 -> WTmp -> G0W).
private val WIENER_7TAP_SHADER = """
#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uSrcTex;
uniform sampler2D uOrigTex;
uniform ivec2 uAxis;     // (1, 0) for H-pass, (0, 1) for V-pass
uniform int uUseLimit;   // 0 = raw RGBA16F H-pass, 1 = headroom-limited V-pass
out vec4 fragColor;

const float W_C0 =  0.8555550;
const float W_C1 =  0.3685577;
const float W_C2 = -0.2020387;
const float W_C3 = -0.0942965;
const float W_ROOM_SOFT = 0.005;

vec3 limitDeltaWiener(vec3 delta, vec3 base) {
    vec3 room = mix(base, vec3(1.0) - base, greaterThanEqual(delta, vec3(0.0)));
    room = max(room, vec3(0.0)) + W_ROOM_SOFT;
    vec3 safe = max(room, vec3(1.0e-5));
    return sign(delta) * room * (1.0 - exp(-abs(delta) / safe));
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 maxCoord = textureSize(uSrcTex, 0) - 1;

    vec4 c0  = texelFetch(uSrcTex, clamp(coord,             ivec2(0), maxCoord), 0);
    vec3 cm1 = texelFetch(uSrcTex, clamp(coord -     uAxis, ivec2(0), maxCoord), 0).rgb;
    vec3 cp1 = texelFetch(uSrcTex, clamp(coord +     uAxis, ivec2(0), maxCoord), 0).rgb;
    vec3 cm2 = texelFetch(uSrcTex, clamp(coord - 2 * uAxis, ivec2(0), maxCoord), 0).rgb;
    vec3 cp2 = texelFetch(uSrcTex, clamp(coord + 2 * uAxis, ivec2(0), maxCoord), 0).rgb;
    vec3 cm3 = texelFetch(uSrcTex, clamp(coord - 3 * uAxis, ivec2(0), maxCoord), 0).rgb;
    vec3 cp3 = texelFetch(uSrcTex, clamp(coord + 3 * uAxis, ivec2(0), maxCoord), 0).rgb;

    vec3 filtered = W_C0 * c0.rgb
                  + W_C1 * (cm1 + cp1)
                  + W_C2 * (cm2 + cp2)
                  + W_C3 * (cm3 + cp3);

    if (uUseLimit > 0) {
        ivec2 maxOrig = textureSize(uOrigTex, 0) - 1;
        vec3 orig = clamp(texelFetch(uOrigTex, clamp(coord, ivec2(0), maxOrig), 0).rgb, 0.0, 1.0);
        filtered = clamp(orig + limitDeltaWiener(filtered - orig, orig), 0.0, 1.0);
    }

    fragColor = vec4(filtered, c0.a);
}
""".trimIndent()

// Pass 1: Separable 5-tap Burt-Adelson Reduce (G_k -> G_{k+1} via H then V) in RGBA16F.
private val PYR_REDUCE_SHADER = """
#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uSrcTex;
uniform ivec2 uAxis; // (1, 0) for H-pass, (0, 1) for V-pass
out vec4 fragColor;

void main() {
    ivec2 dstCoord = ivec2(gl_FragCoord.xy);
    ivec2 maxCoord = textureSize(uSrcTex, 0) - 1;
    ivec2 base = dstCoord * (ivec2(1) + uAxis);

    vec4 c0 = texelFetch(uSrcTex, clamp(base - 2 * uAxis, ivec2(0), maxCoord), 0);
    vec4 c1 = texelFetch(uSrcTex, clamp(base -     uAxis, ivec2(0), maxCoord), 0);
    vec4 c2 = texelFetch(uSrcTex, clamp(base,             ivec2(0), maxCoord), 0);
    vec4 c3 = texelFetch(uSrcTex, clamp(base +     uAxis, ivec2(0), maxCoord), 0);
    vec4 c4 = texelFetch(uSrcTex, clamp(base + 2 * uAxis, ivec2(0), maxCoord), 0);

    fragColor = 0.0625 * (c0 + c4) + 0.25 * (c1 + c3) + 0.375 * c2;
}
""".trimIndent()

// Pass 2: Exact Polyphase Laplacian Band Extraction (L_k = G_k - Expand(G_{k+1})) in RGBA16F.
private val PYR_LAPLACIAN_SHADER = """
#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uFineTex;
uniform sampler2D uCoarseTex;
out vec4 fragColor;

vec4 expandPolyphase(sampler2D coarseTex, ivec2 dstCoord) {
    ivec2 m = dstCoord >> 1;
    ivec2 p = dstCoord & 1;
    ivec2 maxC = textureSize(coarseTex, 0) - 1;

    vec3 wx = (p.x == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);
    vec3 wy = (p.y == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);

    vec4 acc = vec4(0.0);
    for (int ky = -1; ky <= 1; ++ky) {
        float wy_k = wy[ky + 1];
        if (wy_k == 0.0) continue;
        for (int kx = -1; kx <= 1; ++kx) {
            float wx_k = wx[kx + 1];
            if (wx_k == 0.0) continue;
            ivec2 sc = clamp(m + ivec2(kx, ky), ivec2(0), maxC);
            acc += (wx_k * wy_k) * texelFetch(coarseTex, sc, 0);
        }
    }
    return acc;
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 maxF = textureSize(uFineTex, 0) - 1;
    vec4 fine = texelFetch(uFineTex, clamp(coord, ivec2(0), maxF), 0);
    vec4 expanded = expandPolyphase(uCoarseTex, coord);
    fragColor = fine - expanded;
}
""".trimIndent()

// Pass 3: Chou-Li JND Dead-Zone Bandpass Local Laplacian + Flatness-Gated Inverse-SAO + Headroom Limiter.
private val PYR_RECON_BAND_SHADER = """
#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uLapTex;
uniform sampler2D uCoarseTex;
uniform sampler2D uL0Tex;
uniform sampler2D uG1Tex;

uniform float uGain;
uniform float uSigmaR;
uniform float uSaoLambda;
uniform float uSaoTau;
uniform float uNoiseFloor;
uniform float uHighClip;
uniform int uLevel; // 2 or 1

out vec4 fragColor;

const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);
const float K_JND_SCALE = 0.45;
const float K_EPS = 2.0e-4;
const float K_ROOM_SOFT = 0.02;
const float P3_FLAT_LO = 0.35;
const float P3_FLAT_HI = 1.40;
const float P3_CORE = 0.02;
const float P3_SAO_FLAT = 0.35;

float lumaPerc(vec3 linRgb) {
    return sqrt(max(dot(linRgb, LUMA709), 1e-5));
}

float jndLuma(float L) {
    L = clamp(L, 0.0, 1.0);
    float dark = 0.0667 * (1.0 - sqrt(L / 0.498)) + 0.0118;
    float bright = 0.0234 * (L - 0.498) + 0.0118;
    return mix(dark, bright, step(0.498, L));
}

float jndThreshold(float neighbourhoodLuma) {
    return K_JND_SCALE * jndLuma(neighbourhoodLuma);
}

float flatnessOf(float sigma, float T, float lo, float hi) {
    return 1.0 - smoothstep(lo * T, hi * T, sigma);
}

float deadZoneWeight(float mag, float T, float flatK) {
    float teff = T * flatK + K_EPS;
    return smoothstep(0.4 * teff, 1.6 * teff, mag);
}

float limitDelta(float delta, float base) {
    float room = (delta >= 0.0) ? (1.0 - base) : base;
    room = max(room, 0.0) + K_ROOM_SOFT;
    return sign(delta) * room * (1.0 - exp(-abs(delta) / room));
}

vec3 expandPolyphase(sampler2D tex, ivec2 dstCoord) {
    ivec2 m = dstCoord >> 1;
    ivec2 p = dstCoord & 1;
    ivec2 maxC = textureSize(tex, 0) - 1;
    vec3 wx = (p.x == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);
    vec3 wy = (p.y == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);

    vec3 acc = vec3(0.0);
    for (int ky = -1; ky <= 1; ++ky) {
        float wy_k = wy[ky + 1];
        if (wy_k == 0.0) continue;
        for (int kx = -1; kx <= 1; ++kx) {
            float wx_k = wx[kx + 1];
            if (wx_k == 0.0) continue;
            acc += (wx_k * wy_k) * texelFetch(tex, clamp(m + ivec2(kx, ky), ivec2(0), maxC), 0).rgb;
        }
    }
    return acc;
}

float eoCurvature(float c, float a, float b) {
    float dp = a - c;
    float dm = b - c;
    return (dp * dm > 0.0) ? (-sign(dp) * min(abs(dp), abs(dm))) : 0.0;
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 maxL = textureSize(uLapTex, 0) - 1;
    vec4 lap = texelFetch(uLapTex, clamp(coord, ivec2(0), maxL), 0);
    float d = dot(lap.rgb, LUMA709);

    ivec2 g1Coord = (uLevel == 2) ? (coord << 1) : coord;
    ivec2 maxG1 = textureSize(uG1Tex, 0) - 1;

    float yC = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord, ivec2(0), maxG1), 0).rgb);
    float yL = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2(-1,  0), ivec2(0), maxG1), 0).rgb);
    float yR = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2( 1,  0), ivec2(0), maxG1), 0).rgb);
    float yU = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2( 0, -1), ivec2(0), maxG1), 0).rgb);
    float yD = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2( 0,  1), ivec2(0), maxG1), 0).rgb);

    float meanY = (yC + yL + yR + yU + yD) * 0.2;
    vec4 dv = vec4(yL, yR, yU, yD) - meanY;
    float dc = yC - meanY;
    float sigma = sqrt((dot(dv, dv) + dc * dc) * 0.2);

    float T = jndThreshold(meanY);
    float flatK = flatnessOf(sigma, T, P3_FLAT_LO, P3_FLAT_HI);

    ivec2 l0Coord = g1Coord << 1;
    ivec2 maxL0 = textureSize(uL0Tex, 0) - 1;
    float d0 = abs(dot(texelFetch(uL0Tex, clamp(l0Coord, ivec2(0), maxL0), 0).rgb, LUMA709));

    float bitThrottle = 1.0 / (1.0 + (d0 / max(uHighClip, 1e-5)) * (d0 / max(uHighClip, 1e-5)));
    float lumMask = smoothstep(0.02, 0.14, yC) * smoothstep(0.98, 0.82, yC);
    float rdoMask = bitThrottle * lumMask;

    float u = abs(d) / max(uSigmaR, 1e-5);
    float phi = (u < 1.0) ? (1.0 - u * u) * (1.0 - u * u) : 0.0;

    // Convert linear-light Laplacian magnitude to perceptual domain for Chou-Li JND dead-zone gating.
    float dPerc = abs(d) / max(2.0 * yC, 0.05);
    float w = deadZoneWeight(dPerc, T, flatK);
    float g = mix(-P3_CORE, uGain * rdoMask * phi, w);

    vec3 base = expandPolyphase(uCoarseTex, coord);
    vec3 recon = base + lap.rgb;
    float yBase = clamp(dot(recon, LUMA709), 0.0, 1.0);
    float addLuma = limitDelta(d * g, yBase);

    if (uLevel == 1 && uSaoLambda > 0.0) {
        float yUL = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2(-1, -1), ivec2(0), maxG1), 0).rgb);
        float yDR = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2( 1,  1), ivec2(0), maxG1), 0).rgb);
        float yUR = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2( 1, -1), ivec2(0), maxG1), 0).rgb);
        float yDL = lumaPerc(texelFetch(uG1Tex, clamp(g1Coord + ivec2(-1,  1), ivec2(0), maxG1), 0).rgb);
        float k = 0.25 * (
            eoCurvature(yC, yL, yR) + eoCurvature(yC, yU, yD) +
            eoCurvature(yC, yUL, yDR) + eoCurvature(yC, yUR, yDL)
        );
        float isao = clamp(k, -uSaoTau, uSaoTau);
        float saoDelta = 2.0 * yC * uSaoLambda * rdoMask * mix(1.0, P3_SAO_FLAT, flatK) * isao;
        addLuma += limitDelta(saoDelta, clamp(yBase + addLuma, 0.0, 1.0));
    }

    fragColor = vec4(recon + vec3(addLuma), lap.a);
}
""".trimIndent()

// Pass 4: R0 Reconstruct + Chou-Li JND Micro-Contrast + Multiplicative Shadow Recovery + Gamut-Aware HK OKLab Vibrancy.
private val CLARITY_GRADE_SHADER = """
#version 300 es
precision highp float;
precision highp int;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D uL0Tex;
uniform sampler2D uR1Tex;
uniform vec2 uTexelSize;
uniform float uGain0;
uniform float uSigmaR0;
uniform float uNoiseFloor;
uniform float uMicroContrast;
uniform float uVibrancy;
uniform float uShadowLift;

const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);
const float K_JND_SCALE = 0.45;
const float K_EPS = 2.0e-4;
const float K_ROOM_SOFT = 0.02;
const float P4_FLAT_LO = 0.60;
const float P4_FLAT_HI = 2.20;
const float P4_CORE = 0.02;
const float K_SHADOW_MC = 0.08;
const float K_MAX_DC = 0.052;
const float K_HK_GAIN = 0.52;

float jndLuma(float L) {
    L = clamp(L, 0.0, 1.0);
    float dark = 0.0667 * (1.0 - sqrt(L / 0.498)) + 0.0118;
    float bright = 0.0234 * (L - 0.498) + 0.0118;
    return mix(dark, bright, step(0.498, L));
}

float jndThreshold(float neighbourhoodLuma) {
    return K_JND_SCALE * jndLuma(neighbourhoodLuma);
}

float flatnessOf(float sigma, float T, float lo, float hi) {
    return 1.0 - smoothstep(lo * T, hi * T, sigma);
}

float deadZoneWeight(float mag, float T, float flatK) {
    float teff = T * flatK + K_EPS;
    return smoothstep(0.4 * teff, 1.6 * teff, mag);
}

float limitDelta(float delta, float base) {
    float room = (delta >= 0.0) ? (1.0 - base) : base;
    room = max(room, 0.0) + K_ROOM_SOFT;
    return sign(delta) * room * (1.0 - exp(-abs(delta) / room));
}

float shadowWindow(float Lb) {
    return smoothstep(0.03, 0.12, Lb) * (1.0 - smoothstep(0.18, 0.45, Lb));
}

float adaptiveLumaGrade(float L, float lumaBlur, float sigma, float microContrast, float shadowLift) {
    float win = shadowWindow(lumaBlur);
    float T = jndThreshold(lumaBlur);
    float flatK = flatnessOf(sigma, T, P4_FLAT_LO, P4_FLAT_HI);

    float detail = L - lumaBlur;
    float w = deadZoneWeight(abs(detail), T, flatK);

    float midMask = 4.0 * L * (1.0 - L);
    float mcGain = microContrast * midMask + K_SHADOW_MC * win;
    float g = mix(-P4_CORE, mcGain, w);

    float sCurve = 0.22 * L * (1.0 - L) * (L - 0.45);
    float lift = shadowLift * win * smoothstep(0.02, 0.07, L);
    float dY = detail * g + L * lift + sCurve;
    return clamp(L + limitDelta(dY, L), 0.0, 1.0);
}

vec3 expandPolyphase(sampler2D tex, ivec2 dstCoord) {
    ivec2 m = dstCoord >> 1;
    ivec2 p = dstCoord & 1;
    ivec2 maxC = textureSize(tex, 0) - 1;
    vec3 wx = (p.x == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);
    vec3 wy = (p.y == 0) ? vec3(0.125, 0.750, 0.125) : vec3(0.0, 0.500, 0.500);

    vec3 acc = vec3(0.0);
    for (int ky = -1; ky <= 1; ++ky) {
        float wy_k = wy[ky + 1];
        if (wy_k == 0.0) continue;
        for (int kx = -1; kx <= 1; ++kx) {
            float wx_k = wx[kx + 1];
            if (wx_k == 0.0) continue;
            acc += (wx_k * wy_k) * texelFetch(tex, clamp(m + ivec2(kx, ky), ivec2(0), maxC), 0).rgb;
        }
    }
    return acc;
}

float lumaGamAt(ivec2 c, ivec2 max0) {
    vec3 baseN = expandPolyphase(uR1Tex, c);
    vec3 l0N = texelFetch(uL0Tex, clamp(c, ivec2(0), max0), 0).rgb;
    float yLin = clamp(dot(baseN + l0N, LUMA709), 0.0, 1.0);
    return pow(max(yLin, 1.0e-5), 1.0 / 2.2);
}

vec3 sgnCbrt(vec3 v) {
    return sign(v) * pow(abs(v), vec3(1.0 / 3.0));
}

vec3 linearToOKLab(vec3 c) {
    float l = 0.4122214708 * c.r + 0.5363325363 * c.g + 0.0514459929 * c.b;
    float m = 0.2119034982 * c.r + 0.6806995451 * c.g + 0.1073969566 * c.b;
    float s = 0.0883024619 * c.r + 0.2817188376 * c.g + 0.6299787005 * c.b;
    vec3 lms_ = sgnCbrt(vec3(l, m, s));
    return vec3(
        0.2104542553 * lms_.x + 0.7936177850 * lms_.y - 0.0040720468 * lms_.z,
        1.9779984951 * lms_.x - 2.4285922050 * lms_.y + 0.4505937099 * lms_.z,
        0.0259040371 * lms_.x + 0.7827717662 * lms_.y - 0.8086757660 * lms_.z
    );
}

vec3 okLabToLinear(vec3 lab) {
    float l_ = lab.x + 0.3963377774 * lab.y + 0.2158037573 * lab.z;
    float m_ = lab.x - 0.1055613458 * lab.y - 0.0638541728 * lab.z;
    float s_ = lab.x - 0.0894841775 * lab.y - 1.2914855480 * lab.z;
    float l = l_ * l_ * l_;
    float m = m_ * m_ * m_;
    float s = s_ * s_ * s_;
    return vec3(
         4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
        -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
        -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s
    );
}

float skinWeight(vec3 lab) {
    float C = length(lab.yz);
    float cosH = dot(lab.yz / max(C, 1.0e-5), vec2(0.5736, 0.8192));
    float hue = smoothstep(0.78, 0.94, cosH);
    float chr = smoothstep(0.025, 0.05, C) * (1.0 - smoothstep(0.14, 0.20, C));
    float lit = smoothstep(0.30, 0.45, lab.x) * (1.0 - smoothstep(0.92, 0.98, lab.x));
    return hue * chr * lit;
}

float gamutClipScaleOKLab(vec3 lab) {
    vec3 rgb = okLabToLinear(lab);
    if (all(greaterThanEqual(rgb, vec3(0.0))) && all(lessThanEqual(rgb, vec3(1.0)))) {
        return 1.0;
    }
    float lo = 0.0;
    float hi = 1.0;
    for (int i = 0; i < 4; ++i) {
        float mid = 0.5 * (lo + hi);
        vec3 testRGB = okLabToLinear(vec3(lab.x, lab.y * mid, lab.z * mid));
        bool inGamut = all(greaterThanEqual(testRGB, vec3(0.0))) && all(lessThanEqual(testRGB, vec3(1.0)));
        if (inGamut) lo = mid; else hi = mid;
    }
    return lo;
}

vec3 gamutClipOKLab(vec3 lab) {
    float s = gamutClipScaleOKLab(lab);
    return clamp(okLabToLinear(vec3(lab.x, lab.y * s, lab.z * s)), 0.0, 1.0);
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 max0 = textureSize(uL0Tex, 0) - 1;
    vec4 l0 = texelFetch(uL0Tex, clamp(coord, ivec2(0), max0), 0);
    vec3 base = expandPolyphase(uR1Tex, coord);

    float d0 = dot(l0.rgb, LUMA709);
    float yPerc = sqrt(max(dot(base, LUMA709), 1.0e-5));
    float noiseGate = smoothstep(uNoiseFloor, 2.5 * uNoiseFloor, abs(d0));
    float lumMask = smoothstep(0.03, 0.15, yPerc) * smoothstep(0.97, 0.80, yPerc);
    float u = abs(d0) / max(uSigmaR0, 1.0e-5);
    float phi = (u < 1.0) ? (1.0 - u * u) * (1.0 - u * u) : 0.0;
    float add0 = limitDelta(d0 * uGain0 * noiseGate * lumMask * phi, clamp(dot(base + l0.rgb, LUMA709), 0.0, 1.0));

    vec3 rgbLin = clamp(base + l0.rgb + vec3(add0), 0.0, 1.0);

    vec3 rgbGam = pow(max(rgbLin, vec3(1.0e-5)), vec3(1.0 / 2.2));
    float L = dot(rgbGam, LUMA709);
    float lumaBlur = pow(max(dot(base, LUMA709), 1.0e-5), 1.0 / 2.2);

    float cL = lumaGamAt(coord + ivec2(-1,  0), max0);
    float cR = lumaGamAt(coord + ivec2( 1,  0), max0);
    float cU = lumaGamAt(coord + ivec2( 0, -1), max0);
    float cD = lumaGamAt(coord + ivec2( 0,  1), max0);
    float mean = (L + cL + cR + cU + cD) * 0.2;
    vec4 dv = vec4(cL, cR, cU, cD) - mean;
    float dc = L - mean;
    float sigma = sqrt((dot(dv, dv) + dc * dc) * 0.2);

    float L2 = adaptiveLumaGrade(L, lumaBlur, sigma, uMicroContrast, uShadowLift);
    rgbGam = clamp(rgbGam + vec3(L2 - L), 0.0, 1.0);
    rgbLin = pow(max(rgbGam, vec3(1.0e-5)), vec3(2.2));

    if (uVibrancy > 0.0) {
        vec3 lab = linearToOKLab(rgbLin);
        float C = length(lab.yz);
        float neutral = smoothstep(0.015, 0.05, C);
        float lowSat = 1.0 - smoothstep(0.05, 0.26, C);
        float lumaM = smoothstep(0.12, 0.30, lab.x) * (1.0 - smoothstep(0.88, 0.97, lab.x));
        float skinKeep = 1.0 - 0.90 * skinWeight(lab);
        float gain = uVibrancy * neutral * lowSat * lumaM * skinKeep;
        float dC = min(C * gain, K_MAX_DC);
        float scale = (C + dC) / max(C, 1.0e-5);

        float cosY = dot(lab.yz / max(C, 1.0e-5), vec2(-0.338, 0.941));
        float yellowKeep = 1.0 - 0.75 * smoothstep(0.55, 0.92, cosY);
        float darkKeep = smoothstep(0.18, 0.36, lab.x);
        float chromaWeight = smoothstep(0.02, 0.12, C) * skinKeep * yellowKeep * darkKeep;
        float hkGain = K_HK_GAIN;

        vec2 abBoost = lab.yz * scale;
        vec3 labTrial = vec3(max(lab.x - hkGain * dC * chromaWeight, 0.02), abBoost);
        vec3 rgbTrial = okLabToLinear(labTrial);
        if (all(greaterThanEqual(rgbTrial, vec3(0.0))) && all(lessThanEqual(rgbTrial, vec3(1.0)))) {
            rgbLin = rgbTrial;
        } else {
            float clipS = gamutClipScaleOKLab(labTrial);
            float dCeff = max((C + dC) * clipS - C, 0.0);
            lab.x = max(lab.x - hkGain * dCeff * chromaWeight, 0.02);
            lab.yz = abBoost;
            rgbLin = gamutClipOKLab(lab);
        }
    }

    fragColor = vec4(clamp(rgbLin, 0.0, 1.0), 1.0);
}
""".trimIndent()

// Pass 5: 3x3 Patch SSIM + YCoCg Variance Clipping Temporal Stabilizer (RGBA16F).
private val TEMPORAL_SSIM_SHADER = """
#version 300 es
precision highp float;
precision highp int;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D uCurrentFrame;
uniform sampler2D uHistoryFrame;
uniform float uMinAlpha;
uniform float uVarianceGamma;
uniform float uHistoryValid;

float getLuma(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

vec3 rgbToYCoCg(vec3 c) {
    return vec3(
         0.25 * c.r + 0.5 * c.g + 0.25 * c.b,
         0.50 * c.r             - 0.50 * c.b,
        -0.25 * c.r + 0.5 * c.g - 0.25 * c.b
    );
}

vec3 yCoCgToRgb(vec3 ycc) {
    float tmp = ycc.x - ycc.z;
    return vec3(tmp + ycc.y, ycc.x + ycc.z, tmp - ycc.y);
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 maxCoord = textureSize(uCurrentFrame, 0) - 1;
    vec3 currCenter = texelFetch(uCurrentFrame, clamp(coord, ivec2(0), maxCoord), 0).rgb;

    if (uHistoryValid < 0.5) {
        fragColor = vec4(max(currCenter, vec3(0.0)), 1.0);
        return;
    }

    vec3 histCenter = texelFetch(uHistoryFrame, clamp(coord, ivec2(0), maxCoord), 0).rgb;

    float sumX = 0.0, sumY = 0.0;
    float sumXX = 0.0, sumYY = 0.0, sumXY = 0.0;
    float sad = 0.0;
    vec3 m1 = vec3(0.0);
    vec3 m2 = vec3(0.0);

    for (int j = -1; j <= 1; ++j) {
        for (int i = -1; i <= 1; ++i) {
            ivec2 sc = clamp(coord + ivec2(i, j), ivec2(0), maxCoord);
            vec3 c = texelFetch(uCurrentFrame, sc, 0).rgb;
            vec3 h = texelFetch(uHistoryFrame, sc, 0).rgb;

            float lx = getLuma(c);
            float ly = getLuma(h);

            sumX  += lx;
            sumY  += ly;
            sumXX += lx * lx;
            sumYY += ly * ly;
            sumXY += lx * ly;
            sad   += abs(lx - ly);

            vec3 ycc = rgbToYCoCg(c);
            m1 += ycc;
            m2 += ycc * ycc;
        }
    }

    const float invN = 1.0 / 9.0;
    float muX = sumX * invN;
    float muY = sumY * invN;
    float varX = max(0.0, sumXX * invN - muX * muX);
    float varY = max(0.0, sumYY * invN - muY * muY);
    float covXY = sumXY * invN - muX * muY;
    sad *= invN;

    const float C1 = 0.0001;
    const float C2 = 0.0009;
    float ssim = ((2.0 * muX * muY + C1) * (2.0 * covXY + C2)) /
                 ((muX * muX + muY * muY + C1) * (varX + varY + C2));

    vec3 muC = m1 * invN;
    vec3 sigmaC = sqrt(max(vec3(0.0), m2 * invN - muC * muC));
    vec3 boxMin = muC - uVarianceGamma * sigmaC;
    vec3 boxMax = muC + uVarianceGamma * sigmaC;

    vec3 histYCC = clamp(rgbToYCoCg(histCenter), boxMin, boxMax);
    vec3 clippedHist = yCoCgToRgb(histYCC);

    float ssimWeight = smoothstep(0.75, 0.96, ssim);
    float sadWeight  = 1.0 - smoothstep(0.015, 0.06, sad);
    float staticConf = ssimWeight * sadWeight;

    float alpha = mix(1.0, uMinAlpha, staticConf);
    vec3 outColor = mix(clippedHist, currCenter, alpha);
    fragColor = vec4(max(outColor, vec3(0.0)), 1.0);
}
""".trimIndent()

// Pass 6: Linear BT.709 -> BT.709 OETF + 1-sample TPDF IGN +-0.50 LSB Monochrome Dither -> FBO 0.
private val BLIT_OETF_DITHER_SHADER = """
#version 300 es
precision highp float;
precision highp int;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D sTex;
uniform float uFrame;

vec3 linearToBt709(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    vec3 lo = 4.5 * c;
    vec3 hi = 1.099 * pow(c, vec3(0.45)) - 0.099;
    return mix(lo, hi, greaterThanEqual(c, vec3(0.018)));
}

float ign(vec2 p) {
    float f = mod(uFrame, 64.0) * 5.588238;
    return fract(52.9829189 * fract(dot(p + vec2(f), vec2(0.06711056, 0.00583715))));
}

float triRemap(float u) {
    float s = 2.0 * u - 1.0;
    return sign(s) * (1.0 - sqrt(max(0.0, 1.0 - abs(s))));
}

void main() {
    ivec2 coord = ivec2(gl_FragCoord.xy);
    ivec2 maxCoord = textureSize(sTex, 0) - 1;
    vec3 lin = texelFetch(sTex, clamp(coord, ivec2(0), maxCoord), 0).rgb;
    vec3 col = linearToBt709(lin);
    float d = 0.50 * triRemap(ign(vec2(coord)));
    col = clamp(col + vec3(d / 255.0), 0.0, 1.0);
    fragColor = vec4(col, 1.0);
}
""".trimIndent()

private object GlUtil {

    fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val program = GLES20.glCreateProgram()
        if (program == 0) throw RuntimeException("glCreateProgram failed")
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw RuntimeException("Program link failed: $log")
        }
        return program
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) throw RuntimeException("glCreateShader failed")
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw RuntimeException("Shader compile failed: $log")
        }
        return shader
    }

    fun createFloatBuffer(values: FloatArray): FloatBuffer {
        val buffer = ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        buffer.put(values)
        buffer.position(0)
        return buffer
    }
}

private interface AudioSource {
    val format: MediaFormat
    val startUs: Long
    fun skipBefore(targetUs: Long)
    fun peekPtsUs(): Long
    fun writeNext(muxer: MediaMuxer, trackIndex: Int, timeBaseUs: Long): Boolean
    fun release()
}

private class EncodedSample(val data: ByteArray, val ptsUs: Long, val flags: Int)

private class PassthroughAudioSource(context: Context, uri: Uri, trackIndex: Int) : AudioSource {

    private val extractor = MediaExtractor()
    private val buffer: ByteBuffer
    private val bufferInfo = MediaCodec.BufferInfo()
    override val format: MediaFormat
    override val startUs: Long

    init {
        extractor.setDataSource(context, uri, null)
        format = extractor.getTrackFormat(trackIndex)
        extractor.selectTrack(trackIndex)
        startUs = extractor.sampleTime.coerceAtLeast(0L)
        val declared = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
        } else {
            0
        }
        buffer = ByteBuffer.allocate(maxOf(declared, 512 * 1024))
    }

    override fun skipBefore(targetUs: Long) {
        if (targetUs > 0L) {
            extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        }
        while (true) {
            val pts = extractor.sampleTime
            if (pts < 0L || pts >= targetUs) return
            if (!extractor.advance()) return
        }
    }

    override fun peekPtsUs(): Long = extractor.sampleTime

    override fun writeNext(muxer: MediaMuxer, trackIndex: Int, timeBaseUs: Long): Boolean {
        while (true) {
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) return false
            val rawPts = extractor.sampleTime
            val sampleFlags = extractor.sampleFlags
            extractor.advance()
            val ptsUs = rawPts - timeBaseUs
            if (ptsUs < 0L) continue
            val flags = if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                MediaCodec.BUFFER_FLAG_KEY_FRAME
            } else {
                0
            }
            bufferInfo.set(0, size, ptsUs, flags)
            muxer.writeSampleData(trackIndex, buffer, bufferInfo)
            return true
        }
    }

    override fun release() {
        try {
            extractor.release()
        } catch (_: Exception) {
        }
    }
}

private class BufferedAudioSource(
    override val format: MediaFormat,
    override val startUs: Long,
    private val samples: List<EncodedSample>
) : AudioSource {

    private var index = 0
    private val bufferInfo = MediaCodec.BufferInfo()

    override fun skipBefore(targetUs: Long) {
        while (index < samples.size && samples[index].ptsUs < targetUs) {
            index++
        }
    }

    override fun peekPtsUs(): Long = if (index < samples.size) samples[index].ptsUs else -1L

    override fun writeNext(muxer: MediaMuxer, trackIndex: Int, timeBaseUs: Long): Boolean {
        while (index < samples.size) {
            val sample = samples[index]
            index++
            val ptsUs = sample.ptsUs - timeBaseUs
            if (ptsUs < 0L) continue
            bufferInfo.set(0, sample.data.size, ptsUs, sample.flags)
            muxer.writeSampleData(trackIndex, ByteBuffer.wrap(sample.data), bufferInfo)
            return true
        }
        return false
    }

    override fun release() {}
}

private class LinearResampler(inRate: Int, outRate: Int) {

    private val step = inRate.toDouble() / outRate.toDouble()
    private var nextPos = 0.0
    private var base = 0L
    private var prevL = 0f
    private var prevR = 0f

    fun process(input: ShortArray, frames: Int): ShortArray {
        if (frames <= 0) return ShortArray(0)
        val out = ShortArray(((frames / step).toInt() + 4) * 2)
        var n = 0
        while (true) {
            val i0 = floor(nextPos).toLong()
            if (i0 + 1 > base + frames - 1) break
            if (n + 2 > out.size) break
            val frac = (nextPos - i0).toFloat()
            val aL: Float
            val aR: Float
            if (i0 < base) {
                aL = prevL
                aR = prevR
            } else {
                val idx = (i0 - base).toInt() * 2
                aL = input[idx].toFloat()
                aR = input[idx + 1].toFloat()
            }
            val bIdx = (i0 + 1 - base).toInt() * 2
            val bL = input[bIdx].toFloat()
            val bR = input[bIdx + 1].toFloat()
            out[n++] = (aL + (bL - aL) * frac).toInt().toShort()
            out[n++] = (aR + (bR - aR) * frac).toInt().toShort()
            nextPos += step
        }
        prevL = input[(frames - 1) * 2].toFloat()
        prevR = input[(frames - 1) * 2 + 1].toFloat()
        base += frames
        return out.copyOf(n)
    }
}

private class StereoAacTranscoder(
    private val context: Context,
    private val uri: Uri,
    private val trackIndex: Int
) {

    private companion object {
        const val TIMEOUT_US = 10_000L
        const val OUT_SAMPLE_RATE = 48_000
        const val OUT_CHANNELS = 2
        const val OUT_BIT_RATE = 192_000
        const val MAX_WAIT_LOOPS = 1_000
        const val DOWNMIX_ROW_SUM = 1.45f
    }

    private val samples = ArrayList<EncodedSample>()
    private val encoderInfo = MediaCodec.BufferInfo()
    private var encoder: MediaCodec? = null
    private var encoderOutputFormat: MediaFormat? = null
    private var basePtsUs = -1L
    private var framesFed = 0L

    fun transcode(): BufferedAudioSource? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            extractor.selectTrack(trackIndex)
            val inFormat = extractor.getTrackFormat(trackIndex)
            val mime = inFormat.getString(MediaFormat.KEY_MIME) ?: return null
            val firstSampleUs = extractor.sampleTime.coerceAtLeast(0L)

            var channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var sampleRate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var pcmFloat = false
            var matrix = buildDownmixMatrix(channels)
            var resampler: LinearResampler? =
                if (sampleRate != OUT_SAMPLE_RATE) LinearResampler(sampleRate, OUT_SAMPLE_RATE) else null

            val dec = MediaCodec.createDecoderByType(mime)
            decoder = dec
            dec.configure(inFormat, null, null, 0)
            dec.start()

            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder = enc
            val encFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, OUT_SAMPLE_RATE, OUT_CHANNELS
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, OUT_BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65_536)
            }
            enc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var idleLoops = 0

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(inBuf, 0)
                        if (size < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = dec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFormat = dec.outputFormat
                    if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    pcmFloat = outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    matrix = buildDownmixMatrix(channels)
                    resampler = if (sampleRate != OUT_SAMPLE_RATE) {
                        LinearResampler(sampleRate, OUT_SAMPLE_RATE)
                    } else {
                        null
                    }
                } else if (outIdx >= 0) {
                    idleLoops = 0
                    if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val outBuf = dec.getOutputBuffer(outIdx)
                        if (outBuf != null) {
                            if (basePtsUs < 0L) basePtsUs = maxOf(info.presentationTimeUs, 0L)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val pcm = convertToStereoPcm(outBuf, info.size, channels, pcmFloat, matrix, resampler)
                            feedEncoder(enc, pcm)
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (inputDone) {
                        idleLoops++
                        if (idleLoops > MAX_WAIT_LOOPS) throw IllegalStateException("Audio decoder stalled")
                    }
                }
                drainEncoder(enc, 0L)
            }

            queueEncoderEndOfStream(enc)
            var waitLoops = 0
            while (!drainEncoder(enc, TIMEOUT_US)) {
                waitLoops++
                if (waitLoops > MAX_WAIT_LOOPS) throw IllegalStateException("Audio encoder did not finish")
            }

            val finalFormat = encoderOutputFormat
            if (finalFormat == null || samples.isEmpty()) return null
            val startUs = if (basePtsUs >= 0L) basePtsUs else firstSampleUs
            return BufferedAudioSource(finalFormat, startUs, samples)
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun feedEncoder(enc: MediaCodec, pcm: ByteArray) {
        var offset = 0
        var spins = 0
        while (offset < pcm.size) {
            val idx = enc.dequeueInputBuffer(TIMEOUT_US)
            if (idx < 0) {
                drainEncoder(enc, 0L)
                spins++
                if (spins > MAX_WAIT_LOOPS) throw IllegalStateException("Audio encoder input stalled")
                continue
            }
            spins = 0
            val buf = enc.getInputBuffer(idx)!!
            buf.clear()
            var chunk = minOf(buf.remaining(), pcm.size - offset)
            chunk -= chunk % 4
            if (chunk <= 0) {
                enc.queueInputBuffer(idx, 0, 0, 0L, 0)
                break
            }
            buf.put(pcm, offset, chunk)
            val ptsUs = basePtsUs + framesFed * 1_000_000L / OUT_SAMPLE_RATE
            enc.queueInputBuffer(idx, 0, chunk, ptsUs, 0)
            framesFed += (chunk / 4).toLong()
            offset += chunk
        }
    }

    private fun queueEncoderEndOfStream(enc: MediaCodec) {
        var spins = 0
        val endPtsUs = maxOf(basePtsUs, 0L) + framesFed * 1_000_000L / OUT_SAMPLE_RATE
        while (true) {
            val idx = enc.dequeueInputBuffer(TIMEOUT_US)
            if (idx >= 0) {
                enc.queueInputBuffer(idx, 0, 0, endPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                return
            }
            drainEncoder(enc, 0L)
            spins++
            if (spins > MAX_WAIT_LOOPS) throw IllegalStateException("Audio encoder end-of-stream stalled")
        }
    }

    private fun drainEncoder(enc: MediaCodec, timeoutUs: Long): Boolean {
        while (true) {
            val idx = enc.dequeueOutputBuffer(encoderInfo, timeoutUs)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return false
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                encoderOutputFormat = enc.outputFormat
            } else if (idx >= 0) {
                val data = enc.getOutputBuffer(idx)
                val isConfig = (encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (data != null && encoderInfo.size > 0 && !isConfig) {
                    data.position(encoderInfo.offset)
                    data.limit(encoderInfo.offset + encoderInfo.size)
                    val bytes = ByteArray(encoderInfo.size)
                    data.get(bytes)
                    samples.add(
                        EncodedSample(
                            bytes,
                            encoderInfo.presentationTimeUs,
                            encoderInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME
                        )
                    )
                }
                val eos = (encoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                enc.releaseOutputBuffer(idx, false)
                if (eos) return true
            }
        }
    }

    private fun convertToStereoPcm(
        buf: ByteBuffer,
        size: Int,
        channels: Int,
        pcmFloat: Boolean,
        matrix: Array<FloatArray>,
        resampler: LinearResampler?
    ): ByteArray {
        buf.order(ByteOrder.nativeOrder())
        val shorts: ShortArray
        if (pcmFloat) {
            val floats = FloatArray(size / 4)
            buf.asFloatBuffer().get(floats)
            shorts = ShortArray(floats.size) { i ->
                (floats[i] * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
            }
        } else {
            shorts = ShortArray(size / 2)
            buf.asShortBuffer().get(shorts)
        }

        val ch = maxOf(channels, 1)
        val frames = shorts.size / ch
        val stereo = ShortArray(frames * 2)
        if (ch == 2) {
            System.arraycopy(shorts, 0, stereo, 0, frames * 2)
        } else {
            val left = matrix[0]
            val right = matrix[1]
            for (f in 0 until frames) {
                var sl = 0f
                var sr = 0f
                val base = f * ch
                for (c in 0 until ch) {
                    val s = shorts[base + c].toFloat()
                    sl += s * left[c]
                    sr += s * right[c]
                }
                stereo[f * 2] = sl.coerceIn(-32768f, 32767f).toInt().toShort()
                stereo[f * 2 + 1] = sr.coerceIn(-32768f, 32767f).toInt().toShort()
            }
        }

        val finalSamples = resampler?.process(stereo, frames) ?: stereo
        val bytes = ByteBuffer.allocate(finalSamples.size * 2).order(ByteOrder.nativeOrder())
        bytes.asShortBuffer().put(finalSamples)
        return bytes.array()
    }

    private fun buildDownmixMatrix(channels: Int): Array<FloatArray> {
        val ch = maxOf(channels, 1)
        val left = FloatArray(ch)
        val right = FloatArray(ch)
        val c = 0.7071f
        when (ch) {
            1 -> { left[0] = 1f; right[0] = 1f }
            2 -> { left[0] = 1f; right[1] = 1f }
            3 -> { left[0] = 1f; right[1] = 1f; left[2] = c; right[2] = c }
            4 -> { left[0] = 1f; right[1] = 1f; left[2] = c; right[3] = c }
            5 -> { left[0] = 1f; right[1] = 1f; left[2] = c; right[2] = c; left[3] = c; right[4] = c }
            6 -> { left[0] = 1f; right[1] = 1f; left[2] = c; right[2] = c; left[4] = c; right[5] = c }
            8 -> { left[0] = 1f; right[1] = 1f; left[2] = c; right[2] = c; left[4] = c; right[5] = c; left[6] = c; right[7] = c }
            else -> {
                for (i in 0 until ch) {
                    if (i % 2 == 0) left[i] = 1f else right[i] = 1f
                }
            }
        }
        if (ch > 2) {
            val sumL = left.sum()
            val sumR = right.sum()
            for (i in 0 until ch) {
                if (sumL > 0f) left[i] = left[i] / sumL * DOWNMIX_ROW_SUM
                if (sumR > 0f) right[i] = right[i] / sumR * DOWNMIX_ROW_SUM
            }
        }
        return arrayOf(left, right)
    }
}

private class TranscodeSession(
    private val context: Context,
    private val sourceUri: Uri,
    private val options: OptimizeOptions,
    private val onProgress: (Int) -> Unit
) {

    private companion object {
        const val TAG = "SnapHD-v8"
        const val TIMEOUT_US = 10_000L
        const val MAX_IDLE_LOOPS = 1_000
        const val FRAME_WAIT_SECONDS = 5L
        const val EGL_RECORDABLE_ANDROID = 0x3142
        const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
        const val NS_PER_SECOND = 1_000_000_000L
        const val PROBE_SIZE = 16
        const val PROBE_FRAMES = 9
        val QUALCOMM_HINTS = listOf("qti", "qcom", "c2.qti", "omx.qcom")
    }

    private var videoExtractor: MediaExtractor? = null
    private var videoTrackInSource = -1
    private var audioTrackInSource = -1
    private lateinit var inputVideoFormat: MediaFormat
    private var audioSource: AudioSource? = null
    private var videoStartUs = 0L
    private var durationUs = 0L
    private var hdrType = 0
    private var lastReportedPercent = -2

    private var streamStats: StreamStats? = null
    private var frameGrid2to1: FrameGrid2to1? = null
    private var useDropBlend = false
    private var holdValid = false
    private var blendTauX = 0.01f
    private var blendTauY = 0.03f

    private var codedWidth = 1080
    private var codedHeight = 1920
    private var outWidth = 1080
    private var outHeight = 1920
    private var w1 = 540
    private var h1 = 960
    private var w2 = 270
    private var h2 = 480
    private var w3 = 135
    private var h3 = 240
    private var outFps = 60
    private var bitRate = 22_000_000
    private var timeBaseUs = 0L
    private var gridOriginUs = -1L
    private var lastFrameUs = Long.MIN_VALUE
    private var emittedFrames = 0L
    private var lastVideoPtsUs = Long.MIN_VALUE
    private var loggedReorder = false
    private val mvpMatrix = FloatArray(16)
    private val texMatrix = FloatArray(16)

    private var uvMinX = 0f
    private var uvMinY = 0f
    private var uvMaxX = 1f
    private var uvMaxY = 1f
    private val uvTmpIn = FloatArray(4)
    private val uvTmpA = FloatArray(4)
    private val uvTmpB = FloatArray(4)

    private var outputUri: Uri? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var muxer: MediaMuxer? = null
    private var muxerStarted = false
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1

    private var decoder: MediaCodec? = null
    private var encoder: MediaCodec? = null
    private val encoderInfo = MediaCodec.BufferInfo()
    private var encoderInputSurface: Surface? = null
    private var decoderSurface: Surface? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var frameThread: HandlerThread? = null
    private val frameSignal = Semaphore(0)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var eglDummySurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var probeProgram = 0
    private var preSdrProgram = 0
    private var wienerProgram = 0
    private var pyrReduceProgram = 0
    private var pyrLapProgram = 0
    private var pyrReconProgram = 0
    private var clarityGradeProgram = 0
    private var temporalSsimProgram = 0
    private var blitProgram = 0

    private var oesTextureId = 0
    private var probeFbo = 0
    private var probeTex = 0
    private var fboPool: FboPool? = null
    private var pingIdx = 0
    private var hasPrevFrame = false

    private var prPosLoc = 0
    private var prTexLoc = 0
    private var prSamplerLoc = 0
    private var prTexMatLoc = 0

    private var pPositionLoc = 0
    private var pTexCoordLoc = 0
    private var pMvpLoc = 0
    private var pTexLoc = 0
    private var pSamplerLoc = 0
    private var pHoldLoc = 0
    private var pHdrTypeLoc = 0
    private var pUseBlendLoc = 0
    private var pBlendTauLoc = 0
    private var pTexelSizeLoc = 0
    private var pDownRatioLoc = 0
    private var pUvMinLoc = 0
    private var pUvMaxLoc = 0

    private var wPosLoc = 0
    private var wTexLoc = 0
    private var wSrcLoc = 0
    private var wOrigLoc = 0
    private var wAxisLoc = 0
    private var wLimitLoc = 0

    private var redPosLoc = 0
    private var redTexLoc = 0
    private var redSrcLoc = 0
    private var redAxisLoc = 0

    private var lapPosLoc = 0
    private var lapTexLoc = 0
    private var lapFineLoc = 0
    private var lapCoarseLoc = 0

    private var recPosLoc = 0
    private var recTexLoc = 0
    private var recLapLoc = 0
    private var recCoarseLoc = 0
    private var recL0Loc = 0
    private var recG1Loc = 0
    private var recGainLoc = 0
    private var recSigmaLoc = 0
    private var recSaoLamLoc = 0
    private var recSaoTauLoc = 0
    private var recNoiseLoc = 0
    private var recClipLoc = 0
    private var recLevelLoc = 0

    private var cgPosLoc = 0
    private var cgTexLoc = 0
    private var cgL0Loc = 0
    private var cgR1Loc = 0
    private var cgTexelLoc = 0
    private var cgGain0Loc = 0
    private var cgSigma0Loc = 0
    private var cgNoiseLoc = 0
    private var cgMicroLoc = 0
    private var cgVibLoc = 0
    private var cgShadowLoc = 0

    private var tsPosLoc = 0
    private var tsTexLoc = 0
    private var tsCurrLoc = 0
    private var tsHistLoc = 0
    private var tsMinAlphaLoc = 0
    private var tsGammaLoc = 0
    private var tsValidLoc = 0

    private var bPositionLoc = 0
    private var bTexCoordLoc = 0
    private var bTexLoc = 0
    private var bFrameLoc = 0

    private val quadVertices = GlUtil.createFloatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val quadTexCoords = GlUtil.createFloatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

    fun execute(): Uri {
        var succeeded = false
        try {
            openSource()
            setupEglContextOnly()
            setupDecoderSurface()
            createDecoder()
            resolveAdaptiveFps()
            prepareAudio()
            createOutput()
            createEncoder()
            attachEncoderEglSurface()
            setupGlProgramsAndPool()
            runDecodeLoop()
            val savedUri = finishOutput()
            Mp4FastStart.relocateMoovIfNeeded(context, savedUri)
            succeeded = true
            onProgress(100)
            return savedUri
        } finally {
            releaseAll()
            if (!succeeded) discardOutput()
        }
    }

    private fun roundTo8(value: Int): Int {
        return (((value + 4) / 8) * 8).coerceAtLeast(16)
    }

    private fun openSource() {
        val extractor = MediaExtractor()
        videoExtractor = extractor
        extractor.setDataSource(context, sourceUri, null)

        var videoTrack = -1
        var audioTrack = -1
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (videoTrack < 0 && mime.startsWith("video/")) {
                videoTrack = i
            } else if (audioTrack < 0 && mime.startsWith("audio/")) {
                audioTrack = i
            }
        }
        if (videoTrack < 0) throw IllegalArgumentException("No video track found in the selected file")
        videoTrackInSource = videoTrack
        audioTrackInSource = audioTrack
        extractor.selectTrack(videoTrack)

        val format = extractor.getTrackFormat(videoTrack)
        inputVideoFormat = format

        val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
            format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
        } else {
            0
        }
        hdrType = when (transfer) {
            MediaFormat.COLOR_TRANSFER_ST2084 -> 1
            MediaFormat.COLOR_TRANSFER_HLG -> 2
            else -> 0
        }

        val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
            ((format.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
        } else {
            0
        }
        codedWidth = format.getInteger(MediaFormat.KEY_WIDTH)
        codedHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
        val swap = rotation == 90 || rotation == 270
        val displayWidth = if (swap) codedHeight else codedWidth
        val displayHeight = if (swap) codedWidth else codedHeight

        val is4kTarget = options.outputTarget == OutputTarget.STORY_4K
        val maxLong = if (is4kTarget) 3840f else 1920f
        val maxShort = if (is4kTarget) 2160f else 1080f

        if (displayWidth > displayHeight) {
            val scale = minOf(1f, maxLong / displayWidth.toFloat(), maxShort / displayHeight.toFloat())
            outWidth = roundTo8((displayWidth * scale).roundToInt())
            outHeight = roundTo8((displayHeight * scale).roundToInt())
        } else if (displayHeight > displayWidth) {
            val scale = minOf(1f, maxShort / displayWidth.toFloat(), maxLong / displayHeight.toFloat())
            outWidth = roundTo8((displayWidth * scale).roundToInt())
            outHeight = roundTo8((displayHeight * scale).roundToInt())
        } else {
            val side = roundTo8(minOf(displayWidth, maxShort.toInt()))
            outWidth = side
            outHeight = side
        }

        w1 = ((outWidth + 1) / 2).coerceAtLeast(1)
        h1 = ((outHeight + 1) / 2).coerceAtLeast(1)
        w2 = ((w1 + 1) / 2).coerceAtLeast(1)
        h2 = ((h1 + 1) / 2).coerceAtLeast(1)
        w3 = ((w2 + 1) / 2).coerceAtLeast(1)
        h3 = ((h2 + 1) / 2).coerceAtLeast(1)

        Matrix.setIdentityM(mvpMatrix, 0)
        Matrix.setIdentityM(texMatrix, 0)

        videoStartUs = extractor.sampleTime.coerceAtLeast(0L)
        durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
        streamStats = StreamScan.run(context, sourceUri, videoTrack)
    }

    private fun resolveAdaptiveFps() {
        val stats = streamStats
        val isStoryTarget = options.outputTarget == OutputTarget.STORY_4K

        if (options.targetFps > FPS_AUTO) {
            outFps = if (options.targetFps >= 60) 60 else 30
        } else if (stats == null) {
            outFps = 60
        } else if (stats.srcFps < 50.0) {
            outFps = 30
        } else if (!stats.gridClean) {
            outFps = 60
        } else {
            val probeResult = runTemporalProbe()

            if (hdrType > 0) {
                try {
                    val of = decoder?.outputFormat
                    if (of != null && of.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                        hdrType = when (of.getInteger(MediaFormat.KEY_COLOR_TRANSFER)) {
                            MediaFormat.COLOR_TRANSFER_ST2084 -> 1
                            MediaFormat.COLOR_TRANSFER_HLG -> 2
                            else -> 0
                        }
                    }
                } catch (_: Exception) {
                }
            }

            val codecFactor = FpsAuto.codecFactorFor(inputVideoFormat.getString(MediaFormat.KEY_MIME))
            val targetBps = if (isStoryTarget) 40_000_000.0 else 5_800_000.0
            outFps = FpsAuto.decide(stats, codedWidth, codedHeight, codecFactor, probeResult, targetBps)
            if (outFps == 30 && probeResult.luma < 0.18) {
                useDropBlend = true
                blendTauX = maxOf(0.01f, 1.5f * probeResult.sadMedian)
                blendTauY = maxOf(0.03f, 4.0f * probeResult.sadMedian)
            }
        }

        if (outFps == 30 && stats != null && stats.srcFps >= 50.0 && stats.gridClean) {
            frameGrid2to1 = FrameGrid2to1(stats.firstPtsUs, stats.stepUs)
        }

        bitRate = if (isStoryTarget) {
            if (outFps == 60) 40_000_000 else 28_000_000
        } else {
            if (outFps == 60) 22_000_000 else 14_000_000
        }
    }

    private fun runTemporalProbe(): TemporalProbe.Result {
        val probe = TemporalProbe(PROBE_SIZE)
        val dec = decoder ?: return probe.result()
        val ex = videoExtractor ?: return probe.result()

        val prog = GlUtil.createProgram(SCREEN_VERTEX_SHADER, TEMPORAL_PROBE_SHADER)
        probeProgram = prog
        prPosLoc = GLES20.glGetAttribLocation(prog, "aPosition")
        prTexLoc = GLES20.glGetAttribLocation(prog, "aTextureCoord")
        prSamplerLoc = GLES20.glGetUniformLocation(prog, "uTex")
        prTexMatLoc = GLES20.glGetUniformLocation(prog, "uTexMatrix")

        val fboArr = IntArray(1)
        val texArr = IntArray(1)
        GLES30.glGenTextures(1, texArr, 0)
        probeTex = texArr[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, probeTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, PROBE_SIZE, PROBE_SIZE, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )
        GLES30.glGenFramebuffers(1, fboArr, 0)
        probeFbo = fboArr[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, probeFbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, probeTex, 0
        )

        val pixelBuf = ByteBuffer.allocateDirect(PROBE_SIZE * PROBE_SIZE * 4).order(ByteOrder.nativeOrder())
        val rgba = ByteArray(PROBE_SIZE * PROBE_SIZE * 4)
        val info = MediaCodec.BufferInfo()
        var decoded = 0
        var inputDone = false
        var idle = 0

        try {
            while (decoded < PROBE_FRAMES && idle < 200) {
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)!!
                        val sz = ex.readSampleData(inBuf, 0)
                        if (sz < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, sz, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val outIdx = dec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIdx >= 0) {
                    idle = 0
                    val render = info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    if (render) {
                        frameSignal.drainPermits()
                        dec.releaseOutputBuffer(outIdx, true)
                        awaitFrame()
                        val st = surfaceTexture!!
                        st.updateTexImage()
                        st.getTransformMatrix(texMatrix)

                        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, probeFbo)
                        GLES30.glViewport(0, 0, PROBE_SIZE, PROBE_SIZE)
                        GLES20.glUseProgram(prog)
                        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
                        GLES20.glUniform1i(prSamplerLoc, 0)
                        GLES20.glUniformMatrix4fv(prTexMatLoc, 1, false, texMatrix, 0)
                        drawQuad(prPosLoc, prTexLoc)

                        pixelBuf.clear()
                        GLES30.glReadPixels(0, 0, PROBE_SIZE, PROBE_SIZE, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixelBuf)
                        pixelBuf.rewind()
                        pixelBuf.get(rgba)
                        probe.push(rgba)
                        decoded++
                    } else {
                        dec.releaseOutputBuffer(outIdx, false)
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    idle++
                }
            }
        } catch (_: Exception) {
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
            if (probeFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(probeFbo), 0); probeFbo = 0 }
            if (probeTex != 0) { GLES30.glDeleteTextures(1, intArrayOf(probeTex), 0); probeTex = 0 }
            if (probeProgram != 0) { GLES20.glDeleteProgram(probeProgram); probeProgram = 0 }
            try {
                dec.flush()
                ex.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                frameSignal.drainPermits()
            } catch (_: Exception) {
            }
        }
        return probe.result()
    }

    private fun prepareAudio() {
        val track = audioTrackInSource
        if (track < 0) return
        val format = videoExtractor!!.getTrackFormat(track)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
        val channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        } else {
            2
        }
        val sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
            format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        } else {
            48_000
        }
        val aacProfile = if (format.containsKey(MediaFormat.KEY_AAC_PROFILE)) {
            format.getInteger(MediaFormat.KEY_AAC_PROFILE)
        } else {
            MediaCodecInfo.CodecProfileLevel.AACObjectLC
        }
        val needsTranscode = !mime.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true) ||
            channels != 2 ||
            sampleRate != 48_000 ||
            aacProfile != MediaCodecInfo.CodecProfileLevel.AACObjectLC

        audioSource = if (needsTranscode) {
            StereoAacTranscoder(context, sourceUri, track).transcode()
        } else {
            PassthroughAudioSource(context, sourceUri, track)
        }
    }

    private fun createOutput() {
        val now = System.currentTimeMillis()
        val resolver = context.contentResolver
        val prefix = if (options.outputTarget == OutputTarget.STORY_4K) "SnapHD_Story" else "SnapHD"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "${prefix}_$now.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.DATE_TAKEN, now)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/SnapHD")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val collection: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val uri = resolver.insert(collection, values)
            ?: throw IllegalStateException("MediaStore insert failed")
        outputUri = uri
        val pfd = resolver.openFileDescriptor(uri, "rw")
            ?: throw IllegalStateException("Cannot open the output file")
        outputPfd = pfd
        val mux = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        mux.setOrientationHint(0)
        muxer = mux
    }

    private fun startMuxer(videoOutputFormat: MediaFormat) {
        Log.i(TAG, "encoder output format: $videoOutputFormat")
        if (muxerStarted) throw IllegalStateException("Encoder output format changed twice")
        val mux = muxer!!
        videoTrackIndex = mux.addTrack(videoOutputFormat)
        val audio = audioSource
        if (audio != null) audioTrackIndex = mux.addTrack(audio.format)
        mux.start()
        muxerStarted = true
    }

    private fun writeAudioUpTo(limitUs: Long) {
        val audio = audioSource ?: return
        val mux = muxer ?: return
        if (!muxerStarted || audioTrackIndex < 0) return
        while (true) {
            val pts = audio.peekPtsUs()
            if (pts < 0L) return
            if (pts - timeBaseUs > limitUs) return
            if (!audio.writeNext(mux, audioTrackIndex, timeBaseUs)) return
        }
    }

    private fun finishOutput(): Uri {
        encoder!!.signalEndOfInputStream()
        drainVideoEncoder(true)
        if (!muxerStarted) throw IllegalStateException("No video frames were encoded")
        writeAudioUpTo(Long.MAX_VALUE)

        val mux = muxer!!
        mux.stop()
        muxerStarted = false
        mux.release()
        muxer = null
        outputPfd?.close()
        outputPfd = null

        val uri = outputUri!!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val done = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
                put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
            }
            context.contentResolver.update(uri, done, null, null)
        }
        return uri
    }

    private fun discardOutput() {
        val uri = outputUri ?: return
        try {
            context.contentResolver.delete(uri, null, null)
        } catch (_: Exception) {
        }
        outputUri = null
    }

    private fun buildEncoderFormat(
        mime: String,
        advanced: Boolean,
        @Suppress("UNUSED_PARAMETER") codec: MediaCodec? = null,
        info: MediaCodecInfo? = null,
        allowBFrames: Boolean = false
    ): MediaFormat {
        val isHevc = mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
        val isStory = options.outputTarget == OutputTarget.STORY_4K
        val is4k = maxOf(outWidth, outHeight) > 2200

        val caps: MediaCodecInfo.CodecCapabilities? = try {
            info?.getCapabilitiesForType(mime)
        } catch (_: Exception) {
            null
        }
        fun hasProfile(profile: Int): Boolean =
            caps?.profileLevels?.any { it.profile == profile } ?: true
        fun hasLevel(profile: Int, level: Int): Boolean =
            caps?.profileLevels?.any { it.profile == profile && it.level >= level } ?: true

        val requestedBps = caps?.videoCapabilities?.bitrateRange
            ?.let { bitRate.coerceIn(it.lower, it.upper) } ?: bitRate

        val f = MediaFormat.createVideoFormat(mime, outWidth, outHeight)
        f.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        )
        f.setInteger(MediaFormat.KEY_BIT_RATE, requestedBps)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, outFps)
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)

        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val bFrames = if (advanced && allowBFrames && isHevc && isStory) 1 else 0
            f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, bFrames)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            f.setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0)
        }

        if (advanced) {
            f.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
            if (isHevc) {
                val profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                val pixelRate = outWidth.toLong() * outHeight.toLong() * outFps.toLong()
                val level = if (is4k || bitRate > 20_000_000 || pixelRate > 133_000_000L) {
                    MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
                } else {
                    MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41
                }
                if (hasProfile(profile)) {
                    f.setInteger(MediaFormat.KEY_PROFILE, profile)
                    if (hasLevel(profile, level)) f.setInteger(MediaFormat.KEY_LEVEL, level)
                }
            } else {
                val profile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                val level = when {
                    is4k -> MediaCodecInfo.CodecProfileLevel.AVCLevel52
                    outFps >= 60 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
                    else -> MediaCodecInfo.CodecProfileLevel.AVCLevel41
                }
                if (hasProfile(profile)) {
                    f.setInteger(MediaFormat.KEY_PROFILE, profile)
                    if (hasLevel(profile, level)) f.setInteger(MediaFormat.KEY_LEVEL, level)
                }
            }
            f.setInteger(MediaFormat.KEY_PRIORITY, 1)
            f.setInteger(MediaFormat.KEY_OPERATING_RATE, outFps)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                f.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            }
        }
        return f
    }

    private fun isHardwareEncoderInfo(info: MediaCodecInfo): Boolean {
        if (!info.isEncoder) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            !info.isAlias && info.isHardwareAccelerated && !info.isSoftwareOnly
        } else {
            !isSoftwareCodec(info)
        }
    }

    private fun createEncoder() {
        val isStory = options.outputTarget == OutputTarget.STORY_4K
        val is4kClass = maxOf(outWidth, outHeight) > 2200
        val baseBitRate = bitRate

        fun bitRateFor(mime: String): Int =
            if (isStory && is4kClass && mime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)) {
                (baseBitRate * 1.3).toInt()
            } else {
                baseBitRate
            }

        fun fitsSizeAndRate(info: MediaCodecInfo, mime: String): Boolean = try {
            info.getCapabilitiesForType(mime).videoCapabilities
                ?.areSizeAndRateSupported(outWidth, outHeight, outFps.toDouble()) ?: true
        } catch (_: Exception) {
            true
        }

        fun logVendorParameters(codec: MediaCodec, name: String) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
            try {
                Log.i(TAG, "$name supportedVendorParameters=${codec.supportedVendorParameters}")
            } catch (_: Exception) {
            }
        }

        val mimesToTry = if (isStory) {
            listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)
        } else {
            listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)
        }

        val allInfos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { isHardwareEncoderInfo(it) }
            .sortedBy { if (isQualcommCodec(it.name)) 0 else 1 }

        for (mime in mimesToTry) {
            val isHevc = mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
            val candidates = allInfos
                .filter { info -> info.supportedTypes.any { it.equals(mime, ignoreCase = true) } }
                .sortedBy { if (fitsSizeAndRate(it, mime)) 0 else 1 }

            val tryBFrames = isHevc && isStory && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            val plans = if (tryBFrames) {
                listOf(true to true, true to false, false to false)
            } else {
                listOf(true to false, false to false)
            }

            for (info in candidates) {
                var vendorLogged = false
                for ((advanced, bFrames) in plans) {
                    var codec: MediaCodec? = null
                    var surface: Surface? = null
                    try {
                        bitRate = bitRateFor(mime)
                        codec = MediaCodec.createByCodecName(info.name)
                        if (!vendorLogged) {
                            vendorLogged = true
                            logVendorParameters(codec, info.name)
                        }
                        codec.configure(
                            buildEncoderFormat(mime, advanced, codec, info, bFrames),
                            null, null, MediaCodec.CONFIGURE_FLAG_ENCODE
                        )
                        surface = codec.createInputSurface()
                        codec.start()
                        encoder = codec
                        encoderInputSurface = surface
                        Log.i(
                            TAG,
                            "Encoder ${info.name} up: $mime ${outWidth}x$outHeight@$outFps " +
                                "${bitRate}bps advanced=$advanced bframesRequested=$bFrames"
                        )
                        return
                    } catch (e: Exception) {
                        Log.w(TAG, "Encoder ${info.name} advanced=$advanced bframes=$bFrames failed: $e")
                        try { surface?.release() } catch (_: Exception) {}
                        try { codec?.release() } catch (_: Exception) {}
                    }
                }
            }
        }

        val fallbackMime = MediaFormat.MIMETYPE_VIDEO_AVC
        bitRate = bitRateFor(fallbackMime)
        var fallback = MediaCodec.createEncoderByType(fallbackMime)
        if (is4kClass && isSoftwareCodec(fallback.codecInfo)) {
            fallback.release()
            throw IllegalStateException("No hardware encoder available for ${outWidth}x$outHeight")
        }
        try {
            fallback.configure(
                buildEncoderFormat(fallbackMime, true, fallback, fallback.codecInfo),
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE
            )
        } catch (_: Exception) {
            fallback.release()
            fallback = MediaCodec.createEncoderByType(fallbackMime)
            try {
                fallback.configure(
                    buildEncoderFormat(fallbackMime, false, fallback, fallback.codecInfo),
                    null, null, MediaCodec.CONFIGURE_FLAG_ENCODE
                )
            } catch (e: Exception) {
                fallback.release()
                throw e
            }
        }
        encoder = fallback
        encoderInputSurface = fallback.createInputSurface()
        fallback.start()
    }

    private fun drainVideoEncoder(endOfStream: Boolean) {
        val enc = encoder ?: return
        var idleCount = 0
        while (true) {
            val idx = enc.dequeueOutputBuffer(encoderInfo, if (endOfStream) TIMEOUT_US else 0L)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) return
                idleCount++
                if (idleCount > MAX_IDLE_LOOPS) throw IllegalStateException("Video encoder did not finish")
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                startMuxer(enc.outputFormat)
            } else if (idx >= 0) {
                idleCount = 0
                val data = enc.getOutputBuffer(idx)
                if ((encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    encoderInfo.size = 0
                }
                if (data != null && encoderInfo.size > 0 && muxerStarted) {
                    if (encoderInfo.presentationTimeUs < lastVideoPtsUs && !loggedReorder) {
                        loggedReorder = true
                        Log.i(TAG, "B-frame reordering observed")
                    }
                    lastVideoPtsUs = maxOf(lastVideoPtsUs, encoderInfo.presentationTimeUs)
                    data.position(encoderInfo.offset)
                    data.limit(encoderInfo.offset + encoderInfo.size)
                    muxer!!.writeSampleData(videoTrackIndex, data, encoderInfo)
                    writeAudioUpTo(encoderInfo.presentationTimeUs)
                }
                val eos = (encoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                enc.releaseOutputBuffer(idx, false)
                if (eos) return
            }
        }
    }

    private var eglConfig: EGLConfig? = null

    private fun setupEglContextOnly() {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) throw RuntimeException("No EGL display")
        eglDisplay = display
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw RuntimeException("eglInitialize failed")
        }

        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            throw RuntimeException("No suitable EGL ES3 config")
        }
        val config = configs[0]!!
        eglConfig = config

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        val ctx = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (ctx == EGL14.EGL_NO_CONTEXT) throw RuntimeException("eglCreateContext ES3 failed")
        eglContext = ctx

        val pbufAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        val dummy = EGL14.eglCreatePbufferSurface(display, config, pbufAttribs, 0)
        if (dummy == EGL14.EGL_NO_SURFACE) throw RuntimeException("eglCreatePbufferSurface failed")
        eglDummySurface = dummy

        if (!EGL14.eglMakeCurrent(display, dummy, dummy, ctx)) {
            throw RuntimeException("eglMakeCurrent (pbuffer) failed")
        }
    }

    private fun attachEncoderEglSurface() {
        val display = eglDisplay
        val config = eglConfig!!
        val ctx = eglContext
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        val surface = EGL14.eglCreateWindowSurface(display, config, encoderInputSurface, surfaceAttribs, 0)
        if (surface == EGL14.EGL_NO_SURFACE) throw RuntimeException("eglCreateWindowSurface failed")
        eglSurface = surface

        if (!EGL14.eglMakeCurrent(display, surface, surface, ctx)) {
            throw RuntimeException("eglMakeCurrent (window) failed")
        }
        if (eglDummySurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(display, eglDummySurface)
            eglDummySurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun setupDecoderSurface() {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        oesTextureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val thread = HandlerThread("SnapHD-FrameListener").apply { start() }
        frameThread = thread

        val st = SurfaceTexture(oesTextureId)
        st.setOnFrameAvailableListener(
            SurfaceTexture.OnFrameAvailableListener { _ -> frameSignal.release() },
            Handler(thread.looper)
        )
        surfaceTexture = st
        decoderSurface = Surface(st)
    }

    private fun setupGlProgramsAndPool() {
        preSdrProgram = GlUtil.createProgram(COLOR_VERTEX_SHADER, PRE_SDR_FRAGMENT_SHADER)
        pPositionLoc = GLES20.glGetAttribLocation(preSdrProgram, "aPosition")
        pTexCoordLoc = GLES20.glGetAttribLocation(preSdrProgram, "aTextureCoord")
        pMvpLoc = GLES20.glGetUniformLocation(preSdrProgram, "uMvpMatrix")
        pTexLoc = GLES20.glGetUniformLocation(preSdrProgram, "uTexMatrix")
        pSamplerLoc = GLES20.glGetUniformLocation(preSdrProgram, "sTexture")
        pHoldLoc = GLES20.glGetUniformLocation(preSdrProgram, "uHoldTex")
        pHdrTypeLoc = GLES20.glGetUniformLocation(preSdrProgram, "uHdrType")
        pUseBlendLoc = GLES20.glGetUniformLocation(preSdrProgram, "uUseBlend")
        pBlendTauLoc = GLES20.glGetUniformLocation(preSdrProgram, "uBlendTau")
        pTexelSizeLoc = GLES20.glGetUniformLocation(preSdrProgram, "uTexelSize")
        pDownRatioLoc = GLES20.glGetUniformLocation(preSdrProgram, "uDownRatio")
        pUvMinLoc = GLES20.glGetUniformLocation(preSdrProgram, "uUvMin")
        pUvMaxLoc = GLES20.glGetUniformLocation(preSdrProgram, "uUvMax")

        wienerProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, WIENER_7TAP_SHADER)
        wPosLoc = GLES20.glGetAttribLocation(wienerProgram, "aPosition")
        wTexLoc = GLES20.glGetAttribLocation(wienerProgram, "aTextureCoord")
        wSrcLoc = GLES20.glGetUniformLocation(wienerProgram, "uSrcTex")
        wOrigLoc = GLES20.glGetUniformLocation(wienerProgram, "uOrigTex")
        wAxisLoc = GLES20.glGetUniformLocation(wienerProgram, "uAxis")
        wLimitLoc = GLES20.glGetUniformLocation(wienerProgram, "uUseLimit")

        pyrReduceProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, PYR_REDUCE_SHADER)
        redPosLoc = GLES20.glGetAttribLocation(pyrReduceProgram, "aPosition")
        redTexLoc = GLES20.glGetAttribLocation(pyrReduceProgram, "aTextureCoord")
        redSrcLoc = GLES20.glGetUniformLocation(pyrReduceProgram, "uSrcTex")
        redAxisLoc = GLES20.glGetUniformLocation(pyrReduceProgram, "uAxis")

        pyrLapProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, PYR_LAPLACIAN_SHADER)
        lapPosLoc = GLES20.glGetAttribLocation(pyrLapProgram, "aPosition")
        lapTexLoc = GLES20.glGetAttribLocation(pyrLapProgram, "aTextureCoord")
        lapFineLoc = GLES20.glGetUniformLocation(pyrLapProgram, "uFineTex")
        lapCoarseLoc = GLES20.glGetUniformLocation(pyrLapProgram, "uCoarseTex")

        pyrReconProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, PYR_RECON_BAND_SHADER)
        recPosLoc = GLES20.glGetAttribLocation(pyrReconProgram, "aPosition")
        recTexLoc = GLES20.glGetAttribLocation(pyrReconProgram, "aTextureCoord")
        recLapLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uLapTex")
        recCoarseLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uCoarseTex")
        recL0Loc = GLES20.glGetUniformLocation(pyrReconProgram, "uL0Tex")
        recG1Loc = GLES20.glGetUniformLocation(pyrReconProgram, "uG1Tex")
        recGainLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uGain")
        recSigmaLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uSigmaR")
        recSaoLamLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uSaoLambda")
        recSaoTauLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uSaoTau")
        recNoiseLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uNoiseFloor")
        recClipLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uHighClip")
        recLevelLoc = GLES20.glGetUniformLocation(pyrReconProgram, "uLevel")

        clarityGradeProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, CLARITY_GRADE_SHADER)
        cgPosLoc = GLES20.glGetAttribLocation(clarityGradeProgram, "aPosition")
        cgTexLoc = GLES20.glGetAttribLocation(clarityGradeProgram, "aTextureCoord")
        cgL0Loc = GLES20.glGetUniformLocation(clarityGradeProgram, "uL0Tex")
        cgR1Loc = GLES20.glGetUniformLocation(clarityGradeProgram, "uR1Tex")
        cgTexelLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uTexelSize")
        cgGain0Loc = GLES20.glGetUniformLocation(clarityGradeProgram, "uGain0")
        cgSigma0Loc = GLES20.glGetUniformLocation(clarityGradeProgram, "uSigmaR0")
        cgNoiseLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uNoiseFloor")
        cgMicroLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uMicroContrast")
        cgVibLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uVibrancy")
        cgShadowLoc = GLES20.glGetUniformLocation(clarityGradeProgram, "uShadowLift")

        temporalSsimProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, TEMPORAL_SSIM_SHADER)
        tsPosLoc = GLES20.glGetAttribLocation(temporalSsimProgram, "aPosition")
        tsTexLoc = GLES20.glGetAttribLocation(temporalSsimProgram, "aTextureCoord")
        tsCurrLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uCurrentFrame")
        tsHistLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uHistoryFrame")
        tsMinAlphaLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uMinAlpha")
        tsGammaLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uVarianceGamma")
        tsValidLoc = GLES20.glGetUniformLocation(temporalSsimProgram, "uHistoryValid")

        blitProgram = GlUtil.createProgram(SCREEN_VERTEX_SHADER, BLIT_OETF_DITHER_SHADER)
        bPositionLoc = GLES20.glGetAttribLocation(blitProgram, "aPosition")
        bTexCoordLoc = GLES20.glGetAttribLocation(blitProgram, "aTextureCoord")
        bTexLoc = GLES20.glGetUniformLocation(blitProgram, "sTex")
        bFrameLoc = GLES20.glGetUniformLocation(blitProgram, "uFrame")

        val useWiener = options.outputTarget == OutputTarget.STREAK_1080P &&
            options.colorPreset == ColorPreset.SNAPHD_VIVID

        val dims = HashMap<String, IntArray>().apply {
            put("G0", intArrayOf(outWidth, outHeight))
            if (useWiener) {
                put("WTmp", intArrayOf(outWidth, outHeight))
                put("G0W", intArrayOf(outWidth, outHeight))
            }
            put("G1Tmp", intArrayOf(w1, outHeight))
            put("G1", intArrayOf(w1, h1))
            put("G2Tmp", intArrayOf(w2, h1))
            put("G2", intArrayOf(w2, h2))
            put("G3Tmp", intArrayOf(w3, h2))
            put("G3", intArrayOf(w3, h3))
            put("L2", intArrayOf(w2, h2))
            put("L1", intArrayOf(w1, h1))
            put("L0", intArrayOf(outWidth, outHeight))
            put("R2", intArrayOf(w2, h2))
            put("R1", intArrayOf(w1, h1))
            put("work", intArrayOf(outWidth, outHeight))
            put("ping0", intArrayOf(outWidth, outHeight))
            put("ping1", intArrayOf(outWidth, outHeight))
            if (useDropBlend) put("hold", intArrayOf(outWidth, outHeight))
        }

        val passes = if (useWiener) {
            listOf(
                AliasPass("cvt", emptyList(), "G0"),
                AliasPass("wienerH", listOf("G0"), "WTmp"),
                AliasPass("wienerV", listOf("WTmp", "G0"), "G0W"),
                AliasPass("g1h", listOf("G0W"), "G1Tmp"),
                AliasPass("g1v", listOf("G1Tmp"), "G1"),
                AliasPass("g2h", listOf("G1"), "G2Tmp"),
                AliasPass("g2v", listOf("G2Tmp"), "G2"),
                AliasPass("g3h", listOf("G2"), "G3Tmp"),
                AliasPass("g3v", listOf("G3Tmp"), "G3"),
                AliasPass("L2", listOf("G2", "G3"), "L2"),
                AliasPass("L1", listOf("G1", "G2"), "L1"),
                AliasPass("L0", listOf("G0W", "G1"), "L0"),
                AliasPass("R2", listOf("L2", "G3", "L0", "G1"), "R2"),
                AliasPass("R1", listOf("L1", "R2", "L0", "G1"), "R1"),
                AliasPass("R0", listOf("L0", "R1"), "work"),
                AliasPass("post0", listOf("work", "ping0"), "ping1")
            )
        } else {
            listOf(
                AliasPass("cvt", emptyList(), "G0"),
                AliasPass("g1h", listOf("G0"), "G1Tmp"),
                AliasPass("g1v", listOf("G1Tmp"), "G1"),
                AliasPass("g2h", listOf("G1"), "G2Tmp"),
                AliasPass("g2v", listOf("G2Tmp"), "G2"),
                AliasPass("g3h", listOf("G2"), "G3Tmp"),
                AliasPass("g3v", listOf("G3Tmp"), "G3"),
                AliasPass("L2", listOf("G2", "G3"), "L2"),
                AliasPass("L1", listOf("G1", "G2"), "L1"),
                AliasPass("L0", listOf("G0", "G1"), "L0"),
                AliasPass("R2", listOf("L2", "G3", "L0", "G1"), "R2"),
                AliasPass("R1", listOf("L1", "R2", "L0", "G1"), "R1"),
                AliasPass("R0", listOf("L0", "R1"), "work"),
                AliasPass("post0", listOf("work", "ping0"), "ping1")
            )
        }
        val pinned = HashSet<String>().apply {
            add("ping0")
            add("ping1")
            if (useDropBlend) add("hold")
        }
        val plan = FboAliasPlan.build(passes, dims, pinned)
        fboPool = FboPool(plan).also { it.create() }

        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun updateUvBounds() {
        uvTmpIn[0] = 0f; uvTmpIn[1] = 0f; uvTmpIn[2] = 0f; uvTmpIn[3] = 1f
        Matrix.multiplyMV(uvTmpA, 0, texMatrix, 0, uvTmpIn, 0)
        uvTmpIn[0] = 1f; uvTmpIn[1] = 1f
        Matrix.multiplyMV(uvTmpB, 0, texMatrix, 0, uvTmpIn, 0)
        uvMinX = minOf(uvTmpA[0], uvTmpB[0])
        uvMaxX = maxOf(uvTmpA[0], uvTmpB[0])
        uvMinY = minOf(uvTmpA[1], uvTmpB[1])
        uvMaxY = maxOf(uvTmpA[1], uvTmpB[1])
    }

    private fun drawQuad(posLoc: Int, texLoc: Int) {
        quadVertices.position(0)
        quadTexCoords.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 8, quadVertices)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 8, quadTexCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)
    }

    private fun runWienerPass(
        srcName: String,
        origName: String,
        dstName: String,
        ax: Int,
        ay: Int,
        useLimit: Boolean
    ) {
        val pool = fboPool!!
        pool.beginWrite(dstName)
        GLES20.glUseProgram(wienerProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(srcName))
        GLES20.glUniform1i(wSrcLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (useLimit) pool.texOf(origName) else 0)
        GLES20.glUniform1i(wOrigLoc, 1)
        GLES30.glUniform2i(wAxisLoc, ax, ay)
        GLES30.glUniform1i(wLimitLoc, if (useLimit) 1 else 0)
        drawQuad(wPosLoc, wTexLoc)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun runReducePass(srcName: String, dstName: String, ax: Int, ay: Int) {
        val pool = fboPool!!
        pool.beginWrite(dstName)
        GLES20.glUseProgram(pyrReduceProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(srcName))
        GLES20.glUniform1i(redSrcLoc, 0)
        GLES30.glUniform2i(redAxisLoc, ax, ay)
        drawQuad(redPosLoc, redTexLoc)
    }

    private fun runLaplacianPass(fineName: String, coarseName: String, dstName: String) {
        val pool = fboPool!!
        pool.beginWrite(dstName)
        GLES20.glUseProgram(pyrLapProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(fineName))
        GLES20.glUniform1i(lapFineLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(coarseName))
        GLES20.glUniform1i(lapCoarseLoc, 1)
        drawQuad(lapPosLoc, lapTexLoc)
    }

    private fun captureHoldFrame() {
        runPreSdrTo("hold", blendWithHold = false)
        holdValid = true
    }

    private fun runPreSdrTo(dstName: String, blendWithHold: Boolean) {
        val pool = fboPool!!
        pool.beginWrite(dstName)
        GLES20.glUseProgram(preSdrProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(pSamplerLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (blendWithHold) pool.texOf("hold") else 0)
        GLES20.glUniform1i(pHoldLoc, 1)
        if (blendWithHold) {
            GLES20.glUniform1i(pUseBlendLoc, 1)
            GLES20.glUniform2f(pBlendTauLoc, blendTauX, blendTauY)
        } else {
            GLES20.glUniform1i(pUseBlendLoc, 0)
            GLES20.glUniform2f(pBlendTauLoc, 0.01f, 0.03f)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniform1i(pHdrTypeLoc, hdrType)

        val texelX = 1f / codedWidth.coerceAtLeast(1).toFloat()
        val texelY = 1f / codedHeight.coerceAtLeast(1).toFloat()
        val outStep = (maxOf(codedWidth, codedHeight).toFloat() /
            maxOf(outWidth, outHeight).coerceAtLeast(1).toFloat()).coerceAtLeast(1f)
        GLES20.glUniform2f(pTexelSizeLoc, texelX, texelY)
        GLES20.glUniform1f(pDownRatioLoc, outStep)
        GLES20.glUniform2f(pUvMinLoc, uvMinX, uvMinY)
        GLES20.glUniform2f(pUvMaxLoc, uvMaxX, uvMaxY)
        GLES20.glUniformMatrix4fv(pMvpLoc, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(pTexLoc, 1, false, texMatrix, 0)
        drawQuad(pPositionLoc, pTexCoordLoc)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    private fun drawColorPass(blendWithHold: Boolean = false) {
        val pool = fboPool!!
        val currPingName = if (pingIdx == 0) "ping0" else "ping1"
        val prevPingName = if (pingIdx == 0) "ping1" else "ping0"
        val isStreak = options.outputTarget == OutputTarget.STREAK_1080P

        // Pass 0: External OES -> Linear-Light BT.709 RGBA16F (G0)
        runPreSdrTo("G0", blendWithHold)

        // NATURAL mode: clean linear-to-BT.709 OETF + TPDF dither directly to FBO 0
        if (options.colorPreset == ColorPreset.NATURAL) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, outWidth, outHeight)
            GLES20.glUseProgram(blitProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("G0"))
            GLES20.glUniform1i(bTexLoc, 0)
            GLES20.glUniform1f(bFrameLoc, emittedFrames.toFloat())
            drawQuad(bPositionLoc, bTexCoordLoc)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            return
        }

        // Separable 7-Tap Wiener Pre-Filter (STREAK_1080P only: G0 -> WTmp -> G0W)
        val pyrSrc = if (isStreak) {
            runWienerPass(srcName = "G0", origName = "G0", dstName = "WTmp", ax = 1, ay = 0, useLimit = false)
            runWienerPass(srcName = "WTmp", origName = "G0", dstName = "G0W", ax = 0, ay = 1, useLimit = true)
            "G0W"
        } else {
            "G0"
        }

        // Pass 1: 4-Level Linear-Light Gaussian Pyramid (pyrSrc -> G1 -> G2 -> G3)
        runReducePass(pyrSrc, "G1Tmp", 1, 0)
        runReducePass("G1Tmp", "G1", 0, 1)
        runReducePass("G1", "G2Tmp", 1, 0)
        runReducePass("G2Tmp", "G2", 0, 1)
        runReducePass("G2", "G3Tmp", 1, 0)
        runReducePass("G3Tmp", "G3", 0, 1)

        // Pass 2: Exact Polyphase Laplacian Bands (L0, L1, L2)
        runLaplacianPass(pyrSrc, "G1", "L0")
        runLaplacianPass("G1", "G2", "L1")
        runLaplacianPass("G2", "G3", "L2")

        // Pass 3A: Reconstruct R2 = remap(L2) + Expand(G3)
        pool.beginWrite("R2")
        GLES20.glUseProgram(pyrReconProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("L2"))
        GLES20.glUniform1i(recLapLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("G3"))
        GLES20.glUniform1i(recCoarseLoc, 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("L0"))
        GLES20.glUniform1i(recL0Loc, 2)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("G1"))
        GLES20.glUniform1i(recG1Loc, 3)
        GLES20.glUniform1f(recGainLoc, 0.20f)
        GLES20.glUniform1f(recSigmaLoc, 0.12f)
        GLES20.glUniform1f(recSaoLamLoc, 0.0f)
        GLES20.glUniform1f(recSaoTauLoc, 0.035f)
        GLES20.glUniform1f(recNoiseLoc, 0.008f)
        GLES20.glUniform1f(recClipLoc, 0.08f)
        GLES30.glUniform1i(recLevelLoc, 2)
        drawQuad(recPosLoc, recTexLoc)

        // Pass 3B: Reconstruct R1 = remap(L1) + Inverse-SAO(G1) + Expand(R2)
        pool.beginWrite("R1")
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("L1"))
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("R2"))
        GLES20.glUniform1f(recGainLoc, if (isStreak) 0.14f else 0.34f)
        GLES20.glUniform1f(recSigmaLoc, 0.10f)
        GLES20.glUniform1f(recSaoLamLoc, if (isStreak) 0.02f else 0.07f)
        GLES30.glUniform1i(recLevelLoc, 1)
        drawQuad(recPosLoc, recTexLoc)

        // Pass 4: R0 Reconstruct + Chou-Li JND Micro-Contrast + Shadow Recovery + OKLab Vibrancy -> work
        pool.beginWrite("work")
        GLES20.glUseProgram(clarityGradeProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("L0"))
        GLES20.glUniform1i(cgL0Loc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("R1"))
        GLES20.glUniform1i(cgR1Loc, 1)
        if (cgTexelLoc >= 0) {
            GLES20.glUniform2f(cgTexelLoc, 1f / outWidth.toFloat(), 1f / outHeight.toFloat())
        }
        GLES20.glUniform1f(cgGain0Loc, if (isStreak) 0.03f else 0.18f)
        GLES20.glUniform1f(cgSigma0Loc, 0.10f)
        GLES20.glUniform1f(cgNoiseLoc, 0.008f)
        GLES20.glUniform1f(cgMicroLoc, if (isStreak) 0.06f else 0.24f)
        GLES20.glUniform1f(cgVibLoc, if (isStreak) 0.54f else 0.38f)
        GLES20.glUniform1f(cgShadowLoc, 0.14f)
        drawQuad(cgPosLoc, cgTexLoc)

        // Pass 5: 3x3 Patch SSIM + YCoCg Variance Clipping Temporal Stabilizer -> currPingName
        pool.beginWrite(currPingName)
        GLES20.glUseProgram(temporalSsimProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf("work"))
        GLES20.glUniform1i(tsCurrLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(prevPingName))
        GLES20.glUniform1i(tsHistLoc, 1)
        GLES20.glUniform1f(tsMinAlphaLoc, 0.15f)
        GLES20.glUniform1f(tsGammaLoc, 1.15f)
        GLES20.glUniform1f(tsValidLoc, if (hasPrevFrame) 1f else 0f)
        drawQuad(tsPosLoc, tsTexLoc)

        for (u in 3 downTo 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + u)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        }

        // Pass 6: Linear -> BT.709 OETF + 1-sample TPDF IGN +-0.50 LSB Dither -> FBO 0
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outWidth, outHeight)
        GLES20.glUseProgram(blitProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pool.texOf(currPingName))
        GLES20.glUniform1i(bTexLoc, 0)
        GLES20.glUniform1f(bFrameLoc, emittedFrames.toFloat())
        drawQuad(bPositionLoc, bTexCoordLoc)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        pingIdx = 1 - pingIdx
        hasPrevFrame = true
    }

    private fun buildCleanDecoderFormat(src: MediaFormat): MediaFormat {
        val mime = src.getString(MediaFormat.KEY_MIME)
            ?: throw IllegalArgumentException("Video track has no MIME type")
        val width = src.getInteger(MediaFormat.KEY_WIDTH)
        val height = src.getInteger(MediaFormat.KEY_HEIGHT)
        val clean = MediaFormat.createVideoFormat(mime, width, height)

        val intKeys = listOf(
            MediaFormat.KEY_ROTATION,
            MediaFormat.KEY_FRAME_RATE,
            MediaFormat.KEY_COLOR_STANDARD,
            MediaFormat.KEY_COLOR_RANGE,
            MediaFormat.KEY_COLOR_TRANSFER,
            MediaFormat.KEY_PROFILE,
            MediaFormat.KEY_LEVEL
        )
        for (key in intKeys) {
            if (src.containsKey(key)) {
                try {
                    clean.setInteger(key, src.getInteger(key))
                } catch (_: Exception) {
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hdrType > 0) {
            clean.setInteger(
                MediaFormat.KEY_COLOR_TRANSFER_REQUEST,
                MediaFormat.COLOR_TRANSFER_SDR_VIDEO
            )
        }
        val declaredMax = if (src.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            src.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
        } else {
            0
        }
        clean.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(declaredMax, width * height * 2))

        for (i in 0..3) {
            val csdKey = "csd-$i"
            if (src.containsKey(csdKey)) {
                val buf = src.getByteBuffer(csdKey)
                if (buf != null) {
                    val copy = ByteBuffer.allocateDirect(buf.remaining())
                    val dup = buf.duplicate()
                    copy.put(dup)
                    copy.flip()
                    clean.setByteBuffer(csdKey, copy)
                }
            }
        }
        return clean
    }

    private fun createDecoder() {
        val format = buildCleanDecoderFormat(inputVideoFormat)
        val codec = createHardwareVideoDecoder(format)
        decoder = codec
        codec.configure(format, decoderSurface, null, 0)
        codec.start()
    }

    private fun mimeAliases(mime: String): List<String> {
        return when (mime.lowercase(Locale.ROOT)) {
            "video/apv", "video/x-apv" -> listOf("video/apv", "video/x-apv")
            else -> listOf(mime)
        }
    }

    private fun isSoftwareCodec(info: MediaCodecInfo): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isSoftwareOnly
        } else {
            val name = info.name.lowercase(Locale.ROOT)
            name.startsWith("omx.google.") || name.startsWith("c2.android.")
        }
    }

    private fun isHardwareDecoderInfo(info: MediaCodecInfo): Boolean {
        if (info.isEncoder) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            !info.isAlias && info.isHardwareAccelerated && !info.isSoftwareOnly
        } else {
            !isSoftwareCodec(info)
        }
    }

    private fun isQualcommCodec(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return QUALCOMM_HINTS.any { lower.contains(it) }
    }

    private fun createHardwareVideoDecoder(inputFormat: MediaFormat): MediaCodec {
        val rawMime = inputFormat.getString(MediaFormat.KEY_MIME)
            ?: throw IllegalArgumentException("Video track has no MIME type")
        val candidates = mimeAliases(rawMime)

        val hardware = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { isHardwareDecoderInfo(it) }
            .sortedBy { if (isQualcommCodec(it.name)) 0 else 1 }

        for (info in hardware) {
            val normalizedMime = info.supportedTypes.firstOrNull { type ->
                candidates.any { it.equals(type, ignoreCase = true) }
            } ?: continue
            val capabilities = try {
                info.getCapabilitiesForType(normalizedMime)
            } catch (_: IllegalArgumentException) {
                continue
            }
            inputFormat.setString(MediaFormat.KEY_MIME, normalizedMime)
            val supported = try {
                capabilities.isFormatSupported(inputFormat)
            } catch (_: Exception) {
                false
            }
            if (!supported) continue
            try {
                return MediaCodec.createByCodecName(info.name)
            } catch (_: Exception) {
            }
        }

        for (mime in candidates) {
            try {
                val codec = MediaCodec.createDecoderByType(mime)
                if (!isSoftwareCodec(codec.codecInfo)) {
                    inputFormat.setString(MediaFormat.KEY_MIME, mime)
                    return codec
                }
                codec.release()
            } catch (_: Exception) {
            }
        }

        inputFormat.setString(MediaFormat.KEY_MIME, rawMime)
        throw IllegalStateException("No hardware video decoder available for $rawMime")
    }

    private fun awaitFrame() {
        if (!frameSignal.tryAcquire(FRAME_WAIT_SECONDS, TimeUnit.SECONDS)) {
            throw IllegalStateException("Timed out waiting for a decoded frame")
        }
    }

    private fun runDecodeLoop() {
        val dec = decoder!!
        val extractor = videoExtractor!!
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var idleLoops = 0

        while (!outputDone) {
            if (!inputDone) {
                val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                if (inIdx >= 0) {
                    val inBuf = dec.getInputBuffer(inIdx)!!
                    val size = extractor.readSampleData(inBuf, 0)
                    if (size < 0) {
                        dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        dec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }

            val outIdx = dec.dequeueOutputBuffer(info, TIMEOUT_US)
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val outFmt = dec.outputFormat
                if (outFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                    val outTransfer = outFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                    hdrType = when (outTransfer) {
                        MediaFormat.COLOR_TRANSFER_ST2084 -> 1
                        MediaFormat.COLOR_TRANSFER_HLG -> 2
                        else -> 0
                    }
                }
            } else if (outIdx >= 0) {
                idleLoops = 0
                val validFrame = info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                val grid = frameGrid2to1
                if (validFrame && grid != null) {
                    val gridOut = grid.map(info.presentationTimeUs)
                    if (useDropBlend) {
                        frameSignal.drainPermits()
                        dec.releaseOutputBuffer(outIdx, true)
                        awaitFrame()
                        val st = surfaceTexture!!
                        st.updateTexImage()
                        st.getTransformMatrix(texMatrix)
                        updateUvBounds()
                        val textureNs = st.timestamp
                        val frameUs = if (textureNs > 0L) textureNs / 1_000L else info.presentationTimeUs
                        if (frameUs > lastFrameUs) {
                            lastFrameUs = frameUs
                            if (gridOriginUs < 0L) {
                                gridOriginUs = frameUs
                                timeBaseUs = frameUs
                                audioSource?.skipBefore(frameUs)
                            }
                            if (!gridOut.keep) {
                                captureHoldFrame()
                            } else {
                                emitFrame(gridOut.outPtsUs * 1_000L, blendWithHold = holdValid)
                                holdValid = false
                                emittedFrames++
                                reportProgress(frameUs)
                            }
                        }
                    } else if (gridOut.keep) {
                        frameSignal.drainPermits()
                        dec.releaseOutputBuffer(outIdx, true)
                        handleGridDecodedFrame(info.presentationTimeUs, gridOut.outPtsUs * 1_000L)
                    } else {
                        dec.releaseOutputBuffer(outIdx, false)
                    }
                } else if (validFrame) {
                    frameSignal.drainPermits()
                    dec.releaseOutputBuffer(outIdx, true)
                    handleDecodedFrame(info.presentationTimeUs)
                } else {
                    dec.releaseOutputBuffer(outIdx, false)
                }
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
            } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (inputDone) {
                    idleLoops++
                    if (idleLoops > MAX_IDLE_LOOPS) throw IllegalStateException("Video decoder stalled")
                }
            }
            drainVideoEncoder(false)
        }

        if (emittedFrames == 0L) throw IllegalStateException("The decoder produced no frames")
    }

    private fun handleGridDecodedFrame(decoderPtsUs: Long, gridNs: Long) {
        awaitFrame()
        val st = surfaceTexture!!
        st.updateTexImage()
        st.getTransformMatrix(texMatrix)
        updateUvBounds()

        val textureNs = st.timestamp
        val frameUs = if (textureNs > 0L) textureNs / 1_000L else decoderPtsUs
        if (frameUs <= lastFrameUs) return
        lastFrameUs = frameUs

        if (gridOriginUs < 0L) {
            gridOriginUs = frameUs
            timeBaseUs = frameUs
            audioSource?.skipBefore(frameUs)
        }
        emitFrame(gridNs, blendWithHold = false)
        emittedFrames++
        reportProgress(frameUs)
    }

    private fun handleDecodedFrame(decoderPtsUs: Long) {
        awaitFrame()
        val st = surfaceTexture!!
        st.updateTexImage()
        st.getTransformMatrix(texMatrix)
        updateUvBounds()

        val textureNs = st.timestamp
        val frameUs = if (textureNs > 0L) textureNs / 1_000L else decoderPtsUs
        if (frameUs <= lastFrameUs) return
        lastFrameUs = frameUs

        if (gridOriginUs < 0L) {
            gridOriginUs = frameUs
            timeBaseUs = frameUs
            audioSource?.skipBefore(frameUs)
        }

        val relativeNs = (frameUs - gridOriginUs).coerceAtLeast(0L) * 1_000L
        val slotDurationNs = NS_PER_SECOND / outFps
        val targetSlot = (relativeNs + slotDurationNs / 2L - slotDurationNs / 100L) / slotDurationNs
        while (emittedFrames <= targetSlot) {
            val gridNs = emittedFrames * NS_PER_SECOND / outFps
            emitFrame(gridNs, blendWithHold = false)
            emittedFrames++
        }
        reportProgress(frameUs)
    }

    private fun emitFrame(gridNs: Long, blendWithHold: Boolean) {
        drawColorPass(blendWithHold)
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, gridNs)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        drainVideoEncoder(false)
    }

    private fun reportProgress(currentPtsUs: Long) {
        if (durationUs <= 0L) return
        val percent = ((currentPtsUs - videoStartUs) * 100L / durationUs).coerceIn(0L, 100L).toInt()
        if (percent >= lastReportedPercent + 2) {
            lastReportedPercent = percent
            onProgress(percent)
        }
    }

    private fun releaseAll() {
        try { frameThread?.quitSafely() } catch (_: Exception) {}
        try { frameThread?.join(500) } catch (_: Exception) {}
        frameThread = null

        try { decoder?.stop() } catch (_: Exception) {}
        try { decoder?.release() } catch (_: Exception) {}
        decoder = null
        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        encoder = null

        try {
            val progs = intArrayOf(
                probeProgram, preSdrProgram, wienerProgram, pyrReduceProgram, pyrLapProgram,
                pyrReconProgram, clarityGradeProgram, temporalSsimProgram, blitProgram
            )
            for (p in progs) if (p != 0) GLES20.glDeleteProgram(p)
            if (oesTextureId != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            if (probeFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(probeFbo), 0)
            if (probeTex != 0) GLES30.glDeleteTextures(1, intArrayOf(probeTex), 0)
            fboPool?.release()
        } catch (_: Exception) {}
        fboPool = null
        probeProgram = 0; preSdrProgram = 0; wienerProgram = 0; pyrReduceProgram = 0
        pyrLapProgram = 0; pyrReconProgram = 0; clarityGradeProgram = 0
        temporalSsimProgram = 0; blitProgram = 0
        oesTextureId = 0; probeFbo = 0; probeTex = 0

        try {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglDummySurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglDummySurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(eglDisplay)
            }
        } catch (_: Exception) {}
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        eglDummySurface = EGL14.EGL_NO_SURFACE

        try { decoderSurface?.release() } catch (_: Exception) {}
        decoderSurface = null
        try { surfaceTexture?.release() } catch (_: Exception) {}
        surfaceTexture = null
        try { encoderInputSurface?.release() } catch (_: Exception) {}
        encoderInputSurface = null

        try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
        muxerStarted = false
        try { muxer?.release() } catch (_: Exception) {}
        muxer = null
        try { outputPfd?.close() } catch (_: Exception) {}
        outputPfd = null
        try { videoExtractor?.release() } catch (_: Exception) {}
        videoExtractor = null
        audioSource?.release()
        audioSource = null
    }
}
