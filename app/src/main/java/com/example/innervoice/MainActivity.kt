package com.example.innervoice

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val reqCapture = 1
    private val reqNotif = 2
    private var notifAsked = false
    private lateinit var keyField: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val pad = (16 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(pad, pad * 2, pad, pad)

        val info = TextView(this)
        info.textSize = 16f
        info.text = "Внутренний голос\n\n" +
            "1. Вставь Gemini API key.\n" +
            "2. Нажми «Старт» и дай разрешения (поверх окон, уведомления, демонстрация экрана).\n" +
            "3. Надень наушники. ИИ видит экран и говорит мысли вслух.\n" +
            "4. Можно писать ему в окошко сверху. ⏸ — пауза, ✕ — закрыть."
        root.addView(info)

        keyField = EditText(this)
        keyField.hint = "Gemini API key"
        keyField.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        keyField.setText(prefs.getString("key", ""))
        root.addView(keyField)

        val start = Button(this)
        start.text = "Старт"
        start.setOnClickListener { onStartClicked() }
        root.addView(start)

        val stop = Button(this)
        stop.text = "Стоп"
        stop.setOnClickListener {
            stopService(Intent(this, ScreenService::class.java))
        }
        root.addView(stop)

        setContentView(root)
    }

    private fun onStartClicked() {
        val key = keyField.text.toString().trim()
        if (key.isEmpty()) {
            toast("Сначала вставь API key")
            return
        }
        getSharedPreferences("cfg", MODE_PRIVATE).edit().putString("key", key).apply()
        notifAsked = false
        proceed()
    }

    private fun proceed() {
        if (!Settings.canDrawOverlays(this)) {
            toast("Включи «Поверх других окон» и нажми Старт ещё раз")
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
