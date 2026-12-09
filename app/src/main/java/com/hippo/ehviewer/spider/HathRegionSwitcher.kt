package com.hippo.ehviewer.spider

import android.util.Log
import com.hippo.ehviewer.EhApplication.Companion.okHttpClient
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhRequestBuilder
import com.hippo.ehviewer.client.EhUrl
import com.hippo.util.runSuspendCatching
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.FormBody
import okhttp3.coroutines.executeAsync
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.FormElement
import kotlin.time.Duration.Companion.seconds

/**
 * Safely switches only the H@H server region in E-Hentai/ExHentai uconfig.php
 * while preserving every other user setting verbatim via Jsoup FormElement.formData().
 */
object HathRegionSwitcher {
    private const val TAG = "HathRegionSwitcher"
    private val REQUEST_TIMEOUT = 15.seconds
    private val switchLock = Mutex()

    @Volatile
    private var currentAppliedRegion: String? = null

    @Volatile
    private var originalFieldName: String? = null

    @Volatile
    private var originalRawValue: String? = null

    private data class RegionControl(
        val form: FormElement,
        val fieldName: String,
        val currentValue: String?,
        val options: List<Pair<String, String>>, // (value, displayText)
    )

    private fun keywordsFor(regionCode: String): List<String> = when (regionCode) {
        "eu" -> listOf("europe")
        "asia" -> listOf("asia")
        "na" -> listOf("north america")
        "sa" -> listOf("south america")
        "oc" -> listOf("oceania")
        "af" -> listOf("africa")
        "auto" -> listOf("no preference", "auto", "default", "any")
        else -> emptyList()
    }

    private fun findRegionControl(html: String): RegionControl? {
        val doc = Jsoup.parse(html)
        for (form in doc.select("form").filterIsInstance<FormElement>()) {
            // Case 1: <select> dropdown containing Europe & Asia options
            for (select in form.select("select[name]")) {
                val opts = select.select("option").map { it.attr("value") to it.text().trim() }
                val joined = opts.joinToString(" ") { it.second.lowercase() }
                if ("europe" in joined && "asia" in joined) {
                    val selected = select.selectFirst("option[selected]")?.attr("value")
                        ?: opts.firstOrNull()?.first
                    return RegionControl(form, select.attr("name"), selected, opts)
                }
            }
            // Case 2: <input type="radio"> group containing Europe & Asia labels
            val radiosByName = form.select("input[type=radio][name]").groupBy { it.attr("name") }
            for ((name, radios) in radiosByName) {
                val opts = radios.map { radio ->
                    val labelText = extractRadioLabel(form, radio)
                    radio.attr("value") to labelText
                }
                val joined = opts.joinToString(" ") { it.second.lowercase() }
                if ("europe" in joined && "asia" in joined) {
                    val checked = radios.firstOrNull { it.hasAttr("checked") }?.attr("value")
                    return RegionControl(form, name, checked, opts)
                }
            }
        }
        return null
    }

    private fun extractRadioLabel(form: Element, radio: Element): String {
        val id = radio.attr("id")
        if (id.isNotEmpty()) {
            form.selectFirst("label[for=$id]")?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                return it
            }
        }
        radio.parent()?.takeIf { it.tagName().equals("label", ignoreCase = true) }?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }?.let { return it }
        return radio.nextSibling()?.toString()?.trim().orEmpty()
    }

    private fun matchOptionValue(options: List<Pair<String, String>>, regionCode: String): String? {
        val keywords = keywordsFor(regionCode)
        if (keywords.isEmpty()) return null
        return options.firstOrNull { (_, text) ->
            val lower = text.lowercase()
            keywords.any { kw -> kw in lower }
        }?.first
    }

    suspend fun switchRegion(regionCode: String): Boolean {
        if (regionCode.isBlank()) return false
        return switchLock.withLock {
            if (currentAppliedRegion == regionCode) return@withLock true
            applyRegionInternal(regionCode, rawOverrideValue = null)
        }
    }

    suspend fun restorePrimaryOrOriginal(): Boolean = switchLock.withLock {
        val primary = Settings.primaryHathRegion
        if (primary.isNotBlank()) {
            if (currentAppliedRegion == primary) return@withLock true
            return@withLock applyRegionInternal(primary, rawOverrideValue = null)
        }
        val origVal = originalRawValue ?: return@withLock false
        applyRegionInternal(regionCode = null, rawOverrideValue = origVal)
    }

    private suspend fun applyRegionInternal(regionCode: String?, rawOverrideValue: String?): Boolean {
        val url = EhUrl.uConfigUrl
        return runSuspendCatching {
            val html = withTimeout(REQUEST_TIMEOUT) {
                val getReq = EhRequestBuilder(url, EhUrl.referer).build()
                okHttpClient.newCall(getReq).executeAsync().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.body.string()
                }
            } ?: return@runSuspendCatching false

            val control = findRegionControl(html)
            if (control == null) {
                Log.w(TAG, "H@H region control not found in uconfig.php; aborting to preserve user settings")
                return@runSuspendCatching false
            }

            if (originalFieldName == null && control.currentValue != null) {
                originalFieldName = control.fieldName
                originalRawValue = control.currentValue
            }

            val targetValue = rawOverrideValue
                ?: regionCode?.let { matchOptionValue(control.options, it) }
            if (targetValue == null) {
                Log.w(TAG, "Target H@H region '$regionCode' not found in options: ${control.options}")
                return@runSuspendCatching false
            }

            if (control.currentValue == targetValue) {
                currentAppliedRegion = regionCode
                return@runSuspendCatching true
            }

            val bodyBuilder = FormBody.Builder()
            var replaced = false
            for (kv in control.form.formData()) {
                if (kv.key() == control.fieldName) {
                    if (!replaced) {
                        bodyBuilder.add(control.fieldName, targetValue)
                        replaced = true
                    }
                } else {
                    bodyBuilder.add(kv.key(), kv.value())
                }
            }
            if (!replaced) {
                bodyBuilder.add(control.fieldName, targetValue)
            }

            // Include submit button so uconfig.php persists the form
            val submit = control.form.selectFirst("input[type=submit][name=apply]")
                ?: control.form.selectFirst("input[type=submit][name]")
            val submitName = submit?.attr("name")?.takeIf { it.isNotEmpty() } ?: "apply"
            val submitValue = submit?.attr("value")?.takeIf { it.isNotEmpty() } ?: "Apply"
            bodyBuilder.add(submitName, submitValue)

            val ok = withTimeout(REQUEST_TIMEOUT) {
                val postReq = EhRequestBuilder(url, url)
                    .post(bodyBuilder.build())
                    .build()
                okHttpClient.newCall(postReq).executeAsync().use { it.isSuccessful }
            }
            if (ok) {
                currentAppliedRegion = regionCode
                Log.d(TAG, "Switched H@H region to ${regionCode ?: "original($targetValue)"}")
            }
            ok
        }.getOrElse {
            Log.w(TAG, "Failed to switch H@H region", it)
            false
        }
    }
}
