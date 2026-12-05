package com.example.snaphq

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
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.example.snaphq.video.ColorPreset
import com.example.snaphq.video.OptimizeOptions
import com.example.snaphq.video.VideoOptimizer

private val COLOR_BG = Color.parseColor("#0E1117")
private val COLOR_CARD = Color.parseColor("#1A1F2B")
private val COLOR_ACCENT = Color.parseColor("#FFFC00")
private val COLOR_TEXT = Color.parseColor("#F2F4F8")
private val COLOR_TEXT_DIM = Color.parseColor("#9AA3B5")
private val COLOR_TRACK = Color.parseColor("#2B3242")
private val COLOR_ERROR = Color.parseColor("#FF6B6B")
private val COLOR_OK = Color.parseColor("#6BFF9E")

class MainActivity : ComponentActivity() {

    private val optimizer by lazy { VideoOptimizer(applicationContext) }

    private lateinit var platformGroup: RadioGroup
    private lateinit var presetGroup: RadioGroup
    private lateinit var motionSwitch: Switch
    private lateinit var pickButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView

    private var snapchatRadioId = View.NO_ID
    private var instagramRadioId = View.NO_ID
    private val presetByRadioId = LinkedHashMap<Int, ColorPreset>()
    private var isProcessing = false

    private val videoPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) startOptimization(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        refreshControls()
        if (savedInstanceState == null) handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uri = extractVideoUri(intent) ?: return
        if (uri.scheme == "content") {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) {
            } catch (e: IllegalArgumentException) {
            }
        }
        startOptimization(uri)
    }

    @Suppress("DEPRECATION")
    private fun extractVideoUri(intent: Intent?): Uri? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val stream: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
                }
                stream ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            }
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
    }

    private fun currentOptions(): OptimizeOptions {
        val fps = if (platformGroup.checkedRadioButtonId == instagramRadioId) 60 else 30
        val preset = presetByRadioId[presetGroup.checkedRadioButtonId] ?: ColorPreset.SNAPHD_VIVID
        return OptimizeOptions(
            targetFps = fps,
            colorPreset = preset,
            enableMotionBlur = motionSwitch.isChecked
        )
    }

    private fun startOptimization(uri: Uri) {
        if (isProcessing) {
            Toast.makeText(this, "جارٍ معالجة فيديو آخر…", Toast.LENGTH_SHORT).show()
            return
        }
        val options = currentOptions()
        setBusy(true)
        progressBar.progress = 0
        statusText.setTextColor(COLOR_TEXT_DIM)
        statusText.text = "جارٍ التحسين… 0%"

        optimizer.optimizeAndShareToSnapchat(
            sourceUri = uri,
            options = options,
            onProgress = { percent ->
                progressBar.progress = percent
                statusText.setTextColor(COLOR_TEXT_DIM)
                statusText.text = if (percent >= 100) "اكتمل التحسين 100%" else "جارٍ التحسين… $percent%"
            },
            onError = { error ->
                setBusy(false)
                statusText.setTextColor(COLOR_ERROR)
                statusText.text = "حدث خطأ: ${error.message ?: error.javaClass.simpleName}"
                Toast.makeText(this, "فشلت المعالجة", Toast.LENGTH_LONG).show()
            },
            onSuccess = {
                setBusy(false)
                progressBar.progress = 100
                statusText.setTextColor(COLOR_OK)
                statusText.text = "تم الحفظ في Movies/SnapHD ✓ — جارٍ فتح سناب شات"
            }
        )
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
        setGroupEnabled(platformGroup, idle)
        setGroupEnabled(presetGroup, idle)
        val blurApplicable = platformGroup.checkedRadioButtonId == snapchatRadioId
        motionSwitch.isEnabled = idle && blurApplicable
        motionSwitch.alpha = if (motionSwitch.isEnabled) 1f else 0.5f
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

        platformGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        val snapchatRadio = styledRadio("سناب شات (1080p 30fps)")
        val instagramRadio = styledRadio("إنستقرام / تيك توك (1080p 60fps)")
        snapchatRadioId = snapchatRadio.id
        instagramRadioId = instagramRadio.id
        platformGroup.addView(snapchatRadio, radioParams())
        platformGroup.addView(instagramRadio, radioParams())
        platformGroup.check(snapchatRadioId)
        platformGroup.setOnCheckedChangeListener { _, _ -> refreshControls() }
        content.addView(card("وضع المنصة", platformGroup), matchWrap(0, 0, 0, dp(12)))

        presetGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        val presets = listOf(
            "طبيعي خام" to ColorPreset.NATURAL,
            "SnapHD الذكي" to ColorPreset.SNAPHD_VIVID,
            "سينمائي دافئ" to ColorPreset.CINEMA_WARM,
            "تصوير LOG" to ColorPreset.LOG_REC709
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

        motionSwitch = Switch(this).apply {
            text = "نعومة الحركة السينمائية (48/60→30)"
            setTextColor(COLOR_TEXT)
            textSize = 15f
            isChecked = true
            setPadding(dp(4), dp(8), dp(4), dp(8))
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(COLOR_ACCENT, Color.parseColor("#9AA3B5"))
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.parseColor("#80FFFC00"), COLOR_TRACK)
            )
        }
        content.addView(card("الحركة", motionSwitch), matchWrap(0, 0, 0, dp(12)))

        pickButton = Button(this).apply {
            text = "اختيار فيديو من المعرض"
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
                if (!isProcessing) videoPicker.launch("video/*")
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
            text = "اختر فيديو أو شاركه من المعرض إلى SnapHD"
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
            text = "يُحفظ الفيديو الناتج في Movies/SnapHD"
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
