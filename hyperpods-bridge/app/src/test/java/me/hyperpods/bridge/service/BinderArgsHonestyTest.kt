package me.hyperpods.bridge.service

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 20261021-binderargs1：导出的 AIDL setter 不许静默改写参数 / 不许占位实现报成功。 */
class BinderArgsHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val svc: String
        get() = File(
            module(),
            "src/main/java/me/hyperpods/bridge/service/AirPodsControlService.kt"
        ).readText()

    /** 越界参数要拒绝，不能靠 session 的 coerceIn 静默改写成另一个值。 */
    @Test
    fun outOfRangeArgumentsAreRejected() {
        assertTrue(svc.contains("if (mode !in MIC_MODE_MIN..MIC_MODE_MAX) return AirPodsResult.ERR_INVALID_ARG"))
        assertTrue(svc.contains("if (pressType !in STEM_PRESS_TYPE_MIN..STEM_PRESS_TYPE_MAX"))
        assertTrue(svc.contains("return AirPodsResult.ERR_INVALID_ARG"))
        assertTrue("常量要与 session 的口径一致", svc.contains("private const val STEM_ACTION_MAX = 4"))
    }

    /** 未知 id 不许猜：get 侧也要拒绝（AIDL 文档写的是 never guessed）。 */
    @Test
    fun unknownIdsAreNotGuessedOnRead() {
        assertTrue(svc.contains("id in backend.boolFeatureIds() && backend.boolFeature(id)"))
        assertTrue("未知 choice 返回 -1（0 是合法档位）", svc.contains("else -1"))
    }

    /** Only a validated, executed operation can report success on the extension endpoint. */
    @Test
    fun theJsonEndpointPreservesValidationAndExecutionResults() {
        val block = svc.substringAfter("override fun setExtendedConfigJson(")
            .substringBefore("override fun registerCallback(")
        assertTrue(block.contains("val code = backend.setExtendedConfigJson(json.orEmpty())"))
        assertTrue(block.contains("return code"))
        val backend = File(module(), "src/main/java/me/hyperpods/bridge/backend/ProtocolAirPodsBackend.kt").readText()
        val operation = backend.substringAfter("override fun setExtendedConfigJson(")
            .substringBefore("override fun connectedDeviceAddress(")
        assertTrue(operation.contains("SharedEqEditCodec.decode(json)"))
        assertTrue(operation.contains("queueWhileHandshaking = false"))
        assertTrue(operation.contains("session.applySharedEqEdit(decoded.value)"))
        assertTrue(operation.contains("ERR_INVALID_ARG")); assertTrue(operation.contains("ERR_UNSUPPORTED"))
    }
}
