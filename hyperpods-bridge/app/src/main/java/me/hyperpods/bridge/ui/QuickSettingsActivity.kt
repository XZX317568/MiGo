package me.hyperpods.bridge.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log

/** Chooses a currently verified native card, otherwise the App's existing home. */
class QuickSettingsActivity : Activity() {
    companion object { const val EXTRA_EXPECTED_ADDRESS = "notification_expected_address" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val expected = intent.getStringExtra(EXTRA_EXPECTED_ADDRESS)
        val target = NativeHubLauncher.intent(this)?.takeIf {
            expected == null || expected.equals(it.getStringExtra(NativeHubLauncher.EXTRA_DEVICE_ID), true)
        }
        val opened = target != null && runCatching { startActivity(target); true }.getOrElse {
            Log.w("HyperPods/NativeHub", "card launch failed", it)
            false
        }
        if (!opened) startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}
