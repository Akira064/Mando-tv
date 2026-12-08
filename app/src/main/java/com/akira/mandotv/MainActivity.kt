package com.akira.mandotv

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var tv: SamsungTv
    private val bg = Executors.newSingleThreadExecutor()
    @Volatile private var epgJson: String = "null"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xFF161618.toInt()
        window.navigationBarColor = 0xFF161618.toInt()
        web = WebView(this)
        web.setBackgroundColor(0xFF161618.toInt())
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = WebViewClient()
        tv = SamsungTv(this) { type, data -> emit(type, data) }
        web.addJavascriptInterface(Bridge(), "Android")
        Reminders.ensureChannel(this)
        web.loadUrl("file:///android_asset/index.html")
    }

    private fun emit(type: String, data: String = "null") {
        runOnUiThread {
            web.evaluateJavascript("window.tvEvent&&tvEvent(${JSONObject.quote(type)},$data)", null)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("window.goBack?goBack():false") { r ->
            if (r != "true") finish()
        }
    }

    override fun onResume() {
        super.onResume()
        if (::tv.isInitialized && !tv.connected) emit("resume")
    }

    override fun onDestroy() {
        tv.disconnect()
        super.onDestroy()
    }

    private val prefs get() = getSharedPreferences("mando", Context.MODE_PRIVATE)

    inner class Bridge {
        @JavascriptInterface fun connect(ip: String) = tv.connect(ip)
        @JavascriptInterface fun disconnect() = tv.disconnect()
        @JavascriptInterface fun isConnected(): Boolean = tv.connected
        @JavascriptInterface fun forget() = tv.forgetToken()
        @JavascriptInterface fun discover() = tv.discover()
        @JavascriptInterface fun wake() = tv.wake()
        @JavascriptInterface fun key(k: String): Boolean = tv.key(k)
        @JavascriptInterface fun keyPress(k: String): Boolean = tv.key(k, "Press")
        @JavascriptInterface fun keyRelease(k: String): Boolean = tv.key(k, "Release")
        @JavascriptInterface fun text(s: String): Boolean = tv.text(s)
        @JavascriptInterface fun mouse(dx: Int, dy: Int): Boolean = tv.mouse(dx, dy)
        @JavascriptInterface fun click(): Boolean = tv.click()
        @JavascriptInterface fun app(id: String) = tv.launch(id)

        @JavascriptInterface fun getPref(k: String, def: String): String = prefs.getString(k, def) ?: def
        @JavascriptInterface fun setPref(k: String, v: String) { prefs.edit().putString(k, v).apply() }

        @JavascriptInterface fun vibrate(ms: Int) {
            try {
                val v: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
                    getSystemService(VibratorManager::class.java).defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                }
                if (Build.VERSION.SDK_INT >= 26) {
                    v.vibrate(VibrationEffect.createOneShot(ms.toLong(), VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(ms.toLong())
                }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface fun toast(s: String) {
            runOnUiThread { Toast.makeText(this@MainActivity, s, Toast.LENGTH_SHORT).show() }
        }

        @JavascriptInterface fun loadEpg(url: String, force: Boolean) {
            bg.execute {
                try {
                    epgJson = Epg.load(this@MainActivity, url, force)
                    emit("epg", JSONObject.quote("ok"))
                } catch (e: Exception) {
                    val old = Epg.cached(this@MainActivity)
                    if (old != null) {
                        epgJson = old
                        emit("epg", JSONObject.quote("old"))
                    } else {
                        emit("epg", JSONObject.quote("error: " + (e.message ?: e.javaClass.simpleName)))
                    }
                }
            }
        }

        @JavascriptInterface fun getEpg(): String = epgJson

        @JavascriptInterface fun addReminder(json: String): Boolean {
            askNotifications()
            return try { Reminders.add(this@MainActivity, JSONObject(json)) } catch (e: Exception) { false }
        }

        @JavascriptInterface fun listReminders(): String = Reminders.json(this@MainActivity)
        @JavascriptInterface fun removeReminder(id: Int) = Reminders.remove(this@MainActivity, id)
    }

    private fun askNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED
        ) {
            runOnUiThread { requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1) }
        }
    }
}
