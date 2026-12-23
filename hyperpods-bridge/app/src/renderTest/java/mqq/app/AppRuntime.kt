package mqq.app
import com.tencent.qqnt.kernel.api.impl.KernelServiceImpl
open class AppRuntime {
    @JvmField var uin = "123456"
    @JvmField var uid = "uid-original"
    @JvmField var loggedIn = true
    @JvmField var running = true
    @JvmField var kernel = KernelServiceImpl(this)
    fun isLogin() = loggedIn
    fun isRunning() = running
    fun getCurrentAccountUin() = uin
    fun getCurrentUin() = uin
    fun getCurrentUid() = uid
    fun getRuntimeService(type: Class<*>, route: String) = kernel
    fun logout() { loggedIn = false }
    fun onDestroy() { running = false }
    fun switchAccount() = Unit
    fun ntTriggerLogout() { loggedIn = false }
}
class MobileQQ { fun createNewRuntime() = Unit }
