package miui.security;

import android.content.Intent;
import android.os.IBinder;

/** Reflection boundary fixture; compiled only with hpUiRender, never in the APK. */
public interface ISecurityManager {
    boolean getApplicationAccessControlEnabled(String packageName);
    boolean checkAccessControlPass(String packageName, Intent activityIntent);

    final class Stub {
        public static IBinder expectedBinder;
        public static ISecurityManager service;
        public static ISecurityManager asInterface(IBinder binder) {
            return binder == expectedBinder ? service : null;
        }
    }
}
