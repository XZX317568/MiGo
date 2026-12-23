package com.tencent.pigeon.flutter_voip

class AcceptParams(private val needSwitchToVoice: Boolean) {
    fun getNeedSwitchToVoice(): Boolean = needSwitchToVoice
}
