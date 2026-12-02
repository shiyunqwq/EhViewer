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

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.EhApplication.Companion.okHttpClient
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.EhRequestBuilder
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.client.data.GalleryDetail
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.client.parser.GalleryDetailParser
import com.hippo.ehviewer.client.parser.GalleryDetailUrlParser
import com.hippo.ehviewer.dao.DownloadInfo
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.ehviewer.spider.SpiderInfo
import com.hippo.ehviewer.spider.SpiderQueen
import com.hippo.ehviewer.spider.readFromCache
import com.hippo.ehviewer.spider.readFromUniFile
import com.hippo.ehviewer.spider.saveToCache
import com.hippo.ehviewer.spider.saveToUniFile
import com.hippo.unifile.UniFile
import com.hippo.util.isAtLeastS
import com.hippo.util.runSuspendCatching
import com.hippo.util.withUIContext
import com.hippo.yorozuya.FileUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.coroutines.executeAsync

object GalleryUpgradeHelper {
    // ---------------------------------------------------------------------
    //  Result type for the upgrade operation
    // ---------------------------------------------------------------------
    sealed class UpgradeResult {
        data object Success : UpgradeResult()
        data object Merged : UpgradeResult()
        data class ForegroundServiceNotAllowed(
            val intent: Intent,
            val galleryDetail: GalleryInfo,
            val label: String?,
            val time: Long,
            val isMerge: Boolean = false,
        ) : UpgradeResult()

        data object Failed : UpgradeResult()
    }

    // ---------------------------------------------------------------------
    //  Simple placeholder – real implementation should query server for newer
    // ---------------------------------------------------------------------
    @Suppress("UNUSED_PARAMETER", "RedundantSuspendModifier")
    suspend fun hasUpdate(context: Context, oldGid: Long): Boolean {
        // TODO: implement real check; for now always return false
        return false
    }

    suspend fun upgradeGallery(
        context: Context,
        oldGid: Long,
        newGid: Long,
        newToken: String?,
    ): UpgradeResult {
        val (oldInfo, existingNewInfo) = withUIContext {
            DownloadManager.getDownloadInfo(oldGid) to DownloadManager.getDownloadInfo(newGid)
        }

        if (existingNewInfo != null) {
            return mergeWithExistingGallery(context, oldGid, existingNewInfo)
        }

        val label = oldInfo?.label
        val time = oldInfo?.time ?: -1L
        val url = EhUrl.getGalleryDetailUrl(
            newGid,
            newToken,
            0,
            false,
            SpiderQueen.GET_FULL_HASH,
        )
        val request = EhRequestBuilder(url, EhUrl.referer).build()
        var createdDir = false
        return runSuspendCatching {
            okHttpClient.newCall(request).executeAsync().use { response ->
                val body = response.body.string()
                val result = GalleryDetailParser.parse(body)
                val oldQueen = withUIContext {
                    SpiderQueen.getActiveSpiderQueen(oldGid)
                }
                oldQueen?.flushSpiderInfoNow()
                withUIContext {
                    DownloadManager.stopDownloadWithoutStartingNext(oldGid)
                }
                val oldStartPage = readStartPage(oldGid)
                val maxPageIndex = (result.pages - 1).coerceAtLeast(0)
                val spiderInfo = SpiderInfo(
                    result.gid,
                    result.token,
                    result.pages,
                    startPage = oldStartPage.coerceIn(0, maxPageIndex),
                    upgradeFrom = oldGid,
                )
                SpiderQueen.readPreviews(body, 0, spiderInfo)
                val dirName = FileUtils.sanitizeFilename("${result.gid}-${EhUtils.getSuitableTitle(result)}")
                val downloadDir = SpiderDen.perSafeDownloadDir(result.gid, dirName)
                    ?: return UpgradeResult.Failed
                // 注意：这里不再手动搬运旧图片。
                // spiderInfo.upgradeFrom = oldGid 会让 SpiderQueen 在下载时按图片哈希
                // 从旧目录复制相同的页面（只下载新增/变化的页面），全部完成后
                // DownloadManager 会自动删除旧目录。手动按文件名搬运会导致页码错位。
                createdDir = true
                val spiderInfoFile = downloadDir.createFile(SpiderQueen.SPIDER_INFO_FILENAME)
                    ?: run {
                        cleanupFailedUpgrade(result.gid)
                        return UpgradeResult.Failed
                    }
                spiderInfo.saveToUniFile(spiderInfoFile)
                spiderInfo.saveToCache()
                DownloadUpdateChecker.removeOutdated(context, oldGid)

                val intent = Intent(context, DownloadService::class.java).apply {
                    action = DownloadService.ACTION_START
                    putExtra(DownloadService.KEY_LABEL, label)
                    putExtra(DownloadService.KEY_GALLERY_INFO, result)
                    putExtra(DownloadService.KEY_TIME, time)
                    // 让 DownloadManager 立即用新版本替换列表中的旧版本
                    putExtra(DownloadService.KEY_UPGRADE_FROM, oldGid)
                }
                try {
                    ContextCompat.startForegroundService(context, intent)
                    UpgradeResult.Success
                } catch (e: Throwable) {
                    if (isAtLeastS && e is ForegroundServiceStartNotAllowedException) {
                        UpgradeResult.ForegroundServiceNotAllowed(intent, result, label, time)
                    } else {
                        e.printStackTrace()
                        cleanupFailedUpgrade(result.gid)
                        UpgradeResult.Failed
                    }
                }
            }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            e.printStackTrace()
            if (createdDir) {
                cleanupFailedUpgrade(newGid)
            }
            UpgradeResult.Failed
        }
    }

    private suspend fun mergeWithExistingGallery(
        context: Context,
        oldGid: Long,
        existingNewInfo: DownloadInfo,
    ): UpgradeResult {
        val newGid = existingNewInfo.gid
        if (oldGid == newGid) {
            DownloadUpdateChecker.removeOutdated(context, oldGid)
            return UpgradeResult.Merged
        }

        val (oldQueen, finishedNewQueen) = withUIContext {
            SpiderQueen.getActiveSpiderQueen(oldGid) to
                if (existingNewInfo.state == DownloadInfo.STATE_FINISH) SpiderQueen.getActiveSpiderQueen(newGid) else null
        }
        oldQueen?.flushSpiderInfoNow()
        finishedNewQueen?.flushSpiderInfoNow()
        val oldStartPage = readStartPage(oldGid)

        if (existingNewInfo.state == DownloadInfo.STATE_FINISH) {
            val newDir = SpiderDen.getGalleryDownloadDir(newGid)
            val newSpiderFile = newDir?.findFile(SpiderQueen.SPIDER_INFO_FILENAME)
            val newSpiderInfo = newSpiderFile?.let { readFromUniFile(it) } ?: readFromCache(newGid)
            if (newSpiderInfo != null) {
                val maxPageIndex = (newSpiderInfo.pages - 1).coerceAtLeast(0)
                val mergedStart = maxOf(newSpiderInfo.startPage, oldStartPage).coerceIn(0, maxPageIndex)
                if (mergedStart != newSpiderInfo.startPage) {
                    newSpiderInfo.startPage = mergedStart
                    newSpiderFile?.let { newSpiderInfo.saveToUniFile(it) }
                    newSpiderInfo.saveToCache()
                }
            }
            withUIContext {
                DownloadManager.mergeFinishedUpgrade(oldGid, newGid)
            }
            DownloadUpdateChecker.removeOutdated(context, oldGid)
            return UpgradeResult.Merged
        }

        // Latest gallery is in download list but not yet finished: stop both, merge state/pages, and resume latest.
        val newQueen = withUIContext {
            SpiderQueen.getActiveSpiderQueen(newGid)
        }
        newQueen?.flushSpiderInfoNow()
        withUIContext {
            DownloadManager.stopDownloadWithoutStartingNext(oldGid)
            DownloadManager.stopDownloadWithoutStartingNext(newGid)
        }

        val refreshedOldStart = readStartPage(oldGid)
        var newDir = SpiderDen.getGalleryDownloadDir(newGid)
        var newSpiderFile = newDir?.findFile(SpiderQueen.SPIDER_INFO_FILENAME)
        var newSpiderInfo = newSpiderFile?.let { readFromUniFile(it) } ?: readFromCache(newGid)

        if (newSpiderInfo == null || newSpiderInfo.pages <= 0 || newDir == null) {
            val detail = runSuspendCatching {
                val url = EhUrl.getGalleryDetailUrl(
                    newGid,
                    existingNewInfo.token,
                    0,
                    false,
                    SpiderQueen.GET_FULL_HASH,
                )
                val request = EhRequestBuilder(url, EhUrl.referer).build()
                okHttpClient.newCall(request).executeAsync().use { response ->
                    val body = response.body.string()
                    val parsed = GalleryDetailParser.parse(body)
                    val info = SpiderInfo(parsed.gid, parsed.token, parsed.pages)
                    SpiderQueen.readPreviews(body, 0, info)
                    parsed to info
                }
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                e.printStackTrace()
                return UpgradeResult.Failed
            }
            newSpiderInfo = detail.second
            if (newDir == null) {
                val dirName = FileUtils.sanitizeFilename("${detail.first.gid}-${EhUtils.getSuitableTitle(detail.first)}")
                newDir = SpiderDen.perSafeDownloadDir(newGid, dirName) ?: return UpgradeResult.Failed
            }
            newSpiderFile = newDir.createFile(SpiderQueen.SPIDER_INFO_FILENAME) ?: return UpgradeResult.Failed
        } else if (newSpiderFile == null) {
            newSpiderFile = newDir.createFile(SpiderQueen.SPIDER_INFO_FILENAME) ?: return UpgradeResult.Failed
        }

        val maxPageIndex = (newSpiderInfo.pages - 1).coerceAtLeast(0)
        newSpiderInfo.startPage = maxOf(newSpiderInfo.startPage, refreshedOldStart).coerceIn(0, maxPageIndex)

        val existingUpgradeFrom = newSpiderInfo.upgradeFrom
        val attachUpgradeFromToService: Long
        if (existingUpgradeFrom == null || existingUpgradeFrom == oldGid) {
            newSpiderInfo.upgradeFrom = oldGid
            newSpiderInfo.saveToUniFile(newSpiderFile)
            newSpiderInfo.saveToCache()
            attachUpgradeFromToService = oldGid
        } else {
            // Latest gallery is already upgrading from another older gallery: copy matching pages from oldGid immediately.
            copyMatchedPagesFromOldGallery(oldGid, newDir, existingNewInfo, newSpiderInfo)
            newSpiderInfo.saveToUniFile(newSpiderFile)
            newSpiderInfo.saveToCache()
            withUIContext {
                DownloadManager.mergeFinishedUpgrade(oldGid, newGid)
            }
            attachUpgradeFromToService = -1L
        }

        DownloadUpdateChecker.removeOutdated(context, oldGid)

        val intent = Intent(context, DownloadService::class.java).apply {
            action = DownloadService.ACTION_START
            putExtra(DownloadService.KEY_LABEL, existingNewInfo.label)
            putExtra(DownloadService.KEY_GALLERY_INFO, existingNewInfo)
            putExtra(DownloadService.KEY_TIME, existingNewInfo.time)
            if (attachUpgradeFromToService > 0L) {
                putExtra(DownloadService.KEY_UPGRADE_FROM, attachUpgradeFromToService)
            }
        }
        return try {
            ContextCompat.startForegroundService(context, intent)
            UpgradeResult.Merged
        } catch (e: Throwable) {
            if (isAtLeastS && e is ForegroundServiceStartNotAllowedException) {
                UpgradeResult.ForegroundServiceNotAllowed(
                    intent,
                    existingNewInfo,
                    existingNewInfo.label,
                    existingNewInfo.time,
                    isMerge = true,
                )
            } else {
                e.printStackTrace()
                UpgradeResult.Failed
            }
        }
    }

    private suspend fun copyMatchedPagesFromOldGallery(
        oldGid: Long,
        newDir: UniFile,
        newGalleryInfo: DownloadInfo,
        newSpiderInfo: SpiderInfo,
    ) {
        val oldDir = SpiderDen.getGalleryDownloadDir(oldGid)?.takeIf { it.isDirectory } ?: return
        val oldSpiderFile = oldDir.findFile(SpiderQueen.SPIDER_INFO_FILENAME)
        val oldSpiderInfo = oldSpiderFile?.let { readFromUniFile(it) } ?: readFromCache(oldGid) ?: return
        if (oldSpiderInfo.pTokenMap.isEmpty()) return

        if (newSpiderInfo.pTokenMap.size != newSpiderInfo.pages && !newSpiderInfo.token.isNullOrEmpty() && EhUtils.isMPVAvailable) {
            runSuspendCatching {
                EhEngine.getPTokenFromMultiPageViewer(
                    newSpiderInfo.gid,
                    newSpiderInfo.token!!,
                    SpiderQueen.GET_FULL_HASH,
                ).forEachIndexed { index, pToken ->
                    newSpiderInfo.pTokenMap[index] = pToken
                }
            }
        }
        if (oldSpiderInfo.pTokenMap.size != oldSpiderInfo.pages && !oldSpiderInfo.token.isNullOrEmpty() && EhUtils.isMPVAvailable) {
            runSuspendCatching {
                EhEngine.getPTokenFromMultiPageViewer(
                    oldSpiderInfo.gid,
                    oldSpiderInfo.token!!,
                    SpiderQueen.GET_FULL_HASH,
                ).forEachIndexed { index, pToken ->
                    oldSpiderInfo.pTokenMap[index] = pToken
                }
            }
        }

        val oldHashMap = oldSpiderInfo.pTokenMap.entries.associateBy({ it.value }, { it.key })
        val den = SpiderDen(newGalleryInfo).apply {
            downloadDir = newDir
            mode = SpiderQueen.MODE_DOWNLOAD
        }
        for (index in 0 until newSpiderInfo.pages) {
            if (SpiderDen.findImageFile(newDir, index) != null) continue
            val pToken = newSpiderInfo.pTokenMap[index] ?: continue
            val oldIndex = oldHashMap[pToken] ?: oldHashMap[pToken.take(10)] ?: continue
            den.copyFromUniFileToDownloadDir(oldDir, oldIndex, index)
        }
    }

    private const val MAX_PARENT_CHAIN_DEPTH = 5
    private val autoMergeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val autoMergeChannel = Channel<GalleryInfo>(Channel.UNLIMITED)

    init {
        autoMergeScope.launch {
            for (gi in autoMergeChannel) {
                processQueuedAutoMerge(gi)
            }
        }
    }

    fun scheduleSilentAutoMerge(galleryInfo: GalleryInfo) {
        autoMergeChannel.trySend(galleryInfo)
    }

    fun findKnownOldVersionInDownloads(galleryInfo: GalleryInfo): Long? {
        val selfGid = galleryInfo.gid
        val detailParent = (galleryInfo as? GalleryDetail)?.parent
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
        for (info in DownloadManager.allDownloadInfoList) {
            if (info.gid == selfGid) continue
            val cachedDetail = EhApplication.galleryDetailCache[info.gid] ?: continue
            if (cachedDetail.newerVersions.any { it.gid == selfGid }) {
                return info.gid
            }
        }
        return null
    }

    suspend fun findOlderVersionInDownloads(
        galleryInfo: GalleryInfo,
        spiderInfo: SpiderInfo,
        hasLocalDownloadFile: Boolean,
    ): Long? {
        withUIContext { findKnownOldVersionInDownloads(galleryInfo) }?.let { return it }

        var parentUrl: String? = spiderInfo.parentUrl
            ?: (galleryInfo as? GalleryDetail)?.parent?.takeIf { it.isNotEmpty() }
            ?: EhApplication.galleryDetailCache[galleryInfo.gid]?.parent?.takeIf { it.isNotEmpty() }

        if (parentUrl == null && !hasLocalDownloadFile && !galleryInfo.token.isNullOrEmpty()) {
            val fetched = fetchParentUrl(galleryInfo.gid, galleryInfo.token!!)
            spiderInfo.parentUrl = fetched.orEmpty()
            parentUrl = spiderInfo.parentUrl
        }
        if (parentUrl.isNullOrEmpty()) {
            return null
        }

        val visited = HashSet<Long>().apply { add(galleryInfo.gid) }
        var currentParentUrl: String? = parentUrl
        var depth = 0
        while (!currentParentUrl.isNullOrEmpty() && depth < MAX_PARENT_CHAIN_DEPTH) {
            val parsed = GalleryDetailUrlParser.parse(currentParentUrl) ?: break
            if (!visited.add(parsed.gid)) break
            val inDownloads = withUIContext { DownloadManager.containDownloadInfo(parsed.gid) }
            if (inDownloads) {
                return parsed.gid
            }
            depth++
            if (depth >= MAX_PARENT_CHAIN_DEPTH) break
            val cachedParent = EhApplication.galleryDetailCache[parsed.gid]?.parent
                ?: readFromCache(parsed.gid)?.parentUrl
            if (cachedParent != null) {
                currentParentUrl = cachedParent
            } else {
                delay(maxOf(500L, Settings.downloadDelay.toLong()))
                currentParentUrl = fetchParentUrl(parsed.gid, parsed.token)
            }
        }
        return null
    }

    private suspend fun fetchParentUrl(gid: Long, token: String): String? {
        val url = EhUrl.getGalleryDetailUrl(gid, token, 0, false)
        val request = EhRequestBuilder(url, EhUrl.referer).build()
        return runSuspendCatching {
            okHttpClient.newCall(request).executeAsync().use { response ->
                if (response.code == 429 || response.code == 503 || !response.isSuccessful) {
                    return@use null
                }
                val body = response.body.string()
                if (body.contains("Your IP address has been temporarily banned", ignoreCase = true) ||
                    body.contains("excessive pageloads", ignoreCase = true) ||
                    (body.isEmpty() && !EhUtils.isExHentai)
                ) {
                    return@use null
                }
                GalleryDetailParser.parseParent(body)
            }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            e.printStackTrace()
            null
        }
    }

    private suspend fun processQueuedAutoMerge(gi: GalleryInfo) {
        runSuspendCatching {
            delay(350L)
            val shouldSkipInitial = withUIContext {
                !DownloadManager.containDownloadInfo(gi.gid) ||
                    DownloadManager.getPendingUpgradeFrom(gi.gid) != null ||
                    SpiderQueen.getActiveSpiderQueen(gi.gid) != null
            }
            if (shouldSkipInitial) return

            var spiderInfo = readFromCache(gi.gid)
            if (spiderInfo == null || spiderInfo.parentUrl == null) {
                val token = gi.token
                if (!token.isNullOrEmpty()) {
                    delay(maxOf(1000L, Settings.downloadDelay.toLong()))
                    val stillEligible = withUIContext {
                        DownloadManager.containDownloadInfo(gi.gid) &&
                            DownloadManager.getPendingUpgradeFrom(gi.gid) == null &&
                            SpiderQueen.getActiveSpiderQueen(gi.gid) == null
                    }
                    if (!stillEligible) return

                    val url = EhUrl.getGalleryDetailUrl(
                        gi.gid,
                        token,
                        0,
                        false,
                        SpiderQueen.GET_FULL_HASH,
                    )
                    val request = EhRequestBuilder(url, EhUrl.referer).build()
                    val fetchedInfo = okHttpClient.newCall(request).executeAsync().use { response ->
                        if (response.code == 429 || response.code == 503 || !response.isSuccessful) {
                            return@use null
                        }
                        val body = response.body.string()
                        if (body.contains("Your IP address has been temporarily banned", ignoreCase = true) ||
                            body.contains("excessive pageloads", ignoreCase = true) ||
                            (body.isEmpty() && !EhUtils.isExHentai)
                        ) {
                            return@use null
                        }
                        val pages = GalleryDetailParser.parsePages(body)
                        val parentUrl = GalleryDetailParser.parseParent(body).orEmpty()
                        val info = SpiderInfo(gi.gid, token, pages, parentUrl = parentUrl)
                        SpiderQueen.readPreviews(body, 0, info)
                        info.saveToCache()
                        info
                    }
                    if (fetchedInfo != null) {
                        spiderInfo = fetchedInfo
                    }
                }
            }

            val resolvedSpiderInfo = spiderInfo ?: SpiderInfo(gi.gid, gi.token, 0)
            val oldGid = findOlderVersionInDownloads(gi, resolvedSpiderInfo, hasLocalDownloadFile = false)
                ?: return
            if (oldGid == gi.gid) return

            val canAttach = withUIContext {
                DownloadManager.containDownloadInfo(gi.gid) &&
                    DownloadManager.containDownloadInfo(oldGid) &&
                    SpiderQueen.getActiveSpiderQueen(gi.gid) == null
            }
            if (!canAttach) return

            val oldQueen = withUIContext { SpiderQueen.getActiveSpiderQueen(oldGid) }
            oldQueen?.flushSpiderInfoNow()
            val oldStartPage = readStartPage(oldGid)
            if (resolvedSpiderInfo.pages > 0) {
                resolvedSpiderInfo.upgradeFrom = oldGid
                val maxPageIndex = (resolvedSpiderInfo.pages - 1).coerceAtLeast(0)
                resolvedSpiderInfo.startPage = maxOf(resolvedSpiderInfo.startPage, oldStartPage).coerceIn(0, maxPageIndex)
                resolvedSpiderInfo.saveToCache()
            }
            DownloadManager.recordPendingUpgradeFrom(gi.gid, oldGid)
            withUIContext {
                DownloadManager.attachAutoMergeUpgrade(oldGid, gi.gid)
            }
        }.onFailure { e ->
            if (e is CancellationException) throw e
            e.printStackTrace()
        }
    }

    internal fun readStartPage(gid: Long): Int = SpiderDen.getGalleryDownloadDir(gid)
        ?.findFile(SpiderQueen.SPIDER_INFO_FILENAME)
        ?.let { readFromUniFile(it)?.startPage }
        ?: readFromCache(gid)?.startPage
        ?: 0

    fun cleanupFailedUpgrade(newGid: Long) {
        runCatching {
            SpiderDen.getGalleryDownloadDir(newGid)?.takeIf { it.exists() }?.delete()
            DownloadManager.removeDownloadDirname(newGid)
        }
    }
}
