package me.hyperpods.bridge.head.comms

import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.os.UserHandle
import me.hyperpods.bridge.head.HeadReplyAuthorization

/** Passive package configuration and explicit-action authentication are deliberately separate. */
internal object HeadSystemAppLock {
    fun read(packageName: String, targetUid: Int = Process.myUid()): HeadDedicatedReplyPolicy.Protection =
        if (targetUid < 0) HeadDedicatedReplyPolicy.Protection.UNKNOWN else HeadDedicatedReplyPolicy.read(sameUser(targetUid)) {
            query(packageName, "getApplicationAccessControlEnabled", false)
        }

    /** Reply callers retain their existing explicit-action contract. */
    fun authorizeReply(packageName: String, targetUid: Int = Process.myUid()): HeadReplyAuthorization =
        authorizeAction(packageName, targetUid)

    /** Must only be called for an explicit action, never readiness/validity/polling. */
    fun authorizeAction(packageName: String, targetUid: Int = Process.myUid()): HeadReplyAuthorization =
        if (targetUid < 0) HeadReplyAuthorization.UNAVAILABLE else HeadDedicatedReplyPolicy.authorize(sameUser(targetUid)) {
            query(packageName, "checkAccessControlPass", true)
        }

    private fun sameUser(targetUid: Int): Boolean = targetUid >= 0 &&
        UserHandle.getUserHandleForUid(targetUid) == Process.myUserHandle()

    private data class SecurityApi(
        val getService: java.lang.reflect.Method,
        val asInterface: java.lang.reflect.Method,
        val getEnabled: java.lang.reflect.Method,
        val checkPass: java.lang.reflect.Method,
    )

    private val apiCache: SecurityApi? by lazy {
        runCatching {
            val getService = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
            val asInterface = Class.forName("miui.security.ISecurityManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
            val api = Class.forName("miui.security.ISecurityManager")
            SecurityApi(
                getService = getService,
                asInterface = asInterface,
                getEnabled = api.getMethod("getApplicationAccessControlEnabled", String::class.java),
                checkPass = api.getMethod("checkAccessControlPass", String::class.java, Intent::class.java),
            )
        }.getOrNull()
    }

    private fun query(packageName: String, method: String, action: Boolean): Boolean? {
        require(packageName.isNotBlank())
        val cached = apiCache
        val identity = Binder.clearCallingIdentity()
        try {
            if (cached != null) {
                val binder = cached.getService.invoke(null, "security") as? IBinder ?: return null
                val service = cached.asInterface.invoke(null, binder) ?: return null
                return if (action) cached.checkPass.invoke(service, packageName, null) as? Boolean
                else cached.getEnabled.invoke(service, packageName) as? Boolean
            }
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java).invoke(null, "security") as? IBinder ?: return null
            val stub = Class.forName("miui.security.ISecurityManager\$Stub")
            val service = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return null
            val api = Class.forName("miui.security.ISecurityManager")
            // The real Binder method preserves failures; null Intent avoids unrelated Activity exemptions.
            return if (action) api.getMethod(method, String::class.java, Intent::class.java)
                .invoke(service, packageName, null) as? Boolean
            else api.getMethod(method, String::class.java).invoke(service, packageName) as? Boolean
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }
}
