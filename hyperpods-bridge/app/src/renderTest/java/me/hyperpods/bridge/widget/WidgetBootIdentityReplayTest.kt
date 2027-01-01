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
    private val snapshotFile get() = File(context.filesDir, "hyperpods_widget_battery.json")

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
        snapshotFile.writeText("{")
        assertFalse(usable())
    }

    @Test fun unreadableFileCanStillUseLastGoodWithinTheSameBoot() {
        write()
        assertTrue(usable())
        val original = snapshot()
        snapshotFile.writeText("{")
        assertTrue("同一开机周期内读坏文件，退回本进程上一次成功读数", usable())
        assertEquals(original, snapshot())
        org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(
            Duration.ofMillis(WidgetPresentation.STALE_AFTER_MS + 1))
        assertEquals("回退不改写采样时间", original, snapshot())
        assertFalse("回退不能续期", usable())
    }

    @Test fun unreadableFileAfterInvalidateCannotReviveThePreviousReading() {
        write()
        assertTrue(usable())
        BatterySnapshotStore.invalidate(context)
        snapshotFile.writeText("{")
        assertEquals("首次读失败也须保留已提交的作废状态", 0L, snapshot().updatedMs)
        assertFalse(usable())
    }

    @Test fun unreadableFileAfterSwitchUsesTheCommittedDeviceNotThePreviousOne() {
        write()
        assertTrue(usable())
        val nextAddress = "02:00:00:00:00:02"
        BatterySnapshotStore.write(context, true, 11, 12, 13, "Fixture B", "",
            NoiseMode.NOISE_CANCELLATION, modelNumber = "A3049", deviceAddress = nextAddress)
        snapshotFile.writeText("{")
        val fallback = snapshot()
        assertEquals(nextAddress, fallback.deviceAddress)
        assertEquals(11, fallback.left)
    }

    @Test fun unreadableFileAfterDisconnectUsesTheCommittedLinkState() {
        write()
        assertTrue(usable())
        BatterySnapshotStore.write(context, false, -1, -1, -1, "", "system only", systemLinkUp = true)
        snapshotFile.writeText("{")
        val fallback = snapshot()
        assertFalse("不能恢复已断开的控制通道", fallback.connected)
        assertTrue("不能把系统蓝牙仍在线误判为全部断开", fallback.systemLinkUp)
        assertEquals(-1, fallback.left)
    }

    @Test fun unreadableFileAfterObservedAbsenceCannotReviveThePreviousReading() {
        write()
        assertTrue(usable())
        assertTrue(snapshotFile.delete())
        val missing = snapshot()
        assertFalse(missing.connected)
        assertEquals(0L, missing.updatedMs)
        snapshotFile.writeText("{")
        assertEquals(missing, snapshot())
    }

    @Test fun failedReplacementDoesNotChangeTheLastCommittedReading() {
        write()
        val original = snapshot()
        val committed = snapshotFile.readText()
        assertTrue(File(snapshotFile.parentFile, "${snapshotFile.name}.tmp").mkdir())
        BatterySnapshotStore.invalidate(context)
        assertEquals(committed, snapshotFile.readText())
        snapshotFile.writeText("{")
        assertEquals(original, snapshot())
    }

    @Test fun legacyFileWithoutBootIdentityWaitsForANewServiceReport() {
        write()
        assertTrue(usable())
        val legacy = org.json.JSONObject(snapshotFile.readText()).apply { remove("boot_count") }
        snapshotFile.writeText(legacy.toString())
        val rejected = snapshot()
        assertFalse("没有 boot 身份的旧文件不许当成本次连接", rejected.connected)
        assertEquals(0L, rejected.updatedMs)
        snapshotFile.writeText("{")
        assertEquals(rejected, snapshot())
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
