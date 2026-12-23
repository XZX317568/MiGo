package com.tencent.common.app
import mqq.app.AppRuntime
class BaseApplicationImpl {
    fun peekAppRuntime() = owner
    companion object {
        @JvmField var owner = AppRuntime()
        private val instance = BaseApplicationImpl()
        @JvmStatic fun getApplication() = instance
    }
}
