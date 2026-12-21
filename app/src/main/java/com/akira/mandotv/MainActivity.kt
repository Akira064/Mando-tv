package com.akira.mandotv

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
    @Volatile private var media: Uri? = null
    @Volatile private var mediaMime = "video/mp4"
    @Volatile private var mediaName = ""
    @Volatile private var mediaSize = -1L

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

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK || resultCode != RESULT_OK) return
        val u = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
        var name = "Vídeo"
        var size = -1L
        try {
            contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    if (!c.isNull(0)) name = c.getString(0)
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        } catch (_: Exception) {
        }
        media = u
        mediaName = name
        mediaSize = size
        mediaMime = contentResolver.getType(u) ?: if (name.lowercase().endsWith(".jpg")) "image/jpeg" else "video/mp4"
        emit("media", JSONObject().put("name", name).put("size", size).put("mime", mediaMime).toString())
    }

    private fun castStart() {
        val u = media ?: run { emit("cast", JSONObject().put("state", "error").put("msg", "Primero elige un vídeo").toString()); return }
        bg2.execute {
            try {
                emit("cast", JSONObject().put("state", "loading").toString())
                val ip = tv.ip
                val me = MediaServer.localIp(ip) ?: throw RuntimeException("El móvil no está conectado a la WiFi")
                val port = MediaServer.start(this@MainActivity)
                val path = MediaServer.serve(u, mediaMime, mediaSize)
                val url = "http://$me:$port$path"
                val si = Intent(this@MainActivity, CastService::class.java).putExtra("title", mediaName)
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(si) else startService(si)
                Dlna.load(ip, url, mediaName, mediaMime)
                emit("cast", JSONObject().put("state", "playing").put("name", mediaName).toString())
            } catch (e: Exception) {
                emit("cast", JSONObject().put("state", "error").put("msg", e.message ?: "No se pudo enviar").toString())
            }
        }
    }

    private fun castCmd(cmd: String, arg: Int) {
        bg2.execute {
            val ip = tv.ip
            try {
                when (cmd) {
                    "play" -> Dlna.play(ip)
                    "pause" -> Dlna.pause(ip)
                    "seek" -> Dlna.seek(ip, arg)
                    "stop" -> {
                        try { Dlna.stop(ip) } catch (_: Exception) {}
                        stopService(Intent(this@MainActivity, CastService::class.java))
                        MediaServer.stop()
                        emit("cast", JSONObject().put("state", "stopped").toString())
                        return@execute
                    }
                    "poll" -> {
                        emit("castpos", Dlna.status(ip).toString())
                        return@execute
                    }
                }
                emit("castpos", Dlna.status(ip).toString())
            } catch (e: Exception) {
                if (cmd != "poll") emit("cast", JSONObject().put("state", "error").put("msg", e.message ?: "Error").toString())
            }
        }
    }

    private val bg2 = Executors.newSingleThreadExecutor()

    override fun onDestroy() {
        tv.disconnect()
        super.onDestroy()
    }

    private val prefs get() = getSharedPreferences("mando", Context.MODE_PRIVATE)

    inner class Bridge {
        @JavascriptInterface fun connect(ip: String) = tv.connect(ip)
        @JavascriptInterface fun ensure() = tv.ensure()
        @JavascriptInterface fun tokenInfo(): String = tv.tokenInfo()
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
        @JavascriptInterface fun pickMedia() {
            runOnUiThread {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("video/*", "image/*"))
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(i, PICK)
                } catch (e: Exception) {
                    emit("cast", JSONObject().put("state", "error").put("msg", "No se pudo abrir la galería").toString())
                }
            }
        }
        @JavascriptInterface fun castStart() = this@MainActivity.castStart()
        @JavascriptInterface fun cast(cmd: String, arg: Int) = castCmd(cmd, arg)
        @JavascriptInterface fun castActive(): Boolean = MediaServer.running
        @JavascriptInterface fun adStart(channel: Int, minutes: Int) = tv.adStart(channel, minutes)
        @JavascriptInterface fun adReturn() = tv.adReturn()
        @JavascriptInterface fun adExtend(minutes: Int) = tv.adExtend(minutes)
        @JavascriptInterface fun adCancel() = tv.adCancel()
        @JavascriptInterface fun adEnd(): Double = tv.adEnd.toDouble()

        @JavascriptInterface fun getPref(k: String, def: String): String = prefs.getString(k, def) ?: def
        @JavascriptInterface fun setPref(k: String, v: String) { prefs.edit().putString(k, v).apply() }

        @JavascriptInterface fun vibrate(ms: Int) = buzz(this@MainActivity, longArrayOf(0, ms.toLong()))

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

    companion object {
        const val PICK = 7
    }
}
