package com.example.voicefloat

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.example.voicefloat.format.AppTone
import com.example.voicefloat.format.CollectedTextContext
import com.example.voicefloat.format.FormatStreamHandle
import com.example.voicefloat.format.GeminiPostFormatter
import com.example.voicefloat.format.LocalTextFormatter
import com.example.voicefloat.format.LocalTextPreprocessor
import com.example.voicefloat.format.PromptTemplates
import com.example.voicefloat.format.SentencePrefetchPipeline
import com.example.voicefloat.format.TextContextCollector
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Official Android Voice Input Method (IME) providing direct cursor insertion via InputConnection
 * with ZERO AccessibilityService required — 100% compatible with PayPay & banking apps,
 * seamlessly switchable with ATOK/Gboard, and supporting mid-speech Newline/Space/Search actions.
 */
class VoiceFloatImeService : InputMethodService() {

    enum class State(val bgColor: Int, val icon: String, val statusLabel: String) {
        IDLE(Color.parseColor("#37474F"), "🎤", "タップ / 長押しで音声入力"),
        CONNECTING(Color.parseColor("#F57C00"), "・", "接続中…"),
        RECORDING(Color.parseColor("#D32F2F"), "■", "聞いています…（タップで完了）"),
        FINALIZING(Color.parseColor("#1976D2"), "…", "整形して入力中…"),
        DONE(Color.parseColor("#2E7D32"), "✓", "入力しました")
    }

    private enum class PostInsertAction {
        NONE,
        EDITOR_ACTION,
        NEWLINE_AND_CONTINUE,
        SPACE_AND_CONTINUE
    }

    private lateinit var prefs: Prefs
    private lateinit var geminiEngine: GeminiLiveEngine
    private lateinit var haasEngine: HaasOnnxEngine
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VoiceFloat-IME-Worker").apply { isDaemon = true }
    }

    private val audioRecorder = AudioStreamRecorder()
    private var activeHaasSession: Boolean = false
    private var activeStreamingClient: StreamingAsrClient? = null
    private val sessionCounter = AtomicLong(0L)

    // UI references
    private var inputRootView: View? = null
    private var statusPreviewText: TextView? = null
    private var aiFormatBadgeButton: TextView? = null
    private var aiFormatBadgeBg: GradientDrawable? = null
    private var myVoiceBadgeButton: TextView? = null
    private var myVoiceBadgeBg: GradientDrawable? = null
    private var whisperBadgeButton: TextView? = null
    private var whisperBadgeBg: GradientDrawable? = null
    private var engineBadgeButton: TextView? = null
    private var engineBadgeBg: GradientDrawable? = null
    private var micButton: TextView? = null
    private var micButtonBg: GradientDrawable? = null
    private var undoButton: TextView? = null
    private var backspaceButton: TextView? = null
    private var backspaceButtonBg: GradientDrawable? = null
    private var swipeHintBadge: TextView? = null
    private var swipeHintBg: GradientDrawable? = null
    private var newlineKeyButton: TextView? = null
    private var actionKeyButton: TextView? = null

    private var activeFormatStreamHandle: FormatStreamHandle? = null
    private var activeSentencePipeline: SentencePrefetchPipeline? = null
    private var isComposingStreamActive: Boolean = false
    private val liveCommittedText = StringBuilder()
    private var lastLiveCommittedChunk: String = ""
    private var sessionTextContext: CollectedTextContext = CollectedTextContext.EMPTY
    private var sessionEngineId: String = AsrEngine.ENGINE_GEMINI_LIVE
    private var stopTriggeredAtMs: Long = 0L
    private var recordingStartedAtMs: Long = 0L
    private var hasReceivedPartialSpeechInSession: Boolean = false

    @Volatile
    private var currentState: State = State.IDLE
    private var isLongPressRecording = false
    private var lastInsertedLength = 0
    private var lastDeletedAllText: String? = null
    private var isBackspaceHeld = false
    private var hasBackspaceRepeated = false
    private var isBackspaceSwipeAllArmed = false
    private var backspaceDownRawX = 0f
    private var pendingPostInsertAction: PostInsertAction = PostInsertAction.NONE
    private var pendingNewlineCount: Int = 0
    private var isReturningToPreviousIme: Boolean = false

    private val longPressRunnable = Runnable {
        if (currentState == State.IDLE || currentState == State.DONE) {
            isLongPressRecording = true
            vibrateShort()
            startRecordingSession()
        }
    }

    private val clearDoneBadgeRunnable = Runnable {
        if (currentState == State.DONE) {
            updateState(State.IDLE)
        }
    }

    private val delayedPrewarmRunnable = Runnable {
        if (currentState == State.IDLE && isInputViewShown) {
            prepareSelectedEngine()
        }
    }

    // Deferred by 1 frame after onStartInputView() so the keyboard window renders & animates
    // open instantaneously with zero UI-thread stall from AudioRecord/IPC setup.
    private var pendingAutoStartRunnable: Runnable? = null

    private val autoReturnRunnable = Runnable {
        if (prefs.imeAutoReturnToPrevious && !isReturningToPreviousIme) {
            switchBackToPreviousKeyboardSilent()
        }
    }

    private val backspaceRepeatRunnable = object : Runnable {
        override fun run() {
            if (!isBackspaceHeld || isBackspaceSwipeAllArmed) return
            hasBackspaceRepeated = true
            performBackspace()
            mainHandler.postDelayed(this, BACKSPACE_REPEAT_MS)
        }
    }

    private val pipelineSilenceCheckRunnable = object : Runnable {
        override fun run() {
            val pipeline = activeSentencePipeline ?: return
            if (currentState != State.RECORDING && currentState != State.CONNECTING) return
            pipeline.onSilenceCheck(SystemClock.uptimeMillis())
            mainHandler.postDelayed(this, PIPELINE_SILENCE_POLL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        com.example.voicefloat.format.KanjiReadingMatcher.initAsync(this)
        prefs = Prefs(this)
        geminiEngine = GeminiLiveEngine(prefs)
        haasEngine = HaasOnnxEngine(this, prefs)

        // Prewarm Haas ONNX, dictionary rules, voiceprint, and TLS socket off the main thread.
        VoiceFloatApplication.prewarmProcess(this)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // On 12GB/16GB devices configured for memory-resident mode (idleReleaseSec == 0),
        // ignore routine overnight TRIM_MEMORY_MODERATE (60) signals and release OrtSession
        // ONLY under genuine severe OOM pressure (RUNNING_CRITICAL or COMPLETE).
        val shouldRelease = if (prefs.haasIdleReleaseSec == 0) {
            level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_COMPLETE
        } else {
            level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_MODERATE
        }
        if (shouldRelease) {
            haasEngine.forceReleaseMemory()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreateInputView(): View {
        val baseH = dpToPx(12)
        val baseTop = dpToPx(10)
        val minBottomForImeBar = dpToPx(48)
        val baseBottomGap = dpToPx(12)

        val rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#1C1D22"))
            setPadding(baseH, baseTop, baseH, baseBottomGap + minBottomForImeBar)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        inputRootView = rootContainer

        // Pad above Android 15 edge-to-edge / Xiaomi HyperOS bottom IME bar (⌄ and 🌐 icons).
        rootContainer.setOnApplyWindowInsetsListener { view, insets ->
            val extraBottom: Int
            val extraLeft: Int
            val extraRight: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    WindowInsets.Type.navigationBars() or
                        WindowInsets.Type.tappableElement() or
                        WindowInsets.Type.displayCutout()
                )
                extraBottom = bars.bottom
                extraLeft = bars.left
                extraRight = bars.right
            } else {
                @Suppress("DEPRECATION")
                extraBottom = insets.systemWindowInsetBottom
                extraLeft = 0
                extraRight = 0
            }
            val safeBottom = maxOf(extraBottom, minBottomForImeBar)
            view.setPadding(
                baseH + extraLeft,
                baseTop,
                baseH + extraRight,
                baseBottomGap + safeBottom
            )
            insets
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // Top row: Live transcript preview + Settings shortcut
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(4), 0, dpToPx(4), dpToPx(10))
        }

        val preview = TextView(this).apply {
            text = State.IDLE.statusLabel
            setTextColor(Color.parseColor("#E0E0E0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 2
            minLines = 1
            ellipsize = TextUtils.TruncateAt.START
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusPreviewText = preview
        topRow.addView(preview)

        val aiBadgeBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(12).toFloat()
            setColor(Color.parseColor("#2E3038"))
        }
        aiFormatBadgeBg = aiBadgeBg
        val aiBtn = TextView(this).apply {
            background = aiBadgeBg
            text = "✨"
            setTextColor(Color.parseColor("#B0BEC5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(dpToPx(7), dpToPx(6), dpToPx(7), dpToPx(6))
            contentDescription = "AI整文のオンオフを切り替え"
            visibility = View.GONE
            setOnClickListener {
                vibrateShort()
                toggleAiFormatFromKeyboard()
            }
        }
        aiFormatBadgeButton = aiBtn
        topRow.addView(
            aiBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpToPx(4)
            }
        )

        val mvBadgeBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(12).toFloat()
            setColor(Color.parseColor("#2E3038"))
        }
        myVoiceBadgeBg = mvBadgeBg
        val myVoiceBtn = TextView(this).apply {
            background = mvBadgeBg
            text = "👤"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(dpToPx(7), dpToPx(6), dpToPx(7), dpToPx(6))
            contentDescription = "マイボイス（声紋フォーカス）を切り替え"
            visibility = View.GONE
            setOnClickListener {
                vibrateShort()
                toggleMyVoiceFromKeyboard()
            }
        }
        myVoiceBadgeButton = myVoiceBtn
        topRow.addView(
            myVoiceBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpToPx(4)
            }
        )

        val wBadgeBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(12).toFloat()
            setColor(Color.parseColor("#2E3038"))
        }
        whisperBadgeBg = wBadgeBg
        val whisperBtn = TextView(this).apply {
            background = wBadgeBg
            text = "🤫"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(dpToPx(7), dpToPx(6), dpToPx(7), dpToPx(6))
            contentDescription = "ささやき集音モードを切り替え"
            setOnClickListener {
                vibrateShort()
                toggleWhisperModeFromKeyboard()
            }
        }
        whisperBadgeButton = whisperBtn
        topRow.addView(
            whisperBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpToPx(4)
            }
        )

        val badgeBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(12).toFloat()
            setColor(Color.parseColor("#1565C0"))
        }
        engineBadgeBg = badgeBg
        val engineBtn = TextView(this).apply {
            background = badgeBg
            text = prefs.asrProvider.shortLabel
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(6))
            contentDescription = "音声認識エンジンを切り替え"
            setOnClickListener {
                vibrateShort()
                toggleEngineFromKeyboard()
            }
        }
        engineBadgeButton = engineBtn
        topRow.addView(
            engineBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpToPx(4)
            }
        )

        val settingsBtn = makePillButton("⚙", "#2E3038", "#CCCCCC").apply {
            setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(6))
            contentDescription = "VoiceText 設定を開く"
            setOnClickListener { openSettingsActivity() }
        }
        topRow.addView(
            settingsBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpToPx(4)
            }
        )
        root.addView(topRow)

        // Middle row: [Undo]  [Big Mic Circle]  [Backspace (swipe-left = Delete All)]
        val middleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dpToPx(2), 0, dpToPx(12))
        }

        val undoBtn = makePillButton("↶ 戻す", "#2C2E36", "#B0BEC5").apply {
            minimumWidth = dpToPx(76)
            minimumHeight = dpToPx(46)
            alpha = 0.45f
            setOnClickListener {
                vibrateShort()
                performUndo()
            }
        }
        undoButton = undoBtn
        middleRow.addView(
            undoBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dpToPx(22)
            }
        )

        val circleBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(State.IDLE.bgColor)
        }
        micButtonBg = circleBg

        val micSize = dpToPx(84)
        val mic = TextView(this).apply {
            background = circleBg
            text = State.IDLE.icon
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            gravity = Gravity.CENTER
            elevation = dpToPx(6).toFloat()
            contentDescription = "音声入力ボタン"
            setOnTouchListener { _, event -> handleMicTouch(event) }
        }
        micButton = mic
        middleRow.addView(mic, LinearLayout.LayoutParams(micSize, micSize))

        val backspaceBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(12).toFloat()
            setColor(Color.parseColor("#2C2E36"))
        }
        backspaceButtonBg = backspaceBg

        val backspaceBtn = TextView(this).apply {
            background = backspaceBg
            text = "⌫\n←全削除"
            setTextColor(Color.parseColor("#ECEFF1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(0f, 0.95f)
            gravity = Gravity.CENTER
            setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(6))
            minimumWidth = dpToPx(76)
            minimumHeight = dpToPx(46)
            maxLines = 2
            contentDescription = "1文字削除（左スライドで全削除）"
            setOnTouchListener { _, event -> handleBackspaceTouch(event) }
        }
        backspaceButton = backspaceBtn
        middleRow.addView(
            backspaceBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpToPx(22)
            }
        )
        root.addView(middleRow)

        // Bottom action bar: [⌨️ 元のキーボード] [空白] [改行 ↵] [検索/送信/完了]
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val switchImeBtn = makePillButton("⌨️ 元のキーボード", "#3949AB", "#FFFFFF").apply {
            setOnClickListener {
                vibrateShort()
                cancelActiveSession()
                switchBackToPreviousKeyboard()
            }
            setOnLongClickListener {
                vibrateShort()
                cancelActiveSession()
                showKeyboardPicker()
                true
            }
        }
        bottomRow.addView(switchImeBtn, weightedButtonParams(weight = 1.45f, endMarginDp = 6))

        val spaceBtn = makePillButton("空白", "#2C2E36", "#ECEFF1").apply {
            setOnClickListener {
                vibrateShort()
                handleSpaceKeyPressed()
            }
        }
        bottomRow.addView(spaceBtn, weightedButtonParams(weight = 0.8f, endMarginDp = 6))

        val newlineBtn = makePillButton("改行 ↵", "#2C2E36", "#ECEFF1").apply {
            setOnClickListener {
                vibrateShort()
                handleNewlineKeyPressed()
            }
        }
        newlineKeyButton = newlineBtn
        bottomRow.addView(newlineBtn, weightedButtonParams(weight = 0.9f, endMarginDp = 6))

        val actionBtn = makePillButton("完了", "#00695C", "#FFFFFF").apply {
            setOnClickListener {
                vibrateShort()
                handleActionKeyPressed()
            }
        }
        actionKeyButton = actionBtn
        bottomRow.addView(actionBtn, weightedButtonParams(weight = 0.95f, endMarginDp = 0))

        root.addView(bottomRow)
        rootContainer.addView(root)

        // ATOK-style floating shadow action hint bubble shown when touching/sliding ⌫ left.
        val hintBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(18).toFloat()
            setColor(Color.parseColor("#EB263238"))
            setStroke(dpToPx(1), Color.parseColor("#55FFFFFF"))
        }
        swipeHintBg = hintBg
        val hintView = TextView(this).apply {
            background = hintBg
            text = "← スライドで全削除"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(dpToPx(14), dpToPx(8), dpToPx(14), dpToPx(8))
            elevation = dpToPx(12).toFloat()
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        swipeHintBadge = hintView
        rootContainer.addView(
            hintView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dpToPx(4)
                marginEnd = dpToPx(4)
            }
        )

        updateState(State.IDLE)
        updateAiFormatBadgeUi()
        updateMyVoiceBadgeUi()
        updateWhisperBadgeUi()
        updateEngineBadgeUi()
        updateUndoAvailability()
        return rootContainer
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        mainHandler.removeCallbacks(autoReturnRunnable)
        isReturningToPreviousIme = false
        pendingPostInsertAction = PostInsertAction.NONE
        pendingNewlineCount = 0
        if (!restarting) {
            lastInsertedLength = 0
            lastDeletedAllText = null
            updateUndoAvailability()
        }
        updateAiFormatBadgeUi()
        updateMyVoiceBadgeUi()
        updateWhisperBadgeUi()
        updateEngineBadgeUi()
        updateActionButtonLabel(info)
        prepareSelectedEngine()

        pendingAutoStartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAutoStartRunnable = null

        // Automatically start listening when VoiceText opens (even when chat apps like LINE
        // pass `restarting = true` or right after a previous `DONE` state), with a short retry
        // while the keyboard slide-up animation settles so recording starts reliably every time.
        if (prefs.imeAutoStartRecording &&
            (currentState == State.IDLE || currentState == State.DONE) &&
            info != null &&
            info.inputType != InputType.TYPE_NULL &&
            !isPasswordInputType(info.inputType) &&
            isProviderReady(prefs.asrProvider) &&
            hasAudioPermission()
        ) {
            var attempts = 0
            val startTask = object : Runnable {
                override fun run() {
                    if (pendingAutoStartRunnable !== this) return
                    val canStartState = currentState == State.IDLE || currentState == State.DONE
                    if (!canStartState) {
                        pendingAutoStartRunnable = null
                        return
                    }
                    if (isInputViewShown) {
                        pendingAutoStartRunnable = null
                        startRecordingSession()
                    } else if (attempts < 4) {
                        attempts++
                        mainHandler.postDelayed(this, 45L)
                    } else {
                        pendingAutoStartRunnable = null
                    }
                }
            }
            pendingAutoStartRunnable = startTask
            mainHandler.post(startTask)
        }
    }

    override fun onFinishInput() {
        super.onFinishInput()
        pendingAutoStartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAutoStartRunnable = null
        // Safety guard: when focus moves to another input field mid-formatting, cancel active
        // network calls immediately so `setComposingText` / `finishComposingText` never misfire.
        if (currentState != State.IDLE || isComposingStreamActive || activeFormatStreamHandle != null) {
            cancelActiveSession()
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        pendingAutoStartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAutoStartRunnable = null
        isBackspaceHeld = false
        isBackspaceSwipeAllArmed = false
        resetBackspaceVisual()
        mainHandler.removeCallbacks(backspaceRepeatRunnable)
        mainHandler.removeCallbacks(autoReturnRunnable)
        mainHandler.removeCallbacks(longPressRunnable)
        mainHandler.removeCallbacks(delayedPrewarmRunnable)
        mainHandler.removeCallbacks(pipelineSilenceCheckRunnable)
        cancelActiveSession()
        geminiEngine.release()
        // Haas keeps OrtSession resident when haasIdleReleaseSec == 0 (default)
        haasEngine.scheduleIdleReleaseIfConfigured()
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        if (isReturningToPreviousIme) {
            isReturningToPreviousIme = false
            return
        }
        // Automatically hand control back to the previous default keyboard (e.g. ATOK)
        // when VoiceFloat closes (after Search/Send/Back/app switch), so the next tap
        // on any input field opens the default keyboard instead of VoiceFloat.
        if (prefs.imeAutoReturnToPrevious) {
            switchBackToPreviousKeyboardSilent()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        cancelActiveSession()
        geminiEngine.release()
        haasEngine.release()
        workerExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun handleMicTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isLongPressRecording = false
                if (currentState == State.IDLE || currentState == State.DONE) {
                    prepareSelectedEngine()
                    mainHandler.removeCallbacks(longPressRunnable)
                    mainHandler.postDelayed(longPressRunnable, LONG_PRESS_THRESHOLD_MS)
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (isLongPressRecording) {
                    isLongPressRecording = false
                    vibrateShort()
                    stopRecordingAndFinalize()
                } else {
                    when (currentState) {
                        State.IDLE, State.DONE -> {
                            vibrateShort()
                            startRecordingSession()
                        }

                        State.CONNECTING, State.RECORDING -> {
                            vibrateShort()
                            stopRecordingAndFinalize()
                        }

                        State.FINALIZING -> {
                            // Wait for active finalization to complete.
                        }
                    }
                }
                return true
            }
        }
        return false
    }

    private fun isProviderReady(provider: AsrProvider): Boolean {
        return when (provider) {
            AsrProvider.HAAS_OFFLINE -> haasEngine.isReady
            AsrProvider.GEMINI_LIVE -> prefs.geminiApiKey.isNotBlank()
            AsrProvider.AMIVOICE -> prefs.amivoiceApiKey.isNotBlank()
            AsrProvider.DEEPGRAM -> prefs.deepgramApiKey.isNotBlank()
        }
    }

    private fun missingConfigMessage(provider: AsrProvider): String {
        return when (provider) {
            AsrProvider.HAAS_OFFLINE -> "Haasモデルが未ダウンロードです（右上の⚙からダウンロードしてください）"
            AsrProvider.GEMINI_LIVE -> "Gemini APIキーを設定してください（右上の⚙から入力）"
            AsrProvider.AMIVOICE -> "AmiVoice APPKEYを設定してください（右上の⚙から入力）"
            AsrProvider.DEEPGRAM -> "Deepgram APIキーを設定してください（右上の⚙から入力）"
        }
    }

    private fun isAiFormatEnabledForCurrentProvider(): Boolean {
        return when (prefs.asrProvider) {
            AsrProvider.HAAS_OFFLINE -> prefs.postFormatWithGemini
            else -> prefs.enablePostFormat
        }
    }

    private fun updateAiFormatBadgeUi() {
        val btn = aiFormatBadgeButton ?: return
        if (prefs.apiKey.isBlank()) {
            btn.visibility = View.GONE
            return
        }
        btn.visibility = View.VISIBLE
        val enabled = isAiFormatEnabledForCurrentProvider()
        btn.text = if (enabled) "✨AI" else "✨"
        btn.setTextColor(if (enabled) Color.WHITE else Color.parseColor("#B0BEC5"))
        aiFormatBadgeBg?.setColor(
            if (enabled) Color.parseColor("#7B1FA2") else Color.parseColor("#2E3038")
        )
    }

    private fun toggleAiFormatFromKeyboard() {
        if (prefs.apiKey.isBlank()) {
            Toast.makeText(this, "AI整文には設定画面でGemini APIキーを入力してください", Toast.LENGTH_SHORT).show()
            openSettingsActivity()
            return
        }
        val nextEnabled = !isAiFormatEnabledForCurrentProvider()
        if (prefs.asrProvider == AsrProvider.HAAS_OFFLINE) {
            prefs.postFormatWithGemini = nextEnabled
        } else {
            prefs.enablePostFormat = nextEnabled
        }
        if (nextEnabled) {
            GeminiPostFormatter.prewarmConnection(prefs.apiKey, prefs.formatModelName)
        }
        updateAiFormatBadgeUi()
        val label = if (nextEnabled) {
            "✨ AI整文 ON（文脈誤変換補正あり）"
        } else {
            "⚡ オフライン最速（AI整文 OFF・0.2秒確定）"
        }
        if (currentState == State.RECORDING || currentState == State.CONNECTING) {
            statusPreviewText?.text = label
        } else {
            updateState(State.IDLE, customMessage = label)
        }
    }

    private fun updateMyVoiceBadgeUi() {
        val isHaas = prefs.asrProvider == AsrProvider.HAAS_OFFLINE
        val enrolled = HaasVoiceprintManager.hasVoiceprint(this)
        val btn = myVoiceBadgeButton ?: return
        if (!isHaas || !enrolled) {
            btn.visibility = View.GONE
            return
        }
        btn.visibility = View.VISIBLE
        val enabled = prefs.enableMyVoiceFocus
        btn.text = if (enabled) "👤自分" else "👤"
        btn.setTextColor(if (enabled) Color.WHITE else Color.parseColor("#B0BEC5"))
        myVoiceBadgeBg?.setColor(
            if (enabled) Color.parseColor("#00796B") else Color.parseColor("#2E3038")
        )
    }

    private fun toggleMyVoiceFromKeyboard() {
        if (!HaasVoiceprintManager.hasVoiceprint(this)) {
            Toast.makeText(this, "設定画面からマイボイスを登録してください", Toast.LENGTH_SHORT).show()
            openSettingsActivity()
            return
        }
        val nextEnabled = !prefs.enableMyVoiceFocus
        prefs.enableMyVoiceFocus = nextEnabled
        updateMyVoiceBadgeUi()
        val label = if (nextEnabled) {
            "👤 マイボイス ON（自分の声を優先認識）"
        } else {
            "マイボイス OFF（全員の声を認識）"
        }
        if (currentState == State.RECORDING || currentState == State.CONNECTING) {
            cancelActiveSession()
            startRecordingSession()
            statusPreviewText?.text = label
        } else {
            updateState(State.IDLE, customMessage = label)
        }
    }

    private fun updateWhisperBadgeUi() {
        val enabled = prefs.enableWhisperMode
        whisperBadgeButton?.text = if (enabled) "🤫小声" else "🤫"
        whisperBadgeButton?.setTextColor(if (enabled) Color.WHITE else Color.parseColor("#B0BEC5"))
        whisperBadgeBg?.setColor(
            if (enabled) Color.parseColor("#6A1B9A") else Color.parseColor("#2E3038")
        )
    }

    private fun toggleWhisperModeFromKeyboard() {
        val nextEnabled = !prefs.enableWhisperMode
        prefs.enableWhisperMode = nextEnabled
        updateWhisperBadgeUi()
        val label = if (nextEnabled) {
            "🤫 ささやき集音モード ON（小声・息ノイズ低減）"
        } else {
            "ささやき集音モード OFF（通常感度）"
        }
        if (currentState == State.RECORDING || currentState == State.CONNECTING) {
            // Restart capture immediately so the new sensitivity takes effect right away
            cancelActiveSession()
            startRecordingSession()
            statusPreviewText?.text = label
        } else {
            updateState(State.IDLE, customMessage = label)
        }
    }

    private fun updateEngineBadgeUi() {
        val provider = prefs.asrProvider
        engineBadgeButton?.text = provider.shortLabel
        val bgHex = when (provider) {
            AsrProvider.HAAS_OFFLINE -> "#00695C"
            AsrProvider.GEMINI_LIVE -> "#1565C0"
            AsrProvider.AMIVOICE -> "#E65100"
            AsrProvider.DEEPGRAM -> "#4527A0"
        }
        engineBadgeBg?.setColor(Color.parseColor(bgHex))
    }

    private fun toggleEngineFromKeyboard() {
        val current = prefs.asrProvider
        val all = AsrProvider.entries
        val startIdx = all.indexOf(current)
        var nextReady: AsrProvider? = null
        for (offset in 1 until all.size) {
            val candidate = all[(startIdx + offset) % all.size]
            if (isProviderReady(candidate)) {
                nextReady = candidate
                break
            }
        }
        if (nextReady == null) {
            val msg = "切替先のエンジンが未設定です（設定画面からAPIキーまたはHaasモデルを設定）"
            statusPreviewText?.text = msg
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            openSettingsActivity()
            return
        }

        cancelActiveSession()
        prefs.asrProvider = nextReady
        updateAiFormatBadgeUi()
        updateMyVoiceBadgeUi()
        updateEngineBadgeUi()
        prepareSelectedEngine()
        val modeLabel = if (nextReady.isOffline) "オフライン" else "オンライン"
        updateState(State.IDLE, customMessage = "エンジン切替: ${nextReady.displayName}（$modeLabel）")
    }

    private fun startRecordingSession() {
        val provider = prefs.asrProvider
        if (!isProviderReady(provider)) {
            val msg = missingConfigMessage(provider)
            updateState(State.IDLE, customMessage = msg)
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            return
        }
        if (!hasAudioPermission()) {
            statusPreviewText?.text = "マイク権限が必要です（右上の⚙から許可してください）"
            openSettingsActivity()
            return
        }

        // Layer 1: Collect app tone, preceding context (<=100 chars), selection, and dictionary (password-guarded).
        val collectedContext = TextContextCollector.collect(
            editorInfo = currentInputEditorInfo,
            inputConnection = currentInputConnection,
            prefs = prefs,
            isSearchBar = isSearchOrUrlField(currentInputEditorInfo)
        )
        // Password guard: never stream audio to external cloud APIs on password fields.
        if (collectedContext.isPasswordField && !provider.isOffline) {
            updateState(State.IDLE, customMessage = "パスワード欄では外部音声認識を使用できません")
            return
        }

        mainHandler.removeCallbacks(clearDoneBadgeRunnable)
        mainHandler.removeCallbacks(delayedPrewarmRunnable)
        mainHandler.removeCallbacks(autoReturnRunnable)
        mainHandler.removeCallbacks(pipelineSilenceCheckRunnable)
        pendingPostInsertAction = PostInsertAction.NONE
        pendingNewlineCount = 0
        recordingStartedAtMs = SystemClock.uptimeMillis()
        hasReceivedPartialSpeechInSession = false
        activeFormatStreamHandle?.cancel()
        activeFormatStreamHandle = null
        activeSentencePipeline?.cancel()
        activeSentencePipeline = null
        isComposingStreamActive = false
        liveCommittedText.setLength(0)
        lastLiveCommittedChunk = ""

        sessionTextContext = collectedContext
        sessionEngineId = provider.id
        val isSearchBar = isSearchOrUrlField(currentInputEditorInfo)
        val aiFormattingEligible = GeminiPostFormatter.shouldRunAiFormatting(prefs, provider.id, collectedContext)
        if (aiFormattingEligible) {
            GeminiPostFormatter.prewarmConnection(prefs.apiKey, prefs.formatModelName)
        }

        val sessionId = sessionCounter.incrementAndGet()
        val customDict = collectedContext.customDictionary
        val contextAppPkg = currentInputEditorInfo?.packageName
        val isHaasBatchPause = provider == AsrProvider.HAAS_OFFLINE &&
            prefs.haasInferenceMode == Prefs.HAAS_INFERENCE_BATCH

        // Requirement 2 + Aqua Voice Live Evolution:
        // Active for BOTH AI-formatted sessions AND pure-offline Haas Live Commit sessions
        // (never active on search bars, password fields, or edit mode).
        val enableLiveCommit = prefs.enableRealtimeLiveCommit &&
            !isSearchBar &&
            !collectedContext.isEditMode &&
            !collectedContext.isPasswordField
        if (prefs.enableFastStreamingFormat &&
            !isSearchBar &&
            !collectedContext.isEditMode &&
            !collectedContext.isPasswordField &&
            (aiFormattingEligible || enableLiveCommit)
        ) {
            val apiKeySnapshot = prefs.apiKey
            val formatModelSnapshot = prefs.formatModelName
            val promptModeSnapshot = prefs.promptMode
            val enableFixedSnapshot = prefs.enableFixedReplacements
            val fixedRulesSnapshot = prefs.effectiveFixedReplacementRules
            val lineBreakSnapshot = prefs.lineBreakMode

            val chunkFormatter = SentencePrefetchPipeline.ChunkFormatter { preprocessedChunk, trailingCtx, onComplete, onError ->
                // Check live preference per chunk so toggling ✨ / ✨AI mid-recording takes effect immediately
                val useAiNow = GeminiPostFormatter.shouldRunAiFormatting(prefs, provider.id, collectedContext)
                if (useAiNow) {
                    val chunkInstruction = PromptTemplates.buildSentenceChunkInstruction(
                        context = collectedContext,
                        trailingContext = trailingCtx,
                        rawText = preprocessedChunk
                    )
                    GeminiPostFormatter.streamFormat(
                        apiKey = apiKeySnapshot,
                        modelName = formatModelSnapshot,
                        promptMode = promptModeSnapshot,
                        rawText = preprocessedChunk,
                        context = collectedContext,
                        systemInstructionOverride = chunkInstruction,
                        onDelta = {},
                        onComplete = { formatted ->
                            onComplete(
                                LocalTextPreprocessor.restoreIntentionalFullWidthSpaces(
                                    preprocessedInput = preprocessedChunk,
                                    formattedOutput = formatted
                                )
                            )
                        },
                        onError = onError
                    )
                } else {
                    // 0ms pure-offline pass-through formatter (for Haas offline live commit!)
                    val basic = VoiceTextFormatter.applyBasicCommands(preprocessedChunk)
                    onComplete(basic)
                    FormatStreamHandle()
                }
            }

            var createdPipeline: SentencePrefetchPipeline? = null
            val liveReadyCallback: ((Int, String) -> Unit)? = if (enableLiveCommit) {
                { chunkIndex, formattedChunk ->
                    mainHandler.post {
                        if (sessionCounter.get() != sessionId) return@post
                        if (createdPipeline?.isCanceled() == true) return@post
                        if (currentState != State.RECORDING &&
                            currentState != State.CONNECTING &&
                            currentState != State.FINALIZING
                        ) {
                            return@post
                        }
                        commitLiveSentenceChunk(
                            chunkIndex = chunkIndex,
                            rawFormattedChunk = formattedChunk,
                            enableFixed = enableFixedSnapshot,
                            fixedRules = fixedRulesSnapshot,
                            lineBreakMode = lineBreakSnapshot
                        )
                    }
                }
            } else {
                null
            }

            val pipeline = SentencePrefetchPipeline(
                context = collectedContext,
                enableFixedReplacements = enableFixedSnapshot,
                fixedReplacementRules = fixedRulesSnapshot,
                formatter = chunkFormatter,
                onOrderedChunkReady = liveReadyCallback
            )
            createdPipeline = pipeline
            activeSentencePipeline = pipeline
            if (!isHaasBatchPause) {
                // Haas batch pause mode already performs audio VAD silence splitting inside HaasOnnxEngine
                mainHandler.postDelayed(pipelineSilenceCheckRunnable, PIPELINE_SILENCE_POLL_MS)
            }
        }

        val onPartialCb: (String) -> Unit = { partial ->
            mainHandler.post {
                if (sessionCounter.get() == sessionId &&
                    (currentState == State.RECORDING || currentState == State.CONNECTING)
                ) {
                    if (currentState == State.CONNECTING) {
                        updateState(State.RECORDING)
                    }
                    val trimmed = partial.trim()
                    if (trimmed.isNotEmpty()) {
                        hasReceivedPartialSpeechInSession = true
                        activeSentencePipeline?.onPartialTranscript(
                            partialRaw = trimmed,
                            nowMs = SystemClock.uptimeMillis(),
                            forceFlushBoundary = isHaasBatchPause
                        )
                        statusPreviewText?.text = if (collectedContext.isEditMode) {
                            "✏️ 編集指示: $trimmed"
                        } else {
                            trimmed
                        }
                    }
                }
            }
        }
        val onFinalCb: (String) -> Unit = { rawText ->
            mainHandler.post {
                if (sessionCounter.get() != sessionId) return@post
                activeHaasSession = false
                activeStreamingClient = null
                handleFinalTranscript(sessionId, rawText)
            }
        }
        val onErrorCb: (String) -> Unit = { errorMsg ->
            mainHandler.post {
                if (sessionCounter.get() != sessionId) return@post
                audioRecorder.stop()
                activeHaasSession = false
                activeStreamingClient = null
                isLongPressRecording = false
                updateState(State.IDLE, customMessage = errorMsg)
            }
        }

        // Direct provider dispatch (zero unnecessary indirection for Haas & Gemini Live)
        val immediateReady: Boolean = when (provider) {
            AsrProvider.HAAS_OFFLINE -> {
                activeStreamingClient = null
                activeHaasSession = true
                haasEngine.startSession(
                    customTerms = customDict,
                    contextAppPackage = contextAppPkg,
                    onPartial = onPartialCb,
                    onFinal = onFinalCb,
                    onError = onErrorCb
                )
                haasEngine.isLoadedInMemory()
            }

            AsrProvider.GEMINI_LIVE -> {
                activeHaasSession = false
                val client = GeminiLiveAsrClient(geminiEngine, customDict, contextAppPkg)
                activeStreamingClient = client
                client.start(onPartial = onPartialCb, onFinal = onFinalCb, onError = onErrorCb)
                geminiEngine.wasLastSessionPrewarmed()
            }

            AsrProvider.AMIVOICE -> {
                activeHaasSession = false
                val amivoiceRules = if (collectedContext.isPasswordField || !prefs.enableFixedReplacements) {
                    emptyMap()
                } else {
                    prefs.getParsedReplacementRules()
                }
                val client = AmiVoiceAsrClient(
                    appKey = prefs.amivoiceApiKey,
                    noLog = prefs.amivoiceNoLog,
                    dictionaryRules = amivoiceRules
                )
                activeStreamingClient = client
                client.start(onPartial = onPartialCb, onFinal = onFinalCb, onError = onErrorCb)
                false
            }

            AsrProvider.DEEPGRAM -> {
                activeHaasSession = false
                val deepgramTerms = if (collectedContext.isPasswordField || !prefs.enableFixedReplacements) {
                    emptyList()
                } else {
                    customDict
                }
                val client = DeepgramAsrClient(
                    apiKey = prefs.deepgramApiKey,
                    keyterms = deepgramTerms
                )
                activeStreamingClient = client
                client.start(onPartial = onPartialCb, onFinal = onFinalCb, onError = onErrorCb)
                false
            }
        }

        val whisperOn = prefs.enableWhisperMode
        val myVoiceOn = provider == AsrProvider.HAAS_OFFLINE &&
            prefs.enableMyVoiceFocus &&
            HaasVoiceprintManager.hasVoiceprint(this)
        val recordingBanner = when {
            collectedContext.isEditMode ->
                "✏️ 編集モード（選択 ${collectedContext.selectedText.length}文字）: 書き換え指示を話してください"
            !immediateReady && provider == AsrProvider.HAAS_OFFLINE ->
                "Haasモデル読込中…そのまま話せます"
            !immediateReady ->
                "${provider.shortLabel} 接続中…そのまま話せます"
            whisperOn && myVoiceOn ->
                "🤫👤 ささやき＋マイボイス中…（タップで確定）"
            myVoiceOn ->
                "👤 マイボイス集音中…（Haas・タップで確定）"
            whisperOn && provider == AsrProvider.HAAS_OFFLINE && prefs.haasInferenceMode == Prefs.HAAS_INFERENCE_BATCH ->
                "🤫 ささやき集音中…（Haas一括高速・タップで確定）"
            whisperOn ->
                "🤫 ささやき集音中…（小声で話してタップで確定）"
            provider == AsrProvider.HAAS_OFFLINE && prefs.haasInferenceMode == Prefs.HAAS_INFERENCE_BATCH ->
                "聞いています…（Haas一括高速・タップで確定）"
            else ->
                null
        }
        updateState(State.RECORDING, customMessage = recordingBanner)

        val streamClientRef = activeStreamingClient
        val isHaasRun = activeHaasSession
        val pipelineRef = activeSentencePipeline
        val started = audioRecorder.start(
            whisperMode = whisperOn,
            whisperBoostLevel = prefs.whisperBoostLevel,
            onAudioChunk = { pcmBytes ->
                if (sessionCounter.get() == sessionId) {
                    pipelineRef?.onAudioEnergy(computePcm16Rms(pcmBytes), SystemClock.uptimeMillis())
                    if (isHaasRun) {
                        haasEngine.pushAudioChunk(pcmBytes)
                    } else {
                        streamClientRef?.sendAudioChunk(pcmBytes)
                    }
                }
            },
            onError = { errorMsg ->
                mainHandler.post {
                    if (sessionCounter.get() != sessionId) return@post
                    if (isHaasRun) {
                        haasEngine.cancelSession()
                        activeHaasSession = false
                    } else {
                        streamClientRef?.release()
                        if (activeStreamingClient === streamClientRef) {
                            activeStreamingClient = null
                        }
                    }
                    isLongPressRecording = false
                    updateState(State.IDLE, customMessage = errorMsg)
                }
            }
        )

        if (!started) {
            if (isHaasRun) {
                haasEngine.cancelSession()
                activeHaasSession = false
            } else {
                streamClientRef?.release()
                if (activeStreamingClient === streamClientRef) {
                    activeStreamingClient = null
                }
            }
            isLongPressRecording = false
            updateState(State.IDLE)
        }
    }

    private fun stopRecordingAndFinalize() {
        if (currentState != State.CONNECTING && currentState != State.RECORDING) {
            return
        }

        val sessionId = sessionCounter.get()
        val isHaasRun = activeHaasSession
        val streamClient = activeStreamingClient
        stopTriggeredAtMs = SystemClock.uptimeMillis()
        updateState(State.FINALIZING)

        if (!isHaasRun && streamClient == null) {
            audioRecorder.stop()
            updateState(State.IDLE)
            return
        }

        workerExecutor.execute {
            audioRecorder.stop()
            if (sessionCounter.get() != sessionId) {
                if (isHaasRun) haasEngine.cancelSession() else streamClient?.release()
                return@execute
            }
            if (isHaasRun) {
                haasEngine.finishSession()
            } else {
                streamClient?.stopAndFinalize()
            }
        }
    }

    private fun cancelActiveSession() {
        pendingAutoStartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAutoStartRunnable = null
        sessionCounter.incrementAndGet()
        isLongPressRecording = false
        pendingPostInsertAction = PostInsertAction.NONE
        pendingNewlineCount = 0
        recordingStartedAtMs = SystemClock.uptimeMillis()
        hasReceivedPartialSpeechInSession = false
        mainHandler.removeCallbacks(pipelineSilenceCheckRunnable)
        activeSentencePipeline?.cancel()
        activeSentencePipeline = null
        activeFormatStreamHandle?.cancel()
        activeFormatStreamHandle = null
        // Never invoke finishComposingText() during cancel/field-switch/hide to prevent misfires
        isComposingStreamActive = false
        liveCommittedText.setLength(0)
        lastLiveCommittedChunk = ""
        audioRecorder.stop()
        if (activeHaasSession) {
            haasEngine.cancelSession()
            activeHaasSession = false
        }
        activeStreamingClient?.release()
        activeStreamingClient = null
        if (currentState != State.IDLE) {
            updateState(State.IDLE)
        }
    }

    private fun handleFinalTranscript(sessionId: Long, rawText: String) {
        mainHandler.removeCallbacks(pipelineSilenceCheckRunnable)
        val pipeline = activeSentencePipeline
        activeSentencePipeline = null

        val cleaned = rawText.trim()
        if (cleaned.isEmpty()) {
            pipeline?.cancel()
            if (liveCommittedText.isNotEmpty()) {
                val doneLive = liveCommittedText.toString().trimEnd('\n', '\r')
                prefs.lastTranscript = doneLive
                finishInsertionFeedback(doneLive)
                return
            }
            val action = pendingPostInsertAction
            val nlCount = pendingNewlineCount.coerceAtLeast(1)
            pendingPostInsertAction = PostInsertAction.NONE
            pendingNewlineCount = 0
            when (action) {
                PostInsertAction.NEWLINE_AND_CONTINUE -> {
                    val sep = if (canInsertNewline(currentInputEditorInfo)) "\n".repeat(nlCount) else " "
                    currentInputConnection?.commitText(sep, 1)
                    startRecordingSession()
                }

                PostInsertAction.SPACE_AND_CONTINUE -> {
                    currentInputConnection?.commitText(" ", 1)
                    startRecordingSession()
                }

                else -> {
                    val emptyMsg = if (haasEngine.lastSessionRejectedBySpeakerGate) {
                        "👤 登録声紋と一致しない音声（テレビ・他者等）を除外しました"
                    } else {
                        "音声が認識されませんでした"
                    }
                    updateState(State.IDLE, customMessage = emptyMsg)
                }
            }
            return
        }

        val isSearchBar = isSearchOrUrlField(currentInputEditorInfo)
        val collectedContext = sessionTextContext
        val isEditMode = collectedContext.isEditMode

        if (isEditMode && prefs.apiKey.isBlank()) {
            pipeline?.cancel()
            pendingPostInsertAction = PostInsertAction.NONE
            updateState(State.IDLE, customMessage = "編集モードにはGemini APIキーが必要です（⚙から入力）")
            return
        }

        // Layer 2: Decide whether to invoke Gemini AI post-formatting (never runs on password fields).
        val lineBreakMode = if (isSearchBar) LineBreakMode.NONE else prefs.lineBreakMode
        val enableFixed = prefs.enableFixedReplacements
        val fixedRules = prefs.effectiveFixedReplacementRules
        val useFastStreaming = prefs.enableFastStreamingFormat

        // Run 0ms local preprocessor first (filler removal + （笑）/？/brackets + fixed rules)
        // so smart-bypass can immediately commit already-clean short/medium utterances in ~0.15s!
        val localPreprocessed = if (isEditMode) {
            cleaned
        } else {
            LocalTextPreprocessor.preprocessForLlm(
                rawText = cleaned,
                enableFixedReplacements = enableFixed,
                fixedReplacementRules = fixedRules
            ).ifEmpty { VoiceTextFormatter.applyBasicCommands(cleaned) }
        }

        val aiEligible = GeminiPostFormatter.shouldRunAiFormatting(prefs, sessionEngineId, collectedContext)
        val shouldFormat = aiEligible && (
            isEditMode ||
                !prefs.enableSmartShortBypass ||
                if (isSearchBar) {
                    VOICE_COMMAND_HINT_REGEX.containsMatchIn(localPreprocessed)
                } else {
                    LocalTextPreprocessor.needsLlmFormattingAfterPreprocess(
                        preprocessedText = localPreprocessed,
                        rawText = cleaned,
                        context = collectedContext
                    )
                }
            )

        // Pure-offline / Layer-2-skipped path when mid-speech chunks were ALREADY live-committed:
        // Commit ONLY the remaining un-emitted tail so already-visible sentences are NEVER duplicated!
        if (!shouldFormat) {
            if (pipeline != null && pipeline.dispatchedChunkCount() > 0 && liveCommittedText.isNotEmpty()) {
                pipeline.finalizeWithFinalTranscript(cleaned) { plan ->
                    mainHandler.post {
                        if (sessionCounter.get() != sessionId) return@post
                        for (unemitted in plan.prefetchedFormattedChunks) {
                            commitLiveSentenceChunk(
                                chunkIndex = -1,
                                rawFormattedChunk = unemitted,
                                enableFixed = enableFixed,
                                fixedRules = fixedRules,
                                lineBreakMode = lineBreakMode
                            )
                        }
                        val tailRaw = plan.remainingTailRaw.trim()
                        if (tailRaw.isNotEmpty()) {
                            val tailBasic = VoiceTextFormatter.applyBasicCommands(tailRaw)
                            val tailLayer3 = LocalTextFormatter.processLayer3(
                                rawText = tailBasic,
                                enableFixedReplacements = enableFixed,
                                fixedReplacementRules = fixedRules,
                                lineBreakMode = lineBreakMode
                            )
                            if (tailLayer3.isNotEmpty()) {
                                val sepBeforeTail = computeSeparatorAfterPrefix(lastLiveCommittedChunk, lineBreakMode)
                                val toCommit = sepBeforeTail + tailLayer3
                                currentInputConnection?.commitText(toCommit, 1)
                                liveCommittedText.append(toCommit)
                                lastLiveCommittedChunk = tailLayer3
                                lastDeletedAllText = null
                                lastInsertedLength = liveCommittedText.length
                                updateUndoAvailability()
                                vibrateShort()
                            }
                        }
                        val totalText = liveCommittedText.toString().trimEnd('\n', '\r')
                        prefs.lastTranscript = totalText
                        val totalMs = if (stopTriggeredAtMs > 0L) SystemClock.uptimeMillis() - stopTriggeredAtMs else -1L
                        Log.i(LiveTranscribeClient.PERF_TAG, "IME stop->liveOfflineDone: ${totalMs}ms (len=${totalText.length})")
                        finishInsertionFeedback(totalText)
                    }
                }
                return
            }
            pipeline?.cancel()
            // Skip Layer 2 (0ms smart bypass!) and pass preprocessed text straight to Layer 3 commitText
            commitFormattedText(if (isSearchBar) sanitizeForSearchField(localPreprocessed) else localPreprocessed)
            return
        }

        // Requirement 2: If sentences were prefetched (and/or live-committed) mid-speech,
        // flush only any un-emitted prefetched chunks in order and SSE-stream ONLY the final sentence
        // (or dispatch the tail immediately in parallel if a prefix chunk is still in-flight!).
        if (useFastStreaming && pipeline != null && pipeline.dispatchedChunkCount() > 0 && !isEditMode && !isSearchBar) {
            pipeline.finalizeWithFinalTranscript(cleaned, prefetchTailInParallel = true) { plan ->
                mainHandler.post {
                    if (sessionCounter.get() != sessionId) return@post
                    if (plan.prefetchedFormattedChunks.isNotEmpty()) {
                        for (unemitted in plan.prefetchedFormattedChunks) {
                            commitLiveSentenceChunk(
                                chunkIndex = -1,
                                rawFormattedChunk = unemitted,
                                enableFixed = enableFixed,
                                fixedRules = fixedRules,
                                lineBreakMode = lineBreakMode
                            )
                        }
                        val ttft = if (stopTriggeredAtMs > 0L) SystemClock.uptimeMillis() - stopTriggeredAtMs else -1L
                        Log.i(
                            LiveTranscribeClient.PERF_TAG,
                            "IME stop->prefetchedPrefixInserted: ${ttft}ms (chunks=${plan.prefetchedFormattedChunks.size}, liveTotalLen=${liveCommittedText.length})"
                        )
                    }

                    val tailRaw = plan.remainingTailRaw.trim()
                    if (tailRaw.isEmpty()) {
                        val doneAll = liveCommittedText.toString().trimEnd('\n', '\r')
                        if (doneAll.isNotEmpty()) {
                            vibrateShort()
                            prefs.lastTranscript = doneAll
                            finishInsertionFeedback(doneAll)
                        } else {
                            updateState(State.IDLE, customMessage = "音声が認識されませんでした")
                        }
                        return@post
                    }

                    // Insert separator between already-committed sentence(s) and the incoming final sentence
                    val sepBeforeTail = computeSeparatorAfterPrefix(lastLiveCommittedChunk, lineBreakMode)
                    if (sepBeforeTail.isNotEmpty()) {
                        currentInputConnection?.commitText(sepBeforeTail, 1)
                        liveCommittedText.append(sepBeforeTail)
                        lastInsertedLength = liveCommittedText.length
                        updateUndoAvailability()
                    }
                    val prefixCommittedText = liveCommittedText.toString()

                    // Requirement 3: 0ms local preprocessor before sending the final sentence
                    val preprocessedTail = LocalTextPreprocessor.preprocessForLlm(
                        rawText = tailRaw,
                        enableFixedReplacements = enableFixed,
                        fixedReplacementRules = fixedRules
                    ).ifEmpty { tailRaw }

                    val tailInstruction = if (prefixCommittedText.isNotEmpty()) {
                        PromptTemplates.buildSentenceChunkInstruction(
                            context = collectedContext,
                            trailingContext = plan.trailingContextForTail,
                            rawText = preprocessedTail
                        )
                    } else {
                        null
                    }
                    startFormattedStreaming(
                        sessionId = sessionId,
                        rawFallbackText = tailRaw,
                        preprocessedForLlm = preprocessedTail,
                        collectedContext = collectedContext,
                        systemInstructionOverride = tailInstruction,
                        isSearchBar = isSearchBar,
                        isEditMode = isEditMode,
                        lineBreakMode = lineBreakMode,
                        enableFixed = enableFixed,
                        fixedRules = fixedRules,
                        useComposingRealtime = true,
                        alreadyCommittedPrefix = prefixCommittedText
                    )
                }
            }
            return
        }

        pipeline?.cancel()

        startFormattedStreaming(
            sessionId = sessionId,
            rawFallbackText = cleaned,
            preprocessedForLlm = localPreprocessed.ifEmpty { cleaned },
            collectedContext = collectedContext,
            systemInstructionOverride = null,
            isSearchBar = isSearchBar,
            isEditMode = isEditMode,
            lineBreakMode = lineBreakMode,
            enableFixed = enableFixed,
            fixedRules = fixedRules,
            useComposingRealtime = useFastStreaming,
            alreadyCommittedPrefix = ""
        )
    }

    /**
     * Requirement 1 + Speculative Instant Display:
     * - For normal dictation (`!isEditMode && useComposingRealtime`), immediately displays the
     *   0ms locally-cleaned text via `setComposingText` (~0.15-0.2s perceived latency!), then
     *   seamlessly replaces & commits it in-place with Gemini's polished result in `onComplete`
     *   (zero flicker, 100% accuracy preserved, safe fallback on error).
     * - For Edit Mode, streams Gemini SSE deltas directly via `setComposingText` -> `finishComposingText`.
     */
    private fun startFormattedStreaming(
        sessionId: Long,
        rawFallbackText: String,
        preprocessedForLlm: String,
        collectedContext: CollectedTextContext,
        systemInstructionOverride: String?,
        isSearchBar: Boolean,
        isEditMode: Boolean,
        lineBreakMode: LineBreakMode,
        enableFixed: Boolean,
        fixedRules: String,
        useComposingRealtime: Boolean,
        alreadyCommittedPrefix: String
    ) {
        activeFormatStreamHandle?.cancel()
        val rawAccumulated = StringBuilder()
        var lastDisplayText = ""
        var firstChunkLogged = alreadyCommittedPrefix.isNotEmpty()
        var showedInstantSpeculative = false

        fun renderForField(source: String): String {
            val layer3 = LocalTextFormatter.processLayer3(
                rawText = source,
                enableFixedReplacements = enableFixed,
                fixedReplacementRules = fixedRules,
                lineBreakMode = lineBreakMode
            )
            return if (isSearchBar) sanitizeForSearchField(layer3) else layer3
        }

        // Speculative Instant Composing Display (~0.15-0.20s perceived latency!):
        // Immediately show the 0ms locally-cleaned text in the input field while Gemini polishes in background.
        if (useComposingRealtime && !isEditMode) {
            val instantDisplay = renderForField(preprocessedForLlm)
            val ic = currentInputConnection
            if (ic != null && instantDisplay.isNotEmpty()) {
                isComposingStreamActive = true
                showedInstantSpeculative = true
                lastDisplayText = instantDisplay
                ic.setComposingText(instantDisplay, 1)
                statusPreviewText?.text = "✨ AI仕上げ中…"
                lastDeletedAllText = null
                lastInsertedLength = alreadyCommittedPrefix.length + instantDisplay.length
                updateUndoAvailability()
                if (!firstChunkLogged) {
                    firstChunkLogged = true
                    val ttft = if (stopTriggeredAtMs > 0L) SystemClock.uptimeMillis() - stopTriggeredAtMs else -1L
                    Log.i(LiveTranscribeClient.PERF_TAG, "IME stop->instantSpeculativeChar: ${ttft}ms (len=${instantDisplay.length})")
                    vibrateShort()
                }
            }
        }

        activeFormatStreamHandle = GeminiPostFormatter.streamFormat(
            apiKey = prefs.apiKey,
            modelName = prefs.formatModelName,
            promptMode = prefs.promptMode,
            rawText = preprocessedForLlm,
            context = collectedContext,
            systemInstructionOverride = systemInstructionOverride,
            onDelta = { delta ->
                mainHandler.post {
                    if (sessionCounter.get() != sessionId) return@post
                    rawAccumulated.append(delta)
                    // When speculative full text is already visible, avoid shrinking it to a tiny 2-char
                    // prefix on the first SSE delta; wait for atomic flicker-free polish at onComplete!
                    if (!useComposingRealtime || showedInstantSpeculative) return@post

                    val displayText = renderForField(rawAccumulated.toString())
                    if (displayText.isEmpty() || displayText == lastDisplayText) return@post
                    lastDisplayText = displayText

                    if (!firstChunkLogged) {
                        firstChunkLogged = true
                        val ttft = if (stopTriggeredAtMs > 0L) SystemClock.uptimeMillis() - stopTriggeredAtMs else -1L
                        Log.i(LiveTranscribeClient.PERF_TAG, "IME stop->firstComposingChar: ${ttft}ms (edit=$isEditMode)")
                        vibrateShort()
                    }
                    val ic = currentInputConnection
                    if (ic != null) {
                        isComposingStreamActive = true
                        ic.setComposingText(displayText, 1)
                        lastDeletedAllText = null
                        lastInsertedLength = alreadyCommittedPrefix.length + displayText.length
                        updateUndoAvailability()
                    }
                }
            },
            onComplete = { fullFormatted ->
                mainHandler.post {
                    if (sessionCounter.get() != sessionId) return@post
                    activeFormatStreamHandle = null
                    val finalClean = LocalTextPreprocessor.restoreIntentionalFullWidthSpaces(
                        preprocessedInput = preprocessedForLlm,
                        formattedOutput = VoiceTextFormatter.applyBasicCommands(fullFormatted)
                    )
                    val finalDisplay = renderForField(finalClean)
                    val totalMs = if (stopTriggeredAtMs > 0L) SystemClock.uptimeMillis() - stopTriggeredAtMs else -1L
                    Log.i(
                        LiveTranscribeClient.PERF_TAG,
                        "IME stop->streamDone: ${totalMs}ms (len=${finalDisplay.length}, speculative=$showedInstantSpeculative, edit=$isEditMode)"
                    )

                    if (useComposingRealtime) {
                        val ic = currentInputConnection
                        if (ic != null && finalDisplay.isNotEmpty()) {
                            ic.beginBatchEdit()
                            try {
                                if (finalDisplay != lastDisplayText) {
                                    ic.setComposingText(finalDisplay, 1)
                                }
                                ic.finishComposingText()
                            } finally {
                                ic.endBatchEdit()
                            }
                            isComposingStreamActive = false
                            if (!firstChunkLogged) vibrateShort()
                            lastDeletedAllText = null
                            val combinedAll = alreadyCommittedPrefix + finalDisplay
                            lastInsertedLength = combinedAll.length
                            updateUndoAvailability()
                            prefs.lastTranscript = combinedAll
                            finishInsertionFeedback(combinedAll)
                        } else if (isComposingStreamActive && ic != null) {
                            ic.finishComposingText()
                            isComposingStreamActive = false
                            val combinedAll = alreadyCommittedPrefix + lastDisplayText
                            prefs.lastTranscript = combinedAll
                            finishInsertionFeedback(combinedAll)
                        } else {
                            isComposingStreamActive = false
                            commitFormattedText(finalClean)
                        }
                    } else {
                        isComposingStreamActive = false
                        commitFormattedText(finalClean)
                    }
                }
            },
            onError = { errMsg ->
                mainHandler.post {
                    if (sessionCounter.get() != sessionId) return@post
                    activeFormatStreamHandle = null
                    if (useComposingRealtime && isComposingStreamActive && lastDisplayText.isNotEmpty()) {
                        // Speculative or partial streamed text is already in the field — commit cleanly!
                        currentInputConnection?.finishComposingText()
                        isComposingStreamActive = false
                        val combinedAll = alreadyCommittedPrefix + lastDisplayText
                        prefs.lastTranscript = combinedAll
                        val note = if (showedInstantSpeculative) {
                            "⚠ AI整文失敗・原文で確定（$errMsg）"
                        } else {
                            "$errMsg（途中まで確定）"
                        }
                        finishInsertionFeedback(combinedAll, warningNote = note)
                    } else {
                        isComposingStreamActive = false
                        if (isEditMode) {
                            // Never overwrite selected text with the spoken rewrite instruction on failure
                            pendingPostInsertAction = PostInsertAction.NONE
                            updateState(State.IDLE, customMessage = "$errMsg（選択テキストは保持しました）")
                        } else {
                            // Safe fallback: raw recognized text + Layer 3 (fixed replacements -> formatReadability)
                            val fallback = VoiceTextFormatter.applyBasicCommands(rawFallbackText)
                            val fallbackDisplay = renderForField(fallback)
                            val ic = currentInputConnection
                            if (ic != null && fallbackDisplay.isNotEmpty()) {
                                ic.commitText(fallbackDisplay, 1)
                                if (!firstChunkLogged) vibrateShort()
                                lastDeletedAllText = null
                                val combinedAll = alreadyCommittedPrefix + fallbackDisplay
                                lastInsertedLength = combinedAll.length
                                updateUndoAvailability()
                                prefs.lastTranscript = combinedAll
                                finishInsertionFeedback(combinedAll, warningNote = "$errMsg（原文を挿入）")
                            } else {
                                updateState(State.IDLE, customMessage = errMsg)
                            }
                        }
                    }
                }
            }
        )
    }

    private fun commitLiveSentenceChunk(
        chunkIndex: Int,
        rawFormattedChunk: String,
        enableFixed: Boolean,
        fixedRules: String,
        lineBreakMode: LineBreakMode
    ) {
        val cleaned = VoiceTextFormatter.applyBasicCommands(rawFormattedChunk)
        if (cleaned.isEmpty()) return
        val chunkLayer3 = LocalTextFormatter.processLayer3(
            rawText = cleaned,
            enableFixedReplacements = enableFixed,
            fixedReplacementRules = fixedRules,
            lineBreakMode = lineBreakMode
        )
        if (chunkLayer3.isEmpty()) return

        val sepBefore = computeSeparatorAfterPrefix(lastLiveCommittedChunk, lineBreakMode)
        val toCommit = sepBefore + chunkLayer3
        val ic = currentInputConnection ?: return
        ic.commitText(toCommit, 1)
        liveCommittedText.append(toCommit)
        lastLiveCommittedChunk = chunkLayer3
        lastDeletedAllText = null
        lastInsertedLength = liveCommittedText.length
        updateUndoAvailability()
        if (chunkIndex >= 0) {
            Log.i(
                LiveTranscribeClient.PERF_TAG,
                "IME liveChunkCommitted (idx=$chunkIndex, len=${toCommit.length}, total=${liveCommittedText.length})"
            )
        }
    }

    private fun computeSeparatorAfterPrefix(prefixLayer3: String, mode: LineBreakMode): String {
        if (mode == LineBreakMode.NONE || prefixLayer3.isEmpty()) return ""
        val trimmed = prefixLayer3.trimEnd(' ', '\t', '　', '」', '』', '）', ')', '》', '】')
        val endsSentence = trimmed.endsWith('。') || trimmed.endsWith('？') || trimmed.endsWith('！')
        if (!endsSentence) return ""
        return if (mode == LineBreakMode.BLANK_LINE) "\n\n" else "\n"
    }

    private fun computePcm16Rms(pcmBytes: ByteArray): Float {
        if (pcmBytes.size < 2) return 0f
        var sumSq = 0.0
        var count = 0
        // Stride by 8 bytes (4 samples) for near-zero CPU overhead (~0.01ms per 100ms chunk)
        var i = 0
        while (i + 1 < pcmBytes.size) {
            val lo = pcmBytes[i].toInt() and 0xFF
            val hi = pcmBytes[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort() / 32768.0
            sumSq += sample * sample
            count++
            i += 8
        }
        return if (count > 0) sqrt(sumSq / count).toFloat() else 0f
    }

    private fun commitFormattedText(text: String, warningNote: String? = null) {
        if (text.isEmpty()) {
            updateState(State.IDLE)
            return
        }

        // Layer 3 strict order immediately before commitText():
        // 1. Fixed replacement rules (applyFixedReplacements)
        // 2. Period-based readability line breaks (formatReadability)
        val isSearchBar = isSearchOrUrlField(currentInputEditorInfo)
        val effectiveBreakMode = if (isSearchBar) LineBreakMode.NONE else prefs.lineBreakMode
        val layer3Text = LocalTextFormatter.processLayer3(
            rawText = text,
            enableFixedReplacements = prefs.enableFixedReplacements,
            fixedReplacementRules = prefs.effectiveFixedReplacementRules,
            lineBreakMode = effectiveBreakMode
        )
        val formattedText = if (isSearchBar) sanitizeForSearchField(layer3Text) else layer3Text
        if (formattedText.isEmpty()) {
            updateState(State.IDLE)
            return
        }

        prefs.lastTranscript = formattedText
        val ic = currentInputConnection
        if (ic != null) {
            ic.commitText(formattedText, 1)
            val totalMs = if (stopTriggeredAtMs > 0L) SystemClock.uptimeMillis() - stopTriggeredAtMs else -1L
            Log.i(LiveTranscribeClient.PERF_TAG, "IME stop->commitDone: ${totalMs}ms (len=${formattedText.length})")
            lastDeletedAllText = null
            lastInsertedLength = formattedText.length
            updateUndoAvailability()
            vibrateShort()
            finishInsertionFeedback(formattedText, warningNote)
        } else {
            pendingPostInsertAction = PostInsertAction.NONE
            updateState(State.IDLE, customMessage = "入力欄に接続できませんでした")
        }
    }

    private fun finishInsertionFeedback(text: String, warningNote: String? = null) {
        val snippet = text.replace(Regex("\\s+"), " ").trim()
        val postAction = pendingPostInsertAction
        val nlCount = pendingNewlineCount.coerceAtLeast(1)
        pendingPostInsertAction = PostInsertAction.NONE
        pendingNewlineCount = 0

        when (postAction) {
            PostInsertAction.EDITOR_ACTION -> {
                val actionName = actionKeyButton?.text?.toString().orEmpty().ifBlank { "実行" }
                updateState(State.DONE, customMessage = warningNote ?: "✓ $snippet（$actionName 実行）")
                mainHandler.removeCallbacks(clearDoneBadgeRunnable)
                mainHandler.postDelayed(clearDoneBadgeRunnable, DONE_BADGE_MS)
                mainHandler.postDelayed({
                    performEditorActionOrEnter()
                    if (prefs.imeAutoReturnToPrevious) {
                        mainHandler.removeCallbacks(autoReturnRunnable)
                        mainHandler.postDelayed(autoReturnRunnable, AUTO_RETURN_AFTER_ACTION_DELAY_MS)
                    }
                }, ACTION_AFTER_COMMIT_DELAY_MS)
                return
            }

            PostInsertAction.NEWLINE_AND_CONTINUE -> {
                val sep = if (canInsertNewline(currentInputEditorInfo)) "\n".repeat(nlCount) else " "
                currentInputConnection?.commitText(sep, 1)
                lastInsertedLength += sep.length
                updateUndoAvailability()
                startRecordingSession()
                return
            }

            PostInsertAction.SPACE_AND_CONTINUE -> {
                currentInputConnection?.commitText(" ", 1)
                lastInsertedLength += 1
                updateUndoAvailability()
                startRecordingSession()
                return
            }

            PostInsertAction.NONE -> {
                val statusMsg = warningNote ?: if (snippet.isNotEmpty()) "✓ $snippet" else "✓ 入力しました"
                updateState(State.DONE, customMessage = statusMsg)
                mainHandler.removeCallbacks(clearDoneBadgeRunnable)
                mainHandler.postDelayed(clearDoneBadgeRunnable, DONE_BADGE_MS)

                if (prefs.imeAutoReturnToPrevious) {
                    mainHandler.removeCallbacks(autoReturnRunnable)
                    mainHandler.postDelayed(autoReturnRunnable, AUTO_RETURN_AFTER_COMMIT_DELAY_MS)
                } else {
                    mainHandler.removeCallbacks(delayedPrewarmRunnable)
                    mainHandler.postDelayed(delayedPrewarmRunnable, NEXT_PREWARM_DELAY_MS)
                }
            }
        }
    }

    private fun handleNewlineKeyPressed() {
        val allowNewline = canInsertNewline(currentInputEditorInfo)
        when (currentState) {
            State.CONNECTING, State.RECORDING -> {
                val elapsedSinceRecordStart = SystemClock.uptimeMillis() - recordingStartedAtMs
                // If user taps 改行 again right after starting a new line (before speaking),
                // insert an immediate extra newline/space without interrupting the active recording!
                if (!hasReceivedPartialSpeechInSession && elapsedSinceRecordStart < MULTI_NEWLINE_GRACE_MS) {
                    val sep = if (allowNewline) "\n" else " "
                    currentInputConnection?.commitText(sep, 1)
                    lastDeletedAllText = null
                    lastInsertedLength += 1
                    updateUndoAvailability()
                    return
                }
                pendingPostInsertAction = PostInsertAction.NEWLINE_AND_CONTINUE
                pendingNewlineCount = 1
                stopRecordingAndFinalize()
            }

            State.FINALIZING -> {
                // Accumulate multiple 改行 taps while finalizing (e.g. 2 taps -> "\n\n")!
                pendingPostInsertAction = PostInsertAction.NEWLINE_AND_CONTINUE
                pendingNewlineCount = if (allowNewline) {
                    (pendingNewlineCount + 1).coerceAtMost(MAX_QUEUED_NEWLINES)
                } else {
                    1
                }
            }

            State.IDLE, State.DONE -> {
                val sep = if (allowNewline) "\n" else " "
                currentInputConnection?.commitText(sep, 1)
                lastDeletedAllText = null
                lastInsertedLength = 0
                updateUndoAvailability()
            }
        }
    }

    private fun handleSpaceKeyPressed() {
        when (currentState) {
            State.CONNECTING, State.RECORDING -> {
                pendingPostInsertAction = PostInsertAction.SPACE_AND_CONTINUE
                stopRecordingAndFinalize()
            }

            State.FINALIZING -> {
                pendingPostInsertAction = PostInsertAction.SPACE_AND_CONTINUE
            }

            State.IDLE, State.DONE -> {
                currentInputConnection?.commitText(" ", 1)
                lastDeletedAllText = null
                lastInsertedLength = 0
                updateUndoAvailability()
            }
        }
    }

    private fun handleActionKeyPressed() {
        val triggerAction = shouldTriggerEditorAction(currentInputEditorInfo)
        when (currentState) {
            State.CONNECTING, State.RECORDING -> {
                // For LINE / SMS / messaging apps, stop at commit ("完了") without sending or adding an extra newline.
                // For Search / Go / Next fields, execute the editor action right after committing.
                pendingPostInsertAction = if (triggerAction) {
                    PostInsertAction.EDITOR_ACTION
                } else {
                    PostInsertAction.NONE
                }
                stopRecordingAndFinalize()
            }

            State.FINALIZING -> {
                if (triggerAction) {
                    pendingPostInsertAction = PostInsertAction.EDITOR_ACTION
                }
            }

            State.IDLE, State.DONE -> {
                if (triggerAction) {
                    performEditorActionOrEnter()
                    if (prefs.imeAutoReturnToPrevious) {
                        mainHandler.removeCallbacks(autoReturnRunnable)
                        mainHandler.postDelayed(autoReturnRunnable, AUTO_RETURN_AFTER_ACTION_DELAY_MS)
                    }
                } else {
                    if (prefs.imeAutoReturnToPrevious) {
                        switchBackToPreviousKeyboardSilent()
                    } else {
                        requestHideSelf(0)
                    }
                }
            }
        }
    }

    private fun prepareSelectedEngine() {
        if (currentState != State.IDLE && currentState != State.DONE) return
        // Eagerly warm Gemini HTTP/2 TLS socket right when keyboard opens (saves 200-400ms on first format!)
        val info = currentInputEditorInfo
        if (prefs.apiKey.isNotBlank() &&
            (prefs.enablePostFormat || prefs.postFormatWithGemini) &&
            (info == null || !isPasswordInputType(info.inputType))
        ) {
            GeminiPostFormatter.prewarmConnection(prefs.apiKey, prefs.formatModelName)
        }
        when (prefs.asrProvider) {
            AsrProvider.HAAS_OFFLINE -> {
                if (haasEngine.isReady) {
                    haasEngine.prepare(
                        onReady = {},
                        onError = { errMsg ->
                            mainHandler.post {
                                if (currentState == State.IDLE) {
                                    statusPreviewText?.text = errMsg
                                }
                            }
                        }
                    )
                }
            }

            AsrProvider.GEMINI_LIVE -> {
                if (geminiEngine.isReady) {
                    geminiEngine.prepare(
                        onReady = {},
                        onError = { errMsg ->
                            mainHandler.post {
                                if (currentState == State.IDLE) {
                                    statusPreviewText?.text = errMsg
                                }
                            }
                        }
                    )
                }
            }

            AsrProvider.AMIVOICE, AsrProvider.DEEPGRAM -> {
                // On-demand WebSocket open on session start (avoids billing idle streams)
            }
        }
    }

    private fun switchBackToPreviousKeyboard() {
        isReturningToPreviousIme = true
        val switched = switchToPreviousImeInternal()
        if (!switched) {
            isReturningToPreviousIme = false
            showKeyboardPicker()
        }
    }

    private fun switchBackToPreviousKeyboardSilent() {
        isReturningToPreviousIme = true
        if (!switchToPreviousImeInternal()) {
            isReturningToPreviousIme = false
        }
    }

    private fun switchToPreviousImeInternal(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                switchToPreviousInputMethod() || switchToNextInputMethod(false)
            } else {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                val token = window?.window?.attributes?.token
                @Suppress("DEPRECATION")
                (token != null && imm?.switchToLastInputMethod(token) == true)
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun showKeyboardPicker() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showInputMethodPicker()
    }

    private fun handleBackspaceTouch(event: MotionEvent): Boolean {
        val armThresholdPx = dpToPx(BACKSPACE_SWIPE_ARM_DP).toFloat()
        val cancelThresholdPx = dpToPx(BACKSPACE_SWIPE_CANCEL_DP).toFloat()

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                backspaceDownRawX = event.rawX
                isBackspaceHeld = true
                hasBackspaceRepeated = false
                isBackspaceSwipeAllArmed = false
                showSwipeHint(armed = false, progress = 0f)
                mainHandler.removeCallbacks(backspaceRepeatRunnable)
                mainHandler.postDelayed(backspaceRepeatRunnable, BACKSPACE_INITIAL_DELAY_MS)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isBackspaceHeld) return true
                val dx = event.rawX - backspaceDownRawX
                val progress = ((-dx) / armThresholdPx).coerceIn(0f, 1f)
                if (!isBackspaceSwipeAllArmed && dx <= -armThresholdPx) {
                    isBackspaceSwipeAllArmed = true
                    mainHandler.removeCallbacks(backspaceRepeatRunnable)
                    vibrateShort()
                    backspaceButtonBg?.setColor(Color.parseColor("#C62828"))
                    backspaceButton?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    backspaceButton?.text = "全削除"
                    showSwipeHint(armed = true, progress = 1f)
                } else if (isBackspaceSwipeAllArmed && dx > -cancelThresholdPx) {
                    isBackspaceSwipeAllArmed = false
                    resetBackspaceVisual(hideHint = false)
                    showSwipeHint(armed = false, progress = progress)
                } else {
                    showSwipeHint(armed = isBackspaceSwipeAllArmed, progress = progress)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val wasArmed = isBackspaceSwipeAllArmed
                val repeated = hasBackspaceRepeated
                isBackspaceHeld = false
                isBackspaceSwipeAllArmed = false
                hasBackspaceRepeated = false
                mainHandler.removeCallbacks(backspaceRepeatRunnable)
                resetBackspaceVisual(hideHint = true)

                if (wasArmed) {
                    vibrateShort()
                    performDeleteAllText()
                } else if (!repeated) {
                    vibrateShort()
                    performBackspace()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                isBackspaceHeld = false
                isBackspaceSwipeAllArmed = false
                hasBackspaceRepeated = false
                mainHandler.removeCallbacks(backspaceRepeatRunnable)
                resetBackspaceVisual(hideHint = true)
                return true
            }
        }
        return false
    }

    private fun showSwipeHint(armed: Boolean, progress: Float) {
        val badge = swipeHintBadge ?: return
        val bg = swipeHintBg ?: return
        if (armed) {
            bg.setColor(Color.parseColor("#F0C62828"))
            badge.text = "🗑 離すと全削除"
            badge.scaleX = 1.08f
            badge.scaleY = 1.08f
        } else {
            bg.setColor(Color.parseColor("#EB263238"))
            badge.text = "← スライドで全削除"
            badge.scaleX = 1f
            badge.scaleY = 1f
        }
        badge.translationX = -dpToPx(24) * progress
        badge.alpha = 0.88f + 0.12f * progress
        if (badge.visibility != View.VISIBLE) {
            badge.visibility = View.VISIBLE
        }
    }

    private fun resetBackspaceVisual(hideHint: Boolean = true) {
        backspaceButtonBg?.setColor(Color.parseColor("#2C2E36"))
        backspaceButton?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        backspaceButton?.text = "⌫\n←全削除"
        if (hideHint) {
            swipeHintBadge?.let { badge ->
                badge.visibility = View.GONE
                badge.translationX = 0f
                badge.scaleX = 1f
                badge.scaleY = 1f
            }
        }
    }

    private fun performDeleteAllText() {
        val ic = currentInputConnection ?: return
        val capturedText = readAllFieldText(ic)
        if (!capturedText.isNullOrEmpty()) {
            lastDeletedAllText = capturedText
        }

        ic.beginBatchEdit()
        try {
            ic.performContextMenuAction(android.R.id.selectAll)
            ic.commitText("", 1)

            val remainingBefore = ic.getTextBeforeCursor(MAX_DELETE_SWEEP_CHARS, 0)?.length ?: 0
            val remainingAfter = ic.getTextAfterCursor(MAX_DELETE_SWEEP_CHARS, 0)?.length ?: 0
            if (remainingBefore > 0 || remainingAfter > 0) {
                ic.deleteSurroundingText(remainingBefore, remainingAfter)
            }
        } finally {
            ic.endBatchEdit()
        }

        lastInsertedLength = 0
        updateUndoAvailability()
        statusPreviewText?.text = "すべて削除しました（↶ 戻す で復元できます）"
    }

    private fun readAllFieldText(ic: InputConnection): String? {
        val extracted = ic.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString()
        if (!extracted.isNullOrEmpty()) return extracted
        val before = ic.getTextBeforeCursor(MAX_DELETE_SWEEP_CHARS, 0)?.toString().orEmpty()
        val selected = ic.getSelectedText(0)?.toString().orEmpty()
        val after = ic.getTextAfterCursor(MAX_DELETE_SWEEP_CHARS, 0)?.toString().orEmpty()
        val combined = before + selected + after
        return combined.ifEmpty { null }
    }

    private fun performUndo() {
        val ic = currentInputConnection ?: return
        val deletedAll = lastDeletedAllText
        if (!deletedAll.isNullOrEmpty()) {
            ic.commitText(deletedAll, 1)
            lastDeletedAllText = null
            lastInsertedLength = deletedAll.length
            updateUndoAvailability()
            statusPreviewText?.text = "全削除を取り消しました"
            return
        }

        if (lastInsertedLength <= 0) return
        ic.deleteSurroundingText(lastInsertedLength, 0)
        lastInsertedLength = 0
        updateUndoAvailability()
        statusPreviewText?.text = "直前の入力を取り消しました"
    }

    private fun performBackspace() {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
        }
        if (lastInsertedLength > 0) {
            lastInsertedLength = (lastInsertedLength - 1).coerceAtLeast(0)
            updateUndoAvailability()
        }
    }

    private fun shouldTriggerEditorAction(info: EditorInfo?): Boolean {
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        return action == EditorInfo.IME_ACTION_SEARCH ||
            action == EditorInfo.IME_ACTION_GO ||
            action == EditorInfo.IME_ACTION_NEXT
    }

    private fun performEditorActionOrEnter() {
        val ic = currentInputConnection ?: return
        val info = currentInputEditorInfo
        if (!shouldTriggerEditorAction(info)) return

        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val handled = ic.performEditorAction(action) || sendDefaultEditorAction(false)
        if (!handled && (action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_GO)) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        }
    }

    private fun isSearchOrUrlField(info: EditorInfo?): Boolean {
        if (info == null) return false
        val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
        if (action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_GO) {
            // Even when Google.com uses a <textarea enterkeyhint="search">, it is a search bar
            // where committing '\n' triggers submit and hides the keyboard!
            return true
        }
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION
        return variation == InputType.TYPE_TEXT_VARIATION_URI ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
    }

    private fun canInsertNewline(info: EditorInfo?): Boolean {
        if (info == null) return true
        if (isSearchOrUrlField(info)) return false
        val flags = info.inputType
        val isMultiLine = (flags and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0 ||
            (flags and InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE) != 0
        return isMultiLine
    }

    private fun sanitizeForSearchField(text: String): String {
        return text
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('。', '、', '.')
    }

    private fun updateActionButtonLabel(info: EditorInfo?) {
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        actionKeyButton?.text = when (action) {
            EditorInfo.IME_ACTION_SEARCH -> "検索"
            EditorInfo.IME_ACTION_GO -> "検索/移動"
            EditorInfo.IME_ACTION_NEXT -> "次へ"
            // Never auto-send in SMS/LINE/chat apps — keep as safe "完了"
            else -> "完了"
        }
        newlineKeyButton?.text = if (canInsertNewline(info)) "改行 ↵" else "区切り"
    }

    private fun updateUndoAvailability() {
        undoButton?.let { btn ->
            val enabled = lastInsertedLength > 0 || !lastDeletedAllText.isNullOrEmpty()
            btn.isEnabled = enabled
            btn.alpha = if (enabled) 1f else 0.4f
        }
    }

    private fun updateState(state: State, customMessage: String? = null) {
        currentState = state
        val keepAwake = state == State.RECORDING || state == State.CONNECTING || state == State.FINALIZING
        inputRootView?.keepScreenOn = keepAwake
        window?.window?.let { win ->
            if (keepAwake) {
                win.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                win.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        micButtonBg?.setColor(state.bgColor)
        micButton?.text = state.icon
        statusPreviewText?.text = customMessage ?: state.statusLabel
    }

    private fun openSettingsActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
        } catch (_: Throwable) {
            Toast.makeText(this, "設定画面を開けませんでした", Toast.LENGTH_SHORT).show()
        }
    }

    private fun isPasswordInputType(inputType: Int): Boolean {
        return TextContextCollector.isPasswordInputType(inputType)
    }

    private fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun makePillButton(label: String, bgHex: String, textHex: String): TextView {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(12).toFloat()
            setColor(Color.parseColor(bgHex))
        }
        return TextView(this).apply {
            background = bg
            text = label
            setTextColor(Color.parseColor(textHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(dpToPx(8), dpToPx(11), dpToPx(8), dpToPx(11))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
    }

    private fun weightedButtonParams(weight: Float, endMarginDp: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            weight
        ).apply {
            marginEnd = dpToPx(endMarginDp)
        }
    }

    private fun dpToPx(dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    @Suppress("DEPRECATION")
    private fun vibrateShort() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                manager?.defaultVibrator
            } else {
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(
                VibrationEffect.createOneShot(VIBRATE_MS, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val LONG_PRESS_THRESHOLD_MS = 300L
        private const val VIBRATE_MS = 22L
        private const val DONE_BADGE_MS = 1200L
        private const val ACTION_AFTER_COMMIT_DELAY_MS = 60L
        private const val AUTO_RETURN_AFTER_COMMIT_DELAY_MS = 20L
        private const val AUTO_RETURN_AFTER_ACTION_DELAY_MS = 150L
        private const val NEXT_PREWARM_DELAY_MS = 300L
        private const val BACKSPACE_INITIAL_DELAY_MS = 380L
        private const val BACKSPACE_REPEAT_MS = 70L
        private const val BACKSPACE_SWIPE_ARM_DP = 44
        private const val BACKSPACE_SWIPE_CANCEL_DP = 24
        private const val MULTI_NEWLINE_GRACE_MS = 1400L
        private const val PIPELINE_SILENCE_POLL_MS = 250L
        private const val MAX_QUEUED_NEWLINES = 5
        private const val MAX_DELETE_SWEEP_CHARS = 10_000

        private val VOICE_COMMAND_HINT_REGEX = Regex(
            "スペース|かっこ|カッコ|括弧|改行|段落|空行|はてな|びっくり|えーと|あのー|えっと|いや|じゃなくて"
        )
    }
}
