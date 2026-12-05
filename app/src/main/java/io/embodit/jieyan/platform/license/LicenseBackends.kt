package io.embodit.jieyan.platform.license

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import io.embodit.jieyan.domain.LicenseBackend

/**
 * Where the client of the license server is made. There is none yet: the server's interface has not
 * been read (design/license.md, "接口"), so every build runs without the gate. The client goes here,
 * switched on by a build property the way the cloud link is.
 */
internal object LicenseBackends {
    fun forBuild(): LicenseBackend? = null
}

/** What the headset calls itself towards the license server: Android's per-app, per-device id. */
internal object DeviceId {
    @SuppressLint("HardwareIds")
    fun of(context: Context): String = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
}
