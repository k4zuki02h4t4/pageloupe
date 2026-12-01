package jp.kaleidpixel.pageloupe

import android.content.Context
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat

/**
 * Bridge to androidx.webkit's multi-profile API: the framework
 * calls behind [SecretProfilePolicy]'s decisions. Every entry
 * point is best-effort and never throws into tab management — if
 * the device's WebView lacks multi-profile support, secret tabs
 * simply keep sharing the default profile (the limitation
 * recorded in the design records for unsupported WebViews). A failure
 * on a SUPPORTED WebView is different: it is
 * reported to the tab's listener so the user can be told the
 * isolation is not in effect (silently degrading on a capable
 * device is not an accepted outcome).
 *
 * A WebView's profile is fixed once the WebView holds data, so
 * [applyTo] runs inside BrowserTab's WebView initializer — the
 * first touch of the WebView, before settings are even read.
 *
 * Deletion semantics (per the ProfileStore reference):
 * [ProfileStore.deleteProfile] returns false only when the
 * profile does not exist; it THROWS IllegalStateException while
 * living WebViews use the profile or while the profile is loaded
 * in memory, and a successful delete is scheduled — the data may
 * leave the disk asynchronously. [deleteIfPossible] therefore
 * treats "false or threw" as one outcome, and callers pair it
 * with [clearInPlace] as the fallback. The in-place clear
 * reaches cookies and web storage through the profile's own
 * managers, and requests the HTTP cache's removal through a
 * throwaway WebView's clearCache (see [clearHttpCache]; that
 * the request reaches this profile's cache, and only it, is
 * a device-verified item, not an API guarantee). Service
 * Worker registrations have no removal API and are treated
 * as surviving until a delete actually goes through (the
 * app-start delete in a fresh process is the backstop).
 *
 * androidx.webkit and the androidx.core it pulls in are this
 * app's only runtime library dependencies; the whole
 * dependency set — those two and the compile-only annotation
 * jars alike — is listed with provenance and hashes in
 * docs/dependencies.md.
 */
object SecretProfile {

    /**
     * Whether this device's WebView implementation offers
     * multi-profile. The probe itself lives in ProfileSupport,
     * shared with DevToolsProfile so it runs at most once.
     */
    fun isSupported(): Boolean = ProfileSupport.isSupported()

    /**
     * Put a freshly created secret tab's WebView on the secret
     * profile. Returns true only when the profile was actually
     * assigned; false for normal tabs, on unsupported WebViews,
     * and when the assignment failed.
     */
    fun applyTo(webView: WebView, secret: Boolean): Boolean {
        val name = SecretProfilePolicy.profileNameFor(secret, isSupported()) ?: return false
        return try {
            val profile = ProfileStore.getInstance().getOrCreateProfile(name)
            WebViewCompat.setProfile(webView, name)
            // Ad blocking's Service Worker path follows the
            // profile: register its client (a fresh or
            // recreated profile starts with none). Best-effort
            // inside AdBlockIntercept; a failure there never
            // fails the profile application.
            AdBlockIntercept.registerProfile(profile)
            DebugLog.log("tab", "secret profile applied")
            true
        } catch (t: Throwable) {
            // The tab stays on the default profile: degraded, not
            // broken — but the caller reports it (see class docs).
            DebugLog.log("tab", "secret profile apply failed: ${t.javaClass.simpleName}")
            false
        }
    }

    /**
     * Registers the ad-block Service Worker client for the
     * EXISTING secret profile, without touching any WebView:
     * for secret tabs created before the ad-block consent
     * existed (registration is consent-gated, so theirs was
     * skipped at creation). Best-effort; never creates the
     * profile.
     */
    fun registerAdBlockClient() {
        if (!isSupported()) return
        try {
            val profile = ProfileStore.getInstance()
                .getProfile(SecretProfilePolicy.SECRET_PROFILE_NAME)
                ?: return
            AdBlockIntercept.registerProfile(profile)
        } catch (t: Throwable) {
            DebugLog.log(
                "tab",
                "secret profile SW registration failed: " +
                    t.javaClass.simpleName,
            )
        }
    }

    /**
     * One attempt to delete the secret profile outright. True
     * when the deletion was accepted (the data may still leave
     * the disk asynchronously); false when the profile does not
     * exist, is still in use, or the call failed. Never throws.
     * Deliberately does NOT touch getProfile/getOrCreateProfile
     * first: loading the profile into memory is itself one of
     * the states deleteProfile refuses.
     */
    fun deleteIfPossible(reason: String): Boolean {
        if (!isSupported()) return false
        val started = System.nanoTime()
        var failure: String? = null
        val deleted = try {
            ProfileStore.getInstance()
                .deleteProfile(SecretProfilePolicy.SECRET_PROFILE_NAME)
        } catch (t: Throwable) {
            // The class name distinguishes "still in use / loaded"
            // (IllegalStateException) from other failures in the
            // device logs; a plain false means "does not exist".
            failure = t.javaClass.simpleName
            false
        }
        val ms = (System.nanoTime() - started) / 1_000_000
        DebugLog.log(
            "tab",
            "secret profile delete ($reason): accepted=$deleted" +
                (failure?.let { ", threw $it" } ?: "") + ", ${ms}ms"
        )
        return deleted
    }

    /** The outcome of looking the secret profile up without
     * creating it: absent and unreadable must not be conflated
     * (a failed lookup means a requested clear did not run). */
    private sealed interface ProfileLookup {
        data object Absent : ProfileLookup
        data object Failed : ProfileLookup
        data class Present(val profile: Profile) : ProfileLookup
    }

    private fun lookupProfile(reason: String): ProfileLookup {
        if (!isSupported()) return ProfileLookup.Absent
        return try {
            ProfileStore.getInstance()
                .getProfile(SecretProfilePolicy.SECRET_PROFILE_NAME)
                ?.let { ProfileLookup.Present(it) } ?: ProfileLookup.Absent
        } catch (t: Throwable) {
            DebugLog.log("tab", "secret profile lookup failed ($reason): ${t.javaClass.simpleName}")
            ProfileLookup.Failed
        }
    }

    /**
     * Erase what can be erased while the profile may still be in
     * use: its cookies and web storage, via the profile's own
     * managers, and its HTTP cache via [clearHttpCache]. Service
     * Worker registrations and Cache Storage are NOT reachable
     * in place and survive until a delete goes through
     * (device-measured 2026-12-02 on A301SO; the same measurement
     * confirmed deleteAllData does cover IndexedDB). The owner
     * accepted that narrowed residue for v0.53.0; profile
     * generation rotation (plan D, v0.53.1) removes its
     * reachability instead of deleting it. Each stage is tried
     * independently, so one stage's failure never skips the
     * others. Returns whether the HTTP cache clear was
     * requested (true when there was no profile to clear);
     * callers that promised a cache clear use it to avoid
     * claiming a clear that never ran. Never throws.
     */
    fun clearInPlace(context: Context, reason: String): Boolean {
        val lookup = lookupProfile(reason)
        if (lookup is ProfileLookup.Absent) return true
        if (lookup !is ProfileLookup.Present) return false
        val started = System.nanoTime()
        var storageCleared = false
        try {
            lookup.profile.cookieManager.removeAllCookies(null)
            lookup.profile.cookieManager.flush()
            lookup.profile.webStorage.deleteAllData()
            storageCleared = true
        } catch (t: Throwable) {
            DebugLog.log("tab", "secret profile clear failed ($reason): ${t.javaClass.simpleName}")
        }
        val cacheRequested = clearHttpCache(context, reason)
        val ms = (System.nanoTime() - started) / 1_000_000
        DebugLog.log(
            "tab",
            "secret profile in-place clear ($reason): storage=$storageCleared, " +
                "cacheRequested=$cacheRequested, ${ms}ms",
        )
        return cacheRequested
    }

    /**
     * Clear only the secret profile's HTTP cache, in place: the
     * entry point for flows that promised a cache clear (the
     * clear-data cache category) without a wider wipe. Returns
     * true when there was nothing to clear or the clear was
     * requested; false only when the clear certainly did not
     * run (the profile was unreadable, or [clearHttpCache]
     * reports why). Note that reaching the cache loads the
     * profile into memory, so a profile delete later in the
     * same process falls back to the in-place clear — on the
     * target device in-process deletes are refused regardless,
     * so this costs nothing there. Never throws.
     */
    fun clearCacheInPlace(context: Context, reason: String): Boolean =
        when (val lookup = lookupProfile(reason)) {
            is ProfileLookup.Present -> clearHttpCache(context, reason)
            ProfileLookup.Absent -> true
            ProfileLookup.Failed -> false
        }

    /**
     * Clear the secret profile's HTTP cache. A profile has no
     * cache manager of its own; the only public reach is
     * [WebView.clearCache], called here on a throwaway WebView
     * assigned to the secret profile — the assignment is what
     * ties the clear to that profile's cache in the WebView
     * implementation. That tie is not an API guarantee; it was
     * device-verified in the v0.53.0 E2E (2026-12-02, A301SO):
     * after an in-place clear the secret profile refetched over
     * the network (HTTP 200) while the default profile's entry
     * for the same URL only revalidated (HTTP 304). The
     * deletion it requests proceeds asynchronously inside the
     * WebView, so the log says "requested", not "cleared".
     *
     * The probe never loads anything and is destroyed again;
     * the profile is already loaded into memory by the caller,
     * so the probe costs no extra state. [applyTo]'s side
     * effects are safe here: its ad-block registration is
     * idempotent (the same client re-set, or nothing without
     * consent). Callers must have confirmed the profile exists
     * first — [applyTo] would otherwise recreate it. Main
     * thread only (WebView creation); any failure leaves the
     * rest of the caller's clear standing, with the next
     * successful profile delete as the backstop. Returns true
     * only when the clear was actually requested of the
     * WebView. Never throws.
     */
    private fun clearHttpCache(context: Context, reason: String): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            DebugLog.log("tab", "secret profile cache clear skipped ($reason): not on the main thread")
            return false
        }
        var probe: WebView? = null
        var requested = false
        try {
            probe = WebView(context.applicationContext)
            if (applyTo(probe, secret = true)) {
                probe.clearCache(true)
                requested = true
                DebugLog.log("tab", "secret profile HTTP cache clear requested ($reason)")
            }
        } catch (t: Throwable) {
            DebugLog.log("tab", "secret profile cache clear failed ($reason): ${t.javaClass.simpleName}")
        } finally {
            try {
                probe?.destroy()
            } catch (_: Throwable) {
            }
        }
        return requested
    }

    /**
     * Delete if possible, otherwise clear in place. Returns
     * whether the profile is gone or its HTTP cache clear was
     * requested (see [clearInPlace]); an accepted delete makes
     * the cache question moot. Never throws.
     */
    fun wipe(context: Context, reason: String): Boolean =
        deleteIfPossible(reason) || clearInPlace(context, reason)

    /**
     * The Cookie header value for a download started from
     * [webView] — the cookies of the session the page actually
     * runs in. For a tab ON the secret profile ([onSecretProfile]
     * true), the value comes from that profile's store ONLY: if
     * it cannot be read, the download goes out with NO cookies
     * rather than falling back to the default profile's session
     * (which would authenticate the secret download as the
     * normal session and mix the two profiles' cookies). For any
     * other tab — normal, or secret-but-unassigned and therefore
     * really on the default profile — the default store is the
     * correct one.
     */
    fun downloadCookie(
        webView: WebView,
        url: String,
        secret: Boolean,
        onSecretProfile: Boolean
    ): String? {
        return try {
            if (secret && onSecretProfile) {
                if (!isSupported()) {
                    null
                } else {
                    WebViewCompat.getProfile(webView).cookieManager.getCookie(url)
                }
            } else {
                android.webkit.CookieManager.getInstance().getCookie(url)
            }
        } catch (_: Throwable) {
            null
        }
    }
}
