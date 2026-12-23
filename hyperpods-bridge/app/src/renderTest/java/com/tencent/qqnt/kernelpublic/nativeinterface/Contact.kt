package com.tencent.qqnt.kernelpublic.nativeinterface
class Contact(@JvmField var chatType: Int, @JvmField var peerUid: String, @JvmField var guildId: String)
enum class MemberRole { MEMBER, ADMIN, OWNER, STRANGER, UNSPECIFIED }
