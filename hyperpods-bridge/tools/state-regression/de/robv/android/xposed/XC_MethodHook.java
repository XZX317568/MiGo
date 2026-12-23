package de.robv.android.xposed;

import java.lang.reflect.Member;
import java.util.HashMap;
import java.util.Map;

/** Test-only Xposed callback protocol, including per-invocation extras. */
public abstract class XC_MethodHook {
    public static final int PRIORITY_HIGHEST = 10000;
    public static final int PRIORITY_DEFAULT = 50;
    public static final int PRIORITY_LOWEST = -10000;
    public final int priority;
    public XC_MethodHook() { this(PRIORITY_DEFAULT); }
    public XC_MethodHook(int priority) { this.priority = priority; }
    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {}
    protected void afterHookedMethod(MethodHookParam param) throws Throwable {}
    public static final class MethodHookParam {
        public Member method;
        public Object thisObject;
        public Object[] args;
        private Object result;
        private Throwable throwable;
        boolean returnEarly;
        private final Map<String, Object> extras = new HashMap<>();
        public Object getResult() { return result; }
        public void setResult(Object value) { result = value; throwable = null; returnEarly = true; }
        public Throwable getThrowable() { return throwable; }
        public boolean hasThrowable() { return throwable != null; }
        public void setThrowable(Throwable value) { throwable = value; result = null; returnEarly = true; }
        public void setObjectExtra(String key, Object value) { extras.put(key, value); }
        public Object getObjectExtra(String key) { return extras.get(key); }
    }
    public static final class Unhook {
        private final Member member;
        private final XC_MethodHook callback;
        public Unhook(Member member) { this(member, null); }
        public Unhook(Member member, XC_MethodHook callback) { this.member = member; this.callback = callback; }
        public void unhook() { XposedBridge.unhook(member, callback); }
    }
}
