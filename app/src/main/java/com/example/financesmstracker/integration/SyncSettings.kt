package com.example.financesmstracker.integration

import android.content.Context
import com.example.financesmstracker.BuildConfig

class SyncSettings(context: Context) {
    private val prefs = context.getSharedPreferences("finance_sync", Context.MODE_PRIVATE)

    fun baseUrl(): String = prefs.getString(KEY_BASE_URL, null) ?: BuildConfig.FINANCE_SYNC_URL
    fun token(): String = prefs.getString(KEY_TOKEN, null) ?: BuildConfig.FINANCE_SYNC_TOKEN

    fun save(baseUrl: String, token: String) {
        prefs.edit()
            .putString(KEY_BASE_URL, baseUrl.trimEnd('/'))
            .putString(KEY_TOKEN, token)
            .apply()
    }

    fun hasSplitwiseGroups(): Boolean =
        prefs.contains(KEY_SPLITWISE_GROUP_1) || prefs.contains(KEY_SPLITWISE_GROUP_2)

    fun splitwiseGroup1Minor(): Long = prefs.getLong(KEY_SPLITWISE_GROUP_1, 0L)

    fun splitwiseGroup2Minor(): Long = prefs.getLong(KEY_SPLITWISE_GROUP_2, 0L)

    fun splitwiseGroup3Minor(): Long = prefs.getLong(KEY_SPLITWISE_GROUP_3, 0L)

    fun saveSplitwiseGroups(group1Minor: Long, group2Minor: Long, group3Minor: Long) {
        prefs.edit()
            .putLong(KEY_SPLITWISE_GROUP_1, group1Minor)
            .putLong(KEY_SPLITWISE_GROUP_2, group2Minor)
            .putLong(KEY_SPLITWISE_GROUP_3, group3Minor)
            .apply()
    }

    companion object {
        private const val KEY_BASE_URL = "oracle_base_url"
        private const val KEY_TOKEN = "oracle_sync_token"
        private const val KEY_SPLITWISE_GROUP_1 = "splitwise_group_1_minor"
        private const val KEY_SPLITWISE_GROUP_2 = "splitwise_group_2_minor"
        private const val KEY_SPLITWISE_GROUP_3 = "splitwise_group_3_minor"
    }
}
