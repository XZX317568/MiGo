package me.hyperpods.bridge.xposed

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView

/** Reflection / view-tree lookup helpers moved verbatim from SettingsInjector (2026-11-22, 5A-1). */
internal object HostViewQuery {
    private val MISSING = Any()
    private val fieldCache = java.util.concurrent.ConcurrentHashMap<Class<*>, java.util.concurrent.ConcurrentHashMap<String, Any>>()

    internal fun getFieldView(obj: Any, name: String): View? {
        return try {
            val f = findField(obj.javaClass, name) ?: return null
            f.get(obj) as? View
        } catch (_: Throwable) {
            null
        }
    }

    internal fun getFieldAny(obj: Any, name: String): Any? {
        return try {
            val f = findField(obj.javaClass, name) ?: return null
            f.get(obj)
        } catch (_: Throwable) {
            null
        }
    }

    internal fun findField(clazz: Class<*>, name: String): java.lang.reflect.Field? {
        val byName = fieldCache.computeIfAbsent(clazz) { java.util.concurrent.ConcurrentHashMap() }
        byName[name]?.let { cached ->
            return if (cached === MISSING) null else cached as java.lang.reflect.Field
        }
        var c: Class<*>? = clazz
        while (c != null) {
            try {
                val found = c.getDeclaredField(name)
                found.isAccessible = true
                byName[name] = found
                return found
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        byName[name] = MISSING
        return null
    }

    internal fun findViewByIdName(root: View, idName: String): View? {
        // Walk tree and match resources.getResourceEntryName(id)
        return findViewByIdNameRec(root, idName)
    }

    internal fun findViewByIdNameRec(v: View, idName: String): View? {
        try {
            val id = v.id
            if (id != View.NO_ID && id != 0) {
                val name = try {
                    v.resources.getResourceEntryName(id)
                } catch (_: Throwable) {
                    null
                }
                if (name == idName) return v
            }
        } catch (_: Throwable) {
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findViewByIdNameRec(v.getChildAt(i), idName)?.let { return it }
            }
        }
        return null
    }

    internal fun findByTag(root: View, tag: String): View? {
        if (root.tag == tag) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findByTag(root.getChildAt(i), tag)?.let { return it }
            }
        }
        return null
    }

    internal fun collectText(v: View): String = collectText(v, Int.MAX_VALUE)

    /**
     * @param maxDepth how far into the subtree to look. Callers that score *rows* want a shallow
     *   read: with an unlimited walk the whole page's text counts towards its top container, which
     *   ties with the real mode row and — since the walk starts at the root and the comparison is
     *   strict — wins every time.
     */
    internal fun collectText(v: View, maxDepth: Int): String {
        if (maxDepth < 0) return ""
        if (v is TextView) return v.text?.toString().orEmpty()
        if (v is ViewGroup) {
            val sb = StringBuilder()
            for (i in 0 until v.childCount) sb.append(collectText(v.getChildAt(i), maxDepth - 1))
            return sb.toString()
        }
        return ""
    }

    internal fun findFirstTextView(v: View): TextView? {
        if (v is TextView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findFirstTextView(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    internal fun findFirstImageView(v: View): ImageView? {
        if (v is ImageView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findFirstImageView(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    internal fun findContextFrom(obj: Any?): Context? {
        if (obj == null) return null
        if (obj is Context) return obj
        for (fieldName in listOf("mContext", "context", "mActivity", "activity", "mFragment")) {
            try {
                val f = findField(obj.javaClass, fieldName) ?: continue
                f.isAccessible = true
                val v = f.get(obj)
                when (v) {
                    is Context -> return v
                    else -> findContextFrom(v)?.let { return it }
                }
            } catch (_: Throwable) {
            }
        }
        for (m in listOf("getContext", "requireContext", "getActivity")) {
            try {
                val method = obj.javaClass.getMethod(m)
                val v = method.invoke(obj)
                if (v is Context) return v
            } catch (_: Throwable) {
            }
        }
        return null
    }

    internal fun activityDecor(ctx: Context): View? {
        return try {
            val act = ctx as? android.app.Activity ?: return null
            act.window?.decorView
        } catch (_: Throwable) {
            null
        }
    }

}
