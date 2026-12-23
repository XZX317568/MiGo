package me.hyperpods.bridge.head.comms

import me.hyperpods.bridge.head.HeadReplyAuthorization

/** Passive configuration is eligibility only; explicit actions query the original authentication state. */
internal object HeadDedicatedReplyPolicy {
    enum class Protection(val canPrepareReply: Boolean, val reason: String?) {
        UNPROTECTED(true, null),
        PROTECTED(true, "该应用已设置系统应用锁；回复时检查原应用授权"),
        UNKNOWN(false, "无法读取系统应用锁状态，专用回复已暂停"),
        DIFFERENT_USER(false, "此通知属于其他 Android 用户，专用回复已暂停")
    }

    /** Only explicit user actions call this; never cache a successful pass. */
    fun authorize(sameUser: Boolean, query: () -> Boolean?): HeadReplyAuthorization {
        if (!sameUser) return HeadReplyAuthorization.DIFFERENT_USER
        return when (runCatching(query).getOrNull()) {
            true -> HeadReplyAuthorization.ALLOWED
            false -> HeadReplyAuthorization.APP_UNLOCK_REQUIRED
            null -> HeadReplyAuthorization.UNAVAILABLE
        }
    }

    /** Reading configured protection must not refresh the original application's grace period. */
    fun read(sameUser: Boolean, query: () -> Boolean?): Protection {
        if (!sameUser) return Protection.DIFFERENT_USER
        return when (runCatching(query).getOrNull()) {
            false -> Protection.UNPROTECTED
            true -> Protection.PROTECTED
            null -> Protection.UNKNOWN
        }
    }
}
