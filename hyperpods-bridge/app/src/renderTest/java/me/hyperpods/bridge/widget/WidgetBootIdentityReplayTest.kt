package me.hyperpods.bridge.widget

import android.app.Application
import android.content.Context
import android.provider.Settings
import me.hyperpods.bridge.NoiseMode
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * 真实的保留文件在**控制服务重启前**就能被读到 —— 消费方是融合卡（NativeHubLauncher）、
 * 连接诊断与桌面组件，它们都不依赖控制服务存活。
 *
 * 2026-11-13 B1b/D-16：快捷设置磁贴退役，本文件不再经已删除的磁贴渲染入口绕一层去读，
 * 直接断言 [BatterySnapshotStore.read] 的结果。要守住的东西没变：
 * 上一个开机周期的读数、读坏的文件、缺 boot 身份的旧格式、时钟回拨，都不能变成「现在是连接中」。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE, application = Application::class)
class WidgetBootIdentityReplayTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun prepare() {
        WidgetPresentation.clock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), ZoneOffset.UTC)
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        BatterySnapshotStore.invalidate(context)
    }

    @After fun reset() { WidgetPresentation.clock = Clock.systemUTC() }

    private fun write() = BatterySnapshotStore.write(context, true, 71, 72, 73, "AirPods", "",
        NoiseMode.NOISE_CANCELLATION, systemLinkUp = true, modelNumber = "A3049",
        deviceAddress = "00:11:22:33:44:55")

    private fun snapshot() = BatterySnapshotStore.read(context)

    /** 与消费侧同一判据：新鲜 + 已连接 + 知道当前模式，才谈得上「这一份读数可用于控制」。 */
    private fun usable(): Boolean = snapshot().let {
        it.connected && it.mode in NoiseMode.OFF..NoiseMode.ADAPTIVE &&
            WidgetPresentation.snapshotIsFresh(it)
    }

    @Test fun freshNonListeningModelSnapshotKeepsTheStoredModelAndNeverClaimsAMode() {
        for (model in listOf("A1523", "A2032", "A2565", "A3053")) {
            BatterySnapshotStore.write(context, true, 71, 72, 73, "AirPods", "", -1,
                systemLinkUp = true, modelNumber = model, deviceAddress = "00:11:22:33:44:55")
            val actual = snapshot()
            assertEquals("$model 的型号必须原样保留", model, actual.modelNumber)
            assertEquals("没有聆听模式的型号不许被填一个模式", -1, actual.mode)
            assertTrue("读数本身是新的", WidgetPresentation.snapshotIsFresh(actual))
            assertFalse("$model 不许替用户猜下一个模式", usable())
        }
    }

    @Test fun rebootDoesNotReviveAnOldConnectedReadingBeforeControlServiceStarts() {
        write()
        assertTrue(usable())
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 8)
        assertFalse("上一个开机周期的读数不许被当成本次连接", usable())
        write()
        assertTrue("重启后的新上报要能恢复这份读数", usable())
    }

    @Test fun unreadableFileCannotReuseLastGoodFromThePreviousBoot() {
        write()
        assertTrue(usable())
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 8)
        File(context.filesDir, "hyperpods_widget_battery.json").writeText("{")
        assertFalse(usable())
    }

    @Test fun unreadableFileCanStillUseLastGoodWithinTheSameBoot() {
        write()
        assertTrue(usable())
        File(context.filesDir, "hyperpods_widget_battery.json").writeText("{")
        assertTrue("同一开机周期内读坏文件，退回本进程上一次成功读数", usable())
    }

    @Test fun legacyFileWithoutBootIdentityWaitsForANewServiceReport() {
        write()
        assertTrue(usable())
        val file = File(context.filesDir, "hyperpods_widget_battery.json")
        val legacy = org.json.JSONObject(file.readText()).apply { remove("boot_count") }
        file.writeText(legacy.toString())
        assertFalse("没有 boot 身份的旧文件不许当成本次连接", usable())
        write()
        assertTrue(usable())
    }

    @Test fun clockRollbackCannotReviveAReadingAfterDeepSleep() {
        write()
        assertTrue(usable())
        org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(
            Duration.ofMillis(WidgetPresentation.STALE_AFTER_MS + 1))
        // 显示用的日期可以回拨，但同一开机内真实经过的时间已经超窗。
        assertFalse(usable())
    }

    @Test fun forwardClockCorrectionDoesNotExpireAFreshCurrentBootReading() {
        write()
        WidgetPresentation.clock = Clock.offset(WidgetPresentation.clock, Duration.ofDays(3))
        assertTrue("显示用的日期前跳三天，同一次开机里的新读数仍算新鲜", usable())
    }

    @Test fun missingBootIdentityCannotMakeAPersistedConnectionCurrent() {
        Settings.Global.putString(context.contentResolver, Settings.Global.BOOT_COUNT, null)
        write()
        assertFalse(usable())
    }

    @Test fun sameBootRepeatedReadsRetainAnAgeLimitedSnapshot() {
        write()
        assertTrue(usable())
        assertTrue("同一开机内重复读仍可用", usable())
    }
}
