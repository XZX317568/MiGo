package me.hyperpods.bridge.service

import android.content.Intent

/**
 * The broadcasts that mean "this app should be alive again".
 *
 * Two moments matter for a module whose whole job is to stay connected:
 *   · a reboot — the user expects the notification, the widget and the connection to come back;
 *   · an **app update** — every silent `install -r` replaces the APK, kills the process, and
 *     without this the service stays dead until something happens to bind it (the widget then
 *     shows nothing once its snapshot goes stale).
 *
 * Pure mapping so the intent filter and the receiver cannot drift apart unnoticed.
 */
internal object BootTriggers {
    enum class Trigger { REBOOT, APP_UPDATED }

    fun of(action: String?): Trigger? = when (action) {
        Intent.ACTION_BOOT_COMPLETED -> Trigger.REBOOT
        Intent.ACTION_MY_PACKAGE_REPLACED -> Trigger.APP_UPDATED
        else -> null
    }

    /** The actions the manifest filter must declare, in one place for the guard test. */
    val ACTIONS: List<String> = listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)
}
