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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class CheckUpdateDownloadPreference(
    context: Context,
    attrs: AttributeSet? = null,
) : DialogPreference(context, attrs),
    CoroutineScope {
    override val coroutineContext = Dispatchers.IO + Job()

    override fun onPrepareDialogBuilder(builder: AlertDialog.Builder) {
        builder.setTitle(R.string.settings_download_check_update)
            .setMessage(R.string.settings_download_check_update_confirm)
            .setPositiveButton(android.R.string.ok) { _: DialogInterface, _: Int ->
                startCheckUpdate()
            }
            .setNegativeButton(android.R.string.cancel, null)
    }

    private fun startCheckUpdate() {
        if (singletonJob?.isActive == true) {
            showTip(GetText.getString(R.string.settings_download_check_update_running))
            return
        }
        val dialogView = LayoutInflater.from(context)
            .inflate(R.layout.preference_dialog_check_update, null)
        val progressText = dialogView.findViewById<TextView>(R.id.progress_text)
        val progressDialog = AlertDialog.Builder(context)
            .setTitle(R.string.settings_download_check_update)
            .setView(dialogView)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                singletonJob?.cancel()
            }
            .show()

        val appContext = context.applicationContext
        singletonJob = launch {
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
                if (total == 0) {
                    return@launch
                }
                val processedOldGids = ConcurrentHashMap.newKeySet<Long>()
                val checkResult = DownloadUpdateChecker.check(
                    context = appContext,
                    infos = downloadList,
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
                        foundCount.set(found)
                        withUIContext {
                            progressText.text = GetText.getString(
                                R.string.settings_download_check_update_progress,
                                checked,
                                totalCount,
                                found,
                            )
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
                    showTip(msg)
                }
            }
        }
    }

    private fun showTip(msg: String) {
        (context as? SettingsActivity)?.showTip(msg, Snackbar.LENGTH_LONG)
    }
}

private var singletonJob: Job? = null
