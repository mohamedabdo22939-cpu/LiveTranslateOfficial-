package com.mohamed.livetranslate

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        const val ACTION_HISTORY_UPDATED = "com.mohamed.livetranslate.action.HISTORY_UPDATED"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val translateEngine by lazy { TranslationEngine() }
    private val tts by lazy { SubtitleTts(this) }

    private var updatingUi = false
    private var afterPermissions: (() -> Unit)? = null
    private var afterOverlayPermission: (() -> Unit)? = null

    private lateinit var spSource: Spinner
    private lateinit var spTarget: Spinner
    private lateinit var spAudio: Spinner

    private lateinit var tvStatus: TextView
    private lateinit var vStatusDot: View
    private lateinit var switchOverlay: Switch
    private lateinit var tvLiveOrig: TextView
    private lateinit var tvLiveTrans: TextView
    private lateinit var tvBtInfo: TextView
    private lateinit var layoutKeyBox: View
    private lateinit var etCloudKey: EditText
    private lateinit var btnStart: Button

    private val uiReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                OverlayService.ACTION_UI_SYNC -> {
                    updatingUi = true
                    val running = intent.getBooleanExtra(OverlayService.EXTRA_RUNNING, false)
                    val listening = intent.getBooleanExtra(OverlayService.EXTRA_LISTENING, false)
                    switchOverlay.isChecked = running
                    btnStart.text = if (running) getString(R.string.stop_overlay) else getString(R.string.start_overlay)
                    updatingUi = false

                    if (running) {
                        tvStatus.text = if (listening) getString(R.string.status_listening) else getString(R.string.status_running)
                        vStatusDot.setBackgroundResource(R.drawable.ic_dot_live)
                    } else {
                        tvStatus.text = getString(R.string.status_stopped)
                        vStatusDot.setBackgroundResource(R.drawable.ic_dot_idle)
                    }
                    val o = intent.getStringExtra(OverlayService.EXTRA_ORIGINAL).orEmpty()
                    val t = intent.getStringExtra(OverlayService.EXTRA_TRANSLATED).orEmpty()
                    if (o.isNotBlank()) tvLiveOrig.text = o
                    if (t.isNotBlank()) tvLiveTrans.text = t
                }
                OverlayService.ACTION_STATE_CHANGED -> {
                    val running = intent.getBooleanExtra(OverlayService.EXTRA_RUNNING, false)
                    refreshRunningState(running)
                }
                ACTION_HISTORY_UPDATED -> renderHistory()
            }
        }
    }

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshBtInfo()
        val cb = afterPermissions
        afterPermissions = null
        cb?.invoke()
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val onDone = afterProjectionCallback
            afterProjectionCallback = null
            if (onDone != null) {
                onDone(result.resultCode, data)
            }
        } else {
            Toast.makeText(this, "لم يتم منح إذن التقاط صوت الهاتف. يمكنك استخدام وضع الميكروفون مجانًا.", Toast.LENGTH_LONG).show()
        }
    }

    private var afterProjectionCallback: ((Int, Intent) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        spSource = findViewById(R.id.sp_source_lang)
        spTarget = findViewById(R.id.sp_target_lang)
        spAudio = findViewById(R.id.sp_audio_source)
        tvStatus = findViewById(R.id.tv_service_status)
        vStatusDot = findViewById(R.id.v_status_dot)
        switchOverlay = findViewById(R.id.switch_overlay)
        tvLiveOrig = findViewById(R.id.tv_live_original)
        tvLiveTrans = findViewById(R.id.tv_live_translation)
        tvBtInfo = findViewById(R.id.tv_bt_info)
        layoutKeyBox = findViewById(R.id.layout_key_box)
        etCloudKey = findViewById(R.id.et_cloud_key)
        btnStart = findViewById(R.id.btn_start)

        setupSpinners()
        setupSlidersAndChecks()
        setupButtons()

        etCloudKey.setText(Prefs.cloudKey(this))
        renderHistory()

        // Notification permission on Android 13+ so foreground-service status is visible
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 77)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter().apply {
            addAction(OverlayService.ACTION_UI_SYNC)
            addAction(OverlayService.ACTION_STATE_CHANGED)
            addAction(ACTION_HISTORY_UPDATED)
        }
        ContextCompat.registerReceiver(this, uiReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        refreshBtInfo()
        refreshRunningState(Prefs.isServiceWanted(this))

        val pending = afterOverlayPermission
        if (pending != null && Settings.canDrawOverlays(this)) {
            afterOverlayPermission = null
            mainHandler.postDelayed({ pending() }, 250)
        }
    }

    override fun onPause() {
        try {
            unregisterReceiver(uiReceiver)
        } catch (_: Throwable) {
        }
        super.onPause()
    }

    override fun onDestroy() {
        activityScope.cancel()
        translateEngine.close()
        tts.shutdown()
        super.onDestroy()
    }

    // ---------------- Setup ----------------

    private fun setupSpinners() {
        val labels = LanguageOptions.ALL.map { it.label }
        val srcAdapter = ArrayAdapter(this, R.layout.spinner_item, labels)
        srcAdapter.setDropDownViewResource(R.layout.spinner_dropdown_item)
        spSource.adapter = srcAdapter

        val tgtAdapter = ArrayAdapter(this, R.layout.spinner_item, labels)
        tgtAdapter.setDropDownViewResource(R.layout.spinner_dropdown_item)
        spTarget.adapter = tgtAdapter

        val modes = LanguageOptions.AUDIO_MODES
        val modeAdapter = ArrayAdapter(this, R.layout.spinner_item, modes.map { it.second })
        modeAdapter.setDropDownViewResource(R.layout.spinner_dropdown_item)
        spAudio.adapter = modeAdapter

        val srcIndex = LanguageOptions.ALL.indexOfFirst { it.code == Prefs.sourceLang(this) }.coerceAtLeast(0)
        val tgtIndex = LanguageOptions.ALL.indexOfFirst { it.code == Prefs.targetLang(this) }.coerceAtLeast(0)
        val modeIndex = modes.indexOfFirst { it.first == Prefs.audioMode(this) }.coerceAtLeast(0)

        spSource.setSelection(srcIndex)
        spTarget.setSelection(tgtIndex)
        spAudio.setSelection(modeIndex)

        updateAudioModeUi(modes[modeIndex].first)

        val saveLangListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingUi) return
                saveSettingsFromUi()
                sendSettingsBroadcast()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        spSource.onItemSelectedListener = saveLangListener
        spTarget.onItemSelectedListener = saveLangListener
        spAudio.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val m = modes.getOrNull(position)?.first ?: LanguageOptions.MODE_MIC
                updateAudioModeUi(m)
                if (updatingUi) return
                saveSettingsFromUi()
                sendSettingsBroadcast()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        findViewById<View>(R.id.btn_swap).setOnClickListener {
            val newSrcCode = Prefs.targetLang(this)
            val newTgtCode = Prefs.sourceLang(this)
            val sIdx = LanguageOptions.ALL.indexOfFirst { it.code == newSrcCode }.coerceAtLeast(0)
            val tIdx = LanguageOptions.ALL.indexOfFirst { it.code == newTgtCode }.coerceAtLeast(0)
            updatingUi = true
            spSource.setSelection(sIdx)
            spTarget.setSelection(tIdx)
            updatingUi = false
            saveSettingsFromUi()
            sendSettingsBroadcast()
        }
    }

    private fun updateAudioModeUi(mode: String) {
        layoutKeyBox.visibility = if (mode == LanguageOptions.MODE_DEVICE) View.VISIBLE else View.GONE
        refreshBtInfo()
    }

    private fun setupSlidersAndChecks() {
        val seekFont = findViewById<SeekBar>(R.id.seek_font_size)
        val seekOpacity = findViewById<SeekBar>(R.id.seek_opacity)
        val tvFontLabel = findViewById<TextView>(R.id.tv_font_size_label)
        val tvOpacityLabel = findViewById<TextView>(R.id.tv_opacity_label)

        val fontSp = Prefs.fontSize(this)
        seekFont.progress = (fontSp - 14f).toInt().coerceIn(0, 30)
        val alpha = Prefs.bgAlphaPercent(this)
        seekOpacity.progress = (alpha - 10).coerceIn(0, 90)

        tvFontLabel.text = "حجم خط الترجمة على الشاشة: ${fontSp.toInt()}"
        tvOpacityLabel.text = "خلفية الترجمة المعتمة: $alpha%"

        findViewById<CheckBox>(R.id.chk_auto_translate).isChecked = Prefs.autoTranslate(this)
        findViewById<CheckBox>(R.id.chk_speak_tts).isChecked = Prefs.speakTts(this)

        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    saveSettingsFromUi()
                    sendSettingsBroadcast()
                    tvFontLabel.text = "حجم خط الترجمة على الشاشة: ${(seekFont.progress + 14)}"
                    tvOpacityLabel.text = "خلفية الترجمة المعتمة: ${seekOpacity.progress + 10}%"
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
        seekFont.setOnSeekBarChangeListener(listener)
        seekOpacity.setOnSeekBarChangeListener(listener)

        findViewById<CheckBox>(R.id.chk_auto_translate).setOnCheckedChangeListener { _, _ ->
            saveSettingsFromUi()
            sendSettingsBroadcast()
        }
        findViewById<CheckBox>(R.id.chk_speak_tts).setOnCheckedChangeListener { _, _ ->
            saveSettingsFromUi()
            sendSettingsBroadcast()
        }
    }

    private fun setupButtons() {
        btnStart.setOnClickListener {
            if (Prefs.isServiceWanted(this)) stopOverlayService() else startOverlayFlow()
        }

        switchOverlay.setOnCheckedChangeListener { _, isChecked ->
            if (updatingUi) return@setOnCheckedChangeListener
            if (isChecked) startOverlayFlow() else stopOverlayService()
        }

        findViewById<View>(R.id.btn_open_tiktok).setOnClickListener {
            startOverlayFlow(onLaunched = { openTargetApp(isTiktok = true) })
        }
        findViewById<View>(R.id.btn_open_youtube).setOnClickListener {
            startOverlayFlow(onLaunched = { openTargetApp(isTiktok = false) })
        }

        findViewById<View>(R.id.btn_speak).setOnClickListener {
            val txt = tvLiveTrans.text?.toString().orEmpty()
            if (txt.isNotBlank()) tts.speak(txt, Prefs.targetLang(this))
        }

        findViewById<View>(R.id.btn_clear).setOnClickListener {
            HistoryStore.clear(this)
            renderHistory()
        }

        findViewById<View>(R.id.btn_bt_settings).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            } catch (_: Throwable) {
                openAppSettings()
            }
        }

        findViewById<View>(R.id.btn_perm_mic).setOnClickListener {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            afterPermissions = { refreshBtInfo(); openAppSettingsIfNeeded(perms) }
            permissionsLauncher.launch(perms.toTypedArray())
        }

        findViewById<View>(R.id.btn_perm_overlay).setOnClickListener {
            afterOverlayPermission = null
            requestOverlayPermission { }
        }

        findViewById<View>(R.id.btn_perm_bt).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            } catch (_: Throwable) {
            }
        }

        findViewById<View>(R.id.btn_translate_manual).setOnClickListener {
            val et = findViewById<EditText>(R.id.et_manual)
            val txt = et.text?.toString()?.trim().orEmpty()
            if (txt.isEmpty()) {
                Toast.makeText(this, "اكتب نصًا أولًا", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            hideKeyboard(et)
            tvLiveOrig.text = txt
            tvLiveTrans.text = "جاري الترجمة…"
            val src = Prefs.sourceLang(this)
            val dst = Prefs.targetLang(this)
            activityScope.launch {
                val out = translateEngine.translate(txt, src, dst)
                if (!out.isNullOrBlank()) {
                    tvLiveTrans.text = out
                    HistoryStore.add(this@MainActivity, HistoryEntry(txt, out, src, dst, System.currentTimeMillis()))
                    renderHistory()
                } else {
                    tvLiveTrans.text = "تعذّرت الترجمة — تحقق من اتصال الإنترنت وحاول مجددًا"
                }
            }
        }
    }

    // ---------------- Permissions & service launching ----------------

    private fun refreshBtInfo() {
        val bt = BluetoothScoHelper(this)
        val names = bt.connectedBluetoothNames()
        tvBtInfo.text = if (names.isNotEmpty()) {
            "🎧 أجهزة البلوتوث المتصلة/المقترنة: " + names.joinToString("، ")
        } else {
            "لم يتم ربط سماعة بلوتوث حاليًا. للاستماع بميكروفون سماعة البلوتوث اختر «ميكروفون سماعة البلوتوث» من القائمة بالأعلى بعد توصيل السماعة."
        }
    }

    private fun saveSettingsFromUi() {
        val sCode = LanguageOptions.ALL.getOrNull(spSource.selectedItemPosition)?.code ?: "en"
        val tCode = LanguageOptions.ALL.getOrNull(spTarget.selectedItemPosition)?.code ?: "ar"
        val mCode = LanguageOptions.AUDIO_MODES.getOrNull(spAudio.selectedItemPosition)?.first ?: LanguageOptions.MODE_MIC

        val fontSp = findViewById<SeekBar>(R.id.seek_font_size).progress + 14
        val alpha = findViewById<SeekBar>(R.id.seek_opacity).progress + 10

        Prefs.prefs(this).edit()
            .putString("source_lang", sCode)
            .putString("target_lang", tCode)
            .putString("audio_mode", mCode)
            .putFloat("font_size", fontSp.toFloat())
            .putInt("bg_alpha_percent", alpha)
            .putBoolean("auto_translate", findViewById<CheckBox>(R.id.chk_auto_translate).isChecked)
            .putBoolean("speak_tts", findViewById<CheckBox>(R.id.chk_speak_tts).isChecked)
            .putString("cloud_speech_key", etCloudKey.text?.toString()?.trim() ?: "")
            .apply()
    }

    private fun sendSettingsBroadcast() {
        sendBroadcast(Intent(OverlayService.ACTION_SETTINGS_CHANGED).apply { setPackage(packageName) })
    }

    private fun startOverlayFlow(onLaunched: (() -> Unit)? = null) {
        saveSettingsFromUi()

        if (!Settings.canDrawOverlays(this)) {
            requestOverlayPermission {
                startOverlayFlow(onLaunched)
            }
            return
        }

        val mode = Prefs.audioMode(this)
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (mode == LanguageOptions.MODE_BLUETOOTH && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }

        ensurePermissions(needed) {
            if (mode == LanguageOptions.MODE_DEVICE) {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                afterProjectionCallback = { code, data ->
                    launchOverlayService(true, code, data, onLaunched)
                }
                try {
                    projectionLauncher.launch(mpm.createScreenCaptureIntent())
                } catch (e: Exception) {
                    Toast.makeText(this, "تعذّر طلب إذن التقاط الشاشة — سيتم استخدام الميكروفون.", Toast.LENGTH_LONG).show()
                    Prefs.prefs(this).edit().putString("audio_mode", LanguageOptions.MODE_MIC).apply()
                    launchingMic(onLaunched)
                }
            } else {
                launchOverlayService(true, null, null, onLaunched)
            }
        }
    }

    private fun launchingMic(onLaunched: (() -> Unit)?) {
        launchOverlayService(true, null, null, onLaunched)
    }

    private fun launchOverlayService(
        listening: Boolean,
        projCode: Int?,
        projData: Intent?,
        onLaunched: (() -> Unit)?
    ) {
        val intent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_START
            if (projCode != null && projData != null) {
                putExtra(OverlayService.EXTRA_PROJECTION_CODE, projCode)
                putExtra(OverlayService.EXTRA_PROJECTION_DATA, projData)
            }
        }
        try {
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, "تم تشغيل الزر العائم والترجمة 🎙️", Toast.LENGTH_SHORT).show()
            refreshRunningState(true)
            onLaunched?.let { cb -> mainHandler.postDelayed(cb, 950) }
        } catch (e: Exception) {
            Toast.makeText(this, "تعذّر تشغيل الخدمة: ${e.message ?: ""}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopOverlayService() {
        try {
            startService(Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_STOP
            })
        } catch (_: Throwable) {
        }
        stopService(Intent(this, OverlayService::class.java))
        refreshRunningState(false)
        Toast.makeText(this, "تم إيقاف الترجمة والزر العائم", Toast.LENGTH_SHORT).show()
    }

    private fun refreshRunningState(running: Boolean) {
        updatingUi = true
        switchOverlay.isChecked = running
        btnStart.text = if (running) getString(R.string.stop_overlay) else getString(R.string.start_overlay)
        updatingUi = false
        if (running) {
            vStatusDot.setBackgroundResource(R.drawable.ic_dot_live)
            tvStatus.text = getString(R.string.status_running)
        } else {
            vStatusDot.setBackgroundResource(R.drawable.ic_dot_idle)
            tvStatus.text = getString(R.string.status_stopped)
        }
    }

    private fun ensurePermissions(perms: List<String>, onGranted: () -> Unit) {
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            onGranted()
        } else {
            afterPermissions = {
                val stillMissing = missing.filter {
                    ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
                }
                if (stillMissing.isEmpty()) {
                    onGranted()
                } else {
                    Toast.makeText(this, "الصلاحية مطلوبة لعمل الترجمة بالميكروفون. اسمح بها من إعدادات التطبيق.", Toast.LENGTH_LONG).show()
                }
            }
            permissionsLauncher.launch(missing.toTypedArray())
        }
    }

    private fun openAppSettingsIfNeeded(perms: List<String>) {
        val missing = perms.any {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing) openAppSettings()
    }

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Throwable) {
        }
    }

    private fun requestOverlayPermission(onGranted: () -> Unit) {
        if (Settings.canDrawOverlays(this)) {
            onGranted()
            return
        }
        afterOverlayPermission = onGranted
        Toast.makeText(this, "ابحث عن LiveTranslate وفعّل «السماح بالظهور فوق التطبيقات الأخرى» ثم ارجع", Toast.LENGTH_LONG).show()
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (_: Throwable) {
            }
        }
    }

    // ---------------- Open TikTok / YouTube ----------------

    private fun openTargetApp(isTiktok: Boolean) {
        val packages = if (isTiktok) {
            listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.zhiliaoapp.musically.go")
        } else {
            listOf("com.google.android.youtube")
        }
        val url = if (isTiktok) "https://www.tiktok.com" else "https://www.youtube.com"

        for (pkg in packages) {
            try {
                val launch = packageManager.getLaunchIntentForPackage(pkg)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launch)
                    return
                }
            } catch (_: Throwable) {
            }
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Throwable) {
            Toast.makeText(this, "التطبيق غير مثبّت — يمكنك فتحه من المتصفح.", Toast.LENGTH_LONG).show()
        }
    }

    private fun hideKeyboard(view: View) {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    // ---------------- History ----------------

    private fun renderHistory() {
        val container = findViewById<LinearLayout>(R.id.layout_history)
        container.removeAllViews()
        val items = HistoryStore.getAll(this).take(40)
        if (items.isEmpty()) {
            val empty = TextView(this).apply {
                text = "سيظهر هنا كل نص يتم ترجمته تلقائيًا مع الوقت. (اضغط على أي عنصر لنطقه بصوت مسموع)"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.white_dim))
                textSize = 12f
                setPadding(4, 8, 4, 8)
            }
            container.addView(empty)
            return
        }
        val sdf = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        items.forEach { item ->
            val row = layoutInflater.inflate(R.layout.item_history, container, false)
            row.findViewById<TextView>(R.id.tv_item_meta).text =
                "${LanguageOptions.shortLabel(item.source)} ← ${LanguageOptions.shortLabel(item.target)}   •   ${sdf.format(Date(item.time))}"
            row.findViewById<TextView>(R.id.tv_item_original).text = item.original
            val tvTrans = row.findViewById<TextView>(R.id.tv_item_translated)
            tvTrans.text = item.translated
            row.setOnClickListener {
                if (item.translated.isNotBlank()) tts.speak(item.translated, item.target)
            }
            container.addView(row)
        }
    }
}
