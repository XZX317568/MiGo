package me.hyperpods.bridge.service

/** Optional scope within the existing opaque command token; legacy callers keep their contract. */
internal object NotificationCommandScope {
    const val EXTRA_SESSION = "notification_session"
    const val EXTRA_ADDRESS = "notification_address"
    const val EXTRA_PUBLISHER = "notification_publisher"
    private const val PREFIX = "notification/"
    // Session counters restart with this process; a retained PendingIntent must not.
    val publisher: String = java.util.UUID.randomUUID().toString()
    data class Scope(val session: Long, val address: String, val publisher: String)
    fun token(session: Long, address: String, nonce: String, publisher: String = this.publisher) =
        "$PREFIX$session/$address/$publisher/$nonce"
    fun isCurrentPublisher(value: String?): Boolean = value == publisher
    fun scope(token: String): Scope? {
        if (!token.startsWith(PREFIX)) return null
        val fields = token.removePrefix(PREFIX).split('/')
        if (fields.size != 4 || fields[1].isBlank() || fields[2].isBlank()) return null
        return Scope(fields[0].toLongOrNull() ?: return null, fields[1], fields[2])
    }
    fun matches(token: String, session: Long, address: String): Boolean {
        if (!token.startsWith(PREFIX)) return true
        val scope = scope(token) ?: return false
        return isCurrentPublisher(scope.publisher) && scope.session == session &&
            address.isNotBlank() && scope.address.equals(address, ignoreCase = true)
    }
}
