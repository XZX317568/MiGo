package com.tencent.mm.replay

import android.os.Handler
import android.os.Looper
import de.robv.android.xposed.XposedHelpers
import ou4.g
import java.util.LinkedList

/** Synthetic original bodies only. The production adapter/runtime make every eligibility decision. */
object OrdinaryCallHost {
    data class Entry(val plugin: c53.t, val action: Int, val switchToVoice: Boolean?)
    val entries = mutableListOf<Entry>()
    val scenes = mutableListOf<g>()
    var createScene = true
    var nativeReturn = true
    var throwInNative = false
    var localEnd = true
    var clearRejectedRoom = true
    var sceneActionOverride: Int? = null
    var sceneRoomOverride: Int? = null
    var sceneKeyOverride: Long? = null
    var originalDelayedCleanup = 0

    fun reset() {
        entries.clear(); scenes.clear(); createScene = true; nativeReturn = true; throwInNative = false
        localEnd = true; clearRejectedRoom = true
        sceneActionOverride = null; sceneRoomOverride = null; sceneKeyOverride = null
        originalDelayedCleanup = 0; iu4.v.current = null
    }

    fun makeScene(action: Int, room: Int, key: Long): g = XposedHelpers.newInstance(g::class.java,
        action, 1, room, byteArrayOf(), byteArrayOf(), key, false, false, LinkedList<Any>()) as g

    fun enter(plugin: c53.t, action: Int, switchToVoice: Boolean?): Boolean {
        entries += Entry(plugin, action, switchToVoice)
        if (throwInNative) error("synthetic original failure")
        val service = requireNotNull(iu4.v.current)
        val manager = requireNotNull(plugin.m)
        val session = service.a.a
        if (createScene) scenes += makeScene(sceneActionOverride ?: action,
            sceneRoomOverride ?: session.x.q, sceneKeyOverride ?: session.x.s)
        if (action == 1) {
            session.a = 4
            manager.state = if (manager.s) 258 else 259
        } else {
            if (localEnd) WechatHost.invoke(d53.m::class.java, "F0", manager, 4099)
            WechatHost.invoke(d53.m::class.java, "n0", manager)
            if (clearRejectedRoom) { session.x.q = 0; session.x.s = 0; session.a = 1 }
            Handler(Looper.getMainLooper()).postDelayed({ originalDelayedCleanup++ }, 300L)
        }
        return nativeReturn
    }
}
