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

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhRequestBuilder
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.notification.EhAlertNotifier
import com.hippo.ehviewer.ui.MainActivity
import com.hippo.util.runSuspendCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
 * using lightweight HTML matching on `<div id="gnd">`.
 *
 * Enhancements:
 * - Incremental & resumable: persists per-gid check timestamps so galleries checked within
 *   [RECENT_CHECK_TTL_MS] are skipped automatically (resuming where a previous run stopped).
 * - Smart priority ordering: checks likely-updating collections (date/version/ongoing/pixiv/fanbox)
 *   and newer galleries first.
 * - Background execution & notification progress bar support via [backgroundScope].
 */
object DownloadUpdateChecker {
    private const val PREF_NAME = "download_update_checker"
    private const val KEY_OUTDATED_GIDS = "outdated_gids"
    private const val KEY_HAS_CHECKED = "has_checked"
    private const val KEY_LAST_CHECKED_TIMES = "last_checked_times"

    private const val NOTIFICATION_ID_PROGRESS = 103
    private const val RECENT_CHECK_TTL_MS = 7L * 24L * 60L * 60L * 1000L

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
    private val PATTERN_LIKELY_UPDATING = Regex(
        """(?:\b(?:ongoing|pixiv|fanbox|patreon|fantia|gumroad|skeb|ver\.?\s*\d|v\d+(?:\.\d+)+)\b|\d{1,2}[./\-]\d{1,2}\s*[~\-–—～至到]\s*\d{1,2}[./\-]\d{1,2}|合集|更新|连载|連載|图包|圖包|作品集)""",
        RegexOption.IGNORE_CASE,
    )

    val backgroundScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    var activeJob: Job? = null

    fun isRunning(): Boolean = activeJob?.isActive == true

    fun cancelActiveJob(context: Context) {
        activeJob?.cancel()
        activeJob = null
        cancelNotification(context)
    }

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
    private var lastCheckedMap: MutableMap<Long, Long>? = null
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
        val skippedRecent: Int = 0,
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
            val times = HashMap<Long, Long>()
            p.getStringSet(KEY_LAST_CHECKED_TIMES, null)?.forEach { entry ->
                val sep = entry.indexOf(':')
                if (sep > 0) {
                    val gid = entry.substring(0, sep).toLongOrNull()
                    val ts = entry.substring(sep + 1).toLongOrNull()
                    if (gid != null && ts != null) {
                        times[gid] = ts
                    }
                }
            }
            outdated = set
            lastCheckedMap = times
            set
        }
    }

    private fun save(context: Context) {
        val (snapshot, timeSnapshot) = synchronized(lock) {
            val s = outdated?.map { it.toString() }?.toSet() ?: emptySet()
            val cutoff = System.currentTimeMillis() - RECENT_CHECK_TTL_MS * 2
            val t = lastCheckedMap
                ?.entries
                ?.filter { it.value >= cutoff }
                ?.map { "${it.key}:${it.value}" }
                ?.toSet()
                ?: emptySet()
            s to t
        }
        prefs(context).edit()
            .putStringSet(KEY_OUTDATED_GIDS, snapshot)
            .putStringSet(KEY_LAST_CHECKED_TIMES, timeSnapshot)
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
        val removed = synchronized(lock) {
            lastCheckedMap?.remove(gid)
            set.remove(gid)
        }
        if (removed) {
            save(context)
        }
    }

    fun findOutdatedGidForLatest(latestGid: Long): Long? = latestToOldGid[latestGid]

    private fun canPostNotifications(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun ensureProgressChannel(context: Context): String {
        val channelId = "${context.packageName}.update_check"
        val manager = NotificationManagerCompat.from(context)
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(channelId, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(context.getString(R.string.download_update_channel_name))
                .build(),
        )
        return channelId
    }

    fun showProgressNotification(
        context: Context,
        title: String,
        checked: Int,
        total: Int,
        found: Int,
    ) {
        val appContext = context.applicationContext
        if (!canPostNotifications(appContext)) return
        val channelId = ensureProgressChannel(appContext)
        val contentIntent = PendingIntent.getActivity(
            appContext,
            NOTIFICATION_ID_PROGRESS,
            Intent(appContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = appContext.getString(
            R.string.settings_download_check_update_progress,
            checked,
            total,
            found,
        )
        val notification = NotificationCompat.Builder(appContext, channelId)
            .setSmallIcon(R.drawable.v_download_x24)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total.coerceAtLeast(1), checked.coerceAtLeast(0), total <= 0)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
        try {
            NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID_PROGRESS, notification)
        } catch (_: SecurityException) {
        }
    }

    fun showCompletedNotification(
        context: Context,
        title: String,
        message: String,
    ) {
        val appContext = context.applicationContext
        if (!canPostNotifications(appContext)) return
        val channelId = ensureProgressChannel(appContext)
        val contentIntent = PendingIntent.getActivity(
            appContext,
            NOTIFICATION_ID_PROGRESS,
            Intent(appContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(appContext, channelId)
            .setSmallIcon(R.drawable.v_download_x24)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setOngoing(false)
            .setAutoCancel(true)
            .setProgress(0, 0, false)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        try {
            NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID_PROGRESS, notification)
        } catch (_: SecurityException) {
        }
    }

    fun cancelNotification(context: Context) {
        runCatching {
            NotificationManagerCompat.from(context.applicationContext).cancel(NOTIFICATION_ID_PROGRESS)
        }
    }

    private fun isLikelyUpdating(info: GalleryInfo): Boolean {
        val t1 = info.title.orEmpty()
        val t2 = info.titleJpn.orEmpty()
        return PATTERN_LIKELY_UPDATING.containsMatchIn(t1) || PATTERN_LIKELY_UPDATING.containsMatchIn(t2)
    }

    /**
     * Check galleries in [infos] serially with throttling, backoff, incremental skipping of
     * recently-checked items (resume support), and smart priority ordering.
     */
    suspend fun check(
        context: Context,
        infos: List<GalleryInfo>,
        skipRecentlyChecked: Boolean = true,
        onFoundUpdate: (suspend (oldGid: Long, latestGid: Long, latestToken: String) -> Unit)? = null,
        onProgress: suspend (checked: Int, total: Int, found: Int) -> Unit,
    ): Result {
        val set = ensureLoaded(context)
        val now = System.currentTimeMillis()
        val pendingInfos: List<GalleryInfo>
        val skippedRecent: Int

        if (skipRecentlyChecked && infos.isNotEmpty()) {
            val filtered = synchronized(lock) {
                val times = lastCheckedMap ?: emptyMap()
                infos.filter { info ->
                    val lastTs = times[info.gid] ?: 0L
                    (now - lastTs) >= RECENT_CHECK_TTL_MS || set.contains(info.gid)
                }
            }
            if (filtered.isEmpty()) {
                // All items were checked recently; user explicitly asked to re-check, so run full list
                pendingInfos = infos
                skippedRecent = 0
            } else {
                pendingInfos = filtered
                skippedRecent = infos.size - filtered.size
            }
        } else {
            pendingInfos = infos
            skippedRecent = 0
        }

        // Prioritize likely-updating collections (date ranges / ongoing / pixiv / fanbox) & newer galleries first
        val orderedInfos = pendingInfos.sortedWith(
            compareByDescending<GalleryInfo> { isLikelyUpdating(it) }
                .thenByDescending { it.gid },
        )

        val total = orderedInfos.size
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
                for ((index, info) in orderedInfos.withIndex()) {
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
                                synchronized(lock) {
                                    set.add(info.gid)
                                    lastCheckedMap?.put(info.gid, System.currentTimeMillis())
                                }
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
                                synchronized(lock) {
                                    set.remove(info.gid)
                                    lastCheckedMap?.put(info.gid, System.currentTimeMillis())
                                }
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
        return Result(total, checked.get(), found.get(), failed.get(), latestVersions, rateLimited.get(), skippedRecent)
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
