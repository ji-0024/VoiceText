package com.example.voicefloat

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.voicefloat.format.LocalTextFormatter
import com.example.voicefloat.format.PromptMode
import com.example.voicefloat.format.ReplacementPreset
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.Locale

/**
 * Clean settings & setup screen for AI Voice Keyboard (IME) with 4-provider dropdown switching
 * (Haas-ja-v1.5 offline default + Gemini Live / AmiVoice / Deepgram online WebSocket streaming).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs

    private lateinit var statusText: TextView
    private lateinit var statusHintText: TextView
    private lateinit var micPermButton: Button
    private lateinit var recopyButton: Button

    // 4-provider dropdown & conditional provider configuration panels
    private lateinit var providerSpinner: Spinner
    private var isUpdatingProviderSpinner = false
    private lateinit var haasConfigPanel: LinearLayout
    private lateinit var geminiConfigPanel: LinearLayout
    private lateinit var amivoiceConfigPanel: LinearLayout
    private lateinit var deepgramConfigPanel: LinearLayout

    // Haas offline model management & tuning
    private lateinit var haasModelStatusText: TextView
    private lateinit var haasProgressBar: ProgressBar
    private lateinit var haasDownloadButton: Button
    private lateinit var haasDeleteButton: Button
    private lateinit var haasInferenceRadioGroup: RadioGroup
    private lateinit var haasInferenceBatchRadio: RadioButton
    private lateinit var haasInferenceStreamRadio: RadioButton
    private lateinit var haasXnnpackSwitch: SwitchCompat
    private lateinit var haasLatencyRadioGroup: RadioGroup
    private lateinit var haasLatencyFastRadio: RadioButton
    private lateinit var haasLatencyBalancedRadio: RadioButton
    private lateinit var haasLatencyAccurateRadio: RadioButton
    private lateinit var haasModeRadioGroup: RadioGroup
    private lateinit var haasModeIntendedRadio: RadioButton
    private lateinit var haasModeVerbatimRadio: RadioButton
    private lateinit var haasThreadsInput: EditText
    private lateinit var haasIdleReleaseInput: EditText

    // Online provider API key inputs & options
    private lateinit var apiKeyInput: EditText
    private lateinit var liveModelSpinner: Spinner
    private var isUpdatingLiveModelSpinner: Boolean = false
    private lateinit var amivoiceApiKeyInput: EditText
    private lateinit var amivoiceNoLogSwitch: SwitchCompat
    private lateinit var deepgramApiKeyInput: EditText
    private lateinit var imeAutoStartSwitch: SwitchCompat
    private lateinit var imeAutoReturnSwitch: SwitchCompat
    private lateinit var whisperModeSwitch: SwitchCompat
    private lateinit var whisperBoostRadioGroup: RadioGroup
    private lateinit var whisperBoostNormalRadio: RadioButton
    private lateinit var whisperBoostStrongRadio: RadioButton
    private lateinit var whisperBoostMaxRadio: RadioButton
    private lateinit var myVoiceStatusText: TextView
    private lateinit var myVoiceProgressBar: ProgressBar
    private lateinit var myVoiceDownloadButton: Button
    private lateinit var myVoiceEnrollButton: Button
    private lateinit var myVoiceFocusSwitch: SwitchCompat
    private lateinit var myVoiceStrengthRadioGroup: RadioGroup
    private lateinit var myVoiceStrengthLightRadio: RadioButton
    private lateinit var myVoiceStrengthMediumRadio: RadioButton
    private lateinit var myVoiceStrengthMaxRadio: RadioButton
    private lateinit var myVoiceGateSwitch: SwitchCompat
    private lateinit var myVoiceGateThresholdRadioGroup: RadioGroup
    private lateinit var myVoiceGateLooseRadio: RadioButton
    private lateinit var myVoiceGateStandardRadio: RadioButton
    private lateinit var myVoiceGateStrictRadio: RadioButton
    private lateinit var myVoiceDeleteButton: Button
    private lateinit var lineBreakRadioGroup: RadioGroup
    private lateinit var lineBreakNoneRadio: RadioButton
    private lateinit var lineBreakSingleRadio: RadioButton
    private lateinit var lineBreakBlankLineRadio: RadioButton
    private lateinit var promptModeRadioGroup: RadioGroup
    private lateinit var promptModeStandardRadio: RadioButton
    private lateinit var promptModeLightRadio: RadioButton
    private lateinit var contextBeforeCursorSwitch: SwitchCompat
    private lateinit var autoAppToneSwitch: SwitchCompat
    private lateinit var fixedReplacementsSwitch: SwitchCompat
    private lateinit var fixedRulesSummaryText: TextView
    private lateinit var haasPostFormatGeminiSwitch: SwitchCompat
    private lateinit var smartModeSwitch: SwitchCompat
    private lateinit var postFormatSwitch: SwitchCompat
    private lateinit var fastStreamingFormatSwitch: SwitchCompat
    private lateinit var smartShortBypassSwitch: SwitchCompat
    private lateinit var formatModelSpinner: Spinner
    private var isUpdatingFormatModelSpinner: Boolean = false
    private lateinit var systemPromptSummaryText: TextView

    // On-device My Voice enrollment capture state
    private val uiHandler = Handler(Looper.getMainLooper())
    private val enrollRecorder = AudioStreamRecorder()
    private val enrollLock = Any()
    private var enrollBuffer = ByteArrayOutputStream()
    private var isEnrollingVoice = false
    private var enrollStartMs = 0L

    private val enrollTickerRunnable = object : Runnable {
        override fun run() {
            if (!isEnrollingVoice) return
            val elapsedSec = (SystemClock.uptimeMillis() - enrollStartMs) / 1000.0
            myVoiceEnrollButton.text = String.format(
                Locale.US,
                "⏹ 録音停止して登録（%.1f秒 / 推奨5〜10秒）",
                elapsedSec
            )
            if (elapsedSec >= MAX_ENROLL_CAPTURE_SEC) {
                stopVoiceEnrollmentAndSave()
            } else {
                uiHandler.postDelayed(this, 100L)
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true || hasAudioPermission()
        updateStatusSummary()
        if (!micGranted) {
            Toast.makeText(this, "マイク権限が拒否されました", Toast.LENGTH_SHORT).show()
        }
    }

    private val importRulesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            handleImportRulesFromUri(uri)
        }
    }

    private val exportRulesLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            handleExportRulesToUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.example.voicefloat.format.KanjiReadingMatcher.initAsync(this)
        prefs = Prefs(this)

        // Keep status bar icons white on top of the solid dark header bar
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = false

        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val pad = dpToPx(16)
        val headerPadV = dpToPx(12)
        val baseBottomPad = dpToPx(48)

        // Fixed opaque dark top header covering the status bar area so scrolled content
        // NEVER bleeds through behind the notification bar on Android 15 edge-to-edge.
        val topHeaderBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#181A20"))
            elevation = dpToPx(4).toFloat()
            setPadding(pad, headerPadV, pad, headerPadV)
        }
        topHeaderBar.addView(
            TextView(this).apply {
                text = "VoiceText 設定"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                setTypeface(null, Typeface.BOLD)
            }
        )
        rootLayout.addView(
            topHeaderBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val scrollView = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dpToPx(12), pad, baseBottomPad)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Apply top inset to the opaque fixed header bar, and bottom/side insets to scrollable content.
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { _, windowInsets ->
            val topBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            val bottomAndSides = windowInsets.getInsets(
                WindowInsetsCompat.Type.navigationBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            topHeaderBar.setPadding(
                pad + topBars.left,
                headerPadV + topBars.top,
                pad + topBars.right,
                headerPadV
            )
            // Shrink rootLayout above navigation bar & IME so the ScrollView viewport never
            // extends behind system bars or gets clipped at the bottom.
            rootLayout.setPadding(0, 0, 0, bottomAndSides.bottom)
            container.setPadding(
                pad + bottomAndSides.left,
                dpToPx(12),
                pad + bottomAndSides.right,
                baseBottomPad
            )
            WindowInsetsCompat.CONSUMED
        }

        // Status summary
        statusText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dpToPx(4))
        }
        container.addView(statusText)

        statusHintText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#D32F2F"))
            setPadding(0, 0, 0, dpToPx(10))
        }
        container.addView(statusHintText)

        // Mic permission button (visible only when not yet granted)
        micPermButton = Button(this).apply {
            text = "マイク権限を許可する"
            visibility = View.GONE
            setOnClickListener {
                permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            }
        }
        container.addView(micPermButton, matchWrapParams(bottomMarginDp = 8))

        // Quick re-copy button for the latest dictation
        recopyButton = Button(this).apply {
            text = "直前の文字起こしを再コピー"
            visibility = View.GONE
            setOnClickListener {
                val latest = prefs.lastTranscript
                if (latest.isNotEmpty()) {
                    val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, latest))
                    Toast.makeText(this@MainActivity, "クリップボードに再コピーしました", Toast.LENGTH_SHORT).show()
                }
            }
        }
        container.addView(recopyButton, matchWrapParams(bottomMarginDp = 8))

        // 1-tap quick dictionary registration right at the top (zero scrolling from keyboard ⚙!)
        container.addView(
            Button(this).apply {
                text = "＋ 誤変換をすぐ辞書登録（直前の認識文から引用可）"
                setOnClickListener { showAddSingleRuleDialog() }
            },
            matchWrapParams(bottomMarginDp = 12)
        )

        // Voice Keyboard setup buttons
        container.addView(
            Button(this).apply {
                text = "① 音声キーボードを有効にする（画面上のキーボード設定）"
                setOnClickListener {
                    saveSettings()
                    ensureMicPermission()
                    startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                }
            },
            matchWrapParams(bottomMarginDp = 8)
        )

        container.addView(
            Button(this).apply {
                text = "② キーボードを切り替えて試す（入力方法を選択）"
                setOnClickListener {
                    saveSettings()
                    ensureMicPermission()
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showInputMethodPicker()
                }
            },
            matchWrapParams(bottomMarginDp = 8)
        )

        imeAutoStartSwitch = SwitchCompat(this).apply {
            text = "音声キーボードへ切り替えたら自動で録音開始"
            isChecked = prefs.imeAutoStartRecording
            setPadding(0, dpToPx(4), 0, dpToPx(4))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.imeAutoStartRecording = isChecked
            }
        }
        container.addView(imeAutoStartSwitch, matchWrapParams(bottomMarginDp = 4))

        imeAutoReturnSwitch = SwitchCompat(this).apply {
            text = "入力完了・検索後・閉じたときに自動で元のキーボード（ATOK等）へ戻す"
            isChecked = prefs.imeAutoReturnToPrevious
            setPadding(0, dpToPx(4), 0, dpToPx(8))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.imeAutoReturnToPrevious = isChecked
            }
        }
        container.addView(imeAutoReturnSwitch, matchWrapParams(bottomMarginDp = 8))

        // Whisper Capture Mode card (common to all engines)
        val whisperCard = makeSectionCard()
        whisperCard.addView(makeSectionHeader("ささやき集音モード（全エンジン共通）"))
        whisperModeSwitch = SwitchCompat(this).apply {
            text = "ささやき集音モードを有効にする（小声増幅＋息ノイズ低減）"
            isChecked = prefs.enableWhisperMode
            setPadding(0, dpToPx(2), 0, dpToPx(6))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.enableWhisperMode = isChecked
            }
        }
        whisperCard.addView(whisperModeSwitch, matchWrapParams(bottomMarginDp = 6))

        whisperCard.addView(makeLabel("集音ブースト強度（キーボード右上の 🤫 ボタンでも1タップ切替可）"))
        whisperBoostRadioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        whisperBoostNormalRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "標準ブースト（+10dB・自然な小声向け）"
        }
        whisperBoostStrongRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "強ブースト（+16dB・極小声向け・推奨）"
        }
        whisperBoostMaxRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "最大ブースト（+22dB・息を殺した声向け）"
        }
        whisperBoostRadioGroup.addView(whisperBoostNormalRadio)
        whisperBoostRadioGroup.addView(whisperBoostStrongRadio)
        whisperBoostRadioGroup.addView(whisperBoostMaxRadio)
        applyWhisperBoostSelectionToUi(prefs.whisperBoostLevel)
        whisperBoostRadioGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.whisperBoostLevel = when (checkedId) {
                whisperBoostNormalRadio.id -> WhisperAudioProcessor.BOOST_NORMAL
                whisperBoostMaxRadio.id -> WhisperAudioProcessor.BOOST_MAX
                else -> WhisperAudioProcessor.BOOST_STRONG
            }
        }
        whisperCard.addView(whisperBoostRadioGroup, matchWrapParams(bottomMarginDp = 2))
        container.addView(whisperCard, matchWrapParams(bottomMarginDp = 12))

        // =====================================================================
        // My Voice (Haas Speaker Voiceprint Focus Mode — 100% On-Device)
        // =====================================================================
        val myVoiceCard = makeSectionCard()
        myVoiceCard.addView(makeSectionHeader("マイボイス（Haas 声紋フォーカス・自分の声優先）"))

        myVoiceStatusText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dpToPx(6))
        }
        myVoiceCard.addView(myVoiceStatusText)

        myVoiceProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        myVoiceCard.addView(myVoiceProgressBar, matchWrapParams(bottomMarginDp = 8))

        myVoiceDownloadButton = Button(this).apply {
            text = "声紋モデルをダウンロード（約49MB）"
            setOnClickListener { handleSpeakerModelDownloadClick() }
        }
        myVoiceCard.addView(myVoiceDownloadButton, matchWrapParams(bottomMarginDp = 6))

        myVoiceEnrollButton = Button(this).apply {
            text = "🎤 マイボイスを録音して登録（約10秒）"
            setOnClickListener { handleMyVoiceEnrollClick() }
        }
        myVoiceCard.addView(myVoiceEnrollButton, matchWrapParams(bottomMarginDp = 6))

        // On-screen reading guide (natural colloquial Japanese with voiced sounds & yoon for rich voiceprint features)
        val guideBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(8).toFloat()
            setColor(Color.parseColor("#1800796B"))
            setStroke(dpToPx(1), Color.parseColor("#4400796B"))
        }
        val enrollGuideBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = guideBg
            setPadding(dpToPx(10), dpToPx(8), dpToPx(10), dpToPx(8))
        }
        enrollGuideBox.addView(
            TextView(this).apply {
                text = "📖 登録用おすすめセリフ（約8〜10秒・静かな場所で普段のはっきりした声で読む）"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(null, Typeface.BOLD)
                setPadding(0, 0, 0, dpToPx(4))
            }
        )
        enrollGuideBox.addView(
            TextView(this).apply {
                text = "「じゃあ、来週の水曜日に事務所へ行って、社長と利用者さんの資料をちゃんと調整しときますね。場所は大丈夫かな？ちょっと急ぎの連絡だけど、準備でき次第すぐ写真も送っちゃうね。」"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            }
        )
        myVoiceCard.addView(enrollGuideBox, matchWrapParams(bottomMarginDp = 8))

        myVoiceFocusSwitch = SwitchCompat(this).apply {
            text = "マイボイスを有効にする（Haas認識時に自分の声を優先）"
            isChecked = prefs.enableMyVoiceFocus
            setPadding(0, dpToPx(2), 0, dpToPx(6))
            setOnCheckedChangeListener { _, isChecked ->
                if (isChecked && !HaasVoiceprintManager.hasVoiceprint(this@MainActivity)) {
                    this.isChecked = false
                    Toast.makeText(
                        this@MainActivity,
                        "先に「マイボイスを録音して登録」を完了してください",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    prefs.enableMyVoiceFocus = isChecked
                }
            }
        }
        myVoiceCard.addView(myVoiceFocusSwitch, matchWrapParams(bottomMarginDp = 6))

        myVoiceStrengthRadioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        myVoiceCard.addView(makeLabel("声紋フォーカスの強さ（キーボード上部の 👤 でも切替可）"))
        myVoiceStrengthLightRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "弱（0.55・ささやきモード併用向け）"
        }
        myVoiceStrengthMediumRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "標準（0.80・バランス）"
        }
        myVoiceStrengthMaxRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "最大（1.00・周囲の会話/テレビを強く遮断・推奨）"
        }
        myVoiceStrengthRadioGroup.addView(myVoiceStrengthLightRadio)
        myVoiceStrengthRadioGroup.addView(myVoiceStrengthMediumRadio)
        myVoiceStrengthRadioGroup.addView(myVoiceStrengthMaxRadio)
        applyMyVoiceStrengthSelectionToUi(prefs.myVoiceFocusStrength)
        myVoiceStrengthRadioGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.myVoiceFocusStrength = when (checkedId) {
                myVoiceStrengthLightRadio.id -> Prefs.MY_VOICE_STRENGTH_LIGHT
                myVoiceStrengthMediumRadio.id -> Prefs.MY_VOICE_STRENGTH_MEDIUM
                else -> Prefs.MY_VOICE_STRENGTH_MAX
            }
        }
        myVoiceCard.addView(myVoiceStrengthRadioGroup, matchWrapParams(bottomMarginDp = 8))

        myVoiceGateSwitch = SwitchCompat(this).apply {
            text = "他人・テレビ音声ブロック（声紋一致度で除外・推奨）"
            isChecked = prefs.enableMyVoiceGate
            setPadding(0, dpToPx(2), 0, dpToPx(4))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.enableMyVoiceGate = isChecked
            }
        }
        myVoiceCard.addView(myVoiceGateSwitch, matchWrapParams(bottomMarginDp = 4))

        myVoiceCard.addView(makeLabel("他人音声ブロックの厳しさ"))
        myVoiceGateThresholdRadioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        myVoiceGateLooseRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "ゆるめ（0.45・小声/早口を弾きにくい）"
        }
        myVoiceGateStandardRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "標準（0.55・テレビや別人の声を除外・推奨）"
        }
        myVoiceGateStrictRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "厳しめ（0.65・騒がしい環境で強く除外）"
        }
        myVoiceGateThresholdRadioGroup.addView(myVoiceGateLooseRadio)
        myVoiceGateThresholdRadioGroup.addView(myVoiceGateStandardRadio)
        myVoiceGateThresholdRadioGroup.addView(myVoiceGateStrictRadio)
        applyMyVoiceGateThresholdSelectionToUi(prefs.myVoiceGateThreshold)
        myVoiceGateThresholdRadioGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.myVoiceGateThreshold = when (checkedId) {
                myVoiceGateLooseRadio.id -> Prefs.MY_VOICE_GATE_LOOSE
                myVoiceGateStrictRadio.id -> Prefs.MY_VOICE_GATE_STRICT
                else -> Prefs.MY_VOICE_GATE_STANDARD
            }
        }
        myVoiceCard.addView(myVoiceGateThresholdRadioGroup, matchWrapParams(bottomMarginDp = 6))

        myVoiceDeleteButton = Button(this).apply {
            text = "登録済みのマイボイス声紋を削除"
            visibility = View.GONE
            setOnClickListener {
                HaasVoiceprintManager.deleteVoiceprint(this@MainActivity)
                HaasOnnxEngine.releaseSpeakerSessionAsync()
                prefs.enableMyVoiceFocus = false
                myVoiceFocusSwitch.isChecked = false
                Toast.makeText(this@MainActivity, "マイボイス声紋を削除しました", Toast.LENGTH_SHORT).show()
                updateMyVoiceUi()
            }
        }
        myVoiceCard.addView(myVoiceDeleteButton, matchWrapParams(bottomMarginDp = 4))

        myVoiceCard.addView(
            TextView(this).apply {
                text = "※ 声紋データは端末内のみに保存され外部送信されません。普段のはっきりした声だけで8〜10秒登録すると、テレビや他人の声との識別精度が最も高くなります。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }
        )
        container.addView(myVoiceCard, matchWrapParams(bottomMarginDp = 12))

        // Period line-break readability setting (common to all engines)
        val lineBreakCard = makeSectionCard()
        lineBreakCard.addView(makeSectionHeader("句点ごとの改行設定（全エンジン共通・第3層）"))
        lineBreakRadioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        lineBreakNoneRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "なし（取得テキストをそのまま挿入）"
        }
        lineBreakSingleRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "1行改行（句点「。」ごとに改行）"
        }
        lineBreakBlankLineRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "空行あり（句点「。」ごとに空行を挿入・デフォルト）"
        }
        lineBreakRadioGroup.addView(lineBreakNoneRadio)
        lineBreakRadioGroup.addView(lineBreakSingleRadio)
        lineBreakRadioGroup.addView(lineBreakBlankLineRadio)
        applyLineBreakSelectionToUi(prefs.lineBreakMode)
        lineBreakRadioGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.lineBreakMode = when (checkedId) {
                lineBreakNoneRadio.id -> LineBreakMode.NONE
                lineBreakSingleRadio.id -> LineBreakMode.SINGLE
                else -> LineBreakMode.BLANK_LINE
            }
        }
        lineBreakCard.addView(lineBreakRadioGroup, matchWrapParams(bottomMarginDp = 10))

        // Prompt mode & context/tone integration (SPEC_AQUA_FORMATTER.md)
        lineBreakCard.addView(makeLabel("整文プロンプトモード（AI整文ON時に適用）"))
        promptModeRadioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        promptModeStandardRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "標準版（精度重視・デフォルト）"
        }
        promptModeLightRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "超軽量版（速度・トークン節約）"
        }
        promptModeRadioGroup.addView(promptModeStandardRadio)
        promptModeRadioGroup.addView(promptModeLightRadio)
        applyPromptModeSelectionToUi(prefs.promptMode)
        promptModeRadioGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.promptMode = if (checkedId == promptModeLightRadio.id) {
                PromptMode.LIGHT
            } else {
                PromptMode.STANDARD
            }
        }
        lineBreakCard.addView(promptModeRadioGroup, matchWrapParams(bottomMarginDp = 8))

        contextBeforeCursorSwitch = SwitchCompat(this).apply {
            text = "カーソル直前の文脈を参照する（最大100文字・パスワード欄除外）"
            isChecked = prefs.enableContextBeforeCursor
            setPadding(0, dpToPx(2), 0, dpToPx(4))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.enableContextBeforeCursor = isChecked
            }
        }
        lineBreakCard.addView(contextBeforeCursorSwitch, matchWrapParams(bottomMarginDp = 4))

        autoAppToneSwitch = SwitchCompat(this).apply {
            text = "アプリ別にトーンを自動切替する（ビジネス / チャット / メモ）"
            isChecked = prefs.enableAutoAppTone
            setPadding(0, dpToPx(2), 0, dpToPx(2))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.enableAutoAppTone = isChecked
            }
        }
        lineBreakCard.addView(autoAppToneSwitch, matchWrapParams(bottomMarginDp = 2))
        container.addView(lineBreakCard, matchWrapParams(bottomMarginDp = 12))

        // =====================================================================
        // Layer 3: Offline Fixed Replacement Rules & SAF Import/Export Card
        // =====================================================================
        val fixedRulesCard = makeSectionCard()
        fixedRulesCard.addView(makeSectionHeader("ユーザー辞書・置換ルール（オフライン対応・0ms）"))

        fixedReplacementsSwitch = SwitchCompat(this).apply {
            text = "ユーザー辞書（置換ルール）を使う"
            isChecked = prefs.enableFixedReplacements
            setPadding(0, dpToPx(2), 0, dpToPx(6))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.enableFixedReplacements = isChecked
            }
        }
        fixedRulesCard.addView(fixedReplacementsSwitch, matchWrapParams(bottomMarginDp = 6))

        fixedRulesSummaryText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Color.parseColor("#546E7A"))
        }
        fixedRulesCard.addView(fixedRulesSummaryText, matchWrapParams(bottomMarginDp = 8))

        fixedRulesCard.addView(
            Button(this).apply {
                text = "📋 一覧で編集・削除・追加（別窓）"
                setOnClickListener { showRulesListDialog() }
            },
            matchWrapParams(bottomMarginDp = 8)
        )
        updateFixedRulesSummary()

        val ioButtonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val importBtn = Button(this).apply {
            text = "ファイルからインポート"
            setOnClickListener {
                saveSettings()
                try {
                    importRulesLauncher.launch(
                        arrayOf("text/*", "text/csv", "text/plain", "application/octet-stream")
                    )
                } catch (_: Throwable) {
                    Toast.makeText(
                        this@MainActivity,
                        "ファイル選択画面を開けませんでした",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        val exportBtn = Button(this).apply {
            text = "エクスポート"
            setOnClickListener {
                saveSettings()
                try {
                    exportRulesLauncher.launch(DEFAULT_RULES_EXPORT_FILENAME)
                } catch (_: Throwable) {
                    Toast.makeText(
                        this@MainActivity,
                        "保存先選択画面を開けませんでした",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        ioButtonRow.addView(
            importBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                marginEnd = dpToPx(6)
            }
        )
        ioButtonRow.addView(
            exportBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f)
        )
        fixedRulesCard.addView(ioButtonRow, matchWrapParams(bottomMarginDp = 6))

        fixedRulesCard.addView(
            Button(this).apply {
                text = "業界別プリセットを追記・削除"
                setOnClickListener {
                    showIndustryPresetPickerDialog()
                }
            },
            matchWrapParams(bottomMarginDp = 2)
        )
        container.addView(fixedRulesCard, matchWrapParams(bottomMarginDp = 12))

        container.addView(
            TextView(this).apply {
                text = "※ ユーザー補助や重ねて表示は一切使用しないため、PayPay や銀行アプリでも警告なしで動作します。キーボード右上のエンジンボタンで Haas / Gemini / AmiVoice / Deepgram を1タップ切替できます。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, 0, 0, dpToPx(14))
            }
        )

        // =====================================================================
        // 4-Provider Dropdown Selector Card (Conditional Provider Panels)
        // =====================================================================
        val engineCard = makeSectionCard()
        engineCard.addView(makeSectionHeader("音声認識エンジン（4択プルダウン）"))

        val providerLabels = AsrProvider.entries.map { it.displayName }
        val spinnerAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            providerLabels
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        providerSpinner = Spinner(this).apply {
            adapter = spinnerAdapter
        }
        isUpdatingProviderSpinner = true
        providerSpinner.setSelection(
            AsrProvider.entries.indexOf(prefs.asrProvider).coerceAtLeast(0),
            false
        )
        isUpdatingProviderSpinner = false
        providerSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isUpdatingProviderSpinner) return
                val selected = AsrProvider.entries.getOrElse(position) { AsrProvider.HAAS_OFFLINE }
                prefs.asrProvider = selected
                updateProviderPanelsVisibility(selected)
                updateStatusSummary()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        engineCard.addView(providerSpinner, matchWrapParams(bottomMarginDp = 12))

        // --- Panel 1: Haas-ja-v1.5 Offline (No API key fields shown) ---
        haasConfigPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val ram = prefs.detectedRamProfile
        val idleLabel = if (ram.defaultIdleReleaseSec == 0) "完全常駐 (0秒)" else "${ram.defaultIdleReleaseSec}秒で自動解放"
        haasConfigPanel.addView(
            TextView(this).apply {
                text = String.format(
                    Locale.US,
                    "端末RAM自動チューニング: %s (約%.1fGB) → 初期値: %s / %dスレッド",
                    ram.tierLabel,
                    ram.totalRamGb,
                    idleLabel,
                    ram.defaultNumThreads
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#1565C0"))
                setPadding(0, 0, 0, dpToPx(8))
            }
        )

        // Haas Model Management
        haasModelStatusText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dpToPx(6))
        }
        haasConfigPanel.addView(haasModelStatusText)

        haasProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        haasConfigPanel.addView(haasProgressBar, matchWrapParams(bottomMarginDp = 8))

        haasDownloadButton = Button(this).apply {
            text = "Haasモデルをダウンロード（約685MB）"
            setOnClickListener { handleHaasDownloadClick() }
        }
        haasConfigPanel.addView(haasDownloadButton, matchWrapParams(bottomMarginDp = 6))

        haasDeleteButton = Button(this).apply {
            text = "ダウンロード済みHaasモデルを削除"
            visibility = View.GONE
            setOnClickListener {
                HaasModelManager.deleteModel(this@MainActivity)
                Toast.makeText(this@MainActivity, "Haasモデルを削除しました", Toast.LENGTH_SHORT).show()
                updateHaasModelUi()
                updateStatusSummary()
            }
        }
        haasConfigPanel.addView(haasDeleteButton, matchWrapParams(bottomMarginDp = 10))

        // Haas Tuning
        haasConfigPanel.addView(makeLabel("Haas 推論方式（デフォルト: 一括高速・推奨）"))
        haasInferenceRadioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        haasInferenceBatchRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "一括高速モード（推奨・録音中CPU 0%→停止時に一括確定）"
        }
        haasInferenceStreamRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "逐次ストリーミング（録音中プレビューあり・負荷高）"
        }
        haasInferenceRadioGroup.addView(haasInferenceBatchRadio)
        haasInferenceRadioGroup.addView(haasInferenceStreamRadio)
        if (prefs.haasInferenceMode == Prefs.HAAS_INFERENCE_STREAM) {
            haasInferenceStreamRadio.isChecked = true
        } else {
            haasInferenceBatchRadio.isChecked = true
        }
        haasInferenceRadioGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.haasInferenceMode = if (checkedId == haasInferenceStreamRadio.id) {
                Prefs.HAAS_INFERENCE_STREAM
            } else {
                Prefs.HAAS_INFERENCE_BATCH
            }
        }
        haasConfigPanel.addView(haasInferenceRadioGroup, matchWrapParams(bottomMarginDp = 8))

        haasXnnpackSwitch = SwitchCompat(this).apply {
            text = "XNNPACK 高速化を有効にする（OFFで標準CPU MLASを使用）"
            isChecked = prefs.haasUseXnnpack
            setPadding(0, dpToPx(2), 0, dpToPx(6))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.haasUseXnnpack = isChecked
            }
        }
        haasConfigPanel.addView(haasXnnpackSwitch, matchWrapParams(bottomMarginDp = 4))

        haasPostFormatGeminiSwitch = SwitchCompat(this).apply {
            text = "Haas出力をGeminiで再整文する（デフォルトOFF・要Geminiキー）"
            isChecked = prefs.postFormatWithGemini
            setPadding(0, dpToPx(2), 0, dpToPx(6))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.postFormatWithGemini = isChecked
            }
        }
        haasConfigPanel.addView(haasPostFormatGeminiSwitch, matchWrapParams(bottomMarginDp = 6))

        haasConfigPanel.addView(makeLabel("Haas ストリーミング遅延設定（逐次モード時のみ適用）"))
        haasLatencyRadioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        haasLatencyFastRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "0.56秒（低遅延・推奨 / chunk=1, right=6）"
        }
        haasLatencyBalancedRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "0.80秒（標準バランス / chunk=2, right=8）"
        }
        haasLatencyAccurateRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "1.12秒（高精度重視 / chunk=2, right=12）"
        }
        haasLatencyRadioGroup.addView(haasLatencyFastRadio)
        haasLatencyRadioGroup.addView(haasLatencyBalancedRadio)
        haasLatencyRadioGroup.addView(haasLatencyAccurateRadio)
        when {
            prefs.haasStreamChunk == 1 && prefs.haasStreamRight <= 6 -> haasLatencyFastRadio.isChecked = true
            prefs.haasStreamRight >= 11 -> haasLatencyAccurateRadio.isChecked = true
            else -> haasLatencyBalancedRadio.isChecked = true
        }
        haasLatencyRadioGroup.setOnCheckedChangeListener { _, checkedId ->
            when (checkedId) {
                haasLatencyFastRadio.id -> {
                    prefs.haasStreamChunk = 1
                    prefs.haasStreamRight = 6
                }
                haasLatencyAccurateRadio.id -> {
                    prefs.haasStreamChunk = 2
                    prefs.haasStreamRight = 12
                }
                else -> {
                    prefs.haasStreamChunk = 2
                    prefs.haasStreamRight = 8
                }
            }
        }
        haasConfigPanel.addView(haasLatencyRadioGroup, matchWrapParams(bottomMarginDp = 8))

        haasConfigPanel.addView(makeLabel("Haas 出力スタイル"))
        haasModeRadioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
        }
        haasModeIntendedRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "自然な文章（intended）"
        }
        haasModeVerbatimRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "逐語（verbatim）"
        }
        haasModeRadioGroup.addView(haasModeIntendedRadio)
        haasModeRadioGroup.addView(haasModeVerbatimRadio)
        if (prefs.haasOutputMode == Prefs.HAAS_MODE_VERBATIM) {
            haasModeVerbatimRadio.isChecked = true
        } else {
            haasModeIntendedRadio.isChecked = true
        }
        haasModeRadioGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.haasOutputMode = if (checkedId == haasModeVerbatimRadio.id) {
                Prefs.HAAS_MODE_VERBATIM
            } else {
                Prefs.HAAS_MODE_INTENDED
            }
        }
        haasConfigPanel.addView(haasModeRadioGroup, matchWrapParams(bottomMarginDp = 8))

        haasConfigPanel.addView(makeLabel("Haas 推論スレッド数（自動推奨: ${ram.defaultNumThreads} / 1〜8）"))
        haasThreadsInput = EditText(this).apply {
            hint = ram.defaultNumThreads.toString()
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.haasNumThreads.toString())
        }
        haasConfigPanel.addView(haasThreadsInput, matchWrapParams(bottomMarginDp = 8))

        haasConfigPanel.addView(makeLabel("Haas アイドル解放秒数（0 = 常駐 / 自動推奨: ${ram.defaultIdleReleaseSec}秒）"))
        haasIdleReleaseInput = EditText(this).apply {
            hint = ram.defaultIdleReleaseSec.toString()
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.haasIdleReleaseSec.toString())
        }
        haasConfigPanel.addView(haasIdleReleaseInput, matchWrapParams(bottomMarginDp = 4))
        engineCard.addView(haasConfigPanel, matchWrapParams(bottomMarginDp = 4))

        // --- Panel 2: Google Gemini Live ---
        geminiConfigPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        geminiConfigPanel.addView(makeLabel("Gemini APIキー"))
        apiKeyInput = EditText(this).apply {
            hint = "AIza..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.geminiApiKey)
        }
        geminiConfigPanel.addView(apiKeyInput, matchWrapParams(bottomMarginDp = 10))

        geminiConfigPanel.addView(makeLabel("Gemini Live 文字起こしモデル"))
        val liveModelAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            LIVE_MODEL_PRESETS.map { it.second }
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        liveModelSpinner = Spinner(this).apply {
            adapter = liveModelAdapter
        }
        syncLiveModelUiFromPrefs()
        liveModelSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                if (isUpdatingLiveModelSpinner) return
                val preset = LIVE_MODEL_PRESETS.getOrNull(position) ?: return
                prefs.liveModelName = preset.first
                Toast.makeText(
                    this@MainActivity,
                    "文字起こしモデル: ${preset.second}",
                    Toast.LENGTH_SHORT
                ).show()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        geminiConfigPanel.addView(liveModelSpinner, matchWrapParams(bottomMarginDp = 8))

        smartModeSwitch = SwitchCompat(this).apply {
            text = "スマート文字起こし（Gemini Live の自動句読点・フィラー除去）"
            isChecked = prefs.enableSmartMode
            setPadding(0, dpToPx(2), 0, dpToPx(4))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.enableSmartMode = isChecked
            }
        }
        geminiConfigPanel.addView(smartModeSwitch, matchWrapParams(bottomMarginDp = 4))
        engineCard.addView(geminiConfigPanel, matchWrapParams(bottomMarginDp = 4))

        // --- Panel 3: AmiVoice API (Japanese WebSocket) ---
        amivoiceConfigPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        amivoiceConfigPanel.addView(makeLabel("AmiVoice APPKEY"))
        amivoiceApiKeyInput = EditText(this).apply {
            hint = "AmiVoice Cloud Platform の APPKEY を入力"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.amivoiceApiKey)
        }
        amivoiceConfigPanel.addView(amivoiceApiKeyInput, matchWrapParams(bottomMarginDp = 8))

        amivoiceNoLogSwitch = SwitchCompat(this).apply {
            text = "ログ保存なし（/v1/nolog/）を使う"
            isChecked = prefs.amivoiceNoLog
            setPadding(0, dpToPx(2), 0, dpToPx(6))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.amivoiceNoLog = isChecked
            }
        }
        amivoiceConfigPanel.addView(amivoiceNoLogSwitch, matchWrapParams(bottomMarginDp = 4))

        amivoiceConfigPanel.addView(
            TextView(this).apply {
                text = "※ 要 AmiVoice Cloud Platform の APPKEY。16kHz PCM（LSB16K） / 汎用会話エンジン（-a-general）で WebSocket リアルタイム認識を行います。発話区間のみの秒単位課金に対応しています。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }
        )
        engineCard.addView(amivoiceConfigPanel, matchWrapParams(bottomMarginDp = 4))

        // --- Panel 4: Deepgram (Nova-3 Japanese) ---
        deepgramConfigPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        deepgramConfigPanel.addView(makeLabel("Deepgram APIキー"))
        deepgramApiKeyInput = EditText(this).apply {
            hint = "Deepgram API Key を入力"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.deepgramApiKey)
        }
        deepgramConfigPanel.addView(deepgramApiKeyInput, matchWrapParams(bottomMarginDp = 6))

        deepgramConfigPanel.addView(
            TextView(this).apply {
                text = "※ Nova-3 日本語（model=nova-3&language=ja / 16kHz linear16）で超低遅延 WebSocket ストリーミング認識を行います。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }
        )
        engineCard.addView(deepgramConfigPanel, matchWrapParams(bottomMarginDp = 4))

        updateProviderPanelsVisibility(prefs.asrProvider)
        container.addView(engineCard, matchWrapParams(bottomMarginDp = 16))

        // =====================================================================
        // Layer 2 Post-Formatting (Gemini)
        // =====================================================================
        container.addView(makeSectionHeader("第2層 AI整文（Gemini・共通設定）"))

        postFormatSwitch = SwitchCompat(this).apply {
            text = "オンライン認識のGemini高精度整文（デフォルトOFF・速度重視／要Geminiキー）"
            isChecked = prefs.enablePostFormat
            visibility = if (prefs.asrProvider == AsrProvider.HAAS_OFFLINE) View.GONE else View.VISIBLE
            setPadding(0, dpToPx(4), 0, dpToPx(4))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.enablePostFormat = isChecked
            }
        }
        container.addView(postFormatSwitch, matchWrapParams(bottomMarginDp = 4))

        fastStreamingFormatSwitch = SwitchCompat(this).apply {
            text = "高速ストリーミング整文（SSEリアルタイム表示・遅延短縮）"
            isChecked = prefs.enableFastStreamingFormat
            setPadding(0, dpToPx(4), 0, dpToPx(4))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.enableFastStreamingFormat = isChecked
            }
        }
        container.addView(fastStreamingFormatSwitch, matchWrapParams(bottomMarginDp = 4))

        smartShortBypassSwitch = SwitchCompat(this).apply {
            text = "短文はAI整文をスキップ（オフライン最速確定・文脈誤変換補正なし）"
            isChecked = prefs.enableSmartShortBypass
            setPadding(0, dpToPx(4), 0, dpToPx(4))
            setOnCheckedChangeListener { _, isChecked ->
                prefs.enableSmartShortBypass = isChecked
            }
        }
        container.addView(smartShortBypassSwitch, matchWrapParams(bottomMarginDp = 4))

        container.addView(
            TextView(this).apply {
                text = "※ テキストを選択した状態でマイクを押すと、上の設定に関わらず自動で「✏️ 編集モード（書き換え指示）」になります（Gemini APIキー必要）。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, 0, 0, dpToPx(8))
            }
        )

        // Post-format model dropdown selector (zero English typing required)
        container.addView(makeLabel("整文用モデル（後処理ON時のみ使用）"))
        val formatModelAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            FORMAT_MODEL_PRESETS.map { it.second }
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        formatModelSpinner = Spinner(this).apply {
            adapter = formatModelAdapter
        }
        syncFormatModelUiFromPrefs()
        formatModelSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                if (isUpdatingFormatModelSpinner) return
                val preset = FORMAT_MODEL_PRESETS.getOrNull(position) ?: return
                prefs.formatModelName = preset.first
                Toast.makeText(
                    this@MainActivity,
                    "整文モデル: ${preset.second}",
                    Toast.LENGTH_SHORT
                ).show()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        container.addView(formatModelSpinner, matchWrapParams(bottomMarginDp = 12))

        container.addView(makeLabel("整文プロンプト"))
        systemPromptSummaryText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#546E7A"))
            setPadding(0, 0, 0, dpToPx(6))
        }
        updateSystemPromptSummary()
        container.addView(systemPromptSummaryText)

        container.addView(
            Button(this).apply {
                text = "✏️ 整文プロンプトを編集"
                setOnClickListener {
                    showSystemPromptEditorDialog()
                }
            },
            matchWrapParams(bottomMarginDp = 12)
        )

        container.addView(makeLabel("Gemini API 料金・利用状況の確認"))
        val billingRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        billingRow.addView(
            Button(this).apply {
                text = "💳 利用量・月額上限"
                setOnClickListener {
                    openExternalUrl(GEMINI_AI_STUDIO_SPEND_URL)
                }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dpToPx(6)
            }
        )
        billingRow.addView(
            Button(this).apply {
                text = "📊 Cloud請求レポート"
                setOnClickListener {
                    openExternalUrl(GOOGLE_CLOUD_BILLING_REPORTS_URL)
                }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        container.addView(billingRow, matchWrapParams(bottomMarginDp = 4))
        container.addView(
            TextView(this).apply {
                text = "※ ブラウザで Google AI Studio（利用量・月額上限設定）または Google Cloud 請求レポートを開きます。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#546E7A"))
                setPadding(0, 0, 0, dpToPx(12))
            }
        )

        // Save button
        container.addView(
            Button(this).apply {
                text = "設定を保存"
                setOnClickListener {
                    saveSettings()
                    updateStatusSummary()
                    Toast.makeText(this@MainActivity, "設定を保存しました", Toast.LENGTH_SHORT).show()
                }
            },
            matchWrapParams(bottomMarginDp = 12)
        )

        scrollView.addView(container)
        rootLayout.addView(
            scrollView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        setContentView(rootLayout)
        ViewCompat.requestApplyInsets(rootLayout)
    }

    override fun onResume() {
        super.onResume()
        val currentProvider = prefs.asrProvider
        val targetIndex = AsrProvider.entries.indexOf(currentProvider).coerceAtLeast(0)
        if (providerSpinner.selectedItemPosition != targetIndex) {
            isUpdatingProviderSpinner = true
            providerSpinner.setSelection(targetIndex, false)
            isUpdatingProviderSpinner = false
        }
        updateProviderPanelsVisibility(currentProvider)
        if (prefs.haasInferenceMode == Prefs.HAAS_INFERENCE_STREAM) {
            haasInferenceStreamRadio.isChecked = true
        } else {
            haasInferenceBatchRadio.isChecked = true
        }
        haasXnnpackSwitch.isChecked = prefs.haasUseXnnpack
        haasPostFormatGeminiSwitch.isChecked = prefs.postFormatWithGemini
        amivoiceNoLogSwitch.isChecked = prefs.amivoiceNoLog
        whisperModeSwitch.isChecked = prefs.enableWhisperMode
        applyWhisperBoostSelectionToUi(prefs.whisperBoostLevel)
        myVoiceFocusSwitch.isChecked = prefs.enableMyVoiceFocus && HaasVoiceprintManager.hasVoiceprint(this)
        applyMyVoiceStrengthSelectionToUi(prefs.myVoiceFocusStrength)
        myVoiceGateSwitch.isChecked = prefs.enableMyVoiceGate
        applyMyVoiceGateThresholdSelectionToUi(prefs.myVoiceGateThreshold)
        applyLineBreakSelectionToUi(prefs.lineBreakMode)
        applyPromptModeSelectionToUi(prefs.promptMode)
        contextBeforeCursorSwitch.isChecked = prefs.enableContextBeforeCursor
        autoAppToneSwitch.isChecked = prefs.enableAutoAppTone
        fixedReplacementsSwitch.isChecked = prefs.enableFixedReplacements
        smartModeSwitch.isChecked = prefs.enableSmartMode
        postFormatSwitch.isChecked = prefs.enablePostFormat
        fastStreamingFormatSwitch.isChecked = prefs.enableFastStreamingFormat
        smartShortBypassSwitch.isChecked = prefs.enableSmartShortBypass
        syncLiveModelUiFromPrefs()
        syncFormatModelUiFromPrefs()
        updateSystemPromptSummary()
        updateFixedRulesSummary()
        updateHaasModelUi()
        updateMyVoiceUi()
        updateStatusSummary()
        // Opening the app immediately warms Haas ONNX + dictionaries into RAM for instant IME switching
        VoiceFloatApplication.prewarmProcess(this) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    updateStatusSummary()
                }
            }
        }
    }

    private fun updateProviderPanelsVisibility(provider: AsrProvider) {
        haasConfigPanel.visibility = if (provider == AsrProvider.HAAS_OFFLINE) View.VISIBLE else View.GONE
        geminiConfigPanel.visibility = if (provider == AsrProvider.GEMINI_LIVE) View.VISIBLE else View.GONE
        amivoiceConfigPanel.visibility = if (provider == AsrProvider.AMIVOICE) View.VISIBLE else View.GONE
        deepgramConfigPanel.visibility = if (provider == AsrProvider.DEEPGRAM) View.VISIBLE else View.GONE
        if (::postFormatSwitch.isInitialized) {
            postFormatSwitch.visibility = if (provider == AsrProvider.HAAS_OFFLINE) View.GONE else View.VISIBLE
        }
    }

    override fun onPause() {
        super.onPause()
        cancelVoiceEnrollmentIfRunning()
        saveSettings()
    }

    override fun onDestroy() {
        cancelVoiceEnrollmentIfRunning()
        super.onDestroy()
    }

    private fun handleHaasDownloadClick() {
        if (HaasModelManager.isDownloading()) {
            HaasModelManager.cancelDownload()
            haasDownloadButton.text = "中止しています…"
            haasDownloadButton.isEnabled = false
            return
        }
        haasDownloadButton.text = "ダウンロードを中止"
        haasDeleteButton.visibility = View.GONE
        haasProgressBar.visibility = View.VISIBLE
        haasProgressBar.progress = 0
        haasModelStatusText.text = "Haas-ja-v1.5 INT8 ダウンロード開始中…"

        HaasModelManager.downloadModelAsync(
            context = this,
            onProgress = { progress ->
                runOnUiThread {
                    haasProgressBar.visibility = View.VISIBLE
                    haasProgressBar.progress = progress.percent
                    val dlMb = progress.downloadedBytes / (1024.0 * 1024.0)
                    val totMb = progress.totalBytes / (1024.0 * 1024.0)
                    haasModelStatusText.text = String.format(
                        Locale.US,
                        "ダウンロード中: %d%% (%.1f / %.1f MB) [%d/%d] %s",
                        progress.percent,
                        dlMb,
                        totMb,
                        progress.fileIndex,
                        progress.fileCount,
                        progress.currentFileName
                    )
                }
            },
            onComplete = {
                runOnUiThread {
                    haasDownloadButton.isEnabled = true
                    Toast.makeText(
                        this@MainActivity,
                        "Haas-ja-v1.5 モデルのダウンロードが完了しました",
                        Toast.LENGTH_LONG
                    ).show()
                    updateHaasModelUi()
                    updateStatusSummary()
                }
            },
            onError = { msg ->
                runOnUiThread {
                    haasDownloadButton.isEnabled = true
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    updateHaasModelUi()
                    updateStatusSummary()
                }
            }
        )
    }

    private fun updateHaasModelUi() {
        val downloading = HaasModelManager.isDownloading()
        val ready = HaasModelManager.isModelReady(this)
        val installedBytes = HaasModelManager.getInstalledSizeBytes(this)
        val installedMb = installedBytes / (1024.0 * 1024.0)

        when {
            downloading -> {
                haasDownloadButton.isEnabled = true
                haasDownloadButton.text = "ダウンロードを中止"
                haasProgressBar.visibility = View.VISIBLE
                haasDeleteButton.visibility = View.GONE
            }

            ready -> {
                haasModelStatusText.text = String.format(
                    Locale.US,
                    "Haas-ja-v1.5 INT8: 準備完了（%.1f MB・オフライン利用可）",
                    installedMb
                )
                haasModelStatusText.setTextColor(Color.parseColor("#2E7D32"))
                haasProgressBar.visibility = View.GONE
                haasDownloadButton.isEnabled = true
                haasDownloadButton.text = "モデルを再検証・修復"
                haasDeleteButton.visibility = View.VISIBLE
            }

            installedBytes > 0L -> {
                haasModelStatusText.text = String.format(
                    Locale.US,
                    "Haas-ja-v1.5 INT8: 途中までダウンロード済み（%.1f MB・続きから再開可）",
                    installedMb
                )
                haasModelStatusText.setTextColor(Color.parseColor("#E65100"))
                haasProgressBar.visibility = View.GONE
                haasDownloadButton.isEnabled = true
                haasDownloadButton.text = "Haasモデルのダウンロードを再開"
                haasDeleteButton.visibility = View.VISIBLE
            }

            else -> {
                haasModelStatusText.text = "Haas-ja-v1.5 INT8: 未ダウンロード（約685MB・Wi-Fi推奨）"
                haasModelStatusText.setTextColor(Color.parseColor("#546E7A"))
                haasProgressBar.visibility = View.GONE
                haasDownloadButton.isEnabled = true
                haasDownloadButton.text = "Haasモデルをダウンロード（約685MB）"
                haasDeleteButton.visibility = View.GONE
            }
        }
    }

    private fun ensureMicPermission() {
        if (!hasAudioPermission()) {
            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun isVoiceKeyboardEnabled(): Boolean {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return false
        return imm.enabledInputMethodList.any { it.packageName == packageName }
    }

    private fun saveSettings() {
        val selectedProvider = AsrProvider.entries.getOrElse(providerSpinner.selectedItemPosition) {
            AsrProvider.HAAS_OFFLINE
        }
        prefs.asrProvider = selectedProvider
        prefs.haasInferenceMode = if (haasInferenceStreamRadio.isChecked) {
            Prefs.HAAS_INFERENCE_STREAM
        } else {
            Prefs.HAAS_INFERENCE_BATCH
        }
        prefs.haasUseXnnpack = haasXnnpackSwitch.isChecked
        prefs.postFormatWithGemini = haasPostFormatGeminiSwitch.isChecked
        when {
            haasLatencyFastRadio.isChecked -> {
                prefs.haasStreamChunk = 1
                prefs.haasStreamRight = 6
            }
            haasLatencyAccurateRadio.isChecked -> {
                prefs.haasStreamChunk = 2
                prefs.haasStreamRight = 12
            }
            else -> {
                prefs.haasStreamChunk = 2
                prefs.haasStreamRight = 8
            }
        }
        prefs.haasOutputMode = if (haasModeVerbatimRadio.isChecked) {
            Prefs.HAAS_MODE_VERBATIM
        } else {
            Prefs.HAAS_MODE_INTENDED
        }
        prefs.haasNumThreads = haasThreadsInput.text.toString().trim().toIntOrNull()
            ?: prefs.detectedRamProfile.defaultNumThreads
        prefs.haasIdleReleaseSec = haasIdleReleaseInput.text.toString().trim().toIntOrNull()
            ?: prefs.detectedRamProfile.defaultIdleReleaseSec

        prefs.geminiApiKey = apiKeyInput.text.toString()
        LIVE_MODEL_PRESETS.getOrNull(liveModelSpinner.selectedItemPosition)?.let {
            prefs.liveModelName = it.first
        }
        prefs.amivoiceApiKey = amivoiceApiKeyInput.text.toString()
        prefs.amivoiceNoLog = amivoiceNoLogSwitch.isChecked
        prefs.deepgramApiKey = deepgramApiKeyInput.text.toString()
        prefs.imeAutoStartRecording = imeAutoStartSwitch.isChecked
        prefs.imeAutoReturnToPrevious = imeAutoReturnSwitch.isChecked
        prefs.enableWhisperMode = whisperModeSwitch.isChecked
        prefs.whisperBoostLevel = when {
            whisperBoostNormalRadio.isChecked -> WhisperAudioProcessor.BOOST_NORMAL
            whisperBoostMaxRadio.isChecked -> WhisperAudioProcessor.BOOST_MAX
            else -> WhisperAudioProcessor.BOOST_STRONG
        }
        prefs.enableMyVoiceFocus = myVoiceFocusSwitch.isChecked && HaasVoiceprintManager.hasVoiceprint(this)
        prefs.myVoiceFocusStrength = when {
            myVoiceStrengthLightRadio.isChecked -> Prefs.MY_VOICE_STRENGTH_LIGHT
            myVoiceStrengthMediumRadio.isChecked -> Prefs.MY_VOICE_STRENGTH_MEDIUM
            else -> Prefs.MY_VOICE_STRENGTH_MAX
        }
        prefs.enableMyVoiceGate = myVoiceGateSwitch.isChecked
        prefs.myVoiceGateThreshold = when {
            myVoiceGateLooseRadio.isChecked -> Prefs.MY_VOICE_GATE_LOOSE
            myVoiceGateStrictRadio.isChecked -> Prefs.MY_VOICE_GATE_STRICT
            else -> Prefs.MY_VOICE_GATE_STANDARD
        }
        prefs.lineBreakMode = when {
            lineBreakNoneRadio.isChecked -> LineBreakMode.NONE
            lineBreakSingleRadio.isChecked -> LineBreakMode.SINGLE
            else -> LineBreakMode.BLANK_LINE
        }
        prefs.promptMode = if (promptModeLightRadio.isChecked) {
            PromptMode.LIGHT
        } else {
            PromptMode.STANDARD
        }
        prefs.enableContextBeforeCursor = contextBeforeCursorSwitch.isChecked
        prefs.enableAutoAppTone = autoAppToneSwitch.isChecked
        prefs.enableFixedReplacements = fixedReplacementsSwitch.isChecked
        prefs.enableSmartMode = smartModeSwitch.isChecked
        prefs.enablePostFormat = postFormatSwitch.isChecked
        prefs.enableFastStreamingFormat = fastStreamingFormatSwitch.isChecked
        prefs.enableSmartShortBypass = smartShortBypassSwitch.isChecked
        FORMAT_MODEL_PRESETS.getOrNull(formatModelSpinner.selectedItemPosition)?.let {
            prefs.formatModelName = it.first
        }

        haasThreadsInput.setText(prefs.haasNumThreads.toString())
        haasIdleReleaseInput.setText(prefs.haasIdleReleaseSec.toString())
        apiKeyInput.setText(prefs.geminiApiKey)
        syncLiveModelUiFromPrefs()
        amivoiceApiKeyInput.setText(prefs.amivoiceApiKey)
        deepgramApiKeyInput.setText(prefs.deepgramApiKey)
        syncFormatModelUiFromPrefs()
    }

    private fun syncLiveModelUiFromPrefs() {
        val current = prefs.liveModelName.trim()
        val presetIdx = LIVE_MODEL_PRESETS.indexOfFirst {
            it.first.equals(current, ignoreCase = true)
        }
        val targetIdx = if (presetIdx >= 0) presetIdx else 0
        isUpdatingLiveModelSpinner = true
        if (liveModelSpinner.selectedItemPosition != targetIdx) {
            liveModelSpinner.setSelection(targetIdx, false)
        }
        isUpdatingLiveModelSpinner = false
    }

    private fun syncFormatModelUiFromPrefs() {
        val current = prefs.formatModelName.trim()
        val presetIdx = FORMAT_MODEL_PRESETS.indexOfFirst {
            it.first.equals(current, ignoreCase = true)
        }
        val targetIdx = if (presetIdx >= 0) presetIdx else 0
        isUpdatingFormatModelSpinner = true
        if (formatModelSpinner.selectedItemPosition != targetIdx) {
            formatModelSpinner.setSelection(targetIdx, false)
        }
        isUpdatingFormatModelSpinner = false
    }

    private fun applyWhisperBoostSelectionToUi(level: Int) {
        when (level) {
            WhisperAudioProcessor.BOOST_NORMAL -> whisperBoostNormalRadio.isChecked = true
            WhisperAudioProcessor.BOOST_MAX -> whisperBoostMaxRadio.isChecked = true
            else -> whisperBoostStrongRadio.isChecked = true
        }
    }

    private fun applyMyVoiceStrengthSelectionToUi(strength: Float) {
        when {
            strength <= 0.65f -> myVoiceStrengthLightRadio.isChecked = true
            strength <= 0.90f -> myVoiceStrengthMediumRadio.isChecked = true
            else -> myVoiceStrengthMaxRadio.isChecked = true
        }
    }

    private fun applyMyVoiceGateThresholdSelectionToUi(threshold: Float) {
        when {
            threshold <= 0.50f -> myVoiceGateLooseRadio.isChecked = true
            threshold >= 0.60f -> myVoiceGateStrictRadio.isChecked = true
            else -> myVoiceGateStandardRadio.isChecked = true
        }
    }

    private fun handleSpeakerModelDownloadClick() {
        if (HaasModelManager.isDownloading()) {
            HaasModelManager.cancelDownload()
            myVoiceDownloadButton.text = "中止しています…"
            myVoiceDownloadButton.isEnabled = false
            return
        }
        myVoiceDownloadButton.text = "ダウンロードを中止"
        myVoiceEnrollButton.isEnabled = false
        myVoiceProgressBar.visibility = View.VISIBLE
        myVoiceProgressBar.progress = 0
        myVoiceStatusText.text = "声紋モデル（speaker.onnx）ダウンロード開始中…"

        HaasModelManager.downloadSpeakerModelAsync(
            context = this,
            onProgress = { progress ->
                runOnUiThread {
                    myVoiceProgressBar.visibility = View.VISIBLE
                    myVoiceProgressBar.progress = progress.percent
                    val dlMb = progress.downloadedBytes / (1024.0 * 1024.0)
                    val totMb = progress.totalBytes / (1024.0 * 1024.0)
                    myVoiceStatusText.text = String.format(
                        Locale.US,
                        "声紋モデルDL中: %d%% (%.1f / %.1f MB)",
                        progress.percent,
                        dlMb,
                        totMb
                    )
                }
            },
            onComplete = {
                runOnUiThread {
                    myVoiceDownloadButton.isEnabled = true
                    Toast.makeText(
                        this@MainActivity,
                        "声紋モデルのダウンロードが完了しました。続けてマイボイスを録音登録できます。",
                        Toast.LENGTH_LONG
                    ).show()
                    updateMyVoiceUi()
                }
            },
            onError = { msg ->
                runOnUiThread {
                    myVoiceDownloadButton.isEnabled = true
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    updateMyVoiceUi()
                }
            }
        )
    }

    private fun handleMyVoiceEnrollClick() {
        if (isEnrollingVoice) {
            stopVoiceEnrollmentAndSave()
            return
        }
        if (!HaasModelManager.isSpeakerModelReady(this)) {
            Toast.makeText(this, "先に「声紋モデルをダウンロード」を完了してください", Toast.LENGTH_SHORT).show()
            return
        }
        if (!hasAudioPermission()) {
            ensureMicPermission()
            Toast.makeText(this, "マイク権限を許可してから再度押してください", Toast.LENGTH_SHORT).show()
            return
        }

        synchronized(enrollLock) {
            enrollBuffer = ByteArrayOutputStream()
        }
        isEnrollingVoice = true
        enrollStartMs = SystemClock.uptimeMillis()
        myVoiceStatusText.text = "🔴 録音中…下のガイド文を普段のはっきりした声で読んで、終わったらもう一度タップ"
        myVoiceStatusText.setTextColor(Color.parseColor("#D32F2F"))
        myVoiceDeleteButton.isEnabled = false
        myVoiceDownloadButton.isEnabled = false

        val started = enrollRecorder.start(
            whisperMode = false,
            onAudioChunk = { chunk ->
                synchronized(enrollLock) {
                    if (isEnrollingVoice) {
                        enrollBuffer.write(chunk)
                    }
                }
            },
            onError = { errMsg ->
                runOnUiThread {
                    cancelVoiceEnrollmentIfRunning()
                    Toast.makeText(this@MainActivity, errMsg, Toast.LENGTH_LONG).show()
                    updateMyVoiceUi()
                }
            }
        )
        if (!started) {
            cancelVoiceEnrollmentIfRunning()
            updateMyVoiceUi()
            return
        }
        uiHandler.removeCallbacks(enrollTickerRunnable)
        uiHandler.post(enrollTickerRunnable)
    }

    private fun stopVoiceEnrollmentAndSave() {
        if (!isEnrollingVoice) return
        isEnrollingVoice = false
        uiHandler.removeCallbacks(enrollTickerRunnable)
        enrollRecorder.stop()

        val pcmBytes = synchronized(enrollLock) {
            enrollBuffer.toByteArray()
        }
        myVoiceEnrollButton.isEnabled = false
        myVoiceEnrollButton.text = "声紋を解析・登録中…"
        myVoiceStatusText.text = "ReDimNet2 で声紋ベクトルを抽出しています…"
        myVoiceStatusText.setTextColor(Color.parseColor("#1976D2"))

        HaasVoiceprintManager.enrollFromPcm16Async(
            context = this,
            pcm16kMono = pcmBytes,
            threads = prefs.haasNumThreads,
            onSuccess = { durationSec, elapsedMs ->
                runOnUiThread {
                    prefs.enableMyVoiceFocus = true
                    myVoiceFocusSwitch.isChecked = true
                    myVoiceEnrollButton.isEnabled = true
                    myVoiceDeleteButton.isEnabled = true
                    myVoiceDownloadButton.isEnabled = true
                    Toast.makeText(
                        this@MainActivity,
                        String.format(
                            Locale.US,
                            "✅ マイボイスを登録しました（録音 %.1f秒 / 抽出 %dms）",
                            durationSec,
                            elapsedMs
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                    updateMyVoiceUi()
                }
            },
            onError = { errMsg ->
                runOnUiThread {
                    myVoiceEnrollButton.isEnabled = true
                    myVoiceDeleteButton.isEnabled = true
                    myVoiceDownloadButton.isEnabled = true
                    Toast.makeText(this@MainActivity, errMsg, Toast.LENGTH_LONG).show()
                    updateMyVoiceUi()
                }
            }
        )
    }

    private fun cancelVoiceEnrollmentIfRunning() {
        if (!isEnrollingVoice) return
        isEnrollingVoice = false
        uiHandler.removeCallbacks(enrollTickerRunnable)
        enrollRecorder.stop()
        synchronized(enrollLock) {
            enrollBuffer.reset()
        }
    }

    private fun updateMyVoiceUi() {
        if (isEnrollingVoice) return
        val speakerReady = HaasModelManager.isSpeakerModelReady(this)
        val enrolled = HaasVoiceprintManager.hasVoiceprint(this)

        myVoiceProgressBar.visibility = View.GONE
        when {
            !speakerReady -> {
                myVoiceStatusText.text = "声紋モデル（speaker.onnx）: 未ダウンロード（約49MB・Wi-Fi推奨）"
                myVoiceStatusText.setTextColor(Color.parseColor("#546E7A"))
                myVoiceDownloadButton.visibility = View.VISIBLE
                myVoiceDownloadButton.isEnabled = true
                myVoiceDownloadButton.text = "声紋モデルをダウンロード（約49MB）"
                myVoiceEnrollButton.visibility = View.GONE
                myVoiceDeleteButton.visibility = View.GONE
            }

            !enrolled -> {
                myVoiceStatusText.text = "声紋モデル準備完了 / マイボイス未登録（下のボタンから5〜10秒録音）"
                myVoiceStatusText.setTextColor(Color.parseColor("#E65100"))
                myVoiceDownloadButton.visibility = View.GONE
                myVoiceEnrollButton.visibility = View.VISIBLE
                myVoiceEnrollButton.isEnabled = true
                myVoiceEnrollButton.text = "🎤 マイボイスを録音して登録（5〜10秒）"
                myVoiceDeleteButton.visibility = View.GONE
            }

            else -> {
                val activeLabel = if (prefs.enableMyVoiceFocus) "ON" else "OFF"
                myVoiceStatusText.text = "✅ マイボイス登録済み（フォーカス: $activeLabel・端末内保存）"
                myVoiceStatusText.setTextColor(Color.parseColor("#2E7D32"))
                myVoiceDownloadButton.visibility = View.GONE
                myVoiceEnrollButton.visibility = View.VISIBLE
                myVoiceEnrollButton.isEnabled = true
                myVoiceEnrollButton.text = "🎤 マイボイスを再録音して更新"
                myVoiceDeleteButton.visibility = View.VISIBLE
                myVoiceDeleteButton.isEnabled = true
            }
        }
    }

    private fun applyLineBreakSelectionToUi(mode: LineBreakMode) {
        when (mode) {
            LineBreakMode.NONE -> lineBreakNoneRadio.isChecked = true
            LineBreakMode.SINGLE -> lineBreakSingleRadio.isChecked = true
            LineBreakMode.BLANK_LINE -> lineBreakBlankLineRadio.isChecked = true
        }
    }

    private fun applyPromptModeSelectionToUi(mode: PromptMode) {
        if (mode == PromptMode.LIGHT) {
            promptModeLightRadio.isChecked = true
        } else {
            promptModeStandardRadio.isChecked = true
        }
    }

    private fun updateSystemPromptSummary() {
        val current = prefs.systemPrompt
        val isDefault = current.trim() == Prefs.DEFAULT_SYSTEM_PROMPT.trim()
        val label = if (isDefault) "初期プロンプト" else "カスタム編集済み"
        systemPromptSummaryText.text = "現在: $label（${current.length}文字・タップして別窓で編集）"
    }

    private fun showSystemPromptEditorDialog() {
        val boxBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(8).toFloat()
            setColor(Color.parseColor("#0D607D8B"))
            setStroke(dpToPx(1), Color.parseColor("#55607D8B"))
        }
        // Unconstrained EditText inside a bounded ScrollView guarantees every single line
        // scrolls cleanly to the very end with zero bottom-line clipping even when IME opens.
        val promptEdit = EditText(this).apply {
            hint = Prefs.DEFAULT_SYSTEM_PROMPT
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = Gravity.TOP or Gravity.START
            background = null
            setPadding(dpToPx(12), dpToPx(10), dpToPx(12), dpToPx(28))
            setText(prefs.systemPrompt)
        }
        val promptScroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            background = boxBg
            addView(
                promptEdit,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val dialogScrollHeight = (resources.displayMetrics.heightPixels * 0.42f)
            .toInt()
            .coerceIn(dpToPx(220), dpToPx(420))
        val dialogLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(16), dpToPx(12), dpToPx(16), dpToPx(8))
            addView(
                promptScroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dialogScrollHeight
                )
            )
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("整文プロンプトを編集")
            .setView(dialogLayout)
            .setPositiveButton("保存") { _, _ ->
                prefs.systemPrompt = promptEdit.text.toString()
                updateSystemPromptSummary()
                Toast.makeText(this, "整文プロンプトを保存しました", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("初期値に戻す") { _, _ ->
                prefs.systemPrompt = Prefs.DEFAULT_SYSTEM_PROMPT
                updateSystemPromptSummary()
                Toast.makeText(this, "プロンプトを初期値に戻しました", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
    }

    private fun updateFixedRulesSummary() {
        val count = LocalTextFormatter.parseRules(prefs.fixedReplacementRules).size
        fixedRulesSummaryText.text = if (count == 0) {
            "現在 0 件登録（オフライン0ms置換とAI整文の両方に自動反映）"
        } else {
            "現在 ${count} 件登録済み（オフライン0ms置換とAI整文の両方に自動反映）"
        }
    }

    private fun showAddSingleRuleDialog(
        prefillFrom: String = "",
        prefillTo: String = "",
        originalKeyToReplace: String? = null,
        onSaved: (() -> Unit)? = null
    ) {
        val dialogLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(20), dpToPx(12), dpToPx(20), dpToPx(4))
        }
        val fromInput = EditText(this).apply {
            hint = "例: ぎじろく、記事録（複数可）"
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
            setText(prefillFrom)
        }
        val toInput = EditText(this).apply {
            hint = "例: 議事録 / 山川商事"
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
            setText(prefillTo)
        }

        val lastRaw = prefs.lastTranscript.replace(Regex("\\s+"), " ").trim()
        if (lastRaw.isNotEmpty() && originalKeyToReplace == null) {
            val preview = lastRaw.take(20)
            dialogLayout.addView(
                Button(this).apply {
                    text = "直前の認識文を入れる（「$preview…」）"
                    setOnClickListener {
                        fromInput.setText(lastRaw.trimEnd('。', '？', '！'))
                        fromInput.setSelection(fromInput.text.length)
                    }
                },
                matchWrapParams(bottomMarginDp = 8)
            )
        }

        dialogLayout.addView(makeLabel("変換前（読み・誤認識の漢字・「、」で複数可）"))
        dialogLayout.addView(fromInput, matchWrapParams(bottomMarginDp = 8))
        dialogLayout.addView(makeLabel("変換後（正しく入れたい文字）"))
        dialogLayout.addView(toInput, matchWrapParams(bottomMarginDp = 6))
        dialogLayout.addView(
            TextView(this).apply {
                text = "※ ひらがな読みで登録すると、同音の漢字誤変換や時刻表記も0msオフラインで自動修正されます。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(Color.parseColor("#546E7A"))
            }
        )

        val title = if (originalKeyToReplace != null) "置換ルールを編集" else "誤変換を辞書登録"
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(dialogLayout)
            .setPositiveButton(if (originalKeyToReplace != null) "更新" else "登録") { _, _ ->
                val pairs = LocalTextFormatter.expandMultiSourceRules(
                    sourcesRaw = fromInput.text.toString(),
                    target = toInput.text.toString()
                )
                if (pairs.isEmpty()) {
                    Toast.makeText(this, "変換前の文字を入力してください", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val existingMap = LocalTextFormatter.parseRules(prefs.fixedReplacementRules)
                if (originalKeyToReplace != null) {
                    existingMap.remove(originalKeyToReplace)
                }
                for ((from, to) in pairs) {
                    existingMap[from] = to
                }
                val updated = LocalTextFormatter.formatRulesCanonical(existingMap)
                prefs.fixedReplacementRules = updated
                updateFixedRulesSummary()
                val summary = if (pairs.size == 1) {
                    "${pairs[0].first} → ${pairs[0].second}"
                } else {
                    "${pairs.size}件まとめて → ${pairs[0].second}"
                }
                Toast.makeText(this, "登録しました: $summary", Toast.LENGTH_SHORT).show()
                onSaved?.invoke()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showRulesListDialog() {
        val dialogLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(16), dpToPx(10), dpToPx(16), dpToPx(4))
        }

        val searchInput = EditText(this).apply {
            hint = "🔍 検索（読み・変換後の文字で絞り込み）"
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
        }
        dialogLayout.addView(searchInput, matchWrapParams(bottomMarginDp = 6))

        val countText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#546E7A"))
        }
        dialogLayout.addView(countText, matchWrapParams(bottomMarginDp = 6))

        val dedupButton = Button(this).apply {
            visibility = View.GONE
        }
        dialogLayout.addView(dedupButton, matchWrapParams(bottomMarginDp = 6))

        val emptyText = TextView(this).apply {
            text = "該当するルールはありません。「＋ 新規登録」から追加できます。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#78909C"))
            setPadding(dpToPx(4), dpToPx(16), dpToPx(4), dpToPx(16))
        }

        var filteredEntries = emptyList<Map.Entry<String, String>>()
        val adapter = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, ArrayList())
        val listView = ListView(this).apply {
            this.adapter = adapter
            emptyView = emptyText
        }

        val maxListHeightPx = (resources.displayMetrics.heightPixels * 0.45f)
            .toInt()
            .coerceIn(dpToPx(220), dpToPx(420))
        dialogLayout.addView(
            listView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxListHeightPx)
        )
        dialogLayout.addView(emptyText, matchWrapParams(bottomMarginDp = 0))

        fun refreshList() {
            val allEntries = LocalTextFormatter.parseRules(prefs.fixedReplacementRules)
                .entries
                .toList()
                .asReversed() // Show recently added rules at the top
            val query = searchInput.text.toString().trim()
            val normQuery = com.example.voicefloat.format.KanjiReadingMatcher
                .toHiragana(query)
                .lowercase(Locale.ROOT)
            filteredEntries = if (normQuery.isEmpty()) {
                allEntries
            } else {
                allEntries.filter { (k, v) ->
                    val normK = com.example.voicefloat.format.KanjiReadingMatcher
                        .toHiragana(k)
                        .lowercase(Locale.ROOT)
                    val normV = com.example.voicefloat.format.KanjiReadingMatcher
                        .toHiragana(v)
                        .lowercase(Locale.ROOT)
                    normK.contains(normQuery) || normV.contains(normQuery)
                }
            }
            adapter.clear()
            adapter.addAll(filteredEntries.map { (k, v) -> "$k  →  $v" })
            adapter.notifyDataSetChanged()
            countText.text = if (query.isEmpty()) {
                "登録済み ${allEntries.size} 件（新しい順・タップで編集/削除）"
            } else {
                "絞り込み結果 ${filteredEntries.size} / ${allEntries.size} 件（ひらがな/カタカナ区別なし）"
            }
            emptyText.visibility = if (filteredEntries.isEmpty()) View.VISIBLE else View.GONE
            listView.visibility = if (filteredEntries.isEmpty()) View.GONE else View.VISIBLE

            val (_, dupCount) = LocalTextFormatter.deduplicateRules(prefs.fixedReplacementRules)
            if (dupCount > 0) {
                dedupButton.text = "🧹 重複・不要ルールをまとめて削除（${dupCount}件）"
                dedupButton.visibility = View.VISIBLE
            } else {
                dedupButton.visibility = View.GONE
            }
        }

        dedupButton.setOnClickListener {
            val (cleaned, removedCount) = LocalTextFormatter.deduplicateRules(prefs.fixedReplacementRules)
            if (removedCount <= 0) {
                Toast.makeText(this, "重複ルールはありませんでした", Toast.LENGTH_SHORT).show()
                refreshList()
                return@setOnClickListener
            }
            prefs.fixedReplacementRules = cleaned
            updateFixedRulesSummary()
            refreshList()
            Toast.makeText(
                this,
                "重複・不要ルールを ${removedCount}件 削除しました",
                Toast.LENGTH_SHORT
            ).show()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                refreshList()
            }
        })

        listView.setOnItemClickListener { _, _, position, _ ->
            val selected = filteredEntries.getOrNull(position) ?: return@setOnItemClickListener
            val snapshotMap = LocalTextFormatter.parseRules(prefs.fixedReplacementRules)
            val sameTargetKeys = snapshotMap.entries
                .filter { it.value == selected.value }
                .map { it.key }
            val actions = if (sameTargetKeys.size > 1) {
                arrayOf(
                    "編集する",
                    "この1件だけ削除（${selected.key} → ${selected.value}）",
                    "「${selected.value}」のルールをすべて削除（計${sameTargetKeys.size}件）"
                )
            } else {
                arrayOf("編集する", "削除する")
            }
            AlertDialog.Builder(this)
                .setTitle("${selected.key} → ${selected.value}")
                .setItems(actions) { _, actionIdx ->
                    when (actionIdx) {
                        0 -> {
                            showAddSingleRuleDialog(
                                prefillFrom = selected.key,
                                prefillTo = selected.value,
                                originalKeyToReplace = selected.key,
                                onSaved = { refreshList() }
                            )
                        }
                        1 -> {
                            val currentMap = LocalTextFormatter.parseRules(prefs.fixedReplacementRules)
                            currentMap.remove(selected.key)
                            val updated = LocalTextFormatter.formatRulesCanonical(currentMap)
                            prefs.fixedReplacementRules = updated
                            updateFixedRulesSummary()
                            refreshList()
                            Toast.makeText(this, "削除しました: ${selected.key}", Toast.LENGTH_SHORT).show()
                        }
                        2 -> {
                            val currentMap = LocalTextFormatter.parseRules(prefs.fixedReplacementRules)
                            var removed = 0
                            for (k in sameTargetKeys) {
                                if (currentMap.remove(k) != null) removed++
                            }
                            val updated = LocalTextFormatter.formatRulesCanonical(currentMap)
                            prefs.fixedReplacementRules = updated
                            updateFixedRulesSummary()
                            refreshList()
                            Toast.makeText(
                                this,
                                "「${selected.value}」のルールを${removed}件すべて削除しました",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }

        refreshList()

        val dialog = AlertDialog.Builder(this)
            .setTitle("ユーザー辞書・置換ルール一覧")
            .setView(dialogLayout)
            .setPositiveButton("＋ 新規登録", null)
            .setNeutralButton("🧪 変換テスト", null)
            .setNegativeButton("閉じる", null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                showAddSingleRuleDialog(onSaved = { refreshList() })
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                showRuleConversionTestDialog()
            }
        }
        dialog.show()
    }

    private fun showRuleConversionTestDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(20), dpToPx(12), dpToPx(20), dpToPx(8))
        }
        val testInput = EditText(this).apply {
            hint = "テストしたい文字を入力（例: iadl / 10時30分 / 公開）"
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = false
            maxLines = 3
        }
        val resultPreview = TextView(this).apply {
            text = "変換結果: （上に入力するとリアルタイムで結果が出ます）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#00695C"))
            setPadding(dpToPx(4), dpToPx(10), dpToPx(4), dpToPx(6))
        }
        val statusNote = TextView(this).apply {
            text = if (prefs.enableFixedReplacements) {
                "固定置換ルール: ON（現在の登録ルールで即時判定）"
            } else {
                "※ 現在「固定置換ルールを使う」がOFFになっています"
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#546E7A"))
        }

        testInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val input = s?.toString().orEmpty()
                if (input.isEmpty()) {
                    resultPreview.text = "変換結果: （上に入力するとリアルタイムで結果が出ます）"
                } else {
                    val converted = LocalTextFormatter.applyFixedReplacements(
                        input,
                        prefs.effectiveFixedReplacementRules
                    )
                    val tag = if (converted != input) "【変換あり】" else "（変化なし）"
                    resultPreview.text = "変換結果 $tag:\n$converted"
                }
            }
        })

        layout.addView(makeLabel("認識結果のシミュレーション入力"))
        layout.addView(testInput, matchWrapParams(bottomMarginDp = 6))
        layout.addView(resultPreview, matchWrapParams(bottomMarginDp = 4))
        layout.addView(statusNote, matchWrapParams(bottomMarginDp = 0))

        AlertDialog.Builder(this)
            .setTitle("🧪 置換ルール 動作テスト")
            .setView(layout)
            .setPositiveButton("閉じる", null)
            .show()
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun createScrollableMultilineEditText(
        hintText: String,
        initialText: String,
        minLineCount: Int,
        maxLineCount: Int
    ): EditText {
        // Inflating from XML with android:scrollbars="vertical" properly initializes View's
        // internal ScrollBarDrawable (avoiding View.onDrawScrollBars NPE on programmatic EditText).
        val editText = layoutInflater.inflate(R.layout.scrollable_edit_text, null) as EditText
        val boxBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(8).toFloat()
            setColor(Color.parseColor("#0D607D8B"))
            setStroke(dpToPx(1), Color.parseColor("#55607D8B"))
        }
        editText.apply {
            hint = hintText
            minLines = minLineCount
            maxLines = maxLineCount
            setText(initialText)
            background = boxBg
            setPadding(dpToPx(10), dpToPx(10), dpToPx(10), dpToPx(18))
            setOnTouchListener { view, event ->
                val edit = view as? EditText
                val canScroll = edit != null &&
                    (edit.canScrollVertically(-1) || edit.canScrollVertically(1) || edit.hasFocus())
                when (event.action and MotionEvent.ACTION_MASK) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                        if (canScroll) {
                            view.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
                false
            }
        }
        return editText
    }

    private fun showIndustryPresetPickerDialog() {
        val presets = ReplacementPreset.entries
        val currentRaw = prefs.fixedReplacementRules
        val labels = presets.map { preset ->
            val preview = LocalTextFormatter.mergeRulesDeduplicated(currentRaw, preset.rulesText)
            val total = preview.addedCount + preview.skippedDuplicateCount
            if (preview.addedCount == 0) {
                "${preset.displayName}（登録済み・${total}件）"
            } else if (preview.skippedDuplicateCount > 0) {
                "${preset.displayName}（未登録 ${preview.addedCount}件 / 重複 ${preview.skippedDuplicateCount}件）"
            } else {
                "${preset.displayName}（${total}件）"
            }
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("業界別プリセットを追記・削除")
            .setItems(labels) { _, which ->
                val selected = presets.getOrNull(which) ?: return@setItems
                val current = prefs.fixedReplacementRules
                val mergeRes = LocalTextFormatter.mergeRulesDeduplicated(
                    existingRaw = current,
                    incomingRaw = selected.rulesText
                )
                if (mergeRes.addedCount == 0) {
                    // Already registered -> offer to remove this preset cleanly
                    AlertDialog.Builder(this)
                        .setTitle("${selected.displayName}プリセットは登録済みです")
                        .setMessage("重複して二重登録されることはありません。このプリセットのルールを一覧から削除しますか？")
                        .setPositiveButton("このプリセットを削除") { _, _ ->
                            val (updated, removed) = LocalTextFormatter.removePresetRules(
                                existingRaw = prefs.fixedReplacementRules,
                                presetRulesRaw = selected.rulesText
                            )
                            prefs.fixedReplacementRules = updated
                            updateFixedRulesSummary()
                            Toast.makeText(
                                this@MainActivity,
                                "${selected.displayName}プリセット（${removed}件）を削除しました",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        .setNegativeButton("キャンセル", null)
                        .show()
                    return@setItems
                }
                prefs.fixedReplacementRules = mergeRes.mergedText
                updateFixedRulesSummary()
                val msg = if (mergeRes.skippedDuplicateCount > 0) {
                    "${selected.displayName}: 新規 ${mergeRes.addedCount}件を追加（重複 ${mergeRes.skippedDuplicateCount}件スキップ）"
                } else {
                    "${selected.displayName}プリセット（${mergeRes.addedCount}件）を追記しました"
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun handleImportRulesFromUri(uri: Uri) {
        val rawContent = readRulesFileSafely(uri) ?: return
        val parsed = LocalTextFormatter.parseRules(rawContent)
        if (parsed.isEmpty()) {
            Toast.makeText(
                this,
                "有効な置換ルールが見つかりませんでした（誤表記=>正表記 / CSV / TSV形式に対応）",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val count = parsed.size
        AlertDialog.Builder(this)
            .setTitle("置換ルールのインポート（${count}件）")
            .setMessage("読み込んだ ${count}件 のルールを既存のルールに追加（マージ）しますか？ それとも上書きしますか？")
            .setPositiveButton("既存ルールに追加（マージ）") { _, _ ->
                val mergeRes = LocalTextFormatter.mergeRulesDeduplicated(
                    existingRaw = prefs.fixedReplacementRules,
                    incomingRaw = rawContent
                )
                prefs.fixedReplacementRules = mergeRes.mergedText
                updateFixedRulesSummary()
                val msg = if (mergeRes.skippedDuplicateCount > 0) {
                    "新規 ${mergeRes.addedCount}件を追加しました（重複 ${mergeRes.skippedDuplicateCount}件スキップ）"
                } else {
                    "${mergeRes.addedCount}件のルールを読み込みました"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("上書き") { _, _ ->
                val (normalized, _) = LocalTextFormatter.normalizeImportedRules(rawContent)
                val (deduped, _) = LocalTextFormatter.deduplicateRules(normalized)
                val finalCount = LocalTextFormatter.parseRules(deduped).size
                prefs.fixedReplacementRules = deduped
                updateFixedRulesSummary()
                Toast.makeText(
                    this,
                    "${finalCount}件のルールで上書きしました（重複整理済み）",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun readRulesFileSafely(uri: Uri): String? {
        return try {
            val bytes = contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > MAX_IMPORT_FILE_BYTES) {
                        Toast.makeText(
                            this,
                            "ファイルサイズが大きすぎます（最大2MBまで）",
                            Toast.LENGTH_LONG
                        ).show()
                        return null
                    }
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
            if (bytes == null || bytes.isEmpty()) {
                Toast.makeText(this, "ファイルが空です", Toast.LENGTH_SHORT).show()
                return null
            }

            val utf8Text = String(bytes, Charsets.UTF_8)
            val replacementCount = utf8Text.count { it == '\uFFFD' }
            if (replacementCount > 0 && replacementCount * 50 >= utf8Text.length) {
                // Fallback for Shift-JIS / MS932 CSV files saved by Excel on Windows
                val ms932Text = runCatching {
                    String(bytes, Charset.forName("MS932"))
                }.getOrNull()
                if (ms932Text != null && ms932Text.count { it == '\uFFFD' } < replacementCount) {
                    ms932Text
                } else {
                    Toast.makeText(
                        this,
                        "文字コードの読み込みに失敗しました（UTF-8で保存し直してください）",
                        Toast.LENGTH_LONG
                    ).show()
                    null
                }
            } else {
                utf8Text
            }
        } catch (e: Throwable) {
            Toast.makeText(
                this,
                "ファイルの読み込みに失敗しました: ${e.message ?: "不明なエラー"}",
                Toast.LENGTH_LONG
            ).show()
            null
        }
    }

    private fun handleExportRulesToUri(uri: Uri) {
        val textToSave = prefs.fixedReplacementRules
        try {
            contentResolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(textToSave.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: run {
                Toast.makeText(this, "出力先ファイルを開けませんでした", Toast.LENGTH_SHORT).show()
                return
            }
            Toast.makeText(this, "置換ルールをエクスポートしました", Toast.LENGTH_SHORT).show()
        } catch (e: Throwable) {
            Toast.makeText(
                this,
                "エクスポートに失敗しました: ${e.message ?: "不明なエラー"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun updateStatusSummary() {
        val imeEnabled = isVoiceKeyboardEnabled()
        val imeStatus = if (imeEnabled) "有効" else "未設定"
        val micGranted = hasAudioPermission()
        val mic = if (micGranted) "OK" else "未許可"
        val provider = prefs.asrProvider
        val memoryBadge = if (provider == AsrProvider.HAAS_OFFLINE && HaasModelManager.isModelReady(this)) {
            if (HaasOnnxEngine.isSingletonLoaded()) {
                " / メモリ[⚡常駐済み]"
            } else {
                " / メモリ[⏳事前読込中…]"
            }
        } else {
            ""
        }
        statusText.text =
            "状態: エンジン[${provider.displayName}]$memoryBadge / キーボード[$imeStatus] / マイク[$mic]（PayPay安全）"

        micPermButton.visibility = if (micGranted) View.GONE else View.VISIBLE

        val hints = mutableListOf<String>()
        if (!micGranted) {
            hints.add("※ マイク権限を許可してください。")
        }
        if (!imeEnabled) {
            hints.add("※ 「① 音声キーボードを有効にする」から VoiceText をONにしてください。")
        }
        when (provider) {
            AsrProvider.HAAS_OFFLINE -> {
                if (!HaasModelManager.isModelReady(this)) {
                    hints.add("※ Haas を使用するには「Haasモデルをダウンロード」を完了してください（APIキー不要）。")
                }
            }
            AsrProvider.GEMINI_LIVE -> {
                if (prefs.geminiApiKey.isEmpty()) {
                    hints.add("※ Gemini APIキーを入力して保存してください。")
                }
            }
            AsrProvider.AMIVOICE -> {
                if (prefs.amivoiceApiKey.isEmpty()) {
                    hints.add("※ AmiVoice APPKEY を入力して保存してください。")
                }
            }
            AsrProvider.DEEPGRAM -> {
                if (prefs.deepgramApiKey.isEmpty()) {
                    hints.add("※ Deepgram APIキーを入力して保存してください。")
                }
            }
        }
        if (hints.isNotEmpty()) {
            statusHintText.text = hints.joinToString("\n")
            statusHintText.visibility = View.VISIBLE
        } else {
            statusHintText.visibility = View.GONE
        }

        val latest = prefs.lastTranscript
        if (latest.isNotEmpty()) {
            val preview = latest.replace(Regex("\\s+"), " ").take(24)
            recopyButton.text = "直前の文字起こしを再コピー（「$preview…」）"
            recopyButton.visibility = View.VISIBLE
        } else {
            recopyButton.visibility = View.GONE
        }
    }

    private fun makeSectionCard(): LinearLayout {
        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(12).toFloat()
            setColor(Color.parseColor("#14607D8B"))
            setStroke(dpToPx(1), Color.parseColor("#33607D8B"))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            setPadding(dpToPx(12), dpToPx(12), dpToPx(12), dpToPx(12))
        }
    }

    private fun makeSectionHeader(title: String): TextView {
        return TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dpToPx(8))
        }
    }

    private fun makeLabel(label: String): TextView {
        return TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dpToPx(2), 0, dpToPx(2))
        }
    }

    private fun matchWrapParams(bottomMarginDp: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dpToPx(bottomMarginDp)
        }
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Throwable) {
            Toast.makeText(this, "ブラウザを開けませんでした: $url", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dpToPx(dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    companion object {
        private const val CLIP_LABEL = "VoiceText"
        private const val GEMINI_AI_STUDIO_SPEND_URL = "https://aistudio.google.com/spend"
        private const val GOOGLE_CLOUD_BILLING_REPORTS_URL = "https://console.cloud.google.com/billing/reports"
        private const val DEFAULT_RULES_EXPORT_FILENAME = "voicetext_rules.txt"
        private const val MAX_IMPORT_FILE_BYTES = 2 * 1024 * 1024
        private const val MAX_ENROLL_CAPTURE_SEC = 20.0

        private val LIVE_MODEL_PRESETS: List<Pair<String, String>> = listOf(
            "gemini-3.5-transcribe-live" to "Gemini 3.5 Transcribe Live（標準・推奨）",
            "gemini-transcribe-live-1" to "Gemini Transcribe Live 1（互換）",
            "gemini-3.8-live" to "Gemini 3.8 Live（最新マルチモーダル）",
            "gemini-3.1-flash-live-preview" to "Gemini 3.1 Flash Live（軽量プレビュー）"
        )

        private val FORMAT_MODEL_PRESETS: List<Pair<String, String>> = listOf(
            "gemini-3.5-flash-lite" to "Gemini 3.5 Flash-Lite（最速・低コスト・推奨）",
            "gemini-3.6-flash" to "Gemini 3.6 Flash（高速・バランス）",
            "gemini-3.8-flash" to "Gemini 3.8 Flash（高精度 Flash）",
            "gemini-3.1-flash-lite" to "Gemini 3.1 Flash-Lite（軽量）",
            "gemini-4-hydrogen" to "Gemini 4 Hydrogen（最新4系・高速）",
            "gemini-4-argon" to "Gemini 4 Argon（最新4系）",
            "gemini-4-carbon" to "Gemini 4 Carbon（最新4系・高精度）",
            "gemini-4-neon" to "Gemini 4 Neon（最新4系・最上位）",
            "gemini-2.5-flash-lite" to "Gemini 2.5 Flash-Lite（旧世代・軽量）",
            "gemini-2.5-flash" to "Gemini 2.5 Flash（旧世代・標準）"
        )
    }
}
