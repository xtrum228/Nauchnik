package com.example.innervoice

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val reqCapture = 1
    private val reqNotif = 2
    private var notifAsked = false

    private val bgTop = Color.parseColor("#0B0B14")
    private val bgBottom = Color.parseColor("#1A0F2E")
    private val cardColor = Color.parseColor("#141024")
    private val cardStroke = Color.parseColor("#2E2352")
    private val fieldColor = Color.parseColor("#1E1833")
    private val accent = Color.parseColor("#C4A7FF")
    private val accentDark = Color.parseColor("#7C3AED")
    private val accentPink = Color.parseColor("#C026D3")
    private val textDim = Color.parseColor("#9C8FC4")

    private lateinit var content: LinearLayout
    private lateinit var keyField: EditText
    private lateinit var modelField: EditText
    private lateinit var styleField: EditText
    private lateinit var gvoiceField: EditText
    private lateinit var ekeyField: EditText
    private lateinit var evoiceField: EditText
    private lateinit var geminiBox: LinearLayout
    private lateinit var elevenBox: LinearLayout
    private val chips = ArrayList<TextView>()
    private val chipValues = listOf("system", "gemini", "eleven")
    private var voiceMode = "system"

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(color)
        d.cornerRadius = dp(radiusDp).toFloat()
        if (strokeDp > 0) d.setStroke(dp(strokeDp), strokeColor)
        return d
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bgTop
        window.navigationBarColor = bgTop
        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)

        val scroll = ScrollView(this)
        scroll.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(bgTop, bgBottom)
        )
        scroll.isFillViewport = true

        content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(18), dp(40), dp(18), dp(28))
        scroll.addView(content)

        // заголовок
        val title = TextView(this)
        title.text = "Внутренний голос"
        title.setTextColor(Color.WHITE)
        title.textSize = 30f
        title.typeface = Typeface.DEFAULT_BOLD
        content.addView(title)

        val sub = TextView(this)
        sub.text = "ИИ видит твой экран и думает вслух"
        sub.setTextColor(textDim)
        sub.textSize = 15f
        content.addView(sub)

        // карточка: доступ
        val access = card("ДОСТУП")
        keyField = field(access, "Gemini API key", prefs.getString("key", "") ?: "", password = true)
        modelField = field(
            access, "Модель (по умолчанию gemini-3.6-flash)",
            prefs.getString("model", "") ?: ""
        )
        note(access, "Если модель перестанет работать, впиши другую, например gemini-3.5-flash-lite (быстрее).")

        // карточка: голос
        val voice = card("ГОЛОС")
        voiceMode = prefs.getString("voice", "system") ?: "system"
        buildChips(voice)

        geminiBox = LinearLayout(this)
        geminiBox.orientation = LinearLayout.VERTICAL
        note(geminiBox, "Голоса Gemini: Kore, Puck, Charon, Fenrir, Aoede, Zephyr, Leda, Orus.")
        gvoiceField = field(geminiBox, "Имя голоса", prefs.getString("gvoice", "") ?: "")
        voice.addView(geminiBox)

        elevenBox = LinearLayout(this)
        elevenBox.orientation = LinearLayout.VERTICAL
        note(
            elevenBox,
            "Свой голос: загрузи образец речи (около 30 секунд) на elevenlabs.io → Voices → " +
                "Instant Voice Clone (нужен платный тариф), скопируй Voice ID сюда. " +
                "Клонируй только свой голос или голос человека, который согласен."
        )
        ekeyField = field(elevenBox, "ElevenLabs API key", prefs.getString("ekey", "") ?: "", password = true)
        evoiceField = field(elevenBox, "Voice ID", prefs.getString("evoice", "") ?: "")
        voice.addView(elevenBox)

        selectVoice(voiceMode)

        // карточка: характер
        val style = card("ХАРАКТЕР")
        styleField = field(
            style, "Например: как саркастичный друг", prefs.getString("style", "") ?: "",
            multiline = true
        )
        note(style, "По умолчанию отвечает очень коротко и с лёгким юмором.")

        // кнопки
        val start = TextView(this)
        start.text = "СТАРТ"
        start.setTextColor(Color.WHITE)
        start.textSize = 17f
        start.typeface = Typeface.DEFAULT_BOLD
        start.gravity = Gravity.CENTER
        val grad = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(accentDark, accentPink)
        )
        grad.cornerRadius = dp(16).toFloat()
        start.background = grad
        start.setPadding(0, dp(16), 0, dp(16))
        start.setOnClickListener { onStartClicked() }
        val slp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        slp.topMargin = dp(22)
        content.addView(start, slp)

        val stop = TextView(this)
        stop.text = "СТОП"
        stop.setTextColor(accent)
        stop.textSize = 15f
        stop.gravity = Gravity.CENTER
        stop.background = rounded(Color.TRANSPARENT, 16, cardStroke, 2)
        stop.setPadding(0, dp(13), 0, dp(13))
        stop.setOnClickListener {
            stopService(Intent(this, ScreenService::class.java))
        }
        val tlp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        tlp.topMargin = dp(10)
        content.addView(stop, tlp)

        setContentView(scroll)
    }

    // ---------- помощники для оформления ----------

    private fun card(titleText: String): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.background = rounded(cardColor, 18, cardStroke, 1)
        c.setPadding(dp(16), dp(14), dp(16), dp(16))
        val t = TextView(this)
        t.text = titleText
        t.setTextColor(accent)
        t.textSize = 13f
        t.typeface = Typeface.DEFAULT_BOLD
        t.letterSpacing = 0.12f
        c.addView(t)
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.topMargin = dp(16)
        content.addView(c, lp)
        return c
    }

    private fun field(
        parent: LinearLayout, hint: String, value: String,
        password: Boolean = false, multiline: Boolean = false
    ): EditText {
        val e = EditText(this)
        e.hint = hint
        e.setText(value)
        e.setTextColor(Color.WHITE)
        e.setHintTextColor(Color.parseColor("#7A6F99"))
        e.textSize = 15f
        e.background = rounded(fieldColor, 12)
        e.setPadding(dp(14), dp(12), dp(14), dp(12))
        e.inputType = when {
            password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            else -> InputType.TYPE_CLASS_TEXT
        }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.topMargin = dp(10)
        parent.addView(e, lp)
        return e
    }

    private fun note(parent: LinearLayout, text: String) {
        val t = TextView(this)
        t.text = text
        t.setTextColor(textDim)
        t.textSize = 12.5f
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.topMargin = dp(10)
        parent.addView(t, lp)
    }

    private fun buildChips(parent: LinearLayout) {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        val names = listOf("Обычный", "Gemini", "Свой голос")
        for (i in 0..2) {
            val t = TextView(this)
            t.text = names[i]
            t.gravity = Gravity.CENTER
            t.textSize = 14f
            t.setPadding(dp(6), dp(11), dp(6), dp(11))
            t.setOnClickListener { selectVoice(chipValues[i]) }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (i < 2) lp.rightMargin = dp(8)
            row.addView(t, lp)
            chips.add(t)
        }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.topMargin = dp(12)
        parent.addView(row, lp)
    }

    private fun selectVoice(v: String) {
        voiceMode = v
        for (i in 0..2) {
            val sel = chipValues[i] == v
            chips[i].background = rounded(if (sel) accentDark else fieldColor, 12)
            chips[i].setTextColor(if (sel) Color.WHITE else Color.parseColor("#B9AEDC"))
        }
        geminiBox.visibility = if (v == "gemini") View.VISIBLE else View.GONE
        elevenBox.visibility = if (v == "eleven") View.VISIBLE else View.GONE
    }

    private fun saveAll() {
        getSharedPreferences("cfg", MODE_PRIVATE).edit()
            .putString("key", keyField.text.toString().trim())
            .putString("model", modelField.text.toString().trim())
            .putString("style", styleField.text.toString().trim())
            .putString("voice", voiceMode)
            .putString("gvoice", gvoiceField.text.toString().trim())
            .putString("ekey", ekeyField.text.toString().trim())
            .putString("evoice", evoiceField.text.toString().trim())
            .apply()
    }

    override fun onPause() {
        saveAll()
        super.onPause()
    }

    // ---------- запуск ----------

    private fun onStartClicked() {
        if (keyField.text.toString().trim().isEmpty()) {
            toast("Сначала вставь API key")
            return
        }
        saveAll()
        notifAsked = false
        proceed()
    }

    private fun proceed() {
        if (!Settings.canDrawOverlays(this)) {
            toast("Включи «Поверх других окон» и нажми СТАРТ ещё раз")
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && !notifAsked &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifAsked = true
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), reqNotif)
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == reqNotif) proceed()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqCapture) {
            if (resultCode == RESULT_OK && data != null) {
                val i = Intent(this, ScreenService::class.java)
                i.putExtra("code", resultCode)
                i.putExtra("data", data)
                startForegroundService(i)
                moveTaskToBack(true)
            } else {
                toast("Демонстрацию экрана не разрешили")
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
