// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

/** Version metadata for content requests only. Login and account synchronization stay independent. */
internal enum class ContentProfile(val key: String) {
    COMMON("common"), SEARCH("search"), FEED("feed"), PLAYBACK("playback"), COMMENTS("comments");

    fun current(): UpstreamProfile = UpstreamRoutes.profile(key) ?: baseline

    fun applyTo(values: MutableMap<String, String>) {
        val profile = current()
        for (field in versionFields) values[field] = profile.versionCode
        values["version_name"] = profile.versionName
    }

    companion object {
        const val VERSION_CODE = "75132"
        const val VERSION_NAME = "7.5.1.32"
        val baseline = UpstreamProfile(VERSION_CODE, VERSION_NAME)
        const val FIRST_CLIENT = 88
        private val versionFields = listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")
    }
}
