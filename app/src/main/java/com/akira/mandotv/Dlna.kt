package com.akira.mandotv

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Control de reproducción en la tele por DLNA/UPnP (servicio AVTransport). */
object Dlna {
    private const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"
    private var cacheIp = ""
    private var cacheUrl = ""

    private fun get(url: String, timeout: Int = 3000): String? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeout
        c.readTimeout = timeout
        val t = c.inputStream.bufferedReader().use { it.readText() }
        c.disconnect()
        t
    } catch (e: Exception) {
        null
    }

    /** Busca la dirección de control AVTransport de la tele. */
    fun controlUrl(ip: String): String {
        if (cacheIp == ip && cacheUrl.isNotEmpty()) return cacheUrl
        var found = "http://$ip:9197/upnp/control/AVTransport1"
        for (desc in listOf("http://$ip:9197/dmr", "http://$ip:9197/description.xml")) {
            val xml = get(desc) ?: continue
            val services = Regex("<service>(.*?)</service>", RegexOption.DOT_MATCHES_ALL).findAll(xml)
            for (s in services) {
                val body = s.groupValues[1]
                if (!body.contains("AVTransport")) continue
                val ctl = Regex("<controlURL>\\s*(.*?)\\s*</controlURL>").find(body)?.groupValues?.get(1) ?: continue
                val base = "http://" + desc.removePrefix("http://").substringBefore("/")
                found = when {
                    ctl.startsWith("http") -> ctl
                    ctl.startsWith("/") -> base + ctl
                    else -> "$base/$ctl"
                }
                break
            }
            break
        }
        cacheIp = ip
        cacheUrl = found
        return found
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    private fun soap(ip: String, action: String, args: String): String {
        val body = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$action xmlns:u="$AVT"><InstanceID>0</InstanceID>$args</u:$action></s:Body></s:Envelope>"""
        val c = URL(controlUrl(ip)).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 4000
        c.readTimeout = 8000
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        c.setRequestProperty("SOAPAction", "\"$AVT#$action\"")
        c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = c.responseCode
        val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        if (code >= 400) {
            val err = Regex("<errorCode>(\\d+)</errorCode>").find(text)?.groupValues?.get(1) ?: code.toString()
            throw RuntimeException("La tele respondió con error $err")
        }
        return text
    }

    fun load(ip: String, mediaUrl: String, title: String, mime: String) {
        try { soap(ip, "Stop", "") } catch (_: Exception) {}
        val cls = if (mime.startsWith("image/")) "object.item.imageItem.photo" else "object.item.videoItem"
        val flags = if (mime.startsWith("image/")) "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00900000000000000000000000000000"
        else "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        val didl = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"0\" parentID=\"-1\" restricted=\"1\"><dc:title>${esc(title)}</dc:title>" +
            "<upnp:class>$cls</upnp:class><res protocolInfo=\"http-get:*:$mime:$flags\">${esc(mediaUrl)}</res></item></DIDL-Lite>"
        soap(ip, "SetAVTransportURI", "<CurrentURI>${esc(mediaUrl)}</CurrentURI><CurrentURIMetaData>${esc(didl)}</CurrentURIMetaData>")
        var last: Exception? = null
        for (i in 0 until 6) {
            Thread.sleep(if (i == 0) 600 else 800)
            try {
                play(ip)
                return
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: RuntimeException("No se pudo reproducir")
    }

    fun play(ip: String) { soap(ip, "Play", "<Speed>1</Speed>") }
    fun pause(ip: String) { soap(ip, "Pause", "") }
    fun stop(ip: String) { soap(ip, "Stop", "") }

    fun seek(ip: String, seconds: Int) {
        val s = seconds.coerceAtLeast(0)
        val t = String.format("%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
        soap(ip, "Seek", "<Unit>REL_TIME</Unit><Target>$t</Target>")
    }

    private fun secs(t: String?): Int {
        if (t.isNullOrBlank() || t.contains("NOT")) return 0
        val p = t.substringBefore('.').split(":").mapNotNull { it.trim().toIntOrNull() }
        return p.fold(0) { acc, v -> acc * 60 + v }
    }

    fun status(ip: String): JSONObject {
        val pos = soap(ip, "GetPositionInfo", "")
        val tr = soap(ip, "GetTransportInfo", "")
        val rel = Regex("<RelTime>(.*?)</RelTime>").find(pos)?.groupValues?.get(1)
        val dur = Regex("<TrackDuration>(.*?)</TrackDuration>").find(pos)?.groupValues?.get(1)
        val st = Regex("<CurrentTransportState>(.*?)</CurrentTransportState>").find(tr)?.groupValues?.get(1) ?: ""
        return JSONObject().put("pos", secs(rel)).put("dur", secs(dur)).put("state", st)
    }
}
