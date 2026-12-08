package com.akira.mandotv

import android.content.Context
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Control de televisores Samsung Tizen (2016+) por WiFi.
 * Usa el WebSocket seguro del puerto 8002 y Wake-on-LAN para encender.
 */
class SamsungTv(private val ctx: Context, private val emit: (String, String) -> Unit) {

    private val prefs = ctx.getSharedPreferences("mando", Context.MODE_PRIVATE)
    private val io = Executors.newCachedThreadPool()
    @Volatile private var ws: WebSocket? = null
    @Volatile var connected = false
        private set

    var ip: String
        get() = prefs.getString("ip", "192.168.0.12") ?: "192.168.0.12"
        set(v) { prefs.edit().putString("ip", v).apply() }

    private val trustAll = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    // La tele usa un certificado propio, así que se acepta sin verificar (solo red local).
    private val client: OkHttpClient = run {
        val ssl = SSLContext.getInstance("TLS")
        ssl.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    private fun q(s: String) = JSONObject.quote(s)

    @Volatile private var lastAttempt = 0L

    /** Conecta solo si no hay ya una conexión o un intento en marcha. */
    fun ensure() {
        if (connected || System.currentTimeMillis() - lastAttempt < 8000) return
        connect(null)
    }

    fun tokenInfo(): String {
        val t = prefs.getString("token_$ip", null)
        return JSONObject().put("ip", ip).put("token", if (t.isNullOrEmpty()) "" else t).toString()
    }

    fun connect(newIp: String?) {
        if (!newIp.isNullOrBlank()) ip = newIp.trim()
        lastAttempt = System.currentTimeMillis()
        ws?.cancel()
        connected = false
        val host = ip
        val name = Base64.encodeToString("Mando TV".toByteArray(), Base64.NO_WRAP)
        val token = prefs.getString("token_$host", null)
        var url = "wss://$host:8002/api/v2/channels/samsung.remote.control?name=$name"
        if (!token.isNullOrEmpty()) url += "&token=$token"
        emit("status", q(if (token.isNullOrEmpty()) "pairing" else "connecting"))

        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                val o = try { JSONObject(text) } catch (e: Exception) { return }
                val tok = o.optJSONObject("data")?.optString("token")
                if (!tok.isNullOrEmpty()) prefs.edit().putString("token_$host", tok).commit()
                when (o.optString("event")) {
                    "ms.channel.connect" -> {
                        connected = true
                        lastAttempt = 0L
                        emit("status", q("connected"))
                        fetchInfo()
                    }
                    "ms.channel.unauthorized" -> {
                        connected = false
                        prefs.edit().remove("token_$host").apply()
                        emit("status", q("unauthorized"))
                    }
                    "ms.channel.timeOut" -> {
                        connected = false
                        emit("status", q("timeout"))
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== ws) return
                connected = false
                lastAttempt = 0L
                emit("status", q("disconnected"))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                connected = false
                emit("status", q("disconnected"))
            }
        }
        ws = client.newWebSocket(Request.Builder().url(url).build(), listener)
    }

    fun disconnect() {
        ws?.close(1000, null)
        ws = null
        connected = false
    }

    fun forgetToken() {
        prefs.edit().remove("token_$ip").apply()
    }

    private fun send(o: JSONObject): Boolean {
        val w = ws
        return if (w != null && connected) w.send(o.toString()) else false
    }

    private fun remote(params: JSONObject) =
        send(JSONObject().put("method", "ms.remote.control").put("params", params))

    fun key(k: String, cmd: String = "Click"): Boolean = remote(
        JSONObject().put("Cmd", cmd).put("DataOfCmd", k)
            .put("Option", "false").put("TypeOfRemote", "SendRemoteKey")
    )

    fun text(s: String): Boolean {
        val b64 = Base64.encodeToString(s.toByteArray(), Base64.NO_WRAP)
        val ok = remote(
            JSONObject().put("Cmd", b64).put("DataOfCmd", "base64")
                .put("TypeOfRemote", "SendInputString")
        )
        remote(JSONObject().put("TypeOfRemote", "SendInputEnd"))
        return ok
    }

    fun mouse(dx: Int, dy: Int): Boolean = remote(
        JSONObject().put("Cmd", "Move")
            .put("Position", JSONObject().put("x", dx).put("y", dy).put("Time", System.currentTimeMillis().toString()))
            .put("TypeOfRemote", "ProcessMouseDevice")
    )

    fun click(): Boolean = remote(
        JSONObject().put("Cmd", "LeftClick").put("TypeOfRemote", "ProcessMouseDevice")
    )

    fun launch(appId: String) {
        send(
            JSONObject().put("method", "ms.channel.emit").put(
                "params", JSONObject().put("event", "ed.apps.launch").put("to", "host").put(
                    "data", JSONObject().put("appId", appId)
                        .put("action_type", if (appId.contains('.')) "NATIVE_LAUNCH" else "DEEP_LINK")
                )
            )
        )
        val host = ip
        io.execute {
            try {
                val c = URL("http://$host:8001/api/v2/applications/$appId").openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.connectTimeout = 3000
                c.readTimeout = 3000
                c.responseCode
                c.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun info(host: String, timeout: Int = 2500): JSONObject? = try {
        val c = URL("http://$host:8001/api/v2/").openConnection() as HttpURLConnection
        c.connectTimeout = timeout
        c.readTimeout = timeout
        val t = c.inputStream.bufferedReader().use { it.readText() }
        c.disconnect()
        JSONObject(t).takeIf { it.has("device") }
    } catch (e: Exception) {
        null
    }

    fun fetchInfo() {
        val host = ip
        io.execute {
            val o = info(host) ?: return@execute
            val mac = o.optJSONObject("device")?.optString("wifiMac") ?: ""
            if (mac.isNotEmpty() && (prefs.getString("mac", "") ?: "").isEmpty()) {
                prefs.edit().putString("mac", mac).apply()
            }
            emit("info", o.toString())
        }
    }

    /** Enciende la tele con un paquete Wake-on-LAN y vuelve a conectar. */
    fun wake() {
        val host = ip
        io.execute {
            val hex = (prefs.getString("mac", "") ?: "").replace(":", "").replace("-", "").trim()
            if (hex.length != 12) {
                emit("toast", q("Falta la MAC de la tele. Ponla en Ajustes."))
                return@execute
            }
            val mac = try {
                ByteArray(6) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            } catch (e: Exception) {
                emit("toast", q("La MAC no es válida"))
                return@execute
            }
            val packet = ByteArray(102)
            for (i in 0 until 6) packet[i] = 0xFF.toByte()
            for (i in 1..16) System.arraycopy(mac, 0, packet, i * 6, 6)
            val bcast = host.substringBeforeLast('.') + ".255"
            try {
                DatagramSocket().use { s ->
                    s.broadcast = true
                    repeat(3) {
                        for (h in listOf("255.255.255.255", bcast)) for (port in listOf(9, 7)) {
                            s.send(DatagramPacket(packet, packet.size, InetAddress.getByName(h), port))
                        }
                        Thread.sleep(200)
                    }
                }
                emit("toast", q("Encendiendo la tele…"))
            } catch (e: Exception) {
                emit("toast", q("No se pudo enviar la orden de encendido"))
                return@execute
            }
            for (i in 0 until 12) {
                Thread.sleep(2000)
                if (info(host, 1500) != null) {
                    connect(null)
                    return@execute
                }
            }
            emit("toast", q("La tele no responde. ¿Está activado «Encender con el móvil»?"))
        }
    }

    /** Espera a tener conexión (reconecta si hace falta). */
    private fun ensureConnected(): Boolean {
        if (connected) return true
        ensure()
        for (i in 0 until 30) {
            Thread.sleep(200)
            if (connected) return true
        }
        return connected
    }

    /** Pulsa los números de un canal y OK. */
    private fun tune(number: Int) {
        for (d in number.toString()) {
            key("KEY_$d")
            Thread.sleep(350)
        }
        Thread.sleep(150)
        key("KEY_ENTER")
    }

    // ---------- Modo anuncios: cambia de canal y vuelve solo ----------
    private val sched = Executors.newSingleThreadScheduledExecutor()
    private val adJobs = ArrayList<ScheduledFuture<*>>()
    @Volatile var adEnd = 0L
        private set

    private fun adEvent(extra: String = "") {
        emit("ad", JSONObject().put("end", adEnd).put("state", extra).toString())
    }

    private fun clearAdJobs() {
        synchronized(adJobs) {
            for (j in adJobs) j.cancel(false)
            adJobs.clear()
        }
    }

    fun adStart(channel: Int, minutes: Int) {
        io.execute {
            if (ensureConnected()) tune(channel) else emit("toast", q("No hay conexión con la tele"))
        }
        adSchedule(System.currentTimeMillis() + minutes.coerceIn(1, 60) * 60_000L)
        adEvent("on")
    }

    fun adExtend(minutes: Int) {
        if (adEnd == 0L) return
        adSchedule(adEnd + minutes * 60_000L)
        adEvent("on")
    }

    private fun adSchedule(end: Long) {
        clearAdJobs()
        adEnd = end
        val ms = (end - System.currentTimeMillis()).coerceAtLeast(1000)
        synchronized(adJobs) {
            if (ms > 45_000) {
                adJobs.add(sched.schedule(Runnable {
                    buzz(ctx, longArrayOf(0, 300, 200, 300))
                    adEvent("warn")
                }, ms - 30_000, TimeUnit.MILLISECONDS))
            }
            adJobs.add(sched.schedule(Runnable { adReturn() }, ms, TimeUnit.MILLISECONDS))
        }
    }

    /** Vuelve al canal anterior (botón «Ant.» de la tele). */
    fun adReturn() {
        clearAdJobs()
        adEnd = 0L
        io.execute {
            if (ensureConnected()) {
                key("KEY_PRECH")
                buzz(ctx, longArrayOf(0, 120))
            }
        }
        adEvent("back")
    }

    fun adCancel() {
        clearAdJobs()
        adEnd = 0L
        adEvent("off")
    }

    /** Busca la tele en la red local probando el puerto 8001 de cada dirección. */
    fun discover() {
        io.execute {
            emit("status", q("searching"))
            val prefixes = LinkedHashSet<String>()
            try {
                for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    for (a in Collections.list(ni.inetAddresses)) {
                        if (a is Inet4Address && a.isSiteLocalAddress) {
                            val h = a.hostAddress ?: continue
                            prefixes.add(h.substringBeforeLast('.'))
                        }
                    }
                }
            } catch (_: Exception) {
            }
            prefixes.add(ip.substringBeforeLast('.'))
            val tasks = ArrayList<Callable<Pair<String, JSONObject>?>>()
            for (pre in prefixes) for (n in 1..254) {
                val h = "$pre.$n"
                tasks.add(Callable<Pair<String, JSONObject>?> { info(h, 700)?.let { Pair(h, it) } })
            }
            val pool = Executors.newFixedThreadPool(48)
            var found: Pair<String, JSONObject>? = null
            try {
                for (f in pool.invokeAll(tasks)) {
                    val r = try { f.get() } catch (e: Exception) { null } ?: continue
                    val type = r.second.optJSONObject("device")?.optString("type") ?: ""
                    if (type.contains("Samsung", ignoreCase = true)) { found = r; break }
                }
            } finally {
                pool.shutdownNow()
            }
            val f = found
            if (f != null) {
                ip = f.first
                val name = f.second.optJSONObject("device")?.optString("name") ?: "Samsung"
                emit("found", JSONObject().put("ip", f.first).put("name", name).toString())
                connect(null)
            } else {
                emit("status", q("notfound"))
            }
        }
    }
}

fun buzz(ctx: Context, pattern: LongArray) {
    try {
        val v: android.os.Vibrator = if (android.os.Build.VERSION.SDK_INT >= 31) {
            ctx.getSystemService(android.os.VibratorManager::class.java).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            ctx.getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator
        }
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            v.vibrate(android.os.VibrationEffect.createWaveform(pattern, -1))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(pattern, -1)
        }
    } catch (_: Exception) {
    }
}
