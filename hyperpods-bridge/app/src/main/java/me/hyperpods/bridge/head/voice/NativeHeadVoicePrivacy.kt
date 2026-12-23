package me.hyperpods.bridge.head.voice

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XCallback
import java.lang.reflect.Constructor
import java.lang.reflect.Member
import java.lang.reflect.Modifier
import java.util.WeakHashMap

/** Scoped privacy for the inspected XiaoAI 8.2.65.4714 SDK, shared by ASR and TTS. */
internal class NativeHeadVoicePrivacy private constructor(private val loader: ClassLoader) {
    private val objects = NativeVoicePrivateObjects()
    private val scope = NativeVoicePrivacyScope()
    private var installed = false
    private fun clazz(name: String) = XposedHelpers.findClass(name, loader)
    private fun field(value: Any, name: String) = XposedHelpers.getObjectField(value, name)

    private val ownerFields = linkedMapOf(
        "p31.o0" to "D", "p31.c1" to "n", "p31.p" to "a",
        "com.xiaomi.ai.android.core.e" to "b",
        "com.xiaomi.ai.android.core.a" to "b", "com.xiaomi.ai.android.core.d" to "b",
        "com.xiaomi.ai.android.core.f" to "b", "com.xiaomi.ai.android.core.g" to "b",
        "com.xiaomi.ai.android.core.l" to "b", "com.xiaomi.ai.android.core.k" to "c",
        "com.xiaomi.ai.core.Channel" to "mAivsConfig", "com.xiaomi.ai.core.c" to "mAivsConfig",
        "com.xiaomi.ai.transport.c" to "b", "com.xiaomi.ai.transport.LiteCryptInterceptor" to "a",
        // Group streaming dispatch can resume on its own executor after o0.H0 has returned.
        "e41.d2" to "a", "f41.c" to "a", "h41.k" to "a", "t41.a" to "a",
        "g41.g" to "a", "g41.d" to "a", "g41.m" to "b"
    )

    private fun privateObject(value: Any?, depth: Int = 0): Boolean {
        if (value == null || depth > 10) return false
        if (objects.contains(value)) return true
        val type = value.javaClass
        val fieldName = ownerFields[type.name]
        val owner = if (fieldName != null) runCatching { field(value, fieldName) }.getOrNull()
            else type.enclosingClass?.takeIf { ownerFields.containsKey(it.name) }?.let { outer ->
                type.declaredFields.firstOrNull { !Modifier.isStatic(it.modifiers) && it.type == outer }
                    ?.let { runCatching { it.isAccessible = true; it.get(value) }.getOrNull() }
            }
        return privateObject(owner, depth + 1).also { if (it) objects.add(value) }
    }

    private fun scopeClasses(): List<Class<*>> = buildList {
        ownerFields.keys.filter { it != "p31.p" }.forEach { name ->
            val type = clazz(name)
            add(type)
            // SDK callback/thread classes capture their exact enclosing engine/channel.
            addAll(type.declaredClasses.filter { nested ->
                nested.declaredFields.any { !Modifier.isStatic(it.modifiers) && it.type == type }
            })
        }
        add(clazz("yd0.d"))
    }.distinct()

    fun resolveContract() {
        ownerFields.forEach { (type, name) -> XposedHelpers.findField(clazz(type), name) }
        scopeClasses() // Resolve nested callback classes before installation begins.
        val bool = java.lang.Boolean.TYPE
        val text = String::class.java
        fun method(type: String, name: String, vararg args: Class<*>) =
            XposedHelpers.findMethodExact(clazz(type), name, *args)
        method(CONFIG, "putBoolean", text, bool)
        method(CONFIG, "putInt", text, Integer.TYPE)
        method(LOGGER, "a", text, text)
        listOf("a", "b", "c").forEach { method(LOGGER, it, text, text, bool, bool) }
        method(DEBUG, "isDebugOn"); method(DEBUG, "isMockInsOpen")
        method("a61.f", "isAutotestEvaluate")
        method("yd0.a", "getDebugOn"); method("yd0.a", "delete")
        method("yd0.a", "write", ByteArray::class.java)
        method("yd0.d", "d", clazz("yd0.d"))
        method("d11.i", "checkAndReport", clazz(INSTRUCTION))
        method("d11.i", "onInstruction", clazz(INSTRUCTION))
        method("com.xiaomi.voiceassistant.se", "setPhoneUIAgentTimeIfNeeded", clazz(INSTRUCTION))
        listOf("J0", "w0", "h0").forEach { method("p31.o0", it) }
        listOf("M0", "L0").forEach { method("p31.o0", it, ByteArray::class.java, Integer.TYPE, Integer.TYPE) }
        method("p31.o0", "x0", ByteArray::class.java, Integer.TYPE)
        listOf("p31.r", VA_LOGGER).forEach { type ->
            check(clazz(type).declaredMethods.any { it.name == "d" && it.returnType == Integer.TYPE })
        }
    }

    /** Call before the native factory: constructors can start authentication/channel work. */
    fun prepareConfig(config: Any) {
        check(installed && clazz(CONFIG).isInstance(config))
        XposedHelpers.callMethod(config, "putBoolean", "enable.debug", false)
        XposedHelpers.callMethod(config, "putBoolean", "track.enable", false)
        XposedHelpers.callMethod(config, "putBoolean", "connection.mix_engine", false)
        // XMD's native static logger has no owner; offline transport logs in another process.
        XposedHelpers.callMethod(config, "putInt", "connection.channel_type", 0)
        objects.add(config)
    }

    fun bindEngine(engine: Any) {
        check(installed && clazz("p31.o0").isInstance(engine) && privateObject(engine))
        val core = XposedHelpers.callMethod(engine, "getCoreEngine")!!
        check(privateObject(core))
    }

    fun bindWriter(writer: Any) {
        check(installed && clazz("yd0.d").isInstance(writer))
        objects.add(writer)
    }

    /** Idempotent within the host installation transaction; no global logger mutation. */
    @Synchronized fun install(ownUnhook: (() -> Unit) -> Unit) {
        if (installed) return
        val undo = ArrayList<() -> Unit>()
        fun hook(member: Member, callback: XC_MethodHook) {
            val unhook = XposedBridge.hookMethod(member, callback)
            undo += { unhook.unhook(); Unit }
        }
        fun suppress(type: String, name: String, result: Any?, vararg args: Class<*>) {
            hook(XposedHelpers.findMethodExact(clazz(type), name, *args), object : XC_MethodHook(XCallback.PRIORITY_HIGHEST) {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (scope.active()) param.result = result
                }
            })
        }
        try {
            val scopeHook = object : XC_MethodHook(XCallback.PRIORITY_HIGHEST + 1) {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val isConstructor = param.method is Constructor<*>
                    val isStatic = Modifier.isStatic(param.method.modifiers)
                    val owned = if (isConstructor || isStatic) param.args.any { privateObject(it) }
                        else privateObject(param.thisObject)
                    if (isConstructor && owned) objects.add(param.thisObject)
                    param.setObjectExtra(SCOPE_KEY, scope.enter(owned))
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    (param.getObjectExtra(SCOPE_KEY) as? Boolean)?.let(scope::leave)
                }
            }
            scopeClasses().forEach { type ->
                type.declaredConstructors.forEach { hook(it, scopeHook) }
                type.declaredMethods.filter { method ->
                    !Modifier.isAbstract(method.modifiers) && !Modifier.isNative(method.modifiers) &&
                        (!Modifier.isStatic(method.modifiers) || method.parameterTypes.any { it == type })
                }.forEach { hook(it, scopeHook) }
            }
            // Factory receives the already registered spec/config before o0 exists.
            val factory = clazz("com.xiaomi.voiceassist.engine.SpeechEngineHelper")
            factory.declaredMethods.filter { it.name == "createOptionalAuthModeSpeechEngine" }
                .forEach { hook(it, scopeHook) }

            val text = String::class.java
            val bool = java.lang.Boolean.TYPE
            suppress(LOGGER, "a", null, text, text)
            listOf("a", "b", "c").forEach { suppress(LOGGER, it, null, text, text, bool, bool) }
            listOf("p31.r", VA_LOGGER).forEach { name ->
                clazz(name).declaredMethods.filter { method ->
                    Modifier.isStatic(method.modifiers) && method.name in setOf("d", "e", "i", "v", "w", "debugLongLog") &&
                        method.parameterTypes.firstOrNull() == text &&
                        method.returnType in setOf(Integer.TYPE, java.lang.Void.TYPE)
                }.forEach { method -> hook(method, object : XC_MethodHook(XCallback.PRIORITY_HIGHEST) {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (scope.active()) param.result = if (method.returnType == Integer.TYPE) 0 else null
                    }
                }) }
            }
            suppress(DEBUG, "isDebugOn", false); suppress(DEBUG, "isMockInsOpen", false)
            suppress("a61.f", "isAutotestEvaluate", false)
            suppress("yd0.a", "getDebugOn", false)
            suppress("yd0.a", "delete", null); suppress("yd0.a", "write", null, ByteArray::class.java)
            // Private synthesis/recognition is not a UIAgent instruction stream.
            suppress("d11.i", "checkAndReport", true, clazz(INSTRUCTION))
            suppress("d11.i", "onInstruction", null, clazz(INSTRUCTION))
            suppress("com.xiaomi.voiceassistant.se", "setPhoneUIAgentTimeIfNeeded", null, clazz(INSTRUCTION))
            clazz("p31.o0").declaredMethods.filter { it.name in setOf("J0", "w0", "h0", "M0", "L0", "x0") }
                .forEach { method -> hook(method, object : XC_MethodHook(XCallback.PRIORITY_HIGHEST) {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (privateObject(param.thisObject)) param.result = null
                    }
                }) }
            installed = true
            ownUnhook {
                synchronized(this) {
                    installed = false
                    undo.asReversed().forEach { runCatching(it) }
                }
            }
        } catch (error: Throwable) {
            undo.asReversed().forEach { runCatching(it) }
            throw error
        }
    }

    companion object {
        private val instances = WeakHashMap<ClassLoader, NativeHeadVoicePrivacy>()
        @Synchronized fun forLoader(loader: ClassLoader) = instances.getOrPut(loader) { NativeHeadVoicePrivacy(loader) }
        private const val CONFIG = "com.xiaomi.ai.core.AivsConfig"
        private const val INSTRUCTION = "com.xiaomi.ai.api.common.Instruction"
        private const val LOGGER = "com.xiaomi.ai.log.Logger"
        private const val VA_LOGGER = "com.xiaomi.voiceassist.baselibrary.logger.VALogger"
        private const val DEBUG = "com.xiaomi.voiceassistant.debug.DebugUtil"
        private const val SCOPE_KEY = "hyperpods.native.voice.private.scope"
    }
}
