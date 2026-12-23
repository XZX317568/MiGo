package me.hyperpods.bridge.head.comms;

import android.os.Handler;
import android.telecom.Call;
import android.telecom.TelecomManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.annotation.Resetter;
import org.robolectric.shadows.ShadowCall;
import org.robolectric.shadows.ShadowTelecomManager;

/** Only the system Telecom boundary is replaced; the actual service and targets run unchanged. */
public final class HeadTelecomReplayShadow {
    @Implements(Call.class)
    public static class ConcreteCall extends ShadowCall {
        @RealObject private Call call;
        public int state = Call.STATE_RINGING;
        public Call.Details details;
        public final List<Integer> answers = new ArrayList<>();
        public int rejections;
        public boolean rejectWithMessage;
        public String rejectText;
        public RuntimeException actionFailure;
        private final Map<Call.Callback, Handler> callbacks = new LinkedHashMap<>();

        @Implementation protected int getState() { return state; }
        @Implementation protected Call.Details getDetails() { return details; }
        @Implementation protected void registerCallback(Call.Callback callback, Handler handler) {
            callbacks.put(callback, handler);
        }
        @Implementation protected void unregisterCallback(Call.Callback callback) { callbacks.remove(callback); }
        @Implementation protected void answer(int videoState) {
            answers.add(videoState);
            if (actionFailure != null) throw actionFailure;
        }
        @Implementation protected void reject(boolean withMessage, String text) {
            rejections++;
            rejectWithMessage = withMessage;
            rejectText = text;
            if (actionFailure != null) throw actionFailure;
        }
        public void changeState(int next) {
            state = next;
            for (Map.Entry<Call.Callback, Handler> entry : new ArrayList<>(callbacks.entrySet())) {
                entry.getValue().post(() -> entry.getKey().onStateChanged(call, next));
            }
        }
        public int callbackCount() { return callbacks.size(); }
    }

    @Implements(TelecomManager.class)
    public static class Permission extends ShadowTelecomManager {
        public static boolean granted = true;
        public static int globalActions;
        @Resetter public static void resetPermission() { granted = true; globalActions = 0; }
        @Implementation protected boolean hasManageOngoingCallsPermission() { return granted; }
        @Implementation public boolean endCall() { globalActions++; return true; }
        @Implementation protected void acceptRingingCall() { globalActions++; }
    }
}
