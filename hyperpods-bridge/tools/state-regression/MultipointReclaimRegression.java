import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.AuditPublisherProfiles;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.AuditContext;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AuditPlayingAudio;
import android.media.AudioManager;
import android.media.AudioAttributes;
import android.media.AudioPlaybackConfiguration;
import android.media.AuditPlaybackConfiguration;
import me.hyperpods.bridge.protocol.bluetooth.AACPManager;
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.AudioSource;
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.AudioSourceType;
import android.os.Handler;
import android.os.SystemClock;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import kotlin.Unit;
import me.hyperpods.bridge.protocol.AudioProfileControl;
import me.hyperpods.bridge.protocol.DeviceSupportChannel;
import me.hyperpods.bridge.protocol.MediaActions;
import me.hyperpods.bridge.protocol.ProtocolSession;
import me.hyperpods.bridge.xposed.BluetoothA2dpBridge;

/** Real playback callbacks, session mutations and Bluetooth receiver; no device, root or sleeping. */
public final class MultipointReclaimRegression {
    private static final String ADDRESS = "AA:BB:CC:DD:EE:FF";
    /** A third host, so headset reports can distinguish "peer is playing" from "this phone is". */
    private static final String PEER_ADDRESS = "11:22:33:44:55:66";
    private static final List<String> failures = new ArrayList<>();
    private static int checks;
    private static int fixtureNumber;

    private static void check(String label, boolean passed) {
        checks++;
        if (!passed) failures.add(label);
        System.out.println("MULTIPOINT_RECLAIM " + label + " " + (passed ? "passed" : "FAILED"));
    }

    private static final class ScheduledHandler extends Handler {
        private static final class Due {
            final Runnable runnable;
            final long time;
            Due(Runnable runnable, long time) { this.runnable = runnable; this.time = time; }
        }
        final List<Due> queue = new ArrayList<>();
        ScheduledHandler() { super(null); }
        @Override public boolean post(Runnable runnable) { return postDelayed(runnable, 0L); }
        @Override public boolean postDelayed(Runnable runnable, long delay) {
            queue.add(new Due(runnable, SystemClock.now + delay));
            return true;
        }
        @Override public void removeCallbacks(Runnable runnable) {
            queue.removeIf(item -> item.runnable == runnable);
        }
        @Override public void removeCallbacksAndMessages(Object token) { queue.clear(); }
        void advance(long time) { drain(time, false); }
        void resumeLate(long time) { drain(time, true); }
        private void drain(long time, boolean late) {
            while (true) {
                Due next = queue.stream().filter(item -> item.time <= time)
                    .min(Comparator.comparingLong(item -> item.time)).orElse(null);
                if (next == null) break;
                queue.remove(next);
                SystemClock.now = late ? time : next.time;
                next.runnable.run();
            }
            SystemClock.now = time;
        }
    }

    private static final class RecordingContext extends AuditContext {
        final AuditPlayingAudio audio = new AuditPlayingAudio();
        AuditPublisherProfiles profiles;
        final List<Intent> broadcasts = new ArrayList<>();
        final java.util.Map<String, SessionFixtureFields.Preferences> preferences = new java.util.HashMap<>();
        RecordingContext() { super(null); }
        @Override public Context getApplicationContext() { return this; }
        @Override public String getPackageName() { return ""; }
        @Override public Object getSystemService(String name) {
            return Context.AUDIO_SERVICE.equals(name) ? audio : null;
        }
        @Override public String getSystemServiceName(Class<?> type) { return type.getName(); }
        @Override public <T> T getSystemService(Class<T> type) {
            return type == BluetoothManager.class ? type.cast(profiles) : super.getSystemService(type);
        }
        @Override public void sendBroadcast(Intent intent) { broadcasts.add(intent); SupportFixture.receive(intent); }
        @Override public SharedPreferences getSharedPreferences(String name, int mode) {
            return preferences.computeIfAbsent(name, key -> new SessionFixtureFields.Preferences()).api;
        }
    }

    private static final class Fixture implements AutoCloseable {
        final long base = 100_000L + 1_000_000L * fixtureNumber++;
        final RecordingContext context = new RecordingContext();
        final ScheduledHandler handler = new ScheduledHandler();
        final SettingsReportRegression.Preferences preferences = new SettingsReportRegression.Preferences();
        final ProtocolSession session = StateRegression.fixture();
        final MediaActions media = new MediaActions(context);
        final AtomicInteger takeovers = new AtomicInteger();
        final BroadcastReceiver bridgeReceiver;
        boolean callbackHeldMediaLock;
        long yieldedAt = -100_000L;

        Fixture(boolean active) throws Exception {
            SystemClock.now = base;
            SupportFixture.enhancementsEnabled(context);
            context.audio.active = active;
            StateRegression.set(media, "main", handler);
            StateRegression.set(session, "mediaActions", media);
            StateRegression.set(session, "appContext", context);
            StateRegression.set(session, "prefs$delegate", kotlin.LazyKt.lazyOf(preferences.api));
            // These are automatic-reclaim scenarios. A fresh install now intentionally
            // defaults to manual; opt in through the production preference mutation.
            if (session.setBoolFeature("automatic_audio_return", true) != 0)
                throw new AssertionError("fixture could not enable automatic audio return");
            StateRegression.set(session, "airPodsDevice", new BluetoothDevice(ADDRESS));
            StateRegression.set(session, "controlSessionId", base);
            var socket = new android.bluetooth.AuditMemorySocket();
            SessionFixtureFields.admitted(session, ADDRESS, socket);
            me.hyperpods.bridge.protocol.bluetooth.BluetoothConnectionManager.INSTANCE.setAacpSocket(socket);
            media.setOnMusicTakeOver(epoch -> {
                callbackHeldMediaLock |= Thread.holdsLock(media);
                if (media.isMusicReclaimCurrent(epoch)) takeovers.incrementAndGet();
                return Unit.INSTANCE;
            });
            media.setPeerOwnsAudio(() -> true);
            media.setPeerOccupiesAudio(() -> true);
            media.setAutoReclaimAllowed(() -> SystemClock.now - yieldedAt > 3000L);
            media.start();
            Constructor<?> constructor = Class.forName(
                "me.hyperpods.bridge.xposed.BluetoothA2dpBridge$register$receiver$1"
            ).getDeclaredConstructor();
            constructor.setAccessible(true);
            bridgeReceiver = (BroadcastReceiver) constructor.newInstance();
        }

        void playback(long offset, boolean active) throws Exception {
            handler.advance(base + offset);
            context.audio.active = active;
            ((AudioManager.AudioPlaybackCallback) StateRegression.get(media, "cb"))
                .onPlaybackConfigChanged(null);
        }

        void yield() throws Exception {
            yieldedAt = SystemClock.now;
            media.onYieldedToPeer();
            playback(SystemClock.now - base + 100L, false);
        }

        void pendingPlay() throws Exception { this.yield(); playback(1500L, true); }

        void sessionYield() throws Exception {
            StateRegression.call(session, "yieldToPeerLibrePods", new Class<?>[]{String.class}, "regression");
        }

        void sessionReclaim(long epoch) {
            try {
                StateRegression.call(session, "onMusicReclaimRequested", new Class<?>[]{long.class}, epoch);
            } catch (Exception error) { throw new AssertionError(error); }
        }

        void notePeer(boolean holds) throws Exception {
            StateRegression.call(session, "setPeerHoldsAudio", new Class<?>[]{boolean.class, String.class},
                holds, "regression");
        }

        /**
         * Real headset occupancy evidence, written through the production
         * [PeerAudioState.source] entry that `peerOccupiesAudio` reads. Automatic reclaim
         * requires this report; legacy ownership (`peerOwnsAudio`) cannot stand in for it.
         */
        void noteOccupancy(boolean peerPlays) throws Exception {
            Object peerAudio = StateRegression.get(session, "peerAudio");
            String local = (String) StateRegression.get(session, "localMac");
            String source = peerPlays ? PEER_ADDRESS : local;
            StateRegression.call(peerAudio, "source",
                new Class<?>[]{String.class, String.class, String.class},
                source, "media", local);
            boolean remote = (Boolean) StateRegression.call(peerAudio, "getRemote", new Class<?>[]{});
            if (remote != peerPlays)
                throw new AssertionError("fixture occupancy report did not reach peerAudio.remote");
        }

        Intent deliverState() {
            Intent intent = context.broadcasts.stream()
                .filter(item -> "com.android.bluetooth".equals(item.getPackage())
                    && item.hasExtra(BluetoothA2dpBridge.EXTRA_PEER_HOLDS_AUDIO))
                .reduce((first, second) -> second).orElseThrow();
            bridgeReceiver.onReceive(context, intent);
            return intent;
        }

        Intent syncAndDeliver() throws Exception {
            context.broadcasts.clear();
            StateRegression.call(session, "syncPeerHoldsAudioToBridge", new Class<?>[]{});
            if (context.broadcasts.stream().filter(i -> i.hasExtra(BluetoothA2dpBridge.EXTRA_PEER_HOLDS_AUDIO)).count() != 3)
                throw new AssertionError("missing state broadcasts");
            return deliverState();
        }

        boolean suppresses() throws Exception {
            return (Boolean) StateRegression.call(BluetoothA2dpBridge.INSTANCE,
                "peerHoldsAudioNow", new Class<?>[]{});
        }

        @Override public void close() throws Exception {
            ((java.util.concurrent.atomic.AtomicBoolean) StateRegression.get(session, "running")).set(false);
            StateRegression.call(session, "closeSocket", new Class<?>[]{});
            media.stop();
            me.hyperpods.bridge.protocol.bluetooth.BluetoothConnectionManager.INSTANCE.setAacpSocket(null);
            handler.removeCallbacksAndMessages(null);
            Handler.posted.clear();
        }
    }

    private static void playbackEdges() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.pendingPlay();
            check("yield_window_keeps_peer_until_3s", f.takeovers.get() == 0);
            f.handler.advance(f.base + 3000L);
            check("yield_window_not_bypassed_at_exact_boundary", f.takeovers.get() == 0);
            f.handler.advance(f.base + 3001L);
            check("saved_play_reclaimed_without_another_callback", f.takeovers.get() == 1);
            f.playback(4000L, true);
            f.handler.advance(f.base + 10_000L);
            check("saved_play_consumed_exactly_once", f.takeovers.get() == 1);
            check("reclaim_callback_outside_media_lock", !f.callbackHeldMediaLock);
        }
        try (Fixture f = new Fixture(true)) {
            f.yield();
            f.playback(200L, true);
            check("fast_continue_after_our_pause_still_waits", f.takeovers.get() == 0);
            f.handler.advance(f.base + 3001L);
            check("fast_continue_inside_800ms_is_not_lost", f.takeovers.get() == 1);
        }
        for (long gap : new long[]{100L, 400L}) {
            try (Fixture f = new Fixture(false)) {
                f.playback(0L, false);
                f.playback(gap, true);
                f.handler.advance(f.base + 1000L);
                f.playback(1100L, true);
                check("only_play_edge_" + gap + "ms_exactly_once", f.takeovers.get() == 1);
            }
        }
        try (Fixture f = new Fixture(true)) {
            f.yield();
            f.playback(4000L, true);
            check("slow_switch_still_immediate", f.takeovers.get() == 1);
        }
        try (Fixture f = new Fixture(false)) {
            f.media.sendPlay(false, true);
            f.playback(100L, true);
            f.playback(1200L, true);
            f.handler.advance(f.base + 5000L);
            check("own_play_key_and_unchanged_report_cannot_reclaim", f.takeovers.get() == 0);
        }
    }

    private static void cancellationBoundaries() throws Exception {
        for (String boundary : new String[]{"pause", "no_callback_pause", "stop", "disable", "close", "replace", "yield", "manual_takeover"}) {
            try (Fixture f = new Fixture(true)) {
                f.pendingPlay();
                if (boundary.equals("pause")) f.playback(1600L, false);
                else if (boundary.equals("no_callback_pause")) f.context.audio.active = false;
                else if (boundary.equals("stop")) f.media.stop();
                else if (boundary.equals("disable")) f.session.setMultiDeviceEnabled(false);
                else if (boundary.equals("close") || boundary.equals("replace")) {
                    StateRegression.call(f.session, "closeSocket", new Class<?>[]{});
                    if (boundary.equals("replace")) {
                        StateRegression.set(f.session, "airPodsDevice", new BluetoothDevice("AA:BB:CC:DD:EE:00"));
                    }
                } else if (boundary.equals("yield")) f.media.onYieldedToPeer();
                else f.media.beginTakeoverPlayback();
                f.handler.advance(f.base + 10_000L);
                check(boundary + "_revokes_saved_play", f.takeovers.get() == 0
                    && StateRegression.get(f.media, "pendingMusicReclaim") == null);
            }
        }
        try (Fixture f = new Fixture(true)) {
            f.pendingPlay();
            f.playback(2000L, true);
            f.playback(2800L, true);
            f.handler.resumeLate(f.base + 8000L);
            check("frozen_main_loop_expires_request_and_releases_task", f.takeovers.get() == 0
                && StateRegression.get(f.media, "pendingMusicReclaim") == null);
        }
        try (Fixture f = new Fixture(false)) {
            StateRegression.set(f.session, "connected", false);
            f.noteOccupancy(true);
            f.media.setOnMusicTakeOver(epoch -> { f.sessionReclaim(epoch); return Unit.INSTANCE; });
            f.playback(400L, true);
            check("unworn_phone_playback_cannot_reclaim", StateRegression.get(f.session, "pendingAudioTakeover") == null);
        }
        try (Fixture f = new Fixture(false)) {
            StateRegression.set(f.session, "connected", false);
            StateRegression.set(f.session, "leftStablyWorn", true);
            f.noteOccupancy(true);
            f.media.setOnMusicTakeOver(epoch -> { f.sessionReclaim(epoch); return Unit.INSTANCE; });
            f.playback(400L, true);
            check("current_playback_epoch_can_queue_control_recovery",
                StateRegression.get(f.session, "pendingAudioTakeover") != null);
        }
        try (Fixture f = new Fixture(false)) {
            f.noteOccupancy(true);
            f.media.setOnMusicTakeOver(epoch -> {
                try {
                    // Exercise the actual session boundary between media validation and its consumer.
                    StateRegression.call(f.session, "closeSocket", new Class<?>[]{});
                    StateRegression.set(f.session, "airPodsDevice", new BluetoothDevice("AA:BB:CC:DD:EE:00"));
                } catch (Exception error) { throw new AssertionError(error); }
                f.sessionReclaim(epoch);
                return Unit.INSTANCE;
            });
            f.playback(400L, true);
            check("consumer_rechecks_epoch_after_device_session_replacement",
                StateRegression.get(f.session, "pendingAudioTakeover") == null);
        }
    }

    private static void bindQueuedReturn(Fixture f) throws Exception {
        StateRegression.set(f.session, "connected", false);
        StateRegression.set(f.session, "earDetection", false);
        // Use the production binding, including the pause consumer, after replacing media.
        StateRegression.call(f.session, "bindCallbacks", new Class<?>[]{});
        // The production binding reads occupancy from the session's own headset report, so the
        // positive reclaim scenarios must supply that evidence instead of the fixture lambda.
        f.noteOccupancy(true);
    }

    private static void queuedPlaybackCancellation() throws Exception {
        for (String boundary : new String[]{"callback_pause", "explicit_pause"}) {
            try (Fixture f = new Fixture(false)) {
                bindQueuedReturn(f);
                f.playback(400L, true);
                check(boundary + "_first_play_queues_return",
                    StateRegression.get(f.session, "pendingAudioTakeover") != null);
                if (boundary.equals("callback_pause")) f.playback(500L, false);
                else f.media.sendPause(true, false);
                check(boundary + "_immediately_revokes_queued_return",
                    StateRegression.get(f.session, "pendingAudioTakeover") == null);
            }
        }
        try (Fixture f = new Fixture(false)) {
            bindQueuedReturn(f);
            f.playback(400L, true);
            Object old = StateRegression.get(f.session, "pendingAudioTakeover");
            f.playback(500L, false);
            f.playback(900L, true);
            Object fresh = StateRegression.get(f.session, "pendingAudioTakeover");
            check("new_play_after_queued_pause_owns_a_new_request",
                old != null && fresh != null && old != fresh);
            f.playback(1000L, true);
            check("duplicate_active_does_not_replace_new_queued_intent",
                fresh == StateRegression.get(f.session, "pendingAudioTakeover"));
            f.playback(1100L, false);
            check("new_queued_intent_remains_revocable",
                StateRegression.get(f.session, "pendingAudioTakeover") == null);
        }
        try (Fixture f = new Fixture(false)) {
            bindQueuedReturn(f);
            check("paused_automatic_entry_cannot_queue",
                f.session.takeOverAudio(false) != 0 &&
                StateRegression.get(f.session, "pendingAudioTakeover") == null);
            check("paused_explicit_entry_can_still_queue", f.session.takeOverAudio(true) == 0);
            Object manual = StateRegression.get(f.session, "pendingAudioTakeover");
            f.playback(400L, false);
            check("unchanged_inactive_does_not_cancel_explicit_output_choice",
                manual != null && manual == StateRegression.get(f.session, "pendingAudioTakeover"));
            f.session.setBoolFeature("automatic_audio_return", false);
            check("manual_only_policy_retains_explicit_output_choice",
                manual == StateRegression.get(f.session, "pendingAudioTakeover"));
            check("queuing_manual_output_never_sends_play", f.context.audio.dispatches.get() == 0);
            f.media.sendPause(true, false);
            check("explicit_pause_still_cancels_explicit_queued_output",
                StateRegression.get(f.session, "pendingAudioTakeover") == null);
        }
        try (Fixture f = new Fixture(false)) {
            bindQueuedReturn(f);
            f.playback(400L, true);
            Object automatic = StateRegression.get(f.session, "pendingAudioTakeover");
            f.handler.advance(f.base + 20401L);
            check("manual_output_replaces_expired_automatic_queue", f.session.takeOverAudio(true) == 0);
            Object manual = StateRegression.get(f.session, "pendingAudioTakeover");
            check("expired_automatic_and_fresh_manual_are_distinct",
                automatic != null && manual != null && automatic != manual);
            f.playback(20500L, false);
            check("expired_automatic_playback_cannot_cancel_replacement_manual",
                manual == StateRegression.get(f.session, "pendingAudioTakeover"));
        }
    }

    private static void coalescedPauseObservation() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.yieldedAt = SystemClock.now;
            f.media.onYieldedToPeer();
            f.context.audio.active = false; // The player paused, but Android omitted its callback.
            f.handler.advance(f.base + 500L);
            check("observed_yield_pause_repairs_missing_callback_baseline",
                Boolean.FALSE.equals(StateRegression.get(f.media, "lastKnownIsMusicActive")));
            f.playback(1500L, true);
            check("coalesced_pause_keeps_protection_window", f.takeovers.get() == 0);
            f.handler.advance(f.base + 3001L);
            check("coalesced_pause_then_play_reclaims_once", f.takeovers.get() == 1);
            f.playback(4000L, true);
            f.handler.advance(f.base + 10_000L);
            check("coalesced_pause_reclaim_not_renewed", f.takeovers.get() == 1);
        }
        for (boolean yield : new boolean[]{false, true}) {
            try (Fixture f = new Fixture(true)) {
                if (yield) {
                    f.yieldedAt = SystemClock.now;
                    f.media.onYieldedToPeer();
                } else f.media.sendPause(true, false);
                // A pause key is not evidence the player actually stopped.
                f.playback(20L, true);
                f.playback(800L, true);
                f.handler.advance(f.base + 10_000L);
                check("ineffective_" + (yield ? "yield" : "pause") + "_never_invents_play_edge",
                    f.takeovers.get() == 0 && StateRegression.get(f.media, "pendingMusicReclaim") == null);
            }
        }
        try (Fixture f = new Fixture(true)) {
            f.media.onYieldedToPeer();
            f.context.audio.active = false;
            StateRegression.call(f.session, "closeSocket", new Class<?>[]{});
            f.handler.advance(f.base + 500L);
            check("closed_session_cancels_late_pause_observation",
                Boolean.TRUE.equals(StateRegression.get(f.media, "lastKnownIsMusicActive")));
        }
    }

    private static void repeatedSessionYield() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.media.setAutoReclaimAllowed(() -> {
                try {
                    return SystemClock.now - ((Number) StateRegression.get(f.session, "lastYieldAtMs")).longValue() > 3000L;
                } catch (Exception error) { throw new AssertionError(error); }
            });
            f.sessionYield();
            f.playback(100L, false);
            f.playback(150L, true);
            check("first_session_yield_queues_fast_play", StateRegression.get(f.media, "pendingMusicReclaim") != null);
            f.handler.advance(f.base + 300L);
            f.sessionYield(); // The real 400ms protocol-packet dedupe must not skip cancellation.
            check("duplicate_session_yield_revokes_saved_play",
                StateRegression.get(f.media, "pendingMusicReclaim") == null);
            check("duplicate_session_yield_refreshes_settle_clock",
                ((Number) StateRegression.get(f.session, "lastYieldAtMs")).longValue() == f.base + 300L);
            f.handler.advance(f.base + 3100L);
            check("old_play_never_reclaims_after_newer_session_yield", f.takeovers.get() == 0);
            f.playback(3101L, false);
            f.playback(3150L, true);
            f.handler.advance(f.base + 3300L);
            check("new_play_waits_for_latest_yield_window", f.takeovers.get() == 0);
            f.handler.advance(f.base + 3301L);
            check("new_play_after_duplicate_yield_reclaims_once", f.takeovers.get() == 1);
        }
    }

    private static void disabledPeerState() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.notePeer(true);
            f.syncAndDeliver();
            check("enabled_peer_still_suppresses_watchdog", f.suppresses());
            f.context.broadcasts.clear();
            check("disable_returns_ok", f.session.setMultiDeviceEnabled(false) == 0);
            Intent cleared = f.deliverState();
            check("disable_immediately_publishes_false_peer_and_passive",
                !cleared.getBooleanExtra(BluetoothA2dpBridge.EXTRA_PEER_HOLDS_AUDIO, true)
                    && !cleared.getBooleanExtra(BluetoothA2dpBridge.EXTRA_PASSIVE_CONTROL, true)
                    && !f.suppresses());
            check("disable_clears_memory_and_persists_all_three_flags",
                Boolean.FALSE.equals(StateRegression.get(f.session, "peerHoldsAudio"))
                    && Boolean.FALSE.equals(f.preferences.values.get("peer_holds_audio"))
                    && Boolean.FALSE.equals(f.preferences.values.get("multi_device"))
                    && Boolean.FALSE.equals(f.preferences.values.get("vendor_id_spoof")));
            f.notePeer(true); // An already-entered source callback reaches the write point late.
            f.syncAndDeliver();
            check("late_peer_report_cannot_restore_disabled_state", !f.suppresses()
                && Boolean.FALSE.equals(f.preferences.values.get("peer_holds_audio")));
            SystemClock.now += 601_000L;
            f.context.broadcasts.clear();
            StateRegression.call(f.session, "syncPeerHoldsAudioToBridge", new Class<?>[]{});
            check("disabled_sync_cannot_renew_old_peer_ttl", !f.suppresses()
                && f.context.broadcasts.isEmpty() && DeviceSupportChannel.INSTANCE.token(ADDRESS) == null);
        }
        for (boolean enabled : new boolean[]{false, true}) {
            try (Fixture f = new Fixture(false)) {
                f.preferences.values.put("multi_device", enabled);
                f.preferences.values.put("peer_holds_audio", true);
                StateRegression.call(f.session, "restoreMultipointPreferences", new Class<?>[]{});
                f.syncAndDeliver();
                check("restore_" + enabled + "_normalizes_old_preferences",
                    Boolean.valueOf(enabled).equals(StateRegression.get(f.session, "peerHoldsAudio"))
                        && Boolean.valueOf(enabled).equals(f.preferences.values.get("peer_holds_audio"))
                        && f.suppresses() == enabled);
            }
        }
        try (Fixture f = new Fixture(false)) {
            StateRegression.set(f.session, "connected", false);
            f.session.takeOverAudio(true);
            check("manual_request_before_disable_is_queued", StateRegression.get(f.session, "pendingAudioTakeover") != null);
            long generation = ((Number) StateRegression.get(f.session, "takeoverGeneration")).longValue();
            f.session.setMultiDeviceEnabled(false);
            check("disable_drops_older_queued_takeover_and_generation", StateRegression.get(f.session, "pendingAudioTakeover") == null
                && ((Number) StateRegression.get(f.session, "takeoverGeneration")).longValue() > generation);
            check("new_single_device_manual_takeover_can_still_queue", f.session.takeOverAudio(true) == 0
                && StateRegression.get(f.session, "pendingAudioTakeover") != null);
            check("preference_switch_does_not_send_media_keys", f.context.audio.dispatches.get() == 0);
        }
        try (Fixture f = new Fixture(false)) {
            f.session.setMultiDeviceEnabled(false);
            StateRegression.set(f.session, "connected", false);
            f.media.setOnMusicTakeOver(epoch -> { f.sessionReclaim(epoch); return Unit.INSTANCE; });
            f.playback(400L, true);
            check("disabled_mode_rejects_new_automatic_reclaim", StateRegression.get(f.session, "pendingAudioTakeover") == null);
        }
        try (Fixture f = new Fixture(false)) {
            f.notePeer(true);
            StateRegression.set(f.session, "airPodsDevice", null);
            f.context.broadcasts.clear();
            f.session.setMultiDeviceEnabled(false);
            check("unknown_address_still_clears_local_policy_without_fake_broadcast",
                !AudioProfileControl.INSTANCE.getPeerHoldsAudio() && f.context.broadcasts.isEmpty());
        }
    }

    private static void checkAudioEnvelope(String label, List<Intent> intents, DeviceSupportChannel.Token token) {
        check(label, !intents.isEmpty() && intents.stream().allMatch(i ->
            ADDRESS.equals(i.getStringExtra(BluetoothA2dpBridge.EXTRA_ADDRESS))
                && i.getLongExtra("support_publisher", -1) == token.getPublisher()
                && i.getLongExtra("support_session", -1) == token.getSession()));
    }

    private static void attemptAudioPublications(RecordingContext context, String address) {
        AudioProfileControl.INSTANCE.announcePeerHoldsAudio(context, address, true, true);
        BluetoothDevice device = new BluetoothDevice(address);
        AudioProfileControl.INSTANCE.connectAudio(context, device);
        AudioProfileControl.INSTANCE.disconnectAudio(context, device);
        AudioProfileControl.INSTANCE.ensurePhoneSignal(context, device);
    }

    private static void replaceAdmission(Fixture f) throws Exception {
        long session = ((Number) StateRegression.get(f.session, "controlSessionId")).longValue() + 1L;
        StateRegression.set(f.session, "controlSessionId", session);
        SupportFixture.publish(f.context, ADDRESS, session);
    }

    private static void publisherAdmission() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.context.broadcasts.clear();
            attemptAudioPublications(f.context, "11:22:33:44:55:66");
            AudioProfileControl.INSTANCE.announcePeerHoldsAudio(f.context, null, true, true);
            check("unknown_audio_target_emits_no_commands_or_peer_state", f.context.broadcasts.isEmpty()
                && !AudioProfileControl.INSTANCE.getPeerHoldsAudio());
            var token = DeviceSupportChannel.INSTANCE.token(ADDRESS);
            AudioProfileControl.INSTANCE.announcePeerHoldsAudio(f.context,
                ADDRESS.toLowerCase(java.util.Locale.ROOT), true, false);
            check("peer_state_preserves_three_package_fanout", f.context.broadcasts.size() == 3);
            checkAudioEnvelope("peer_state_carries_canonical_target_and_current_token", f.context.broadcasts, token);
            Intent old = f.deliverState();
            check("real_audio_receiver_accepts_authorized_publisher_state", f.suppresses());
            f.context.broadcasts.clear();
            AudioProfileControl.INSTANCE.ensurePhoneSignal(f.context, new BluetoothDevice(ADDRESS));
            check("admitted_hfp_preserves_three_package_fanout", f.context.broadcasts.size() == 3);
            checkAudioEnvelope("hfp_commands_carry_current_token", f.context.broadcasts, token);

            replaceAdmission(f);
            token = DeviceSupportChannel.INSTANCE.token(ADDRESS);
            check("same_address_new_session_drops_old_local_peer_state", !AudioProfileControl.INSTANCE.getPeerHoldsAudio());
            f.context.broadcasts.clear();
            AudioProfileControl.INSTANCE.announcePeerHoldsAudio(f.context, ADDRESS, false, false);
            f.deliverState();
            f.bridgeReceiver.onReceive(f.context, old);
            check("old_session_state_cannot_restore_peer_suppression", !f.suppresses());
            f.context.broadcasts.clear();
            AudioProfileControl.INSTANCE.ensurePhoneSignal(f.context, new BluetoothDevice(ADDRESS));
            check("new_session_hfp_is_not_deduped_against_previous_session", f.context.broadcasts.size() == 3);
            checkAudioEnvelope("reconnected_hfp_uses_new_token", f.context.broadcasts, token);
            check("reconnected_hfp_does_not_inherit_peer_hold", f.context.broadcasts.stream().noneMatch(i ->
                i.getBooleanExtra(BluetoothA2dpBridge.EXTRA_PEER_HOLDS_AUDIO, true)));
            f.context.broadcasts.clear();
            AudioProfileControl.INSTANCE.connectAudio(f.context, new BluetoothDevice(ADDRESS));
            AudioProfileControl.INSTANCE.disconnectAudio(f.context, new BluetoothDevice(ADDRESS));
            check("admitted_a2dp_connect_and_disconnect_keep_fanout", f.context.broadcasts.size() == 6);
            checkAudioEnvelope("a2dp_commands_carry_current_token", f.context.broadcasts, token);

            AudioProfileControl.INSTANCE.announcePeerHoldsAudio(f.context, ADDRESS, true, false);
            Intent expiring = f.deliverState();
            AudioProfileControl.INSTANCE.announcePeerHoldsAudio(f.context, ADDRESS, false, false);
            f.deliverState();
            SystemClock.now += 30_000L;
            f.context.broadcasts.clear();
            attemptAudioPublications(f.context, ADDRESS);
            f.bridgeReceiver.onReceive(f.context, expiring);
            check("expired_audio_publishers_and_late_state_are_inert", f.context.broadcasts.isEmpty()
                && !AudioProfileControl.INSTANCE.getPeerHoldsAudio() && !f.suppresses());

            replaceAdmission(f);
            token = DeviceSupportChannel.INSTANCE.token(ADDRESS);
            AudioProfileControl.INSTANCE.announcePeerHoldsAudio(f.context, ADDRESS, true, false);
            Intent revoked = f.deliverState();
            AudioProfileControl.INSTANCE.announcePeerHoldsAudio(f.context, ADDRESS, false, false);
            f.deliverState();
            DeviceSupportChannel.INSTANCE.publish(f.context, ADDRESS, "A3049", token.getSession(), false);
            f.context.broadcasts.clear();
            attemptAudioPublications(f.context, ADDRESS);
            f.bridgeReceiver.onReceive(f.context, revoked);
            check("revoked_audio_publishers_and_late_state_are_inert", f.context.broadcasts.isEmpty()
                && !AudioProfileControl.INSTANCE.getPeerHoldsAudio() && !f.suppresses());
        }
    }

    private static void localProfileAdmission() throws Exception {
        for (String change : new String[]{"current", "expired", "withdrawn", "replaced", "other_address", "during_policy"}) {
            try (Fixture f = new Fixture(false)) {
                f.context.profiles = new AuditPublisherProfiles();
                var adapter = f.context.profiles.adapter;
                var profile = new AuditPublisherProfiles.Profile();
                AudioProfileControl.INSTANCE.connectAudio(f.context, new BluetoothDevice("11:22:33:44:55:66"));
                check("unknown_local_target_" + change + "_never_requests_proxy", adapter.listeners.isEmpty());
                AudioProfileControl.INSTANCE.connectAudio(f.context, new BluetoothDevice(ADDRESS));
                check("admitted_local_target_" + change + "_requests_one_proxy", adapter.listeners.size() == 1);
                long session = ((Number) StateRegression.get(f.session, "controlSessionId")).longValue();
                if (change.equals("expired")) SystemClock.now += 30_000L;
                else if (change.equals("withdrawn"))
                    DeviceSupportChannel.INSTANCE.publish(f.context, ADDRESS, "A3049", session, false);
                else if (change.equals("replaced")) replaceAdmission(f);
                else if (change.equals("other_address"))
                    SupportFixture.publish(f.context, "11:22:33:44:55:66", session + 1L);
                else if (change.equals("during_policy")) profile.afterPolicy = () ->
                    DeviceSupportChannel.INSTANCE.publish(f.context, ADDRESS, "A3049", session, false);
                adapter.listeners.get(0).onServiceConnected(BluetoothProfile.A2DP, profile);
                check("local_callback_" + change + "_respects_captured_lease",
                    profile.policyWrites == (change.equals("current") || change.equals("during_policy") ? 1 : 0)
                        && profile.connects == (change.equals("current") ? 1 : 0) && adapter.closes == 1);
                if (change.equals("other_address"))
                    DeviceSupportChannel.INSTANCE.publish(f.context, "11:22:33:44:55:66", "A3049", session + 1L, false);
            }
        }
    }

    private static void wearDeferredPlayback() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.media.setWearAllowsReclaim(() -> false);
            f.playback(400L, true);
            check("unworn_play_is_saved_not_claimed", f.takeovers.get() == 0);
            f.handler.advance(f.base + 20000L);
            f.media.setWearAllowsReclaim(() -> true);
            f.media.resumeReclaimAfterWear();
            check("wear_replays_same_uninterrupted_play_after_old_deadline", f.takeovers.get() == 1);
            f.media.resumeReclaimAfterWear();
            check("wear_does_not_replay_consumed_edge", f.takeovers.get() == 1);
        }
        for (String revoke : new String[]{"pause", "yield", "stop", "session"}) {
            try (Fixture f = new Fixture(false)) {
                f.media.setWearAllowsReclaim(() -> false);
                f.playback(400L, true);
                if (revoke.equals("pause")) f.playback(1000L, false);
                else if (revoke.equals("yield")) f.media.onYieldedToPeer();
                else if (revoke.equals("stop")) f.media.stop();
                else StateRegression.call(f.session, "closeSocket", new Class<?>[]{});
                f.media.setWearAllowsReclaim(() -> true);
                f.media.resumeReclaimAfterWear();
                check("wear_cannot_revive_" + revoke, f.takeovers.get() == 0);
            }
        }
        try (Fixture f = new Fixture(true)) {
            f.media.resumeReclaimAfterWear();
            check("wear_alone_does_not_invent_playback_edge", f.takeovers.get() == 0);
        }
    }

    /**
     * Legacy ownership is not evidence that the peer is playing: `peerOwnsAudio` also turns true
     * from its `!aacp.owns` fallback while this phone owns the audio. Only the headset's own
     * occupancy report may authorise an automatic reclaim, so each of the three paths exercised
     * above (plain playback edge, end of the yield window, stable-wear resume) must stay quiet
     * when that report is false even though legacy ownership stays true.
     */
    private static void legacyOwnershipIsNotOccupancy() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.media.setPeerOwnsAudio(() -> true);
            f.media.setPeerOccupiesAudio(() -> false);
            f.playback(400L, true);
            check("legacy_ownership_alone_never_reclaims_plain_play_edge", f.takeovers.get() == 0);
            f.handler.advance(f.base + 10_000L);
            check("legacy_ownership_plain_play_edge_never_retries", f.takeovers.get() == 0);
        }
        try (Fixture f = new Fixture(true)) {
            f.media.setPeerOwnsAudio(() -> true);
            f.media.setPeerOccupiesAudio(() -> false);
            f.pendingPlay();
            check("legacy_ownership_still_saves_play_across_yield",
                f.takeovers.get() == 0 && StateRegression.get(f.media, "pendingMusicReclaim") != null);
            f.handler.advance(f.base + 3000L);
            f.handler.advance(f.base + 3001L);
            check("legacy_ownership_yield_window_end_does_not_reclaim", f.takeovers.get() == 0
                && StateRegression.get(f.media, "pendingMusicReclaim") == null);
        }
        try (Fixture f = new Fixture(false)) {
            f.media.setPeerOwnsAudio(() -> true);
            f.media.setPeerOccupiesAudio(() -> false);
            f.media.setWearAllowsReclaim(() -> false);
            f.playback(400L, true);
            // A stale ownership fallback must not even reach the wear gate, so nothing is saved.
            check("legacy_ownership_cannot_defer_play_for_wear", f.takeovers.get() == 0
                && StateRegression.get(f.media, "pendingMusicReclaim") == null);
            f.media.setWearAllowsReclaim(() -> true);
            f.media.resumeReclaimAfterWear();
            check("stable_wear_resume_without_occupancy_does_not_reclaim", f.takeovers.get() == 0);
        }
        // The peer report can change while the same uninterrupted play waits for stable wear:
        // the headset then reports the audio as local, which is positive evidence there is
        // nothing left to take back. Ownership stays true, so only occupancy can stop it.
        try (Fixture f = new Fixture(false)) {
            f.media.setPeerOwnsAudio(() -> true);
            f.media.setPeerOccupiesAudio(() -> true);
            f.media.setWearAllowsReclaim(() -> false);
            f.playback(400L, true);
            check("occupancy_defers_play_while_wear_is_unstable", f.takeovers.get() == 0
                && StateRegression.get(f.media, "wearDeferredEpoch") != null);
            f.media.setPeerOccupiesAudio(() -> false);
            f.media.setWearAllowsReclaim(() -> true);
            f.media.resumeReclaimAfterWear();
            check("wear_resume_after_evidence_became_local_does_not_reclaim",
                f.takeovers.get() == 0 && StateRegression.get(f.media, "wearDeferredEpoch") == null);
            f.media.resumeReclaimAfterWear();
            f.handler.advance(f.base + 10_000L);
            check("local_evidence_releases_deferred_play_exactly_once", f.takeovers.get() == 0);
        }
        // Paired positive: the same deferred-play path must still reclaim while the headset
        // keeps reporting the peer, so the negatives above are not vacuous.
        try (Fixture f = new Fixture(false)) {
            f.media.setPeerOwnsAudio(() -> true);
            f.media.setPeerOccupiesAudio(() -> true);
            f.media.setWearAllowsReclaim(() -> false);
            f.playback(400L, true);
            f.media.setWearAllowsReclaim(() -> true);
            f.media.resumeReclaimAfterWear();
            check("stable_wear_resume_with_occupancy_still_reclaims", f.takeovers.get() == 1);
        }
    }

    /**
     * The media monitor's occupancy precheck and the session consumer run under two different
     * locks, so a headset report can land between them. Evidence that the audio is now local (or
     * unknown) leaves nothing to take back, so the consumer must not begin a control request: no
     * `requesting` phase, no OWN/route write on the wire, no AudioReturn route broadcast and no
     * queued takeover. The paired `remote` case leaves the report untouched, so it must still
     * request the return — otherwise the negatives would only prove playback never arrived.
     */
    private static void consumerRechecksOccupancy() throws Exception {
        for (String report : new String[]{"local", "unknown", "remote"}) {
            try (Fixture f = new Fixture(false)) {
                StateRegression.set(f.session, "localMac", ADDRESS);
                StateRegression.set(f.session, "earDetection", false);
                f.noteOccupancy(true);
                Object peer = StateRegression.get(f.session, "peerAudio");
                java.io.ByteArrayOutputStream wire = (java.io.ByteArrayOutputStream)
                    ((android.bluetooth.BluetoothSocket) StateRegression.get(f.session, "socket")).getOutputStream();
                wire.reset();
                // The media precheck reads the same live report the consumer will re-read.
                f.media.setPeerOccupiesAudio(() -> {
                    try { return (Boolean) StateRegression.call(peer, "getRemote", new Class<?>[]{}); }
                    catch (Exception error) { throw new AssertionError(error); }
                });
                AtomicInteger consumed = new AtomicInteger();
                f.media.setOnMusicTakeOver(epoch -> {
                    consumed.incrementAndGet();
                    try {
                        // A headset report can arrive after media validation but before the
                        // session obtains pendingControls. Reproduce exactly that interleaving.
                        if (report.equals("local")) f.noteOccupancy(false);
                        else if (report.equals("unknown")) StateRegression.call(peer, "source",
                            new Class<?>[]{String.class, String.class, String.class}, null, "none", ADDRESS);
                        boolean remote = (Boolean) StateRegression.call(peer, "getRemote", new Class<?>[]{});
                        if (remote != report.equals("remote"))
                            throw new AssertionError("occupancy reports did not land before the consumer");
                        f.sessionReclaim(epoch);
                    } catch (Exception error) { throw new AssertionError(error); }
                    return Unit.INSTANCE;
                });
                f.context.broadcasts.clear();
                f.playback(400L, true);
                String phase = (String) StateRegression.call(peer, "getPhase", new Class<?>[]{});
                boolean queued = StateRegression.get(f.session, "pendingAudioTakeover") != null;
                long routes = f.context.broadcasts.stream()
                    .filter(i -> "me.hyperpods.bridge.action.AUDIO_RETURN_ROUTE".equals(i.getAction()))
                    .filter(i -> "com.android.bluetooth".equals(i.getPackage()))
                    .filter(i -> "connect".equals(i.getStringExtra("command")))
                    .count();
                System.out.println("OCCUPANCY_CONSUMER report=" + report + " bytes=" + wire.size()
                    + " routes=" + routes + " phase=" + phase + " queued=" + queued);
                check("occupancy_consumer_reached_for_" + report, consumed.get() == 1);
                if (report.equals("remote")) {
                    check("remote_occupancy_still_requests_return",
                        "requesting".equals(phase) && (routes > 0 || wire.size() > 0));
                } else {
                    check("consumer_rejects_" + report + "_between_media_validation_and_session",
                        !"requesting".equals(phase) && !queued && routes == 0 && wire.size() == 0);
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        automaticPolicyMigration();
        officialSwitchingBoundaries();
        wearDeferredPlayback();
        legacyOwnershipIsNotOccupancy();
        consumerRechecksOccupancy();
        playbackEdges();
        cancellationBoundaries();
        queuedPlaybackCancellation();
        coalescedPauseObservation();
        repeatedSessionYield();
        disabledPeerState();
        publisherAdmission();
        localProfileAdmission();
        System.out.println("MULTIPOINT_RECLAIM_SUMMARY checks=" + checks + " failed=" + failures.size());
        if (!failures.isEmpty()) throw new AssertionError("Multipoint regressions: " + failures);
    }

    private static void automaticPolicyMigration() throws Exception {
        for (String saved : new String[]{"fresh", "old_enabled", "old_disabled", "old_device", "explicit_manual"}) {
            try (Fixture f = new Fixture(false)) {
                f.preferences.values.clear();
                if (saved.equals("old_enabled")) f.preferences.values.put("multi_device", true);
                if (saved.equals("old_disabled")) f.preferences.values.put("multi_device", false);
                if (saved.equals("old_device")) f.preferences.values.put("device_mac", ADDRESS);
                if (saved.equals("explicit_manual")) {
                    f.preferences.values.put("multi_device", true);
                    f.preferences.values.put("automatic_audio_return", false);
                }
                StateRegression.call(f.session, "restoreMultipointPreferences", new Class<?>[]{});
                boolean expected = saved.equals("old_enabled") || saved.equals("old_device");
                check(saved + "_preserves_automatic_policy", Boolean.valueOf(expected).equals(
                    StateRegression.get(f.session, "automaticAudioReturn")) &&
                    Boolean.valueOf(expected).equals(f.preferences.values.get("automatic_audio_return")));
            }
        }
    }

    private static void officialSwitchingBoundaries() throws Exception {
        int[][] cases = {
            {AudioAttributes.USAGE_NOTIFICATION, AudioAttributes.CONTENT_TYPE_MUSIC, 0},
            {AudioAttributes.USAGE_ALARM, AudioAttributes.CONTENT_TYPE_MUSIC, 0},
            {AudioAttributes.USAGE_ASSISTANCE_SONIFICATION, AudioAttributes.CONTENT_TYPE_SONIFICATION, 0},
            {AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, AudioAttributes.CONTENT_TYPE_SPEECH, 0},
            {AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.CONTENT_TYPE_SPEECH, 0},
            {AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MUSIC, 1},
            {AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MOVIE, 1},
            {AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_SPEECH, 1},
            {AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_UNKNOWN, 1},
            {AudioAttributes.USAGE_GAME, AudioAttributes.CONTENT_TYPE_UNKNOWN, 1}
        };
        for (int[] c : cases) {
            try (Fixture f = new Fixture(false)) {
                f.context.audio.configs.add(new AuditPlaybackConfiguration(c[0], c[1]));
                f.handler.advance(f.base + 400L);
                f.context.audio.active = true;
                ((AudioManager.AudioPlaybackCallback) StateRegression.get(f.media, "cb"))
                    .onPlaybackConfigChanged(f.context.audio.configs);
                check("usage_" + c[0] + "_content_" + c[1] + "_reclaim_" + c[2], f.takeovers.get() == c[2]);
            }
        }
        for (int mode : new int[]{AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION}) {
            try (Fixture f = new Fixture(false)) {
                f.context.audio.mode = mode;
                f.playback(400L, true);
                check("local_call_" + mode + "_blocks_media_reclaim", f.takeovers.get() == 0);
                f.context.audio.mode = AudioManager.MODE_NORMAL;
                f.playback(1000L, true);
                check("call_end_" + mode + "_does_not_revive_old_play", f.takeovers.get() == 0);
                f.playback(1500L, false);
                f.playback(1900L, true);
                check("fresh_play_after_call_" + mode + "_works", f.takeovers.get() == 1);
            }
            try (Fixture f = new Fixture(true)) {
                f.pendingPlay();
                f.context.audio.mode = mode;
                f.handler.advance(f.base + 3001L);
                check("call_" + mode + "_revokes_delayed_reclaim", f.takeovers.get() == 0);
            }
        }
        for (boolean local : new boolean[]{false, true}) {
            try (Fixture f = new Fixture(false)) {
                StateRegression.set(f.session, "connected", false);
                StateRegression.set(f.session, "leftStablyWorn", true);
                AACPManager manager = (AACPManager) StateRegression.get(f.session, "aacp");
                StateRegression.set(manager, "audioSource", new AudioSource(
                    local ? ADDRESS : "11:22:33:44:55:66", AudioSourceType.CALL));
                f.media.setOnMusicTakeOver(epoch -> { f.sessionReclaim(epoch); return Unit.INSTANCE; });
                f.playback(400L, true);
                check((local ? "local" : "peer") + "_aacp_call_blocks_session_consumer",
                    StateRegression.get(f.session, "pendingAudioTakeover") == null);
                check("automatic_entry_rechecks_" + local + "_call", f.session.takeOverAudio(false) != 0
                    && StateRegression.get(f.session, "pendingAudioTakeover") == null);
                // Manual media selection now shares call protection with the scoped island action.
                check("manual_media_selection_blocked_during_" + local + "_call",
                    f.session.takeOverAudio(true) != 0
                    && StateRegression.get(f.session, "pendingAudioTakeover") == null);
                StateRegression.set(manager, "audioSource", new AudioSource(
                    local ? ADDRESS : "11:22:33:44:55:66", AudioSourceType.NONE));
                check("manual_selection_available_after_" + local + "_call",
                    f.session.takeOverAudio(true) == 0
                    && StateRegression.get(f.session, "pendingAudioTakeover") != null);
            }
        }
        for (boolean localMode : new boolean[]{false, true}) {
            try (Fixture f = new Fixture(true)) {
                StateRegression.set(f.session, "localMac", ADDRESS);
                if (localMode) f.context.audio.mode = AudioManager.MODE_IN_COMMUNICATION;
                else StateRegression.set(StateRegression.get(f.session, "aacp"), "audioSource",
                    new AudioSource(ADDRESS, AudioSourceType.CALL));
                f.sessionYield();
                check("local_conversation_" + localMode + "_does_not_yield_or_pause",
                    !f.media.getRecentlyLostOwnership() && f.context.audio.dispatches.get() == 0
                    && !Boolean.TRUE.equals(StateRegression.get(f.session, "peerHoldsAudio")));
            }
        }
        try (Fixture f = new Fixture(false)) {
            StateRegression.set(f.session, "localMac", ADDRESS);
            AACPManager manager = (AACPManager) StateRegression.get(f.session, "aacp");
            
            AACPManager.PacketCallback callback = (AACPManager.PacketCallback) SessionFixtureFields.packetCallback(f.session);
            f.media.setWearAllowsReclaim(() -> false);
            f.playback(400L, true);
            StateRegression.set(manager, "audioSource", new AudioSource("11:22:33:44:55:66", AudioSourceType.CALL));
            callback.onAudioSourceReceived(new byte[0]);
            StateRegression.set(manager, "audioSource", new AudioSource("11:22:33:44:55:66", AudioSourceType.NONE));
            callback.onAudioSourceReceived(new byte[0]);
            f.media.setWearAllowsReclaim(() -> true);
            f.media.resumeReclaimAfterWear();
            check("peer_call_packet_revokes_unworn_play_even_after_call_ends", f.takeovers.get() == 0);
            f.context.audio.mode = AudioManager.MODE_IN_COMMUNICATION;
            int writes = f.context.audio.dispatches.get();
            callback.onOwnershipToFalseRequest("11:22:33:44:55:66", false);
            check("peer_hijack_cannot_pause_local_conversation", f.context.audio.dispatches.get() == writes
                && !f.media.getRecentlyLostOwnership());
        }
        try (Fixture f = new Fixture(false)) {
            StateRegression.set(f.session, "localMac", ADDRESS);
            AACPManager manager = (AACPManager) StateRegression.get(f.session, "aacp");
            for (String peer : new String[]{"11:22:33:44:55:66", "22:33:44:55:66:77"}) {
                StateRegression.set(manager, "audioSource", new AudioSource(peer, AudioSourceType.MEDIA));
                f.sessionYield();
                f.playback(SystemClock.now - f.base + 100L, true);
            }
            f.handler.advance(SystemClock.now + 4000L);
            check("third_host_handoff_does_not_create_parallel_reclaims", f.takeovers.get() == 0);
        }
    }
}
