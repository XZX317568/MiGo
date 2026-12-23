package com.tencent.qqnt.msg.api.impl
import com.tencent.qqnt.kernel.nativeinterface.MsgElement
import com.tencent.qqnt.kernel.nativeinterface.TextElement
import com.tencent.qqnt.replay.Patched
class MsgUtilApiImpl : Patched() { fun createTextElement(value: TextElement) = MsgElement(1, value) }
