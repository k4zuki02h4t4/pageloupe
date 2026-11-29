package tests

import jp.kaleidpixel.pageloupe.AdBlockFetcher
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPOutputStream

// JVM tests for the list fetcher (adblock-spec.md section
// 3.3; review SEN-25), through its connection-factory seam:
// conditional requests, the same-host redirect rule, gzip,
// and the streaming size cap. No real network is touched.
// Run via the runUnitTests Gradle task.

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) {
        failures++
        println("FAIL: $name")
    }
}

private class FakeConn(
    url: URL,
    private val code: Int,
    private val body: ByteArray,
    private val headers: Map<String, String>,
) : HttpURLConnection(url) {
    val requestProperties = HashMap<String, String>()

    override fun connect() {}
    override fun disconnect() {}
    override fun usingProxy(): Boolean = false
    override fun getResponseCode(): Int = code
    override fun getInputStream(): InputStream =
        ByteArrayInputStream(body)
    override fun getHeaderField(name: String): String? = headers[name]
    override fun getContentEncoding(): String? =
        headers["Content-Encoding"]
    override fun setRequestProperty(key: String, value: String) {
        requestProperties[key] = value
    }
}

private fun fetchWith(
    conns: Map<String, FakeConn>,
    url: String,
    etag: String? = null,
): AdBlockFetcher.Result {
    AdBlockFetcher.connectionFactory = { u -> conns.getValue(u.toString()) }
    try {
        return AdBlockFetcher.fetch(url, etag, null)
    } finally {
        AdBlockFetcher.connectionFactory = null
    }
}

private fun fetchFails(conns: Map<String, FakeConn>, url: String): Boolean {
    AdBlockFetcher.connectionFactory = { u -> conns.getValue(u.toString()) }
    return try {
        AdBlockFetcher.fetch(url, null, null)
        false
    } catch (e: AdBlockFetcher.FetchException) {
        true
    } finally {
        AdBlockFetcher.connectionFactory = null
    }
}

fun main() {
    val base = "https://lists.example/filter.txt"
    run {
        val conn = FakeConn(
            URL(base), 200, "||ads.example^\n".toByteArray(),
            mapOf("ETag" to "\"v1\""),
        )
        val r = fetchWith(mapOf(base to conn), base)
        check("200 returns the body", r.text == "||ads.example^\n")
        check("200 captures the ETag", r.etag == "\"v1\"")
        check(
            "the User-Agent is the fixed value",
            conn.requestProperties["User-Agent"] ==
                "Mozilla/5.0 (compatible; PageLoupe)",
        )
    }
    run {
        val conn = FakeConn(URL(base), 304, ByteArray(0), emptyMap())
        val r = fetchWith(mapOf(base to conn), base, etag = "\"v1\"")
        check("304 returns no body", r.text == null)
        check(
            "the stored ETag is sent back",
            conn.requestProperties["If-None-Match"] == "\"v1\"",
        )
    }
    run {
        val gz = ByteArrayOutputStream()
        GZIPOutputStream(gz).use { it.write("||ads.example^\n".toByteArray()) }
        val conn = FakeConn(
            URL(base), 200, gz.toByteArray(),
            mapOf("Content-Encoding" to "gzip"),
        )
        val r = fetchWith(mapOf(base to conn), base)
        check("gzip bodies are decoded", r.text == "||ads.example^\n")
    }
    run {
        val moved = "https://lists.example/new.txt"
        val first = FakeConn(
            URL(base), 301, ByteArray(0),
            mapOf("Location" to "/new.txt"),
        )
        val second = FakeConn(
            URL(moved), 200, "body".toByteArray(), emptyMap(),
        )
        val r = fetchWith(mapOf(base to first, moved to second), base)
        check("a same-host redirect is followed", r.text == "body")
    }
    run {
        val first = FakeConn(
            URL(base), 302, ByteArray(0),
            mapOf("Location" to "https://other.example/filter.txt"),
        )
        check(
            "a cross-host redirect is refused",
            fetchFails(mapOf(base to first), base),
        )
    }
    run {
        val big = ByteArray(12 * 1024 * 1024 + 1) { 'a'.code.toByte() }
        val conn = FakeConn(URL(base), 200, big, emptyMap())
        check("an over-cap body is refused", fetchFails(mapOf(base to conn), base))
    }
    run {
        val conn = FakeConn(URL(base), 500, ByteArray(0), emptyMap())
        check("an HTTP error is a failure", fetchFails(mapOf(base to conn), base))
    }

    if (failures > 0) {
        println("AdBlockFetcherTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("AdBlockFetcherTest: all $checks checks passed")
}
