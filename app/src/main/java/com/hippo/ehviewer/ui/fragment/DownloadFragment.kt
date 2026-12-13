/*
 * Copyright 2016 Hippo Seven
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
package com.hippo.ehviewer.ui.fragment

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import com.hippo.ehviewer.AppConfig
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.keepalive.KeepAlive
import com.hippo.ehviewer.ui.keepNoMediaFileStatus
import com.hippo.ehviewer.ui.scene.BaseScene
import com.hippo.unifile.UniFile
import com.hippo.util.ExceptionUtils
import android.view.LayoutInflater
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Spinner
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.download.DownloadLabelRule
import com.hippo.ehviewer.download.DownloadLabelRuleManager
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.spider.HathRegionSwitcher
import com.hippo.util.launchIO
import com.hippo.util.launchNonCancellable

class DownloadFragment : BasePreferenceFragment() {
    private var mDownloadLocation: Preference? = null
    private var mBatteryOptimization: Preference? = null
    private var mDownloadLabelRules: Preference? = null
    private var pickImageDirLauncher = registerForActivityResult<Uri?, Uri>(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri: Uri? ->
        if (treeUri != null) {
            requireActivity().contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            val uniFile = UniFile.fromTreeUri(requireActivity(), treeUri)
            if (uniFile != null) {
                Settings.putDownloadLocation(uniFile)
                lifecycleScope.launchNonCancellable {
                    keepNoMediaFileStatus()
                }
                onUpdateDownloadLocation()
            } else {
                showTip(
                    R.string.settings_download_cant_get_download_location,
                    BaseScene.LENGTH_SHORT,
                )
            }
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.download_settings)
        mDownloadLocation = findPreference(Settings.KEY_DOWNLOAD_LOCATION)
        val mediaScan = findPreference<Preference>(Settings.KEY_MEDIA_SCAN)
        val multiThreadDownload = findPreference<Preference>(Settings.KEY_MULTI_THREAD_DOWNLOAD)
        val downloadDelay = findPreference<Preference>(Settings.KEY_DOWNLOAD_DELAY)
        val preloadImage = findPreference<Preference>(Settings.KEY_PRELOAD_IMAGE)
        val downloadOriginImage = findPreference<Preference>(Settings.KEY_DOWNLOAD_ORIGIN_IMAGE)
        mDownloadLocation?.onPreferenceClickListener = this
        mBatteryOptimization = findPreference(Settings.KEY_BATTERY_OPTIMIZATION)
        mBatteryOptimization?.onPreferenceClickListener = this
        findPreference<Preference>(Settings.KEY_STARTUP_MANAGER)?.onPreferenceClickListener = this
        findPreference<Preference>(Settings.KEY_KEEP_ALIVE)?.onPreferenceChangeListener = this
        mediaScan!!.onPreferenceChangeListener = this
        multiThreadDownload!!.setSummaryProvider {
            getString(R.string.settings_download_concurrency_summary, (it as ListPreference).entry)
        }
        downloadDelay!!.setSummaryProvider {
            getString(R.string.settings_download_download_delay_summary, (it as ListPreference).entry)
        }
        preloadImage!!.setSummaryProvider {
            getString(R.string.settings_download_preload_image_summary, (it as ListPreference).entry)
        }
        downloadOriginImage!!.setSummaryProvider {
            getString(R.string.settings_download_download_origin_image_summary, (it as ListPreference).entry)
        }
        val primaryHath = findPreference<ListPreference>(Settings.KEY_PRIMARY_HATH_REGION)
        primaryHath?.setSummaryProvider { (it as ListPreference).entry }
        primaryHath?.setOnPreferenceChangeListener { _, newValue ->
            val region = newValue as? String
            if (!region.isNullOrBlank()) {
                launchIO { HathRegionSwitcher.switchRegion(region) }
            }
            true
        }
        findPreference<ListPreference>(Settings.KEY_SECONDARY_HATH_REGION)?.setSummaryProvider {
            (it as ListPreference).entry
        }
        mDownloadLabelRules = findPreference(KEY_DOWNLOAD_LABEL_RULES)
        mDownloadLabelRules?.onPreferenceClickListener = this
        onUpdateDownloadLocation()
        onUpdateDownloadLabelRulesSummary()
    }

    override fun onResume() {
        super.onResume()
        mBatteryOptimization?.setSummary(
            if (KeepAlive.isIgnoringBatteryOptimizations(requireContext())) {
                R.string.settings_battery_optimization_summary_on
            } else {
                R.string.settings_battery_optimization_summary_off
            },
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        mDownloadLocation = null
        mBatteryOptimization = null
        mDownloadLabelRules = null
    }

    private fun onUpdateDownloadLocation() {
        val file = Settings.downloadLocation
        if (mDownloadLocation != null) {
            if (file != null) {
                mDownloadLocation!!.summary = file.uri.toString()
            } else {
                mDownloadLocation!!.setSummary(R.string.settings_download_invalid_download_location)
            }
        }
    }

    override fun onPreferenceClick(preference: Preference): Boolean {
        val key = preference.key
        if (Settings.KEY_BATTERY_OPTIMIZATION == key) {
            KeepAlive.requestIgnoreBatteryOptimizations(requireActivity())
            return true
        }
        if (KEY_DOWNLOAD_LABEL_RULES == key) {
            showDownloadLabelRulesDialog()
            return true
        }
        if (Settings.KEY_STARTUP_MANAGER == key) {
            KeepAlive.openStartupManager(requireActivity())
            return true
        }
        if (Settings.KEY_DOWNLOAD_LOCATION == key) {
            val file = Settings.downloadLocation
            if (file != null &&
                !UniFile.isFileUri(Settings.downloadLocation!!.uri)
            ) {
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.settings_download_download_location)
                    .setMessage(file.uri.toString())
                    .setPositiveButton(R.string.settings_download_pick_new_location) { _, _ -> openDirPickerL() }
                    .setNeutralButton(R.string.settings_download_reset_location) { _, _ ->
                        val uniFile = UniFile.fromFile(AppConfig.getDefaultDownloadDir())
                        if (uniFile != null) {
                            Settings.putDownloadLocation(uniFile)
                            lifecycleScope.launchNonCancellable {
                                keepNoMediaFileStatus()
                            }
                            onUpdateDownloadLocation()
                        } else {
                            showTip(
                                R.string.settings_download_cant_get_download_location,
                                BaseScene.LENGTH_SHORT,
                            )
                        }
                    }
                    .show()
            } else {
                openDirPickerL()
            }
            return true
        }
        return false
    }

    private fun openDirPickerL() {
        try {
            pickImageDirLauncher.launch(null)
        } catch (e: Throwable) {
            ExceptionUtils.throwIfFatal(e)
            showTip(R.string.error_cant_find_activity, BaseScene.LENGTH_SHORT)
        }
    }

    override fun onPreferenceChange(preference: Preference, newValue: Any): Boolean {
        val key = preference.key
        if (Settings.KEY_KEEP_ALIVE == key) {
            if (newValue is Boolean) {
                KeepAlive.update(requireContext(), newValue)
            }
            return true
        }
        if (Settings.KEY_MEDIA_SCAN == key) {
            if (newValue is Boolean) {
                lifecycleScope.launchNonCancellable {
                    keepNoMediaFileStatus()
                }
            }
            return true
        }
        return false
    }

    private fun onUpdateDownloadLabelRulesSummary() {
        val pref = mDownloadLabelRules ?: return
        val ctx = context ?: return
        val rules = DownloadLabelRuleManager.getRules(ctx)
        val enabledCount = rules.count { it.enabled && it.hasAnyCondition() }
        pref.summary = if (rules.isEmpty()) {
            getString(R.string.settings_download_label_rules_summary_empty)
        } else {
            getString(R.string.settings_download_label_rules_summary, enabledCount, rules.size)
        }
    }

    private fun getLanguageDisplayName(code: String): String = when (code) {
        "ZH" -> getString(R.string.download_label_rule_lang_zh)
        "JA" -> getString(R.string.download_label_rule_lang_ja)
        "EN" -> getString(R.string.download_label_rule_lang_en)
        "KO" -> getString(R.string.download_label_rule_lang_ko)
        "RU" -> getString(R.string.download_label_rule_lang_ru)
        "ES" -> getString(R.string.download_label_rule_lang_es)
        "FR" -> getString(R.string.download_label_rule_lang_fr)
        else -> getString(R.string.download_label_rule_any)
    }

    private fun getCategoryDisplayName(cat: Int): String = if (cat <= 0) {
        getString(R.string.download_label_rule_any)
    } else {
        EhUtils.getCategory(cat)
    }

    private fun formatRuleSummary(index: Int, rule: DownloadLabelRule): String {
        val parts = ArrayList<String>(4)
        if (rule.language.isNotEmpty()) {
            parts.add(getLanguageDisplayName(rule.language))
        }
        if (rule.category > 0) {
            parts.add(getCategoryDisplayName(rule.category))
        }
        if (rule.minPages > 0 || rule.maxPages > 0) {
            val pageStr = when {
                rule.minPages > 0 && rule.maxPages > 0 -> "${rule.minPages}~${rule.maxPages}P"
                rule.minPages > 0 -> "≥${rule.minPages}P"
                else -> "≤${rule.maxPages}P"
            }
            parts.add(pageStr)
        }
        if (rule.keywords.isNotBlank()) {
            parts.add(rule.keywords.trim())
        }
        val modeTag = if (rule.matchAll) {
            getString(R.string.download_label_rule_mode_all_short)
        } else {
            getString(R.string.download_label_rule_mode_any_short)
        }
        val joiner = if (rule.matchAll) " + " else " / "
        val target = rule.targetLabel ?: getString(R.string.default_download_label_name)
        val statusPrefix = if (rule.enabled) "" else "[${getString(R.string.download_label_rule_disabled_short)}] "
        return "${index + 1}. $statusPrefix[$modeTag] ${parts.joinToString(joiner)} → $target"
    }

    private fun showDownloadLabelRulesDialog() {
        val ctx = context ?: return
        val rules = DownloadLabelRuleManager.getRules(ctx)
        val builder = AlertDialog.Builder(ctx)
            .setTitle(R.string.settings_download_label_rules)
            .setPositiveButton(R.string.download_label_rule_add) { _, _ ->
                showEditDownloadLabelRuleDialog(null)
            }
            .setNegativeButton(android.R.string.cancel, null)

        if (rules.isEmpty()) {
            builder.setMessage(R.string.download_label_rule_empty_hint)
        } else {
            val items = rules.mapIndexed { idx, r -> formatRuleSummary(idx, r) }.toTypedArray()
            builder.setItems(items) { _, which ->
                showRuleActionDialog(rules, which)
            }
        }
        builder.show()
    }

    private fun showRuleActionDialog(rules: List<DownloadLabelRule>, index: Int) {
        val ctx = context ?: return
        val rule = rules.getOrNull(index) ?: return
        val actions = ArrayList<Pair<String, () -> Unit>>()
        actions.add(
            getString(R.string.download_label_rule_edit) to {
                showEditDownloadLabelRuleDialog(rule)
            },
        )
        actions.add(
            getString(
                if (rule.enabled) R.string.download_label_rule_disable else R.string.download_label_rule_enable,
            ) to {
                DownloadLabelRuleManager.toggleRuleEnabled(rule.id, ctx)
                onUpdateDownloadLabelRulesSummary()
                showDownloadLabelRulesDialog()
            },
        )
        if (index > 0) {
            actions.add(
                getString(R.string.download_label_rule_move_up) to {
                    DownloadLabelRuleManager.moveRule(index, index - 1, ctx)
                    onUpdateDownloadLabelRulesSummary()
                    showDownloadLabelRulesDialog()
                },
            )
        }
        if (index < rules.lastIndex) {
            actions.add(
                getString(R.string.download_label_rule_move_down) to {
                    DownloadLabelRuleManager.moveRule(index, index + 1, ctx)
                    onUpdateDownloadLabelRulesSummary()
                    showDownloadLabelRulesDialog()
                },
            )
        }
        actions.add(
            getString(R.string.download_label_rule_delete) to {
                DownloadLabelRuleManager.deleteRule(rule.id, ctx)
                onUpdateDownloadLabelRulesSummary()
                showDownloadLabelRulesDialog()
            },
        )

        AlertDialog.Builder(ctx)
            .setTitle(formatRuleSummary(index, rule))
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second.invoke()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                showDownloadLabelRulesDialog()
            }
            .show()
    }

    private fun showEditDownloadLabelRuleDialog(existing: DownloadLabelRule?) {
        val ctx = context ?: return
        val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_download_label_rule, null)
        val spinnerMatchMode = view.findViewById<Spinner>(R.id.spinner_match_mode)
        val spinnerTargetLabel = view.findViewById<Spinner>(R.id.spinner_target_label)
        val spinnerLanguage = view.findViewById<Spinner>(R.id.spinner_language)
        val spinnerCategory = view.findViewById<Spinner>(R.id.spinner_category)
        val editMinPages = view.findViewById<EditText>(R.id.edit_min_pages)
        val editMaxPages = view.findViewById<EditText>(R.id.edit_max_pages)
        val editKeywords = view.findViewById<EditText>(R.id.edit_keywords)

        val matchModeLabels = listOf(
            getString(R.string.download_label_rule_mode_all),
            getString(R.string.download_label_rule_mode_any),
        )
        spinnerMatchMode.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, matchModeLabels)
        spinnerMatchMode.setSelection(if (existing == null || existing.matchAll) 0 else 1)

        val labelValues = ArrayList<String?>()
        val labelNames = ArrayList<String>()
        labelValues.add(null)
        labelNames.add(getString(R.string.default_download_label_name))
        DownloadManager.labelList.mapNotNull { it.label }.forEach { label ->
            labelValues.add(label)
            labelNames.add(label)
        }
        spinnerTargetLabel.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, labelNames)
        val existingLabelIdx = labelValues.indexOf(existing?.targetLabel)
        if (existingLabelIdx >= 0) {
            spinnerTargetLabel.setSelection(existingLabelIdx)
        }

        val langCodes = DownloadLabelRuleManager.SUPPORTED_LANGUAGES
        val langNames = langCodes.map { getLanguageDisplayName(it) }
        spinnerLanguage.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, langNames)
        val existingLangIdx = langCodes.indexOf(existing?.language ?: "")
        if (existingLangIdx >= 0) {
            spinnerLanguage.setSelection(existingLangIdx)
        }

        val catValues = DownloadLabelRuleManager.SUPPORTED_CATEGORIES
        val catNames = catValues.map { getCategoryDisplayName(it) }
        spinnerCategory.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, catNames)
        val existingCatIdx = catValues.indexOf(existing?.category ?: 0)
        if (existingCatIdx >= 0) {
            spinnerCategory.setSelection(existingCatIdx)
        }

        if (existing != null) {
            if (existing.minPages > 0) editMinPages.setText(existing.minPages.toString())
            if (existing.maxPages > 0) editMaxPages.setText(existing.maxPages.toString())
            if (existing.keywords.isNotBlank()) editKeywords.setText(existing.keywords)
        }

        val dialog = AlertDialog.Builder(ctx)
            .setTitle(if (existing == null) R.string.download_label_rule_add else R.string.download_label_rule_edit)
            .setView(view)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                showDownloadLabelRulesDialog()
            }
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val matchAll = spinnerMatchMode.selectedItemPosition == 0
                val targetLabel = labelValues.getOrNull(spinnerTargetLabel.selectedItemPosition)
                val language = langCodes.getOrNull(spinnerLanguage.selectedItemPosition).orEmpty()
                val category = catValues.getOrNull(spinnerCategory.selectedItemPosition) ?: 0
                val minPages = editMinPages.text.toString().trim().toIntOrNull()?.takeIf { it > 0 } ?: -1
                val maxPages = editMaxPages.text.toString().trim().toIntOrNull()?.takeIf { it > 0 } ?: -1
                val keywords = editKeywords.text.toString().trim()

                val newRule = DownloadLabelRule(
                    id = existing?.id ?: System.currentTimeMillis(),
                    enabled = existing?.enabled ?: true,
                    matchAll = matchAll,
                    language = language,
                    minPages = minPages,
                    maxPages = maxPages,
                    category = category,
                    keywords = keywords,
                    targetLabel = targetLabel,
                )
                if (!newRule.hasAnyCondition()) {
                    showTip(R.string.download_label_rule_need_condition, BaseScene.LENGTH_SHORT)
                    return@setOnClickListener
                }
                if (minPages > 0 && maxPages > 0 && minPages > maxPages) {
                    showTip(R.string.download_label_rule_invalid_pages, BaseScene.LENGTH_SHORT)
                    return@setOnClickListener
                }
                DownloadLabelRuleManager.addOrUpdateRule(newRule, ctx)
                onUpdateDownloadLabelRulesSummary()
                dialog.dismiss()
                showDownloadLabelRulesDialog()
            }
        }
        dialog.show()
    }

    companion object {
        private const val KEY_DOWNLOAD_LABEL_RULES = "download_label_rules"
    }

    override val fragmentTitle: Int
        get() = R.string.settings_download
}
