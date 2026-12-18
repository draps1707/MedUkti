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
import android.media.AudioFormat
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
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class MedUktiImeService : InputMethodService() {

    private enum class MicUiState { IDLE, LISTENING, LISTENING_POLISHING, POLISHING }

    private data class UtteranceWorkItem(
        val id: Long,
        val engine: AsrEngineType,
        val fullSamples: FloatArray,
        val tailSamples: FloatArray?,
        val dgHandle: LiveStreamClient.FinalizeHandle?,
        val dgCodecTag: String,
        val whisperFutures: List<Future<String?>>,
        val hadInterimPreview: Boolean,
        val interimGen: Int
    )

    private var cachedVibrator: Vibrator? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val isListening = AtomicBoolean(false)
    private var isProcessing = false
    private var lastCommittedLen = 0
    private var lastCommittedPhrase = ""
    @Volatile private var lastCommittedContext = ""

    // Duplicate-commit guard (prevents double-paste on slow Jio stall/reconnect)
    private var lastCommittedFingerprint = ""
    private var lastCommittedAtMs = 0L
    private val utteranceSeq = AtomicLong(0L)
    private val committedUtteranceIds = ArrayDeque<Long>()

    private var pendingWrongPhrase: String? = null
    private var pendingRightPhrase: String? = null
    private var saveFixBar: View? = null
    private var tvSaveFixLabel: TextView? = null
    private var retryBar: View? = null
    private var tvRetryLabel: TextView? = null
    private val isRetryingClip = AtomicBoolean(false)

    private var vadConsumerJob: Job? = null
    private var liveLoopJob: Job? = null
    private var pendingAutoListenJob: Job? = null
    private var userManuallyStopped = false
    private val pendingModeSwitchFrom = AtomicReference<AsrEngineType?>(null)
    private val pendingSegments = AtomicInteger(0)
    private val pendingUndeliveredText = AtomicReference<String?>(null)
    private val activeResolvedEngine = AtomicReference(AsrEngineType.MEDICAL)
    @Volatile private var activeStreamClient: LiveStreamClient? = null
    private val liveInterimGen = AtomicInteger(0)
    private var bsRepeatCount = 0

    private var btnModeOdia: TextView? = null
    private var btnModeMedical: TextView? = null
    private var btnModeHinglish: TextView? = null
    private var micRingContainer: LinearLayout? = null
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
        micAnimView = view.findViewById(R.id.micAnimView)
        saveFixBar = view.findViewById(R.id.saveFixBar)
        tvSaveFixLabel = view.findViewById(R.id.tvSaveFixLabel)
        retryBar = view.findViewById(R.id.retryBar)
        tvRetryLabel = view.findViewById(R.id.tvRetryLabel)

        view.findViewById<View>(R.id.btnRetryClip)?.setOnClickListener {
            buzz(18L)
            retrySavedClip()
        }
        view.findViewById<View>(R.id.btnDismissRetry)?.setOnClickListener {
            buzz(12L)
            serviceScope.launch(Dispatchers.IO) {
                RetryQueueManager.clearAll(this@MedUktiImeService)
                withContext(Dispatchers.Main) { refreshRetryBar() }
            }
        }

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
            Prefs.setAppEngine(this, currentInputEditorInfo?.packageName, mode)
            activeResolvedEngine.set(mode)
            refreshModeUi()
            userManuallyStopped = false
            if (wasListening && prevMode != mode) {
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
        refreshRetryBar()
        return view
    }

    private fun refreshRetryBar() {
        serviceScope.launch(Dispatchers.IO) {
            val cnt = RetryQueueManager.count(this@MedUktiImeService)
            withContext(Dispatchers.Main) {
                if (cnt > 0) {
                    tvRetryLabel?.text = if (cnt == 1) "↻ 1 unsent clip saved" else "↻ $cnt unsent clips saved"
                    saveFixBar?.visibility = View.GONE
                    retryBar?.visibility = View.VISIBLE
                } else {
                    retryBar?.visibility = View.GONE
                }
            }
        }
    }

    private fun retrySavedClip() {
        if (!isRetryingClip.compareAndSet(false, true)) return
        if (!CloudAsrClient.isNetworkAvailable(this)) {
            isRetryingClip.set(false)
            Toast.makeText(this, "Still offline — clip stays saved", Toast.LENGTH_SHORT).show()
            return
        }
        tvRetryLabel?.text = "↻ Retrying saved clip…"
        setMicUiState(if (isListening.get()) MicUiState.LISTENING_POLISHING else MicUiState.POLISHING)
        serviceScope.launch(Dispatchers.IO) {
            try {
                val clip = RetryQueueManager.peekNewest(this@MedUktiImeService)
                if (clip == null) {
                    withContext(Dispatchers.Main) { refreshRetryBar() }
                    return@launch
                }
                val res = CloudAsrClient.transcribeSavedRetryClip(this@MedUktiImeService, clip, topicContext = lastCommittedContext)
                res.onSuccess { text ->
                    if (text.isNotEmpty()) {
                        commitTranscript(text)
                    }
                    withContext(Dispatchers.Main) { refreshRetryBar() }
                }.onFailure { err ->
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MedUktiImeService, err.message ?: "Retry failed — clip kept", Toast.LENGTH_SHORT).show()
                        refreshRetryBar()
                    }
                }
            } finally {
                isRetryingClip.set(false)
                withContext(Dispatchers.Main) {
                    if (!isListening.get() && !isProcessing && pendingSegments.get() == 0) {
                        setMicUiState(MicUiState.IDLE)
                    } else if (isListening.get() && pendingSegments.get() == 0) {
                        setMicUiState(MicUiState.LISTENING)
                    }
                }
            }
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        lastCommittedLen = 0
        pendingUndeliveredText.getAndSet(null)?.let { rescued ->
            if (rescued.isNotBlank()) commitTranscript(rescued)
        }
        CloudAsrClient.prewarmConnections(this)
        if (!restarting) {
            userManuallyStopped = false
            Prefs.getAppEngine(this, info?.packageName)?.let { remembered ->
                Prefs.setEngine(this, remembered)
            }
        }
        refreshModeUi()
        refreshRetryBar()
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
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        lastCommittedContext = ""
        pendingAutoListenJob?.cancel()
        micAnimView?.setMode(MicAnimView.Mode.IDLE, immediate = true)
        if (isListening.get()) {
            // Clear any active inline composing preview so Android doesn't auto-commit raw text before final polish arrives
            try {
                currentInputConnection?.setComposingText("", 1)
                currentInputConnection?.finishComposingText()
            } catch (_: Exception) {
            }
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

    private fun commitTranscript(
        text: String,
        replaceSelection: Boolean = false,
        replaceComposing: Boolean = false,
        utteranceId: Long = -1L
    ) {
        val isPureNewline = text == "\n" || text == "\n\n"
        val rawClean = if (isPureNewline) text else text.trim()
        if (rawClean.isEmpty()) return

        mainHandler.post {
            // Utterance-ID + text-fingerprint dedupe guard (blocks double-paste on slow Jio reconnects)
            if (utteranceId > 0L) {
                if (utteranceId in committedUtteranceIds) return@post
                committedUtteranceIds.addLast(utteranceId)
                while (committedUtteranceIds.size > 16) committedUtteranceIds.removeFirst()
            }
            if (!replaceSelection && !isPureNewline) {
                val fp = rawClean.lowercase().replace(Regex("[^a-z0-9\\u0B00-\\u0B7F\\u0900-\\u097F]"), "")
                val now = System.currentTimeMillis()
                if (fp.length >= 12 && fp == lastCommittedFingerprint && (now - lastCommittedAtMs) < 15_000L) {
                    if (replaceComposing) {
                        currentInputConnection?.setComposingText("", 1)
                        currentInputConnection?.finishComposingText()
                    }
                    return@post
                }
                lastCommittedFingerprint = fp
                lastCommittedAtMs = now
            }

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
            if (lowerCmd == "undo that" || lowerCmd == "scratch that" || lowerCmd == "delete last" || lowerCmd == "undo last" || lowerCmd == "clear last") {
                undoLastCommitted()
                return@post
            }
            if (isPureNewline) {
                ic.commitText(rawClean, 1)
                lastCommittedLen = rawClean.length
                return@post
            }

            if (replaceComposing) {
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
            lastCommittedContext = mergedCtx.takeLast(320)
            serviceScope.launch(Dispatchers.IO) { Prefs.appendHistory(this@MedUktiImeService, outText) }
            val wrong = pendingWrongPhrase
            if (wrong != null && cleanCommitted.isNotEmpty() && cleanCommitted.length <= 40 &&
                cleanCommitted.split(Regex("\\s+")).size <= 3 && !wrong.equals(cleanCommitted, ignoreCase = true)
            ) {
                pendingRightPhrase = cleanCommitted
                tvSaveFixLabel?.text = "Save fix: $wrong → $cleanCommitted"
                if (retryBar?.visibility != View.VISIBLE) {
                    saveFixBar?.visibility = View.VISIBLE
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startContinuousDictation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Grant Microphone permission in MedUkti", Toast.LENGTH_SHORT).show()
            return
        }
        // Hospital elevator / zero-bar dead-zone support: allow recording offline and auto-save to ↻ Retry!
        if (!CloudAsrClient.isNetworkAvailable(this)) {
            Toast.makeText(this, "Offline — dictation will save to ↻ Retry", Toast.LENGTH_SHORT).show()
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

        val hasSelectionAtStart = (currentInputConnection?.getSelectedText(0)?.toString()?.trim()?.length ?: 0) >= 2
        val showLivePreview = !hasSelectionAtStart

        activeResolvedEngine.set(selected)
        isListening.set(true)
        isProcessing = false

        val workChannel = Channel<UtteranceWorkItem>(Channel.UNLIMITED)

        pendingSegments.set(0)
        vadConsumerJob = serviceScope.launch(Dispatchers.IO) {
            try {
            for (item in workChannel) {
                mainHandler.post {
                    setMicUiState(
                        if (isListening.get()) MicUiState.LISTENING_POLISHING else MicUiState.POLISHING
                    )
                }
                try {
                    if (!CloudAsrClient.isNetworkAvailable(this@MedUktiImeService)) {
                        item.whisperFutures.forEach { it.cancel(true) }
                        val saved = CloudAsrClient.saveOfflineClipToRetry(this@MedUktiImeService, item.engine, item.fullSamples)
                        if (saved) {
                            mainHandler.post {
                                Toast.makeText(this@MedUktiImeService, "Offline — saved to ↻ Retry", Toast.LENGTH_SHORT).show()
                                refreshRetryBar()
                            }
                        }
                        continue
                    }
                    val selectedText = withContext(Dispatchers.Main) {
                        currentInputConnection?.getSelectedText(0)?.toString()?.trim().orEmpty()
                    }
                    val res = if (selectedText.length < 2 && (item.dgHandle != null || item.whisperFutures.isNotEmpty())) {
                        CloudAsrClient.completePipelinedUtterance(
                            ctx = this@MedUktiImeService,
                            engine = item.engine,
                            dgHandle = item.dgHandle,
                            dgCodecTag = item.dgCodecTag,
                            whisperFutures = item.whisperFutures,
                            tailSamples = item.tailSamples,
                            fullSamples = item.fullSamples,
                            topicContext = lastCommittedContext
                        )
                    } else {
                        item.whisperFutures.forEach { it.cancel(true) }
                        CloudAsrClient.transcribeFinal(
                            ctx = this@MedUktiImeService,
                            engine = item.engine,
                            samples = item.fullSamples,
                            cursorContext = lastCommittedContext
                        )
                    }
                    val shouldReplaceComposing = item.hadInterimPreview && (liveInterimGen.get() == item.interimGen)
                    res.onSuccess { spokenText ->
                        if (spokenText.isEmpty()) {
                            if (shouldReplaceComposing) {
                                mainHandler.post {
                                    currentInputConnection?.setComposingText("", 1)
                                    currentInputConnection?.finishComposingText()
                                }
                            }
                            return@onSuccess
                        }
                        if (selectedText.length >= 2) {
                            val rewriteRes = CloudAsrClient.rewriteSelectedText(this@MedUktiImeService, selectedText, spokenText)
                            rewriteRes.onSuccess { rewritten ->
                                if (rewritten.isNotEmpty()) commitTranscript(rewritten, replaceSelection = true, utteranceId = item.id)
                            }.onFailure { err ->
                                mainHandler.post {
                                    Toast.makeText(this@MedUktiImeService, err.message ?: "Rewrite failed", Toast.LENGTH_SHORT).show()
                                }
                            }
                        } else {
                            commitTranscript(spokenText, replaceComposing = shouldReplaceComposing, utteranceId = item.id)
                        }
                    }.onFailure { err ->
                        if (shouldReplaceComposing) {
                            mainHandler.post {
                                currentInputConnection?.setComposingText("", 1)
                                currentInputConnection?.finishComposingText()
                            }
                        }
                        mainHandler.post {
                            Toast.makeText(this@MedUktiImeService, "${err.message ?: "Network error"} — saved to Retry", Toast.LENGTH_SHORT).show()
                            refreshRetryBar()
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
            } finally {
                // Close any lingering WebSocket even on manual cancel while polishing
                if (!isListening.get()) {
                    val leftover = activeStreamClient
                    activeStreamClient = null
                    leftover?.finishAndClose()
                }
                withContext(Dispatchers.Main + NonCancellable) {
                    mainHandler.removeCallbacks(processingWatchdog)
                    isProcessing = false
                    if (!isListening.get()) setMicUiState(MicUiState.IDLE)
                }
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

            var streamClient: LiveStreamClient? = null
            val utteranceInterimActive = AtomicBoolean(false)

            fun openPipelinedStream(engine: AsrEngineType) {
                streamClient?.finishAndClose()
                streamClient = null
                activeStreamClient = null
                if (engine == AsrEngineType.ODIA || hasSelectionAtStart) return
                if (!CloudAsrClient.isNetworkAvailable(this@MedUktiImeService)) return
                if (Prefs.getDeepgramKey(this@MedUktiImeService).isBlank()) return
                val preferOpus = !AudioEncoder.isFastUnmeteredWifi(this@MedUktiImeService)
                val client = LiveStreamClient(
                    ctx = this@MedUktiImeService,
                    engine = engine,
                    preferOpus = preferOpus,
                    onInterim = if (showLivePreview) { interim ->
                        if (pendingSegments.get() == 0) {
                            val gen = liveInterimGen.incrementAndGet()
                            mainHandler.post {
                                val ic = currentInputConnection
                                val hasLiveSelection = (ic?.getSelectedText(0)?.length ?: 0) >= 2
                                if (isListening.get() && pendingSegments.get() == 0 && !hasLiveSelection && liveInterimGen.get() == gen) {
                                    utteranceInterimActive.set(true)
                                    ic?.setComposingText(interim, 1)
                                }
                            }
                        }
                    } else null,
                    onError = null // Silent fallback to compact Ogg/FLAC batch on WS drop
                )
                if (client.connect()) {
                    streamClient = client
                    activeStreamClient = client
                }
            }

            try {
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
                openPipelinedStream(activeResolvedEngine.get())
                recorder.startRecording()
                mainHandler.post {
                    if (isListening.get()) {
                        buzz(12L)
                        setMicUiState(if (pendingSegments.get() > 0) MicUiState.LISTENING_POLISHING else MicUiState.LISTENING)
                    }
                }

                val shortBuf = ShortArray(frameSamples)
                val floatBuf = FloatArray(frameSamples)
                val softSplitSamples = sampleRate * 18 // ChatGPT-feel clause split after 18s on natural breath pause
                val maxSegSamples = sampleRate * 35 // 35s hard ceiling
                val whisperSoftSliceSamples = sampleRate * 9 // Rolling Whisper micro-chunk at 9s breath pause
                val whisperHardSliceSamples = sampleRate * 12 // Rolling Whisper micro-chunk hard cap at 12s
                val whisperOverlapSamples = 5600 // 350 ms overlap so boundary drug names are NEVER cut in half
                val preRollSlots = 15 // 480 ms pre-roll
                val speechBuf = FloatArray(maxSegSamples + frameSamples * (preRollSlots + 2))
                var speechLen = 0
                var whisperChunkStartIdx = 0
                var currentWhisperFutures = ArrayList<Future<String?>>()

                val preRollBuf = Array(preRollSlots) { FloatArray(frameSamples) }
                val preRollLens = IntArray(preRollSlots)
                var preRollHead = 0
                var preRollCount = 0
                var inSpeech = false
                var consecSpeechFrames = 0
                var activeSpeechFrames = 0
                var silenceFrames = 0

                // Adaptive Ambient Room Noise Floor (Always-On Ward Shield Near-Field SNR Gate)
                var ambientFloorEma = 0.0030f

                fun dispatchUtterance(targetEngine: AsrEngineType) {
                    if (speechLen >= 4800 && activeSpeechFrames >= 4) {
                        val fullCopy = speechBuf.copyOf(speechLen)
                        val tailCopy = if (targetEngine != AsrEngineType.ODIA && !hasSelectionAtStart && speechLen - whisperChunkStartIdx >= 4000) {
                            val tailStart = if (whisperChunkStartIdx > 0) (whisperChunkStartIdx - whisperOverlapSamples).coerceAtLeast(0) else 0
                            speechBuf.copyOfRange(tailStart, speechLen)
                        } else null
                        pendingSegments.incrementAndGet()
                        val hadInterim = utteranceInterimActive.getAndSet(false)
                        val dgActive = streamClient?.takeIf { it.engine == targetEngine && it.isAlive() }
                        val dgHandle = dgActive?.requestFinalizeHandle()
                        val dgCodec = dgActive?.codecTag() ?: "Batch"
                        workChannel.trySend(
                            UtteranceWorkItem(
                                id = utteranceSeq.incrementAndGet(),
                                engine = targetEngine,
                                fullSamples = fullCopy,
                                tailSamples = tailCopy,
                                dgHandle = dgHandle,
                                dgCodecTag = dgCodec,
                                whisperFutures = currentWhisperFutures,
                                hadInterimPreview = hadInterim,
                                interimGen = liveInterimGen.get()
                            )
                        )
                    } else {
                        currentWhisperFutures.forEach { it.cancel(true) }
                        if (utteranceInterimActive.getAndSet(false)) {
                            mainHandler.post {
                                currentInputConnection?.setComposingText("", 1)
                                currentInputConnection?.finishComposingText()
                            }
                        }
                    }
                    speechLen = 0
                    whisperChunkStartIdx = 0
                    currentWhisperFutures = ArrayList()
                    inSpeech = false
                    consecSpeechFrames = 0
                    activeSpeechFrames = 0
                    silenceFrames = 0
                    sileroVad?.reset()
                }

                pendingModeSwitchFrom.set(null)
                while (isListening.get()) {
                    val switchedFrom = pendingModeSwitchFrom.getAndSet(null)
                    if (switchedFrom != null) {
                        if (inSpeech) {
                            dispatchUtterance(switchedFrom)
                        }
                        preRollHead = 0
                        preRollCount = 0
                        openPipelinedStream(activeResolvedEngine.get())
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

                    // Feed RAW floatBuf directly to Silero VAD v6 (ZERO 4x spy-mic whisper pre-boost!)
                    val vadProb = if (sileroVad != null && read == frameSamples) {
                        sileroVad.predict(floatBuf)
                    } else 1.0f

                    // Continuously calibrate room ambient noise floor during non-speech silence
                    if (!inSpeech && vadProb < 0.35f) {
                        ambientFloorEma = (ambientFloorEma * 0.94f + rms * 0.06f).coerceIn(0.0015f, 0.045f)
                    }

                    val startRmsGate = maxOf(0.0038f, ambientFloorEma * 2.8f)
                    val stayRmsGate = maxOf(0.0022f, ambientFloorEma * 1.6f)
                    val startVadGate = 0.50f
                    val stayVadGate = 0.28f

                    val isSpeechFrame = if (sileroVad != null) {
                        if (inSpeech) {
                            vadProb >= stayVadGate && rms >= stayRmsGate
                        } else {
                            vadProb >= startVadGate && rms >= startRmsGate
                        }
                    } else {
                        rms >= if (inSpeech) stayRmsGate else startRmsGate
                    }

                    micAnimView?.updateAudioLevel(rms, isSpeechFrame)

                    if (!inSpeech) {
                        // Keep WebSocket warm with 22-byte KeepAlive during silence (zero ward audio streamed!)
                        streamClient?.maybeSendKeepAlive()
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
                            // Reconnect stream automatically if Jio dropped it while idle
                            if (curEngine != AsrEngineType.ODIA && !hasSelectionAtStart &&
                                (streamClient == null || streamClient?.isAlive() != true)
                            ) {
                                openPipelinedStream(curEngine)
                            }
                            for (k in 0 until preRollCount) {
                                val slot = (preRollHead + k) % preRollSlots
                                val n = preRollLens[slot].coerceAtMost(speechBuf.size - speechLen)
                                if (n > 0) {
                                    System.arraycopy(preRollBuf[slot], 0, speechBuf, speechLen, n)
                                    speechLen += n
                                    streamClient?.sendPcm16(preRollBuf[slot], n)
                                }
                            }
                            preRollHead = 0
                            preRollCount = 0
                        } else if (inSpeech) {
                            val n = read.coerceAtMost(speechBuf.size - speechLen)
                            if (n > 0) {
                                System.arraycopy(floatBuf, 0, speechBuf, speechLen, n)
                                speechLen += n
                                streamClient?.sendPcm16(floatBuf, n)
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
                                streamClient?.sendPcm16(floatBuf, n)
                            }
                        }
                    }

                    // Rolling Background Groq Whisper Micro-Chunks (Architecture 1 Pipelining!)
                    // Fires 9-12s compact Ogg/Opus (~55 KB) or FLAC slices WHILE user keeps speaking
                    if (inSpeech && curEngine != AsrEngineType.ODIA && !hasSelectionAtStart && CloudAsrClient.isNetworkAvailable(this@MedUktiImeService)) {
                        val unuploaded = speechLen - whisperChunkStartIdx
                        val shouldSliceWhisper = (unuploaded >= whisperSoftSliceSamples && silenceFrames >= 3) ||
                            (unuploaded >= whisperHardSliceSamples)
                        if (shouldSliceWhisper) {
                            val sliceStart = (whisperChunkStartIdx - whisperOverlapSamples).coerceAtLeast(0)
                            val slice = speechBuf.copyOfRange(sliceStart, speechLen)
                            whisperChunkStartIdx = speechLen
                            CloudAsrClient.submitWhisperMicroChunk(this@MedUktiImeService, slice, curEngine)
                                ?.let { currentWhisperFutures.add(it) }
                        }
                    }

                    // Calm 1.55s thinking-pause hangover; after 18s, split cleanly on first ~320 ms breath pause
                    val hangoverFrames = if (speechLen >= softSplitSamples) 10 else 48
                    val segDone = inSpeech && (silenceFrames >= hangoverFrames || speechLen >= maxSegSamples)
                    if (segDone) {
                        dispatchUtterance(curEngine)
                    }
                }

                if (inSpeech) {
                    val flushEngine = pendingModeSwitchFrom.getAndSet(null) ?: activeResolvedEngine.get()
                    dispatchUtterance(flushEngine)
                }
            } catch (e: Exception) {
                mainHandler.post {
                    Toast.makeText(this@MedUktiImeService, e.message ?: "Mic error", Toast.LENGTH_SHORT).show()
                }
            } finally {
                val closingStream = streamClient
                streamClient = null
                // Let vadConsumerJob close activeStreamClient once all queued utterances finish draining;
                // only close immediately if no consumer is active to avoid starving the final utterance's Finalize.
                if (closingStream != null && vadConsumerJob?.isActive != true) {
                    if (activeStreamClient === closingStream) activeStreamClient = null
                    closingStream.finishAndClose()
                }
                workChannel.close()
                try { recorder?.stop() } catch (_: Exception) {}
                try { recorder?.release() } catch (_: Exception) {}
                try { sileroVad?.release() } catch (_: Exception) {}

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
        isListening.set(false)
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
