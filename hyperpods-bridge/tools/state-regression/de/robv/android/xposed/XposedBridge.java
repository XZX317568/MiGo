package de.robv.android.xposed;

import java.lang.reflect.*;
import java.util.*;

/** Records installed production hooks; test hosts supply original methods, never authorization logic. */
public final class XposedBridge {
    private static final Map<Member, List<XC_MethodHook>> chains = new LinkedHashMap<>();
    public static final Map<Member, XC_MethodHook> hooks = new LinkedHashMap<Member, XC_MethodHook>() {
        @Override public void clear() { super.clear(); chains.clear(); }
    };
    public static final List<String> logs = new ArrayList<>();
    public static void log(String value) { logs.add(value); }
    public static XC_MethodHook.Unhook hookMethod(Member member, XC_MethodHook callback) {
        if (!hooks.containsKey(member)) chains.remove(member);
        chains.computeIfAbsent(member, ignored -> new ArrayList<>()).add(callback);
        hooks.put(member, callback);
        return new XC_MethodHook.Unhook(member, callback);
    }
    static void unhook(Member member, XC_MethodHook callback) {
        if (callback == null) { chains.remove(member); hooks.remove(member); return; }
        List<XC_MethodHook> values = chains.get(member);
        if (values == null) return;
        values.remove(callback);
        if (values.isEmpty()) { chains.remove(member); hooks.remove(member); }
        else hooks.put(member, values.get(values.size() - 1));
    }
    public static Set<XC_MethodHook.Unhook> hookAllMethods(Class<?> type, String name, XC_MethodHook callback) {
        Set<XC_MethodHook.Unhook> result = new LinkedHashSet<>();
        for (Method method : type.getDeclaredMethods())
            if (method.getName().equals(name)) result.add(hookMethod(method, callback));
        return result;
    }
    public static Set<XC_MethodHook.Unhook> hookAllConstructors(Class<?> type, XC_MethodHook callback) {
        Set<XC_MethodHook.Unhook> result = new LinkedHashSet<>();
        for (Constructor<?> constructor : type.getDeclaredConstructors())
            result.add(hookMethod(constructor, callback));
        return result;
    }
    private static List<XC_MethodHook> callbacks(Member member) {
        if (!hooks.containsKey(member)) return Collections.emptyList();
        List<XC_MethodHook> result = new ArrayList<>(chains.getOrDefault(member, Collections.singletonList(hooks.get(member))));
        // Higher priority runs before first and after last, as in Xposed. Sort only the dispatch
        // snapshot so the legacy hooks map and exact-unhook registration bookkeeping stay intact.
        // Stable equal-priority ordering preserves this recorder's old API, not a production guarantee.
        result.sort((left, right) -> Integer.compare(right.priority, left.priority));
        return result;
    }
    public static Object invokeHooked(Method method, Object receiver, Object... args) throws Throwable {
        return invokeHookedWithOriginal(method, receiver, args, (originalReceiver, originalArgs) -> {
            method.setAccessible(true);
            try { return method.invoke(originalReceiver, originalArgs); }
            catch (InvocationTargetException failure) { throw failure.getCause(); }
        });
    }
    @FunctionalInterface
    public interface OriginalCall { Object invoke(Object receiver, Object[] args) throws Throwable; }
    /** Allows real framework lifecycle dispatch exactly once, without a second reflective lifecycle call. */
    public static Object invokeHookedWithOriginal(Method method, Object receiver, Object[] args,
                                                   OriginalCall original) throws Throwable {
        List<XC_MethodHook> list = callbacks(method);
        XC_MethodHook.MethodHookParam param = new XC_MethodHook.MethodHookParam();
        param.method = method; param.thisObject = receiver; param.args = args;
        int entered = 0;
        for (XC_MethodHook callback : list) {
            callback.beforeHookedMethod(param); entered++;
            if (param.returnEarly) break;
        }
        if (!param.returnEarly) {
            try { param.setResult(original.invoke(param.thisObject, param.args)); }
            catch (Throwable failure) { param.setThrowable(failure); }
        }
        for (int i = entered - 1; i >= 0; i--) list.get(i).afterHookedMethod(param);
        if (param.hasThrowable()) throw param.getThrowable();
        return param.getResult();
    }
    public static Object constructHooked(Constructor<?> constructor, Object... args) throws Throwable {
        constructor.setAccessible(true);
        Object instance = constructor.newInstance(args);
        XC_MethodHook.MethodHookParam param = new XC_MethodHook.MethodHookParam();
        param.method = constructor; param.thisObject = instance; param.args = args;
        List<XC_MethodHook> list = callbacks(constructor);
        for (int i = list.size() - 1; i >= 0; i--) list.get(i).afterHookedMethod(param);
        if (param.hasThrowable()) throw param.getThrowable();
        return instance;
    }
}
