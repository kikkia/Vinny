package com.bot.db.models

enum class OauthClientType(val userDataKey: String) {
    TV("oauth-token"),
    VR("vr-oauth-token");

    companion object {
        fun fromDbValue(value: String?): OauthClientType {
            if (value.isNullOrBlank()) {
                return TV
            }
            return values().firstOrNull { it.name.equals(value, ignoreCase = true) } ?: TV
        }
    }
}
