package com.tencent.qphone.base.util
class QLog { companion object {
    @JvmField val recorded = mutableListOf<String>()
    @JvmStatic fun i(tag: String, level: Int, text: String) { recorded += text }
    @JvmStatic fun d(tag: String, level: Int, text: String) { recorded += text }
    @JvmStatic fun w(tag: String, level: Int, text: String) { recorded += text }
    @JvmStatic fun e(tag: String, level: Int, text: String) { recorded += text }
} }
