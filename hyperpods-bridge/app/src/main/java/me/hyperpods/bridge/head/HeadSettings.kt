package me.hyperpods.bridge.head

import android.content.Context
import android.os.Bundle
import android.provider.Telephony

/** Private settings only. Never stores notification bodies, targets or dictated text. */
class HeadSettings(private val context: Context) {
    private val prefs = context.getSharedPreferences("head_gestures", Context.MODE_PRIVATE)
    val enabled get() = prefs.getBoolean("enabled", false)
    val calls get() = prefs.getBoolean("calls", true)
    val notifications get() = prefs.getBoolean("notifications", true)
    val reversed get() = prefs.getBoolean("reversed", false)
    val lockMode get() = prefs.getInt("lock_mode", 0).coerceIn(0, 2)
    val apps: Set<String> get() = prefs.getStringSet("apps", null)?.toSet()
        ?: setOfNotNull("com.tencent.mm", "com.tencent.mobileqq", Telephony.Sms.getDefaultSmsPackage(context))
    fun read() = Bundle().apply {
        putBoolean("enabled", enabled); putBoolean("calls", calls)
        putBoolean("notifications", notifications); putBoolean("reversed", reversed)
        putInt("lock_mode", lockMode); putStringArrayList("apps", ArrayList(apps.sorted()))
    }
    fun update(value: Bundle): Boolean = synchronized(prefs) {
        if (value.containsKey("lock_mode") && value.getInt("lock_mode") !in 0..2) return false
        val apps = value.getStringArrayList("apps")
        if (apps != null && (apps.size > 200 || apps.any { !it.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) })) return false
        val booleanKeys = listOf("enabled", "calls", "notifications", "reversed").filter(value::containsKey)
        val keys = booleanKeys + listOfNotNull(
            "lock_mode".takeIf { value.containsKey(it) }, "apps".takeIf { apps != null })
        val previous = prefs.all.filterKeys { it in keys }
        if (prefs.edit().apply {
            booleanKeys.forEach { putBoolean(it, value.getBoolean(it)) }
            if (value.containsKey("lock_mode")) putInt("lock_mode", value.getInt("lock_mode"))
            if (apps != null) putStringSet("apps", apps.toSet())
        }.commit()) return true
        // A failed commit already changed memory. The service and the next page refresh
        // must keep the durable policy, and a retry must really attempt the same change.
        prefs.edit().apply {
            keys.forEach { key ->
                when (val original = previous[key]) {
                    is Boolean -> putBoolean(key, original)
                    is Int -> putInt(key, original)
                    is Set<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        putStringSet(key, original as Set<String>)
                    }
                    else -> remove(key)
                }
            }
        }.commit()
        false
    }
}
