package com.tankobun.app.extensions

import android.content.Context

/**
 * Remembers an extension update until ReadY has completed a stable foreground session.
 * If Android kills the process during the first launch after an update, the next process
 * quarantines that package instead of loading it again and entering a crash loop.
 */
internal class ExtensionRecoveryStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "ready_extension_recovery",
        Context.MODE_PRIVATE,
    )

    private val recoveredPackage: String? = synchronized(lock) {
        preferences.getString(KEY_PENDING_PACKAGE, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.also { packageName ->
                val quarantined = preferences.getStringSet(KEY_QUARANTINED_PACKAGES, emptySet())
                    .orEmpty()
                    .toMutableSet()
                quarantined += packageName
                preferences.edit()
                    .remove(KEY_PENDING_PACKAGE)
                    .putStringSet(KEY_QUARANTINED_PACKAGES, quarantined)
                    .commit()
            }
    }

    fun recoveredPackageName(): String? = recoveredPackage

    fun quarantinedPackages(): Set<String> = synchronized(lock) {
        preferences.getStringSet(KEY_QUARANTINED_PACKAGES, emptySet()).orEmpty().toSet()
    }

    fun isQuarantined(packageName: String): Boolean =
        packageName in quarantinedPackages()

    /** Call only after the new APK/plugin has been committed successfully. */
    fun markUpdated(packageName: String) {
        if (!validPackageName(packageName)) return
        synchronized(lock) {
            preferences.edit().putString(KEY_PENDING_PACKAGE, packageName).commit()
        }
    }

    /** A successful trip to the background proves the app survived its post-update startup. */
    fun markSessionStable() {
        synchronized(lock) {
            preferences.edit().remove(KEY_PENDING_PACKAGE).commit()
        }
    }

    fun retainInstalledPackages(installedPackages: Set<String>) {
        synchronized(lock) {
            val quarantined = preferences.getStringSet(KEY_QUARANTINED_PACKAGES, emptySet())
                .orEmpty()
                .filterTo(mutableSetOf()) { it in installedPackages }
            preferences.edit().putStringSet(KEY_QUARANTINED_PACKAGES, quarantined).commit()
        }
    }

    fun quarantine(packageName: String) {
        if (!validPackageName(packageName)) return
        synchronized(lock) {
            val quarantined = preferences.getStringSet(KEY_QUARANTINED_PACKAGES, emptySet())
                .orEmpty()
                .toMutableSet()
            quarantined += packageName
            preferences.edit()
                .remove(KEY_PENDING_PACKAGE)
                .putStringSet(KEY_QUARANTINED_PACKAGES, quarantined)
                .commit()
        }
    }

    fun retry(packageName: String) {
        if (!validPackageName(packageName)) return
        synchronized(lock) {
            val quarantined = preferences.getStringSet(KEY_QUARANTINED_PACKAGES, emptySet())
                .orEmpty()
                .toMutableSet()
            quarantined.remove(packageName)
            preferences.edit()
                .putStringSet(KEY_QUARANTINED_PACKAGES, quarantined)
                .putString(KEY_PENDING_PACKAGE, packageName)
                .commit()
        }
    }

    fun forget(packageName: String) {
        synchronized(lock) {
            val quarantined = preferences.getStringSet(KEY_QUARANTINED_PACKAGES, emptySet())
                .orEmpty()
                .toMutableSet()
            quarantined.remove(packageName)
            val editor = preferences.edit().putStringSet(KEY_QUARANTINED_PACKAGES, quarantined)
            if (preferences.getString(KEY_PENDING_PACKAGE, null) == packageName) {
                editor.remove(KEY_PENDING_PACKAGE)
            }
            editor.commit()
        }
    }

    private fun validPackageName(value: String): Boolean =
        value.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))

    private companion object {
        val lock = Any()
        const val KEY_PENDING_PACKAGE = "pending.package"
        const val KEY_QUARANTINED_PACKAGES = "quarantined.packages"
    }
}
