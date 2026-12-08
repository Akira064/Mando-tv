package com.akira.mandotv

import android.content.Context
import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.zip.GZIPInputStream

/** Descarga y resume una guía de programación en formato XMLTV (.xml o .xml.gz). */
object Epg {

    private const val MAX_AGE = 6 * 3600_000L

    fun load(ctx: Context, url: String, force: Boolean): String {
        val f = File(ctx.filesDir, "epg.json")
        if (!force && f.exists() && System.currentTimeMillis() - f.lastModified() < MAX_AGE) {
            return f.readText()
        }
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 60000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "MandoTV/1.0 (Android)")
        try {
            val raw = BufferedInputStream(c.inputStream, 64 * 1024)
            raw.mark(4)
            val b1 = raw.read()
            val b2 = raw.read()
            raw.reset()
            val input: InputStream = if (b1 == 0x1f && b2 == 0x8b) GZIPInputStream(raw, 64 * 1024) else raw
            val json = input.use { parse(it) }
            f.writeText(json)
            return json
        } finally {
            c.disconnect()
        }
    }

    fun cached(ctx: Context): String? {
        val f = File(ctx.filesDir, "epg.json")
        return if (f.exists()) f.readText() else null
    }

    private val fmtTz = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
    private val fmtPlain = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)

    private fun time(s: String?): Long {
        if (s.isNullOrBlank()) return 0
        val t = s.trim()
        return try {
            fmtTz.parse(t)?.time ?: 0
        } catch (e: Exception) {
            try { fmtPlain.parse(t.take(14))?.time ?: 0 } catch (e2: Exception) { 0 }
        }
    }

    private fun parse(input: InputStream): String {
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        p.setInput(input, null)

        val names = LinkedHashMap<String, String>()
        val progs = HashMap<String, JSONArray>()
        val now = System.currentTimeMillis()
        val from = now - 2 * 3600_000L
        val to = now + 40 * 3600_000L

        var chId: String? = null
        var pCh: String? = null
        var pStart = 0L
        var pStop = 0L
        var title = ""
        var desc = ""
        var cat = ""

        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                when (p.name) {
                    "channel" -> chId = p.getAttributeValue(null, "id")
                    "display-name" -> {
                        val id = chId
                        val t = p.nextText()
                        if (id != null && !names.containsKey(id)) names[id] = t.trim()
                    }
                    "programme" -> {
                        pCh = p.getAttributeValue(null, "channel")
                        pStart = time(p.getAttributeValue(null, "start"))
                        pStop = time(p.getAttributeValue(null, "stop"))
                        title = ""; desc = ""; cat = ""
                    }
                    "title" -> if (pCh != null && title.isEmpty()) title = p.nextText().trim()
                    "desc" -> if (pCh != null && desc.isEmpty()) desc = p.nextText().trim()
                    "category" -> if (pCh != null && cat.isEmpty()) cat = p.nextText().trim()
                }
            } else if (ev == XmlPullParser.END_TAG) {
                when (p.name) {
                    "channel" -> chId = null
                    "programme" -> {
                        val c = pCh
                        if (c != null && pStop > from && pStart < to) {
                            progs.getOrPut(c) { JSONArray() }.put(
                                JSONArray().put(pStart).put(pStop).put(title)
                                    .put(if (desc.length > 500) desc.take(500) + "…" else desc).put(cat)
                            )
                        }
                        pCh = null
                    }
                }
            }
            ev = p.next()
        }

        val arr = JSONArray()
        for ((id, name) in names) {
            val list = progs[id] ?: continue
            arr.put(JSONObject().put("id", id).put("name", name).put("p", list))
        }
        for ((id, list) in progs) {
            if (!names.containsKey(id)) arr.put(JSONObject().put("id", id).put("name", id).put("p", list))
        }
        return JSONObject().put("updated", now).put("ch", arr).toString()
    }
}
