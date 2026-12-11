package com.hippo.ehviewer.download

import android.content.Context
import android.util.LruCache
import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.client.data.GalleryDetail
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.client.parser.GalleryDetailUrlParser
import com.hippo.ehviewer.dao.DownloadInfo
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Purely local, zero-network matcher that detects:
 * 1. In browse/search lists: whether the user's download list already contains an older version.
 * 2. In the download list: whether a downloaded gallery has a known newer version not yet downloaded.
 *
 * All full-list indexing and incremental add/remove updates run on a dedicated
 * single-threaded background executor (never blocking the Android UI thread).
 */
object OlderVersionMatcher {
    private data class Entry(
        val gid: Long,
        val category: Int,
        val artistKey: String,
    )

    private data class RawItem(
        val gid: Long,
        val category: Int,
        val title: String?,
        val titleJpn: String?,
    )

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OlderVersionMatcher").apply { isDaemon = true }
    }

    // Lock-free readable from UI thread; mutated exclusively by [worker] using immutable value lists.
    private val keyMap = ConcurrentHashMap<String, List<Entry>>()

    // Accessed exclusively by [worker] for O(1) incremental removals.
    private val gidToKeys = HashMap<Long, List<String>>()

    // Maps an outdated downloaded gid -> a newer non-downloaded gid seen while browsing.
    private val matchedNewerByOldGid = ConcurrentHashMap<Long, Long>()

    // Caches normalized (coreKey, artistKey) per raw title string to avoid repeated regex work on UI thread.
    private val titleNormCache = LruCache<String, Pair<String, String>>(1024)

    // Caches match result per gid, invalidated lazily via [indexVersion].
    private val indexVersion = AtomicLong(0L)

    @Volatile
    private var cachedResultVersion: Long = -1L
    private val resultCache = LruCache<Long, Boolean>(1024)

    @Volatile
    private var initialized: Boolean = false
    private val initialBuildLatch = CountDownLatch(1)

    private val REGEX_BRACKET_GROUPS = Regex("""\[[^\]]*]|\([^)]*\)|\{[^}]*\}|【[^】]*】""")
    private val REGEX_EVENT_PREFIX = Regex(
        """^\((?:c\d+|comic1[^)]*|例大祭[^)]*|ff\d+|pf\d+|sc\d+|コミトレ[^)]*|サンクリ[^)]*|紅楼夢[^)]*)\)\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val REGEX_FIRST_AUTHOR_BRACKET = Regex("""^\[([^\]]+)]""")
    private val REGEX_DATE_RANGE = Regex(
        """(?:\d{2,4}[./\-年])?\d{1,2}[./\-月]\d{1,2}日?\s*[~\-–—～至到]+\s*(?:\d{2,4}[./\-年])?\d{1,2}[./\-月]\d{1,2}日?""",
    )
    private val REGEX_YEAR_MONTH_RANGE = Regex(
        """\d{4}[./\-年]\d{1,2}月?\s*[~\-–—～至到]+\s*(?:\d{4}[./\-年])?\d{1,2}月?""",
    )
    private val REGEX_FULL_DATE = Regex("""\b\d{4}[./\-年]\d{1,2}(?:[./\-月]\d{1,2}日?)?\b""")
    private val REGEX_TRAILING_SHORT_DATE = Regex("""(?:^|\s)\d{1,2}[./\-]\d{1,2}(?=\s|$)""")
    private val REGEX_VERSION = Regex("""\b(?:ver\.?|v|rev\.?|r)\s*\d+(?:\.\d+)*[a-z]?\b""", RegexOption.IGNORE_CASE)
    private val REGEX_UPDATE_WORDS = Regex(
        """(?:\b(?:ongoing|updated?|fix(?:ed)?|uncensored|decensored|digital|dl)\b|更新|加笔|加筆|修正|补完|補完|完全版|完整版|无修正|無修正|汉化|漢化)""",
        RegexOption.IGNORE_CASE,
    )
    private val REGEX_PUNCT_SPACE = Regex("""[\s\-_~～·•・,，。:：;；!?！？/|\\]+""")

    private const val MIN_CORE_LENGTH = 4

    private val downloadListener = object : DownloadManager.DownloadInfoListener {
        override fun onAdd(info: DownloadInfo, list: List<DownloadInfo>, position: Int) {
            val item = RawItem(info.gid, info.category, info.title, info.titleJpn)
            matchedNewerByOldGid.entries.removeIf { it.value == info.gid }
            worker.execute {
                addItemOnWorker(item)
                indexVersion.incrementAndGet()
            }
        }

        override fun onUpdate(info: DownloadInfo, list: List<DownloadInfo>) {}

        override fun onUpdateAll() {}

        override fun onReload() {
            scheduleFullRebuildFromUi()
        }

        override fun onChange() {
            scheduleFullRebuildFromUi()
        }

        override fun onRenameLabel(from: String, to: String) {}

        override fun onRemove(info: DownloadInfo, list: List<DownloadInfo>, position: Int) {
            val gid = info.gid
            matchedNewerByOldGid.remove(gid)
            worker.execute {
                removeItemOnWorker(gid)
                indexVersion.incrementAndGet()
            }
        }

        override fun onUpdateLabels() {}
    }

    private fun ensureInitializedOnUi() {
        if (initialized) return
        initialized = true
        DownloadManager.addDownloadInfoListener(downloadListener)
        scheduleFullRebuildFromUi()
    }

    /**
     * Used before applying the advanced-search "only show updates for downloads" filter
     * so the very first search right after startup waits briefly if the initial background
     * index build is still finishing. Once built, this returns immediately in O(1).
     */
    fun ensureIndexReadyForFilter() {
        ensureInitializedOnUi()
        if (initialBuildLatch.count > 0L) {
            runCatching { initialBuildLatch.await(400L, TimeUnit.MILLISECONDS) }
        }
    }

    private fun scheduleFullRebuildFromUi() {
        val snapshot = DownloadManager.allDownloadInfoList.map {
            RawItem(it.gid, it.category, it.title, it.titleJpn)
        }
        worker.execute {
            try {
                rebuildAllOnWorker(snapshot)
                indexVersion.incrementAndGet()
            } finally {
                initialBuildLatch.countDown()
            }
        }
    }

    private fun rebuildAllOnWorker(items: List<RawItem>) {
        val tempKeyMap = HashMap<String, MutableList<Entry>>(items.size * 2)
        val tempGidToKeys = HashMap<Long, MutableList<String>>(items.size * 2)
        for (item in items) {
            indexRawItem(item, tempKeyMap, tempGidToKeys)
        }
        keyMap.clear()
        for ((k, v) in tempKeyMap) {
            keyMap[k] = v.toList()
        }
        gidToKeys.clear()
        for ((gid, keys) in tempGidToKeys) {
            gidToKeys[gid] = keys.toList()
        }
    }

    private fun addItemOnWorker(item: RawItem) {
        removeItemOnWorker(item.gid)
        val keys = ArrayList<String>(2)
        val titles = collectTitles(item.title, item.titleJpn)
        for (rawTitle in titles) {
            val (coreKey, artistKey) = getNormalizedTitleAndArtist(rawTitle)
            if (coreKey.length < MIN_CORE_LENGTH) continue
            val existing = keyMap[coreKey]
            val updated = if (existing == null) {
                listOf(Entry(item.gid, item.category, artistKey))
            } else if (existing.any { it.gid == item.gid }) {
                existing
            } else {
                existing + Entry(item.gid, item.category, artistKey)
            }
            keyMap[coreKey] = updated
            if (!keys.contains(coreKey)) {
                keys.add(coreKey)
            }
        }
        if (keys.isNotEmpty()) {
            gidToKeys[item.gid] = keys
        }
    }

    private fun removeItemOnWorker(gid: Long) {
        val keys = gidToKeys.remove(gid) ?: return
        for (k in keys) {
            val existing = keyMap[k] ?: continue
            val filtered = existing.filter { it.gid != gid }
            if (filtered.isEmpty()) {
                keyMap.remove(k)
            } else {
                keyMap[k] = filtered
            }
        }
    }

    private fun indexRawItem(
        item: RawItem,
        targetKeyMap: MutableMap<String, MutableList<Entry>>,
        targetGidToKeys: MutableMap<Long, MutableList<String>>,
    ) {
        val titles = collectTitles(item.title, item.titleJpn)
        for (rawTitle in titles) {
            val (coreKey, artistKey) = getNormalizedTitleAndArtist(rawTitle)
            if (coreKey.length < MIN_CORE_LENGTH) continue
            val bucket = targetKeyMap.getOrPut(coreKey) { ArrayList(2) }
            if (bucket.none { it.gid == item.gid }) {
                bucket.add(Entry(item.gid, item.category, artistKey))
            }
            val keyList = targetGidToKeys.getOrPut(item.gid) { ArrayList(2) }
            if (!keyList.contains(coreKey)) {
                keyList.add(coreKey)
            }
        }
    }

    private fun collectTitles(title: String?, titleJpn: String?): List<String> = buildList(2) {
        title?.takeIf { it.isNotBlank() }?.let { add(it) }
        titleJpn?.takeIf { it.isNotBlank() && it != title }?.let { add(it) }
    }

    fun hasOlderVersionInDownloads(gi: GalleryInfo): Boolean {
        ensureInitializedOnUi()

        if (DownloadManager.containDownloadInfo(gi.gid)) {
            return false
        }

        // O(1) exact known-upgrade checks (avoids O(N) LinkedList scan on UI thread)
        findExactKnownOlderVersionO1(gi)?.let { oldGid ->
            matchedNewerByOldGid[oldGid] = gi.gid
            return true
        }

        if (keyMap.isEmpty()) {
            return false
        }

        val currentVersion = indexVersion.get()
        if (cachedResultVersion != currentVersion) {
            resultCache.evictAll()
            cachedResultVersion = currentVersion
        } else {
            resultCache.get(gi.gid)?.let { return it }
        }

        val titles = collectTitles(gi.title, gi.titleJpn)
        var matchedOldGid: Long? = null
        for (rawTitle in titles) {
            val (coreKey, artistKey) = getNormalizedTitleAndArtist(rawTitle)
            if (coreKey.length < MIN_CORE_LENGTH) continue
            val candidates = keyMap[coreKey] ?: continue
            for (entry in candidates) {
                if (entry.gid >= gi.gid) continue
                if (entry.category > 0 && gi.category > 0 && entry.category != gi.category) continue
                if (artistKey.isNotEmpty() && entry.artistKey.isNotEmpty() && artistKey != entry.artistKey) continue
                matchedOldGid = entry.gid
                break
            }
            if (matchedOldGid != null) break
        }

        val matched = matchedOldGid != null
        if (matchedOldGid != null) {
            matchedNewerByOldGid[matchedOldGid] = gi.gid
        }
        resultCache.put(gi.gid, matched)
        return matched
    }

    /**
     * O(1) check used in DownloadsScene to show the orange indicator on downloaded galleries
     * that have a known newer version not yet updated/downloaded.
     */
    fun hasNewerVersionAvailable(context: Context, gid: Long): Boolean {
        if (DownloadUpdateChecker.isOutdated(context, gid)) {
            return true
        }
        val newerGid = matchedNewerByOldGid[gid]
        if (newerGid != null) {
            if (DownloadManager.containDownloadInfo(newerGid)) {
                matchedNewerByOldGid.remove(gid, newerGid)
            } else {
                return true
            }
        }
        val cachedDetail = EhApplication.galleryDetailCache[gid]
        if (cachedDetail != null && cachedDetail.newerVersions.any { it.gid > gid && !DownloadManager.containDownloadInfo(it.gid) }) {
            return true
        }
        return false
    }

    private fun findExactKnownOlderVersionO1(gi: GalleryInfo): Long? {
        val selfGid = gi.gid
        val detailParent = (gi as? GalleryDetail)?.parent
            ?: EhApplication.galleryDetailCache[selfGid]?.parent
        GalleryDetailUrlParser.parse(detailParent)?.gid?.let { parentGid ->
            if (parentGid != selfGid && DownloadManager.containDownloadInfo(parentGid)) {
                return parentGid
            }
        }
        DownloadUpdateChecker.findOutdatedGidForLatest(selfGid)?.let { outdatedGid ->
            if (outdatedGid != selfGid && DownloadManager.containDownloadInfo(outdatedGid)) {
                return outdatedGid
            }
        }
        return null
    }

    private fun getNormalizedTitleAndArtist(raw: String): Pair<String, String> {
        titleNormCache.get(raw)?.let { return it }
        val result = normalizeTitleAndArtist(raw)
        titleNormCache.put(raw, result)
        return result
    }

    internal fun normalizeTitleAndArtist(raw: String): Pair<String, String> {
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFKC).lowercase(Locale.ROOT).trim()
        val withoutEvent = REGEX_EVENT_PREFIX.replace(normalized, "").trim()
        val artistKey = REGEX_FIRST_AUTHOR_BRACKET.find(withoutEvent)
            ?.groupValues
            ?.getOrNull(1)
            ?.let { REGEX_PUNCT_SPACE.replace(it, " ").trim() }
            .orEmpty()

        var core = REGEX_BRACKET_GROUPS.replace(withoutEvent, " ")
        core = REGEX_DATE_RANGE.replace(core, " ")
        core = REGEX_YEAR_MONTH_RANGE.replace(core, " ")
        core = REGEX_FULL_DATE.replace(core, " ")
        core = REGEX_TRAILING_SHORT_DATE.replace(core, " ")
        core = REGEX_VERSION.replace(core, " ")
        core = REGEX_UPDATE_WORDS.replace(core, " ")
        core = REGEX_PUNCT_SPACE.replace(core, " ").trim()

        // If stripping left a very generic/short title, combine with artist key if available
        if (core.length < 6 && artistKey.isNotEmpty() && core.isNotEmpty()) {
            core = "$artistKey $core"
        }
        return core to artistKey
    }
}
