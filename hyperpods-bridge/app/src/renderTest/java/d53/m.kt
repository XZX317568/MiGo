package d53

import android.app.Activity

class m {
    @JvmField var R1: Activity? = null
    @JvmField var r = false
    @JvmField var p = "synthetic-caller"
    @JvmField var s = false
    @JvmField var state = 257
    val originalEvents = mutableListOf<Int>()
    var cleanupEntries = 0
    fun c0(): Int = state
    fun F0(event: Int) { originalEvents += event; if (event == 4099) state = 262 }
    fun q0() = Unit
    fun n0() { cleanupEntries++ }
    fun K(value: Boolean) = Unit
}
