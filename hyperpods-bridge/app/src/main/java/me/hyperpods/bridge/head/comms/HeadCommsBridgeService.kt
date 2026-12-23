package me.hyperpods.bridge.head.comms

import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.os.IBinder

/** onBind has no side effects; every exported Binder operation validates the owning package UID. */
class HeadCommsBridgeService : Service() {
    private val changes = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> HeadDedicatedComms.refresh() }
    private val binder = object : IHeadCommsBridge.Stub() {
        override fun registerHost(packageName: String, host: IHeadCommsHost): String {
            HeadCommsProtocol.checkHost(this@HeadCommsBridgeService, packageName)
            return HeadDedicatedComms.register(this@HeadCommsBridgeService, packageName, host)
        }
        override fun available(connection: String, target: String, kind: Int, requiresUnlock: Boolean) {
            HeadDedicatedComms.checkCaller(this@HeadCommsBridgeService, connection)
            HeadDedicatedComms.available(connection, target, kind, requiresUnlock)
        }
        override fun removed(connection: String, target: String) {
            HeadDedicatedComms.checkCaller(this@HeadCommsBridgeService, connection)
            HeadDedicatedComms.remove(connection, target)
        }
        override fun unregisterHost(connection: String) {
            HeadDedicatedComms.checkCaller(this@HeadCommsBridgeService, connection)
            HeadDedicatedComms.disconnect(connection)
        }
        override fun capabilities(connection: String, installedCapabilities: Int) {
            HeadDedicatedComms.checkCaller(this@HeadCommsBridgeService, connection)
            HeadDedicatedComms.capabilities(connection, installedCapabilities)
        }
        override fun modernCallState(connection: String, phase: Int, reason: Int) {
            HeadDedicatedComms.checkCaller(this@HeadCommsBridgeService, connection)
            HeadDedicatedComms.modernCallState(connection, phase, reason)
        }
        override fun offerPageReply(connection: String, target: String, recipientLabel: String, simSlot: Int): Boolean {
            HeadDedicatedComms.checkCaller(this@HeadCommsBridgeService, connection)
            return HeadDedicatedComms.offerPageReply(connection, target, recipientLabel, simSlot)
        }
    }
    override fun onCreate() {
        super.onCreate()
        HeadDedicatedComms.attach(applicationContext)
        getSharedPreferences("head_gestures", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(changes)
    }
    override fun onBind(intent: Intent): IBinder = binder
    override fun onDestroy() {
        getSharedPreferences("head_gestures", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(changes)
        HeadDedicatedComms.clear()
        super.onDestroy()
    }
}
