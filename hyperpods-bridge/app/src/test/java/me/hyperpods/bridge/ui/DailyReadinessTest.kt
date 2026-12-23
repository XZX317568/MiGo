package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Why does it not work today?" — the reasons the「连接与排障」card can list.
 */
class DailyReadinessTest {

    private val healthy = ReadinessFacts(
        backgroundRestricted = false,
        batteryUnrestricted = true,
        notificationsEnabled = true,
        bluetoothGranted = true,
        foregroundServiceOk = true,
        hostWiringDegraded = false
    )

    @Test
    fun aFullyPermissionedDeviceIsReady() {
        assertTrue(DailyReadiness.evaluate(healthy).ready)
    }

    @Test
    fun batteryOptimisationIsReported() {
        assertEquals(
            listOf(ReadinessItem.BATTERY_OPTIMIZATION),
            DailyReadiness.evaluate(healthy.copy(batteryUnrestricted = false)).issues
        )
    }

    @Test
    fun hiddenNotificationsAreReported() {
        assertEquals(
            listOf(ReadinessItem.NOTIFICATIONS),
            DailyReadiness.evaluate(healthy.copy(notificationsEnabled = false)).issues
        )
    }

    @Test
    fun aSystemBackgroundRestrictionIsReportedFirst() {
        assertEquals(
            listOf(ReadinessItem.BACKGROUND_RESTRICTED),
            DailyReadiness.evaluate(healthy.copy(backgroundRestricted = true)).issues
        )
    }

    @Test
    fun missingBluetoothPermissionIsReported() {
        assertEquals(
            listOf(ReadinessItem.BLUETOOTH),
            DailyReadiness.evaluate(healthy.copy(bluetoothGranted = false)).issues
        )
    }

    /**
     * 2026-10-20 审查 OI-K72：前台服务起不来必须在自检卡上**看得见**。
     * 原来这条失败只有一行 Log.e + stopSelf()，用户只看到"通知没了、控制没了"。
     */
    @Test
    fun aFailedForegroundServiceIsReported() {
        assertEquals(
            listOf(ReadinessItem.FOREGROUND_SERVICE),
            DailyReadiness.evaluate(healthy.copy(foregroundServiceOk = false)).issues
        )
    }

    @Test
    fun degradedHostWiringIsReported() {
        assertEquals(
            listOf(ReadinessItem.HOST_WIRING),
            DailyReadiness.evaluate(healthy.copy(hostWiringDegraded = true)).issues
        )
    }

    @Test
    fun hostWiringThatWasNeverCheckedIsNotRed() {
        val result = DailyReadiness.evaluate(healthy.copy(hostWiringDegraded = null))
        assertTrue("没打开过系统页不是故障", result.issues.isEmpty())
        assertFalse("没检查不能报告确认健康", result.ready)
        assertEquals(listOf(ReadinessItem.HOST_WIRING), result.unknowns)
    }

    @Test
    fun aHealthyForegroundServiceIsNotReported() {
        assertTrue(
            "有成功证据才算确认健康",
            DailyReadiness.evaluate(healthy).ready
        )
    }

    @Test
    fun theFirstReadIsAlwaysComputed() {
        assertTrue(DailyReadiness.shouldRecompute(0L, 5_000L))
    }

    @Test
    fun aReadInsideTheMemoWindowIsReused() {
        assertFalse(DailyReadiness.shouldRecompute(5_000L, 5_000L + 1_999L))
    }

    @Test
    fun aReadAtTheMemoWindowIsRecomputed() {
        assertTrue(DailyReadiness.shouldRecompute(5_000L, 5_000L + 2_000L))
    }

    @Test
    fun aClockGoingBackwardsRecomputes() {
        assertTrue(DailyReadiness.shouldRecompute(5_000L, 4_000L))
    }

    @Test fun missingEvidenceIsUnknownInsteadOfGreenOrRed() {
        val result = DailyReadiness.evaluate(ReadinessFacts(null, null, null, null))
        assertFalse(result.ready)
        assertTrue(result.issues.isEmpty())
        assertEquals(ReadinessItem.entries.toList(), result.unknowns)
        assertEquals(StatusTone.NEUTRAL, LabStatus.readinessTone(result))
    }

    @Test fun optionalHostDoesNotBlockBasicReadiness() {
        val result = DailyReadiness.evaluate(healthy.copy(hostWiringDegraded = null, hostOptional = true))
        assertTrue(result.ready)
        assertEquals(listOf(ReadinessItem.HOST_WIRING), result.optional)
    }

    @Test fun confirmedIssueStillNeedsAttentionAlongsideUnknowns() {
        val result = DailyReadiness.evaluate(healthy.copy(notificationsEnabled = false, foregroundServiceOk = null))
        assertEquals(listOf(ReadinessItem.NOTIFICATIONS), result.issues)
        assertEquals(listOf(ReadinessItem.FOREGROUND_SERVICE), result.unknowns)
        assertEquals(StatusTone.ATTENTION, LabStatus.readinessTone(result))
    }

    @Test
    fun multipleIssuesKeepTheFixedOrder() {
        val summary = DailyReadiness.evaluate(
            ReadinessFacts(
                backgroundRestricted = true,
                batteryUnrestricted = false,
                notificationsEnabled = false,
                bluetoothGranted = false,
                foregroundServiceOk = false,
                hostWiringDegraded = true
            )
        )
        assertEquals(
            listOf(
                ReadinessItem.BACKGROUND_RESTRICTED,
                ReadinessItem.BATTERY_OPTIMIZATION,
                ReadinessItem.NOTIFICATIONS,
                ReadinessItem.BLUETOOTH,
                // 排在蓝牙之后：权限缺失是**因**，服务起不来是**果**，先说因再说果。
                ReadinessItem.FOREGROUND_SERVICE,
                ReadinessItem.HOST_WIRING
            ),
            summary.issues
        )
    }
}
