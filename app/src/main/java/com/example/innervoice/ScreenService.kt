package com.example.innervoice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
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

class ScreenService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val MODEL = "gemini-2.5-flash"      // можно сменить на другую модель с vision
        const val INTERVAL_SEC = 6L               // как часто проверять экран
        const val CROP_TOP = 0.35f                // верх экрана (где окно ИИ) не отправляем модели
        const val SYSTEM = "Ты — внутренний голос пользователя. Ты видишь скриншот его телефона. " +
            "Говори от первого лица, как его собственные мысли: коротко (1-2 предложения), " +
            "по-русски, естественно. Без приветствий, без описания интерфейса. " +
            "Замечай важное, подсказывай, иногда шути."
    }

    private var projection: MediaProjection? = null
    private var vDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var overlay: View? = null
    private var overlayLp: WindowManager.LayoutParams? = null
    private lateinit var wm: WindowManager
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var pauseBtn: TextView

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val recent = ArrayList<String>()

    @Volatile private var paused = false
    @Volatile private var lastFrame: Bitmap? = null
    private var lastSig: IntArray? = null
    private var lastErr = ""
    private var running = false
    private var screenH = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
    }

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
        tts = TextToSpeech(this, this)
        show("Готово. Я вижу экран. Можешь писать мне сюда.")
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

    private fun buildOverlay() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        val bg = GradientDrawable()
        bg.setColor(Color.parseColor("#E6101418"))
        bg.cornerRadius = dp(12).toFloat()
        box.background = bg
        box.setPadding(dp(8), dp(6), dp(8), dp(6))

        // верхняя строка: заголовок, пауза, закрыть
        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        val title = TextView(this)
        title.text = "Внутренний голос"
        title.setTextColor(Color.WHITE)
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

        val close = TextView(this)
        close.text = "✕"
        close.textSize = 16f
        close.setTextColor(Color.WHITE)
        close.setPadding(dp(12), dp(2), dp(12), dp(2))
        close.setOnClickListener { stopSelf() }
        top.addView(close)
        box.addView(top)

        // лог
        logView = TextView(this)
        logView.setTextColor(Color.parseColor("#DDDDDD"))
        logView.textSize = 13f
        scroll = ScrollView(this)
        scroll.addView(logView)
        box.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ввод текста
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        input = EditText(this)
        input.hint = "Напиши ИИ…"
        input.setTextColor(Color.WHITE)
        input.setHintTextColor(Color.GRAY)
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
        send.setTextColor(Color.WHITE)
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

    // окно не берёт фокус, пока не нажали на поле ввода (иначе блокирует другие приложения)
    private fun setFocusable(on: Boolean) {
        val lp = overlayLp ?: return
        lp.flags = if (on) {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        overlay?.let { wm.updateViewLayout(it, lp) }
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
                    "Пользователь пишет тебе: «$t». Ответь коротко, как его внутренний голос. " +
                        "Если есть скриншот, учитывай его."
                )
                if (r != null) {
                    show("🧠 $r")
                    speak(r)
                    remember(r)
                }
            } catch (e: Exception) {
                showError(e)
            }
        }
    }

    // ---- цикл: смотрим экран и комментируем, когда он заметно изменился ----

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
            if (tts?.isSpeaking == true) return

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
        val cropTop = (img.height * CROP_TOP).toInt()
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

    // ---- Gemini ----

    private fun ask(bmp: Bitmap?, instruction: String): String? {
        val key = getSharedPreferences("cfg", MODE_PRIVATE).getString("key", "") ?: ""
        val parts = JSONArray()
        parts.put(JSONObject().put("text", instruction))
        if (bmp != null) {
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 60, out)
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
                )
            )
        }
        val body = JSONObject()
            .put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM)))
            )
            .put(
                "contents",
                JSONArray().put(JSONObject().put("role", "user").put("parts", parts))
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("maxOutputTokens", 300)
                    .put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            )

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$MODEL:generateContent")
        val c = url.openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15000
        c.readTimeout = 40000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("x-goog-api-key", key)
        c.outputStream.use { it.write(body.toString().toByteArray()) }

        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream.bufferedReader().use { it.readText() }
        if (code !in 200..299) {
            throw RuntimeException("Ошибка $code: ${text.take(160)}")
        }
        return JSONObject(text)
            .getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
            .getString("text").trim()
    }

    // ---- вывод и голос ----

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

    private fun speak(text: String) {
        if (ttsReady) {
            val clean = text.replace("*", "").replace("#", "")
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "iv")
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("ru")
            ttsReady = true
        }
    }

    override fun onDestroy() {
        running = false
        executor.shutdownNow()
        try {
            overlay?.let { wm.removeView(it) }
        } catch (e: Exception) {
        }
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
