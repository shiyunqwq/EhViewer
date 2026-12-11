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
package com.hippo.ehviewer.preference

import android.content.Context
import android.content.DialogInterface
import android.util.AttributeSet
import android.view.LayoutInflater
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.snackbar.Snackbar
import com.hippo.ehviewer.GetText
import com.hippo.ehviewer.R
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.DownloadUpdateChecker
import com.hippo.ehviewer.download.GalleryUpgradeHelper
import com.hippo.ehviewer.ui.SettingsActivity
import com.hippo.preference.DialogPreference
import com.hippo.util.withUIContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CheckUpdateDownloadPreference(
    context: Context,
    attrs: AttributeSet? = null,
) : DialogPreference(context, attrs) {

    override fun onPrepareDialogBuilder(builder: AlertDialog.Builder) {
        if (DownloadUpdateChecker.isRunning()) {
            builder.setTitle(R.string.settings_download_check_update)
                .setMessage(R.string.download_update_running_in_background)
                .setPositiveButton(R.string.download_update_keep_background, null)
                .setNegativeButton(R.string.download_update_stop_background) { _: DialogInterface, _: Int ->
                    DownloadUpdateChecker.cancelActiveJob(context)
                }
        } else {
            builder.setTitle(R.string.settings_download_check_update)
                .setMessage(R.string.settings_download_check_update_confirm)
                .setPositiveButton(android.R.string.ok) { _: DialogInterface, _: Int ->
                    startCheckUpdate()
                }
                .setNegativeButton(android.R.string.cancel, null)
        }
    }

    private fun startCheckUpdate() {
        if (DownloadUpdateChecker.isRunning()) {
            showTip(GetText.getString(R.string.settings_download_check_update_running))
            return
        }
        val appContext = context.applicationContext
        val notifTitle = appContext.getString(R.string.settings_download_check_update)
        val inBackground = AtomicBoolean(false)
        val lastChecked = AtomicInteger(0)
        val lastTotal = AtomicInteger(0)
        val lastFound = AtomicInteger(0)

        val dialogView = LayoutInflater.from(context)
            .inflate(R.layout.preference_dialog_check_update, null)
        val progressText = dialogView.findViewById<TextView>(R.id.progress_text)
        val progressDialog = AlertDialog.Builder(context)
            .setTitle(R.string.settings_download_check_update)
            .setView(dialogView)
            .setCancelable(false)
            .setPositiveButton(R.string.download_update_run_in_background) { d, _ ->
                inBackground.set(true)
                d.dismiss()
                DownloadUpdateChecker.showProgressNotification(
                    appContext,
                    notifTitle,
                    lastChecked.get(),
                    lastTotal.get(),
                    lastFound.get(),
                )
                showTip(appContext.getString(R.string.download_update_moved_to_background))
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                DownloadUpdateChecker.cancelActiveJob(appContext)
            }
            .show()

        val job = DownloadUpdateChecker.backgroundScope.launch {
            val updatedCount = AtomicInteger(0)
            val failedCount = AtomicInteger(0)
            var total = 0
            var cancelled = false
            var rateLimited = false
            val foundCount = AtomicInteger(0)
            try {
                val downloadList = withUIContext {
                    ArrayList(DownloadManager.allDownloadInfoList)
                }
                total = downloadList.size
                lastTotal.set(total)
                if (total == 0) {
                    return@launch
                }
                val processedOldGids = ConcurrentHashMap.newKeySet<Long>()
                val checkResult = DownloadUpdateChecker.check(
                    context = appContext,
                    infos = downloadList,
                    skipRecentlyChecked = true,
                    onFoundUpdate = { oldGid, latestGid, latestToken ->
                        if (latestGid != oldGid && processedOldGids.add(oldGid)) {
                            when (
                                val result = GalleryUpgradeHelper.upgradeGallery(
                                    appContext,
                                    oldGid,
                                    latestGid,
                                    latestToken,
                                )
                            ) {
                                is GalleryUpgradeHelper.UpgradeResult.Success,
                                is GalleryUpgradeHelper.UpgradeResult.Merged,
                                -> {
                                    updatedCount.incrementAndGet()
                                }

                                is GalleryUpgradeHelper.UpgradeResult.ForegroundServiceNotAllowed -> {
                                    withUIContext {
                                        DownloadManager.startDownload(
                                            result.galleryDetail,
                                            result.label,
                                            result.time,
                                            oldGid,
                                        )
                                    }
                                    updatedCount.incrementAndGet()
                                }

                                is GalleryUpgradeHelper.UpgradeResult.Failed -> {
                                    processedOldGids.remove(oldGid)
                                    failedCount.incrementAndGet()
                                }
                            }
                        }
                    },
                    onProgress = { checked, totalCount, found ->
                        lastChecked.set(checked)
                        lastTotal.set(totalCount)
                        lastFound.set(found)
                        foundCount.set(found)
                        if (inBackground.get()) {
                            DownloadUpdateChecker.showProgressNotification(
                                appContext,
                                notifTitle,
                                checked,
                                totalCount,
                                found,
                            )
                        } else {
                            withUIContext {
                                progressText.text = GetText.getString(
                                    R.string.settings_download_check_update_progress,
                                    checked,
                                    totalCount,
                                    found,
                                )
                            }
                        }
                    },
                )
                rateLimited = checkResult.rateLimited
                foundCount.set(checkResult.found)
                failedCount.addAndGet(checkResult.failed)
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } finally {
                if (DownloadUpdateChecker.activeJob == currentCoroutineContext()[Job]) {
                    DownloadUpdateChecker.activeJob = null
                }
                withContext(NonCancellable + Dispatchers.Main) {
                    runCatching {
                        if (progressDialog.isShowing) {
                            progressDialog.dismiss()
                        }
                    }
                    val updated = updatedCount.get()
                    val failed = failedCount.get()
                    val msg = when {
                        total == 0 -> GetText.getString(R.string.settings_download_check_update_empty)
                        cancelled -> GetText.getString(R.string.settings_download_check_update_cancelled, updated)
                        rateLimited -> GetText.getString(R.string.download_update_rate_limited, foundCount.get())
                        updated > 0 -> GetText.getString(R.string.settings_download_check_update_found, updated)
                        failed > 0 -> GetText.getString(R.string.settings_download_check_update_done_with_errors, failed)
                        else -> GetText.getString(R.string.settings_download_check_update_none)
                    }
                    if (inBackground.get()) {
                        DownloadUpdateChecker.showCompletedNotification(appContext, notifTitle, msg)
                    } else {
                        DownloadUpdateChecker.cancelNotification(appContext)
                        showTip(msg)
                    }
                }
            }
        }
        DownloadUpdateChecker.activeJob = job
    }

    private fun showTip(msg: String) {
        (context as? SettingsActivity)?.showTip(msg, Snackbar.LENGTH_LONG)
    }
}
