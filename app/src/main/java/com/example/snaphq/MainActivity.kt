package com.example.snaphq

import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.ExifInterface
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

private val COLOR_BG = Color.parseColor("#0E1117")
private val COLOR_CARD = Color.parseColor("#1A1F2B")
private val COLOR_ACCENT = Color.parseColor("#FFFC00")
private val COLOR_TEXT = Color.parseColor("#F2F4F8")
private val COLOR_TEXT_DIM = Color.parseColor("#9AA3B5")
private val COLOR_TRACK = Color.parseColor("#2B3242")
private val COLOR_ERROR = Color.parseColor("#FF6B6B")
private val COLOR_OK = Color.parseColor("#6BFF9E")

class MainActivity : ComponentActivity() {

    private val workerExecutor = Executors.newSingleThreadExecutor()

    private lateinit var presetGroup: RadioGroup
    private lateinit var pickButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView

    private val presetByRadioId = LinkedHashMap<Int, ColorPreset>()
    private var isProcessing = false

    private val mediaPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        val uris = LinkedHashSet<Uri>()
        data.data?.let { uris.add(it) }
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris.add(it) }
            }
        }
        if (uris.isNotEmpty()) startBatchOptimization(uris.toList())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        refreshControls()
        if (savedInstanceState == null) handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        workerExecutor.shutdownNow()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun buildPickerIntent(packageName: String?): Intent {
        return Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("video/*", "image/*"))
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            if (packageName != null) setPackage(packageName)
        }
    }

    private fun launchMediaPicker() {
        try {
            mediaPicker.launch(buildPickerIntent("com.sec.android.gallery3d"))
        } catch (_: ActivityNotFoundException) {
            try {
                mediaPicker.launch(buildPickerIntent(null))
            } catch (_: Exception) {
                Toast.makeText(this, "تعذر فتح المعرض", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uris = extractMediaUris(intent)
        if (uris.isEmpty()) return
        for (uri in uris) {
            if (uri.scheme == "content") {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: SecurityException) {
                } catch (_: IllegalArgumentException) {
                }
            }
        }
        startBatchOptimization(uris)
    }

    @Suppress("DEPRECATION")
    private fun extractMediaUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val result = LinkedHashSet<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val stream: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
                }
                if (stream != null) result.add(stream)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (list != null) result.addAll(list)
            }
            Intent.ACTION_VIEW -> {
                intent.data?.let { result.add(it) }
            }
        }
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { result.add(it) }
            }
        }
        return result.toList()
    }

    private fun currentPreset(): ColorPreset {
        return presetByRadioId[presetGroup.checkedRadioButtonId] ?: ColorPreset.SNAPHD_VIVID
    }

    private fun isImageUri(uri: Uri): Boolean {
        val mime = contentResolver.getType(uri)?.lowercase(Locale.ROOT)
        if (mime != null) {
            if (mime.startsWith("image/")) return true
            if (mime.startsWith("video/")) return false
        }
        val path = uri.toString().lowercase(Locale.ROOT)
        return path.endsWith(".jpg") || path.endsWith(".jpeg") ||
            path.endsWith(".png") || path.endsWith(".webp") ||
            path.endsWith(".heic") || path.endsWith(".heif")
    }

    private fun startBatchOptimization(uris: List<Uri>) {
        if (isProcessing) {
            Toast.makeText(this, "جارٍ معالجة ملفات أخرى…", Toast.LENGTH_SHORT).show()
            return
        }
        val preset = currentPreset()
        val videoOptions = OptimizeOptions(colorPreset = preset)
        val total = uris.size
        setBusy(true)
        progressBar.progress = 0
        statusText.setTextColor(COLOR_TEXT_DIM)
        statusText.text = if (total > 1) {
            "جارٍ التحسين: ملف 1 من $total — 0%"
        } else {
            "جارٍ التحسين… 0%"
        }

        workerExecutor.execute {
            val outputs = ArrayList<Pair<Uri, Boolean>>()
            var failedCount = 0

            for ((idx, uri) in uris.withIndex()) {
                val currentNum = idx + 1
                val isImage = isImageUri(uri)
                try {
                    val outUri = if (isImage) {
                        PhotoOptimizer.optimize(
                            context = applicationContext,
                            sourceUri = uri,
                            preset = preset,
                            onProgress = { percent ->
                                updateProgressUi(currentNum, total, percent)
                            }
                        )
                    } else {
                        VideoOptimizer.optimize(
                            context = applicationContext,
                            sourceUri = uri,
                            options = videoOptions,
                            onProgress = { percent ->
                                updateProgressUi(currentNum, total, percent)
                            }
                        )
                    }
                    outputs.add(outUri to isImage)
                } catch (e: Exception) {
                    failedCount++
                    android.util.Log.e("SnapHD", "Optimization failed", e)
                }
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setBusy(false)
                if (outputs.isEmpty()) {
                    statusText.setTextColor(COLOR_ERROR)
                    statusText.text = "فشلت المعالجة"
                    Toast.makeText(this, "فشلت المعالجة", Toast.LENGTH_LONG).show()
                } else {
                    progressBar.progress = 100
                    statusText.setTextColor(COLOR_OK)
                    val base = when {
                        outputs.size == 1 && outputs.first().second -> "تم حفظ الصورة في Pictures/SnapHD ✓"
                        outputs.size == 1 -> "تم حفظ الفيديو في Movies/SnapHD ✓"
                        else -> "تم حفظ ${outputs.size} ملفات في SnapHD ✓"
                    }
                    val suffix = if (failedCount > 0) " (فشل $failedCount)" else ""
                    statusText.text = "$base$suffix"
                    shareToSnapchat(outputs)
                }
            }
        }
    }

    private fun updateProgressUi(currentNum: Int, total: Int, percent: Int) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            progressBar.progress = percent
            statusText.setTextColor(COLOR_TEXT_DIM)
            statusText.text = if (total > 1) {
                "جارٍ التحسين: ملف $currentNum من $total — $percent%"
            } else if (percent >= 100) {
                "اكتمل التحسين 100%"
            } else {
                "جارٍ التحسين… $percent%"
            }
        }
    }

    private fun shareToSnapchat(outputs: List<Pair<Uri, Boolean>>) {
        if (outputs.isEmpty()) return
        val allImages = outputs.all { it.second }
        val allVideos = outputs.none { it.second }
        val mime = when {
            allImages -> "image/jpeg"
            allVideos -> "video/mp4"
            else -> "*/*"
        }
        val uris = ArrayList(outputs.map { it.first })
        val shareIntent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uris.first())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mime
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        try {
            val directSnap = Intent(shareIntent).setPackage("com.snapchat.android")
            startActivity(directSnap)
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent.createChooser(shareIntent, "إرسال إلى سناب شات"))
            } catch (_: Exception) {
            }
        }
    }

    private fun setBusy(busy: Boolean) {
        isProcessing = busy
        if (busy) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        refreshControls()
    }

    private fun refreshControls() {
        val idle = !isProcessing
        pickButton.isEnabled = idle
        pickButton.alpha = if (idle) 1f else 0.5f
        for (i in 0 until presetGroup.childCount) {
            val child = presetGroup.getChildAt(i)
            child.isEnabled = idle
            child.alpha = if (idle) 1f else 0.5f
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun buildUi(): View {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(20), dp(18), dp(28))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        headerRow.addView(TextView(this).apply {
            text = "SnapHD"
            setTextColor(COLOR_ACCENT)
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
        })
        headerRow.addView(TextView(this).apply {
            text = "Owned by my_tx2"
            setTextColor(COLOR_TEXT_DIM)
            textSize = 12f
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setColor(COLOR_CARD)
                cornerRadius = dp(10).toFloat()
            }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(10) })

        content.addView(headerRow, matchWrap(0, 0, 0, dp(2)))
        content.addView(TextView(this).apply {
            text = "حسّن جودة الفيديو والصور تلقائياً قبل رفعها على سناب شات"
            setTextColor(COLOR_TEXT_DIM)
            textSize = 14f
        }, matchWrap(0, 0, 0, dp(18)))

        presetGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        val presets = listOf(
            "طبيعي خام" to ColorPreset.NATURAL,
            "SnapHD الذكي" to ColorPreset.SNAPHD_VIVID
        )
        var defaultPresetId = View.NO_ID
        for ((label, preset) in presets) {
            val radio = styledRadio(label)
            presetByRadioId[radio.id] = preset
            presetGroup.addView(radio, radioParams())
            if (preset == ColorPreset.SNAPHD_VIVID) defaultPresetId = radio.id
        }
        presetGroup.check(defaultPresetId)
        content.addView(card("نمط الألوان", presetGroup), matchWrap(0, 0, 0, dp(14)))

        pickButton = Button(this).apply {
            text = "اختيار فيديو أو صورة من المعرض"
            isAllCaps = false
            setTextColor(Color.BLACK)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            stateListAnimator = null
            background = GradientDrawable().apply {
                setColor(COLOR_ACCENT)
                cornerRadius = dp(16).toFloat()
            }
            setOnClickListener {
                if (!isProcessing) launchMediaPicker()
            }
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = false
            progressTintList = ColorStateList.valueOf(COLOR_ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(COLOR_TRACK)
        }
        statusText = TextView(this).apply {
            text = "اختر فيديو أو صورة أو شاركها من المعرض إلى SnapHD"
            setTextColor(COLOR_TEXT_DIM)
            textSize = 14f
            gravity = Gravity.CENTER
        }

        val actionCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_CARD)
                cornerRadius = dp(20).toFloat()
            }
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        actionCard.addView(
            pickButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56))
        )
        actionCard.addView(progressBar, matchWrap(0, dp(16), 0, 0).apply { height = dp(10) })
        actionCard.addView(statusText, matchWrap(0, dp(10), 0, 0))
        content.addView(actionCard, matchWrap(0, 0, 0, dp(12)))

        content.addView(TextView(this).apply {
            text = "الفيديو 1080p بإطارات تلقائية • الصور بجودة عالية تحت 5MB"
            setTextColor(COLOR_TEXT_DIM)
            textSize = 12f
            gravity = Gravity.CENTER
        }, matchWrap(0, dp(4), 0, 0))

        val root = ScrollView(this).apply {
            setBackgroundColor(COLOR_BG)
            isFillViewport = true
            clipToPadding = false
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(
                content,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        installInsets(root)
        return root
    }

    private fun matchWrap(left: Int, top: Int, right: Int, bottom: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(left, top, right, bottom) }
    }

    private fun radioParams(): RadioGroup.LayoutParams {
        return RadioGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun styledRadio(label: String): RadioButton {
        return RadioButton(this).apply {
            id = View.generateViewId()
            text = label
            textDirection = View.TEXT_DIRECTION_RTL
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setTextColor(COLOR_TEXT)
            textSize = 15f
            setPadding(dp(8), dp(10), dp(8), dp(10))
            buttonTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(COLOR_ACCENT, COLOR_TEXT_DIM)
            )
        }
    }

    private fun card(title: String, vararg children: View): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_CARD)
                cornerRadius = dp(20).toFloat()
            }
            setPadding(dp(16), dp(14), dp(16), dp(10))
        }
        card.addView(TextView(this).apply {
            text = title
            setTextColor(COLOR_ACCENT)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }, matchWrap(0, 0, 0, dp(6)))
        for (child in children) {
            card.addView(child)
        }
        return card
    }

    @Suppress("DEPRECATION")
    private fun installInsets(target: View) {
        target.setOnApplyWindowInsetsListener { view, insets ->
            val left: Int
            val top: Int
            val right: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                left = bars.left
                top = bars.top
                right = bars.right
                bottom = bars.bottom
            } else {
                left = insets.systemWindowInsetLeft
                top = insets.systemWindowInsetTop
                right = insets.systemWindowInsetRight
                bottom = insets.systemWindowInsetBottom
            }
            view.setPadding(left, top, right, bottom)
            insets
        }
    }
}

private object PhotoOptimizer {

    private const val MAX_LONG_EDGE = 2560
    private const val MAX_BYTES = 4_500_000

    fun optimize(
        context: Context,
        sourceUri: Uri,
        preset: ColorPreset,
        onProgress: (Int) -> Unit
    ): Uri {
        onProgress(10)
        val orientation = readExifOrientation(context, sourceUri)
        val decoded = decodeSampledBitmap(context, sourceUri, 4096)
            ?: throw IllegalStateException("تعذر قراءة الصورة")
        onProgress(35)

        val oriented = applyExifOrientation(decoded, orientation)
        if (oriented !== decoded) decoded.recycle()

        val scaled = scaleDownIfNeeded(oriented, MAX_LONG_EDGE)
        if (scaled !== oriented) oriented.recycle()
        onProgress(55)

        val processed = if (preset == ColorPreset.SNAPHD_VIVID) {
            applySnapHdVivid(scaled)
        } else {
            scaled
        }
        if (processed !== scaled) scaled.recycle()
        onProgress(80)

        val jpegBytes = compressUnderLimit(processed, MAX_BYTES)
        processed.recycle()
        onProgress(92)

        val savedUri = saveJpegToGallery(context, jpegBytes)
        onProgress(100)
        return savedUri
    }

    private fun readExifOrientation(context: Context, uri: Uri): Int {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
    }

    private fun decodeSampledBitmap(context: Context, uri: Uri, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
        var sample = 1
        val longest = max(bounds.outWidth, bounds.outHeight)
        while (longest / sample > maxDim) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, opts)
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
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    private fun scaleDownIfNeeded(src: Bitmap, maxLongEdge: Int): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxLongEdge) return src
        val ratio = maxLongEdge.toFloat() / longest.toFloat()
        val w = (src.width * ratio).roundToInt().coerceAtLeast(16)
        val h = (src.height * ratio).roundToInt().coerceAtLeast(16)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    private fun applySnapHdVivid(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val lumaLut = FloatArray(256)
        for (i in 0..255) {
            val v = i / 255f
            val lift = 0.045f * v * (1f - v) * (1f - v)
            val sCurve = 0.08f * v * (1f - v) * (v - 0.45f)
            lumaLut[i] = (v + lift + sCurve).coerceIn(0f, 1f)
        }

        val yPlane = FloatArray(w * h)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = ((c shr 16) and 0xFF) / 255f
            val g = ((c shr 8) and 0xFF) / 255f
            val b = (c and 0xFF) / 255f
            yPlane[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b
        }

        for (y in 0 until h) {
            val yUp = max(0, y - 1) * w
            val yMid = y * w
            val yDn = min(h - 1, y + 1) * w
            for (x in 0 until w) {
                val idx = yMid + x
                val c = pixels[idx]
                val a = (c ushr 24) and 0xFF
                var r = ((c shr 16) and 0xFF) / 255f
                var g = ((c shr 8) and 0xFF) / 255f
                var b = (c and 0xFF) / 255f

                val y0 = yPlane[idx]
                val xL = max(0, x - 1)
                val xR = min(w - 1, x + 1)
                val blur = (
                    2f * (yPlane[yUp + x] + yPlane[yDn + x] + yPlane[yMid + xL] + yPlane[yMid + xR]) +
                        yPlane[yUp + xL] + yPlane[yUp + xR] + yPlane[yDn + xL] + yPlane[yDn + xR]
                    ) * (1f / 12f)
                val detail = (y0 - blur).coerceIn(-0.08f, 0.08f)

                val lutIdx = (y0 * 255f).roundToInt().coerceIn(0, 255)
                val midMask = 4f * y0 * (1f - y0)
                val targetY = (lumaLut[lutIdx] + detail * 0.36f * midMask).coerceIn(0f, 1f)
                val scale = if (y0 > 1e-4f) (targetY / y0).coerceIn(0.65f, 1.45f) else 1f

                r = (r * scale).coerceIn(0f, 1f)
                g = (g * scale).coerceIn(0f, 1f)
                b = (b * scale).coerceIn(0f, 1f)

                val maxCh = max(r, max(g, b))
                val minCh = min(r, min(g, b))
                val sat = maxCh - minCh
                val isSkin = r > g && g > b && (r - b) > 0.06f && (r - g) < 0.35f
                val vibBoost = (if (isSkin) 0.06f else 0.16f) * (1f - sat.pow(1.2f)) * midMask
                val gray = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val chScale = 1f + vibBoost

                val outR = ((gray + (r - gray) * chScale) * 255f).roundToInt().coerceIn(0, 255)
                val outG = ((gray + (g - gray) * chScale) * 255f).roundToInt().coerceIn(0, 255)
                val outB = ((gray + (b - gray) * chScale) * 255f).roundToInt().coerceIn(0, 255)
                pixels[idx] = (a shl 24) or (outR shl 16) or (outG shl 8) or outB
            }
        }

        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, w, 0, 0, w, h)
        }
    }

    private fun compressUnderLimit(bitmap: Bitmap, maxBytes: Int): ByteArray {
        val baos = ByteArrayOutputStream()
        var quality = 95
        while (quality >= 75) {
            baos.reset()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            if (baos.size() <= maxBytes) break
            quality -= 4
        }
        return baos.toByteArray()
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
