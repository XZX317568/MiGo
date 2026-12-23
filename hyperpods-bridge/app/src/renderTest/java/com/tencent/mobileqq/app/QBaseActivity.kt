package com.tencent.mobileqq.app
import android.content.Context
import android.content.ContextWrapper
open class QBaseActivity(context: Context) : ContextWrapper(context) {
    fun startUnlockActivity() = Unit
    companion object { @JvmField var `$redirector_`: Any? = null }
}
