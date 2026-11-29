package jp.kaleidpixel.pageloupe

import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.webkit.Profile
import java.io.ByteArrayInputStream

/**
 * Turns ad-block decisions into WebView responses and owns
 * the Service Worker interception (spec adblock-spec.md
 * section 2.1's second path). The tab path lives in
 * BrowserTab's WebViewClient; this file's clients cover the
 * requests a page's Service Worker makes, which never reach
 * the tab client.
 *
 * The Service Worker path is deliberately weaker, and the
 * spec accepts the holes: there is no tab context, so the
 * page host is unknown (party and type stay candidate sets,
 * $domain rules cannot fire) and the user's per-site
 * exceptions do NOT apply. The DevTools profile never gets a
 * client: the DevTools front-end is not a browsing page.
 */
object AdBlockIntercept {

    /** The Service Worker decision: no page context, no
     * per-site exceptions (see the class docs). A request
     * whose Accept names HTML is a document fetch -- a
     * Service Worker proxying a navigation must never see it
     * blocked (the tab path's main-frame exclusion, carried
     * over as far as this path can tell). */
    private fun evaluateSw(
        ctx: android.content.Context,
        url: String,
        method: String,
        accept: String?,
    ): AdBlockResponses.Outcome? {
        if (!AdBlockEngine.isLive()) return null
        if (accept != null && accept.contains("text/html")) return null
        val decision = AdBlockEngine.decide(
            ctx,
            url = url,
            pageHost = null,
            method = method,
            accept = accept,
            userSiteOff = false,
        )
        return AdBlockResponses.outcomeOf(decision)
    }

    // -- Registration -------------------------------------------

    /** The one client instance every profile shares. The
     * callback receives no Context, so it reads the
     * application context the engine captured at app start. */
    private val client = object : android.webkit.ServiceWorkerClient() {
        override fun shouldInterceptRequest(
            request: WebResourceRequest,
        ): WebResourceResponse? {
            // Fail open on any surprise (review SEN-12): an
            // exception here would surface as a broken page,
            // never as a diagnostic.
            return try {
                val ctx = AdBlockEngine.appContext() ?: return null
                val url = request.url?.toString() ?: return null
                val outcome = evaluateSw(
                    ctx, url, request.method ?: "GET",
                    AdBlockResponses.acceptOf(request.requestHeaders),
                ) ?: return null
                WebResourceResponse(
                    outcome.mimeType, outcome.encoding,
                    outcome.status, outcome.reason, outcome.headers,
                    ByteArrayInputStream(outcome.body),
                )
            } catch (t: Throwable) {
                DebugLog.log(
                    "adblock",
                    "SW interception failed open: " +
                        t.javaClass.simpleName,
                )
                null
            }
        }
    }

    /** Installs the gather ceiling's trip observer (review
     * SEN-39 / SEN-43): a gated debug line, installed from
     * the Android side so the policy stays Android-free.
     * Called from the engine's snapshot refresh, not buried
     * in the Service Worker registration. */
    fun installGatherCeilingHook() {
        if (AdBlockPolicy.gatherCeilingTripHook == null) {
            AdBlockPolicy.gatherCeilingTripHook = {
                DebugLog.log(
                    "adblock",
                    "gather ceiling tripped; pattern stage skipped",
                )
            }
        }
    }

    /** Registers the client on the default profile's
     * controller. Called from the engine once consent exists
     * (never before: a device that has not consented has no
     * ad-block surface at all, review SEN-17). The client
     * passes everything through until blocking is live. */
    fun registerDefaultProfile() {
        try {
            ServiceWorkerController.getInstance()
                .setServiceWorkerClient(client)
        } catch (t: Throwable) {
            DebugLog.log(
                "adblock",
                "default SW client registration failed: " +
                    t.javaClass.simpleName,
            )
        }
    }

    /** Registers the client on one profile's controller (the
     * secret profile; called when a secret tab applies it,
     * and again after the profile is recreated). In
     * androidx.webkit 1.18 the per-profile controller is the
     * framework one, so the same client instance serves.
     * Skipped until consent exists, like the default
     * profile's registration. */
    fun registerProfile(profile: Profile) {
        if (!AdBlockEngine.snapshot().consented) return
        try {
            profile.serviceWorkerController.setServiceWorkerClient(client)
        } catch (t: Throwable) {
            DebugLog.log(
                "adblock",
                "profile SW client registration failed: " +
                    t.javaClass.simpleName,
            )
        }
    }
}

/**
 * The pure half of the interception: decisions to responses,
 * header lookup. Kept free of Android types so the JVM tests
 * can pin the response shapes (status, marker header, stub
 * bodies) without a device.
 */
object AdBlockResponses {

    /** A response ready to hand to WebView. */
    class Outcome(
        val mimeType: String,
        val encoding: String?,
        val status: Int,
        val reason: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    /** The response for a decision, or null for ALLOW. BLOCK
     * is a 403 with an empty body; STUB is a 200 carrying the
     * catalog stand-in. Both carry the blocked marker header
     * with the deciding list's id (owner decision, 2026-11-29)
     * so the block is visible in DevTools' Network panel. */
    fun outcomeOf(decision: AdBlockPolicy.Decision): Outcome? {
        val listId = decision.listId
        val headers = if (listId != null) {
            mapOf("X-PageLoupe-Blocked" to listId)
        } else {
            emptyMap()
        }
        return when (decision.verdict) {
            AdBlockPolicy.Verdict.ALLOW -> null
            AdBlockPolicy.Verdict.BLOCK -> Outcome(
                mimeType = "text/plain",
                encoding = "UTF-8",
                status = 403,
                reason = "Forbidden",
                headers = headers,
                body = ByteArray(0),
            )
            AdBlockPolicy.Verdict.STUB -> {
                val kind = decision.stub ?: return null
                val binary = kind == StubKind.GIF || kind == StubKind.PNG
                Outcome(
                    mimeType = StubCatalog.contentType(kind),
                    encoding = if (binary) null else "UTF-8",
                    status = 200,
                    reason = "OK",
                    headers = headers,
                    body = StubCatalog.body(kind),
                )
            }
        }
    }

    /** The Accept header of a request, looked up
     * case-insensitively (header map key casing is the
     * sender's, not a contract). */
    fun acceptOf(headers: Map<String, String>?): String? {
        if (headers == null) return null
        for ((key, value) in headers) {
            if (key.equals("Accept", ignoreCase = true)) return value
        }
        return null
    }
}
