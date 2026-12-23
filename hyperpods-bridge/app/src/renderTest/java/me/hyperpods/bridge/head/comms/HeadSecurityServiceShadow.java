package me.hyperpods.bridge.head.comms;

import android.os.IBinder;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.Resetter;
import org.robolectric.shadows.ShadowServiceManager;

/** Supplies the actual reflective security-service boundary without replacing other Android services. */
@Implements(className = "android.os.ServiceManager", isInAndroidSdk = false)
public class HeadSecurityServiceShadow extends ShadowServiceManager {
    public static IBinder security;

    @Implementation
    protected static IBinder getService(String name) {
        return "security".equals(name) ? security : ShadowServiceManager.getService(name);
    }

    @Resetter
    public static void resetSecurity() {
        security = null;
        miui.security.ISecurityManager.Stub.expectedBinder = null;
        miui.security.ISecurityManager.Stub.service = null;
    }
}
