package com.medukti.keyboard

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class MedUktiImeService : InputMethodService() {

    private enum class MicUiState { IDLE, LISTENING, LISTENING_POLISHING, POLISHING }
    private var cachedVibrator: Vibrator? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val isListening = AtomicBoolean(false)
    private var isProcessing = false
    private var lastCommittedLen = 0
    private var lastCommittedPhrase = ""
    @Volatile private var lastCommittedContext = ""
    private var pendingWrongPhrase: String? = null
    private var pendingRightPhrase: String? = null
    private var saveFixBar: View? = null
    private var tvSaveFixLabel: TextView? = null
    private var vadConsumerJob: Job? = null
    private var liveLoopJob: Job? = null
    private var pendingAutoListenJob: Job? = null
    private var pendingModeRestartRunnable: Runnable? = null
    private var userManuallyStopped = false
    private val pendingModeSwitchFrom = AtomicReference<AsrEngineType?>(null)
    private val pendingSegments = AtomicInteger(0)
    private val pendingUndeliveredText = AtomicReference<String?>(null)
    private val activeResolvedEngine = AtomicReference(AsrEngineType.MEDICAL)
    private var activeStreamClient: LiveStreamClient? = null
    private var bsRepeatCount = 0

    private var btnModeOdia: TextView? = null
    private var btnModeMedical: TextView? = null
    private var btnModeHinglish: TextView? = null
    private var micRingContainer: LinearLayout? = null
    private var ivKeyboardMic: ImageView? = null
    private var micAnimView: MicAnimView? = null

    private val processingWatchdog = Runnable {
        if (isProcessing && !isListening.get()) {
            isProcessing = false
            setMicUiState(MicUiState.IDLE)
        }
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF && isListening.get()) {
                stopContinuousDictation()
            }
        }
    }

    private fun buzz(ms: Long = 16L) {
        try {
            cachedVibrator?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {
        }
    }

    override fun onCreate() {
        super.onCreate()
        cachedVibrator = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            }
        } catch (_: Exception) {
            null
        }
        ContextCompat.registerReceiver(this, screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        serviceScope.launch(Dispatchers.IO) {
            MedicalNormalizer.init(this@MedUktiImeService)
            SileroVadDetector.createOrNull(this@MedUktiImeService)
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(screenOffReceiver) } catch (_: Exception) {}
        mainHandler.removeCallbacksAndMessages(null)
        isListening.set(false)
        activeStreamClient?.finishAndClose()
        activeStreamClient = null
        liveLoopJob?.cancel()
        vadConsumerJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreateInputView(): View {
        val view = layoutInflater.inflate(R.layout.keyboard_medukti, null)
        btnModeOdia = view.findViewById(R.id.btnModeOdia)
        btnModeMedical = view.findViewById(R.id.btnModeMedical)
        btnModeHinglish = view.findViewById(R.id.btnModeHinglish)
        micRingContainer = view.findViewById(R.id.micRingContainer)
        ivKeyboardMic = view.findViewById(R.id.ivKeyboardMic)
        micAnimView = view.findViewById(R.id.micAnimView)
        saveFixBar = view.findViewById(R.id.saveFixBar)
        tvSaveFixLabel = view.findViewById(R.id.tvSaveFixLabel)

        view.findViewById<View>(R.id.btnSaveFix)?.setOnClickListener {
            val w = pendingWrongPhrase
            val r = pendingRightPhrase
            if (!w.isNullOrBlank() && !r.isNullOrBlank()) {
                serviceScope.launch(Dispatchers.IO) { Prefs.appendPersonalFix(this@MedUktiImeService, w, r) }
                Toast.makeText(this, "Saved: $w → $r", Toast.LENGTH_SHORT).show()
            }
            pendingWrongPhrase = null
            pendingRightPhrase = null
            saveFixBar?.visibility = View.GONE
        }
        view.findViewById<View>(R.id.btnDismissFix)?.setOnClickListener {
            pendingWrongPhrase = null
            pendingRightPhrase = null
            saveFixBar?.visibility = View.GONE
        }

        fun selectMode(mode: AsrEngineType) {
            buzz(20L)
            val wasListening = isListening.get()
            val prevMode = Prefs.getEngine(this)
            Prefs.setEngine(this, mode)
            if (Prefs.isPerAppMode(this)) {
                Prefs.setAppEngine(this, currentInputEditorInfo?.packageName, mode)
            }
            activeResolvedEngine.set(mode)
            refreshModeUi()
            userManuallyStopped = false
            pendingModeRestartRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingModeRestartRunnable = null
            if (wasListening && prevMode != mode) {
                // Seamless zero-gap switch: flush buffered audio on prevMode inside the live loop without stopping AudioRecord
                pendingModeSwitchFrom.set(prevMode)
            } else if (!wasListening) {
                startContinuousDictation()
            }
        }

        val openSettingsLongClick = View.OnLongClickListener {
            buzz(18L)
            startActivity(Intent(this, MainActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            true
        }
        btnModeOdia?.setOnClickListener { selectMode(AsrEngineType.ODIA) }
        btnModeMedical?.setOnClickListener { selectMode(AsrEngineType.MEDICAL) }
        btnModeHinglish?.setOnClickListener { selectMode(AsrEngineType.HINGLISH) }
        btnModeOdia?.setOnLongClickListener(openSettingsLongClick)
        btnModeMedical?.setOnLongClickListener(openSettingsLongClick)
        btnModeHinglish?.setOnLongClickListener(openSettingsLongClick)

        micRingContainer?.setOnClickListener {
            buzz(22L)
            if (isProcessing && !isListening.get()) {
                mainHandler.removeCallbacks(processingWatchdog)
                vadConsumerJob?.cancel()
                isProcessing = false
                setMicUiState(MicUiState.IDLE)
                return@setOnClickListener
            }
            if (!isListening.get()) {
                userManuallyStopped = false
                startContinuousDictation()
            } else {
                stopContinuousDictation(userInitiated = true)
            }
        }

        view.findViewById<View>(R.id.keyPaste).setOnClickListener {
            buzz(14L)
            pasteFromClipboard()
        }
        view.findViewById<View>(R.id.keyPaste).setOnLongClickListener { anchor ->
            buzz(20L)
            showPasteHistoryMenu(anchor)
            true
        }

        val bsRepeatRunnable = object : Runnable {
            override fun run() {
                bsRepeatCount++
                if (bsRepeatCount >= 10) {
                    performWordBackspace()
                    mainHandler.postDelayed(this, 110L)
                } else {
                    performBackspace()
                    mainHandler.postDelayed(this, 65L)
                }
            }
        }
        view.findViewById<View>(R.id.keyBackspace).setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    buzz(10L)
                    bsRepeatCount = 0
                    performBackspace()
                    mainHandler.postDelayed(bsRepeatRunnable, 350L)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    bsRepeatCount = 0
                    mainHandler.removeCallbacks(bsRepeatRunnable)
                    true
                }
                else -> false
            }
        }

        val keyEnter = view.findViewById<View>(R.id.keyEnter)
        keyEnter.setOnClickListener {
            buzz(14L)
            performEnterOrAction()
        }
        keyEnter.setOnLongClickListener {
            buzz(18L)
            try {
                (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)?.showInputMethodPicker()
            } catch (_: Exception) {
            }
            true
        }

        refreshModeUi()
        return view
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        lastCommittedLen = 0
        pendingUndeliveredText.getAndSet(null)?.let { rescued ->
            if (rescued.isNotBlank()) commitTranscript(rescued)
        }
        if (!restarting) {
            userManuallyStopped = false
            // Per-App Mode Memory: automatically restore last mode used in this app
            if (Prefs.isPerAppMode(this)) {
                Prefs.getAppEngine(this, info?.packageName)?.let { remembered ->
                    Prefs.setEngine(this, remembered)
                }
            }
        }
        refreshModeUi()
        activeResolvedEngine.set(Prefs.getEngine(this))
        if (!isListening.get() && vadConsumerJob?.isActive != true) {
            isProcessing = false
            setMicUiState(MicUiState.IDLE)
        }
        if (!restarting && !userManuallyStopped && Prefs.isAutoListen(this) && !isListening.get()) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                pendingAutoListenJob?.cancel()
                if (isProcessing && vadConsumerJob?.isActive == true) {
                    pendingAutoListenJob = serviceScope.launch {
                        vadConsumerJob?.join()
                        if (!isListening.get() && !userManuallyStopped && isInputViewShown) {
                            startContinuousDictation()
                        }
                    }
                } else {
                    startContinuousDictation()
                }
            }
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        // Do NOT stop listening here: apps like Gemini fire onFinishInputView during scroll refreshes
        // while the keyboard window remains open. Actual close cleanup runs in onWindowHidden().
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        lastCommittedContext = ""
        pendingAutoListenJob?.cancel()
        pendingModeRestartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingModeRestartRunnable = null
        micAnimView?.setMode(MicAnimView.Mode.IDLE, immediate = true)
        if (isListening.get()) {
            stopContinuousDictation(userInitiated = false)
        }
    }

    private fun styleModePill(tv: TextView?, active: Boolean) {
        if (tv == null) return
        tv.setBackgroundResource(if (active) R.drawable.bg_key_accent else R.drawable.bg_key_dark)
        tv.setTextColor(android.graphics.Color.parseColor(if (active) "#FFFFFF" else "#9AA5B4"))
    }

    private fun refreshModeUi() {
        val engine = Prefs.getEngine(this)
        styleModePill(btnModeOdia, engine == AsrEngineType.ODIA)
        styleModePill(btnModeMedical, engine == AsrEngineType.MEDICAL)
        styleModePill(btnModeHinglish, engine == AsrEngineType.HINGLISH)
        setMicUiState(
            when {
                isListening.get() && pendingSegments.get() > 0 -> MicUiState.LISTENING_POLISHING
                isListening.get() -> MicUiState.LISTENING
                isProcessing || pendingSegments.get() > 0 -> MicUiState.POLISHING
                else -> MicUiState.IDLE
            }
        )
    }

    private fun setMicUiState(state: MicUiState) {
        ivKeyboardMic?.visibility = View.GONE
        micAnimView?.visibility = View.VISIBLE
        when (state) {
            MicUiState.IDLE -> {
                micRingContainer?.keepScreenOn = false
                micAnimView?.setMode(MicAnimView.Mode.IDLE)
            }
            MicUiState.LISTENING -> {
                micRingContainer?.keepScreenOn = true
                micAnimView?.setMode(MicAnimView.Mode.LISTENING)
            }
            MicUiState.LISTENING_POLISHING -> {
                micRingContainer?.keepScreenOn = true
                micAnimView?.setMode(MicAnimView.Mode.LISTENING_POLISHING)
            }
            MicUiState.POLISHING -> {
                micRingContainer?.keepScreenOn = false
                micAnimView?.setMode(MicAnimView.Mode.POLISHING)
            }
        }
    }

    private fun showPasteHistoryMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        val tag = CloudAsrClient.lastPipelineTag
        if (tag.isNotBlank()) {
            popup.menu.add(0, -2, 0, "⚡ $tag").isEnabled = false
        }
        popup.menu.add(0, -1, 1, "↺ Undo last phrase")
        val hist = Prefs.getHistory(this)
        hist.forEachIndexed { idx, item ->
            val preview = if (item.length > 42) item.take(40) + "…" else item
            popup.menu.add(0, idx, idx + 2, preview)
        }
        popup.setOnMenuItemClickListener { m ->
            when (m.itemId) {
                -2 -> {}
                -1 -> undoLastCommitted()
                else -> hist.getOrNull(m.itemId)?.takeIf { it.isNotEmpty() }?.let { commitQuickToken(it) }
            }
            true
        }
        popup.show()
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = cm.primaryClip
        val text = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
        } else ""
        if (text.isEmpty()) {
            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            return
        }
        val ic = currentInputConnection ?: return
        ic.finishComposingText()
        val before = ic.getTextBeforeCursor(20, 0)?.toString() ?: ""
        val needSpace = before.isNotEmpty() && !before.endsWith(" ") && !before.endsWith("\n") &&
            !text.startsWith(" ") && !text.startsWith("\n")
        val out = (if (needSpace) " " else "") + text
        ic.commitText(out, 1)
        lastCommittedLen = out.length
    }

    private fun commitQuickToken(token: String) {
        val ic = currentInputConnection ?: return
        ic.finishComposingText()
        ic.commitText(token, 1)
        lastCommittedLen = token.length
    }

    private fun performBackspace() {
        val ic = currentInputConnection ?: return
        ic.finishComposingText()
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            ic.deleteSurroundingText(1, 0)
        }
        lastCommittedLen = 0
    }

    private fun performWordBackspace() {
        val ic = currentInputConnection ?: return
        ic.finishComposingText()
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
            lastCommittedLen = 0
            return
        }
        val before = ic.getTextBeforeCursor(40, 0)?.toString().orEmpty()
        if (before.isEmpty()) return
        var idx = before.length
        while (idx > 0 && before[idx - 1].isWhitespace()) idx--
        while (idx > 0 && !before[idx - 1].isWhitespace()) idx--
        val delCount = (before.length - idx).coerceAtLeast(1)
        ic.deleteSurroundingText(delCount, 0)
        lastCommittedLen = 0
    }

    private fun undoLastCommitted() {
        val ic = currentInputConnection ?: return
        ic.finishComposingText()
        if (lastCommittedLen > 0) {
            ic.deleteSurroundingText(lastCommittedLen, 0)
            lastCommittedLen = 0
            val candidate = lastCommittedPhrase.trim().trimEnd('.', ',', '!', '?')
            if (candidate.isNotEmpty() && candidate.length <= 40 && candidate.split(Regex("\\s+")).size <= 3) {
                pendingWrongPhrase = candidate
            }
            Toast.makeText(this, "Undid last phrase", Toast.LENGTH_SHORT).show()
        }
    }

    private fun performEnterOrAction() {
        val ic = currentInputConnection ?: return
        ic.finishComposingText()
        val info = currentInputEditorInfo
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val multiLine = info != null && (info.inputType and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        if (!multiLine && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            ic.performEditorAction(action)
        } else {
            ic.commitText("\n", 1)
        }
        lastCommittedLen = 0
    }

    private fun commitTranscript(text: String, replaceSelection: Boolean = false, replaceComposing: Boolean = false) {
        val isPureNewline = text == "\n" || text == "\n\n"
        val rawClean = if (isPureNewline) text else text.trim()
        if (rawClean.isEmpty()) return

        mainHandler.post {
            val ic = currentInputConnection
            if (ic == null) {
                val prev = pendingUndeliveredText.get()
                pendingUndeliveredText.set(if (prev.isNullOrBlank()) rawClean else "$prev $rawClean")
                serviceScope.launch(Dispatchers.IO) { Prefs.appendHistory(this@MedUktiImeService, rawClean) }
                return@post
            }
            if (!replaceComposing) {
                ic.finishComposingText()
            }

            if (replaceSelection) {
                ic.commitText(rawClean, 1)
                lastCommittedLen = rawClean.length
                lastCommittedPhrase = rawClean.trim()
                serviceScope.launch(Dispatchers.IO) { Prefs.appendHistory(this@MedUktiImeService, rawClean) }
                return@post
            }

            val lowerCmd = rawClean.lowercase().trimEnd('.', ',', '!', '?')
            if (lowerCmd == "undo that" || lowerCmd == "delete last" || lowerCmd == "undo last") {
                undoLastCommitted()
                return@post
            }
            if (isPureNewline) {
                ic.commitText(rawClean, 1)
                lastCommittedLen = rawClean.length
                return@post
            }

            if (replaceComposing) {
                // Clear interim composing span before reading cursor context so spacing/caps are exact and zero text is duplicated
                ic.setComposingText("", 1)
                ic.finishComposingText()
            }
            val before = ic.getTextBeforeCursor(50, 0)?.toString() ?: ""
            val after = ic.getTextAfterCursor(1, 0)?.toString() ?: ""
            val trimmedBefore = before.trimEnd()
            val atSentenceStart = trimmedBefore.isEmpty() ||
                trimmedBefore.endsWith(".") ||
                trimmedBefore.endsWith("।") ||
                trimmedBefore.endsWith("?") ||
                trimmedBefore.endsWith("!") ||
                before.endsWith("\n")

            val formatted = if (atSentenceStart && rawClean[0] in 'a'..'z') {
                rawClean[0].uppercaseChar() + rawClean.substring(1)
            } else {
                rawClean
            }

            val startsWithPunct = formatted[0] in listOf('.', '।', ',', '?', '!', '\n')
            val needLeadingSpace = !startsWithPunct &&
                before.isNotEmpty() &&
                !before.endsWith(" ") &&
                !before.endsWith("\n")

            val afterChar = after.firstOrNull()
            val needTrailingSpace = afterChar != null &&
                !afterChar.isWhitespace() &&
                afterChar !in listOf('.', '।', ',', '?', '!', ')', ']', ':') &&
                !formatted.endsWith(" ") &&
                !formatted.endsWith("\n")

            val outText = (if (needLeadingSpace) " " else "") + formatted + (if (needTrailingSpace) " " else "")
            ic.commitText(outText, 1)
            lastCommittedLen = outText.length

            val cleanCommitted = formatted.trim().trimEnd('.', ',', '!', '?')
            lastCommittedPhrase = cleanCommitted
            val mergedCtx = if (lastCommittedContext.isBlank()) formatted.trim() else "$lastCommittedContext ${formatted.trim()}"
            lastCommittedContext = mergedCtx.takeLast(180)
            serviceScope.launch(Dispatchers.IO) { Prefs.appendHistory(this@MedUktiImeService, outText) }
            val wrong = pendingWrongPhrase
            if (wrong != null && cleanCommitted.isNotEmpty() && cleanCommitted.length <= 40 &&
                cleanCommitted.split(Regex("\\s+")).size <= 3 && !wrong.equals(cleanCommitted, ignoreCase = true)
            ) {
                pendingRightPhrase = cleanCommitted
                tvSaveFixLabel?.text = "Save fix: $wrong → $cleanCommitted"
                saveFixBar?.visibility = View.VISIBLE
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startContinuousDictation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Grant Microphone permission in MedUkti", Toast.LENGTH_SHORT).show()
            return
        }
        if (!CloudAsrClient.isNetworkAvailable(this)) {
            Toast.makeText(this, "No internet connection", Toast.LENGTH_SHORT).show()
            return
        }
        val selected = Prefs.getEngine(this)
        if ((selected == AsrEngineType.MEDICAL || selected == AsrEngineType.HINGLISH) &&
            Prefs.getGroqKey(this).isBlank() &&
            Prefs.getDeepgramKey(this).isBlank() &&
            Prefs.getElevenLabsKey(this).isBlank()
        ) {
            Toast.makeText(this, "Add your Groq or Deepgram API key in MedUkti", Toast.LENGTH_LONG).show()
            return
        }
        if (selected == AsrEngineType.ODIA &&
            Prefs.getElevenLabsKey(this).isBlank() &&
            Prefs.getDeepgramKey(this).isBlank() &&
            Prefs.getGroqKey(this).isBlank()
        ) {
            Toast.makeText(this, "Add your ElevenLabs or Deepgram API key in MedUkti", Toast.LENGTH_LONG).show()
            return
        }

        // Determine if optional Deepgram Live WebSocket Streaming should run (never when text is selected for Highlight-to-Edit)
        val hasSelectionAtStart = (currentInputConnection?.getSelectedText(0)?.toString()?.trim()?.length ?: 0) >= 2
        val useLiveStream = Prefs.isLiveStream(this) &&
            Prefs.getDeepgramKey(this).isNotBlank() &&
            !hasSelectionAtStart

        activeResolvedEngine.set(selected)
        isListening.set(true)
        isProcessing = false

        val segmentChannel = Channel<Pair<FloatArray, AsrEngineType>>(Channel.UNLIMITED)

        pendingSegments.set(0)
        vadConsumerJob = serviceScope.launch(Dispatchers.IO) {
            for ((seg, segEngine) in segmentChannel) {
                mainHandler.post {
                    setMicUiState(
                        if (isListening.get()) MicUiState.LISTENING_POLISHING else MicUiState.POLISHING
                    )
                }
                try {
                    val selectedText = withContext(Dispatchers.Main) {
                        currentInputConnection?.getSelectedText(0)?.toString()?.trim().orEmpty()
                    }
                    val res = CloudAsrClient.transcribeFinal(this@MedUktiImeService, segEngine, seg, cursorContext = lastCommittedContext)
                    res.onSuccess { spokenText ->
                        if (spokenText.isEmpty()) return@onSuccess
                        if (selectedText.length >= 2) {
                            // Highlight-to-Edit & Smart Voice Rewrite
                            val rewriteRes = CloudAsrClient.rewriteSelectedText(this@MedUktiImeService, selectedText, spokenText)
                            rewriteRes.onSuccess { rewritten ->
                                if (rewritten.isNotEmpty()) commitTranscript(rewritten, replaceSelection = true)
                            }.onFailure { err ->
                                mainHandler.post {
                                    Toast.makeText(this@MedUktiImeService, err.message ?: "Rewrite failed", Toast.LENGTH_SHORT).show()
                                }
                            }
                        } else {
                            commitTranscript(spokenText)
                        }
                    }.onFailure { err ->
                        mainHandler.post {
                            Toast.makeText(this@MedUktiImeService, err.message ?: "Network error", Toast.LENGTH_SHORT).show()
                        }
                    }
                } finally {
                    val rem = pendingSegments.decrementAndGet().coerceAtLeast(0)
                    mainHandler.post {
                        if (isListening.get()) {
                            setMicUiState(
                                if (rem == 0) MicUiState.LISTENING else MicUiState.LISTENING_POLISHING
                            )
                        }
                    }
                }
            }
            withContext(Dispatchers.Main + NonCancellable) {
                mainHandler.removeCallbacks(processingWatchdog)
                isProcessing = false
                if (!isListening.get()) setMicUiState(MicUiState.IDLE)
            }
        }

        val previousLoop = liveLoopJob
        liveLoopJob = serviceScope.launch(Dispatchers.IO) {
            previousLoop?.join()
            val sampleRate = 16000
            val frameSamples = 512 // 32 ms
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(frameSamples * 4)

            var recorder: AudioRecord? = null
            val sileroVad = SileroVadDetector.createOrNull(this@MedUktiImeService)
            val audioMgr = getSystemService(AUDIO_SERVICE) as? AudioManager
            var btScoStarted = false
            var btCommDeviceSet = false
            var streamClient: LiveStreamClient? = null
            var streamingActive = false

            val liveInterimGen = AtomicInteger(0)
            val liveFinalChannel = Channel<Triple<String, AsrEngineType, Int>>(Channel.UNLIMITED)
            val liveFinalConsumer = serviceScope.launch(Dispatchers.IO) {
                for ((rawFinal, finalEngine, finalGen) in liveFinalChannel) {
                    val cleaned = CloudAsrClient.polishLiveFinal(this@MedUktiImeService, rawFinal, finalEngine, topicContext = lastCommittedContext)
                    val matchesCurrentInterim = (liveInterimGen.get() == finalGen)
                    if (cleaned.isNotEmpty()) {
                        commitTranscript(cleaned, replaceComposing = matchesCurrentInterim)
                    } else if (matchesCurrentInterim) {
                        mainHandler.post {
                            currentInputConnection?.setComposingText("", 1)
                            currentInputConnection?.finishComposingText()
                        }
                    }
                }
            }

            fun openStream(engine: AsrEngineType) {
                streamClient?.finishAndClose()
                val client = LiveStreamClient(
                    ctx = this@MedUktiImeService,
                    engine = engine,
                    onInterim = { interim ->
                        liveInterimGen.incrementAndGet()
                        mainHandler.post {
                            currentInputConnection?.setComposingText(interim, 1)
                        }
                    },
                    onFinal = { rawFinal ->
                        liveFinalChannel.trySend(Triple(rawFinal, engine, liveInterimGen.get()))
                    },
                    onError = { errMsg ->
                        streamingActive = false
                        mainHandler.post {
                            currentInputConnection?.finishComposingText()
                            Toast.makeText(this@MedUktiImeService, "Live Stream: $errMsg (switched to batch)", Toast.LENGTH_SHORT).show()
                        }
                    }
                )
                if (client.connect()) {
                    streamClient = client
                    activeStreamClient = client
                    streamingActive = true
                }
            }

            try {
                var preferredBt: AudioDeviceInfo? = null
                val useBtMic = Prefs.isUseBtMic(this@MedUktiImeService)
                if (useBtMic && audioMgr != null) {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            val hasBtMic = audioMgr.getDevices(AudioManager.GET_DEVICES_INPUTS).any {
                                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            }
                            val btDev = if (hasBtMic) audioMgr.availableCommunicationDevices.firstOrNull {
                                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            } else null
                            if (btDev != null) {
                                btCommDeviceSet = audioMgr.setCommunicationDevice(btDev)
                                preferredBt = btDev
                            }
                        } else if (audioMgr.isBluetoothScoAvailableOffCall) {
                            val hasBt = audioMgr.getDevices(AudioManager.GET_DEVICES_INPUTS).any {
                                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            }
                            if (hasBt) {
                                @Suppress("DEPRECATION")
                                audioMgr.startBluetoothSco()
                                @Suppress("DEPRECATION")
                                audioMgr.isBluetoothScoOn = true
                                btScoStarted = true
                            }
                        }
                    } catch (_: Exception) {
                        // Never let a Bluetooth permission/routing error kill the phone's built-in mic
                        preferredBt = null
                    }
                }
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("Mic unavailable")
                }
                if (preferredBt != null) {
                    recorder.preferredDevice = preferredBt
                }
                if (useLiveStream) {
                    openStream(activeResolvedEngine.get())
                }
                recorder.startRecording()
                mainHandler.post {
                    if (isListening.get()) {
                        buzz(12L)
                        setMicUiState(if (pendingSegments.get() > 0) MicUiState.LISTENING_POLISHING else MicUiState.LISTENING)
                    }
                }

                val shortBuf = ShortArray(frameSamples)
                val floatBuf = FloatArray(frameSamples)
                val vadBuf = FloatArray(frameSamples)
                val softSplitSamples = sampleRate * 22 // After 22s, split cleanly on first ~256 ms breath pause
                val maxSegSamples = sampleRate * 35 // 35s hard ceiling if speaker never pauses
                val preRollSlots = 15 // 480 ms pre-roll so first soft syllable is never clipped
                val speechBuf = FloatArray(maxSegSamples + frameSamples * (preRollSlots + 2))
                var speechLen = 0
                val preRollBuf = Array(preRollSlots) { FloatArray(frameSamples) }
                val preRollLens = IntArray(preRollSlots)
                var preRollHead = 0
                var preRollCount = 0
                var inSpeech = false
                var consecSpeechFrames = 0
                var activeSpeechFrames = 0
                var silenceFrames = 0

                pendingModeSwitchFrom.set(null)
                while (isListening.get()) {
                    val switchedFrom = pendingModeSwitchFrom.getAndSet(null)
                    if (switchedFrom != null) {
                        if (streamingActive) {
                            openStream(activeResolvedEngine.get())
                        } else if (inSpeech && speechLen >= 4800 && activeSpeechFrames >= 4) {
                            pendingSegments.incrementAndGet()
                            segmentChannel.trySend(speechBuf.copyOf(speechLen) to switchedFrom)
                        }
                        speechLen = 0
                        preRollHead = 0
                        preRollCount = 0
                        inSpeech = false
                        consecSpeechFrames = 0
                        activeSpeechFrames = 0
                        silenceFrames = 0
                        sileroVad?.reset()
                    }
                    val read = recorder.read(shortBuf, 0, frameSamples)
                    if (read <= 0) {
                        delay(10)
                        continue
                    }
                    for (i in 0 until read) {
                        floatBuf[i] = shortBuf[i] / 32768.0f
                    }
                    val curEngine = activeResolvedEngine.get()
                    val rms = CloudAsrClient.computeRms(floatBuf, 0, read)

                    if (streamingActive) {
                        micAnimView?.updateAudioLevel(rms, rms >= 0.0015f)
                        if (rms in 0.0012f..0.025f) {
                            val g = (0.060f / rms).coerceAtMost(5.0f)
                            for (i in 0 until read) {
                                vadBuf[i] = (floatBuf[i] * g).coerceIn(-0.96f, 0.96f)
                            }
                            streamClient?.sendPcm16(vadBuf, read)
                        } else {
                            streamClient?.sendPcm16(floatBuf, read)
                        }
                        continue
                    }

                    val vadProb = if (sileroVad != null && read == frameSamples) {
                        if (rms in 0.0008f..0.015f) {
                            val preGain = (0.030f / rms).coerceAtMost(4.0f)
                            for (i in 0 until read) {
                                vadBuf[i] = (floatBuf[i] * preGain).coerceIn(-0.98f, 0.98f)
                            }
                            sileroVad.predict(vadBuf)
                        } else {
                            sileroVad.predict(floatBuf)
                        }
                    } else 1.0f
                    // Silero VAD hysteresis: 0.45 to start speech, 0.25 to stay in speech (prevents soft word endings from cutting off)
                    val isSpeechFrame = if (sileroVad != null) {
                        if (inSpeech) {
                            vadProb >= 0.25f && rms >= 0.0008f
                        } else {
                            vadProb >= 0.45f && rms >= 0.0012f
                        }
                    } else {
                        rms >= if (inSpeech) 0.0012f else 0.002f
                    }

                    micAnimView?.updateAudioLevel(rms, isSpeechFrame)

                    if (!inSpeech) {
                        val slot = if (preRollCount < preRollSlots) {
                            val idx = (preRollHead + preRollCount) % preRollSlots
                            preRollCount++
                            idx
                        } else {
                            val idx = preRollHead
                            preRollHead = (preRollHead + 1) % preRollSlots
                            idx
                        }
                        val n = read.coerceAtMost(frameSamples)
                        System.arraycopy(floatBuf, 0, preRollBuf[slot], 0, n)
                        preRollLens[slot] = n
                    }

                    if (isSpeechFrame) {
                        consecSpeechFrames++
                        if (inSpeech || consecSpeechFrames >= 2) activeSpeechFrames++
                        if (!inSpeech && consecSpeechFrames >= 2) {
                            inSpeech = true
                            for (k in 0 until preRollCount) {
                                val slot = (preRollHead + k) % preRollSlots
                                val n = preRollLens[slot].coerceAtMost(speechBuf.size - speechLen)
                                if (n > 0) {
                                    System.arraycopy(preRollBuf[slot], 0, speechBuf, speechLen, n)
                                    speechLen += n
                                }
                            }
                            preRollHead = 0
                            preRollCount = 0
                        } else if (inSpeech) {
                            val n = read.coerceAtMost(speechBuf.size - speechLen)
                            if (n > 0) {
                                System.arraycopy(floatBuf, 0, speechBuf, speechLen, n)
                                speechLen += n
                            }
                        }
                        silenceFrames = 0
                    } else {
                        consecSpeechFrames = 0
                        if (inSpeech) {
                            silenceFrames++
                            val n = read.coerceAtMost(speechBuf.size - speechLen)
                            if (n > 0) {
                                System.arraycopy(floatBuf, 0, speechBuf, speechLen, n)
                                speechLen += n
                            }
                        }
                    }

                    // Adaptive hangover + soft split window: natural thinking pauses without cutting mid-thought
                    val hangoverFrames = when {
                        speechLen >= softSplitSamples -> 10 // ~320 ms breath pause after 22s -> clean clause split
                        activeSpeechFrames < 40 -> 34       // ~1.09s for short replies (gives room to recall a drug name)
                        else -> 46                          // ~1.47s for longer clinical notes
                    }
                    val segDone = inSpeech && (silenceFrames >= hangoverFrames || speechLen >= maxSegSamples)
                    if (segDone) {
                        if (speechLen >= 4800 && activeSpeechFrames >= 4) {
                            pendingSegments.incrementAndGet()
                            segmentChannel.trySend(speechBuf.copyOf(speechLen) to curEngine)
                        }
                        speechLen = 0
                        inSpeech = false
                        activeSpeechFrames = 0
                        silenceFrames = 0
                        sileroVad?.reset()
                    }
                }

                if (!streamingActive && inSpeech && speechLen >= 4800 && activeSpeechFrames >= 4) {
                    val flushEngine = pendingModeSwitchFrom.getAndSet(null) ?: activeResolvedEngine.get()
                    pendingSegments.incrementAndGet()
                    segmentChannel.trySend(speechBuf.copyOf(speechLen) to flushEngine)
                }
            } catch (e: Exception) {
                mainHandler.post {
                    Toast.makeText(this@MedUktiImeService, e.message ?: "Mic error", Toast.LENGTH_SHORT).show()
                }
            } finally {
                val hadStream = streamClient != null
                streamClient?.finishAndClose()
                activeStreamClient = null
                if (hadStream) {
                    // Let Deepgram flush final utterance before closing sequential consumer
                    serviceScope.launch(Dispatchers.IO) {
                        delay(1700L)
                        liveFinalChannel.close()
                        liveFinalConsumer.join()
                        mainHandler.post {
                            if (!isListening.get()) currentInputConnection?.finishComposingText()
                        }
                    }
                } else {
                    liveFinalChannel.close()
                    mainHandler.post { currentInputConnection?.finishComposingText() }
                }
                segmentChannel.close()
                try { recorder?.stop() } catch (_: Exception) {}
                try { recorder?.release() } catch (_: Exception) {}
                try { sileroVad?.release() } catch (_: Exception) {}
                try {
                    if (btCommDeviceSet && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        audioMgr?.clearCommunicationDevice()
                    }
                    if (btScoStarted) {
                        @Suppress("DEPRECATION")
                        audioMgr?.isBluetoothScoOn = false
                        @Suppress("DEPRECATION")
                        audioMgr?.stopBluetoothSco()
                    }
                } catch (_: Exception) {}
                mainHandler.post {
                    isListening.set(false)
                    if (vadConsumerJob?.isActive == true) {
                        isProcessing = true
                        setMicUiState(MicUiState.POLISHING)
                        mainHandler.removeCallbacks(processingWatchdog)
                        mainHandler.postDelayed(processingWatchdog, 35000L)
                    } else {
                        isProcessing = false
                        setMicUiState(MicUiState.IDLE)
                    }
                }
            }
        }
    }

    private fun stopContinuousDictation(userInitiated: Boolean = false) {
        if (userInitiated) userManuallyStopped = true
        pendingAutoListenJob?.cancel()
        pendingModeRestartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingModeRestartRunnable = null
        isListening.set(false)
        activeStreamClient?.finishAndClose()
        activeStreamClient = null
        if (pendingSegments.get() > 0 || vadConsumerJob?.isActive == true) {
            isProcessing = true
            setMicUiState(MicUiState.POLISHING)
            mainHandler.removeCallbacks(processingWatchdog)
            mainHandler.postDelayed(processingWatchdog, 35000L)
        } else {
            isProcessing = false
            setMicUiState(MicUiState.IDLE)
        }
    }
}
