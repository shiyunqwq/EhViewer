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

import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.dao.DownloadInfo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.text.Normalizer
import java.util.Locale

object TitleSimilaritySorter {
    private const val CLUSTER_THRESHOLD = 0.60
    private const val SEED_ATTACH_THRESHOLD = 0.55

    private val EVENT_PREFIX = Regex("""^\s*[(（][^\)）]*[)）]""")
    private val EDITION_BRACKET_TAG = Regex(
        """[\[【(（]\s*(?:中国翻訳|中文|漢化|汉化|Chinese|English|DL版|Digital|Decensored|無修正|无修正|AI\s*Translated|Uncensored)\s*[\]】)）]""",
        RegexOption.IGNORE_CASE,
    )
    private val DATE_PATTERNS = listOf(
        Regex("""\b(?:jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*\.?\s*\d{1,4}"""),
        Regex("""\d{2,4}\s*[年./\-_]\s*\d{1,2}\s*(?:[月./\-_]\s*\d{1,2}\s*日?|月号?)?"""),
        Regex("""\d{1,2}\s*月\s*(?:\d{1,2}\s*日|号)?"""),
        Regex("""(?<!\d)\d{6,8}(?!\d)"""),
        Regex("""(?<!\d)(?:19|20)\d{2}(?!\d)"""),
    )
    private val NON_WORD = Regex("""[^\p{L}\p{N}]+""")

    private class Variant(
        val norm: String,
        val bigrams: IntArray,
    )

    private class PairEdge(
        val i: Int,
        val j: Int,
        val sim: Double,
    )

    private class Cluster(
        val seed: Int,
        val members: MutableList<Int>,
        val maxSim: Double,
    )

    suspend fun sort(
        infos: List<DownloadInfo>,
        pageCountOf: Map<Long, Int>,
    ): List<DownloadInfo> {
        val n = infos.size
        if (n <= 1) return infos.toList()

        val variantsByGallery = ArrayList<List<Variant>>(n)
        val primaryNorm = Array(n) { "" }
        val pages = IntArray(n) { idx -> pageCountOf[infos[idx].gid] ?: infos[idx].pages }

        for (idx in 0 until n) {
            if (idx and 0xFF == 0) currentCoroutineContext().ensureActive()
            val info = infos[idx]
            val norms = listOfNotNull(info.title, info.titleJpn)
                .filter { it.isNotBlank() }
                .map { normalize(it) }
                .filter { it.isNotEmpty() }
                .distinct()
            val list = norms.map { Variant(it, uniqueSortedBigrams(it)) }
            variantsByGallery.add(list)
            val suitable = EhUtils.getSuitableTitle(info)
            primaryNorm[idx] = normalize(suitable).ifEmpty {
                norms.firstOrNull().orEmpty()
            }
        }

        val edgeMap = HashMap<Long, Double>()

        fun recordEdge(a: Int, b: Int, sim: Double) {
            val lo = minOf(a, b)
            val hi = maxOf(a, b)
            if (lo == hi) return
            val key = (lo.toLong() shl 32) or (hi.toLong() and 0xFFFF_FFFFL)
            val prev = edgeMap[key]
            if (prev == null || sim > prev) {
                edgeMap[key] = sim
            }
        }

        // Exact normalized title matches (similarity = 1.0, covers short titles too)
        val exactGroups = HashMap<String, MutableList<Int>>()
        for (idx in 0 until n) {
            for (v in variantsByGallery[idx]) {
                exactGroups.getOrPut(v.norm) { ArrayList() }.add(idx)
            }
        }
        for (group in exactGroups.values) {
            if (group.size < 2) continue
            for (a in 0 until group.size) {
                for (b in a + 1 until group.size) {
                    recordEdge(group[a], group[b], 1.0)
                }
            }
        }

        // Inverted index over bigrams for fast candidate pair discovery
        val inverted = HashMap<Int, MutableList<Pair<Int, Int>>>()
        for (idx in 0 until n) {
            val vList = variantsByGallery[idx]
            for (vIdx in vList.indices) {
                for (bg in vList[vIdx].bigrams) {
                    inverted.getOrPut(bg) { ArrayList() }.add(idx to vIdx)
                }
            }
        }

        val maxPostingSize = maxOf(50, n / 5)
        val candidatePairs = HashSet<Long>()
        for (postings in inverted.values) {
            if (postings.size < 2 || postings.size > maxPostingSize) continue
            for (a in 0 until postings.size) {
                val gA = postings[a].first
                for (b in a + 1 until postings.size) {
                    val gB = postings[b].first
                    if (gA == gB) continue
                    val lo = minOf(gA, gB)
                    val hi = maxOf(gA, gB)
                    val key = (lo.toLong() shl 32) or (hi.toLong() and 0xFFFF_FFFFL)
                    candidatePairs.add(key)
                }
            }
        }

        var checkedPairs = 0
        for (key in candidatePairs) {
            if (checkedPairs and 0x3FF == 0) currentCoroutineContext().ensureActive()
            checkedPairs++
            val prev = edgeMap[key]
            if (prev != null && prev >= 1.0) continue
            val i = (key ushr 32).toInt()
            val j = key.toInt()
            val sim = maxVariantSimilarity(variantsByGallery[i], variantsByGallery[j])
            if (sim >= CLUSTER_THRESHOLD) {
                recordEdge(i, j, sim)
            }
        }

        val edges = ArrayList<PairEdge>(edgeMap.size)
        for ((key, sim) in edgeMap) {
            edges.add(PairEdge((key ushr 32).toInt(), key.toInt(), sim))
        }
        edges.sortByDescending { it.sim }

        val clusterOf = IntArray(n) { -1 }
        val clusters = ArrayList<Cluster>()

        for (edge in edges) {
            val ca = clusterOf[edge.i]
            val cb = clusterOf[edge.j]
            when {
                ca == -1 && cb == -1 -> {
                    val seed = if (pages[edge.j] > pages[edge.i]) edge.j else edge.i
                    val clusterIndex = clusters.size
                    clusters.add(Cluster(seed, arrayListOf(edge.i, edge.j), edge.sim))
                    clusterOf[edge.i] = clusterIndex
                    clusterOf[edge.j] = clusterIndex
                }

                ca != -1 && cb == -1 -> {
                    val cluster = clusters[ca]
                    if (maxVariantSimilarity(variantsByGallery[cluster.seed], variantsByGallery[edge.j]) >= SEED_ATTACH_THRESHOLD) {
                        cluster.members.add(edge.j)
                        clusterOf[edge.j] = ca
                    }
                }

                ca == -1 && cb != -1 -> {
                    val cluster = clusters[cb]
                    if (maxVariantSimilarity(variantsByGallery[cluster.seed], variantsByGallery[edge.i]) >= SEED_ATTACH_THRESHOLD) {
                        cluster.members.add(edge.i)
                        clusterOf[edge.i] = cb
                    }
                }
            }
        }

        val memberComparator = Comparator<Int> { a, b ->
            val cmpPages = pages[b].compareTo(pages[a])
            if (cmpPages != 0) return@Comparator cmpPages
            val cmpTime = infos[b].time.compareTo(infos[a].time)
            if (cmpTime != 0) return@Comparator cmpTime
            EhUtils.getSuitableTitle(infos[a]).compareTo(EhUtils.getSuitableTitle(infos[b]), ignoreCase = true)
        }

        val maxPagesInCluster = IntArray(clusters.size)
        for (cIdx in clusters.indices) {
            val cluster = clusters[cIdx]
            cluster.members.sortWith(memberComparator)
            maxPagesInCluster[cIdx] = cluster.members.maxOf { pages[it] }
        }

        val orderedClusterIndices = clusters.indices.sortedWith { a, b ->
            val ca = clusters[a]
            val cb = clusters[b]
            val cmpSim = cb.maxSim.compareTo(ca.maxSim)
            if (cmpSim != 0) return@sortedWith cmpSim
            val cmpSize = cb.members.size.compareTo(ca.members.size)
            if (cmpSize != 0) return@sortedWith cmpSize
            val cmpMaxPages = maxPagesInCluster[b].compareTo(maxPagesInCluster[a])
            if (cmpMaxPages != 0) return@sortedWith cmpMaxPages
            primaryNorm[ca.seed].compareTo(primaryNorm[cb.seed])
        }

        val singles = (0 until n).filter { clusterOf[it] == -1 }.sortedWith { a, b ->
            val cmpNorm = primaryNorm[a].compareTo(primaryNorm[b])
            if (cmpNorm != 0) return@sortedWith cmpNorm
            val cmpPages = pages[b].compareTo(pages[a])
            if (cmpPages != 0) return@sortedWith cmpPages
            infos[b].time.compareTo(infos[a].time)
        }

        val result = ArrayList<DownloadInfo>(n)
        for (cIdx in orderedClusterIndices) {
            for (member in clusters[cIdx].members) {
                result.add(infos[member])
            }
        }
        for (idx in singles) {
            result.add(infos[idx])
        }
        return result
    }

    private fun normalize(raw: String): String {
        var s = Normalizer.normalize(raw, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        s = EVENT_PREFIX.replace(s, "")
        s = EDITION_BRACKET_TAG.replace(s, " ")
        for (pattern in DATE_PATTERNS) {
            s = pattern.replace(s, " ")
        }
        return NON_WORD.replace(s, "")
    }

    private fun uniqueSortedBigrams(s: String): IntArray {
        if (s.isEmpty()) return IntArray(0)
        if (s.length == 1) return intArrayOf(s[0].code)
        val arr = IntArray(s.length - 1) { (s[it].code shl 16) or s[it + 1].code }
        arr.sort()
        var uniqueCount = 1
        for (i in 1 until arr.size) {
            if (arr[i] != arr[uniqueCount - 1]) {
                arr[uniqueCount++] = arr[i]
            }
        }
        return if (uniqueCount == arr.size) arr else arr.copyOf(uniqueCount)
    }

    private fun maxVariantSimilarity(aList: List<Variant>, bList: List<Variant>): Double {
        var best = 0.0
        for (a in aList) {
            for (b in bList) {
                if (a.norm == b.norm) return 1.0
                val sim = dice(a.bigrams, b.bigrams)
                if (sim > best) best = sim
            }
        }
        return best
    }

    private fun dice(a: IntArray, b: IntArray): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var i = 0
        var j = 0
        var match = 0
        while (i < a.size && j < b.size) {
            when {
                a[i] == b[j] -> {
                    match++
                    i++
                    j++
                }
                a[i] < b[j] -> i++
                else -> j++
            }
        }
        return 2.0 * match / (a.size + b.size)
    }
}
