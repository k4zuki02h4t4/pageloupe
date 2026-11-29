package jp.kaleidpixel.pageloupe

import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock

/**
 * The ad-block runtime (spec adblock-spec.md sections 3.5,
 * 4.1, 4.2): owns the loaded [FilterSet], the bundled
 * [PublicSuffixList], and the whole update flow -- resolve
 * the enabled lists, fetch the ones that are due (with
 * consent and interval gates), parse, guard, compile,
 * persist, swap. All heavy work runs on a single daemon
 * executor; the interception path only reads volatiles.
 *
 * Update triggers:
 * - FIRST_RUN: the first enable's initialization (the
 *   consent dialog watches [InitProgress]).
 * - MANUAL: the settings page's update button.
 * - AUTO: the periodic job.
 * - RECOMPILE: the enabled set changed (a list toggled,
 *   added, removed, or newly consented), or the stored
 *   compiled form turned out unreadable. Stored raw texts
 *   are reused; a recompile never fetches -- a list with no
 *   stored text simply contributes nothing until the next
 *   fetch trigger.
 * FIRST_RUN and MANUAL ignore per-list fetch intervals;
 * AUTO respects each list's Expires-derived interval.
 */
object AdBlockEngine {

    enum class Trigger { FIRST_RUN, MANUAL, AUTO, RECOMPILE }

    /** Live progress of a FIRST_RUN initialization. The
     * dialog only displays; this object owns the state, so a
     * dismissed dialog leaves the work running (spec 5.1). */
    class InitProgress {
        @Volatile var message: String = ""
        @Volatile var fraction: Float = 0f
        @Volatile var done: Boolean = false
        @Volatile var failed: Boolean = false
    }

    class UpdateReport(
        /** At least one list contributed rules (fresh, 304,
         * or not due) and a set was compiled and swapped. */
        val swapped: Boolean,
        val anyFailure: Boolean,
    )

    /** A list resolved from the catalog or the user's own
     * additions, in merge order. */
    class ResolvedList(
        val id: String,
        val name: String,
        val url: String,
        val license: String,
        val distributor: String,
    )

    private const val DEFAULT_INTERVAL_DAYS = 1
    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** Retry interval after a failed fetch, in place of the
     * list's Expires interval. */
    private const val FAILURE_RETRY_MS = 6L * 60 * 60 * 1000

    @Volatile private var pslCache: PublicSuffixList? = null

    /** True when the bundled PSL failed to load. The feature
     * then stays OFF (review SEC-8): without the list, the
     * parser cannot drop public-suffix rules and the party
     * decision degrades, so guessing is worse than nothing. */
    @Volatile private var pslFailed = false
    private val pslLock = Object()

    @Volatile private var currentSet: FilterSet? = null
    @Volatile private var loadStarted = false

    /** Bumped whenever the in-memory set is released (OFF).
     * A load or update that started before the release must
     * not resurrect the set afterwards (review round 2,
     * senior minor). */
    @Volatile private var setGeneration = 0

    /**
     * The interception path's whole view of the settings, as
     * one immutable snapshot (review PER-4 / SEN-12): the
     * state table's verdicts and the per-site exception set,
     * refreshed when settings change. A request then costs
     * one volatile read instead of several SharedPreferences
     * reads and set copies.
     */
    class Snapshot(
        val armed: Boolean,
        val consented: Boolean,
        val loadLists: Boolean,
        val exceptions: Set<String>,
    )

    @Volatile private var snapshot =
        Snapshot(false, false, false, emptySet())

    fun snapshot(): Snapshot = snapshot

    /** Rebuilds the snapshot from the stored settings. Called
     * at app start and after every ad-block settings change
     * (including per-site exception writes, which live in
     * MainActivity and BrowserTab's callers). */
    fun refreshSnapshot(ctx: Context) {
        val appCtx = ctx.applicationContext
        val derived = AdBlockState.derive(
            consented = Settings.adBlockConsentGiven(appCtx),
            globalOn = Settings.adBlockOn(appCtx),
            autoUpdate = Settings.adBlockAutoUpdate(appCtx),
        )
        snapshot = Snapshot(
            armed = derived.interceptArmed,
            // The consent fact itself, read from its own
            // flag (review SEN-24): siteButtonVisible happens
            // to carry the same value today, but the snapshot
            // should not depend on a UI derivation for it.
            consented = Settings.adBlockConsentGiven(appCtx),
            loadLists = derived.loadLists,
            exceptions = Settings.adBlockExceptions(appCtx),
        )
        AdBlockIntercept.installGatherCeilingHook()
        if (derived.siteButtonVisible) {
            // Consent exists: the Service Worker client may
            // be registered (it still passes everything
            // through until the snapshot arms AND a set is
            // loaded). Before consent it is never registered
            // at all (review SEN-17).
            AdBlockIntercept.registerDefaultProfile()
        }
    }

    /** The application context, captured at app start for
     * callers that receive none (the profile Service Worker
     * client). */
    @Volatile private var appCtxHolder: Context? = null

    fun appContext(): Context? = appCtxHolder

    private val updateLock = ReentrantLock()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pageloupe-adblock").apply { isDaemon = true }
    }

    // -- PSL and the loaded set --------------------------------

    fun psl(ctx: Context): PublicSuffixList {
        pslCache?.let { return it }
        synchronized(pslLock) {
            pslCache?.let { return it }
            val parsed = try {
                val bytes = ctx.assets.open("psl.bin").use { it.readBytes() }
                PublicSuffixList.parse(bytes)
            } catch (e: Exception) {
                DebugLog.log(
                    "adblock",
                    "psl load failed: ${e.javaClass.simpleName}; " +
                        "ad blocking stays off",
                )
                pslFailed = true
                PublicSuffixList.EMPTY
            }
            pslCache = parsed
            return parsed
        }
    }

    fun loadedSet(): FilterSet? = currentSet

    /** The interception gate: blocking is live only when the
     * snapshot arms it, the PSL loaded, AND a compiled set is
     * in memory. One volatile read on the request path. */
    fun isLive(): Boolean =
        snapshot.armed && !pslFailed && currentSet != null

    /** One request's decision. Callers on the interception
     * path have already excluded main frames. */
    fun decide(
        ctx: Context,
        url: String,
        pageHost: String?,
        method: String,
        accept: String?,
        userSiteOff: Boolean,
    ): AdBlockPolicy.Decision {
        val set = currentSet
            ?: return AdBlockPolicy.Decision(
                AdBlockPolicy.Verdict.ALLOW, null, null,
            )
        return AdBlockPolicy.decide(
            set, psl(ctx),
            AdBlockPolicy.BlockRequest(
                url = url,
                pageHost = pageHost,
                method = method,
                typeCandidates = AdBlockPolicy.typeCandidates(accept, url),
                userSiteOff = userSiteOff,
            ),
        )
    }

    // -- Startup -------------------------------------------------

    /** Called once from MainActivity.onCreate: loads the
     * compiled set in the background when the state table
     * says to, and reconciles the periodic job with the
     * stored states (spec section 4.1's startup check). */
    fun onAppStart(ctx: Context) {
        val appCtx = ctx.applicationContext
        appCtxHolder = appCtx
        refreshSnapshot(appCtx)
        AdBlockJobs.reconcile(appCtx)
        ensureLoaded(appCtx)
    }

    /** Called after any ad-block settings change: the job
     * registration and the interception snapshot follow the
     * state table; turning OFF releases the in-memory set
     * (spec section 4.3), turning ON loads it. */
    fun onSettingsChanged(ctx: Context) {
        val appCtx = ctx.applicationContext
        refreshSnapshot(appCtx)
        AdBlockJobs.reconcile(appCtx)
        if (!snapshot.armed) {
            // OFF (or consent withdrawn): release the set so
            // an OFF device does not carry tens of megabytes
            // of rules it is not using (review PER-7).
            currentSet = null
            loadStarted = false
            setGeneration++
        } else {
            ensureLoaded(appCtx)
        }
    }

    /**
     * Loads the compiled set into memory -- and nothing else
     * (spec sections 3.5 / 4.3: startup never fetches and
     * never parses). A missing or unreadable compiled form
     * queues a RECOMPILE, which rebuilds from the stored raw
     * texts without the network (review SEN-20: the previous
     * behavior left blocking silently off after a format
     * bump until some list happened to change). The whole
     * task is failure-contained (review SEN-22 / PER-19 /
     * SEC-25): an OOM while decoding must degrade to
     * pass-through, never to a dead process on every start.
     */
    private fun ensureLoaded(appCtx: Context) {
        if (!snapshot.loadLists || loadStarted || currentSet != null) {
            return
        }
        loadStarted = true
        val generation = setGeneration
        executor.execute {
            try {
                // Warm the PSL here so the first intercepted
                // requests do not pay the asset load (review
                // PER-14).
                psl(appCtx)
                val bytes = AdBlockStore.readCompiled(appCtx)
                val set = bytes?.let { FilterSetCodec.read(it) }
                if (set != null) {
                    if (generation == setGeneration && snapshot.armed) {
                        currentSet = set
                        DebugLog.log(
                            "adblock",
                            "loaded compiled set: ${set.ruleCount} rules",
                        )
                    }
                } else {
                    loadStarted = false
                    DebugLog.log(
                        "adblock",
                        "no usable compiled form; rebuilding " +
                            "from stored texts",
                    )
                    if (snapshot.armed) {
                        updateAsync(appCtx, Trigger.RECOMPILE, null) {}
                    }
                }
            } catch (t: Throwable) {
                loadStarted = false
                DebugLog.log(
                    "adblock",
                    "compiled load failed: ${t.javaClass.simpleName}; " +
                        "passing through",
                )
            }
        }
    }

    /** Whether a compiled set exists on disk (readable or
     * not): the enable paths use it to decide whether turning
     * ON needs the initialization flow (review SEN-23). */
    fun hasCompiledSet(ctx: Context): Boolean =
        AdBlockStore.hasCompiled(ctx.applicationContext)

    /** Whether a list's raw text is stored: settings toggles
     * use it to pick a fetch trigger over a recompile. */
    fun hasStoredRaw(ctx: Context, listId: String): Boolean =
        AdBlockStore.hasRaw(ctx.applicationContext, listId)

    private val updateQueued =
        java.util.concurrent.atomic.AtomicBoolean(false)
    private val rerunRequested =
        java.util.concurrent.atomic.AtomicBoolean(false)

    /** Runs an update on the engine executor. RECOMPILE runs
     * coalesce (review PER-20): toggles in the settings page
     * can arrive faster than a compile finishes, and the
     * enabled set is read fresh when a run starts, so a burst
     * collapses into at most one extra run. */
    fun updateAsync(
        ctx: Context,
        trigger: Trigger,
        progress: InitProgress?,
        loadIntoMemory: Boolean = true,
        onlyListIds: Set<String>? = null,
        onDone: (UpdateReport) -> Unit = {},
    ) {
        val appCtx = ctx.applicationContext
        if (trigger == Trigger.RECOMPILE) {
            // The rerun flag goes up BEFORE the CAS (review
            // SEN-41): whichever side loses the race, the
            // request is seen -- by the runner's re-check, or
            // by this caller becoming the runner.
            rerunRequested.set(true)
            if (!updateQueued.compareAndSet(false, true)) {
                onDone(UpdateReport(swapped = false, anyFailure = false))
                return
            }
            rerunRequested.set(false)
            executor.execute {
                var report = UpdateReport(swapped = false, anyFailure = false)
                var again = true
                while (again) {
                    try {
                        do {
                            rerunRequested.set(false)
                            report = update(
                                appCtx, trigger, progress,
                                loadIntoMemory = loadIntoMemory,
                                onlyListIds = onlyListIds,
                            )
                        } while (rerunRequested.get())
                    } finally {
                        updateQueued.set(false)
                    }
                    // A request that landed in the window
                    // between the loop exit and the flag
                    // release set rerunRequested while
                    // updateQueued was still true and would
                    // otherwise be lost (review SEN-29):
                    // re-acquire and run once more.
                    again = rerunRequested.get() &&
                        updateQueued.compareAndSet(false, true)
                }
                onDone(report)
            }
            return
        }
        executor.execute {
            val report = update(
                appCtx, trigger, progress,
                loadIntoMemory = loadIntoMemory,
                onlyListIds = onlyListIds,
            )
            onDone(report)
        }
    }

    // -- The update flow -----------------------------------------

    /**
     * Runs one update end to end. Blocking; the job service
     * and [updateAsync] call it off the main thread. Updates
     * serialize on a lock; an AUTO run that finds the lock
     * held skips its turn (the running update is fresher
     * anyway).
     *
     * The whole run is failure-contained (review SEN-2 /
     * SEC-1): a hostile list, a full disk, or an OOM anywhere
     * in parse / compile / persist must degrade to "update
     * failed, previous set kept", never to an uncaught
     * exception on a background thread (which ends the
     * process) or a progress dialog that never completes.
     *
     * [loadIntoMemory] is false for the periodic job
     * (review PER-17): the job maintains the on-disk form and
     * does not decode or retain a set in a process that holds
     * none. The job runs in the app process, though, so a
     * process already holding the live set still receives the
     * new one (review PER-26).
     */
    fun update(
        ctx: Context,
        trigger: Trigger,
        progress: InitProgress?,
        network: android.net.Network? = null,
        cancelled: () -> Boolean = { false },
        loadIntoMemory: Boolean = true,
        onlyListIds: Set<String>? = null,
    ): UpdateReport {
        val locked = if (trigger == Trigger.AUTO) {
            updateLock.tryLock()
        } else {
            updateLock.lock()
            true
        }
        if (!locked) return UpdateReport(swapped = false, anyFailure = false)
        try {
            return runUpdate(
                ctx, trigger, progress, network, cancelled,
                loadIntoMemory, onlyListIds,
            )
        } catch (t: Throwable) {
            DebugLog.log(
                "adblock",
                "update failed: ${t.javaClass.simpleName}",
            )
            progress?.failed = true
            progress?.done = true
            return UpdateReport(swapped = false, anyFailure = true)
        } finally {
            updateLock.unlock()
        }
    }

    /** A fetched version that passed parsing and the
     * sudden-change guard, waiting for the compiler's gates.
     * It is persisted only when the compiler accepts it too
     * (review SEN-19): text, hashes, and validators move
     * together, after every gate, or not at all. */
    private class Candidate(
        val text: String,
        val parsed: FilterListParser.Result,
        val hashes: LongArray,
        val etag: String?,
        val lastModified: String?,
    )

    /** One list's facts for one run; the planner
     * ([AdBlockUpdatePlan]) turns them into the outcome. */
    private class ListRun(
        val list: ResolvedList,
        val meta: AdBlockStore.ListMeta,
        var fetch: AdBlockUpdatePlan.Fetch =
            AdBlockUpdatePlan.Fetch.NOT_FETCHED,
        var hasStored: Boolean = false,
        var candidate: Candidate? = null,
        /** The fetched parse crossed a hard cap. */
        var overflowed: Boolean = false,
        /** The guard refused the fetched version. */
        var guardRefused: Boolean = false,
        var storedParsed: FilterListParser.Result? = null,
        /** When this run attempted a fetch. Applied to the
         * meta only when the outcome is applied, so a
         * cancelled run does not mark lists as checked
         * (review SEN-31). */
        var checkEpochMs: Long = 0,
    )

    private fun runUpdate(
        ctx: Context,
        trigger: Trigger,
        progress: InitProgress?,
        network: android.net.Network?,
        cancelled: () -> Boolean,
        loadIntoMemory: Boolean,
        onlyListIds: Set<String>?,
    ): UpdateReport {
        // An AUTO run re-derives the state table before
        // touching the network (review SEC-5): a job that
        // fires after the user turned blocking or auto-update
        // OFF does nothing.
        if (trigger == Trigger.AUTO) {
            val derived = AdBlockState.derive(
                consented = Settings.adBlockConsentGiven(ctx),
                globalOn = Settings.adBlockOn(ctx),
                autoUpdate = Settings.adBlockAutoUpdate(ctx),
            )
            if (!derived.jobRegistered) {
                return UpdateReport(swapped = false, anyFailure = false)
            }
        }
        val generation = setGeneration
        val now = System.currentTimeMillis()
        val meta = AdBlockStore.readMeta(ctx)

        // Stored data for lists that no longer exist (a
        // user list removed, a catalog entry retired) is
        // pruned here, the one place that knows the full
        // catalog (review PER-12).
        val knownIds = HashSet<String>()
        for (entry in AdBlockCatalog.ALL) knownIds.add(entry.id)
        for (user in Settings.adBlockUserLists(ctx)) knownIds.add(user.id)
        for (id in meta.lists.keys.toList()) {
            if (id !in knownIds) {
                AdBlockStore.deleteListData(ctx, id)
                meta.lists.remove(id)
            }
        }

        val lists = enabledLists(ctx)
        val consented = Settings.adBlockConsentedHosts(ctx)
        // The parser (and with it the PSL load) is created on
        // first actual parse: a 304-only day never pays for
        // it (review PER-32).
        val parser by lazy { FilterListParser(psl(ctx)) }

        // -- Fetch phase -------------------------------------
        // Each list either keeps its stored version or
        // produces a candidate. Facts only; every status is
        // decided at the end, by the planner, from THIS run's
        // facts (review SEN-1 / SEN-19).
        val runs = ArrayList<ListRun>()
        var fetchedRuleTotal = 0
        lists.forEachIndexed { index, list ->
            val listMeta = meta.lists.getOrPut(list.id) {
                AdBlockStore.ListMeta(list.id)
            }
            fun reportProgress(message: String, within: Float) {
                progress?.message = message
                progress?.fraction =
                    (index + within) / lists.size.coerceAtLeast(1)
            }
            if (list.distributor !in consented) {
                listMeta.status = AdBlockStore.ListStatus.PENDING_CONSENT
                return@forEachIndexed
            }
            val run = ListRun(list, listMeta)
            runs.add(run)
            run.hasStored = AdBlockStore.hasRaw(ctx, list.id)
            if (cancelled()) return@forEachIndexed
            val due = when (trigger) {
                Trigger.FIRST_RUN, Trigger.MANUAL -> true
                // A recompile never fetches (review PER-20):
                // a list with no stored text contributes
                // nothing until a fetch trigger runs.
                Trigger.RECOMPILE -> false
                Trigger.AUTO -> {
                    if (listMeta.status ==
                        AdBlockStore.ListStatus.FAILED &&
                        listMeta.lastFailureEpochMs > 0L
                    ) {
                        // A failed list retries after a short
                        // interval instead of waiting out its
                        // full Expires (review round 2).
                        now - listMeta.lastFailureEpochMs >=
                            FAILURE_RETRY_MS
                    } else {
                        val intervalDays = listMeta.expiresDays
                            ?: DEFAULT_INTERVAL_DAYS
                        listMeta.lastSuccessEpochMs == 0L ||
                            now - listMeta.lastCheckEpochMs >=
                            intervalDays * DAY_MS
                    }
                }
            }
            if (onlyListIds != null && list.id !in onlyListIds) {
                return@forEachIndexed
            }
            if (!due) return@forEachIndexed
            reportProgress("取得中: ${list.name}", 0f)
            run.checkEpochMs = now
            try {
                // Fetch progress is byte-based; the biggest
                // lists are ~2MB.
                val onFetchBytes: (Int) -> Unit = { bytes ->
                    reportProgress(
                        "取得中: ${list.name}",
                        (bytes / 2_000_000f).coerceIn(0f, 0.5f),
                    )
                }
                // A list known to carry active includes is
                // fetched WITHOUT validators: a 304 on the
                // root cannot vouch for the include targets
                // (spec section 3.4; review round 1, SEN-1).
                var result = AdBlockFetcher.fetch(
                    list.url,
                    if (listMeta.hasIncludes) null else listMeta.etag,
                    if (listMeta.hasIncludes) {
                        null
                    } else {
                        listMeta.lastModified
                    },
                    network = network, aborted = cancelled,
                    onBytes = onFetchBytes,
                )
                if (result.text == null && !listMeta.hasIncludesKnown) {
                    // Migration (review round 2, SEN-R2-1):
                    // meta written before hasIncludes existed
                    // reads the fact as UNKNOWN, and a 304
                    // alone can never establish it -- the
                    // list would stay on its pre-include
                    // stored version (for shell lists: zero
                    // rules) until the root file happened to
                    // change. The stored text of such a list
                    // is still the unresolved root, so scan
                    // it ONCE and settle the fact from what
                    // the scan actually found (the decision
                    // itself is the planner's pure
                    // migrationOnNotModified; a stored file
                    // that cannot be read settles nothing).
                    val stored = AdBlockStore.readRaw(ctx, list.id)
                    val storedHas = stored?.let {
                        FilterIncludeResolver.containsActiveInclude(it)
                    }
                    when (
                        AdBlockUpdatePlan.migrationOnNotModified(
                            run.hasStored, storedHas,
                        )
                    ) {
                        AdBlockUpdatePlan.MigrationAction
                            .SETTLE_AND_REFETCH -> {
                            listMeta.hasIncludes = true
                            listMeta.hasIncludesKnown = true
                            result = AdBlockFetcher.fetch(
                                list.url, null, null,
                                network = network,
                                aborted = cancelled,
                                onBytes = onFetchBytes,
                            )
                        }
                        AdBlockUpdatePlan.MigrationAction
                            .SETTLE_NO_REFETCH -> {
                            listMeta.hasIncludes = false
                            listMeta.hasIncludesKnown = true
                        }
                        AdBlockUpdatePlan.MigrationAction.NONE ->
                            Unit
                    }
                }
                // Includes are resolved BEFORE parse, guard
                // and storage, so every later stage sees the
                // one merged text (spec section 3.4). A
                // resolution failure throws and lands in the
                // same handling as a fetch failure. The
                // hasIncludes fact is re-recorded from THIS
                // root text on every successful fetch, in
                // both directions.
                val bodyText = result.text?.let { rootText ->
                    listMeta.hasIncludes =
                        FilterIncludeResolver.containsActiveInclude(
                            rootText,
                        )
                    listMeta.hasIncludesKnown = true
                    FilterIncludeResolver.resolve(
                        list.url, rootText,
                        fetchText = { target ->
                            val inc = AdBlockFetcher.fetch(
                                target, null, null,
                                network = network,
                                aborted = cancelled,
                                onBytes = onFetchBytes,
                            )
                            inc.text
                                ?: throw AdBlockFetcher.FetchException(
                                    "include fetch failed",
                                )
                        },
                    )
                }
                // A fetched body identical to the stored one
                // (the everyday case for include lists, which
                // always download in full) is a NOT_MODIFIED
                // in every way that matters: no parse, no
                // candidate, no recompile (review round 1,
                // SEN-3). The fresh validators are still
                // recorded below via the meta.
                val unchanged = bodyText != null &&
                    run.hasStored &&
                    AdBlockStore.rawLength(ctx, list.id) ==
                        FilterIncludeResolver.utf8Length(bodyText)
                            .toLong() &&
                    bodyText == AdBlockStore.readRaw(ctx, list.id)
                if (unchanged) {
                    listMeta.etag = result.etag
                    listMeta.lastModified = result.lastModified
                }
                if (bodyText != null && !unchanged) {
                    run.fetch = AdBlockUpdatePlan.Fetch.FETCHED
                    listMeta.lastFailureEpochMs = 0
                    if (fetchedRuleTotal >
                        FilterSetCompiler.MAX_TOTAL_RULES
                    ) {
                        // The cumulative budget is already
                        // spent by earlier lists: this body is
                        // not even parsed, let alone kept
                        // (review PER-18). The planner records
                        // a CAP rejection; the stored version
                        // stays in force.
                        run.overflowed = true
                        return@forEachIndexed
                    }
                    reportProgress("解析中: ${list.name}", 0.5f)
                    val parsed = parser.parse(bodyText) { lines ->
                        // Parse progress is line-based.
                        reportProgress(
                            "解析中: ${list.name}",
                            0.5f + 0.5f *
                                (lines.toFloat() / RAW_LINE_ESTIMATE)
                                    .coerceIn(0f, 1f),
                        )
                    }
                    fetchedRuleTotal += parsed.rules.size +
                        parsed.pageExceptions.size +
                        parsed.pageExceptionsImportant.size
                    if (parsed.overflowed) {
                        run.overflowed = true
                    } else {
                        // The sudden-change guard, against
                        // the stored key hashes of the version
                        // in force.
                        val previousHashes =
                            AdBlockStore.readKeyHashes(ctx, list.id)
                        val newHashes = parsed.ruleKeys
                            .map { AdBlockStore.keyHash(it) }
                        val acceptable =
                            FilterSetCompiler.updateAcceptableCounts(
                                previousCount = previousHashes?.size,
                                newCount = newHashes.size,
                                overlap = if (previousHashes != null) {
                                    AdBlockStore.overlap(
                                        previousHashes, newHashes,
                                    )
                                } else {
                                    0
                                },
                            )
                        if (acceptable) {
                            run.candidate = Candidate(
                                text = bodyText,
                                parsed = parsed,
                                hashes = newHashes.toLongArray(),
                                etag = result.etag,
                                lastModified = result.lastModified,
                            )
                        } else {
                            run.guardRefused = true
                        }
                    }
                } else {
                    run.fetch = AdBlockUpdatePlan.Fetch.NOT_MODIFIED
                    listMeta.lastFailureEpochMs = 0
                }
            } catch (e: Exception) {
                // The exception's class only, never its
                // message: a fetch exception can carry the
                // URL, and a user list's URL may carry a
                // token (review SEC-15).
                DebugLog.log(
                    "adblock",
                    "fetch failed for ${list.id}: " +
                        e.javaClass.simpleName,
                )
                run.fetch = AdBlockUpdatePlan.Fetch.FAILED
                listMeta.lastFailureEpochMs = now
                // Fall through: the stored version, if any,
                // still contributes -- a failed refresh must
                // not shrink the set.
            }
        }

        fun contributing(run: ListRun): Boolean =
            run.candidate != null || run.hasStored

        if (cancelled()) {
            AdBlockStore.writeMeta(ctx, meta)
            progress?.failed = true
            progress?.done = true
            return UpdateReport(swapped = false, anyFailure = true)
        }
        if (runs.none { contributing(it) }) {
            var anyFailure = false
            for (run in runs) {
                val outcome = planFor(run, meta)
                applyOutcome(ctx, run, outcome, now)
                anyFailure = anyFailure || outcome.failure
            }
            AdBlockStore.writeMeta(ctx, meta)
            progress?.failed = true
            progress?.done = true
            return UpdateReport(swapped = false, anyFailure = true)
        }

        // -- The cheap exit (review PER-1) -------------------
        // No candidate survived the guard, the contributing
        // set is exactly what the stored compiled form was
        // built from, and the form is there: no parse of
        // stored texts, no compile, no rewrite. This is the
        // periodic job's normal day. In a process that loads
        // the set, the exit additionally proves the form
        // READABLE; an unreadable one falls through to the
        // recompile below, which rebuilds it from the stored
        // texts (review SEN-20 / SEC-19).
        val contributingIds = runs.filter { contributing(it) }
            .map { it.list.id }.toSet()
        if (runs.none { it.candidate != null } &&
            contributingIds == meta.compiledFromIds &&
            AdBlockStore.hasCompiled(ctx)
        ) {
            var exitOk = !loadIntoMemory
            if (loadIntoMemory && currentSet == null) {
                val bytes = AdBlockStore.readCompiled(ctx)
                val set = bytes?.let { FilterSetCodec.read(it) }
                if (set != null) {
                    if (generation == setGeneration && snapshot.armed) {
                        currentSet = set
                    }
                    exitOk = true
                }
            } else if (loadIntoMemory) {
                exitOk = true
            }
            if (exitOk) {
                var anyFailure = false
                for (run in runs) {
                    val outcome = planFor(run, meta)
                    applyOutcome(ctx, run, outcome, now)
                    anyFailure = anyFailure || outcome.failure
                }
                AdBlockStore.writeMeta(ctx, meta)
                progress?.fraction = 1f
                progress?.done = true
                return UpdateReport(
                    swapped = false, anyFailure = anyFailure,
                )
            }
        }

        // -- Compile -----------------------------------------
        // The stabilization loop is a pure function
        // (AdBlockCompileLoop, review SEN-40); this side
        // supplies the slots and the compile callback, which
        // parses stored texts on first use and runs the real
        // compiler. Sizes are estimates where a parse has not
        // happened yet (the last taken count); the compiler's
        // own gates stay authoritative for the final set.
        progress?.message = "構築中"
        fun sizeOf(parsed: FilterListParser.Result): Int =
            parsed.rules.size + parsed.pageExceptions.size +
                parsed.pageExceptionsImportant.size
        fun verdictsOf(
            result: FilterSetCompiler.Result,
        ): Map<String, AdBlockUpdatePlan.Compile> {
            val out = HashMap<String, AdBlockUpdatePlan.Compile>()
            for (id in result.acceptedListIds) {
                out[id] = AdBlockUpdatePlan.Compile.ACCEPTED
            }
            for ((id, reason) in result.rejected) {
                out[id] = when (reason) {
                    FilterSetCompiler.RejectReason.SENTINEL ->
                        AdBlockUpdatePlan.Compile.REJECTED_SENTINEL
                    FilterSetCompiler.RejectReason.CAP ->
                        AdBlockUpdatePlan.Compile.REJECTED_CAP
                }
            }
            return out
        }
        val runsById = runs.associateBy { it.list.id }
        val slots = runs.filter { contributing(it) }.map { run ->
            AdBlockCompileLoop.Slot(
                id = run.list.id,
                candidateSize = run.candidate?.let { sizeOf(it.parsed) },
                storedSize = if (run.hasStored) {
                    run.storedParsed?.let { sizeOf(it) }
                        ?: run.meta.takenRules
                } else {
                    null
                },
            )
        }
        val sentinelCache =
            java.util.IdentityHashMap<FilterListParser.Result, Boolean>()
        var lastCompiled: FilterSetCompiler.Result? = null
        val loop = AdBlockCompileLoop.run(
            slots, FilterSetCompiler.MAX_TOTAL_RULES,
        ) { choices ->
            val inputs = choices.map { choice ->
                val run = runsById.getValue(choice.id)
                val parsed = if (choice.candidate) {
                    run.candidate!!.parsed
                } else if (run.storedParsed != null) {
                    run.storedParsed!!
                } else {
                    val raw = AdBlockStore.readRaw(ctx, run.list.id)
                    if (raw == null) {
                        // Vanished between the check and the
                        // read: contribute an empty parse; the
                        // finalize sees hasStored = false.
                        run.hasStored = false
                        parser.parse("")
                    } else {
                        parser.parse(raw, collectRuleKeys = false)
                            .also { run.storedParsed = it }
                    }
                }
                FilterSetCompiler.ListInput(choice.id, parsed)
            }
            val result = FilterSetCompiler.compile(
                inputs, psl(ctx), sentinelCache,
            )
            lastCompiled = result
            verdictsOf(result)
        }

        fun outcomeFor(run: ListRun): AdBlockUpdatePlan.Outcome =
            decideFor(
                run, meta,
                loop.candidateVerdicts[run.list.id]
                    ?: AdBlockUpdatePlan.Compile.NOT_COMPILED,
                loop.storedVerdicts[run.list.id]
                    ?: AdBlockUpdatePlan.Compile.NOT_COMPILED,
            )

        val finalCompiled = lastCompiled
        if (finalCompiled == null ||
            finalCompiled.acceptedListIds.isEmpty()
        ) {
            // Nothing was accepted (review SEN-28): never
            // swap in an empty set, and never overwrite a good
            // compiled form with one. The lists' statuses
            // still apply, so the settings page shows why.
            var anyFailure = false
            for (run in runs) {
                val outcome = outcomeFor(run)
                applyOutcome(ctx, run, outcome, now)
                anyFailure = anyFailure || outcome.failure
            }
            AdBlockStore.writeMeta(ctx, meta)
            progress?.failed = true
            progress?.done = true
            return UpdateReport(swapped = false, anyFailure = true)
        }

        // Encode BEFORE anything persists (review SEC-27 /
        // SEN-27): a codec refusal -- a merged-set limit the
        // per-list gates cannot see -- fails the whole update
        // with the disk untouched, instead of after the raw
        // texts and hashes have already moved.
        val bytes = FilterSetCodec.write(finalCompiled.set)
        // The compiled form lands before the raw texts and
        // hashes move (review PER-37): a write failure here
        // leaves every stored version untouched.
        AdBlockStore.writeCompiled(ctx, bytes)
        var anyFailure = false
        for (run in runs) {
            val outcome = outcomeFor(run)
            applyOutcome(ctx, run, outcome, now)
            anyFailure = anyFailure || outcome.failure
        }
        meta.compiledAtEpochMs = now
        // The cheap exit compares against the ids this run
        // DECIDED over -- cap-skipped and rejected lists
        // included (review PER-29) -- not just the inputs of
        // the last pass.
        meta.compiledFromIds = contributingIds
        meta.compiledAcceptedIds =
            finalCompiled.acceptedListIds.toSet()
        meta.droppedByCap = finalCompiled.droppedByCap
        meta.removedByBadfilter = finalCompiled.removedByBadfilter
        if (loop.passes > 1) {
            // The pass count is the measurement input for
            // the chained-cap cost question (review PER-39).
            DebugLog.log(
                "adblock",
                "compile loop passes=" + loop.passes,
            )
        }
        // Drop counts describe the set actually in force
        // (review SEN-44 / SEN-48): only the versions the
        // final pass chose AND the compiler accepted, not
        // every version that was parsed.
        meta.droppedTooBroad = loop.finalChoices
            .filter { it.id in finalCompiled.acceptedListIds }
            .sumOf { choice ->
                val run = runsById.getValue(choice.id)
                val parsed = if (choice.candidate) {
                    run.candidate?.parsed
                } else {
                    run.storedParsed
                }
                parsed?.stats?.droppedTooBroad ?: 0
            }
        AdBlockStore.writeMeta(ctx, meta)
        // Swap the live set when this process uses it (review
        // PER-26 / SEN-26): the job runs in THIS process, so a
        // process already holding the set must receive the new
        // one; a process holding none does not start holding
        // one for the job's sake.
        if (generation == setGeneration && snapshot.armed &&
            (loadIntoMemory || currentSet != null)
        ) {
            currentSet = finalCompiled.set
        }
        progress?.fraction = 1f
        progress?.done = true
        DebugLog.log(
            "adblock",
            "update done: ${finalCompiled.set.ruleCount} rules, " +
                "rejected=${finalCompiled.rejected.keys}",
        )
        return UpdateReport(swapped = true, anyFailure = anyFailure)
    }

    /** The one planner call (review SEN-40): every exit of
     * runUpdate goes through here; only the source of the
     * two compile verdicts differs. */
    private fun decideFor(
        run: ListRun,
        meta: AdBlockStore.Meta,
        fetchedCompile: AdBlockUpdatePlan.Compile,
        storedCompile: AdBlockUpdatePlan.Compile,
    ): AdBlockUpdatePlan.Outcome = AdBlockUpdatePlan.decide(
        fetch = run.fetch,
        hasStored = run.hasStored,
        overflowed = run.overflowed,
        guardAccepted = run.candidate != null ||
            (run.fetch == AdBlockUpdatePlan.Fetch.FETCHED &&
                !run.guardRefused && !run.overflowed),
        fetchedCompile = fetchedCompile,
        storedCompile = storedCompile,
        storedInForce = run.list.id in meta.compiledAcceptedIds,
    )

    /** The planner call for runs that never reached a
     * compile (the cheap exit and the failure exits): both
     * versions report NOT_COMPILED, and the stored version's
     * standing comes from the previous run's accepted set. */
    private fun planFor(
        run: ListRun,
        meta: AdBlockStore.Meta,
    ): AdBlockUpdatePlan.Outcome = decideFor(
        run, meta,
        AdBlockUpdatePlan.Compile.NOT_COMPILED,
        AdBlockUpdatePlan.Compile.NOT_COMPILED,
    )

    /** Executes one planner outcome: persists the fetched
     * version when (and only when) the plan says so, and
     * records the status. */
    private fun applyOutcome(
        ctx: Context,
        run: ListRun,
        outcome: AdBlockUpdatePlan.Outcome,
        now: Long,
    ) {
        val listMeta = run.meta
        if (run.checkEpochMs > 0) {
            listMeta.lastCheckEpochMs = run.checkEpochMs
        }
        if (outcome.persistFetched) {
            val candidate = run.candidate ?: return
            AdBlockStore.writeRaw(ctx, run.list.id, candidate.text)
            AdBlockStore.writeKeyHashes(
                ctx, run.list.id, candidate.hashes,
            )
            listMeta.etag = candidate.etag
            listMeta.lastModified = candidate.lastModified
            listMeta.lastSuccessEpochMs = now
            listMeta.expiresDays = candidate.parsed.expiresDays
                ?: listMeta.expiresDays
            listMeta.takenRules = candidate.parsed.stats.taken
            listMeta.title = candidate.parsed.title ?: listMeta.title
        }
        if (outcome.status != AdBlockUpdatePlan.Status.KEEP) {
            listMeta.status = when (outcome.status) {
                AdBlockUpdatePlan.Status.OK ->
                    AdBlockStore.ListStatus.OK
                AdBlockUpdatePlan.Status.FAILED ->
                    AdBlockStore.ListStatus.FAILED
                AdBlockUpdatePlan.Status.REJECTED_SENTINEL ->
                    AdBlockStore.ListStatus.REJECTED_SENTINEL
                AdBlockUpdatePlan.Status.REJECTED_CAP ->
                    AdBlockStore.ListStatus.REJECTED_CAP
                AdBlockUpdatePlan.Status.REJECTED_STALE ->
                    AdBlockStore.ListStatus.REJECTED_STALE
                AdBlockUpdatePlan.Status.KEEP ->
                    listMeta.status // unreachable
            }
        }
    }

    // -- List resolution ------------------------------------------

    /**
     * The enabled lists in merge order (spec section 4.2):
     * catalog order (defaults, regions, extras) first, then
     * user lists in the order they were added. When the user
     * has never chosen (no stored set), the default set --
     * the whole catalog (spec section 3.1) -- is what the
     * first enable will seed.
     */
    fun enabledLists(ctx: Context): List<ResolvedList> {
        val enabled = Settings.adBlockEnabledLists(ctx)
            ?: AdBlockCatalog.defaultSet().map { it.id }.toSet()
        val out = ArrayList<ResolvedList>()
        for (entry in AdBlockCatalog.ALL) {
            if (entry.id in enabled) {
                out.add(
                    ResolvedList(
                        entry.id, entry.name, entry.url,
                        entry.license, entry.distributor,
                    ),
                )
            }
        }
        for (user in Settings.adBlockUserLists(ctx)) {
            if (user.id in enabled) {
                out.add(
                    ResolvedList(
                        user.id, user.name, user.url,
                        license = "",
                        distributor = PageFeaturePolicy.hostOf(user.url)
                            ?: "",
                    ),
                )
            }
        }
        return out
    }

    /** Line-count scale for parse progress (the largest
     * default list is ~80k lines). */
    private const val RAW_LINE_ESTIMATE = 80_000f
}
