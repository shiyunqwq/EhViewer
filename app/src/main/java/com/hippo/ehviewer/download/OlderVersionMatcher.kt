package com.hippo.ehviewer.download

import com.hippo.ehviewer.client.data.GalleryInfo
import java.text.Normalizer
import java.util.Locale

/**
 * Purely local, zero-network matcher that detects whether the user's download list
 * already contains an older version of a gallery shown in browse/search results.
 *
 * Combines:
 * 1. Exact known-upgrade records (DownloadUpdateChecker + GalleryDetail cache).
 * 2. Cached normalized-title index that tolerates date-range changes (e.g. 12.01~12.10 -> 12.01~12.20),
 *    version bumps (v1.0 -> v1.2), and trailing translation/format brackets while keeping
 *    distinct volume/chapter numbers and artist prefixes separated.
 */
object OlderVersionMatcher {
    private data class Entry(
        val gid: Long,
        val category: Int,
        val artistKey: String,
    )

    private data class IndexSnapshot(
        val fingerprint: Long,
        val keyMap: Map<String, List<Entry>>,
    )

    @Volatile
    private var cachedIndex: IndexSnapshot? = null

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

    fun hasOlderVersionInDownloads(gi: GalleryInfo): Boolean {
        if (DownloadManager.containDownloadInfo(gi.gid)) {
            return false
        }
        if (GalleryUpgradeHelper.findKnownOldVersionInDownloads(gi) != null) {
            return true
        }

        val index = getOrBuildIndex()
        if (index.keyMap.isEmpty()) return false

        val titles = buildList(2) {
            gi.title?.takeIf { it.isNotBlank() }?.let { add(it) }
            gi.titleJpn?.takeIf { it.isNotBlank() && it != gi.title }?.let { add(it) }
        }
        if (titles.isEmpty()) return false

        for (rawTitle in titles) {
            val (coreKey, artistKey) = normalizeTitleAndArtist(rawTitle)
            if (coreKey.length < MIN_CORE_LENGTH) continue
            val candidates = index.keyMap[coreKey] ?: continue
            for (entry in candidates) {
                if (entry.gid >= gi.gid) continue
                if (entry.category > 0 && gi.category > 0 && entry.category != gi.category) continue
                if (artistKey.isNotEmpty() && entry.artistKey.isNotEmpty() && artistKey != entry.artistKey) continue
                return true
            }
        }
        return false
    }

    private fun getOrBuildIndex(): IndexSnapshot {
        val list = DownloadManager.allDownloadInfoList
        val fp = computeFingerprint(list)
        val existing = cachedIndex
        if (existing != null && existing.fingerprint == fp) {
            return existing
        }
        val map = HashMap<String, MutableList<Entry>>(list.size * 2)
        for (info in list) {
            val titles = buildList(2) {
                info.title?.takeIf { it.isNotBlank() }?.let { add(it) }
                info.titleJpn?.takeIf { it.isNotBlank() && it != info.title }?.let { add(it) }
            }
            for (rawTitle in titles) {
                val (coreKey, artistKey) = normalizeTitleAndArtist(rawTitle)
                if (coreKey.length < MIN_CORE_LENGTH) continue
                val bucket = map.getOrPut(coreKey) { ArrayList(2) }
                if (bucket.none { it.gid == info.gid }) {
                    bucket.add(Entry(info.gid, info.category, artistKey))
                }
            }
        }
        return IndexSnapshot(fp, map).also { cachedIndex = it }
    }

    private fun computeFingerprint(list: List<com.hippo.ehviewer.dao.DownloadInfo>): Long {
        var hash = list.size.toLong() * 31L
        if (list.isNotEmpty()) {
            hash = hash * 31L + list.first().gid
            hash = hash * 31L + list.last().gid
            hash = hash * 31L + list[list.size / 2].gid
        }
        return hash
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
