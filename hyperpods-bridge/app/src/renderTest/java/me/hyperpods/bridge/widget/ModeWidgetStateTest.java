package me.hyperpods.bridge.widget;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.RemoteViews;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import me.hyperpods.bridge.NoiseMode;
import me.hyperpods.bridge.R;
import me.hyperpods.bridge.service.InternalControlService;
import me.hyperpods.bridge.ui.MainActivity;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowApplication;
import static org.junit.Assert.*;

/** Exercises the production snapshot -> RemoteViews -> rendered label and click path. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, manifest=Config.NONE, qualifiers="zh-rCN-w400dp-h800dp-mdpi", application=Application.class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ModeWidgetStateTest {
    private final Context context = RuntimeEnvironment.getApplication();
    @org.junit.Before public void currentBoot() {
        android.provider.Settings.Global.putInt(context.getContentResolver(), android.provider.Settings.Global.BOOT_COUNT, 1);
    }

    private View render(boolean connected, boolean systemLinkUp, int mode, boolean stale) throws Exception {
        return render(connected, systemLinkUp, mode, stale, "A3049");
    }

    private View render(boolean connected, boolean systemLinkUp, int mode, boolean stale, String number) throws Exception {
        long at = System.currentTimeMillis() - (stale ? WidgetPresentation.STALE_AFTER_MS + 60_000L : 0L);
        return render(connected, systemLinkUp, mode, number, "00:11:22:33:44:55", true, at);
    }

    private View render(boolean connected, boolean systemLinkUp, int mode, String number,
                        String address, boolean adaptive, long updatedMs) throws Exception {
        BatterySnapshotStore.INSTANCE.write(context, connected, 71, 72, 73, "AirPods", "", mode,
                systemLinkUp, adaptive, updatedMs, number, address);
        return renderStored();
    }

    private View renderStored() throws Exception {
        // Kotlin internal is public JVM API with a variant suffix; do not pin app_debug in the fixture.
        Method buildViews = null;
        for (Method method : AirPodsModeWidgetProvider.Companion.getClass().getDeclaredMethods()) {
            if (method.getName().startsWith("buildViews$") && method.getParameterCount() == 1
                    && method.getParameterTypes()[0] == Context.class) {
                buildViews = method;
                break;
            }
        }
        assertNotNull("production buildViews method must exist", buildViews);
        RemoteViews views = (RemoteViews) buildViews.invoke(AirPodsModeWidgetProvider.Companion, context);
        return views.apply(context, new FrameLayout(context));
    }

    private void assertLabel(View root, int labelRes) {
        TextView label = root.findViewById(R.id.widget_mode_label);
        assertEquals(context.getString(labelRes), label.getText().toString());
    }

    private void captureIfRequested(View root, String name) throws Exception {
        String directory = System.getenv("HP_RENDER_EVIDENCE_DIR");
        if (directory == null || directory.isEmpty()) return;
        root.measure(View.MeasureSpec.makeMeasureSpec(96, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(96, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, 96, 96);
        Bitmap bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
        try {
            root.draw(new Canvas(bitmap));
            File output = new File(directory, name + ".png");
            assertFalse("render evidence must not overwrite an earlier run", output.exists());
            try (FileOutputStream stream = new FileOutputStream(output)) {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream));
            }
        } finally { bitmap.recycle(); }
    }

    private void clearStartedTargets(ShadowApplication shadow) {
        while (shadow.getNextStartedActivity() != null) { }
        shadow.clearStartedServices();
    }

    private void assertClickOpensAppOnly(View root) {
        ShadowApplication shadow = Shadows.shadowOf((Application) context);
        clearStartedTargets(shadow);
        assertTrue(root.findViewById(android.R.id.background).performClick());
        Intent opened = shadow.getNextStartedActivity();
        assertNotNull("unknown/unusable mode must open the App", opened);
        assertNotNull(opened.getComponent());
        assertEquals(MainActivity.class.getName(), opened.getComponent().getClassName());
        assertFalse("opening the App must not carry a guessed noise command", opened.hasExtra("noise"));
        assertNull("unknown/unusable mode must not start the command service", shadow.getNextStartedService());
        assertNull("one click must open only one Activity", shadow.getNextStartedActivity());
    }

    @Test public void freshConnectedModeRendersAndCyclesThroughTheCommandService() throws Exception {
        View root = render(true, true, NoiseMode.NOISE_CANCELLATION, false);
        assertLabel(root, R.string.mode_anc);
        captureIfRequested(root, "mode-widget-anc");
        ShadowApplication shadow = Shadows.shadowOf((Application) context);
        clearStartedTargets(shadow);
        assertTrue(root.findViewById(android.R.id.background).performClick());
        Intent command = shadow.getNextStartedService();
        assertNotNull(command);
        assertNotNull(command.getComponent());
        assertEquals(InternalControlService.class.getName(), command.getComponent().getClassName());
        assertEquals(NoiseMode.TRANSPARENCY, command.getIntExtra("noise", -1));
        assertNull(shadow.getNextStartedActivity());
    }

    @Test public void freshConnectedUnknownModeSaysReadingAndOpensApp() throws Exception {
        View root = render(true, true, -1, false);
        assertLabel(root, R.string.widget_mode_reading);
        assertClickOpensAppOnly(root);
    }

    @Test public void freshDisconnectedSaysDisconnectedAndOpensApp() throws Exception {
        View root = render(false, false, -1, false);
        assertLabel(root, R.string.widget_mode_disconnected);
        captureIfRequested(root, "mode-widget-disconnected");
        assertClickOpensAppOnly(root);
    }

    @Test public void freshSystemLinkWithoutControlSaysStandbyAndOpensApp() throws Exception {
        View root = render(false, true, -1, false);
        assertLabel(root, R.string.widget_mode_standby);
        captureIfRequested(root, "mode-widget-standby");
        assertClickOpensAppOnly(root);
    }

    @Test public void staleSystemLinkCannotSayStandbyOrCycleAnOldMode() throws Exception {
        View root = render(false, true, NoiseMode.NOISE_CANCELLATION, true);
        assertLabel(root, R.string.widget_mode_disconnected);
        assertClickOpensAppOnly(root);
    }

    @Test public void freshStandbyDoesNotUseAnOldNonnegativeMode() throws Exception {
        View root = render(false, true, NoiseMode.NOISE_CANCELLATION, false);
        assertLabel(root, R.string.widget_mode_standby);
        assertClickOpensAppOnly(root);
    }

    @Test public void freshDisconnectedDoesNotUseAnOldNonnegativeMode() throws Exception {
        View root = render(false, false, NoiseMode.NOISE_CANCELLATION, false);
        assertLabel(root, R.string.widget_mode_disconnected);
        assertClickOpensAppOnly(root);
    }

    @Test public void excludedUnknownAndChargingCaseNumbersCannotShowOrCycleNoiseModes() throws Exception {
        for (String number : new String[]{"A2096", "A3184", "A3454", "A1914", "A2872", "A2968", "A3058", "", "unknown"}) {
            View root = render(true, true, NoiseMode.NOISE_CANCELLATION, false, number);
            assertLabel(root, R.string.widget_mode_disconnected);
            assertClickOpensAppOnly(root);
        }
    }

    @Test public void absentMalformedAndZeroAddressesCannotShowReadingStandbyOrModes() throws Exception {
        for (String address : new String[]{"", " ", "00:00:00:00:00:00", "AA:BB", "AA-BB-CC-DD-EE-FF", "GG:11:22:33:44:55"}) {
            for (boolean connected : new boolean[]{false, true}) {
                for (int mode : new int[]{-1, NoiseMode.NOISE_CANCELLATION}) {
                    View root = render(connected, true, mode, "A3049", address, true, System.currentTimeMillis());
                    assertLabel(root, R.string.widget_mode_disconnected);
                    assertClickOpensAppOnly(root);
                }
            }
        }
        assertLabel(render(true, true, NoiseMode.NOISE_CANCELLATION, "A3049", " aa:bb:cc:dd:ee:ff ",
                true, System.currentTimeMillis()), R.string.mode_anc);
    }

    @Test public void legacyJsonWithoutAddressOrModelOpensAppWithoutGuessing() throws Exception {
        for (String key : new String[]{"device_address", "model_number"}) {
            render(true, true, NoiseMode.NOISE_CANCELLATION, false);
            File file = new File(context.getFilesDir(), "hyperpods_widget_battery.json");
            JSONObject snapshot = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            snapshot.remove(key);
            Files.write(file.toPath(), snapshot.toString().getBytes(StandardCharsets.UTF_8));
            View root = renderStored();
            assertLabel(root, R.string.widget_mode_disconnected);
            assertClickOpensAppOnly(root);
        }
    }

    @Test public void ordinaryAirPodsCannotUseAPersistedNoiseMode() throws Exception {
        for (String number : new String[]{"A1523", "A2032", "A2565", "A3053"}) {
            for (int mode : new int[]{-1, NoiseMode.NOISE_CANCELLATION}) {
                View root = render(true, true, mode, false, number);
                assertLabel(root, R.string.widget_mode_unavailable);
                if (number.equals("A1523") && mode == NoiseMode.NOISE_CANCELLATION) {
                    captureIfRequested(root, "mode-widget-unavailable");
                }
                assertClickOpensAppOnly(root);
            }
        }
    }

    @Test public void unsupportedModeReadingsDoNotBecomeAControlChoice() throws Exception {
        for (int mode : new int[]{-1, 4, 99, NoiseMode.ADAPTIVE}) {
            View root = render(true, true, mode, false, "A2084");
            assertLabel(root, R.string.widget_mode_reading);
            assertClickOpensAppOnly(root);
        }
    }

    @Test public void modelCapabilityBoundsThePersistedAdaptiveFlag() throws Exception {
        for (String number : new String[]{"A2084", "A3049", "A3063"}) {
            for (boolean adaptive : new boolean[]{false, true}) {
                View root = render(true, true, NoiseMode.TRANSPARENCY, number, "00:11:22:33:44:55",
                        adaptive, System.currentTimeMillis());
                assertLabel(root, R.string.mode_transparency);
                ShadowApplication app = Shadows.shadowOf((Application) context);
                clearStartedTargets(app);
                assertTrue(root.findViewById(android.R.id.background).performClick());
                Intent command = app.getNextStartedService();
                assertNotNull(command);
                assertEquals(adaptive && !number.equals("A2084") ? NoiseMode.ADAPTIVE : NoiseMode.NOISE_CANCELLATION,
                        command.getIntExtra("noise", -1));
                assertTrue(command.hasExtra(InternalControlService.EXTRA_WIDGET_SNAPSHOT_MS));
                assertNull(app.getNextStartedActivity());
            }
        }
    }

    @Test public void futureAndUnwrittenSnapshotsCannotPresentAnActiveMode() throws Exception {
        for (long updated : new long[]{0L, System.currentTimeMillis() + WidgetPresentation.STALE_AFTER_MS}) {
            View root = render(true, true, NoiseMode.NOISE_CANCELLATION, "A3049", "00:11:22:33:44:55", true, updated);
            assertLabel(root, R.string.widget_mode_disconnected);
            assertClickOpensAppOnly(root);
        }
    }
}
