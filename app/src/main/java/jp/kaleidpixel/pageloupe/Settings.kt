package jp.kaleidpixel.pageloupe

import android.content.Context

object Settings {
    private const val PREFS = "pageloupe_settings"

    // Legacy key of the persisted remote-debug setting (up to
    // 0.39.0). Nothing reads it anymore; it is only removed (see
    // clearLegacyRemoteDebugKey). Never reuse this key name: a
    // stale true may still sit in the preferences of an install
    // that has not run the cleanup yet, and a future reader of
    // the same name would resurrect it.
    private const val KEY_REMOTE_DEBUG = "remote_debug"
    private const val KEY_CONSOLE_LOG_EXPORT = "console_log_export"
    private const val KEY_DEBUG_LOG = "debug_log"

    /**
     * Remote debugging (PC chrome://inspect access) is session
     * state, not a persisted preference. The owner decided on
     * 2026-11-27 that it must return to OFF at every launch
     * instead of persisting across restarts; that "launch" is
     * implemented as the process, the same unit as WebView's
     * own debugging flag. The value lives only in this
     * process-lifetime flag: a new process starts with it OFF,
     * the menu toggle turns it on for the rest of the process,
     * and nothing is written to disk, so no reader can observe
     * a stale ON. Activity recreation keeps the value; only
     * the process ending clears it. Known edge: if the system
     * keeps the process cached after its task is gone,
     * relaunching into that same process keeps the value --
     * the unit is the process, not the task.
     *
     * The effective WebView debugging flag is owned by
     * MainActivity.applyWebContentsDebugging(), the single
     * writer, which combines this flag with whether the
     * DevTools panel is open.
     */
    @Volatile private var remoteDebugValue = false

    fun remoteDebug(): Boolean = remoteDebugValue

    fun setRemoteDebug(value: Boolean) {
        remoteDebugValue = value
    }

    /**
     * Removes the legacy persisted remote-debug key (written by
     * versions up to 0.39.0) from the preferences, so an upgraded
     * install drops a stale ON at its first launch instead of
     * carrying it on disk indefinitely. Called from
     * MainActivity.onCreate. Idempotent: removing an absent key
     * changes nothing. The key is never read; this is disk
     * hygiene so no future code can resurrect the value.
     */
    fun clearLegacyRemoteDebugKey(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_REMOTE_DEBUG).apply()
    }

    /** Recording of the DevTools console log (JSON + text). Default OFF. */
    fun consoleLogRecording(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_CONSOLE_LOG_EXPORT, false)

    fun setConsoleLogRecording(ctx: Context, value: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_CONSOLE_LOG_EXPORT, value).apply()
    }

    private const val KEY_EXPORT_FOLDER_URI = "export_folder_uri"

    /**
     * The SAF tree URI of the folder the user picked as the
     * console-export destination (its PageLoupe subfolder
     * receives the files), as a string; null until the first
     * pick. The persisted URI grant is what makes later
     * exports confirmation-free (owner design, 2026-11-23).
     */
    fun exportFolderUri(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_EXPORT_FOLDER_URI, null)

    fun setExportFolderUri(ctx: Context, value: String?) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_EXPORT_FOLDER_URI, value).apply()
    }

    private const val KEY_BOOKMARK_SORT = "bookmark_sort"

    /**
     * The bookmark page's ordering, as a [BookmarkSort] name.
     * The default is title order (owner decision, 2026-11-23);
     * the page's sort picker is the only writer.
     */
    fun bookmarkSort(ctx: Context): BookmarkSort =
        BookmarkSort.fromName(
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_BOOKMARK_SORT, null),
        )

    fun setBookmarkSort(ctx: Context, value: BookmarkSort) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_BOOKMARK_SORT, value.name).apply()
    }

    /** Developer debug log output (file + logcat + diagnostic toasts). Default OFF. */
    fun debugLog(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_DEBUG_LOG, false)

    fun setDebugLog(ctx: Context, value: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_DEBUG_LOG, value).apply()
    }

    private const val KEY_CLEAR_HISTORY = "clear_cat_history"
    private const val KEY_CLEAR_COOKIES = "clear_cat_cookies"
    private const val KEY_CLEAR_CACHE = "clear_cat_cache"
    private const val KEY_CLEAR_TABS = "clear_cat_tabs"
    private const val KEY_CLEAR_SITE_SETTINGS = "clear_cat_site_settings"
    private const val KEY_CLEAR_LOGS = "clear_cat_logs"

    /** The six category selections of the clear-data page, as one snapshot. */
    data class ClearSelection(
        val history: Boolean,
        val cookies: Boolean,
        val cache: Boolean,
        val tabs: Boolean,
        val siteSettings: Boolean,
        val logs: Boolean,
    )

    /**
     * The user's clear-data selections. Every category
     * defaults to unchecked, and whatever the user toggles
     * is kept as-is for the next visit and the next launch
     * (owner decision, 2026-11-21).
     */
    fun clearSelection(ctx: Context): ClearSelection {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ClearSelection(
            history = p.getBoolean(KEY_CLEAR_HISTORY, false),
            cookies = p.getBoolean(KEY_CLEAR_COOKIES, false),
            cache = p.getBoolean(KEY_CLEAR_CACHE, false),
            tabs = p.getBoolean(KEY_CLEAR_TABS, false),
            siteSettings = p.getBoolean(KEY_CLEAR_SITE_SETTINGS, false),
            logs = p.getBoolean(KEY_CLEAR_LOGS, false),
        )
    }

    fun setClearSelection(ctx: Context, sel: ClearSelection) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CLEAR_HISTORY, sel.history)
            .putBoolean(KEY_CLEAR_COOKIES, sel.cookies)
            .putBoolean(KEY_CLEAR_CACHE, sel.cache)
            .putBoolean(KEY_CLEAR_TABS, sel.tabs)
            .putBoolean(KEY_CLEAR_SITE_SETTINGS, sel.siteSettings)
            .putBoolean(KEY_CLEAR_LOGS, sel.logs)
            .apply()
    }

    // -- Ad blocking (adblock-spec.md sections 4 and 5) ------
    //
    // The stored states AdBlockState.derive reads. Consent is
    // recorded per DISTRIBUTOR HOST (spec section 5.1): a list
    // whose host is not in the consented set is never fetched.

    private const val KEY_ADBLOCK_ON = "adblock_on"
    private const val KEY_ADBLOCK_AUTO_UPDATE = "adblock_auto_update"
    private const val KEY_ADBLOCK_CONSENT_GIVEN = "adblock_consent_given"
    private const val KEY_ADBLOCK_JOB_SPEC_VERSION = "adblock_job_spec_version"
    private const val KEY_ADBLOCK_CONSENTED_HOSTS = "adblock_consented_hosts"
    private const val KEY_ADBLOCK_ENABLED_LISTS = "adblock_enabled_lists"
    private const val KEY_ADBLOCK_EXCEPTIONS = "adblock_exceptions"
    private const val KEY_ADBLOCK_USER_LISTS = "adblock_user_lists"
    private const val KEY_ADBLOCK_USER_LIST_SEQ = "adblock_user_list_seq"

    /** The master switch. Default OFF: a device that has
     * never enabled blocking behaves exactly as before the
     * feature existed (spec section 4.1). */
    fun adBlockOn(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ADBLOCK_ON, false)

    fun setAdBlockOn(ctx: Context, value: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ADBLOCK_ON, value).apply()
    }

    /** Periodic list updates. Default ON (spec section 4.1). */
    fun adBlockAutoUpdate(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ADBLOCK_AUTO_UPDATE, true)

    fun setAdBlockAutoUpdate(ctx: Context, value: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ADBLOCK_AUTO_UPDATE, value).apply()
    }

    /**
     * Whether the section 5.1 first-enable disclosure was
     * accepted. This is a SEPARATE fact from the per-distributor
     * consent set below (review SEN-5/SEC-6): consenting to one
     * distributor from the settings page must not silently
     * stand in for the first-enable disclosure that covers the
     * whole default set. AdBlockState's `consented` reads this
     * flag, never the set's emptiness.
     */
    fun adBlockConsentGiven(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ADBLOCK_CONSENT_GIVEN, false)

    fun setAdBlockConsentGiven(ctx: Context, value: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ADBLOCK_CONSENT_GIVEN, value).apply()
    }

    /** The job-definition version the scheduler was last
     * reconciled with; a bump re-registers the job so new
     * constraints reach devices that already have it. */
    fun adBlockJobSpecVersion(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_ADBLOCK_JOB_SPEC_VERSION, 0)

    fun setAdBlockJobSpecVersion(ctx: Context, value: Int) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_ADBLOCK_JOB_SPEC_VERSION, value).apply()
    }

    /** Distributor hosts the user has consented to contact.
     * The fetch gate only: a list whose host is not in this
     * set is never fetched (spec section 5.1). */
    fun adBlockConsentedHosts(ctx: Context): Set<String> =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_ADBLOCK_CONSENTED_HOSTS, emptySet())
            ?.toSet() ?: emptySet()

    fun addAdBlockConsentedHosts(ctx: Context, hosts: Collection<String>) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val merged = (p.getStringSet(KEY_ADBLOCK_CONSENTED_HOSTS, emptySet())
            ?: emptySet()).toMutableSet()
        merged.addAll(hosts)
        p.edit().putStringSet(KEY_ADBLOCK_CONSENTED_HOSTS, merged).apply()
    }

    /**
     * The catalog/user list ids currently enabled, or null
     * when the user has never turned blocking on (the engine
     * then seeds the default set at first enable). Stored as
     * a set; MERGE ORDER is not kept here -- the engine
     * orders by catalog order (defaults, regions in catalog
     * order, extras, then user lists in addition order), per
     * spec section 4.2.
     */
    fun adBlockEnabledLists(ctx: Context): Set<String>? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!p.contains(KEY_ADBLOCK_ENABLED_LISTS)) return null
        return p.getStringSet(KEY_ADBLOCK_ENABLED_LISTS, emptySet())
            ?.toSet() ?: emptySet()
    }

    fun setAdBlockEnabledLists(ctx: Context, ids: Set<String>) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_ADBLOCK_ENABLED_LISTS, ids).apply()
    }

    /** Per-site OFF hosts (top-level host unit, spec section
     * 5.2). Cleared together with the other site settings by
     * the clear-data page. */
    fun adBlockExceptions(ctx: Context): Set<String> =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_ADBLOCK_EXCEPTIONS, emptySet())
            ?.toSet() ?: emptySet()

    fun setAdBlockException(ctx: Context, host: String, off: Boolean) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val set = (p.getStringSet(KEY_ADBLOCK_EXCEPTIONS, emptySet())
            ?: emptySet()).toMutableSet()
        if (off) set.add(host) else set.remove(host)
        p.edit().putStringSet(KEY_ADBLOCK_EXCEPTIONS, set).apply()
    }

    fun clearAdBlockExceptions(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_ADBLOCK_EXCEPTIONS).apply()
    }

    /** A user-added list (spec section 3.3: https only, at
     * most five). [id] is generated ("user-1", "user-2", ...)
     * and doubles as the blocked-header attribution. */
    data class UserList(val id: String, val name: String, val url: String)

    const val MAX_USER_LISTS = 5

    fun adBlockUserLists(ctx: Context): List<UserList> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ADBLOCK_USER_LISTS, null) ?: return emptyList()
        return raw.split('\n').mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size != 3) {
                null
            } else {
                UserList(parts[0], parts[1], parts[2])
            }
        }
    }

    /** Adds a user list; null when the cap is reached or the
     * URL is not an https URL. Adding IS the consent for that
     * distributor (spec section 3.3), so the caller records
     * the host alongside. */
    fun addAdBlockUserList(ctx: Context, name: String, url: String): UserList? {
        if (!url.startsWith("https://")) return null
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = adBlockUserLists(ctx)
        if (current.size >= MAX_USER_LISTS) return null
        val seq = p.getInt(KEY_ADBLOCK_USER_LIST_SEQ, 0) + 1
        val entry = UserList(
            id = "user-$seq",
            name = name.replace('\t', ' ').replace('\n', ' ')
                .take(64).ifBlank { url },
            url = url,
        )
        val joined = (current + entry)
            .joinToString("\n") { "${it.id}\t${it.name}\t${it.url}" }
        p.edit()
            .putInt(KEY_ADBLOCK_USER_LIST_SEQ, seq)
            .putString(KEY_ADBLOCK_USER_LISTS, joined)
            .apply()
        return entry
    }

    fun removeAdBlockUserList(ctx: Context, id: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val remaining = adBlockUserLists(ctx).filter { it.id != id }
        p.edit()
            .putString(
                KEY_ADBLOCK_USER_LISTS,
                remaining.joinToString("\n") {
                    "${it.id}\t${it.name}\t${it.url}"
                },
            )
            .apply()
    }

    // -- Secret tab lock (v0.53.0) -------------------------
    //
    // Secret tabs are protected by the device's screen lock;
    // the decisions live in SecretLockPolicy. Two facts are
    // persisted here: the user's background grace timing,
    // and the guard flag recording that secret tabs were
    // seen while the device was secure — the memory the
    // credential-disappearance wipe is judged against.

    private const val KEY_SECRET_LOCK_TIMING = "secret_lock_timing"
    private const val KEY_SECRET_GUARD_ARMED = "secret_guard_armed"

    /** The background grace before secret tabs re-lock.
     * Default IMMEDIATE (owner request, 2026-12-02: lock on
     * return from the background; the timing is selectable
     * because password-manager round trips background the
     * app too). */
    fun secretLockTiming(ctx: Context): SecretLockPolicy.Timing =
        SecretLockPolicy.Timing.fromName(
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_SECRET_LOCK_TIMING, null),
        )

    fun setSecretLockTiming(ctx: Context, value: SecretLockPolicy.Timing) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_SECRET_LOCK_TIMING, value.name).apply()
    }

    /** Whether secret tabs existed while the device was
     * secure, at the last check. Written by MainActivity's
     * credential checks (the bookkeeping rule,
     * SecretLockPolicy.guardAfterBookkeeping, and the wipe
     * judgment's explicit writes); never read anywhere
     * else. */
    fun secretGuardArmed(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SECRET_GUARD_ARMED, false)

    fun setSecretGuardArmed(ctx: Context, value: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SECRET_GUARD_ARMED, value).apply()
    }
}
