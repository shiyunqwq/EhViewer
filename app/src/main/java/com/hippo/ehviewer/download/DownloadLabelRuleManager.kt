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
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.client.data.GalleryDetail
import com.hippo.ehviewer.client.data.GalleryInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class DownloadLabelRule(
    val id: Long = System.currentTimeMillis(),
    val enabled: Boolean = true,
    /** true = AND (must match all configured conditions), false = OR (any configured condition matches) */
    val matchAll: Boolean = true,
    /** "" = any, or "ZH", "JA", "EN", "KO", "RU", "ES", "FR" */
    val language: String = "",
    /** <= 0 means no lower bound */
    val minPages: Int = -1,
    /** <= 0 means no upper bound */
    val maxPages: Int = -1,
    /** 0 means any category; otherwise EhUtils.* constant */
    val category: Int = 0,
    /** Comma-separated keywords matched against title, titleJpn, and tags (case-insensitive) */
    val keywords: String = "",
    /** null means Default download label; otherwise exact label name */
    val targetLabel: String? = null,
) {
    fun hasAnyCondition(): Boolean =
        language.isNotEmpty() || minPages > 0 || maxPages > 0 || category > 0 || keywords.isNotBlank()
}

object DownloadLabelRuleManager {
    private const val PREF_NAME = "download_label_rules"
    private const val KEY_RULES_JSON = "rules_json"

    private val KEYWORD_SPLIT_REGEX = Regex("""[,，、;\n]+""")

    private val LANG_TAG_NAMES = mapOf(
        "ZH" to "chinese",
        "JA" to "japanese",
        "EN" to "english",
        "KO" to "korean",
        "RU" to "russian",
        "ES" to "spanish",
        "FR" to "french",
    )

    private val lock = Any()
    private var cachedRules: MutableList<DownloadLabelRule>? = null

    data class MatchResult(val targetLabel: String?)

    private fun prefs(context: Context = EhApplication.application): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun ensureLoaded(context: Context = EhApplication.application): MutableList<DownloadLabelRule> =
        synchronized(lock) {
            cachedRules ?: run {
                val list = ArrayList<DownloadLabelRule>()
                val raw = prefs(context).getString(KEY_RULES_JSON, null)
                if (!raw.isNullOrBlank()) {
                    runCatching {
                        val arr = JSONArray(raw)
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val target = if (obj.isNull("targetLabel")) null else obj.optString("targetLabel", "").ifEmpty { null }
                            list.add(
                                DownloadLabelRule(
                                    id = obj.optLong("id", System.currentTimeMillis() + i),
                                    enabled = obj.optBoolean("enabled", true),
                                    matchAll = obj.optBoolean("matchAll", true),
                                    language = obj.optString("language", ""),
                                    minPages = obj.optInt("minPages", -1),
                                    maxPages = obj.optInt("maxPages", -1),
                                    category = obj.optInt("category", 0),
                                    keywords = obj.optString("keywords", ""),
                                    targetLabel = target,
                                ),
                            )
                        }
                    }
                }
                cachedRules = list
                list
            }
        }

    private fun persist(context: Context = EhApplication.application) {
        val json = synchronized(lock) {
            val arr = JSONArray()
            for (r in cachedRules.orEmpty()) {
                val obj = JSONObject()
                obj.put("id", r.id)
                obj.put("enabled", r.enabled)
                obj.put("matchAll", r.matchAll)
                obj.put("language", r.language)
                obj.put("minPages", r.minPages)
                obj.put("maxPages", r.maxPages)
                obj.put("category", r.category)
                obj.put("keywords", r.keywords)
                if (r.targetLabel == null) {
                    obj.put("targetLabel", JSONObject.NULL)
                } else {
                    obj.put("targetLabel", r.targetLabel)
                }
                arr.put(obj)
            }
            arr.toString()
        }
        prefs(context).edit().putString(KEY_RULES_JSON, json).apply()
    }

    fun getRules(context: Context = EhApplication.application): List<DownloadLabelRule> {
        val list = ensureLoaded(context)
        return synchronized(lock) { ArrayList(list) }
    }

    fun hasEnabledRules(context: Context = EhApplication.application): Boolean {
        val list = ensureLoaded(context)
        return synchronized(lock) { list.any { it.enabled && it.hasAnyCondition() } }
    }

    fun addOrUpdateRule(rule: DownloadLabelRule, context: Context = EhApplication.application) {
        val list = ensureLoaded(context)
        synchronized(lock) {
            val idx = list.indexOfFirst { it.id == rule.id }
            if (idx >= 0) {
                list[idx] = rule
            } else {
                list.add(rule)
            }
        }
        persist(context)
    }

    fun deleteRule(ruleId: Long, context: Context = EhApplication.application) {
        val list = ensureLoaded(context)
        synchronized(lock) {
            list.removeAll { it.id == ruleId }
        }
        persist(context)
    }

    fun moveRule(fromIndex: Int, toIndex: Int, context: Context = EhApplication.application) {
        val list = ensureLoaded(context)
        synchronized(lock) {
            if (fromIndex in list.indices && toIndex in list.indices && fromIndex != toIndex) {
                val item = list.removeAt(fromIndex)
                list.add(toIndex, item)
            }
        }
        persist(context)
    }

    fun toggleRuleEnabled(ruleId: Long, context: Context = EhApplication.application) {
        val list = ensureLoaded(context)
        synchronized(lock) {
            val idx = list.indexOfFirst { it.id == ruleId }
            if (idx >= 0) {
                list[idx] = list[idx].copy(enabled = !list[idx].enabled)
            }
        }
        persist(context)
    }

    /**
     * Evaluates enabled rules in priority order against [gi].
     * Returns [MatchResult] containing the target label (null = Default label) on the first match
     * whose target label still exists, or null if no rule matched.
     */
    fun matchLabel(gi: GalleryInfo, context: Context = EhApplication.application): MatchResult? {
        val rules = getRules(context)
        for (rule in rules) {
            if (!rule.enabled || !rule.hasAnyCondition()) continue
            val target = rule.targetLabel
            if (target != null && !DownloadManager.containLabel(target)) continue
            if (matchesRule(gi, rule)) {
                return MatchResult(target)
            }
        }
        return null
    }

    private fun matchesRule(gi: GalleryInfo, rule: DownloadLabelRule): Boolean {
        val checks = ArrayList<Boolean>(4)
        if (rule.language.isNotEmpty()) {
            checks.add(matchesLanguage(gi, rule.language))
        }
        if (rule.minPages > 0 || rule.maxPages > 0) {
            checks.add(matchesPages(gi, rule.minPages, rule.maxPages))
        }
        if (rule.category > 0) {
            checks.add(gi.category == rule.category)
        }
        if (rule.keywords.isNotBlank()) {
            checks.add(matchesKeywords(gi, rule.keywords))
        }
        if (checks.isEmpty()) return false
        return if (rule.matchAll) checks.all { it } else checks.any { it }
    }

    private fun matchesPages(gi: GalleryInfo, minPages: Int, maxPages: Int): Boolean {
        val pages = gi.pages
        if (pages <= 0) return false
        if (minPages > 0 && pages < minPages) return false
        if (maxPages > 0 && pages > maxPages) return false
        return true
    }

    private fun matchesLanguage(gi: GalleryInfo, targetLang: String): Boolean {
        val sLang = gi.simpleLanguage?.uppercase(Locale.ROOT)
        val allTags = collectLowerTags(gi)
        val title = gi.title.orEmpty()
        val titleJpn = gi.titleJpn.orEmpty()

        if (targetLang == "JA") {
            if (allTags.any { it == "language:japanese" || it == "japanese" }) return true
            if (!sLang.isNullOrEmpty()) return false
            // E-Hentai omits simpleLanguage for native Japanese galleries unless translated
            val hasOtherLangTag = LANG_TAG_NAMES.entries.any { (code, tagName) ->
                code != "JA" && allTags.any { it == "language:$tagName" }
            }
            if (hasOtherLangTag) return false
            val hasOtherPattern = GalleryInfo.S_LANG_PATTERNS.any { p ->
                p.matcher(title).find() || p.matcher(titleJpn).find()
            }
            return !hasOtherPattern
        }

        if (sLang == targetLang) return true
        val tagName = LANG_TAG_NAMES[targetLang]
        if (tagName != null && allTags.any { it == "language:$tagName" }) return true

        val idx = GalleryInfo.S_LANGS.indexOf(targetLang)
        if (idx >= 0 && idx < GalleryInfo.S_LANG_PATTERNS.size) {
            val pattern = GalleryInfo.S_LANG_PATTERNS[idx]
            if (pattern.matcher(title).find() || pattern.matcher(titleJpn).find()) {
                return true
            }
        }
        return false
    }

    private fun matchesKeywords(gi: GalleryInfo, rawKeywords: String): Boolean {
        val tokens = rawKeywords.split(KEYWORD_SPLIT_REGEX)
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false

        val titleLower = gi.title.orEmpty().lowercase(Locale.ROOT)
        val titleJpnLower = gi.titleJpn.orEmpty().lowercase(Locale.ROOT)
        val tagsLower = collectLowerTags(gi)

        return tokens.any { kw ->
            titleLower.contains(kw) ||
                titleJpnLower.contains(kw) ||
                tagsLower.any { it.contains(kw) }
        }
    }

    private fun collectLowerTags(gi: GalleryInfo): List<String> {
        val result = ArrayList<String>()
        gi.simpleTags?.forEach { t ->
            if (t.isNotBlank()) result.add(t.lowercase(Locale.ROOT))
        }
        val detail = (gi as? GalleryDetail) ?: EhApplication.galleryDetailCache[gi.gid]
        detail?.tags?.forEach { group ->
            val ns = group.groupName?.lowercase(Locale.ROOT).orEmpty()
            for (tag in group) {
                val lowerTag = tag.lowercase(Locale.ROOT)
                result.add(lowerTag)
                if (ns.isNotEmpty()) {
                    result.add("$ns:$lowerTag")
                }
            }
        }
        return result
    }

    val SUPPORTED_LANGUAGES = listOf("", "ZH", "JA", "EN", "KO", "RU", "ES", "FR")

    val SUPPORTED_CATEGORIES = listOf(
        0,
        EhUtils.DOUJINSHI,
        EhUtils.MANGA,
        EhUtils.ARTIST_CG,
        EhUtils.GAME_CG,
        EhUtils.WESTERN,
        EhUtils.NON_H,
        EhUtils.IMAGE_SET,
        EhUtils.COSPLAY,
        EhUtils.ASIAN_PORN,
        EhUtils.MISC,
    )
}
