package me.hyperpods.bridge.xposed

import android.content.Context
import android.content.res.Configuration
import java.util.concurrent.ConcurrentHashMap
import me.hyperpods.bridge.BuildConfig

/**
 * 注入侧文案资源访问器（阶段 3）。
 *
 * 注入进程（settings / milink / securitycenter）拿不到本模块的 R 常量对应资源，
 * 标准做法是 `createPackageContext(BuildConfig.APPLICATION_ID)` 拿模块 Context 再查字符串
 *（CirculateInjector 取 adaptive 图标一直是这么干的）。
 *
 * 策略表（BOOL_TOGGLE_UI / CHOICE_UI / GROUP_TITLES）从「中文常量」改成「资源名」，
 * 渲染时经这里解析 —— 系统语言是英文时注入页自动英文。
 *
 * 失败兜底：资源不可读时保留 key 与实际参数（肉眼可诊断，不崩宿主）。
 */
internal object ModuleStrings {

    @Volatile
    private var moduleContext: Context? = null

    private data class ConfiguredModule(
        val base: Context,
        val configuration: Configuration,
        val context: Context,
        val stringIds: ConcurrentHashMap<String, Int> = ConcurrentHashMap()
    )

    @Volatile
    private var configuredModule: ConfiguredModule? = null

    /** 宿主任意 Context（Activity/Application 均可）。 */
    fun resolve(host: Context?, key: String, vararg args: Any): String {
        if (host == null || host.packageName.isNullOrEmpty()) {
            // 生产状态回放夹具会用 null Context 构造 ProtocolSession —— 返回 key 可诊断且不崩。
            return fallbackText(key, args)
        }
        val value = runCatching {
            val module = moduleContext ?: host.createPackageContext(
                BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY
            ).also { moduleContext = it }
            // Package resources can have a different app language from Settings/Milink.
            // Reuse their assets, but resolve each caller's current complete configuration.
            val configuration = host.resources.configuration
            val configured = configuredModule?.takeIf {
                it.base === module && it.configuration == configuration
            } ?: run {
                // Host Resources may mutate their Configuration in place. Keep an independent
                // snapshot, but only allocate it when the complete configuration changes.
                val snapshot = Configuration(configuration)
                ConfiguredModule(module, snapshot, module.createConfigurationContext(snapshot))
                    .also { configuredModule = it }
            }
            val ctx = configured.context
            val id = configured.stringIds[key] ?: ctx.resources.getIdentifier(
                key, "string", ctx.packageName
            ).also {
                // Missing resources and lookup exceptions must remain retryable.
                if (it != 0) configured.stringIds.putIfAbsent(key, it)
            }
            if (id != 0) {
                try {
                    // Resolve the text and formatting arguments on every request.
                    if (args.isEmpty()) ctx.getString(id) else ctx.getString(id, *args)
                } catch (failure: Throwable) {
                    configured.stringIds.remove(key, id)
                    throw failure
                }
            } else null
        }.getOrNull()
        return value ?: fallbackText(key, args)
    }

    /** 无 Context 时的兜底：带参数的 key 至少给出可读的诊断串。 */
    private fun fallbackText(key: String, args: Array<out Any>): String =
        if (args.isEmpty()) key else key + " " + args.joinToString("/")

    /** 测试用：清空模块 Context 及其配置。 */
    fun resetForTest() {
        moduleContext = null
        configuredModule = null
    }
}
