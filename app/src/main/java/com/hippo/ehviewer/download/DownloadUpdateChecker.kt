/*
 * Copyright 2026 EhViewer
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.hippo.ehviewer.download

import android.content.Context
import android.content.SharedPreferences
import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhRequestBuilder
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.notification.EhAlertNotifier
import com.hippo.util.runSuspendCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.Dispatcher
import okhttp3.coroutines.executeAsync
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Checks downloaded galleries for newer versions serially with rate-limit protection
 * using lightweight HTML matching on `<div id="gnd">`, and persists which ones are outdated
 * so the download list can filter by "has update" without re-checking every time.
 */
object DownloadUpdateChecker {
    private const val PREF_NAME = "download_update_checker"
    private const val KEY_OUTDATED_GIDS = "outdated_gids"
    private const val KEY_HAS_CHECKED = "has_checked"

    // Serial requests with pacing and cooldown to avoid triggering IP bans
    private const val CONCURRENCY = 1
    private const val BASE_INTERVAL_MS = 1500L
    private const val JITTER_MS = 1000L
    private const val COOLDOWN_EVERY = 20
    private const val COOLDOWN_MIN_MS = 5000L
    private const val COOLDOWN_MAX_MS = 8000L
    private const val UPGRADE_EXTRA_DELAY_MS = 1500L
    private const val FAILURE_BACKOFF_BASE_MS = 5000L
    private const val MAX_CONSECUTIVE_FAILURES = 5
    private const val SAVE_INTERVAL = 10

    private const val GND_MARKER = "id=\"gnd\""
    private val PATTERN_GALLERY_LINK = Regex("""/g/(\d+)/([0-9a-f]+)/""")

    private val checkOkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = CONCURRENCY * 2
            maxRequestsPerHost = CONCURRENCY
        }
        EhApplication.nonCacheOkHttpClient.newBuilder()
            .dispatcher(dispatcher)
            .build()
    }

    private val lock = Any()
    private var outdated: MutableSet<Long>? = null
    private var hasChecked = false
    private val latestToOldGid = ConcurrentHashMap<Long, Long>()

    class Result(
        val total: Int,
        val checked: Int,
        val found: Int,
        val failed: Int,
        /** oldGid -> (latestGid, latestToken) for galleries that have a newer version */
        val latestVersions: Map<Long, Pair<Long, String>> = emptyMap(),
        val rateLimited: Boolean = false,
    )

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun ensureLoaded(context: Context): MutableSet<Long> = synchronized(lock) {
        outdated ?: run {
            val p = prefs(context)
            hasChecked = p.getBoolean(KEY_HAS_CHECKED, false)
            val set = p.getStringSet(KEY_OUTDATED_GIDS, null)
                ?.mapNotNullTo(HashSet()) { it.toLongOrNull() }
                ?: HashSet()
            outdated = set
            set
        }
    }

    private fun save(context: Context) {
        val snapshot = synchronized(lock) { outdated?.map { it.toString() }?.toSet() ?: emptySet() }
        prefs(context).edit()
            .putStringSet(KEY_OUTDATED_GIDS, snapshot)
            .putBoolean(KEY_HAS_CHECKED, hasChecked)
            .apply()
    }

    /** Whether a check has ever been run (so there is a previous result to show). */
    fun hasResult(context: Context): Boolean {
        ensureLoaded(context)
        return synchronized(lock) { hasChecked }
    }

    /** Snapshot of gids known to have a newer version. */
    fun outdatedGids(context: Context): Set<Long> {
        val set = ensureLoaded(context)
        return synchronized(lock) { HashSet(set) }
    }

    /** O(1) check whether [gid] is persisted as having a newer version. */
    fun isOutdated(context: Context, gid: Long): Boolean {
        val set = ensureLoaded(context)
        return synchronized(lock) { set.contains(gid) }
    }

    fun removeOutdated(context: Context, gid: Long) {
        latestToOldGid.entries.removeIf { it.value == gid }
        val set = ensureLoaded(context)
        val removed = synchronized(lock) { set.remove(gid) }
        if (removed) {
            save(context)
        }
    }

    fun findOutdatedGidForLatest(latestGid: Long): Long? = latestToOldGid[latestGid]

    /**
     * Check every gallery in [infos] serially with throttling and backoff. Results are saved
     * incrementally, so a cancelled or rate-limited check keeps what has been found so far.
     *
     * If [onFoundUpdate] is provided, it is invoked immediately as each outdated gallery is
     * discovered.
     */
    suspend fun check(
        context: Context,
        infos: List<GalleryInfo>,
        onFoundUpdate: (suspend (oldGid: Long, latestGid: Long, latestToken: String) -> Unit)? = null,
        onProgress: suspend (checked: Int, total: Int, found: Int) -> Unit,
    ): Result {
        val set = ensureLoaded(context)
        val total = infos.size
        val checked = AtomicInteger(0)
        val found = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val rateLimited = AtomicBoolean(false)
        val latestVersions = ConcurrentHashMap<Long, Pair<Long, String>>()
        var consecutiveFailures = 0

        try {
            onProgress(0, total, 0)
            if (total > 0) {
                val referer = EhUrl.referer
                for ((index, info) in infos.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    if (rateLimited.get()) {
                        break
                    }

                    if (index > 0) {
                        val baseDelay = maxOf(BASE_INTERVAL_MS, Settings.downloadDelay.toLong())
                        val jitter = Random.nextLong(JITTER_MS + 1)
                        delay(baseDelay + jitter)
                        if (index % COOLDOWN_EVERY == 0) {
                            delay(Random.nextLong(COOLDOWN_MIN_MS, COOLDOWN_MAX_MS + 1))
                        }
                    }

                    currentCoroutineContext().ensureActive()
                    val token = info.token
                    if (token.isNullOrEmpty()) {
                        failed.incrementAndGet()
                    } else {
                        when (val checkOutcome = checkSingle(info.gid, token, referer, rateLimited)) {
                            is SingleOutcome.HasUpdate -> {
                                consecutiveFailures = 0
                                synchronized(lock) { set.add(info.gid) }
                                latestVersions[info.gid] = checkOutcome.latestGid to checkOutcome.latestToken
                                latestToOldGid[checkOutcome.latestGid] = info.gid
                                found.incrementAndGet()
                                onFoundUpdate?.invoke(info.gid, checkOutcome.latestGid, checkOutcome.latestToken)
                                if (onFoundUpdate != null) {
                                    delay(UPGRADE_EXTRA_DELAY_MS)
                                }
                            }

                            SingleOutcome.UpToDate -> {
                                consecutiveFailures = 0
                                synchronized(lock) { set.remove(info.gid) }
                            }

                            SingleOutcome.Failed -> {
                                failed.incrementAndGet()
                                if (rateLimited.get()) {
                                    val c = checked.incrementAndGet()
                                    onProgress(c, total, found.get())
                                    break
                                }
                                consecutiveFailures++
                                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                                    rateLimited.set(true)
                                    val c = checked.incrementAndGet()
                                    onProgress(c, total, found.get())
                                    break
                                }
                                val backoffMs = FAILURE_BACKOFF_BASE_MS * (1L shl (consecutiveFailures - 1).coerceAtMost(2))
                                delay(backoffMs)
                            }
                        }
                    }

                    val c = checked.incrementAndGet()
                    onProgress(c, total, found.get())
                    if (c % SAVE_INTERVAL == 0) {
                        save(context)
                    }
                }
            }
        } finally {
            synchronized(lock) { hasChecked = true }
            save(context)
        }
        return Result(total, checked.get(), found.get(), failed.get(), latestVersions, rateLimited.get())
    }

    private sealed interface SingleOutcome {
        data class HasUpdate(val latestGid: Long, val latestToken: String) : SingleOutcome
        data object UpToDate : SingleOutcome
        data object Failed : SingleOutcome
    }

    private suspend fun checkSingle(
        gid: Long,
        token: String,
        referer: String,
        rateLimited: AtomicBoolean,
    ): SingleOutcome {
        val url = EhUrl.getGalleryDetailUrl(gid, token, 0, false)
        val request = EhRequestBuilder(url, referer).build()
        return runSuspendCatching {
            checkOkHttpClient.newCall(request).executeAsync().use { response ->
                if (response.code == 429 || response.code == 503) {
                    rateLimited.set(true)
                    if (response.code == 429) EhAlertNotifier.notifyIpBanned(null)
                    return@use SingleOutcome.Failed
                }
                val body = response.body.string()
                if (!response.isSuccessful) {
                    return@use SingleOutcome.Failed
                }
                if (body.contains("Your IP address has been temporarily banned", ignoreCase = true) ||
                    body.contains("excessive pageloads", ignoreCase = true) ||
                    (body.isEmpty() && !EhUtils.isExHentai)
                ) {
                    rateLimited.set(true)
                    if (body.isNotEmpty()) EhAlertNotifier.notifyIpBanned(body)
                    return@use SingleOutcome.Failed
                }
                val gndIndex = body.indexOf(GND_MARKER)
                if (gndIndex < 0) {
                    // Valid gallery page without <div id="gnd"> means no newer versions
                    return@use if (body.contains("id=\"gd1\"") || body.contains("id=\"gn\"")) {
                        SingleOutcome.UpToDate
                    } else {
                        SingleOutcome.Failed
                    }
                }
                val endIndex = body.indexOf("</div>", gndIndex)
                val gndSection = if (endIndex > gndIndex) {
                    body.substring(gndIndex, endIndex)
                } else {
                    body.substring(gndIndex)
                }
                var latest: Pair<Long, String>? = null
                for (match in PATTERN_GALLERY_LINK.findAll(gndSection)) {
                    val newGid = match.groupValues[1].toLongOrNull() ?: continue
                    val newToken = match.groupValues[2]
                    if (newGid != gid) {
                        latest = newGid to newToken
                    }
                }
                if (latest != null) {
                    SingleOutcome.HasUpdate(latest.first, latest.second)
                } else {
                    SingleOutcome.UpToDate
                }
            }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            e.printStackTrace()
            SingleOutcome.Failed
        }
    }
}
