package me.hyperpods.bridge.xposed

import android.content.Context
import android.content.res.Configuration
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
internal object LegacyModuleStrings {

    @Volatile
    private var moduleContext: Context? = null

    private data class ConfiguredModule(
        val base: Context,
        val configuration: Configuration,
        val context: Context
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
            val configuration = Configuration(host.resources.configuration)
            val ctx = configuredModule?.takeIf {
                it.base === module && it.configuration == configuration
            }?.context ?: module.createConfigurationContext(configuration).also {
                configuredModule = ConfiguredModule(module, configuration, it)
            }
            val id = ctx.resources.getIdentifier(key, "string", ctx.packageName)
            if (id != 0) {
                // Cache only the configured Context. A raw template cannot satisfy a later
                // formatted lookup, and a temporary lookup failure must remain retryable.
                if (args.isEmpty()) ctx.getString(id) else ctx.getString(id, *args)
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
