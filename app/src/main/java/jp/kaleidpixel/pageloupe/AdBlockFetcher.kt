package jp.kaleidpixel.pageloupe

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Fetches one filter list over plain HTTPS (spec
 * adblock-spec.md section 3.3). Deliberately NOT WebView: the
 * request must not be visible to (or blockable by) the page
 * stack, and it carries a fixed User-Agent with no device
 * model. Conditional requests use the stored ETag /
 * Last-Modified; redirects are followed only within the same
 * host (a redirect elsewhere would silently change the
 * distributor the user consented to), at most three hops.
 * Bodies are size-capped while streaming, so a hostile or
 * broken endpoint cannot exhaust memory.
 */
object AdBlockFetcher {

    class Result(
        /** Null when the server answered 304 Not Modified. */
        val text: String?,
        val etag: String?,
        val lastModified: String?,
    )

    class FetchException(message: String) : Exception(message)

    private const val MAX_BYTES = 12 * 1024 * 1024
    private const val MAX_REDIRECTS = 3
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    /** One fetch's TOTAL budget (review SEC-7): the read
     * timeout alone is per-read, so a server dripping bytes
     * could otherwise hold the update lock indefinitely. */
    private const val OVERALL_DEADLINE_MS = 60_000L
    private const val USER_AGENT = "Mozilla/5.0 (compatible; PageLoupe)"

    /**
     * GETs [url]. [onBytes] reports the running DECODED byte
     * count (the first-run dialog's progress). Throws
     * [FetchException] on any failure; the caller records it
     * and keeps the previous list. [network], when given,
     * binds the connection to that network (the job service
     * passes the network its job was started for, so a fetch
     * cannot wander onto a metered connection after Wi-Fi
     * drops; review SEC-5). [aborted] is polled while
     * streaming; true abandons the fetch.
     */
    fun fetch(
        url: String,
        etag: String?,
        lastModified: String?,
        network: android.net.Network? = null,
        aborted: () -> Boolean = { false },
        onBytes: (Int) -> Unit = {},
    ): Result {
        val deadline =
            System.nanoTime() + OVERALL_DEADLINE_MS * 1_000_000L
        var current = url
        var redirects = 0
        while (true) {
            val conn = open(current, etag, lastModified, network)
            try {
                val code = conn.responseCode
                when {
                    code == HttpURLConnection.HTTP_NOT_MODIFIED -> {
                        return Result(null, etag, lastModified)
                    }
                    code in 300..399 -> {
                        val location = conn.getHeaderField("Location")
                            ?: throw FetchException("redirect without location")
                        redirects++
                        if (redirects > MAX_REDIRECTS) {
                            throw FetchException("too many redirects")
                        }
                        val next = URL(URL(current), location)
                        if (next.protocol != "https") {
                            throw FetchException("redirect to non-https")
                        }
                        val fromHost = PageFeaturePolicy.hostOf(current)
                        val toHost = PageFeaturePolicy.hostOf(next.toString())
                        if (fromHost == null || toHost == null ||
                            fromHost != toHost
                        ) {
                            throw FetchException(
                                "redirect to a different host",
                            )
                        }
                        current = next.toString()
                    }
                    code in 200..299 -> {
                        val stream: InputStream =
                            if (conn.contentEncoding == "gzip") {
                                GZIPInputStream(conn.inputStream)
                            } else {
                                conn.inputStream
                            }
                        val bytes = readCapped(stream, deadline, aborted, onBytes)
                        return Result(
                            text = String(bytes, Charsets.UTF_8),
                            etag = conn.getHeaderField("ETag"),
                            lastModified = conn.getHeaderField("Last-Modified"),
                        )
                    }
                    else -> throw FetchException("HTTP $code")
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    /** Test seam (review SEN-25): when set, connections are
     * created through this factory instead of the URL, so
     * the fetch logic -- redirects, caps, gzip, conditional
     * requests -- is verifiable on the JVM. Production never
     * sets it, and the job's network binding bypasses it. */
    internal var connectionFactory: ((URL) -> HttpURLConnection)? = null

    private fun open(
        url: String,
        etag: String?,
        lastModified: String?,
        network: android.net.Network?,
    ): HttpURLConnection {
        val target = URL(url)
        val factory = connectionFactory
        val conn = (if (network != null) {
            network.openConnection(target)
        } else if (factory != null) {
            factory(target)
        } else {
            target.openConnection()
        }) as HttpURLConnection
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.setRequestProperty("Accept-Encoding", "gzip")
        if (etag != null) conn.setRequestProperty("If-None-Match", etag)
        if (lastModified != null) {
            conn.setRequestProperty("If-Modified-Since", lastModified)
        }
        return conn
    }

    private fun readCapped(
        stream: InputStream,
        deadlineNanos: Long,
        aborted: () -> Boolean,
        onBytes: (Int) -> Unit,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            if (aborted()) throw FetchException("fetch aborted")
            if (System.nanoTime() - deadlineNanos > 0) {
                throw FetchException("fetch exceeded its time budget")
            }
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_BYTES) {
                throw FetchException("list exceeds the size cap")
            }
            out.write(buffer, 0, read)
            onBytes(total)
        }
        return out.toByteArray()
    }
}
