package com.am.kuaicun.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

object Ua {
    const val DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    const val MOBILE =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
}

class ParseException(message: String) : Exception(message)

data class HttpResult(
    val status: Int,
    val body: ByteArray,
    val finalUrl: String,
    val headers: Map<String, List<String>>,
) {
    val text: String get() = String(body, Charsets.UTF_8)
}

fun Map<String, List<String>>.firstValue(name: String): String? =
    entries.firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull()

fun cookieMap(headers: Map<String, List<String>>): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for ((k, vs) in headers) {
        if (!k.equals("set-cookie", true)) continue
        for (v in vs) {
            val part = v.substringBefore(';')
            val i = part.indexOf('=')
            if (i > 0) out[part.substring(0, i).trim()] = part.substring(i + 1).trim()
        }
    }
    return out
}

object Http {
    fun request(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 25000,
        followRedirects: Boolean = true,
        maxRedirects: Int = 10,
    ): HttpResult {
        var cur = url
        var via = 0
        while (true) {
            val conn = try {
                URL(cur).openConnection() as HttpURLConnection
            } catch (e: Exception) {
                return HttpResult(-1, ("ERR $e").toByteArray(), cur, emptyMap())
            }
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("Accept-Encoding", "identity")
                for ((k, v) in headers) conn.setRequestProperty(k, v)
                val code = conn.responseCode
                val hdrs = conn.headerFields
                    .filterKeys { it != null }
                    .mapKeys { it.key.lowercase() }
                    .mapValues { it.value.toList() }
                if (code in 300..399 && code != 304 && followRedirects && via < maxRedirects) {
                    val loc = conn.getHeaderField("Location")
                    if (!loc.isNullOrEmpty()) {
                        val next = try {
                            URL(URL(cur), loc).toString()
                        } catch (e: Exception) {
                            loc
                        }
                        conn.disconnect()
                        cur = next
                        via++
                        continue
                    }
                }
                val stream: InputStream? = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.use { readAll(it) } ?: ByteArray(0)
                return HttpResult(code, body, cur, hdrs)
            } catch (e: Exception) {
                return HttpResult(-1, ("ERR $e").toByteArray(), cur, emptyMap())
            } finally {
                try {
                    conn.disconnect()
                } catch (_: Exception) {
                }
            }
        }
    }

    /** 下载用：返回已连接（状态码 200）的 HttpURLConnection，失败抛异常 */
    fun open(url: String, headers: Map<String, String>, timeoutMs: Int = 30000): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Accept-Encoding", "identity")
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        conn.connect()
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            throw java.io.IOException("HTTP $code")
        }
        return conn
    }

    private fun readAll(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}