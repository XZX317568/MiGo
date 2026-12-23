package me.hyperpods.bridge.service

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class InternalControlBoundaryTest {
    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        error("module missing")
    }
    @Test fun diagnosticServiceIsNotExported() {
        val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File(module(), "src/main/AndroidManifest.xml"))
        val services = manifest.getElementsByTagName("service")
        val ns = "http://schemas.android.com/apk/res/android"
        var found = false
        for (i in 0 until services.length) {
            val s = services.item(i) as org.w3c.dom.Element
            if (s.getAttributeNS(ns, "name") == ".service.InternalControlService") {
                found = true
                assertEquals("false", s.getAttributeNS(ns, "exported"))
            }
        }
        assertTrue(found)
        val activities = manifest.getElementsByTagName("activity")
        var assistantFound = false
        for (i in 0 until activities.length) {
            val a = activities.item(i) as org.w3c.dom.Element
            if (a.getAttributeNS(ns, "name") == ".ui.AssistantBridgeActivity") {
                assistantFound = true
                assertEquals("false", a.getAttributeNS(ns, "exported"))
            }
        }
        assertTrue(assistantFound)
    }

    @Test fun bootRecoveryAndItsCustomRetryRemainSystemOrSameUidOnly() {
        val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File(module(), "src/main/AndroidManifest.xml"))
        val receivers = manifest.getElementsByTagName("receiver")
        val ns = "http://schemas.android.com/apk/res/android"
        val boot = (0 until receivers.length).map { receivers.item(it) as org.w3c.dom.Element }
            .single { it.getAttributeNS(ns, "name") == ".service.BootReceiver" }
        // BOOT_COMPLETED and MY_PACKAGE_REPLACED are protected by Android, but the alarm's
        // custom action is not. Keeping the whole receiver private closes the relay into
        // InternalControlService without discarding system or same-UID recovery.
        assertEquals("a custom retry must not expose same-UID backend activation to other apps",
            "false", boot.getAttributeNS(ns, "exported"))
        val actions = boot.getElementsByTagName("action")
        assertEquals(BootTriggers.ACTIONS.toSet(), (0 until actions.length).map {
            (actions.item(it) as org.w3c.dom.Element).getAttributeNS(ns, "name")
        }.toSet())
    }
    @Test fun exportedStartDoesNotInterpretControlExtras() {
        val source = File(module(), "src/main/java/me/hyperpods/bridge/service/AirPodsControlService.kt").readText()
        val start = source.indexOf("override fun onStartCommand(")
        val end = source.indexOf("override fun onBind(", start)
        val body = source.substring(start, end)
        for (extra in listOf("probe_cmd", "request_connect", "in_case_tone", "case_chime", "getIntExtra", "postDelayed")) {
            assertFalse("exported start handles $extra", body.contains(extra))
        }
        val probe = source.substring(source.indexOf("override fun runDiagnosticProbe("), source.indexOf("override fun onTransact("))
        assertTrue(probe.contains("Binder.getCallingUid() != android.os.Process.myUid()"))
        assertTrue(probe.contains("!backend.isConnected()"))
    }
    /**
     * 2026-10-19 hubmode1 起，"绝不重放"这条放宽了一个**唯一例外**：
     * 聆听模式写入在"控制通道刚好待命"（返回未连接）时，按 [ModeRetryPolicy] 做两次有界重试 ——
     * 否则融合设备中心那张原生卡片点下去就是"没反应"。
     * 其余命令（盒提示音、诊断探针）仍是单次执行；仍然不许 Thread.sleep 阻塞。
     */
    @Test fun internalCommandsAreSingleAttemptExceptBoundedModeRetry() {
        val source = File(module(), "src/main/java/me/hyperpods/bridge/service/InternalControlService.kt").readText()
        assertFalse("不许用 Thread.sleep 阻塞", source.contains("Thread.sleep"))
        assertTrue(
            "唯一允许的重试必须经由 ModeRetryPolicy（只对未连接、有界）",
            source.contains("ModeRetryPolicy.nextDelayMs(")
        )
        assertEquals(1, source.split("control.setInCaseToneEnabled(").size - 1)
        assertEquals(1, source.split("control.runDiagnosticProbe(").size - 1)
        assertTrue("重试期间不能 stopSelf，否则断掉自己连着的服务", source.contains("activeRetries"))
        // 2026-10-21：`stopSelfResult` 只认**最新**的 startId —— 重试窗口里又来了一条命令时传旧 id，
        // 它会返回 false，服务永不 stopSelf（前台服务与通知一直挂着）。改成传 max(startId, newestStartId)。
        assertTrue(source.contains("stopSelfResult(maxOf(startId, newestStartId))"))
        assertTrue(source.contains("newestStartId = startId"))
    }

    @Test fun exportedLifecycleCannotInitializeProtocolBeforeAuthentication() {
        val source = File(module(), "src/main/java/me/hyperpods/bridge/service/AirPodsControlService.kt").readText()
        for (body in listOf(
            source.substringAfter("override fun onCreate()").substringBefore("private val chargingTick"),
            source.substringAfter("override fun onStartCommand(").substringBefore("override fun onBind("),
            source.substringAfter("override fun onBind(").substringBefore("private fun callerPackages("),
        )) {
            assertFalse(body.contains("chooseBackend()"))
            assertFalse(body.contains("backend.onStart()"))
        }
        val transaction = source.substringAfter("override fun onTransact(").substringBefore("override fun isServiceReady")
        assertTrue(transaction.indexOf("ControlCallerPolicy.isTrusted") < transaction.indexOf("val transaction = BackendTransaction()"))
        assertTrue(source.contains("private val backendHolder = BackendLifecycleGate("))
        assertTrue(source.contains("backendHolder.close()"))
    }
}
