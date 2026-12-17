package com.nugget.aegis

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Tiny JSON-over-HTTP client. All calls are blocking — run them off the main thread. */
object Net {
    private val BASE = BuildConfig.BASE_URL

    private fun req(path: String, method: String, body: JSONObject?, token: String?): JSONObject {
        val c = URL(BASE + path).openConnection() as HttpURLConnection
        return try {
            c.requestMethod = method
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.setRequestProperty("Accept", "application/json")
            if (token != null) c.setRequestProperty("x-device-token", token)
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: "{}"
            val obj = try { JSONObject(text) } catch (e: Exception) { JSONObject() }
            obj.put("_status", code)
        } catch (e: Exception) {
            JSONObject().put("_status", -1).put("error", e.message ?: "network error")
        } finally {
            c.disconnect()
        }
    }

    fun register(name: String): JSONObject =
        req("/api/pair", "POST",
            JSONObject().put("action", "register").put("name", name).put("platform", "android"),
            null)

    fun poll(token: String): JSONObject = req("/api/device/poll", "GET", null, token)

    fun report(token: String, day: String, items: JSONArray, consumed: JSONArray): JSONObject =
        req("/api/device/report", "POST",
            JSONObject().put("day", day).put("items", items).put("consumed", consumed),
            token)

    fun requestTime(token: String, pkg: String?, label: String?, minutes: Int): JSONObject =
        req("/api/request", "POST",
            JSONObject().put("package_name", pkg).put("app_label", label)
                .put("minutes", minutes).put("reason", "Requested from the phone"),
            token)
}
