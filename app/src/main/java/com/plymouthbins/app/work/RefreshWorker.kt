package com.plymouthbins.app.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.plymouthbins.app.data.AppLog
import com.plymouthbins.app.data.BinApi
import com.plymouthbins.app.data.BinBootstrap
import com.plymouthbins.app.data.BinCollection
import com.plymouthbins.app.data.Prefs
import com.plymouthbins.app.data.ScheduleCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class RefreshWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        AppLog.i("Worker: refresh started")
        return try {
            val prefs = Prefs.current(applicationContext)
            if (prefs.uprn.isBlank() || prefs.collectiveKey.isBlank()) {
                AppLog.w("Worker: UPRN/key not set, skipping refresh")
                return Result.success()
            }
            val rows = fetchSchedule(applicationContext)
            ScheduleCache.write(applicationContext, rows)
            NotificationScheduler.reschedule(applicationContext, rows, prefs)
            AppLog.i("Worker: refresh done, ${rows.size} collections")
            Result.success()
        } catch (t: Throwable) {
            AppLog.e("Worker: refresh failed", t)
            Result.retry()
        }
    }

    companion object {
        private const val CREDS_TTL_MS = 25L * 60_000L
        private const val EMPTY_THRESHOLD = 3
        private val fetchMutex = Mutex()

        suspend fun fetchSchedule(ctx: Context, forceBootstrap: Boolean = false): List<BinCollection> = withContext(Dispatchers.IO) {
            fetchMutex.withLock { fetchScheduleInner(ctx, forceBootstrap) }
        }

        private suspend fun fetchScheduleInner(ctx: Context, forceBootstrap: Boolean): List<BinCollection> {
            val prefs = Prefs.current(ctx)

            suspend fun fullBootstrap(): com.plymouthbins.app.data.BootstrapCreds {
                AppLog.i("Bootstrap: minimal WebView session capture")
                val res = withContext(Dispatchers.Main) {
                    BinBootstrap.bootstrapMinimal(ctx)
                }
                val creds = when (res) {
                    is com.plymouthbins.app.data.BootstrapResult.Success -> res.creds
                    is com.plymouthbins.app.data.BootstrapResult.Unreachable ->
                        error("council site unreachable: HTTP ${res.httpCode} ${res.reason}")
                    is com.plymouthbins.app.data.BootstrapResult.NetworkError ->
                        error("network error: ${res.description} (${res.code})")
                    com.plymouthbins.app.data.BootstrapResult.Timeout ->
                        error("bootstrap timed out")
                }
                Prefs.setSavedCreds(ctx, creds)
                // Warm session by hitting LOOKUP_COLLECTIVE_KEY. This advances the form
                // server-side state so subsequent schedule POSTs return rows, and refreshes
                // the saved key if it rotated.
                if (prefs.uprn.isNotBlank()) {
                    runCatching { BinApi.fetchCollectiveKey(creds, prefs.uprn) }
                        .onSuccess { newKey ->
                            if (newKey.isNotBlank() && newKey != prefs.collectiveKey) {
                                AppLog.i("Bootstrap warmup: collectiveKey rotated, saving")
                                Prefs.setCollectiveKey(ctx, newKey)
                            } else {
                                AppLog.i("Bootstrap warmup: collectiveKey unchanged")
                            }
                        }
                        .onFailure { AppLog.w("Bootstrap warmup: key fetch failed (${it.message})") }
                }
                return creds
            }

            var lastFailure: Throwable? = null
            suspend fun tryFetch(creds: com.plymouthbins.app.data.BootstrapCreds): BinApi.FetchResult? = try {
                // Reload key in case warmup rotated it.
                val freshPrefs = Prefs.current(ctx)
                BinApi.fetchSchedule(
                    creds, prefs.uprn, freshPrefs.collectiveKey,
                    daysAhead = prefs.daysAhead,
                    cachedRelatedUprn = freshPrefs.cachedRelatedUprn,
                )
            } catch (t: Throwable) {
                AppLog.w("API call failed (${t.message})")
                lastFailure = t
                null
            }

            val now = System.currentTimeMillis()
            val savedFresh = !forceBootstrap &&
                prefs.savedSid.isNotBlank() && prefs.savedCsrf.isNotBlank() &&
                prefs.savedCookieHeader.isNotBlank() &&
                (now - prefs.savedCredsAtMs) < CREDS_TTL_MS

            var result: BinApi.FetchResult? = null
            if (savedFresh) {
                val saved = com.plymouthbins.app.data.BootstrapCreds(
                    prefs.savedSid, prefs.savedCsrf, prefs.savedCookieHeader,
                    prefs.savedLookupContextToken,
                )
                AppLog.i("Fast path: using saved creds aged ${(now - prefs.savedCredsAtMs)/1000}s")
                val fast = tryFetch(saved)
                if (fast != null && fast.rows.isNotEmpty()) {
                    // Persist any rotated csrf/cookies from saved fetch.
                    Prefs.setSavedCreds(ctx, saved)
                    result = fast
                } else {
                    AppLog.i("Fast path empty/failed, escalating to full bootstrap")
                    Prefs.clearSavedCreds(ctx)
                }
            }
            if (result == null) {
                val fresh = fullBootstrap()
                result = tryFetch(fresh) ?: throw (lastFailure ?: IllegalStateException("Council lookup failed"))
            }

            val hasGenRecyc = result.rows.any {
                val s = it.wasteType.lowercase()
                "residual" in s || "general" in s || "recycl" in s
            }
            if (result.rows.isNotEmpty()) {
                Prefs.setLastRefreshAt(ctx, System.currentTimeMillis())
                // Cache resolved relatedUprn so future refreshes can skip the premise probe.
                if (result.relatedUprn.isNotBlank() && result.relatedUprn != prefs.cachedRelatedUprn) {
                    Prefs.setCachedRelatedUprn(ctx, result.relatedUprn)
                    AppLog.i("Cached relatedUprn=${result.relatedUprn}")
                }
                // Push new data to home-screen widgets.
                com.plymouthbins.app.data.ScheduleCache.write(ctx, result.rows)
                runCatching { com.plymouthbins.app.widget.updateWidgets(ctx) }
            }
            if (hasGenRecyc) {
                if (prefs.needsRecapture) Prefs.setNeedsRecapture(ctx, false)
                if (prefs.consecutiveEmpty != 0) Prefs.setConsecutiveEmpty(ctx, 0)
            } else if (prefs.uprn.isNotBlank()) {
                val next = prefs.consecutiveEmpty + 1
                Prefs.setConsecutiveEmpty(ctx, next)
                AppLog.w("Empty schedule fetch ($next consecutive)")
                if (next >= EMPTY_THRESHOLD && !prefs.needsRecapture) {
                    AppLog.w("$EMPTY_THRESHOLD consecutive empty fetches, flagging needs recapture")
                    Prefs.setNeedsRecapture(ctx, true)
                }
            }
            // An empty reply keeps the last known schedule and its reminders. Changing
            // address clears the cache first, so this never shows another address's bins.
            return result.rows.ifEmpty { ScheduleCache.read(ctx) }
        }
    }
}
