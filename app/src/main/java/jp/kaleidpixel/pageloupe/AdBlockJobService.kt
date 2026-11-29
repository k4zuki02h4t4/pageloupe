package jp.kaleidpixel.pageloupe

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * The periodic list update (spec adblock-spec.md section
 * 4.1): a JobScheduler job with a 24-hour period, running
 * only on unmetered networks while the device is idle and
 * the battery is not low (the owner's decision: automatic
 * updates never touch a metered connection and never compete
 * with browsing; manual updates and the first fetch may use
 * any network). The job exists exactly while AdBlockState
 * says it should -- consent given, blocking ON, auto-update
 * ON -- and [AdBlockJobs.reconcile] is called at startup and
 * on every relevant settings change to keep that true.
 */
class AdBlockJobService : JobService() {

    /** Set by onStopJob; the update polls it between lists
     * and inside fetches, so a stopped job actually stops
     * (review SEC-5) instead of running to completion on a
     * network the system has already taken away. */
    @Volatile private var stopRequested = false

    override fun onStartJob(params: JobParameters): Boolean {
        val appCtx = applicationContext
        stopRequested = false
        Thread({
            try {
                AdBlockEngine.update(
                    appCtx, AdBlockEngine.Trigger.AUTO, null,
                    network = params.network,
                    cancelled = { stopRequested },
                    // The job's process maintains the disk
                    // form only; it never retains the set
                    // (review PER-17).
                    loadIntoMemory = false,
                )
            } finally {
                jobFinished(params, false)
            }
        }, "pageloupe-adblock-job").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stopRequested = true
        // Ask for a retry: the update is idempotent and the
        // next run re-checks every gate anyway.
        return true
    }
}

object AdBlockJobs {

    private const val JOB_ID = 9401
    private const val PERIOD_MS = 24L * 60 * 60 * 1000

    /** The current job definition's version. Bump when the
     * constraints change: reconcile re-registers jobs whose
     * stored version is older, so a definition change reaches
     * devices that already have the job (review PER-14). */
    private const val JOB_SPEC_VERSION = 2

    /** Registers or cancels the periodic job so the system
     * state matches AdBlockState's table. */
    fun reconcile(ctx: Context) {
        val derived = AdBlockState.derive(
            consented = Settings.adBlockConsentGiven(ctx),
            globalOn = Settings.adBlockOn(ctx),
            autoUpdate = Settings.adBlockAutoUpdate(ctx),
        )
        val scheduler = ctx.getSystemService(JobScheduler::class.java)
            ?: return
        val pending = scheduler.getPendingJob(JOB_ID)
        if (derived.jobRegistered) {
            if (pending == null ||
                Settings.adBlockJobSpecVersion(ctx) != JOB_SPEC_VERSION
            ) {
                val info = JobInfo.Builder(
                    JOB_ID,
                    ComponentName(ctx, AdBlockJobService::class.java),
                )
                    .setPeriodic(PERIOD_MS)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setRequiresDeviceIdle(true)
                    .setRequiresBatteryNotLow(true)
                    .setPersisted(true)
                    .build()
                scheduler.schedule(info)
                Settings.setAdBlockJobSpecVersion(ctx, JOB_SPEC_VERSION)
                DebugLog.log("adblock", "update job scheduled")
            }
        } else {
            if (pending != null) {
                scheduler.cancel(JOB_ID)
                DebugLog.log("adblock", "update job cancelled")
            }
        }
    }
}
