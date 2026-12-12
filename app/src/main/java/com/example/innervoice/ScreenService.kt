package com.example.innervoice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HttpError(val code: Int, message: String) : RuntimeException(message)

class ScreenService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val DEFAULT_MODEL = "gemini-3.6-flash"
        const val TTS_MODEL = "gemini-3.1-flash-tts-preview"
        const val INTERVAL_SEC = 5L
        const val CROP_TOP = 0.35f   // пока окно развёрнуто, верх экрана модели не отправляем
        const val BASE_SYSTEM = "Ты — внутренний голос пользователя. Ты видишь скриншот его телефона. " +
            "Говори от первого лица, как его собственные мысли. " +
            "Отвечай ОЧЕНЬ коротко: одна фраза, до 12 слов. " +
            "Тон живой, с лёгкой иронией и юмором, без грубости. " +
            "Без приветствий и без описания интерфейса."
    }

    private var projection: MediaProjection? = null
    private var vDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null

    private var overlay: View? = null
    private var overlayLp: WindowManager.LayoutParams? = null
    private var bubble: View? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private lateinit var wm: WindowManager
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var pauseBtn: TextView

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var currentTrack: AudioTrack? = null
    @Volatile private var speakingUntil = 0L

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val recent = ArrayList<String>()

    @Volatile private var paused = false
    @Volatile private var collapsed = false
    @Volatile private var thinkingOk = true
    @Volatile private var lastFrame: Bitmap? = null
    private var lastSig: IntArray? = null
    private var lastErr = ""
    private var running = false
    private var screenH = 0
    private var screenW = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    private fun prefs(): SharedPreferences = getSharedPreferences("cfg", MODE_PRIVATE)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) return START_NOT_STICKY
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra("data", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra<Intent>("data")
        }
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        startForegroundCompat()

        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(code, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, main)

        setupCapture()
        buildOverlay()
        buildBubble()
        tts = TextToSpeech(this, this)
        show("Готово. Я вижу экран. Жми ▾, чтобы свернуть окно.")
        executor.scheduleWithFixedDelay({ tick() }, 3, INTERVAL_SEC, TimeUnit.SECONDS)
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("iv", "Внутренний голос", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "iv")
            .setContentTitle("Внутренний голос работает")
            .setContentText("ИИ видит экран")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    private fun setupCapture() {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        screenH = dm.heightPixels
        screenW = dm.widthPixels
        val w = (dm.widthPixels * 0.5f).toInt()
        val h = (dm.heightPixels * 0.5f).toInt()
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        vDisplay = projection?.createVirtualDisplay(
            "iv", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader?.surface, null, null
        )
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ---------- окно ----------

    private fun buildOverlay() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        val bg = GradientDrawable()
        bg.setColor(Color.parseColor("#EE0B0B14"))
        bg.cornerRadius = dp(16).toFloat()
        bg.setStroke(dp(1), Color.parseColor("#5B3FA8"))
        box.background = bg
        box.setPadding(dp(10), dp(6), dp(10), dp(6))

        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        val title = TextView(this)
        title.text = "Внутренний голос"
        title.setTextColor(Color.parseColor("#C4A7FF"))
        title.textSize = 13f
        top.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        pauseBtn = TextView(this)
        pauseBtn.text = "⏸"
        pauseBtn.textSize = 16f
        pauseBtn.setTextColor(Color.WHITE)
        pauseBtn.setPadding(dp(12), dp(2), dp(12), dp(2))
        pauseBtn.setOnClickListener {
            paused = !paused
            pauseBtn.text = if (paused) "▶" else "⏸"
            show(if (paused) "Пауза: экран не отправляю." else "Продолжаю смотреть.")
        }
        top.addView(pauseBtn)

        val fold = TextView(this)
        fold.text = "▾"
        fold.textSize = 18f
        fold.setTextColor(Color.WHITE)
        fold.setPadding(dp(12), dp(2), dp(12), dp(2))
        fold.setOnClickListener { collapse() }
        top.addView(fold)

        val close = TextView(this)
        close.text = "✕"
        close.textSize = 16f
        close.setTextColor(Color.WHITE)
        close.setPadding(dp(12), dp(2), dp(6), dp(2))
        close.setOnClickListener { stopSelf() }
        top.addView(close)
        box.addView(top)

        logView = TextView(this)
        logView.setTextColor(Color.parseColor("#E5E0F5"))
        logView.textSize = 13f
        scroll = ScrollView(this)
        scroll.addView(logView)
        box.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        input = EditText(this)
        input.hint = "Напиши ИИ…"
        input.setTextColor(Color.WHITE)
        input.setHintTextColor(Color.parseColor("#7A6F99"))
        input.textSize = 14f
        input.setSingleLine(true)
        input.imeOptions = EditorInfo.IME_ACTION_SEND
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendText()
                true
            } else false
        }
        input.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_DOWN) {
                setFocusable(true)
                input.requestFocus()
                main.postDelayed({
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(input, 0)
                }, 150)
            }
            false
        }
        row.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val send = TextView(this)
        send.text = "➤"
        send.textSize = 20f
        send.setTextColor(Color.parseColor("#C4A7FF"))
        send.setPadding(dp(14), dp(4), dp(8), dp(4))
        send.setOnClickListener { sendText() }
        row.addView(send)
        box.addView(row)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            (screenH * 0.28f).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP
        overlayLp = lp
        overlay = box
        wm.addView(box, lp)
    }

    // маленький кружок, когда окно свёрнуто: телефоном можно пользоваться как обычно
    private fun buildBubble() {
        val size = dp(46)
        val b = TextView(this)
        b.text = "🧠"
        b.textSize = 20f
        b.gravity = Gravity.CENTER
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.OVAL
        bg.setColor(Color.parseColor("#CC7C3AED"))
        bg.setStroke(dp(2), Color.parseColor("#E9D5FF"))
        b.background = bg

        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = screenW - size - dp(8)
        lp.y = dp(120)

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        b.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) moved = true
                    if (moved) {
                        lp.x = startX + dx.toInt()
                        lp.y = startY + dy.toInt()
                        wm.updateViewLayout(b, lp)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) expand()
                }
            }
            true
        }
        bubble = b
        bubbleLp = lp
    }

    private fun collapse() {
        if (collapsed) return
        hideKeyboard()
        try {
            overlay?.let { wm.removeView(it) }
        } catch (e: Exception) {
        }
        collapsed = true
        lastSig = null
        val b = bubble
        val lp = bubbleLp
        if (b != null && lp != null) {
            try {
                wm.addView(b, lp)
            } catch (e: Exception) {
            }
        }
    }

    private fun expand() {
        if (!collapsed) return
        try {
            bubble?.let { wm.removeView(it) }
        } catch (e: Exception) {
        }
        collapsed = false
        lastSig = null
        val o = overlay
        val lp = overlayLp
        if (o != null && lp != null) {
            try {
                wm.addView(o, lp)
            } catch (e: Exception) {
            }
        }
    }

    // окно не берёт фокус, пока не нажали на поле ввода
    private fun setFocusable(on: Boolean) {
        if (collapsed) return
        val lp = overlayLp ?: return
        lp.flags = if (on) {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        overlay?.let {
            try {
                wm.updateViewLayout(it, lp)
            } catch (e: Exception) {
            }
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(input.windowToken, 0)
        input.clearFocus()
        setFocusable(false)
    }

    private fun sendText() {
        val t = input.text.toString().trim()
        if (t.isEmpty()) return
        input.setText("")
        hideKeyboard()
        show("Ты: $t")
        val frame = lastFrame
        executor.execute {
            try {
                val r = ask(
                    frame,
                    "Пользователь пишет тебе: «$t». Ответь коротко и с юмором, как его внутренний голос. " +
                        "Если есть скриншот, учитывай его."
                )
                if (!r.isNullOrBlank()) {
                    show("🧠 $r")
                    speak(r)
                    remember(r)
                }
            } catch (e: Exception) {
                showError(e)
            }
        }
    }

    // ---------- цикл: смотрим экран ----------

    private fun tick() {
        try {
            val img = reader?.acquireLatestImage() ?: return
            val bmp = try {
                toBitmap(img)
            } finally {
                img.close()
            }
            lastFrame = bmp
            if (paused) return
            if (isSpeaking()) return

            val sig = signature(bmp)
            val prev = lastSig
            if (prev != null && diff(prev, sig) < 6) return
            lastSig = sig

            val prompt = "Вот текущий экран. Выскажи мысль о нём. Не повторяйся. " +
                (if (recent.isEmpty()) "" else "Твои последние мысли: ${recent.joinToString(" | ")}. ") +
                "Если сказать нечего, ответь ровно: ..."
            val r = ask(bmp, prompt) ?: return
            if (r.isBlank() || r.trim() == "..." || r.trim() == "…") return
            show("🧠 $r")
            speak(r)
            remember(r)
        } catch (e: Exception) {
            showError(e)
        }
    }

    private fun toBitmap(img: Image): Bitmap {
        val plane = img.planes[0]
        val pixelStride = plane.pixelStride
        val rowPadding = plane.rowStride - pixelStride * img.width
        val full = Bitmap.createBitmap(
            img.width + rowPadding / pixelStride, img.height, Bitmap.Config.ARGB_8888
        )
        full.copyPixelsFromBuffer(plane.buffer)
        val cropTop = if (collapsed) 0 else (img.height * CROP_TOP).toInt()
        return Bitmap.createBitmap(full, 0, cropTop, img.width, img.height - cropTop)
    }

    private fun signature(b: Bitmap): IntArray {
        val s = Bitmap.createScaledBitmap(b, 16, 16, true)
        val px = IntArray(256)
        s.getPixels(px, 0, 16, 0, 0, 16, 16)
        return IntArray(256) { i ->
            val c = px[i]
            (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10
        }
    }

    private fun diff(a: IntArray, b: IntArray): Int {
        var s = 0
        for (i in a.indices) s += Math.abs(a[i] - b[i])
        return s / a.size
    }

    private fun remember(r: String) {
        recent.add(r)
        while (recent.size > 4) recent.removeAt(0)
    }

    // ---------- Gemini (текст + картинка) ----------

    private fun ask(bmp: Bitmap?, instruction: String): String? {
        val p = prefs()
        val key = p.getString("key", "") ?: ""
        var model = p.getString("model", "") ?: ""
        if (model.isBlank()) model = DEFAULT_MODEL
        val style = (p.getString("style", "") ?: "").trim()
        val system = if (style.isEmpty()) BASE_SYSTEM else "$BASE_SYSTEM Дополнительно: $style"

        val parts = JSONArray()
        parts.put(JSONObject().put("text", instruction))
        if (bmp != null) {
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 55, out)
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
                )
            )
        }

        fun body(withThinking: Boolean): String {
            val gen = JSONObject().put("maxOutputTokens", 512)
            if (withThinking) {
                gen.put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
            }
            return JSONObject()
                .put(
                    "system_instruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system)))
                )
                .put(
                    "contents",
                    JSONArray().put(JSONObject().put("role", "user").put("parts", parts))
                )
                .put("generationConfig", gen)
                .toString()
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val headers = mapOf("x-goog-api-key" to key)

        // сначала пробуем «минимальное размышление» ради скорости; если модель не поддерживает, без него
        val raw: ByteArray = if (thinkingOk) {
            try {
                httpPost(url, headers, body(true))
            } catch (e: HttpError) {
                if (e.code != 400) throw e
                val r = httpPost(url, headers, body(false))
                thinkingOk = false
                r
            }
        } else {
            httpPost(url, headers, body(false))
        }

        val j = JSONObject(String(raw, Charsets.UTF_8))
        val ps = j.getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts")
        val sb = StringBuilder()
        for (i in 0 until ps.length()) {
            val part = ps.getJSONObject(i)
            if (part.optBoolean("thought", false)) continue
            sb.append(part.optString("text", ""))
        }
        return sb.toString().trim()
    }

    private fun httpPost(urlStr: String, headers: Map<String, String>, body: String): ByteArray {
        val c = URL(urlStr).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 15000
            c.readTimeout = 40000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            for ((k, v) in headers) c.setRequestProperty(k, v)
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            if (code in 200..299) {
                return c.inputStream.use { it.readBytes() }
            }
            val err = c.errorStream?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
            throw HttpError(code, "Ошибка $code: ${err.take(160)}")
        } finally {
            c.disconnect()
        }
    }

    // ---------- голос ----------

    private fun speak(text: String) {
        val clean = text.replace("*", "").replace("#", "").trim()
        if (clean.isEmpty()) return
        val p = prefs()
        val key = p.getString("key", "") ?: ""
        try {
            when (p.getString("voice", "system")) {
                "gemini" -> {
                    val v = (p.getString("gvoice", "") ?: "").ifBlank { "Kore" }
                    geminiTts(clean, key, v)
                }
                "eleven" -> {
                    val ek = p.getString("ekey", "") ?: ""
                    val ev = p.getString("evoice", "") ?: ""
                    if (ek.isBlank() || ev.isBlank()) {
                        throw RuntimeException("Не заполнен ключ или Voice ID ElevenLabs")
                    }
                    elevenTts(clean, ek, ev)
                }
                else -> systemSpeak(clean)
            }
        } catch (e: Exception) {
            showError(e)
            systemSpeak(clean) // если не получилось, говорим обычным голосом телефона
        }
    }

    private fun systemSpeak(t: String) {
        if (ttsReady) tts?.speak(t, TextToSpeech.QUEUE_FLUSH, null, "iv")
    }

    private fun geminiTts(text: String, key: String, voice: String) {
        val body = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "speechConfig",
                        JSONObject().put(
                            "voiceConfig",
                            JSONObject().put(
                                "prebuiltVoiceConfig",
                                JSONObject().put("voiceName", voice)
                            )
                        )
                    )
            )
        val raw = httpPost(
            "https://generativelanguage.googleapis.com/v1beta/models/$TTS_MODEL:generateContent",
            mapOf("x-goog-api-key" to key),
            body.toString()
        )
        val part = JSONObject(String(raw, Charsets.UTF_8))
            .getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
        val inline = part.optJSONObject("inlineData") ?: part.getJSONObject("inline_data")
        val pcm = Base64.decode(inline.getString("data"), Base64.DEFAULT)
        playPcm(pcm, 24000)
    }

    private fun elevenTts(text: String, key: String, voiceId: String) {
        val body = JSONObject().put("text", text).put("model_id", "eleven_flash_v2_5")
        val pcm = httpPost(
            "https://api.elevenlabs.io/v1/text-to-speech/$voiceId?output_format=pcm_24000",
            mapOf("xi-api-key" to key),
            body.toString()
        )
        playPcm(pcm, 24000)
    }

    private fun playPcm(pcm: ByteArray, rate: Int) {
        if (pcm.isEmpty()) return
        stopAudio()
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size)
            .build()
        track.write(pcm, 0, pcm.size)
        track.play()
        currentTrack = track
        speakingUntil = System.currentTimeMillis() + pcm.size * 1000L / (rate * 2) + 300
    }

    private fun stopAudio() {
        try {
            currentTrack?.stop()
            currentTrack?.release()
        } catch (e: Exception) {
        }
        currentTrack = null
        speakingUntil = 0L
    }

    private fun isSpeaking(): Boolean =
        (tts?.isSpeaking == true) || System.currentTimeMillis() < speakingUntil

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("ru")
            tts?.setSpeechRate(1.15f)
            ttsReady = true
        }
    }

    // ---------- вывод ----------

    private fun show(text: String) {
        main.post {
            logView.append(if (logView.text.isEmpty()) text else "\n\n$text")
            if (logView.text.length > 4000) {
                logView.text = logView.text.takeLast(3000)
            }
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun showError(e: Exception) {
        val msg = e.message ?: e.toString()
        if (msg != lastErr) {
            lastErr = msg
            show("⚠ $msg")
        }
    }

    override fun onDestroy() {
        running = false
        executor.shutdownNow()
        try {
            overlay?.let { wm.removeView(it) }
        } catch (e: Exception) {
        }
        try {
            bubble?.let { wm.removeView(it) }
        } catch (e: Exception) {
        }
        stopAudio()
        vDisplay?.release()
        reader?.close()
        try {
            projection?.stop()
        } catch (e: Exception) {
        }
        tts?.shutdown()
        super.onDestroy()
    }
}
