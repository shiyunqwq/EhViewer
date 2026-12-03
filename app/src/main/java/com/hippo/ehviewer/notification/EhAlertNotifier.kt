/*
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
package com.hippo.ehviewer.notification

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.R
import com.hippo.ehviewer.ui.MainActivity

/**
 * Posts heads-up alerts when the IP is banned or the image quota (509) is exhausted.
 * The same alert is posted at most once per [THROTTLE_MS].
 */
object EhAlertNotifier {
    private const val ID_IP_BANNED = 101
    private const val ID_QUOTA_EXCEEDED = 102
    private const val THROTTLE_MS = 10 * 60 * 1000L
    private val PATTERN_EXPIRES = Regex("expires in ([^.<\\n]+)", RegexOption.IGNORE_CASE)
    private val lastPosted = HashMap<Int, Long>()

    fun notifyIpBanned(body: String?) {
        val context = EhApplication.application
        var text = context.getString(R.string.alert_ip_banned_text)
        body?.let { PATTERN_EXPIRES.find(it) }?.groupValues?.get(1)?.trim()?.let {
            text += "\n" + context.getString(R.string.alert_ip_banned_expires, it)
        }
        post(ID_IP_BANNED, context.getString(R.string.alert_ip_banned_title), text)
    }

    fun notifyQuotaExceeded() {
        val context = EhApplication.application
        post(
            ID_QUOTA_EXCEEDED,
            context.getString(R.string.stat_509_alert_title),
            context.getString(R.string.stat_509_alert_text),
        )
    }

    @Synchronized
    private fun post(id: Int, title: String, text: String) {
        val now = SystemClock.elapsedRealtime()
        val last = lastPosted[id]
        if (last != null && now - last < THROTTLE_MS) return
        val context = EhApplication.application
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        lastPosted[id] = now
        val channelId = "${context.packageName}.alert"
        val manager = NotificationManagerCompat.from(context)
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(channelId, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(context.getString(R.string.alert_channel_name))
                .build(),
        )
        val contentIntent = PendingIntent.getActivity(
            context,
            id,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_baseline_warning_24)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .build()
        try {
            manager.notify(id, notification)
        } catch (_: SecurityException) {
        }
    }
}
