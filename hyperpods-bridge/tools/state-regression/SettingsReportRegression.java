import android.bluetooth.SettingsMemorySocket;
import android.content.SharedPreferences;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import me.hyperpods.bridge.protocol.MediaActions;
import me.hyperpods.bridge.protocol.ProtocolSession;
import me.hyperpods.bridge.protocol.bluetooth.AACPManager;
import me.hyperpods.bridge.protocol.bluetooth.BluetoothConnectionManager;
import sun.misc.Unsafe;

/** Production methods, in-memory preferences/socket only. No radio or Android process. */
public final class SettingsReportRegression {
    static final Unsafe U;
    static {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            U = (Unsafe) f.get(null);
        } catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }

    static void set(Object target, String name, Object value) throws Exception {
        SessionFixtureFields.set(target, name, value);
    }
    static Object get(Object target, String name) throws Exception {
        return SessionFixtureFields.get(target, name);
    }
    static Object call(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        return SessionFixtureFields.call(target, name, types, args);
    }
    static void require(boolean test, String message) {
        if (!test) throw new AssertionError(message);
    }

    static final class Preferences {
        final Map<String, Object> values = new LinkedHashMap<>();
        int commits;
        final SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
            SettingsReportRegression.class.getClassLoader(), new Class<?>[]{SharedPreferences.Editor.class},
            (proxy, method, args) -> {
                String name = method.getName();
                if (name.startsWith("put")) { values.put((String) args[0], args[1]); return proxy; }
                if (name.equals("remove")) { values.remove(args[0]); return proxy; }
                if (name.equals("clear")) { values.clear(); return proxy; }
                if (name.equals("apply") || name.equals("commit")) {
                    commits++;
                    return name.equals("commit") ? true : null;
                }
                return null;
            });
        final SharedPreferences api = (SharedPreferences) Proxy.newProxyInstance(
            SettingsReportRegression.class.getClassLoader(), new Class<?>[]{SharedPreferences.class},
            (proxy, method, args) -> {
                String name = method.getName();
                if (name.equals("edit")) return editor;
                if (name.equals("contains")) return values.containsKey(args[0]);
                if (name.equals("getAll")) return values;
                if (name.startsWith("get")) return values.getOrDefault(args[0], args[1]);
                return null;
            });
    }

    static ProtocolSession fixture(Preferences prefs) throws Exception {
        ProtocolSession session = (ProtocolSession) U.allocateInstance(ProtocolSession.class);
        set(session, "prefs$delegate", kotlin.LazyKt.lazyOf(prefs.api));
        set(session, "appContext", SessionFixtureFields.context(prefs.api));
        set(session, "aacp", new AACPManager());
        set(session, "running", new AtomicBoolean(true));
        set(session, "pendingControls", new LinkedHashMap<>());
        set(session, "connected", true);
        set(session, "controlReady", true);
        set(session, "identityHandshakeComplete", true);
        set(session, "controlSessionId", 10L);
        set(session, "socket", new SettingsMemorySocket());
        set(session, "airPodsDevice", new android.bluetooth.BluetoothDevice("AA:BB:CC:DD:EE:FF"));
        set(session, "selectedAddress", "AA:BB:CC:DD:EE:FF");
        set(session, "modelNumber", "A3049");
        set(session, "longPressNoiseModes", 7);
        MediaActions media = StateRegression.idleMediaActions();
        set(media, "started", true); // start() is a no-op; no playback callback registration.
        set(session, "mediaActions", media);
        return session;
    }

    static final List<String> failures = new ArrayList<>();
    static int cases;
    interface Scenario { void run() throws Exception; }
    static void scenario(String label, Scenario action) {
        cases++;
        try {
            action.run();
            System.out.println("SETTINGS_REPORT " + label + " passed");
        } catch (Throwable error) {
            Throwable cause = error;
            while (cause.getCause() != null) cause = cause.getCause();
            failures.add(label);
            System.out.println("SETTINGS_REPORT " + label + " FAILED " + cause);
        }
    }

    static void eq(String label, byte[] frame, String expected) throws Exception {
        Preferences prefs = new Preferences();
        prefs.values.put("custom_eq_enabled", true);
        prefs.values.put("custom_eq_low", 10);
        prefs.values.put("custom_eq_mid", 20);
        prefs.values.put("custom_eq_high", 30);
        ProtocolSession session = fixture(prefs);
        set(session, "customEqEnabled", true);
        set(session, "customEqLow", 10);
        set(session, "customEqMid", 20);
        set(session, "customEqHigh", 30);
        AACPManager manager = (AACPManager) get(session, "aacp");
        var prior = new me.hyperpods.bridge.protocol.data.CustomEq(2, 10, 20, 30);
        set(manager, "customEq", prior);
        
        Object actualCallback = SessionFixtureFields.packetCallback(session);
        AtomicInteger callbacks = new AtomicInteger();
        AtomicInteger secondaryCallbacks = new AtomicInteger();
        manager.setCustomEqCallback(value -> { secondaryCallbacks.incrementAndGet(); return kotlin.Unit.INSTANCE; });
        manager.setPacketCallback((AACPManager.PacketCallback) Proxy.newProxyInstance(
            SettingsReportRegression.class.getClassLoader(), new Class<?>[]{AACPManager.PacketCallback.class},
            (proxy, method, args) -> {
                if (method.getName().equals("onCustomEqReceived")) callbacks.incrementAndGet();
                return method.invoke(actualCallback, args);
            }));
        Constructor<?> decoderConstructor = Class.forName("me.hyperpods.bridge.protocol.AacpFrameDecoder")
            .getDeclaredConstructor();
        decoderConstructor.setAccessible(true);
        Object decoder = decoderConstructor.newInstance();
        @SuppressWarnings("unchecked")
        List<byte[]> decoded = (List<byte[]>) call(decoder, "feed", new Class<?>[]{byte[].class}, frame);
        require(decoded.size() == 1, label + " must be structurally complete before receivePacket");
        manager.receivePacket(decoded.get(0));
        String current = session.getCustomEqEnabled() + "/" + session.getCustomEqLow() + "/" +
            session.getCustomEqMid() + "/" + session.getCustomEqHigh();
        boolean malformed = expected == null;
        int expectedCallbacks = malformed ? 0 : 1;
        String wanted = malformed ? "true/10/20/30" : expected;
        var observed = manager.getCustomEq();
        String managerValue = observed.isEnabled() + "/" + observed.getLow() + "/" +
            observed.getMid() + "/" + observed.getHigh();
        String saved = prefs.values.get("custom_eq_enabled") + "/" + prefs.values.get("custom_eq_low") +
            "/" + prefs.values.get("custom_eq_mid") + "/" + prefs.values.get("custom_eq_high");
        System.out.println("EQ " + label + " decoded=" + decoded.size() + " callbacks=" + callbacks.get() +
            " secondary=" + secondaryCallbacks.get() + " current=" + current + " saved=" + saved +
            " manager=" + managerValue + " commits=" + prefs.commits);
        require(callbacks.get() == expectedCallbacks && secondaryCallbacks.get() == expectedCallbacks &&
            prefs.commits == expectedCallbacks && current.equals(wanted) && saved.equals(wanted) &&
            managerValue.equals(wanted), "expected callbacks=" + expectedCallbacks +
            ", commits=" + expectedCallbacks + ", all values=" + wanted);
    }

    static void parserContract() {
        AACPManager manager = new AACPManager();
        // The public parser stays non-null for compatibility. This helper result must never
        // be used by receivePacket for publishing a physical headset observation.
        var value = manager.parseCustomEqPacket(new byte[]{4,0,4,0,0x63,0,1,0,1});
        require(value != null && !value.isEnabled() && value.getLow() == 50 &&
            value.getMid() == 50 && value.getHigh() == 50, "public parser fallback contract changed");
    }

    static void hold(String mode, int expectedWrites) throws Exception {
        Preferences prefs = new Preferences();
        ProtocolSession session = fixture(prefs);
        set(session, "multiDeviceEnabled", false);
        set(session, "multiDeviceDesired", false);
        SettingsMemorySocket socket = new SettingsMemorySocket();
        set(session, "socket", socket);
        BluetoothConnectionManager.INSTANCE.setAacpSocket(socket);
        try {
            call(session, "reapplyHoldAndStemConfig", new Class<?>[]{});
            int baseline = socket.size();
            require(baseline == 1 && socket.commandsAfter(0).equals("09:39"),
                "reconnection restores only the local stem subscription, never shared hold actions");
            if (mode.equals("switch_to_multipoint")) {
                SessionFixtureFields.pledge((android.content.Context) get(session, "appContext"));
                require(session.setMultiDeviceEnabled(true) == 0, "mode switch must succeed");
            } else if (mode.equals("same_socket_new_session")) {
                synchronized (get(session, "pendingControls")) { set(session, "controlSessionId", 11L); }
            }
            Thread.sleep(1100L);
            int extra = socket.size() - baseline;
            System.out.println("HOLD " + mode + " multi=" + session.getMultiDeviceEnabled() +
                " session=" + get(session, "controlSessionId") + " initialWrites=" + baseline +
                " delayedWrites=" + extra + " delayedIds=" + socket.commandsAfter(baseline));
            require(extra == expectedWrites, "expected " + expectedWrites + " delayed writes, got " + extra);
            require(!socket.commandsAfter(0).contains("09:16"), "no delayed shared hold rewrite");
        } finally {
            ((AtomicBoolean) get(session, "running")).set(false);
            BluetoothConnectionManager.INSTANCE.setAacpSocket(null);
        }
    }

    static void explicitMultipointHold() throws Exception {
        Preferences prefs = new Preferences();
        ProtocolSession session = fixture(prefs);
        set(session, "multiDeviceEnabled", true);
        SettingsMemorySocket socket = new SettingsMemorySocket();
        set(session, "socket", socket);
        BluetoothConnectionManager.INSTANCE.setAacpSocket(socket);
        try {
            SessionFixtureFields.packetCallback(session).onControlCommandReceived(
                new byte[]{4,0,4,0,9,0,0x16,5,5,0,0});
            int before = socket.size();
            int left = session.setPressHoldLeft(1);
            int middle = socket.size();
            require(session.setPressHoldRight(1) == me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY &&
                socket.size() == middle, "pending left target cannot supply the untouched right-edit counterpart");
            SessionFixtureFields.packetCallback(session).onControlCommandReceived(
                new byte[]{4,0,4,0,9,0,0x16,5,1,0,0});
            int right = session.setPressHoldRight(1);
            int after = socket.size();
            System.out.println("HOLD explicit_multipoint leftCode=" + left + " rightCode=" + right +
                " leftWrites=" + (middle - before) + " rightWrites=" + (after - middle) +
                " saved=" + prefs.values);
            require(left == 0 && right == 0 && middle - before == 2 && after - middle == 2 &&
                session.getPressHoldLeft() == 1 && session.getPressHoldRight() == 1 &&
                prefs.values.get("press_hold_left").equals(1) && prefs.values.get("press_hold_right").equals(1),
                "explicit multipoint edits must still send both commands and persist");
        } finally {
            ((AtomicBoolean) get(session, "running")).set(false);
            BluetoothConnectionManager.INSTANCE.setAacpSocket(null);
        }
    }

    /** Device comparison: 05 switches listening modes; 01 selects the assistant path.
     * Exercise the real setters and decoder, not just an encoder round-trip. */
    static void holdWireMapping(int left, int right) throws Exception {
        Preferences prefs = new Preferences();
        ProtocolSession session = fixture(prefs);
        set(session, "multiDeviceEnabled", true);
        SettingsMemorySocket socket = new SettingsMemorySocket();
        set(session, "socket", socket);
        BluetoothConnectionManager.INSTANCE.setAacpSocket(socket);
        try {
            require(session.setPressHoldLeft(left) == me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY && socket.size() == 0,
                "unknown counterpart must not be manufactured from defaults");
            SessionFixtureFields.packetCallback(session).onControlCommandReceived(
                new byte[]{4,0,4,0,9,0,0x16,5,5,0,0});
            require(session.setPressHoldLeft(left) == 0, "left public setter must accept current readback");
            require(session.setPressHoldRight(right) == me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY,
                "second compound edit waits for the first real report");
            SessionFixtureFields.packetCallback(session).onControlCommandReceived(
                new byte[]{4,0,4,0,9,0,0x16,5,(byte)(left == 1 ? 1 : 5),0,0});
            require(session.setPressHoldRight(right) == 0, "right public setter must accept the fresh counterpart");
            @SuppressWarnings("unchecked")
            List<byte[]> packets = (List<byte[]>) get(socket, "packets");
            byte[] expected = {4,0,4,0,9,0,0x16, (byte)(right == 1 ? 1 : 5),
                (byte)(left == 1 ? 1 : 5),0,0};
            require(Arrays.equals(packets.get(2), expected),
                "right-first CLICK_HOLD_MODE must encode the selected actions, L=" + left + " R=" + right);
            require(Arrays.equals(packets.get(3), new byte[]{4,0,4,0,9,0,0x39,
                    (byte)(left == 1 || right == 1 ? 15 : 7),0,0,0}),
                "long-press host bit follows assistant choice; other stem bits stay unchanged");
            require(socket.commandsAfter(0).equals("09:16,09:39,09:16,09:39"),
                "explicit hold edits must not take audio ownership or change the listening mask");
            require(Integer.valueOf(left).equals(prefs.values.get("press_hold_left")) &&
                Integer.valueOf(right).equals(prefs.values.get("press_hold_right")),
                "stored values keep their public meaning, not wire codes");
            // Passive reconnect never writes the shared CLICK_HOLD_MODE again.
            call(session, "applyHoldAndStemToHeadset", new Class<?>[]{});
            require(socket.commandsAfter(4).equals("09:39"), "passive reapply is only a local event subscription");
        } finally {
            ((AtomicBoolean) get(session, "running")).set(false);
            BluetoothConnectionManager.INSTANCE.setAacpSocket(null);
        }
    }

    static void holdReadback(int left, int right) throws Exception {
        Preferences prefs = new Preferences();
        ProtocolSession session = fixture(prefs);
        set(session, "pressHoldLeft", 1 - left);
        set(session, "pressHoldRight", 1 - right);
        
        AACPManager manager = (AACPManager) get(session, "aacp");
        manager.setPacketCallback((AACPManager.PacketCallback) SessionFixtureFields.packetCallback(session));
        manager.receivePacket(new byte[]{4,0,4,0,9,0,0x16,
            (byte)(right == 1 ? 1 : 5),(byte)(left == 1 ? 1 : 5),0,0});
        require(session.getPressHoldLeft() == left && session.getPressHoldRight() == right &&
            Integer.valueOf(left).equals(prefs.values.get("press_hold_left")) &&
            Integer.valueOf(right).equals(prefs.values.get("press_hold_right")),
            "real report must preserve UI action meaning, L=" + left + " R=" + right);
        int commits = prefs.commits;
        for (byte[] malformed : new byte[][]{{0,5},{5,0},{1,0},{(byte)255,1},{1,(byte)255}}) {
            manager.receivePacket(new byte[]{4,0,4,0,9,0,0x16,malformed[0],malformed[1],0,0});
            require(session.getPressHoldLeft() == left && session.getPressHoldRight() == right &&
                prefs.commits == commits, "unknown report must not silently reset either side");
        }
    }

    static void stemMappingsUnchanged() throws Exception {
        Preferences prefs = new Preferences();
        ProtocolSession session = fixture(prefs);
        set(session, "boundSettingsAddress", get(session, "selectedAddress"));
        set(session, "boundSettingsPrefs", prefs.api);
        set(session, "stemPressActions", new int[]{0,1,2});
        set(session, "pressHoldLeft", 1);
        SettingsMemorySocket socket = new SettingsMemorySocket();
        BluetoothConnectionManager.INSTANCE.setAacpSocket(socket);
        try {
            String[] keys = {"stem_single", "stem_double", "stem_triple"};
            for (int type = 0; type < 3; type++) {
                for (int action = 0; action <= 4; action++) {
                    require(session.setStemPressAction(type, action) == 0 &&
                        session.stemPressAction(type) == action &&
                        Integer.valueOf(action).equals(prefs.values.get(keys[type])),
                        "single/double/triple actions must retain their existing meaning");
                    require(socket.commandsAfter(socket.size() - 1).equals("09:39"),
                        "stem edits must not write hold codes or audio ownership");
                }
            }
        } finally { BluetoothConnectionManager.INSTANCE.setAacpSocket(null); }
    }

    static void microphoneKnowledge() throws Exception {
        Preferences prefs = new Preferences();
        ProtocolSession session = fixture(prefs);
        set(session, "reportedBooleanFeatures", java.util.concurrent.ConcurrentHashMap.newKeySet());
        var backend = (me.hyperpods.bridge.backend.ProtocolAirPodsBackend)
            U.allocateInstance(me.hyperpods.bridge.backend.ProtocolAirPodsBackend.class);
        set(backend, "session", session);
        require(!session.getMicModeKnown() && backend.micMode() == -1 && prefs.values.isEmpty(),
            "never recorded must be unread, not automatic");
        
        var callback = (AACPManager.PacketCallback) SessionFixtureFields.packetCallback(session);
        callback.onControlCommandReceived(new byte[]{4,0,4,0,9,0,1,(byte)255,0,0,0});
        require(!session.getMicModeKnown() && backend.micMode() == -1, "invalid report cannot establish a value");
        callback.onControlCommandReceived(new byte[]{4,0,4,0,9,0,1,0,0,0,0});
        require(session.getMicModeKnown() && backend.micMode() == 0 && Integer.valueOf(0).equals(prefs.values.get("mic_mode")),
            "a real Automatic report must establish zero as a known value");

        Preferences localPrefs = new Preferences();
        ProtocolSession local = fixture(localPrefs);
        set(local, "connected", false);
        require(local.setMicMode(2) == me.hyperpods.bridge.AirPodsResult.ERR_NOT_CONNECTED,
            "shared microphone changes require a current connection");
        set(backend, "session", local);
        require(!local.getMicModeKnown() && backend.micMode() == -1 && localPrefs.values.isEmpty(),
            "offline rejection must not become a current or pending shared preference");
    }

    public static void main(String[] args) {
        for (int l = 0; l <= 1; l++) for (int r = 0; r <= 1; r++) {
            final int left = l, right = r;
            scenario("hold_wire_L" + l + "_R" + r, () -> holdWireMapping(left, right));
            scenario("hold_report_L" + l + "_R" + r, () -> holdReadback(left, right));
        }
        scenario("single_double_triple_mapping_unchanged", SettingsReportRegression::stemMappingsUnchanged);
        scenario("mic_unrecorded_readback_and_offline_rejection", SettingsReportRegression::microphoneKnowledge);
        scenario("eq_valid", () -> eq("valid", new byte[]{4,0,4,0,0x63,0,5,0,1,2,20,40,60}, "true/20/40/60"));
        scenario("eq_enabled_boundaries", () -> eq("enabled_boundaries", new byte[]{4,0,4,0,0x63,0,5,0,1,2,0,100,0}, "true/0/100/0"));
        scenario("eq_disabled_boundaries", () -> eq("disabled_boundaries", new byte[]{4,0,4,0,0x63,0,5,0,1,1,100,0,100}, "false/100/0/100"));
        scenario("eq_extended_payload", () -> eq("extended_payload", new byte[]{4,0,4,0,0x63,0,6,0,1,2,20,40,60,99}, "true/20/40/60"));
        scenario("eq_ff_is_not_default_report", () -> eq("ff_band", new byte[]{4,0,4,0,0x63,0,5,0,1,2,(byte)255,40,60}, null));
        scenario("eq_short_is_not_default_report", () -> eq("complete_short", new byte[]{4,0,4,0,0x63,0,1,0,1}, null));
        scenario("eq_unknown_state_is_not_off", () -> eq("unknown_state", new byte[]{4,0,4,0,0x63,0,5,0,1,3,20,40,60}, null));
        scenario("public_parser_nonnull_contract", SettingsReportRegression::parserContract);
        scenario("hold_single_no_delayed_shared_write", () -> hold("remain_single", 0));
        scenario("hold_switch_multipoint_drops_delayed_write", () -> hold("switch_to_multipoint", 0));
        scenario("hold_new_generation_drops_delayed_write", () -> hold("same_socket_new_session", 0));
        scenario("hold_explicit_multipoint_edit", SettingsReportRegression::explicitMultipointHold);
        System.out.println("SETTINGS_REPORT summary cases=" + cases + " passed=" + (cases - failures.size()) +
            " failures=" + failures.size() + " labels=" + failures);
        if (!failures.isEmpty()) throw new AssertionError("Settings report regression: " + failures);
    }
}

