package com.example.snaphq

import android.content.ActivityNotFoundException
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
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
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

    private lateinit var targetGroup: RadioGroup
    private lateinit var platformGroup: RadioGroup
    private lateinit var presetGroup: RadioGroup
    private lateinit var pickButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView

    private var targetStreakRadioId = View.NO_ID
    private var targetStory4kRadioId = View.NO_ID
    private var fps30RadioId = View.NO_ID
    private var fps60RadioId = View.NO_ID
    private val presetByRadioId = LinkedHashMap<Int, ColorPreset>()
    private var isProcessing = false

    private val galleryPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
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

    private val fallbackPicker = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) startBatchOptimization(uris)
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

    private fun launchVideoPicker() {
        val samsungGallery = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "video/*"
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            setPackage("com.sec.android.gallery3d")
        }
        try {
            galleryPicker.launch(samsungGallery)
        } catch (_: ActivityNotFoundException) {
            fallbackPicker.launch("video/*")
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uris = extractVideoUris(intent)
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
    private fun extractVideoUris(intent: Intent?): List<Uri> {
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

    private fun currentOptions(): OptimizeOptions {
        val target = if (targetGroup.checkedRadioButtonId == targetStory4kRadioId) {
            OutputTarget.STORY_4K
        } else {
            OutputTarget.STREAK_1080P
        }
        val fps = if (platformGroup.checkedRadioButtonId == fps60RadioId) 60 else 30
        val preset = presetByRadioId[presetGroup.checkedRadioButtonId] ?: ColorPreset.SNAPHD_VIVID
        return OptimizeOptions(
            outputTarget = target,
            colorPreset = preset,
            targetFps = fps
        )
    }

    private fun startBatchOptimization(uris: List<Uri>) {
        if (isProcessing) {
            Toast.makeText(this, "جارٍ معالجة فيديو آخر…", Toast.LENGTH_SHORT).show()
            return
        }
        val options = currentOptions()
        val total = uris.size
        setBusy(true)
        progressBar.progress = 0
        statusText.setTextColor(COLOR_TEXT_DIM)
        statusText.text = if (total > 1) {
            "جارٍ التحسين: فيديو 1 من $total — 0%"
        } else {
            "جارٍ التحسين… 0%"
        }

        workerExecutor.execute {
            val outputs = ArrayList<Uri>()
            var failedCount = 0

            for ((idx, uri) in uris.withIndex()) {
                val currentNum = idx + 1
                try {
                    val outUri = VideoOptimizer.optimize(
                        context = applicationContext,
                        sourceUri = uri,
                        options = options,
                        onProgress = { percent ->
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                progressBar.progress = percent
                                statusText.setTextColor(COLOR_TEXT_DIM)
                                statusText.text = if (total > 1) {
                                    "جارٍ التحسين: فيديو $currentNum من $total — $percent%"
                                } else if (percent >= 100) {
                                    "اكتمل التحسين 100%"
                                } else {
                                    "جارٍ التحسين… $percent%"
                                }
                            }
                        }
                    )
                    outputs.add(outUri)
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
                    val base = if (outputs.size == 1) {
                        "تم الحفظ في Movies/SnapHD ✓"
                    } else {
                        "تم حفظ ${outputs.size} مقاطع في Movies/SnapHD ✓"
                    }
                    val suffix = if (failedCount > 0) " (فشل $failedCount)" else ""
                    statusText.text = "$base$suffix"
                    shareToSnapchat(outputs)
                }
            }
        }
    }

    private fun shareToSnapchat(outputs: List<Uri>) {
        if (outputs.isEmpty()) return
        val shareIntent = if (outputs.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, outputs.first())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "video/mp4"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(outputs))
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
        setGroupEnabled(targetGroup, idle)
        setGroupEnabled(platformGroup, idle)
        setGroupEnabled(presetGroup, idle)
    }

    private fun setGroupEnabled(group: RadioGroup, enabled: Boolean) {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            child.isEnabled = enabled
            child.alpha = if (enabled) 1f else 0.5f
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
            text = "حسّن جودة الفيديو قبل رفعه على سناب شات"
            setTextColor(COLOR_TEXT_DIM)
            textSize = 14f
        }, matchWrap(0, 0, 0, dp(18)))

        targetGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        val streakRadio = styledRadio("الستريك والمحادثات (1080p)")
        val story4kRadio = styledRadio("الستوري (4K فائق الوضوح)")
        targetStreakRadioId = streakRadio.id
        targetStory4kRadioId = story4kRadio.id
        targetGroup.addView(streakRadio, radioParams())
        targetGroup.addView(story4kRadio, radioParams())
        targetGroup.check(targetStreakRadioId)
        content.addView(card("وجهة الرفع", targetGroup), matchWrap(0, 0, 0, dp(12)))

        platformGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        val fps30Radio = styledRadio("سناب شات قياسي (30fps)")
        val fps60Radio = styledRadio("سلاسة فائقة (60fps)")
        fps30RadioId = fps30Radio.id
        fps60RadioId = fps60Radio.id
        platformGroup.addView(fps30Radio, radioParams())
        platformGroup.addView(fps60Radio, radioParams())
        platformGroup.check(fps60RadioId)
        content.addView(card("معدل الإطارات", platformGroup), matchWrap(0, 0, 0, dp(12)))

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
        content.addView(card("نمط الألوان", presetGroup), matchWrap(0, 0, 0, dp(12)))

        pickButton = Button(this).apply {
            text = "اختيار فيديو أو أكثر من المعرض"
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
                if (!isProcessing) launchVideoPicker()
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
            text = "اختر فيديو أو أكثر أو شاركه من المعرض إلى SnapHD"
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
            text = "المقاطع الأطول من 59 ثانية تنقسم تلقائياً • Movies/SnapHD"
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
