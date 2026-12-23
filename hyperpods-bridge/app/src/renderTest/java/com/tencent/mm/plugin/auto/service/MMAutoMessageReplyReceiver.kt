package com.tencent.mm.plugin.auto.service
import android.content.Context
import android.content.Intent
class MMAutoMessageReplyReceiver {
    var entries = 0
    fun onReceive(context: Context, intent: Intent) { entries++ }
}
