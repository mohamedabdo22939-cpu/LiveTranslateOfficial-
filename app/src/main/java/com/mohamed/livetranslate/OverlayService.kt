package com.mohamed.livetranslate

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class OverlayService : Service(), SpeechTranscriber.Listener {

    companion object {
        const val ACTION_START = "com.mohamed.livetranslate.action.START"
        const val ACTION_STOP = "com.mohamed.livetranslate.action.STOP"
        const val ACTION_TOGGLE = "com.mohamed.livetranslate.action.TOGGLE"
        const val ACTION_SETTINGS_CHANGED = "com.mohamed.livetranslate.action.SETTINGS_CHANGED"
        const val ACTION_UI_SYNC = "com.mohamed.livetranslate.action.UI_SYNC"
        const val ACTION_STATE_CHANGED = "com.mohamed.livetranslate.action.STATE_CHANGED"

        const val EXTRA_PROJECTION_CODE = "extra_projection_code"
        const val EXTRA_PROJECTION_DATA = "extra_projection_data"
        const val EXTRA_ORIGINAL = "extra_original"
        const val EXTRA_TRANSLATED = "extra_translated"
        const val EXTRA_STATUS = "extra_status"
        const val EXTRA_LISTENING = "extra_listening"
        const val EXTRA_RUNNING = "extra_running"

        private const val CHANNEL_ID = "livetranslate_fg_channel"
        private const val NOTIFICATION_ID = 1001
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var windowManager: WindowManager
    private var bubbleView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var subtitleView: View? = null
    private var subtitleParams: WindowManager.LayoutParams? = null

    private val engine = TranslationEngine()
    private val tts by lazy { SubtitleTts(this) }
    private val btSco by lazy { BluetoothScoHelper(this) }
    private var speechTranscriber: SpeechTranscriber? = null
    private var internalTranscriber: InternalAudioTranscriber? = null

    private var mediaProjection: MediaProjection? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var listening = false
    private var serviceRunning = false
    private var lastStatusText = "جاهز"
    private var lastTranslatedText = ""

    private val committed = ArrayDeque<Pair<String, String>>()
    private var partialOriginal = ""
    private var partialTranslated = ""
    private var partialJob: Job? = null

    private val settingsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            applyDisplaySettings()
            if (listening) {
                val mode = Prefs.audioMode(this@OverlayService)
                if (mode == LanguageOptions.MODE_MIC || mode == LanguageOptions.MODE_BLUETOOTH) {
                    // Restart speech recognizer if source language or mode changed
                    val currentLocale = speechLocaleActive
                    val newLocale = LanguageOptions.localeFor(Prefs.sourceLang(this@OverlayService))
                    if (currentLocale != newLocale) {
                        restartSpeechWithNewLanguage()
                    }
                }
            }
            renderSubtitles()
            broadcastToActivity()
        }
    }

    private var speechLocaleActive = "en-US"

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        ContextCompat.registerReceiver(
            this,
            settingsReceiver,
            IntentFilter(ACTION_SETTINGS_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE -> {
                if (!Settings.canDrawOverlays(this)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!serviceRunning) {
                    startServiceAndOverlay(startListeningImmediately = true, intent)
                } else {
                    if (listening) stopListening() else startListeningFlow(intent)
                }
            }
            else -> { // ACTION_START or restart
                if (!Settings.canDrawOverlays(this)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startServiceAndOverlay(startListeningImmediately = true, intent)
            }
        }
        return START_STICKY
    }

    private fun startServiceAndOverlay(startListeningImmediately: Boolean, intent: Intent?) {
        acquireMediaProjectionIfPresent(intent)
        val typeForNow = if (Prefs.audioMode(this) == LanguageOptions.MODE_DEVICE && mediaProjection != null) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else if (hasMicPermission()) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        startForegroundSafe(typeForNow)

        acquireWakeLock()
        if (!serviceRunning) {
            serviceRunning = true
            Prefs.setServiceWanted(this, true)
            showOverlays()
        }
        applyDisplaySettings()
        broadcastStateChanged()

        if (startListeningImmediately && !listening) {
            mainHandler.postDelayed({ startListeningFlow(null) }, 200)
        }
    }

    private fun acquireMediaProjectionIfPresent(intent: Intent?) {
        val code = intent?.getIntExtra(EXTRA_PROJECTION_CODE, -99999) ?: -99999
        val data: Intent? = intent?.let {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                it.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                it.getParcelableExtra(EXTRA_PROJECTION_DATA)
            }
        }
        if (code != -99999 && data != null) {
            // Keep for potential restart within service lifetime
            pendingProjectionCode = code
            pendingProjectionData = data
        }
    }

    private var pendingProjectionCode: Int = -99999
    private var pendingProjectionData: Intent? = null

    private fun startForegroundSafe(typeMask: Int) {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && typeMask != 0) {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, typeMask)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Throwable) {
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (_: Throwable) {
            }
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val contentPi = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val stopIntent = Intent(this, OverlayService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(this, 1, stopIntent, piFlags)

        val toggleIntent = Intent(this, OverlayService::class.java).apply { action = ACTION_TOGGLE }
        val togglePi = PendingIntent.getService(this, 2, toggleIntent, piFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("LiveTranslate — الترجمة الفورية")
            .setContentText(if (listening) "جاري الاستماع والترجمة الآن" else "الزر العائم يعمل فوق التطبيقات")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPi)
            .addAction(0, if (listening) "إيقاف الاستماع" else "بدء الاستماع", togglePi)
            .addAction(0, "إغلاق", stopPi)
            .build()
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Throwable) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "LiveTranslate الخدمة المستمرة",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "تُبقي الزر العائم والترجمة الفورية تعمل أثناء مشاهدة البث"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiveTranslate:live").apply {
                acquire(4 * 60 * 60 * 1000L)
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    // ---------------- Overlay views ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun showOverlays() {
        if (!Settings.canDrawOverlays(this)) return
        if (bubbleView != null) return

        val themed = ContextThemeWrapper(this, R.style.Theme_LiveSub)
        val inflater = LayoutInflater.from(themed)

        // Bubble
        val bView = inflater.inflate(R.layout.overlay_bubble, null)
        val size = dp(80)
        val screenW = resources.displayMetrics.widthPixels
        val prefsX = Prefs.bubbleX(this)
        val initX = if (prefsX >= 0) prefsX else (screenW - size - dp(16)).coerceAtLeast(0)
        val initY = Prefs.bubbleY(this)

        val bParams = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = initX.coerceIn(0, (screenW - dp(40)).coerceAtLeast(0))
            y = initY.coerceIn(0, (resources.displayMetrics.heightPixels - size).coerceAtLeast(0))
        }
        bubbleParams = bParams
        bubbleView = bView
        try {
            windowManager.addView(bView, bParams)
        } catch (_: Throwable) {
            bubbleView = null
            return
        }

        val bubbleButton = bView.findViewById<FrameLayout>(R.id.bubble_button)
        val closeBtn = bView.findViewById<ImageView>(R.id.bubble_close)
        attachBubbleTouch(bubbleButton)
        closeBtn.setOnClickListener {
            stopEverything()
            stopSelf()
        }

        // Subtitle box (non-touchable so taps pass through to TikTok/YouTube)
        val sView = inflater.inflate(R.layout.overlay_subtitle, null)
        val sWidth = (screenW - dp(28)).coerceAtLeast(dp(200))
        val sParams = WindowManager.LayoutParams(
            sWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(205) // sits above TikTok caption / YouTube controls
        }
        subtitleParams = sParams
        subtitleView = sView
        try {
            windowManager.addView(sView, sParams)
        } catch (_: Throwable) {
            subtitleView = null
        }

        updateBubbleVisuals()
        renderSubtitles()
    }

    private fun attachBubbleTouch(button: View) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var longPressed = false
        var lastTapTime = 0L

        val longPressRunnable = Runnable {
            longPressed = true
            try {
                val open = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                startActivity(open)
            } catch (_: Throwable) {
            }
        }

        button.setOnTouchListener { v, event ->
            val params = bubbleParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    longPressed = false
                    mainHandler.postDelayed(longPressRunnable, 600)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX)
                    val dy = (event.rawY - downRawY)
                    if (!moved && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                        moved = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (moved) {
                        val maxX = (resources.displayMetrics.widthPixels - dp(40)).coerceAtLeast(0)
                        val maxY = (resources.displayMetrics.heightPixels - dp(40)).coerceAtLeast(0)
                        params.x = (startX + dx.toInt()).coerceIn(0, maxX)
                        params.y = (startY + dy.toInt()).coerceIn(0, maxY)
                        try {
                            windowManager.updateViewLayout(bubbleView, params)
                        } catch (_: Throwable) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (event.actionMasked == MotionEvent.ACTION_UP && !moved && !longPressed) {
                        val now = System.currentTimeMillis()
                        if (now - lastTapTime < 320) {
                            speakLastTranslation()
                            lastTapTime = 0L
                        } else {
                            lastTapTime = now
                            toggleListening()
                        }
                        v.performClick()
                    }
                    if (moved) {
                        Prefs.saveBubblePos(this, params.x, params.y)
                    }
                    true
                }
                else -> true
            }
        }
    }

    private fun updateBubbleVisuals() {
        val bView = bubbleView ?: return
        val btn = bView.findViewById<FrameLayout>(R.id.bubble_button)
        val icon = bView.findViewById<ImageView>(R.id.iv_bubble_icon)
        btn.background = ContextCompat.getDrawable(
            this,
            if (listening) R.drawable.bg_bubble else R.drawable.bg_bubble_idle
        )
        icon.setImageResource(if (listening) R.drawable.ic_stop else R.drawable.ic_mic)
    }

    private fun applyDisplaySettings() {
        val sView = subtitleView ?: return
        val fontSp = Prefs.fontSize(this)
        val alphaPercent = Prefs.bgAlphaPercent(this)
        val alphaInt = (alphaPercent.coerceIn(20, 100) * 255 / 100)

        val tvOrig = sView.findViewById<TextView>(R.id.tv_sub_original)
        val tvTrans = sView.findViewById<TextView>(R.id.tv_sub_translated)
        tvTrans.textSize = fontSp
        tvOrig.textSize = (fontSp * 0.58f).coerceIn(12f, 24f)

        val bg = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(Color.argb(alphaInt, 11, 14, 26))
            setStroke(dp(1), Color.parseColor("#33FFFFFF"))
        }
        sView.background = bg
    }

    private fun renderSubtitles() {
        val sView = subtitleView ?: return
        val src = Prefs.sourceLang(this)
        val dst = Prefs.targetLang(this)

        val tvLang = sView.findViewById<TextView>(R.id.tv_sub_lang)
        val tvState = sView.findViewById<TextView>(R.id.tv_sub_state)
        val dot = sView.findViewById<View>(R.id.dot_subtitle)
        val tvOrig = sView.findViewById<TextView>(R.id.tv_sub_original)
        val tvTrans = sView.findViewById<TextView>(R.id.tv_sub_translated)

        tvLang.text = "${Prefs.sourceLang(this).uppercase()} → ${dst.uppercase()}"
        tvLang.textDirection = View.TEXT_DIRECTION_LTR
        tvState.text = lastStatusText

        if (listening) {
            dot.setBackgroundResource(R.drawable.ic_dot_live)
        } else {
            dot.setBackgroundResource(R.drawable.ic_dot_idle)
        }

        val origParts = committed.takeLast(2).map { it.first }.toMutableList()
        if (partialOriginal.isNotBlank()) origParts.add(partialOriginal)
        val origAll = origParts.joinToString(" ").trim()
        tvOrig.text = if (origAll.isBlank()) "…" else origAll.takeLast(260)

        val transParts = committed.takeLast(2).map { it.second }.toMutableList()
        if (partialTranslated.isNotBlank()) transParts.add(partialTranslated)
        val transAll = transParts.joinToString(" ").trim()
        tvTrans.text = when {
            transAll.isNotBlank() -> transAll.takeLast(500)
            listening -> "…جاري الاستماع، ستظهر الترجمة هنا"
            else -> "اضغط الزر العائم 🎙️ لبدء الترجمة"
        }
    }

    private fun updateLiveTextsOnSubtitle(status: String? = null) {
        if (status != null) lastStatusText = status
        renderSubtitles()
        broadcastToActivity()
    }

    private fun broadcastToActivity() {
        val sView = subtitleView
        val orig = sView?.findViewById<TextView>(R.id.tv_sub_original)?.text?.toString()
            ?: partialOriginal
        val trans = sView?.findViewById<TextView>(R.id.tv_sub_translated)?.text?.toString()
            ?: lastTranslatedText
        lastTranslatedText = trans
        val i = Intent(ACTION_UI_SYNC).apply {
            setPackage(packageName)
            putExtra(EXTRA_ORIGINAL, orig)
            putExtra(EXTRA_TRANSLATED, if (trans.startsWith("اضغط الزر") || trans.startsWith("…جاري")) "" else trans)
            putExtra(EXTRA_STATUS, lastStatusText)
            putExtra(EXTRA_LISTENING, listening)
            putExtra(EXTRA_RUNNING, serviceRunning)
        }
        sendBroadcast(i)
    }

    private fun broadcastStateChanged() {
        val i = Intent(ACTION_STATE_CHANGED).apply {
            setPackage(packageName)
            putExtra(EXTRA_RUNNING, serviceRunning)
            putExtra(EXTRA_LISTENING, listening)
        }
        sendBroadcast(i)
    }

    // ---------------- Listening flow ----------------

    fun startListeningFlow(intent: Intent?) {
        acquireMediaProjectionIfPresent(intent)
        showOverlays()
        partialOriginal = ""
        partialTranslated = ""

        if (!hasMicPermission() && Prefs.audioMode(this) != LanguageOptions.MODE_DEVICE) {
            updateLiveTextsOnSubtitle("اسمح بالميكروفون من التطبيق أولًا")
            openMainApp()
            return
        }

        val mode = Prefs.audioMode(this)
        when (mode) {
            LanguageOptions.MODE_DEVICE -> startDeviceAudioFlow()
            LanguageOptions.MODE_BLUETOOTH -> startMicrophoneFlow(useBluetooth = true)
            else -> startMicrophoneFlow(useBluetooth = false)
        }
    }

    private fun startMicrophoneFlow(useBluetooth: Boolean) {
        stopAudioSourcesOnly()
        if (!hasMicPermission()) {
            updateLiveTextsOnSubtitle("السماح بالميكروفون مطلوب")
            openMainApp()
            return
        }

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        startForegroundSafe(fgsType)

        if (useBluetooth) {
            btSco.startSco()
        }

        listening = true
        Prefs.setListeningWanted(this, true)
        updateBubbleVisuals()
        updateNotification()
        broadcastStateChanged()
        updateLiveTextsOnSubtitle(
            if (useBluetooth) "جاري توصيل ميكروفون البلوتوث…" else "جاري بدء الاستماع…"
        )

        val startAfterMs = if (useBluetooth) 650L else 60L
        mainHandler.postDelayed({
            if (listening) {
                startSpeechTranscriber()
            }
        }, startAfterMs)
    }

    private fun restartSpeechWithNewLanguage() {
        partialOriginal = ""
        partialTranslated = ""
        committed.clear()
        speechTranscriber?.stop()
        speechTranscriber = null
        startSpeechTranscriber()
    }

    private fun startSpeechTranscriber() {
        if (!listening) return
        speechTranscriber?.stop()
        val locale = LanguageOptions.localeFor(Prefs.sourceLang(this))
        speechLocaleActive = locale
        val st = SpeechTranscriber(this, this)
        speechTranscriber = st
        st.start(locale)
    }

    private fun startDeviceAudioFlow() {
        stopAudioSourcesOnly()
        val key = Prefs.cloudKey(this).trim()
        val projection = getOrCreateMediaProjection()

        // Graceful fallback: if API key not added yet, use phone mic for free so it works immediately
        if (key.isEmpty() || projection == null) {
            lastStatusText = if (key.isEmpty()) {
                "وضع الميكروفون (أضف مفتاح API للصوت الداخلي)"
            } else {
                "وضع الميكروفون (افتح التطبيق لإذن الصوت الداخلي)"
            }
            startMicrophoneFlow(useBluetooth = false)
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startMicrophoneFlow(useBluetooth = false)
            return
        }

        startForegroundSafe(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        listening = true
        Prefs.setListeningWanted(this, true)
        updateBubbleVisuals()
        updateNotification()
        broadcastStateChanged()

        val cit = InternalAudioTranscriber(object : InternalAudioTranscriber.Listener {
            override fun onTranscript(text: String) {
                if (listening) handleFinalText(text)
            }

            override fun onStatus(status: String) {
                mainHandler.post { if (listening) updateLiveTextsOnSubtitle(status) }
            }

            override fun onFatal(message: String) {
                mainHandler.post {
                    if (listening) {
                        internalTranscriber?.stop()
                        updateLiveTextsOnSubtitle(message)
                    }
                }
            }

            override fun onAudioLevel(rms: Double) {
                // Pulse bubble subtly on sound
                if (listening && bubbleView != null) {
                    val scale = (1f + (rms / 6000.0).toFloat()).coerceIn(1f, 1.22f)
                    bubbleView?.findViewById<FrameLayout>(R.id.bubble_button)?.scaleX = scale
                    bubbleView?.findViewById<FrameLayout>(R.id.bubble_button)?.scaleY = scale
                }
            }
        })
        internalTranscriber = cit
        cit.start(projection, key, LanguageOptions.localeFor(Prefs.sourceLang(this)))
        updateLiveTextsOnSubtitle("يستمع لصوت الفيديو الداخلي…")
    }

    private fun getOrCreateMediaProjection(): MediaProjection? {
        mediaProjection?.let { return it }
        val code = pendingProjectionCode
        val data = pendingProjectionData ?: return null
        if (code == -99999) return null
        return try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(code, data)
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post {
                        mediaProjection = null
                        if (Prefs.audioMode(this@OverlayService) == LanguageOptions.MODE_DEVICE && listening) {
                            stopListening()
                            updateLiveTextsOnSubtitle("توقف إذن التقاط الصوت")
                        }
                    }
                }
            }, mainHandler)
            mediaProjection = mp
            mp
        } catch (e: Throwable) {
            null
        }
    }

    fun toggleListening() {
        if (listening) stopListening() else startListeningFlow(null)
    }

    private fun stopListening() {
        listening = false
        Prefs.setListeningWanted(this, false)
        partialJob?.cancel()
        stopAudioSourcesOnly()
        tts.stop()
        updateBubbleVisuals()
        updateNotification()
        updateLiveTextsOnSubtitle("متوقف — اضغط الزر للاستماع")
        broadcastStateChanged()
    }

    private fun stopAudioSourcesOnly() {
        speechTranscriber?.stop()
        speechTranscriber = null
        internalTranscriber?.stop()
        internalTranscriber = null
        btSco.stopSco()
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun openMainApp() {
        try {
            val open = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(open)
        } catch (_: Throwable) {
        }
    }

    // ---------------- SpeechTranscriber.Listener ----------------

    override fun onPartial(text: String) {
        if (!listening) return
        partialOriginal = text
        lastStatusText = "يستمع…"
        renderSubtitles()
        broadcastToActivity()

        if (!Prefs.autoTranslate(this)) return
        val clean = text.trim()
        engine.cached(clean, Prefs.sourceLang(this), Prefs.targetLang(this))?.let {
            partialTranslated = it
            renderSubtitles()
            return
        }
        partialJob?.cancel()
        partialJob = serviceScope.launch {
            delay(550)
            val snapshot = clean
            val translated = engine.translate(snapshot, Prefs.sourceLang(this@OverlayService), Prefs.targetLang(this@OverlayService))
            if (partialOriginal == snapshot || partialOriginal.startsWith(snapshot.take(10))) {
                if (translated != null) {
                    partialTranslated = translated
                } else {
                    partialTranslated = snapshot
                }
                renderSubtitles()
                broadcastToActivity()
            }
        }
    }

    override fun onFinal(text: String) {
        handleFinalText(text)
        if (listening && speechTranscriber != null) {
            updateLiveTextsOnSubtitle("يستمع…")
        }
    }

    private fun handleFinalText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        partialOriginal = ""
        partialTranslated = ""
        val src = Prefs.sourceLang(this)
        val dst = Prefs.targetLang(this)

        // Optimistic insert using cache for zero flicker
        val cached = engine.cached(clean, src, dst)
        committed.addLast(Pair(clean, cached ?: "…"))
        while (committed.size > 6) committed.removeFirst()
        lastTranslatedText = committed.joinToString(" ") { it.second }.takeLast(500)
        renderSubtitles()
        broadcastToActivity()

        serviceScope.launch {
            val translated = engine.translate(clean, src, dst) ?: cached ?: clean
            val idx = committed.indexOfFirst { it.first == clean && it.second == (cached ?: "…") }
            if (idx >= 0) {
                committed.removeAt(idx)
                committed.add(idx, Pair(clean, translated))
            }
            renderSubtitles()
            broadcastToActivity()
            HistoryStore.add(
                applicationContext,
                HistoryEntry(clean, translated, src, dst, System.currentTimeMillis())
            )
            sendBroadcast(Intent(MainActivity.ACTION_HISTORY_UPDATED).apply { setPackage(packageName) })
            if (Prefs.speakTts(this@OverlayService)) {
                tts.speak(translated, dst)
            }
        }
    }

    override fun onStatus(status: String) {
        if (listening) updateLiveTextsOnSubtitle(status)
    }

    override fun onFatal(message: String) {
        listening = false
        Prefs.setListeningWanted(this, false)
        stopAudioSourcesOnly()
        updateBubbleVisuals()
        updateNotification()
        updateLiveTextsOnSubtitle(message)
        broadcastStateChanged()
    }

    private fun speakLastTranslation() {
        val txt = lastTranslatedText.ifBlank {
            subtitleView?.findViewById<TextView>(R.id.tv_sub_translated)?.text?.toString() ?: ""
        }
        if (txt.isNotBlank() && !txt.startsWith("اضغط الزر")) {
            tts.speak(txt, Prefs.targetLang(this))
        }
    }

    private fun stopEverything() {
        serviceRunning = false
        Prefs.setServiceWanted(this, false)
        listening = false
        Prefs.setListeningWanted(this, false)
        partialJob?.cancel()
        stopAudioSourcesOnly()
        tts.stop()
        releaseWakeLock()
        try {
            bubbleView?.let { windowManager.removeView(it) }
        } catch (_: Throwable) {
        }
        bubbleView = null
        try {
            subtitleView?.let { windowManager.removeView(it) }
        } catch (_: Throwable) {
        }
        subtitleView = null
        try {
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
        mediaProjection = null
        stopForeground(android.app.Service.STOP_FOREGROUND_REMOVE)
        broadcastStateChanged()
        val ui = Intent(ACTION_UI_SYNC).apply {
            setPackage(packageName)
            putExtra(EXTRA_RUNNING, false)
            putExtra(EXTRA_LISTENING, false)
            putExtra(EXTRA_STATUS, "متوقف")
        }
        sendBroadcast(ui)
    }

    override fun onDestroy() {
        stopEverything()
        try {
            unregisterReceiver(settingsReceiver)
        } catch (_: Throwable) {
        }
        engine.close()
        tts.shutdown()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
