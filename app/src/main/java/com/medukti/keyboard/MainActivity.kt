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
import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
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
    private lateinit var etPersonalDict: EditText
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updateStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val rootScroll = findViewById<View>(R.id.rootScroll)
        ViewCompat.setOnApplyWindowInsetsListener(rootScroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val verName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "11.2.1"
        } catch (_: Exception) {
            "11.2.1"
        }
        findViewById<TextView>(R.id.tvVersionSubtitle).text = "v$verName • Medical, Hinglish & Odia"

        tvSetupBadge = findViewById(R.id.tvSetupBadge)
        tvKeyHealthSummary = findViewById(R.id.tvKeyHealthSummary)
        btnEnableKb = findViewById(R.id.btnEnableKb)
        keysDrawerContent = findViewById(R.id.keysDrawerContent)
        tvKeysChevron = findViewById(R.id.tvKeysChevron)
        etGroqKey = findViewById(R.id.etGroqKey)
        etDeepgramKey = findViewById(R.id.etDeepgramKey)
        etElevenLabsKey = findViewById(R.id.etElevenLabsKey)
        tvKeyTestResult = findViewById(R.id.tvKeyTestResult)

        val switchAutoListen = findViewById<Switch>(R.id.switchAutoListen)
        etPersonalDict = findViewById(R.id.etPersonalDict)
        val etVoiceMacros = findViewById<EditText>(R.id.etVoiceMacros)
        val etTestSandbox = findViewById<EditText>(R.id.etTestSandbox)

        etGroqKey.setText(Prefs.getGroqKey(this))
        etDeepgramKey.setText(Prefs.getDeepgramKey(this))
        etElevenLabsKey.setText(Prefs.getElevenLabsKey(this))
        etPersonalDict.setText(Prefs.getPersonalDict(this))
        etVoiceMacros.setText(Prefs.getVoiceMacros(this))
        enableNestedScroll(etTestSandbox)
        enableNestedScroll(etPersonalDict)
        enableNestedScroll(etVoiceMacros)
        switchAutoListen.isChecked = Prefs.isAutoListen(this)
        switchAutoListen.setOnCheckedChangeListener { _, checked -> Prefs.setAutoListen(this, checked) }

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
            Prefs.setGroqKey(this, etGroqKey.text.toString())
            Prefs.setDeepgramKey(this, etDeepgramKey.text.toString())
            Prefs.setElevenLabsKey(this, etElevenLabsKey.text.toString())
            Prefs.setPersonalDict(this, etPersonalDict.text.toString())
            Prefs.setVoiceMacros(this, etVoiceMacros.text.toString())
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
                etPersonalDict.setText(Prefs.getPersonalDict(this))
                etVoiceMacros.setText(Prefs.getVoiceMacros(this))
                updateStatus()
                Toast.makeText(this, "Restored keys + Fixes + Macros!", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Clipboard doesn't have a valid MedUkti backup", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<View>(R.id.btnSaveStart).setOnClickListener {
            Prefs.setGroqKey(this, etGroqKey.text.toString())
            Prefs.setDeepgramKey(this, etDeepgramKey.text.toString())
            Prefs.setElevenLabsKey(this, etElevenLabsKey.text.toString())
            Prefs.setAutoListen(this, switchAutoListen.isChecked)
            Prefs.setPersonalDict(this, etPersonalDict.text.toString())
            Prefs.setVoiceMacros(this, etVoiceMacros.text.toString())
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

    @SuppressLint("ClickableViewAccessibility")
    private fun enableNestedScroll(et: EditText) {
        et.setOnTouchListener { v, event ->
            if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                v.parent?.requestDisallowInterceptTouchEvent(
                    event.action != MotionEvent.ACTION_UP && event.action != MotionEvent.ACTION_CANCEL
                )
            }
            false
        }
    }

    private fun setKeysDrawerExpanded(expanded: Boolean) {
        keysDrawerContent.visibility = if (expanded) View.VISIBLE else View.GONE
        tvKeysChevron.text = if (expanded) "▴" else "▾"
    }

    override fun onResume() {
        super.onResume()
        if (!etPersonalDict.hasFocus()) {
            val latestFixes = Prefs.getPersonalDict(this)
            if (etPersonalDict.text.toString() != latestFixes) {
                etPersonalDict.setText(latestFixes)
            }
        }
        updateStatus()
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
