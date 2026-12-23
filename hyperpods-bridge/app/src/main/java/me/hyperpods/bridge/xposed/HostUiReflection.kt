package me.hyperpods.bridge.xposed

/** Host widgets may expose only (Context, AttributeSet, style) constructors. */
internal object HostUiReflection {
    /** MIUIX host forks ship different expand-state overloads, sometimes non-public. */
    fun setExpandState(target: Any, state: Int) {
        val signatures = listOf(
            arrayOf(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType),
            arrayOf(Int::class.javaPrimitiveType),
            arrayOf(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType)
        )
        for (signature in signatures) {
            var type: Class<*>? = target.javaClass
            while (type != null) {
                val method = try { type.getDeclaredMethod("setExpandState", *signature) }
                    catch (_: NoSuchMethodException) { null }
                if (method != null) {
                    method.isAccessible = true
                    val args = when (signature.size) {
                        1 -> arrayOf<Any>(state)
                        2 -> arrayOf<Any>(state, false)
                        else -> arrayOf<Any>(state, false, false)
                    }
                    method.invoke(target, *args)
                    return
                }
                type = type.superclass
            }
        }
        throw NoSuchMethodException("${target.javaClass.name}: setExpandState; available=" +
            target.javaClass.methods.filter { it.name.contains("Expand", ignoreCase = true) }
                .joinToString { it.toString() })
    }

    /**
     * 用宿主 context 造一个宿主控件。
     *
     * 2026-10-21：原来按参数**最少**优先（`sortedBy { parameterCount }`），于是 `(Context)` 压过
     * `(Context, AttributeSet)` —— 造出来的控件拿不到 XML 属性/默认样式（仓库自己记录过 miuix
     * SeekBar 两参构造器会渲染成"空灰块"），还得在调用点手工补 padding。
     * 现在按"最接近正常 inflate 的顺序"试：`(Context, AttributeSet)` → `(Context)` → 更长签名，
     * 并把**选中的签名**打进日志 —— 出问题时要能看出用的是哪条。
     */
    fun newWithContext(type: Class<*>, context: Any): Any {
        var last: Throwable? = null
        for (constructor in orderedConstructors(type)) {
            val types = constructor.parameterTypes
            if (types.isEmpty() || !types[0].isInstance(context)) continue
            val args = arrayOfNulls<Any>(types.size)
            args[0] = context
            var usable = true
            for (i in 1 until types.size) {
                args[i] = when (types[i]) {
                    Int::class.javaPrimitiveType -> 0
                    Boolean::class.javaPrimitiveType -> false
                    else -> if (types[i].name == "android.util.AttributeSet") null else {
                        usable = false
                        null
                    }
                }
            }
            if (!usable) continue
            try {
                constructor.isAccessible = true
                val instance = constructor.newInstance(*args)
                android.util.Log.i(
                    "HyperPods/HostUi",
                    "host view ${type.simpleName} created via (${types.joinToString { it.simpleName }})"
                )
                return instance
            } catch (error: ReflectiveOperationException) { last = error }
        }
        // 这里原来抛的是 `NoSuchMethodError`（Error，不是 Exception）：任何 `catch (Exception)`
        // 兜底都拦不住，宿主 fork 一改构造器表就会直接穿到顶。同文件的另两处抛的都是 checked 异常，
        // 统一成 `NoSuchMethodException`。
        throw NoSuchMethodException("No host context constructor for ${type.name}; last=$last")
    }

    /**
     * 构造器尝试顺序：2 参（Context + AttributeSet）最接近正常 inflate；其次是只带 Context 的；
     * 更长的签名（多一个 defStyleAttr 之类）放最后 —— 我们只能填 0，未必等价于宿主默认样式。
     */
    private fun orderedConstructors(type: Class<*>): List<java.lang.reflect.Constructor<*>> {
        val all = type.declaredConstructors.toList()
        return all.sortedWith(
            compareBy<java.lang.reflect.Constructor<*>> { ctor ->
                val n = ctor.parameterCount
                when {
                    n == 2 -> 0
                    n == 1 -> 1
                    else -> 2
                }
            }.thenBy { it.parameterCount }
        )
    }

    /** Resolve primitive setters exactly; older host forks may expose only backing fields. */
    fun setBoolean(target: Any, setter: String, field: String, value: Boolean) {
        val method = target.javaClass.methods.firstOrNull {
            it.name == setter && it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType))
        }
        if (method != null) {
            // 命中的可能是非 public 类的 public 方法：不设 isAccessible 会抛 IllegalAccessException。
            // 而 setter 抛异常时也不能当场炸 —— 老 fork 可能只有一个同义的字段，继续往下兜。
            val ok = runCatching {
                method.isAccessible = true
                method.invoke(target, value)
            }.isSuccess
            if (ok) return
            android.util.Log.w(
                "HyperPods/HostUi",
                "${target.javaClass.simpleName}.$setter failed; falling back to the field"
            )
        }
        var type: Class<*>? = target.javaClass
        while (type != null) {
            val member = try { type.getDeclaredField(field) } catch (_: NoSuchFieldException) { null }
            if (member != null) {
                require(member.type == Boolean::class.javaPrimitiveType) { "Non-boolean host field: $field" }
                member.isAccessible = true
                member.setBoolean(target, value)
                return
            }
            type = type.superclass
        }
        throw NoSuchFieldException("${target.javaClass.name}: $setter / $field")
    }
}
