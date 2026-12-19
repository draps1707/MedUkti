package com.medukti.keyboard

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var tvSetupBadge: TextView
    private lateinit var tvKeyHealthSummary: TextView
    private lateinit var btnEnableKb: View
    private lateinit var keysDrawerContent: View
    private lateinit var tvKeysChevron: TextView
    private lateinit var etGroqKey: EditText
    private lateinit var etDeepgramKey: EditText
    private lateinit var etElevenLabsKey: EditText
    private lateinit var tvKeyTestResult: TextView
    private lateinit var switchAutoListen: Switch
    private lateinit var tvPersonalFixesHeader: TextView
    private lateinit var tvPersonalDictPreview: TextView
    private lateinit var tvMacrosHeader: TextView
    private lateinit var tvVoiceMacrosPreview: TextView
    private lateinit var etQuickWrong: EditText
    private lateinit var etQuickRight: EditText
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updateStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val rootContainer = findViewById<View>(R.id.rootContainer)
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val verName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "11.4.2"
        } catch (_: Exception) {
            "11.4.2"
        }
        findViewById<TextView>(R.id.tvVersionSubtitle).text = "v$verName • Medical, Hindi & Odia"

        tvSetupBadge = findViewById(R.id.tvSetupBadge)
        tvKeyHealthSummary = findViewById(R.id.tvKeyHealthSummary)
        btnEnableKb = findViewById(R.id.btnEnableKb)
        keysDrawerContent = findViewById(R.id.keysDrawerContent)
        tvKeysChevron = findViewById(R.id.tvKeysChevron)
        etGroqKey = findViewById(R.id.etGroqKey)
        etDeepgramKey = findViewById(R.id.etDeepgramKey)
        etElevenLabsKey = findViewById(R.id.etElevenLabsKey)
        tvKeyTestResult = findViewById(R.id.tvKeyTestResult)
        switchAutoListen = findViewById(R.id.switchAutoListen)
        tvPersonalFixesHeader = findViewById(R.id.tvPersonalFixesHeader)
        tvPersonalDictPreview = findViewById(R.id.tvPersonalDictPreview)
        tvMacrosHeader = findViewById(R.id.tvMacrosHeader)
        tvVoiceMacrosPreview = findViewById(R.id.tvVoiceMacrosPreview)
        etQuickWrong = findViewById(R.id.etQuickWrong)
        etQuickRight = findViewById(R.id.etQuickRight)
        val etTestSandbox = findViewById<EditText>(R.id.etTestSandbox)

        etGroqKey.setText(Prefs.getGroqKey(this))
        etDeepgramKey.setText(Prefs.getDeepgramKey(this))
        etElevenLabsKey.setText(Prefs.getElevenLabsKey(this))
        switchAutoListen.isChecked = Prefs.isAutoListen(this)
        switchAutoListen.setOnCheckedChangeListener { _, checked -> Prefs.setAutoListen(this, checked) }
        refreshFixesAndMacrosPreviews()

        val addQuickFixAction = {
            val w = etQuickWrong.text.toString().trim()
            val r = etQuickRight.text.toString().trim()
            if (w.isEmpty() || r.isEmpty()) {
                Toast.makeText(this, "Enter both Wrong and Right words", Toast.LENGTH_SHORT).show()
            } else {
                Prefs.appendPersonalFix(this, w, r)
                etQuickWrong.setText("")
                etQuickRight.setText("")
                etQuickWrong.clearFocus()
                etQuickRight.clearFocus()
                refreshFixesAndMacrosPreviews()
                Toast.makeText(this, "Saved: $w → $r", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<View>(R.id.btnQuickAddFix).setOnClickListener { addQuickFixAction() }
        etQuickRight.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                addQuickFixAction()
                true
            } else false
        }

        val openPersonalFixesEditor = View.OnClickListener {
            openFullTextEditorDialog(
                title = "Personal Fixes (wrong = right)",
                hint = "pink colour = painkiller\nparotiditis = parotitis",
                initialText = Prefs.getPersonalDict(this)
            ) { updated ->
                Prefs.setPersonalDict(this, updated)
                refreshFixesAndMacrosPreviews()
                Toast.makeText(this, "Personal Fixes saved!", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<View>(R.id.btnEditPersonalFixes).setOnClickListener(openPersonalFixesEditor)
        tvPersonalDictPreview.setOnClickListener(openPersonalFixesEditor)

        val openMacrosEditor = View.OnClickListener {
            openFullTextEditorDialog(
                title = "Clinical Macros (trigger = expansion)",
                hint = "ward round = Subjective:\\nVitals: ...",
                initialText = Prefs.getVoiceMacros(this)
            ) { updated ->
                Prefs.setVoiceMacros(this, updated)
                refreshFixesAndMacrosPreviews()
                Toast.makeText(this, "Clinical Macros saved!", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<View>(R.id.btnEditVoiceMacros).setOnClickListener(openMacrosEditor)
        tvVoiceMacrosPreview.setOnClickListener(openMacrosEditor)

        // Auto-expand API Keys drawer ONLY if no key is saved yet; otherwise keep home screen clean!
        val hasAnyKey = Prefs.getGroqKey(this).isNotBlank() ||
            Prefs.getDeepgramKey(this).isNotBlank() ||
            Prefs.getElevenLabsKey(this).isNotBlank()
        setKeysDrawerExpanded(!hasAnyKey)

        findViewById<View>(R.id.btnToggleKeysDrawer).setOnClickListener {
            setKeysDrawerExpanded(keysDrawerContent.visibility != View.VISIBLE)
        }

        btnEnableKb.setOnClickListener {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }
        findViewById<View>(R.id.btnPickKb).setOnClickListener {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
        }
        findViewById<View>(R.id.btnClearSandbox).setOnClickListener {
            etTestSandbox.setText("")
        }

        findViewById<View>(R.id.btnGetGroqKey).setOnClickListener { openUrl("https://console.groq.com/keys") }
        findViewById<View>(R.id.btnGetDeepgramKey).setOnClickListener { openUrl("https://console.deepgram.com/signup") }
        findViewById<View>(R.id.btnGetElevenLabsKey).setOnClickListener { openUrl("https://elevenlabs.io/app/settings/api-keys") }
        findViewById<View>(R.id.btnPasteGroqKey).setOnClickListener { pasteKeyGuarded(etGroqKey, "Groq") }
        findViewById<View>(R.id.btnPasteDeepgramKey).setOnClickListener { pasteKeyGuarded(etDeepgramKey, "Deepgram") }
        findViewById<View>(R.id.btnPasteElevenLabsKey).setOnClickListener { pasteKeyGuarded(etElevenLabsKey, "ElevenLabs") }

        findViewById<View>(R.id.btnTestKeys).setOnClickListener {
            val gKey = etGroqKey.text.toString().trim()
            val dKey = etDeepgramKey.text.toString().trim()
            val elKey = etElevenLabsKey.text.toString().trim()
            Prefs.setGroqKey(this, gKey)
            Prefs.setDeepgramKey(this, dKey)
            Prefs.setElevenLabsKey(this, elKey)
            tvKeyTestResult.text = "Testing…"
            uiScope.launch {
                val resStr = withContext(Dispatchers.IO) {
                    "${CloudAsrClient.testGroqKey(gKey)}  |  ${CloudAsrClient.testDeepgramKey(dKey)}  |  ${CloudAsrClient.testElevenLabsKey(elKey)}"
                }
                tvKeyTestResult.text = resStr
                updateStatus()
            }
        }

        findViewById<View>(R.id.btnBackupAll).setOnClickListener {
            persistKeysAndToggles()
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("MedUkti Backup", Prefs.exportAllBundle(this)))
            Toast.makeText(this, "Keys + Fixes + Macros copied to clipboard!", Toast.LENGTH_SHORT).show()
        }

        findViewById<View>(R.id.btnRestoreAll).setOnClickListener {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            if (Prefs.importAllBundle(this, clipText)) {
                etGroqKey.setText(Prefs.getGroqKey(this))
                etDeepgramKey.setText(Prefs.getDeepgramKey(this))
                etElevenLabsKey.setText(Prefs.getElevenLabsKey(this))
                refreshFixesAndMacrosPreviews()
                updateStatus()
                Toast.makeText(this, "Restored keys + Fixes + Macros!", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Clipboard doesn't have a valid MedUkti backup", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<View>(R.id.btnSaveStart).setOnClickListener {
            val pendingW = etQuickWrong.text.toString().trim()
            val pendingR = etQuickRight.text.toString().trim()
            if (pendingW.isNotEmpty() && pendingR.isNotEmpty()) {
                Prefs.appendPersonalFix(this, pendingW, pendingR)
                etQuickWrong.setText("")
                etQuickRight.setText("")
                refreshFixesAndMacrosPreviews()
            }
            persistKeysAndToggles()
            requestNeededPermissions()
            updateStatus()
            if (Prefs.getGroqKey(this).isNotBlank() || Prefs.getDeepgramKey(this).isNotBlank()) {
                setKeysDrawerExpanded(false)
            }
            Toast.makeText(this, "Saved!", Toast.LENGTH_SHORT).show()
        }

        requestNeededPermissions()
        updateStatus()
    }

    private fun persistKeysAndToggles() {
        Prefs.setGroqKey(this, etGroqKey.text.toString())
        Prefs.setDeepgramKey(this, etDeepgramKey.text.toString())
        Prefs.setElevenLabsKey(this, etElevenLabsKey.text.toString())
        Prefs.setAutoListen(this, switchAutoListen.isChecked)
    }

    private fun refreshFixesAndMacrosPreviews() {
        val fixLines = Prefs.getPersonalDict(this).lines().map { it.trim() }.filter { it.isNotEmpty() }
        tvPersonalFixesHeader.text = if (fixLines.isEmpty()) "PERSONAL FIXES" else "PERSONAL FIXES (${fixLines.size})"
        tvPersonalDictPreview.text = if (fixLines.isEmpty()) {
            "No personal fixes yet — add one above."
        } else {
            // Show newest rules at top for quick verification
            fixLines.asReversed().take(4).joinToString("\n")
        }

        val macroLines = Prefs.getVoiceMacros(this).lines().map { it.trim() }.filter { it.isNotEmpty() }
        tvMacrosHeader.text = if (macroLines.isEmpty()) {
            "CLINICAL MACROS (say \"insert trigger\")"
        } else {
            "CLINICAL MACROS (${macroLines.size})"
        }
        tvVoiceMacrosPreview.text = if (macroLines.isEmpty()) {
            "Tap Edit All to add clinical macros."
        } else {
            macroLines.take(4).joinToString("\n")
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun openFullTextEditorDialog(
        title: String,
        hint: String,
        initialText: String,
        onSave: (String) -> Unit
    ) {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0E14"))
            setPadding(dp(16), dp(14), dp(16), dp(12))
        }
        val tvTitle = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(0, 0, 0, dp(10))
        }
        val editor = EditText(this).apply {
            setText(initialText)
            setSelection(initialText.length)
            this.hint = hint
            setHintTextColor(Color.parseColor("#6E7681"))
            setTextColor(Color.WHITE)
            textSize = 13.5f
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            isVerticalScrollBarEnabled = true
            setBackgroundResource(R.drawable.bg_input_dark)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.42f).toInt().coerceAtLeast(dp(240))
            )
        }
        wrapper.addView(tvTitle)
        wrapper.addView(editor)

        val dialog = AlertDialog.Builder(this)
            .setView(wrapper)
            .setPositiveButton("Save") { _, _ ->
                onSave(editor.text.toString())
            }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
    }

    private fun setKeysDrawerExpanded(expanded: Boolean) {
        keysDrawerContent.visibility = if (expanded) View.VISIBLE else View.GONE
        tvKeysChevron.text = if (expanded) "▴" else "▾"
    }

    override fun onResume() {
        super.onResume()
        refreshFixesAndMacrosPreviews()
        updateStatus()
    }

    override fun onPause() {
        super.onPause()
        persistKeysAndToggles()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(this, "Open in browser: $url", Toast.LENGTH_LONG).show()
        }
    }

    private fun pasteKeyGuarded(target: EditText, label: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            return
        }
        val current = target.text.toString().trim()
        if (current.isNotEmpty() && current != text) {
            AlertDialog.Builder(this)
                .setTitle("Replace $label Key?")
                .setMessage("You already have a $label key saved. Overwrite it with clipboard text?")
                .setPositiveButton("Replace") { _, _ ->
                    target.setText(text)
                    Toast.makeText(this, "$label key replaced (tap Save)", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Keep Existing", null)
                .show()
        } else {
            target.setText(text)
            Toast.makeText(this, "$label key pasted", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestNeededPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun isImeEnabled(): Boolean {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        return imm.enabledInputMethodList.any { it.packageName == packageName }
    }

    private fun updateStatus() {
        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        uiScope.launch {
            val imeOk = withContext(Dispatchers.IO) { isImeEnabled() }
            val gOk = Prefs.getGroqKey(this@MainActivity).isNotBlank()
            val dOk = Prefs.getDeepgramKey(this@MainActivity).isNotBlank()
            val eOk = Prefs.getElevenLabsKey(this@MainActivity).isNotBlank()
            tvKeyHealthSummary.text = "Groq ${if (gOk) "✓" else "—"}  •  Deepgram ${if (dOk) "✓" else "—"}  •  11Labs ${if (eOk) "✓" else "—"}"
            btnEnableKb.visibility = if (imeOk) View.GONE else View.VISIBLE
            val keyOk = gOk || dOk || eOk

            when {
                imeOk && micOk && keyOk -> {
                    tvSetupBadge.text = "✓ Ready"
                    tvSetupBadge.setBackgroundResource(R.drawable.bg_badge_ready)
                    tvSetupBadge.setTextColor(Color.parseColor("#6DD58C"))
                }
                !imeOk -> {
                    tvSetupBadge.text = "Enable KB"
                    tvSetupBadge.setBackgroundResource(R.drawable.bg_btn_compact)
                    tvSetupBadge.setTextColor(Color.WHITE)
                }
                !micOk -> {
                    tvSetupBadge.text = "Grant Mic"
                    tvSetupBadge.setBackgroundResource(R.drawable.bg_btn_compact)
                    tvSetupBadge.setTextColor(Color.WHITE)
                }
                else -> {
                    tvSetupBadge.text = "Add API Key"
                    tvSetupBadge.setBackgroundResource(R.drawable.bg_btn_compact)
                    tvSetupBadge.setTextColor(Color.WHITE)
                }
            }
        }
    }
}
