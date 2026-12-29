package me.hyperpods.bridge.ui;

import android.Manifest;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import me.hyperpods.bridge.IAirPodsControl;
import me.hyperpods.bridge.IAirPodsCallback;
import me.hyperpods.bridge.R;
import me.hyperpods.bridge.protocol.UiSessionRegistry;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import static org.junit.Assert.*;

/** Real MainActivity lifecycle, intercepting only Android's service registration boundary. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, manifest=Config.NONE, qualifiers="zh-rCN-w400dp-h800dp-mdpi", application=Application.class)
@LooperMode(LooperMode.Mode.PAUSED)
public class UiServiceBindingLifecycleTest {
    private ActivityController<AuditActivity> controller;
    private AuditActivity activity;
    private static final ComponentName SERVICE=new ComponentName("me.hyperpods.bridge", "control");
    @Before public void launch() {
        RuntimeEnvironment.getApplication().getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS);
        HpControlBus.INSTANCE.attach(null);
        UiSessionRegistry.INSTANCE.resetForTest();
        controller=Robolectric.buildActivity(AuditActivity.class).setup();
        activity=controller.get();
    }
    @After public void cleanup() {
        if (controller != null) controller.close();
        HpControlBus.INSTANCE.attach(null);
        UiSessionRegistry.INSTANCE.resetForTest();
    }
    private Object field(String name) throws Exception {
        Field f=MainActivity.class.getDeclaredField(name); f.setAccessible(true); return f.get(activity);
    }
    private ConnectionRecovery.State recoveryState() throws Exception {
        ConnectionRecoveryView view=(ConnectionRecoveryView)field("recoveryView");
        Field f=ConnectionRecoveryView.class.getDeclaredField("displayedState"); f.setAccessible(true);
        return (ConnectionRecovery.State)f.get(view);
    }
    private ServiceConnection connection() throws Exception {return (ServiceConnection)field("conn");}
    private void call(String name) throws Exception {Method m=MainActivity.class.getDeclaredMethod(name);m.setAccessible(true);m.invoke(activity);}
    private void idle(long millis) {Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));}
    private void idleAndDrainStateReader(long millis) {
        idle(millis);
        try {
            Field readerField=HpControlBus.class.getDeclaredField("stateReader"); readerField.setAccessible(true);
            java.util.concurrent.ExecutorService reader=(java.util.concurrent.ExecutorService)readerField.get(HpControlBus.INSTANCE);
            // The first main-thread delivery may enqueue one coalesced follow-up capture.
            for (int round = 0; round < 2; round++) {
                reader.submit(() -> {}).get(5, java.util.concurrent.TimeUnit.SECONDS);
                Shadows.shadowOf(Looper.getMainLooper()).idle();
            }
        } catch (Exception e) { throw new AssertionError("state reader did not drain", e); }
    }
    @Test public void coldCreateAndResumeOwnExactlyOnePendingRegistration() throws Exception {
        assertEquals(1, activity.bindRequests);
        assertEquals(1, activity.registered.size());
        call("startAndBind");
        assertEquals(1, activity.bindRequests);
    }
    @Test public void destroyBeforeBinderArrivesUnbindsTheAcceptedRegistration() throws Exception {
        controller.pause().stop().destroy(); controller=null;
        assertEquals(1, activity.unbindRequests);
        assertTrue(activity.registered.isEmpty());
    }
    @Test public void nullBindingReleasesBeforeBoundedRetry() throws Exception {
        connection().onNullBinding(SERVICE);
        assertEquals(1, activity.unbindRequests);
        assertTrue(activity.registered.isEmpty());
        idle(1_000);
        assertEquals(2, activity.bindRequests);
        assertEquals(1, activity.registered.size());
        assertNull(field("control"));
    }
    @Test public void bindingDiedReleasesBeforeBoundedRetry() throws Exception {
        connection().onBindingDied(SERVICE);
        assertEquals(1, activity.unbindRequests);
        idle(1_000);
        assertEquals(2, activity.bindRequests);
        assertEquals(1, activity.registered.size());
    }
    @Test public void disconnectedRegistrationIsReleasedBeforeExplicitRebind() throws Exception {
        connection().onServiceConnected(SERVICE, new LocalControl());
        connection().onServiceDisconnected(SERVICE);
        assertEquals(0, activity.unbindRequests);
        idle(1_000);
        assertEquals(1, activity.unbindRequests);
        assertEquals(2, activity.bindRequests);
        assertEquals(1, activity.registered.size());
    }
    @Test public void frameworkReconnectCancelsOurRetry() throws Exception {
        connection().onServiceConnected(SERVICE, new LocalControl());
        connection().onServiceDisconnected(SERVICE);
        connection().onServiceConnected(SERVICE, new LocalControl());
        idle(1_000);
        assertEquals(1, activity.bindRequests);
        assertEquals(0, activity.unbindRequests);
        assertEquals(Boolean.TRUE, field("serviceBound"));
    }
    @Test public void acceptedBindingWithoutCallbackTimesOutAndRetriesBoundedly() throws Exception {
        idle(29_000);
        assertEquals("initial registration plus two retries", 3, activity.bindRequests);
        assertEquals(3, activity.unbindRequests);
        assertTrue(activity.registered.isEmpty());
    }
    @Test public void backgroundTimeoutReleasesWithoutStartingServiceAndResumeRetries() throws Exception {
        controller.pause().stop();
        idle(10_000);
        assertEquals(1, activity.bindRequests);
        assertEquals(1, activity.unbindRequests);
        assertTrue(activity.registered.isEmpty());
        controller.start().resume();
        assertEquals(2, activity.bindRequests);
        assertEquals(1, activity.registered.size());
    }
    @Test public void resumingAfterDeepSleepRetiresTheExpiredPendingRegistration() throws Exception {
        controller.pause().stop();
        long uptime = android.os.SystemClock.uptimeMillis();
        org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(30));
        assertEquals("The handler has not used its eight seconds of uptime",
            uptime, android.os.SystemClock.uptimeMillis());
        assertEquals(0, activity.unbindRequests);

        controller.start().resume();

        assertEquals("The old registration's elapsed deadline already passed", 1, activity.unbindRequests);
        assertEquals("Returning to the page starts one fresh registration", 2, activity.bindRequests);
        assertEquals(1, activity.registered.size());
    }
    @Test public void shortSleepKeepsTheOriginalRegistrationAndRemainingDeadline() throws Exception {
        controller.pause().stop();
        long stoppedAt = SystemClock.elapsedRealtime();
        long stoppedUptime = SystemClock.uptimeMillis();
        org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(5));
        long wokeAt = SystemClock.elapsedRealtime();
        assertEquals(stoppedAt + 5_000, wokeAt);
        assertEquals(stoppedUptime, SystemClock.uptimeMillis());
        controller.start().resume();
        assertEquals(1, activity.bindRequests);
        assertEquals(0, activity.unbindRequests);

        // Robolectric 4.14.1 can reset elapsed time to uptime on the next looper advance.
        // Keep the measured sleep and count every awake millisecond during resume as well.
        long deadline = activity.firstBindingAtMs + 8_000;
        assertEquals("Resume must keep the original deadline", deadline, (long) field("bindingDeadlineElapsedMs"));
        long awakeSinceWake = SystemClock.uptimeMillis() - stoppedUptime;
        long remaining = deadline - wokeAt - awakeSinceWake;
        assertTrue("Remaining budget after five seconds of sleep: " + remaining + " ms",
            remaining > 0 && remaining <= 3_000);
        idle(remaining - 1);
        assertEquals(0, activity.unbindRequests);
        idle(1);
        assertEquals("The original deadline includes five seconds spent asleep", 1, activity.unbindRequests);
        idle(1_000);
        assertEquals(2, activity.bindRequests);
    }
    @Test public void aLiveBindingRemainsUsableAfterDeepSleep() throws Exception {
        connection().onServiceConnected(SERVICE, new LocalControl());
        controller.pause().stop();
        org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(2));

        controller.start().resume();
        idle(8_000);

        assertEquals(1, activity.bindRequests);
        assertEquals(0, activity.unbindRequests);
        assertEquals(Boolean.TRUE, field("serviceBound"));
    }
    @Test public void serviceProcessLossWhileStoppedDoesNotPinTheOldRegistrationOnResume() throws Exception {
        connection().onServiceConnected(SERVICE, new LocalControl());
        controller.pause().stop();
        connection().onServiceDisconnected(SERVICE);
        org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(30));
        assertEquals("A hidden page does not start replacement services", 1, activity.bindRequests);

        controller.start().resume();

        assertEquals("The disconnected service registration is released on return", 1, activity.unbindRequests);
        assertEquals(2, activity.bindRequests);
        assertEquals(1, activity.registered.size());
    }
    @Test public void transientPauseAfterDisconnectionConsumesTheExistingRebindOnlyOnce() throws Exception {
        connection().onServiceConnected(SERVICE, new LocalControl());
        controller.pause();
        connection().onServiceDisconnected(SERVICE);
        controller.resume();
        assertEquals(2, activity.bindRequests);

        idle(1_000);

        assertEquals("The old queued retry cannot replace the fresh foreground registration",
            2, activity.bindRequests);
        assertEquals(1, activity.unbindRequests);
        assertEquals(1, activity.registered.size());
    }
    @Test public void backgroundingCancelsAnAlreadyQueuedRebind() throws Exception {
        connection().onNullBinding(SERVICE);
        controller.pause().stop();
        idle(2_000);
        assertEquals(1, activity.bindRequests);
        assertTrue(activity.registered.isEmpty());
        controller.start().resume();
        assertEquals(2, activity.bindRequests);
    }
    @Test public void rejectedForegroundStartDoesNotCrashAndRetriesRemainBounded() throws Exception {
        activity.rejectForegroundStart = true;
        connection().onNullBinding(SERVICE);
        idle(1_000);
        assertEquals(1, activity.bindRequests);
        assertTrue(activity.registered.isEmpty());
        idle(2_000);
        int attempts = activity.startRequests;
        idle(20_000);
        assertEquals(attempts, activity.startRequests);
        activity.rejectForegroundStart = false;
        controller.pause().stop().start().resume();
        assertEquals(2, activity.bindRequests);
    }
    @Test public void destroyedActivityIgnoresLateBinderAndDoesNotRebind() throws Exception {
        ServiceConnection old=connection();
        controller.pause().stop().destroy(); controller=null;
        old.onServiceConnected(SERVICE, new LocalControl());
        old.onBindingDied(SERVICE);
        idle(10_000);
        assertFalse(HpControlBus.INSTANCE.isBound());
        assertEquals(1, activity.bindRequests);
        assertTrue(activity.registered.isEmpty());
    }

    @Test public void oldBindingCallbackQueuedBeforeReplacementCannotInvalidateTheNewSession() throws Exception {
        LocalControl old = new LocalControl();
        connection().onServiceConnected(SERVICE, old);
        IAirPodsCallback retired = old.callback;
        assertNotNull(retired);
        retired.onStateChanged(false, -1, -1, -1, -1, false, false, "", "");
        connection().onServiceConnected(SERVICE, new LocalControl());
        Field generation = HpControlBus.class.getDeclaredField("sessionGeneration");
        generation.setAccessible(true);
        long accepted = generation.getLong(HpControlBus.INSTANCE);
        idle(1);
        assertEquals("Queued work belongs to its original binding", accepted,
            generation.getLong(HpControlBus.INSTANCE));
    }

    @Test public void oldBindingCallbackArrivingAfterReplacementIsIgnored() throws Exception {
        LocalControl old = new LocalControl();
        connection().onServiceConnected(SERVICE, old);
        IAirPodsCallback retired = old.callback;
        connection().onServiceConnected(SERVICE, new LocalControl());
        Field generation = HpControlBus.class.getDeclaredField("sessionGeneration");
        generation.setAccessible(true);
        long accepted = generation.getLong(HpControlBus.INSTANCE);
        retired.onStateChanged(false, -1, -1, -1, -1, false, false, "", "");
        idle(1);
        assertEquals("The retired service must not clear the current bus", accepted,
            generation.getLong(HpControlBus.INSTANCE));
    }

    @Test public void currentCallbackStillInvalidatesButAStoppedPageCannotChangeTheBus() throws Exception {
        LocalControl current = new LocalControl();
        connection().onServiceConnected(SERVICE, current);
        Field generation = HpControlBus.class.getDeclaredField("sessionGeneration");
        generation.setAccessible(true);
        long initial = generation.getLong(HpControlBus.INSTANCE);
        current.callback.onStateChanged(false, -1, -1, -1, -1, false, false, "", "");
        idle(1);
        assertEquals(initial + 1, generation.getLong(HpControlBus.INSTANCE));
        controller.pause().stop();
        long stopped = generation.getLong(HpControlBus.INSTANCE);
        current.callback.onStateChanged(false, -1, -1, -1, -1, false, false, "", "");
        idle(1);
        assertEquals(stopped, generation.getLong(HpControlBus.INSTANCE));
        controller.start().resume();
        long resumed = generation.getLong(HpControlBus.INSTANCE);
        current.callback.onStateChanged(false, -1, -1, -1, -1, false, false, "", "");
        idle(1);
        assertEquals(resumed + 1, generation.getLong(HpControlBus.INSTANCE));
    }

    @Test public void replacingARegistrationOnTheSameBinderRetiresItsOldCallback() throws Exception {
        LocalControl same = new LocalControl();
        connection().onServiceConnected(SERVICE, same);
        IAirPodsCallback previous = same.callback;
        connection().onServiceConnected(SERVICE, same);
        assertNotSame(previous, same.callback);
        // Callbacks are refresh hints; only a fresh Binder read owns the painted state.
        same.linkState=2;
        same.callback.onLinkState(2);
        idleAndDrainStateReader(100);
        assertEquals(ConnectionRecovery.State.DISCONNECTED, recoveryState());
        same.linkState=1;
        previous.onLinkState(1);
        idleAndDrainStateReader(100);
        assertEquals("retired callback cannot refresh the new registration",
            ConnectionRecovery.State.DISCONNECTED, recoveryState());
        same.callback.onLinkState(0);
        idleAndDrainStateReader(100);
        assertEquals("callback payload is ignored; refreshed service value wins",
            ConnectionRecovery.State.STANDBY,recoveryState());
        same.linkState=0; // isConnected is still false: the sample is contradictory.
        same.callback.onLinkState(2);
        idleAndDrainStateReader(100);
        assertEquals(ConnectionRecovery.State.UNKNOWN, recoveryState());
    }
    public static class AuditActivity extends MainActivity {
        int bindRequests, unbindRequests, startRequests;
        long firstBindingAtMs;
        boolean rejectForegroundStart;
        final Set<ServiceConnection> registered=Collections.newSetFromMap(new IdentityHashMap<>());
        @Override protected void onCreate(Bundle state) {setTheme(R.style.Theme_HyperPodsBridge);super.onCreate(state);}
        @Override protected IAirPodsControl previewControl() {return null;}
        @Override protected void requestAppState(String id) { }
        @Override public ComponentName startService(Intent i) {return i.getComponent();}
        @Override public ComponentName startForegroundService(Intent i) {
            startRequests++;
            if (rejectForegroundStart) throw new IllegalStateException("fixture: foreground start not allowed");
            return i.getComponent();
        }
        @Override public boolean bindService(Intent i, ServiceConnection c, int flags) {
            bindRequests++;
            if (bindRequests == 1) firstBindingAtMs = android.os.SystemClock.elapsedRealtime();
            registered.add(c);
            return true;
        }
        @Override public void unbindService(ServiceConnection c) {unbindRequests++;registered.remove(c);}
    }
    public static class LocalControl extends android.os.Binder {
        IAirPodsCallback callback;
        int linkState=2;
        LocalControl() {attachInterface(new IAirPodsControl.Default() {
            @Override public void registerCallback(IAirPodsCallback value) {callback=value;}
            @Override public void unregisterCallback(IAirPodsCallback value) {if (callback==value) callback=null;}
            @Override public String getDeviceName() {return "AirPods Pro";}
            @Override public String getModelNumber() {return "A3049";}
            @Override public String getModelName() {return "AirPods Pro 2";}
            @Override public String getFirmwareVersion() {return "";}
            @Override public String getSerialNumber() {return "";}
            @Override public String getConnectedDeviceAddress() {return "";}
            @Override public String getStatusMessage() {return "";}
            @Override public boolean isBridgeStarted() {return true;}
            @Override public int getLinkState() {return LocalControl.this.linkState;}
        }, "me.hyperpods.bridge.IAirPodsControl");}
    }
}
