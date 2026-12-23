package me.hyperpods.bridge

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 机械化架构与契约守卫：将原先散落在 CLAUDE.md / architecture.md / sdk-compat.md / retractions.md
 * 中的可强制执行规则转化为确定性单测断言，在每次门禁中自动执行。
 */
class ArchitectureAndAgentGuardTest {

    private fun appDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            if (File(dir, "app/src/main/AndroidManifest.xml").isFile) return File(dir, "app")
            dir = dir.parentFile
        }
        throw AssertionError("找不到 app 模块目录（user.dir=${System.getProperty("user.dir")}）")
    }

    private fun moduleRoot(): File = appDir().parentFile
        ?: throw AssertionError("找不到模块根目录")

    private fun stripComments(code: String): String {
        val noBlock = Regex("""/\*[\s\S]*?\*/""").replace(code, "")
        return Regex("""//[^\r\n]*""").replace(noBlock, "")
    }

    private fun extractBalancedBlock(code: String, openBraceIndex: Int): String {
        var depth = 0
        var i = openBraceIndex
        var inString = false
        var escaped = false
        while (i < code.length) {
            val c = code[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{', '(' -> depth++
                    '}', ')' -> {
                        depth--
                        if (depth == 0) return code.substring(openBraceIndex, i + 1)
                    }
                }
            }
            i++
        }
        return code.substring(openBraceIndex)
    }

    @Test
    fun buildMarkFollowsStrictFormat() {
        val src = File(appDir(), "src/main/java/me/hyperpods/bridge/xposed/FeatureUiInjector.kt").readText()
        val match = Regex("""BUILD_MARK\s*=\s*"([^"]+)"""").find(src)
            ?: throw AssertionError("FeatureUiInjector.kt 缺少 BUILD_MARK 常量")
        val mark = match.groupValues[1]
        assertTrue(
            "BUILD_MARK '$mark' 必须符合 YYYYMMDD-slug（小写字母数字，总长 >= 10）",
            mark.length >= 10 && Regex("""^\d{8}-[a-z0-9]+$""").matches(mark),
        )
    }

    @Test
    fun allEightAidlInterfacesPreserveOrderedSignatures() {
        val aidlRoot = File(appDir(), "src/main/aidl")
        val actualFiles = aidlRoot.walkTopDown()
            .filter { it.isFile && it.extension == "aidl" }
            .map { it.relativeTo(aidlRoot).invariantSeparatorsPath }
            .sorted()
            .toList()

        val expectedSignatures = mapOf(
            "me/hyperpods/bridge/IAirPodsCallback.aidl" to listOf(
                "oneway void onStateChanged( boolean connected, int noiseMode, int batteryLeft, int batteryRight, int batteryCase, boolean earDetectionEnabled, boolean conversationalAwarenessEnabled, String deviceName, String statusMessage )",
                "oneway void onLinkState(int state)",
            ),
            "me/hyperpods/bridge/IAirPodsControl.aidl" to listOf(
                "boolean isServiceReady()",
                "boolean isConnected()",
                "boolean isCaseConnected()",
                "String getStatusMessage()",
                "String getDeviceName()",
                "String getModelNumber()",
                "int setDeviceName(String name)",
                "int getBatteryLeft()",
                "int getBatteryRight()",
                "int getBatteryCase()",
                "int getNoiseMode()",
                "int setNoiseMode(int mode)",
                "boolean isEarDetectionEnabled()",
                "int setEarDetectionEnabled(boolean enabled)",
                "boolean isConversationalAwarenessEnabled()",
                "int setConversationalAwarenessEnabled(boolean enabled)",
                "boolean isAdaptiveVolumeEnabled()",
                "int setAdaptiveVolumeEnabled(boolean enabled)",
                "int getAdaptiveAncStrength()",
                "int setAdaptiveAncStrength(int strength)",
                "boolean isCustomEqEnabled()",
                "int setCustomEqEnabled(boolean enabled)",
                "int getCustomEqLow()",
                "int getCustomEqMid()",
                "int getCustomEqHigh()",
                "int setCustomEq(int low, int mid, int high)",
                "int getMicMode()",
                "int setMicMode(int mode)",
                "boolean isInCaseToneEnabled()",
                "int setInCaseToneEnabled(boolean enabled)",
                "int getInCaseToneVolume()",
                "int setInCaseToneVolume(int volume)",
                "int getLongPressNoiseModes()",
                "int setLongPressNoiseModes(int mask)",
                "int getPressHoldLeft()",
                "int setPressHoldLeft(int action)",
                "int getPressHoldRight()",
                "int setPressHoldRight(int action)",
                "int getStemPressAction(int pressType)",
                "int setStemPressAction(int pressType, int action)",
                "boolean isMultiDeviceEnabled()",
                "int setMultiDeviceEnabled(boolean enabled)",
                "boolean isAutomaticConnectionEnabled()",
                "int setAutomaticConnectionEnabled(boolean enabled)",
                "int takeOverAudio()",
                "int playCaseFindSound()",
                "int stopCaseFindSound()",
                "String getExtendedConfigJson()",
                "int setExtendedConfigJson(String json)",
                "boolean getToggle(String id)",
                "int setToggle(String id, boolean enabled)",
                "String[] listToggleIds()",
                "int getChoice(String id)",
                "int setChoice(String id, int index)",
                "String[] listChoiceIds()",
                "boolean isHearingAidEnabled()",
                "int setHearingAidEnabled(boolean enabled)",
                "void registerCallback(IAirPodsCallback cb)",
                "void unregisterCallback(IAirPodsCallback cb)",
                "int requestConnect()",
                "void settleUiNoiseMode()",
                "String getFirmwareVersion()",
                "String getSerialNumber()",
                "String getModelName()",
                "String getConnectedDeviceAddress()",
                "int runDiagnosticProbe(String name, int value)",
                "int getToneVolume()",
                "int setToneVolume(int volume)",
                "int getLinkState()",
                "void notifyUiSurface(boolean visible)",
                "int getForegroundState()",
                "int setNoiseModeIntent(int mode, String token, boolean retry)",
                "void notifyUiSurfaceOwned(IAirPodsCallback owner, boolean visible)",
                "boolean reportHostWiring(boolean wired, String detail)",
                "boolean isBridgeStarted()",
                "Bundle getUiSnapshot()",
                "int returnAudio(String address, long sessionId, long occupancyGeneration)",
                "int requestConnectDevice(String address)",
                "Bundle getHeadGestureState()",
                "int configureHeadGestures(in Bundle settings)",
                "int prepareHeadGestures()",
                "int setHeadGestureTrial(String token, boolean enabled)",
                "int openHeadGestureScopeManager()",
            ),
            "me/hyperpods/bridge/head/comms/IHeadCommsAuthorization.aidl" to listOf(
                "void completed(int authorization)",
            ),
            "me/hyperpods/bridge/head/comms/IHeadCommsBridge.aidl" to listOf(
                "String registerHost(String packageName, IHeadCommsHost host)",
                "void available(String connection, String target, int kind, boolean requiresUnlock)",
                "void removed(String connection, String target)",
                "void unregisterHost(String connection)",
                "void capabilities(String connection, int installedCapabilities)",
                "void modernCallState(String connection, int phase, int reason)",
                "boolean offerPageReply(String connection, String target, String recipientLabel, int simSlot)",
            ),
            "me/hyperpods/bridge/head/comms/IHeadCommsHost.aidl" to listOf(
                "void configure(in Bundle settings)",
                "boolean isValid(String target)",
                "void perform(String target, int action, String text, IHeadCommsResult result)",
                "void cancel(String target)",
                "void prepareReply(String target, IHeadCommsAuthorization result)",
            ),
            "me/hyperpods/bridge/head/comms/IHeadCommsResult.aidl" to listOf(
                "void completed(int outcome)",
            ),
            "me/hyperpods/bridge/head/voice/IHeadVoiceBridge.aidl" to listOf(
                "String connect(IHeadVoiceHost host)",
                "void report(String connection, String sessionId, long generation, int event, String value)",
                "void disconnect(String connection)",
            ),
            "me/hyperpods/bridge/head/voice/IHeadVoiceHost.aidl" to listOf(
                "String readiness(String outputAddress)",
                "void speak(String connection, String sessionId, long generation, String outputAddress, String text)",
                "void listen(String connection, String sessionId, long generation, String outputAddress)",
                "void cancel(String connection, String sessionId, long generation)",
            ),
        )

        assertEquals(
            "新增或移除 AIDL 接口必须同步登记事务槽位顺序契约",
            expectedSignatures.keys.sorted(),
            actualFiles,
        )

        for ((rel, pinnedPrefix) in expectedSignatures) {
            val raw = stripComments(File(aidlRoot, rel).readText())
            val body = Regex("""interface\s+\w+\s*\{([\s\S]*)\}""").find(raw)?.groupValues?.get(1)
                ?: throw AssertionError("无法解析 AIDL 接口体：$rel")
            val declarations = body.split(";")
                .map { it.trim().replace(Regex("""\s+"""), " ") }
                .filter { it.isNotEmpty() }
            assertTrue(
                "$rel 方法数减少（期望至少 ${pinnedPrefix.size}，实际 ${declarations.size}）：AIDL 严禁删除或重排既有方法，以防 LSPosed 旧 dex 宿主事务码错位",
                declarations.size >= pinnedPrefix.size,
            )
            assertEquals(
                "$rel 既有方法顺序或签名被改动（新方法必须追加在末尾，严禁插队或修改既有槽位）",
                pinnedPrefix,
                declarations.subList(0, pinnedPrefix.size),
            )
        }
    }

    @Test
    fun binderCallerUidNeverCalledInsideAsyncLifecycleCallbacks() {
        val javaRoot = File(appDir(), "src/main/java")
        val lifecycleFn = Regex("""\bfun\s+(onCreate|onBind|onStartCommand|onReceive)\s*\(""")
        val violations = mutableListOf<String>()
        for (kt in javaRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            val clean = stripComments(kt.readText())
            for (m in lifecycleFn.findAll(clean)) {
                val openParen = clean.indexOf('(', m.range.first)
                if (openParen < 0) continue
                val paramsBlock = extractBalancedBlock(clean, openParen)
                val afterParams = openParen + paramsBlock.length
                val braceIdx = clean.indexOf('{', afterParams)
                val eqIdx = clean.indexOf('=', afterParams)
                val block = if (eqIdx in 0 until (if (braceIdx < 0) Int.MAX_VALUE else braceIdx)) {
                    val lineEnd = clean.indexOf('\n', eqIdx).let { if (it < 0) clean.length else it }
                    clean.substring(eqIdx, lineEnd)
                } else if (braceIdx >= 0) {
                    extractBalancedBlock(clean, braceIdx)
                } else {
                    continue
                }
                if (block.contains("getCallingUid()") || block.contains("getCallingPid()")) {
                    violations += "${kt.relativeTo(javaRoot).invariantSeparatorsPath}:${m.groupValues[1]}"
                }
            }
        }
        assertTrue(
            "异步组件生命周期（onCreate/onBind/onStartCommand/onReceive）内 Binder.getCallingUid()/Pid() 恒返回本进程自身，严禁用于鉴权（R16）：$violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun controlServiceAuthenticatesInOnTransactWithExplicitSecurityException() {
        val svc = stripComments(
            File(appDir(), "src/main/java/me/hyperpods/bridge/service/AirPodsControlService.kt").readText()
        )
        val idx = svc.indexOf("override fun onTransact(")
        assertTrue("AirPodsControlService.binder 必须重写 onTransact 进行逐事务调用方鉴权", idx >= 0)
        val brace = svc.indexOf('{', idx)
        val body = extractBalancedBlock(svc, brace)
        assertTrue("onTransact 必须调用 ControlCallerPolicy.isTrusted", body.contains("ControlCallerPolicy.isTrusted"))
        assertTrue(
            "onTransact 拒绝未授权调用时必须向 reply 写入 SecurityException 并 return true（裸 return false 会被客户端读成 0 = OK 假成功）",
            body.contains("writeException") && body.contains("SecurityException"),
        )
    }

    @Test
    fun xposedHostReceiversNeverCompareProcessMyUid() {
        val xposedRoot = File(appDir(), "src/main/java/me/hyperpods/bridge/xposed")
        val violations = mutableListOf<String>()
        for (kt in xposedRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            val clean = stripComments(kt.readText())
            if (clean.contains("isTrustedSender") || clean.contains("A2dpBridgeCallerPolicy")) {
                violations += "${kt.name}:forbidden-uid-whitelist"
            }
            if (clean.contains("BroadcastReceiver")) {
                for (m in Regex("""\bfun\s+onReceive\s*\(""").findAll(clean)) {
                    val brace = clean.indexOf('{', m.range.last)
                    if (brace < 0) continue
                    val block = extractBalancedBlock(clean, brace)
                    if (block.contains("Process.myUid()") || block.contains("getCallingUid()")) {
                        violations += "${kt.name}:onReceive-uid-check"
                    }
                }
            }
        }
        assertTrue(
            "注入宿主进程（Settings=1000 / Bluetooth=1002）内的广播接收器严禁与发送方比对 UID（跨进程 UID 必不相等，见 R17），应使用 OS 签名级权限：$violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun broadcastsToSystemHostsNeverRequireModuleSignaturePermissionOnReceiver() {
        val javaRoot = File(appDir(), "src/main/java")
        val systemHostTokens = listOf(
            "\"com.android.settings\"",
            "\"com.android.bluetooth\"",
            "\"com.google.android.bluetooth\"",
            "\"com.xiaomi.bluetooth\"",
            "\"com.milink.service\"",
            "\"com.miui.securitycenter\"",
            "INJECTION_HOSTS",
        )
        val modulePermTokens = listOf(
            "A2DP_CONTROL_PERMISSION",
            "CHARGING_STATE_PERMISSION",
            "BATTERY_METADATA_PERMISSION",
            ".permission.A2DP_CONTROL",
            ".permission.CHARGING_STATE",
            ".permission.BATTERY_METADATA",
        )
        val violations = mutableListOf<String>()
        for (kt in javaRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            val clean = stripComments(kt.readText())
            for (m in Regex("""\bsendBroadcast\s*\(""").findAll(clean)) {
                val openParen = clean.indexOf('(', m.range.first)
                val callExpr = extractBalancedBlock(clean, openParen)
                val contextStart = maxOf(0, m.range.first - 240)
                val surrounding = clean.substring(contextStart, minOf(clean.length, m.range.first + callExpr.length))
                val targetsSystemHost = systemHostTokens.any { surrounding.contains(it) } &&
                    !callExpr.contains("ModuleContract.APPLICATION_ID")
                val passesModuleReceiverPerm = modulePermTokens.any { callExpr.contains(it) }
                if (targetsSystemHost && passesModuleReceiverPerm) {
                    violations += "${kt.relativeTo(javaRoot).invariantSeparatorsPath}:${callExpr.take(120)}"
                }
            }
        }
        assertTrue(
            "发往系统注入宿主的 sendBroadcast 严禁把模块 signature 权限作为 receiverPermission 传入（系统宿主未持模块签名，会被系统静默丢弃，见 R18）：$violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun everyPendingIntentDeclaresExplicitMutabilityFlag() {
        val javaRoot = File(appDir(), "src/main/java")
        val pattern = Regex("""PendingIntent\.get(?:Activity|Broadcast|Service|ForegroundService)\s*\(""")
        val violations = mutableListOf<String>()
        var totalChecked = 0
        for (kt in javaRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            val clean = stripComments(kt.readText())
            for (m in pattern.findAll(clean)) {
                totalChecked++
                val openParen = clean.indexOf('(', m.range.first)
                val callExpr = extractBalancedBlock(clean, openParen)
                if (!callExpr.contains("FLAG_IMMUTABLE") && !callExpr.contains("FLAG_MUTABLE")) {
                    violations += "${kt.relativeTo(javaRoot).invariantSeparatorsPath}:${callExpr.take(100)}"
                }
            }
        }
        assertTrue("至少应扫描到既有 PendingIntent 调用点", totalChecked >= 8)
        assertTrue(
            "Android 12+ 要求所有 PendingIntent 显式指定 FLAG_IMMUTABLE 或 FLAG_MUTABLE：$violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun singleXposedEntryAndR8AndPageSizeAndManifestInvariantsHold() {
        val app = appDir()
        val javaInit = File(app, "src/main/resources/META-INF/xposed/java_init.list")
        assertTrue("缺少 libxposed 唯一入口 META-INF/xposed/java_init.list", javaInit.isFile)
        assertEquals(
            "Xposed Java 入口必须唯一指向 HyperPodsModule",
            listOf("me.hyperpods.bridge.xposed.HyperPodsModule"),
            javaInit.readLines().map { it.trim() }.filter { it.isNotEmpty() },
        )
        assertFalse("经典双入口 assets/xposed_init 已废弃，不得恢复", File(app, "src/main/assets/xposed_init").exists())
        assertFalse(
            "XposedEntry.kt 已废弃，不得恢复",
            File(app, "src/main/java/me/hyperpods/bridge/xposed/XposedEntry.kt").exists(),
        )

        val gradleText = stripComments(File(app, "build.gradle.kts").readText())
        assertTrue("release 必须保持 isMinifyEnabled = false 以防反射钩子改名静默失效", gradleText.contains("isMinifyEnabled = false"))
        assertTrue("release 必须保持 isShrinkResources = false", gradleText.contains("isShrinkResources = false"))
        assertTrue("compileSdk 必须保持 35", gradleText.contains("compileSdk = 35"))
        assertTrue("minSdk 必须保持 29", gradleText.contains("minSdk = 29"))
        assertTrue("ABI 必须限定 arm64-v8a", gradleText.contains("\"arm64-v8a\""))

        val cmakeText = File(app, "src/main/cpp/CMakeLists.txt").readText()
        assertTrue(
            "Native CMakeLists.txt 必须保留 16 KB ELF 页对齐 (-Wl,-z,max-page-size=16384)",
            cmakeText.contains("-Wl,-z,max-page-size=16384"),
        )

        val manifestDoc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File(app, "src/main/AndroidManifest.xml"))
        val ns = "http://schemas.android.com/apk/res/android"
        val appNode = manifestDoc.getElementsByTagName("application").item(0) as org.w3c.dom.Element
        assertEquals(
            "耳机 MAC / IRK / 激活记录禁止随系统云备份上传",
            "false",
            appNode.getAttributeNS(ns, "allowBackup"),
        )

        val allCode = File(app, "src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .joinToString("\n") { stripComments(it.readText()) }
        val permNodes = manifestDoc.getElementsByTagName("permission")
        assertTrue("至少声明 3 个模块级 signature 权限", permNodes.length >= 3)
        for (i in 0 until permNodes.length) {
            val p = permNodes.item(i) as org.w3c.dom.Element
            val name = p.getAttributeNS(ns, "name")
            val level = p.getAttributeNS(ns, "protectionLevel")
            assertEquals("自定义权限 $name 必须为 signature 级", "signature", level)
            val suffix = name.substringAfter(".permission.")
            assertTrue("自定义权限 $name 在源码中零引用（禁止留死权限误导审计）", allCode.contains(".permission.$suffix"))
        }
    }

    @Test
    fun settingsPageWithdrawAndPauseClearDeferredCallbacksTogether() {
        val injector = stripComments(
            File(appDir(), "src/main/java/me/hyperpods/bridge/xposed/SettingsInjector.kt").readText()
        )
        for (fnName in listOf("private fun withdrawAdaptive()", "internal fun pausePageForActivity(")) {
            val idx = injector.indexOf(fnName)
            assertTrue("SettingsInjector 缺少 $fnName", idx >= 0)
            val brace = injector.indexOf('{', idx)
            val body = extractBalancedBlock(injector, brace)
            assertTrue("$fnName 必须清理 mainHandler 队列", body.contains("mainHandler.removeCallbacksAndMessages(null)"))
            assertTrue("$fnName 必须同步置空 pendingEnsureAdaptive，防恢复授权后卡死", body.contains("pendingEnsureAdaptive = null"))
            assertTrue("$fnName 必须同步置空 deferredPageRefresh，防恢复授权后漏绘", body.contains("deferredPageRefresh = null"))
        }
    }

    @Test
    fun sourceAndResourceFilesContainNoUtf8BomAndNoWindowsReservedNames() {
        val root = moduleRoot()
        val reserved = setOf(
            "con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9",
        )
        val textExts = setOf("kt", "kts", "xml", "aidl", "ps1")
        val bomFiles = mutableListOf<String>()
        val reservedFiles = mutableListOf<String>()

        val scanRoots = listOf(File(root, "app/src"), File(root, "gradle"), File(root, "tools"))
        for (sr in scanRoots) {
            if (!sr.exists()) continue
            for (f in sr.walkTopDown()) {
                if (!f.isFile) continue
                val rel = f.relativeTo(root).invariantSeparatorsPath
                if (rel.contains("/build/") || rel.contains("/__pycache__/")) continue
                if (f.nameWithoutExtension.lowercase() in reserved) reservedFiles += rel
                if (f.extension.lowercase() in textExts && f.length() >= 3L) {
                    val head = ByteArray(3)
                    f.inputStream().use { it.read(head) }
                    if (head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()) {
                        bomFiles += rel
                    }
                }
            }
        }
        root.listFiles().orEmpty().forEach { top ->
            if (top.nameWithoutExtension.lowercase() in reserved) {
                reservedFiles += top.relativeTo(root).invariantSeparatorsPath
            }
        }
        assertTrue("存在 Windows 保留设备名文件（会破坏跨工具扫描与备份）：$reservedFiles", reservedFiles.isEmpty())
        assertTrue("存在带 UTF-8 BOM 的源码/配置/脚本文件：$bomFiles", bomFiles.isEmpty())
    }
}
