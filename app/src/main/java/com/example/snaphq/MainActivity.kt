package com.example.snaphq

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.example.snaphq.video.Phase1BFlags
import java.util.Locale
import java.util.concurrent.Executors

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
    private lateinit var v4Toggle: CheckBox
    private lateinit var v4ToggleNote: TextView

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

    private fun isV4ModeEnabled(): Boolean {
        return v4Toggle.isChecked && currentPreset() == ColorPreset.SNAPHD_VIVID
    }

    private fun refreshV4Availability() {
        val vividSelected = currentPreset() == ColorPreset.SNAPHD_VIVID
        v4Toggle.isEnabled = !isProcessing && vividSelected
        v4Toggle.alpha = if (!isProcessing && vividSelected) 1f else 0.45f
        v4ToggleNote.alpha = if (vividSelected) 1f else 0.45f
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
        val imageCount = uris.count(::isImageUri)
        val batchKind = when (imageCount) {
            uris.size -> "image"
            0 -> "video"
            else -> "mixed"
        }
        val effectiveUseV4 = preset == ColorPreset.SNAPHD_VIVID && v4Toggle.isChecked
        android.util.Log.i("SnapHD", "Start kind=$batchKind preset=$preset useV4=$effectiveUseV4")
        val useV4 = effectiveUseV4
        val videoFlags = if (useV4) Phase1BFlags.PILOT_V4 else Phase1BFlags.LEGACY
        val videoOptions = OptimizeOptions(
            colorPreset = preset,
            phase1b = videoFlags
        )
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
            var firstFailure: String? = null

            for ((idx, uri) in uris.withIndex()) {
                val currentNum = idx + 1
                val isImage = isImageUri(uri)
                try {
                    val outUri = if (isImage) {
                        PhotoOptimizer.optimize(
                            context = applicationContext,
                            sourceUri = uri,
                            preset = preset,
                            photoParityV2 = useV4 && preset == ColorPreset.SNAPHD_VIVID,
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
                } catch (e: Throwable) {
                    failedCount++
                    if (firstFailure == null) {
                        val loc = e.stackTrace.asSequence()
                            .filter { it.className.contains("snaphq") }
                            .take(3)
                            .joinToString(" <- ") { "${it.fileName}:${it.lineNumber}" }
                            .let { if (it.isEmpty()) "" else " ($it)" }
                        firstFailure = "${e.javaClass.simpleName} - ${e.message}${loc}"
                    }
                    android.util.Log.e("SnapHD", "Optimization failed for $uri", e)
                }
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setBusy(false)
                if (outputs.isEmpty()) {
                    statusText.setTextColor(COLOR_ERROR)
                    val detail = firstFailure ?: "Unknown error"
                    statusText.text = "فشلت المعالجة: $detail"
                    Toast.makeText(this, "فشلت المعالجة: $detail", Toast.LENGTH_LONG).show()
                } else {
                    progressBar.progress = 100
                    statusText.setTextColor(COLOR_OK)
                    val base = when {
                        outputs.size == 1 && outputs.first().second -> "تم حفظ الصورة في Pictures/SnapHD ✓"
                        outputs.size == 1 -> "تم حفظ الفيديو في Movies/SnapHD ✓"
                        else -> "تم حفظ ${outputs.size} ملفات في SnapHD ✓"
                    }
                    val suffix = if (failedCount > 0) " (فشل $failedCount: ${firstFailure ?: "Unknown error"})" else ""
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
        val clip = ClipData.newUri(contentResolver, "SnapHD", uris.first()).apply {
            for (i in 1 until uris.size) {
                addItem(ClipData.Item(uris[i]))
            }
        }
        val shareIntent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uris.first())
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mime
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                clipData = clip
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
        refreshV4Availability()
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

        v4Toggle = CheckBox(this).apply {
            text = "معالجة V4 المتقدمة (مقارنة A/B)"
            isChecked = true
            textDirection = View.TEXT_DIRECTION_RTL
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setTextColor(COLOR_TEXT)
            textSize = 14f
            setPadding(dp(8), dp(8), dp(8), dp(8))
            buttonTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(COLOR_ACCENT, COLOR_TEXT_DIM)
            )
            setOnCheckedChangeListener { _, _ -> refreshV4Availability() }
        }
        v4ToggleNote = TextView(this).apply {
            text = "مفعّل افتراضياً على SnapHD الذكي؛ أوقفه لتجربة Legacy على نفس الملف."
            setTextColor(COLOR_TEXT_DIM)
            textSize = 11f
            setPadding(dp(8), 0, dp(8), dp(6))
        }
        presetGroup.setOnCheckedChangeListener { _, _ -> refreshV4Availability() }
        content.addView(
            card("نمط الألوان", presetGroup, v4Toggle, v4ToggleNote),
            matchWrap(0, 0, 0, dp(14))
        )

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
            text = "الفيديو 1080p بإطارات تلقائية • الصور بالدقة الكاملة sRGB نظيفة"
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
