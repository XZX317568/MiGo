package me.hyperpods.bridge.protocol

/** AACP on/off settings use 01/02; zero, missing and undocumented values are not false. */
internal object BooleanControlValue {
    fun decode(value: ByteArray): Boolean? = when (value.firstOrNull()?.toInt()?.and(0xff)) {
        0x01 -> true
        0x02 -> false
        else -> null
    }
}
