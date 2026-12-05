package io.embodit.jieyan.platform.license

import android.content.Context
import io.embodit.jieyan.domain.LicenseGrant

/** The accepted code of this headset, kept in the app's private preferences and left out of backups (res/xml). */
internal class LicenseStore(context: Context) {
    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun load(): LicenseGrant? {
        val code = prefs.getString(KEY_CODE, null) ?: return null
        val expires = prefs.getLong(KEY_EXPIRES, NO_END)
        return LicenseGrant(code, if (expires == NO_END) null else expires, prefs.getLong(KEY_AT, 0L))
    }

    fun save(grant: LicenseGrant) {
        prefs.edit().putString(KEY_CODE, grant.code).putLong(KEY_EXPIRES, grant.expiresAtMs ?: NO_END).putLong(KEY_AT, grant.activatedAtMs).apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        const val FILE = "license"
        private const val KEY_CODE = "code"
        private const val KEY_EXPIRES = "expiresAtMs"
        private const val KEY_AT = "activatedAtMs"
        private const val NO_END = -1L
    }
}
