package com.tencent.mm.autogen.events
import com.tencent.mm.sdk.event.IEvent
import com.tencent.mm.storage.e9
class SendPayload(@JvmField val a: e9)
class SendMsgSuccessEvent(message: e9) : IEvent() { @JvmField val g = SendPayload(message) }
class SendMsgFailEvent(message: e9) : IEvent() { @JvmField val g = SendPayload(message) }
