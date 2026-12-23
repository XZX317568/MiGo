package me.hyperpods.bridge.head

/** A page request is a new, explicit interaction; it never inherits a notification draft. */
enum class HeadReplyOrigin { NOTIFICATION, AUTHENTICATED_PAGE }
