package jp.kaleidpixel.pageloupe

import android.content.Context
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import java.security.SecureRandom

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
 * Generations (v0.53.1, plan D): the secret profile runs under
 * a per-process generation name (see [SecretProfilePolicy]),
 * chosen lazily by [currentProfileName] — naming is all that
 * happens there; the profile itself is only created when a
 * WebView is assigned to it. One rule is unconditional: a name
 * whose generation has been retired, or whose profile has been
 * deleted, is never assigned again. (The CURRENT generation is
 * erased in place while its tabs are alive — that is continued
 * use of a live name, not reassignment of an erased one.)
 * When the last secret tab closes and the profile cannot be
 * deleted in place (on the target device an in-process delete
 * is always refused), the generation is retired instead: new
 * tabs land on a fresh name, and whatever the in-place clear
 * cannot reach (Service Worker registrations, Cache Storage)
 * stays behind under the retired name, unreachable from any
 * tab. A retired name whose erasure has not completed is kept
 * in [pendingErasureNames] and retried by every erasure entry
 * point ([wipeOutcome] and the clear-data flow's
 * [clearCurrentInPlaceOutcome]), so the
 * erasure does not depend on a single posted pass running. A
 * name leaves the pending set when a delete is accepted for it
 * or its in-place clear completes EVERY stage (storage, cache
 * and permissions — the stricter of the signals
 * [clearInPlaceStages] reports); a stage that did not run
 * keeps it pending for the
 * next wipe. Retiring never happens while a secret tab is
 * alive, so every live secret tab is on the current generation.
 *
 * Threading: like the WebView APIs it wraps, every entry point
 * here is main-thread only — the generation state is plain
 * unsynchronized state, and every caller is tab or activity
 * machinery on the main thread ([clearHttpCache] additionally
 * refuses to run anywhere else).
 *
 * Deletion semantics (per the ProfileStore reference):
 * [ProfileStore.deleteProfile] returns false only when the
 * profile does not exist; it THROWS IllegalStateException while
 * living WebViews use the profile or while the profile is loaded
 * in memory, and a successful delete is scheduled — the data may
 * leave the disk asynchronously. [deleteIfPossible] therefore
 * treats "false or threw" as one outcome, and callers pair it
 * with the in-place clear ([clearInPlaceStages]) as the
 * fallback. The in-place clear
 * reaches cookies and web storage through the profile's own
 * managers, and requests the HTTP cache's removal through a
 * throwaway WebView's clearCache (see [clearHttpCache]; that
 * the request reaches this profile's cache, and only it, was
 * device-verified in the v0.53.0 E2E, not an API guarantee).
 * At a fresh process start, [wipe] sweeps every secret-named
 * profile left on disk (older generations, the legacy name);
 * a name whose delete is refused there is left untouched — never
 * loaded, never cleared in place — and retried at the next
 * start, because loading it would make it undeletable for the
 * rest of the process while buying nothing: under its old name
 * it is already unreachable. Note the scope of that leftover
 * while the refusals last: not just Service Worker
 * registrations and Cache Storage, but everything the profile
 * holds, cookies and storage included.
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
     * The current generation's profile name, or null when none
     * has been chosen in this process. Pure reference: choosing
     * is [currentProfileName]'s job.
     */
    private var currentGenerationName: String? = null
    private val generationRandom = SecureRandom()

    /**
     * Names retired by [retireCurrentGeneration] whose erasure
     * has not completed: their delete was refused and the posted
     * retry pass may never have run. The erasure entry points
     * retry them (delete, then the in-place clear) so the
     * responsibility does not
     * rest on one posted pass. Process state only: at a cold
     * start the set is empty, and the start's sweep covers every
     * secret-named profile on disk anyway.
     */
    private val pendingErasureNames = linkedSetOf<String>()

    fun peekProfileName(): String? = currentGenerationName

    /**
     * The current generation's profile name, chosen on first
     * use in this process: a random suffix (128 bits, hex) under
     * the secret prefix, checked against the names already on
     * disk so a leftover profile from an earlier process can
     * never be re-adopted — reusing one would revive its residue
     * as the new generation's data. The name is deliberately NOT
     * persisted: what is on disk is enumerable, and a second
     * record of it would only be a chance to disagree. Choosing
     * a name creates no profile; that happens when a WebView is
     * assigned the name. Private: selection happens only here,
     * at first actual use (see [applyTo]); everyone else reads
     * through [peekProfileName].
     */
    private fun currentProfileName(): String {
        currentGenerationName?.let { return it }
        val existing = existingProfileNames().orEmpty()
        var candidate: String
        do {
            val bytes = ByteArray(16)
            generationRandom.nextBytes(bytes)
            candidate = SecretProfilePolicy.generationName(
                bytes.joinToString("") { "%02x".format(it) }
            )
        } while (candidate in existing)
        currentGenerationName = candidate
        DebugLog.log("tab", "secret profile generation chosen: $candidate")
        return candidate
    }

    /**
     * Retire the current generation: its name moves to
     * [pendingErasureNames] (unless the caller completes the
     * erasure itself and calls [forgetPendingErasure]) and no
     * generation is current anymore, so the next secret tab
     * chooses a fresh name. Returns the retired name, or null
     * when none was chosen. Chooses no new name — selection is
     * lazy, at first actual use — and creates no profile.
     * Callers must only retire while no secret tab is alive: a
     * live tab stays on the generation it was created with.
     */
    fun retireCurrentGeneration(reason: String): String? {
        val old = currentGenerationName ?: return null
        currentGenerationName = null
        pendingErasureNames.add(old)
        DebugLog.log("tab", "secret profile generation retired ($reason): $old")
        return old
    }

    /** Drop [name] from the pending-erasure set. Callers pass a
     * name only when its erasure is complete under the one rule
     * the whole bookkeeping uses: a delete was accepted, or the
     * in-place clear completed EVERY stage. */
    fun forgetPendingErasure(name: String) {
        pendingErasureNames.remove(name)
    }

    /**
     * Retry the erasure of every pending name: delete where
     * possible, the in-place clear where not. A name leaves the
     * set only when its erasure actually ran — a delete was
     * accepted, or the in-place clear completed every stage; a
     * stage that did not run keeps the name pending
     * for the next wipe instead of silently dropping the
     * responsibility. Returns the names this pass processed, so
     * a sweep in the same wipe does not immediately retry them.
     * Never throws.
     */
    private fun erasePendingErasures(context: Context, reason: String): Set<String> {
        if (pendingErasureNames.isEmpty()) return emptySet()
        val processed = mutableSetOf<String>()
        for (name in pendingErasureNames.toList()) {
            processed.add(name)
            if (deleteIfPossible(name, "$reason (pending)") ||
                clearInPlaceCompleted(context, name, "$reason (pending fallback)")
            ) {
                pendingErasureNames.remove(name)
            }
        }
        return processed
    }

    /** Every profile name currently on disk, or null when the
     * enumeration itself failed (callers decide what a blind
     * enumeration means for them: the collision check in
     * [currentProfileName] rests on the suffix's entropy alone,
     * and the sweep falls back to the one name it knows). */
    private fun existingProfileNames(): Set<String>? =
        try {
            ProfileStore.getInstance().getAllProfileNames().toSet()
        } catch (t: Throwable) {
            DebugLog.log(
                "tab",
                "secret profile name enumeration failed: ${t.javaClass.simpleName}"
            )
            null
        }

    /**
     * Put a freshly created secret tab's WebView on the secret
     * profile. Returns true only when the profile was actually
     * assigned; false for normal tabs, on unsupported WebViews,
     * and when the assignment failed.
     */
    fun applyTo(webView: WebView, secret: Boolean): Boolean {
        if (secret && isSupported() && currentGenerationName == null) {
            currentProfileName()
        }
        val name = SecretProfilePolicy.profileNameFor(
            secret, isSupported(), currentGenerationName
        ) ?: return false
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
     * Registers the ad-block Service Worker client on the
     * profile [webView] itself runs on: for secret tabs created
     * before the ad-block consent existed (registration is
     * consent-gated, so theirs was skipped at creation).
     * Best-effort; never creates a profile. Registering through
     * the tab's own WebView keeps this correct across generation
     * retirements — the tab's profile is whatever it was
     * assigned, not a name looked up after the fact.
     */
    fun registerAdBlockClient(webView: WebView) {
        if (!isSupported()) return
        try {
            AdBlockIntercept.registerProfile(WebViewCompat.getProfile(webView))
        } catch (t: Throwable) {
            DebugLog.log(
                "tab",
                "secret profile SW registration failed: " +
                    t.javaClass.simpleName,
            )
        }
    }

    /**
     * One attempt to delete the profile called [name] outright.
     * True when the deletion was accepted (the data may still
     * leave the disk asynchronously); false when the profile
     * does not exist, is still in use, or the call failed. Never
     * throws. Deliberately does NOT touch getProfile/
     * getOrCreateProfile first: loading the profile into memory
     * is itself one of the states deleteProfile refuses.
     */
    fun deleteIfPossible(name: String, reason: String): Boolean {
        if (!isSupported()) return false
        val started = System.nanoTime()
        var failure: String? = null
        val deleted = try {
            ProfileStore.getInstance().deleteProfile(name)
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

    /** The outcome of looking a profile up without creating it:
     * absent and unreadable must not be conflated (a failed
     * lookup means a requested clear did not run). */
    private sealed interface ProfileLookup {
        data object Absent : ProfileLookup
        data object Failed : ProfileLookup
        data class Present(val profile: Profile) : ProfileLookup
    }

    private fun lookupProfile(name: String, reason: String): ProfileLookup {
        if (!isSupported()) return ProfileLookup.Absent
        return try {
            ProfileStore.getInstance().getProfile(name)
                ?.let { ProfileLookup.Present(it) } ?: ProfileLookup.Absent
        } catch (t: Throwable) {
            DebugLog.log("tab", "secret profile lookup failed ($reason): ${t.javaClass.simpleName}")
            ProfileLookup.Failed
        }
    }

    // The two signals an erasure reports live in
    // SecretProfilePolicy.ErasureOutcome (extracted with the
    // stage model, SEN-R2-4): the framework calls stay here,
    // the completion arithmetic is pure and JVM-pinned.

    /**
     * Erase what can be erased from the CURRENT generation while
     * its profile may still be in use. The generation is not
     * retired here — callers use this while secret tabs are
     * alive on it. Retired generations awaiting erasure are
     * retried first, under the same contract as [wipeOutcome]:
     * pending names carry no live tab, so retrying them here
     * neither advances a generation nor touches the current
     * one, and [SecretProfilePolicy.ErasureOutcome.completed] covers their retries
     * too — an incomplete one is not reported as success. With
     * no generation chosen there is nothing current to erase,
     * and cacheHandled is true.
     */
    fun clearCurrentInPlaceOutcome(
        context: Context, reason: String
    ): SecretProfilePolicy.ErasureOutcome {
        erasePendingErasures(context, reason)
        val pendingDone = pendingErasureNames.isEmpty()
        val name = peekProfileName()
            ?: return SecretProfilePolicy.ErasureOutcome.ofSweep(pendingDone)
        val outcome = clearInPlaceStages(context, name, reason)
        return SecretProfilePolicy.ErasureOutcome.ofStages(pendingDone, outcome)
    }

    /**
     * Erase what can be erased from the profile called [name]
     * while it may still be in use: its cookies and web storage,
     * via the profile's own managers, its HTTP cache via
     * [clearHttpCache], and its retained geolocation decisions
     * via the profile's own GeolocationPermissions (v0.54.0).
     * Service Worker registrations and Cache Storage are NOT
     * reachable in place and survive until a delete goes
     * through (device-measured 2026-12-02 on A301SO; the same
     * measurement confirmed deleteAllData does cover
     * IndexedDB). The owner accepted that narrowed residue for
     * v0.53.0; generation retirement (v0.53.1) removes its
     * reachability instead of deleting it. The geolocation
     * stage is defence in depth: the secret flow never retains
     * a decision (its prompt answers always pass retain=false),
     * so the store it clears is expected empty — but an erasure
     * that claims completeness must not leave a permission
     * record behind on the strength of that expectation. Each
     * stage is tried independently, so one stage's failure
     * never skips the others. Never throws.
     */
    private fun clearInPlaceStages(
        context: Context,
        name: String,
        reason: String
    ): SecretProfilePolicy.InPlaceClearStages {
        return when (val lookup = lookupProfile(name, reason)) {
            ProfileLookup.Absent -> SecretProfilePolicy.InPlaceClearStages.NOTHING_TO_ERASE
            ProfileLookup.Failed -> SecretProfilePolicy.InPlaceClearStages.UNREADABLE
            is ProfileLookup.Present -> {
                val started = System.nanoTime()
                var storageCleared = false
                try {
                    lookup.profile.cookieManager.removeAllCookies(null)
                    lookup.profile.cookieManager.flush()
                    lookup.profile.webStorage.deleteAllData()
                    storageCleared = true
                } catch (t: Throwable) {
                    DebugLog.log(
                        "tab",
                        "secret profile clear failed ($reason): ${t.javaClass.simpleName}"
                    )
                }
                val cacheRequested = clearHttpCache(context, name, reason)
                var permissionsCleared = false
                try {
                    lookup.profile.geolocationPermissions.clearAll()
                    permissionsCleared = true
                } catch (t: Throwable) {
                    DebugLog.log(
                        "tab",
                        "secret profile permissions clear failed ($reason): " +
                            t.javaClass.simpleName
                    )
                }
                val ms = (System.nanoTime() - started) / 1_000_000
                DebugLog.log(
                    "tab",
                    "secret profile in-place clear ($reason): storage=$storageCleared, " +
                        "cacheRequested=$cacheRequested, permissions=$permissionsCleared, ${ms}ms",
                )
                SecretProfilePolicy.InPlaceClearStages(
                    storageCleared, cacheRequested, permissionsCleared
                )
            }
        }
    }

    /** Whether an in-place clear of [name] completed EVERY
     * stage (storage, cache and permissions); see
     * [SecretProfilePolicy.InPlaceClearStages.completed]. */
    private fun clearInPlaceCompleted(context: Context, name: String, reason: String): Boolean =
        clearInPlaceStages(context, name, reason).completed

    /**
     * Erase one retired name outright — the delete first, the
     * in-place clear as the fallback — for callers holding a
     * single retired name (the posted pass after the last secret
     * tab closed). Returns true only when the erasure completed:
     * the delete was accepted, or the in-place clear finished
     * every stage. False leaves the responsibility with the
     * caller (the pending-erasure set, retried by the erasure
     * entry points). Never throws.
     */
    fun eraseRetiredName(context: Context, name: String, reason: String): Boolean =
        deleteIfPossible(name, reason) || clearInPlaceCompleted(context, name, reason)

    /**
     * Clear only the current generation's HTTP cache, in place:
     * the entry point for flows that promised a cache clear (the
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
    fun clearCurrentCacheInPlace(context: Context, reason: String): Boolean {
        val name = peekProfileName() ?: return true
        return when (val lookup = lookupProfile(name, reason)) {
            is ProfileLookup.Present -> clearHttpCache(context, name, reason)
            ProfileLookup.Absent -> true
            ProfileLookup.Failed -> false
        }
    }

    /**
     * Clear the HTTP cache of the profile called [name]. A
     * profile has no cache manager of its own; the only public
     * reach is [WebView.clearCache], called here on a throwaway
     * WebView assigned directly to [name] — the assignment is
     * what ties the clear to that profile's cache in the WebView
     * implementation. That tie is not an API guarantee; it was
     * device-verified in the v0.53.0 E2E (2026-12-02, A301SO):
     * after an in-place clear the secret profile refetched over
     * the network (HTTP 200) while the default profile's entry
     * for the same URL only revalidated (HTTP 304). The
     * deletion it requests proceeds asynchronously inside the
     * WebView, so the log says "requested", not "cleared".
     *
     * The probe never loads anything and is destroyed again; it
     * registers no ad-block client (nothing will ever load
     * through it). Callers must have confirmed the profile
     * exists first: per the WebViewCompat reference,
     * setProfile CREATES the profile when the name is unknown,
     * so an unconfirmed call would resurrect an erased name as
     * an empty profile — the callers' lookupProfile check is
     * the only guard, and this function deliberately takes the
     * bare name so the check stays visible at the call site.
     * The profile is already loaded into memory by the caller,
     * so the probe costs no extra state. Main thread only
     * (WebView creation); any failure leaves the rest of the
     * caller's clear standing, with the next successful profile
     * delete as the backstop. Returns true only when the clear
     * was actually requested of the WebView. Never throws.
     */
    private fun clearHttpCache(context: Context, name: String, reason: String): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            DebugLog.log("tab", "secret profile cache clear skipped ($reason): not on the main thread")
            return false
        }
        var probe: WebView? = null
        var requested = false
        try {
            probe = WebView(context.applicationContext)
            WebViewCompat.setProfile(probe, name)
            probe.clearCache(true)
            requested = true
            DebugLog.log("tab", "secret profile HTTP cache clear requested ($reason)")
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
     * The full erasure for the secret profile, used when no
     * secret tab is alive: at activity create, at activity
     * finish, and by the clear-data flow with no secret tab open.
     *
     * First, any retired generations whose erasure never
     * completed are retried (see [erasePendingErasures]). Then:
     * when no generation is current in this process — a fresh
     * start, or after the previous generation was retired or
     * discarded — every secret-named profile on disk is a
     * leftover and is swept (see [sweepStaleGenerations]); the
     * return is true, there being no current generation whose
     * cache state a caller could be promised. While a generation
     * IS current (a recreation, a finish, a clear-data run),
     * that generation is erased: delete if possible — the name
     * is then discarded, never reassigned, so the asynchronous
     * deletion cannot race a recreation under the same name. If
     * the delete is refused and the in-place clear completes,
     * the name is likewise discarded: its unreachable residue's
     * delete is retried by the next cold start's sweep. Only a
     * clear that did not complete retires the name into the pending
     * set, for the next wipe to retry. The outcome's
     * [SecretProfilePolicy.ErasureOutcome.completed] covers the whole responsibility
     * of the call: the current generation's erasure AND the
     * pending retries — a retired name whose retry still did
     * not complete makes the outcome incomplete, so a caller
     * reporting success or failure (the clear-data flow) is not
     * told an incomplete erasure succeeded. Never throws.
     */
    fun wipeOutcome(context: Context, reason: String): SecretProfilePolicy.ErasureOutcome {
        if (!isSupported()) {
            return SecretProfilePolicy.ErasureOutcome(cacheHandled = true, completed = true)
        }
        val processed = erasePendingErasures(context, reason)
        val pendingDone = pendingErasureNames.isEmpty()
        val name = currentGenerationName
        if (name == null) {
            sweepStaleGenerations(reason, processed)
            return SecretProfilePolicy.ErasureOutcome.ofSweep(pendingDone)
        }
        if (deleteIfPossible(name, reason)) {
            currentGenerationName = null
            return SecretProfilePolicy.ErasureOutcome.ofSweep(pendingDone)
        }
        val outcome = clearInPlaceStages(context, name, reason)
        if (outcome.completed) {
            currentGenerationName = null
        } else {
            retireCurrentGeneration(reason)
        }
        return SecretProfilePolicy.ErasureOutcome.ofStages(pendingDone, outcome)
    }

    /** [wipeOutcome] for callers that only need the cache
     * signal: whether the profile is gone or its HTTP cache
     * clear was requested. */
    fun wipe(context: Context, reason: String): Boolean =
        wipeOutcome(context, reason).cacheHandled

    /**
     * Delete the secret-named profiles on disk that the sweep is
     * responsible for (see [SecretProfilePolicy.sweepTargets]).
     * Names in the pending set are that set's business (their
     * retry belongs to [erasePendingErasures]), as are the names
     * [exclude] carries — the ones the pending pass of this same
     * wipe just processed. A refused delete is logged and left
     * in place — deliberately NOT loaded or cleared in place:
     * loading would pin it in memory for the rest of the process,
     * and under its old name it is already unreachable. The
     * leftover count is logged so a device check can see whether
     * leftovers accumulate across starts; the log's reason says
     * which wipe ran the sweep, since a sweep runs whenever no
     * generation is current, not only at a cold start. When the
     * name enumeration itself failed, the one target knowable
     * without it — the legacy fixed name — is still tried
     * directly, as the pre-generation code did on every start.
     */
    private fun sweepStaleGenerations(reason: String, exclude: Set<String> = emptySet()) {
        val existing = existingProfileNames()
        if (existing == null) {
            deleteIfPossible(
                SecretProfilePolicy.SECRET_PROFILE_NAME, "$reason (sweep fallback)"
            )
            DebugLog.log("tab", "secret profile sweep ($reason): skipped, enumeration failed")
            return
        }
        val targets = SecretProfilePolicy.sweepTargets(existing, currentGenerationName)
            .filter { it !in pendingErasureNames && it !in exclude }
        if (targets.isEmpty()) return
        var deleted = 0
        for (name in targets) {
            if (deleteIfPossible(name, "$reason (sweep)")) deleted++
        }
        DebugLog.log(
            "tab",
            "secret profile sweep ($reason): found=${targets.size}, " +
                "deleted=$deleted, left=${targets.size - deleted}"
        )
    }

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
