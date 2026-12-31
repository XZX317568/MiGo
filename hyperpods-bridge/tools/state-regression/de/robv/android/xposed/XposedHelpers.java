package de.robv.android.xposed;

import java.lang.reflect.*;
import java.util.*;

/** Test-only ordinary reflection plus explicit dispatch through recorded hook callbacks. */
public final class XposedHelpers {
    private static final Map<Object, Map<String, Object>> additional = new WeakHashMap<>();
    public static Class<?> findClass(String name, ClassLoader loader) {
        // On Android a null loader resolves framework classes from the boot class path.
        // Robolectric keeps those classes in its sandbox loader, not the JVM bootstrap loader.
        try { return loader == null ? Class.forName(name) : Class.forName(name, false, loader); }
        catch (ClassNotFoundException failure) { throw new IllegalArgumentException(name, failure); }
    }
    public static Class<?> findClassIfExists(String name, ClassLoader loader) {
        try { return loader == null ? Class.forName(name) : Class.forName(name, false, loader); }
        catch (ClassNotFoundException missing) { return null; }
    }
    private static Class<?>[] types(ClassLoader loader, Object[] values) {
        Class<?>[] result = new Class<?>[values.length];
        for (int i = 0; i < values.length; i++)
            result[i] = values[i] instanceof Class ? (Class<?>) values[i] : findClass((String) values[i], loader);
        return result;
    }
    public static Method findMethodExact(Class<?> type, String name, Object... parameters) {
        try {
            Method method = type.getDeclaredMethod(name, types(type.getClassLoader(), parameters));
            method.setAccessible(true); return method;
        } catch (ReflectiveOperationException failure) { throw new IllegalArgumentException(name, failure); }
    }
    public static XC_MethodHook.Unhook findAndHookMethod(Class<?> type, String name, Object... parameters) {
        int last = parameters.length - 1;
        return XposedBridge.hookMethod(findMethodExact(type, name, Arrays.copyOf(parameters, last)),
            (XC_MethodHook) parameters[last]);
    }
    public static XC_MethodHook.Unhook findAndHookMethod(String type, ClassLoader loader, String name, Object... parameters) {
        return findAndHookMethod(findClass(type, loader), name, parameters);
    }
    public static XC_MethodHook.Unhook findAndHookConstructor(Class<?> type, Object... parameters) {
        int last = parameters.length - 1;
        try {
            Constructor<?> constructor = type.getDeclaredConstructor(types(type.getClassLoader(), Arrays.copyOf(parameters, last)));
            return XposedBridge.hookMethod(constructor, (XC_MethodHook) parameters[last]);
        } catch (ReflectiveOperationException failure) { throw new IllegalArgumentException(type.getName(), failure); }
    }
    private static Class<?> boxed(Class<?> type) {
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        if (type == boolean.class) return Boolean.class;
        if (type == short.class) return Short.class;
        if (type == byte.class) return Byte.class;
        if (type == char.class) return Character.class;
        if (type == float.class) return Float.class;
        if (type == double.class) return Double.class;
        return type;
    }
    private static boolean matches(Class<?>[] types, Object[] args) {
        if (types.length != args.length) return false;
        for (int i = 0; i < types.length; i++) {
            if (args[i] == null ? types[i].isPrimitive() : !boxed(types[i]).isInstance(args[i])) return false;
        }
        return true;
    }
    private static Object call(Class<?> initial, Object receiver, String name, Object[] args) {
        for (Class<?> type = initial; type != null; type = type.getSuperclass()) {
            for (Method method : type.getDeclaredMethods()) {
                if (!method.getName().equals(name) || !matches(method.getParameterTypes(), args)) continue;
                if ((receiver == null) != Modifier.isStatic(method.getModifiers())) continue;
                try { return XposedBridge.invokeHooked(method, receiver, args); }
                catch (Throwable failure) { throw new IllegalArgumentException(name, failure); }
            }
        }
        throw new IllegalArgumentException("Method not found: " + name);
    }
    public static Object callMethod(Object receiver, String name, Object... args) { return call(receiver.getClass(), receiver, name, args); }
    public static Object callStaticMethod(Class<?> type, String name, Object... args) { return call(type, null, name, args); }
    public static Object newInstance(Class<?> type, Object... args) {
        for (Constructor<?> constructor : type.getDeclaredConstructors()) if (matches(constructor.getParameterTypes(), args)) {
            try { return XposedBridge.constructHooked(constructor, args); }
            catch (Throwable failure) { throw new IllegalArgumentException(type.getName(), failure); }
        }
        throw new IllegalArgumentException("Constructor not found: " + type.getName());
    }
    public static Field findField(Class<?> initial, String name) {
        for (Class<?> type = initial; type != null; type = type.getSuperclass()) {
            try { Field field = type.getDeclaredField(name); field.setAccessible(true); return field; }
            catch (NoSuchFieldException missing) { }
        }
        throw new IllegalArgumentException("Field not found: " + name);
    }
    public static Object getObjectField(Object receiver, String name) {
        try { return findField(receiver.getClass(), name).get(receiver); }
        catch (IllegalAccessException failure) { throw new IllegalArgumentException(name, failure); }
    }
    public static void setObjectField(Object receiver, String name, Object value) {
        try { findField(receiver.getClass(), name).set(receiver, value); }
        catch (IllegalAccessException failure) { throw new IllegalArgumentException(name, failure); }
    }
    public static Object getStaticObjectField(Class<?> type, String name) {
        try { return findField(type, name).get(null); }
        catch (IllegalAccessException failure) { throw new IllegalArgumentException(name, failure); }
    }
    public static int getIntField(Object receiver, String name) { return (Integer) getObjectField(receiver, name); }
    public static long getLongField(Object receiver, String name) { return (Long) getObjectField(receiver, name); }
    public static boolean getBooleanField(Object receiver, String name) { return (Boolean) getObjectField(receiver, name); }
    public static int getStaticIntField(Class<?> type, String name) { return (Integer) getStaticObjectField(type, name); }
    public static void setIntField(Object receiver, String name, int value) {
        try { findField(receiver.getClass(), name).setInt(receiver, value); }
        catch (IllegalAccessException failure) { throw new IllegalArgumentException(name, failure); }
    }
    public static synchronized Object setAdditionalInstanceField(Object receiver, String name, Object value) {
        return additional.computeIfAbsent(receiver, ignored -> new HashMap<>()).put(name, value);
    }
    public static synchronized Object getAdditionalInstanceField(Object receiver, String name) {
        Map<String, Object> values = additional.get(receiver); return values == null ? null : values.get(name);
    }
    public static synchronized Object removeAdditionalInstanceField(Object receiver, String name) {
        Map<String, Object> values = additional.get(receiver); return values == null ? null : values.remove(name);
    }
}
