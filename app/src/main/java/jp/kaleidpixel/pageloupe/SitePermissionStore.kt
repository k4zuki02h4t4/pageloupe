package jp.kaleidpixel.pageloupe

import android.content.Context

/**
 * The persisted per-origin capture (camera / microphone)
 * decisions (owner decision, v0.54.0: site permissions are
 * remembered per origin — model B). Geolocation decisions are
 * NOT stored here: the WebView retains those itself, per
 * profile, when the prompt callback answers with retain=true,
 * and the settings page reads and clears them through the
 * default profile's GeolocationPermissions. This store holds
 * only what the WebView has no memory for.
 *
 * Keys are [PageFeaturePolicy.permissionOrigin] output — the
 * one canonical origin form both permission flows share — so
 * a record written from a capture request is the record the
 * settings page lists next to the same origin's geolocation
 * decision. Only normal tabs ever read or write here; secret
 * tabs' answers are session-only by design and never reach
 * this store (the callers enforce it, the same discipline as
 * the session file's secret handling).
 */
object SitePermissionStore {
    private const val PREFS = "site_permissions"
    private const val KEY_CAPTURE_GRANTED_PREFIX = "capture.granted."
    private const val KEY_CAPTURE_DENIED_PREFIX = "capture.denied."

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The remembered capture record for [originKey], or null
     * when the origin has no remembered answer. */
    fun captureRecord(ctx: Context, originKey: String): PageFeaturePolicy.CaptureRecord? =
        runCatching {
            val p = prefs(ctx)
            val granted = p.getStringSet(KEY_CAPTURE_GRANTED_PREFIX + originKey, null)
            val denied = p.getStringSet(KEY_CAPTURE_DENIED_PREFIX + originKey, null)
            if (granted == null && denied == null) null
            else PageFeaturePolicy.CaptureRecord(
                granted = granted?.toSet() ?: emptySet(),
                denied = denied?.toSet() ?: emptySet(),
            )
        }.getOrNull()

    /** Persist [record] for [originKey]. A record with both
     * sets empty removes the origin's keys instead, so a full
     * revocation leaves nothing behind. The write commits
     * synchronously and returns the disk outcome: these
     * writes run on user answers and erasures, where a
     * failure the caller cannot observe would leave a
     * remembered answer the user believes is gone (v0.54.0
     * review SEN-5, SEN-R2-4). The file is a few kilobytes
     * and the writes are user-action frequency, so the
     * synchronous commit costs nothing measurable. */
    fun putCaptureRecord(
        ctx: Context, originKey: String, record: PageFeaturePolicy.CaptureRecord,
    ): Boolean =
        runCatching {
            val e = prefs(ctx).edit()
            if (record.granted.isEmpty()) e.remove(KEY_CAPTURE_GRANTED_PREFIX + originKey)
            else e.putStringSet(KEY_CAPTURE_GRANTED_PREFIX + originKey, record.granted)
            if (record.denied.isEmpty()) e.remove(KEY_CAPTURE_DENIED_PREFIX + originKey)
            else e.putStringSet(KEY_CAPTURE_DENIED_PREFIX + originKey, record.denied)
            e.commit()
        }.getOrNull() == true

    /** Forget one origin's capture answers entirely (the
     * settings page's per-origin revocation). Commits and
     * reports the outcome, like [putCaptureRecord]. */
    fun revokeCapture(ctx: Context, originKey: String): Boolean =
        runCatching {
            prefs(ctx).edit()
                .remove(KEY_CAPTURE_GRANTED_PREFIX + originKey)
                .remove(KEY_CAPTURE_DENIED_PREFIX + originKey)
                .commit()
        }.getOrNull() == true

    /** Every origin key with a remembered capture answer, for
     * the settings page's list. */
    fun captureOrigins(ctx: Context): Set<String> =
        runCatching {
            prefs(ctx).all.keys.mapNotNull { key ->
                when {
                    key.startsWith(KEY_CAPTURE_GRANTED_PREFIX) ->
                        key.removePrefix(KEY_CAPTURE_GRANTED_PREFIX)
                    key.startsWith(KEY_CAPTURE_DENIED_PREFIX) ->
                        key.removePrefix(KEY_CAPTURE_DENIED_PREFIX)
                    else -> null
                }
            }.toSet()
        }.getOrDefault(emptySet())

    /** Forget every remembered capture answer (the clear-data
     * flow's site-settings category and the settings page's
     * revoke-all). The preferences file holds nothing else,
     * so clearing it wholesale is exact. Unlike the
     * interactive writes this one commits synchronously and
     * returns the outcome: an erasure the user asked for
     * must be able to say whether it happened (SEN-5). */
    fun clearAll(ctx: Context): Boolean =
        runCatching { prefs(ctx).edit().clear().commit() }.getOrNull() == true
}
