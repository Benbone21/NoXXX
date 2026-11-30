package com.noxxx.guard.monitor

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings

/**
 * Switches the guard service back on if it is turned off while settings are locked. Needs the same
 * one-time adb grant as Private DNS auto-repair (WRITE_SECURE_SETTINGS); without it this does
 * nothing and the tamper alert is the only response.
 */
object GuardRepair {
    fun canRepair(context: Context) =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** Adds the guard back to Android's list of enabled accessibility services. True if it wrote. */
    fun reEnable(context: Context): Boolean {
        if (!canRepair(context)) return false
        val cr = context.contentResolver
        val me = ComponentName(context, GuardAccessibilityService::class.java)
        return runCatching {
            val current = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val merged = withService(current, me.flattenToString()) { ComponentName.unflattenFromString(it) == me }
            if (merged != current) Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, merged)
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            merged != current
        }.getOrDefault(false)
    }

    /** [current] (colon-separated services) with [mine] added unless an entry already [isMine]. */
    fun withService(current: String, mine: String, isMine: (String) -> Boolean): String {
        val entries = current.split(':').filter { it.isNotBlank() }
        return if (entries.any(isMine)) entries.joinToString(":") else (entries + mine).joinToString(":")
    }

    /** Calls [onChange] whenever the list of enabled accessibility services changes. */
    fun watch(context: Context, onChange: () -> Unit) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = onChange()
        }
        runCatching {
            context.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, observer)
        }
    }
}
