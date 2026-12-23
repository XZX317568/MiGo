package me.hyperpods.bridge.service

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Source wiring guards for the exported Binder endpoint; timing/state behavior is covered by HostEvidencePolicyTest. */
class HostEvidenceProviderBoundaryTest {
    private fun source(path: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val candidate = File(dir, "src/main/$path")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        throw AssertionError("找不到 src/main/$path")
    }

    private fun provider() = source("java/me/hyperpods/bridge/service/HostEvidenceProvider.kt").readText()

    @Test fun evidenceAdmissionRequiresActualWidgetHostUidBeforeRecording() {
        val src = provider()
        val hostLookup = src.indexOf("SystemHostIdentity.uid(ctx, \"com.miui.securitycenter\")")
        val callerCheck = src.indexOf("Binder.getCallingUid() != hostUid")
        val refusal = src.indexOf("throw SecurityException", callerCheck)
        val store = src.indexOf("HostCapabilityEvidence.record(")
        assertTrue("必须解析实际手机管家 UID", hostLookup >= 0)
        assertTrue("未知宿主 UID 必须拒绝", src.contains("hostUid < 0"))
        assertTrue("调用 UID 必须在落盘前拒绝，不可仅相信包名参数", callerCheck > hostLookup && refusal > callerCheck && store > refusal)
        assertFalse("不同宿主与 App 的 UID 不相同，不可用 App 自身 UID 替代宿主鉴权", src.contains("Process.myUid()"))
    }

    @Test fun endpointOnlyStoresTypedWidgetEvidenceAndReturnsAcknowledgement() {
        val src = provider()
        assertTrue(src.contains("method != \"report_widget\""))
        assertTrue(src.contains("extras.get(\"wired\") as? Boolean"))
        assertTrue(src.contains("extras.get(\"observed\") as? Long"))
        assertTrue(src.contains("extras.get(HostEvidenceReport.MODULE_VERSION) as? String"))
        assertTrue(src.contains("module != HostEvidenceReport.MODULE_IDENTITY"))
        assertTrue("报告类型由 Provider 固定，调用者不能指定其他宿主能力", src.contains("HostCapabilityEvidence.WIDGET"))
        assertEquals(setOf("wired", "observed"), Regex("extras\\.get\\w*\\(\"([^\"]+)\"").findAll(src).map { it.groupValues[1] }.toSet())
        assertEquals("返回面只有确认布尔", setOf("stored"), Regex("put\\w+\\(\"([^\"]+)\"").findAll(src).map { it.groupValues[1] }.toSet())
        assertTrue("没有 Cursor 数据读取面", Regex("override fun query[\\s\\S]*?Cursor\\?\\s*=\\s*null").containsMatchIn(src))
        for (method in listOf("insert", "delete", "update")) {
            assertTrue("$method 必须拒绝", Regex("override fun $method[^\\n]*throw UnsupportedOperationException").containsMatchIn(src))
        }
    }

    @Test fun evidenceAuthorityIsVariantSafeAndHasNoUriGrant() {
        val ns = "http://schemas.android.com/apk/res/android"
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(source("AndroidManifest.xml"))
        val providers = doc.getElementsByTagName("provider")
        val evidence = (0 until providers.length).map { providers.item(it) as org.w3c.dom.Element }
            .single { it.getAttributeNS(ns, "name") == ".service.HostEvidenceProvider" }
        assertEquals("\${applicationId}.host-evidence", evidence.getAttributeNS(ns, "authorities"))
        assertEquals("true", evidence.getAttributeNS(ns, "exported"))
        assertFalse(evidence.getAttributeNS(ns, "grantUriPermissions") == "true")
        assertEquals(0, evidence.getElementsByTagName("grant-uri-permission").length)
    }
}
