package me.hyperpods.bridge.xposed

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.FindRouteHandle
import me.hyperpods.bridge.protocol.RenameOfflineNotice
import me.hyperpods.bridge.utils.AudioPlayer

import me.hyperpods.bridge.xposed.NativeDialogFactory.HpDialogBuilder
import me.hyperpods.bridge.xposed.NativeDialogFactory.dp
import me.hyperpods.bridge.xposed.NativeDialogFactory.systemNight
import me.hyperpods.bridge.xposed.NativeDialogFactory.themeColor
import me.hyperpods.bridge.xposed.NativeFeatureLog.log

/** Rename and routed find-tone flows, including their playback cancellation. */
internal class NativeDeviceActions(
    private val host: NativeEditorHost,
    private val postDelayed: (Runnable, Long) -> Unit
) {
    private var findSession = 0L
    private var findPlaybackToken: Long? = null
    private var findRouteLease: FindRouteHandle? = null
    fun stopFindForCall() {
        if (findPlaybackToken == null && findRouteLease == null) return
        stopNativeFind()
        host.closeOpenNative()
    }

    fun stopNativeFind() {
        findSession++
        val token = findPlaybackToken
        findPlaybackToken = null
        if (token != null) AudioPlayer.stopSession(token)
        val lease = findRouteLease
        findRouteLease = null
        lease?.release()
    }


    fun showRenameDialog(ctx: Context, screen: Any) {
        val c = host.controlOrRetry(ctx) { showRenameDialog(ctx, screen) } ?: return
        // 改名按设备而非连接代次归属；断连暂存和同一耳机重连仍沿用原合同。
        val expectedAddress = runCatching { c.connectedDeviceAddress.orEmpty() }.getOrDefault("")
        val current = try {
            c.deviceName?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val builder = HpDialogBuilder.of(ctx)
        val dialogCtx = builder.contentContext(ctx)
        val isNight = systemNight(dialogCtx)
        val primaryColor = themeColor(dialogCtx, android.R.attr.textColorPrimary, if (isNight) 0xFFFFFFFF.toInt() else 0xFF111111.toInt())
        val hintColor = themeColor(dialogCtx, android.R.attr.textColorHint, if (isNight) 0x80FFFFFF.toInt() else 0x80000000.toInt())
        val errorColor = if (isNight) 0xFFFF6961.toInt() else 0xFFD93025.toInt()
        val padH = dp(dialogCtx, 20)
        val padInput = dp(dialogCtx, 12)
        val input = EditText(dialogCtx).apply {
            setText(current)
            setSelection(text?.length ?: 0)
            hint = ModuleStrings.resolve(ctx, "inject_rename_hint")
            setTextColor(primaryColor)
            setHintTextColor(hintColor)
            setSingleLine(true)
            minHeight = dp(dialogCtx, 48)
            setPadding(padInput, padInput, padInput, padInput)
        }
        val errorTv = TextView(dialogCtx).apply {
            tag = "hp_rename_error"
            textSize = 13f
            setTextColor(errorColor)
            setPadding(dp(dialogCtx, 4), dp(dialogCtx, 6), dp(dialogCtx, 4), 0)
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        fun showInlineError(message: String) {
            errorTv.text = message
            errorTv.visibility = View.VISIBLE
            input.requestFocus()
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (errorTv.visibility == View.VISIBLE) {
                    errorTv.text = ""
                    errorTv.visibility = View.GONE
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        val container = LinearLayout(dialogCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, dp(dialogCtx, 8), padH, dp(dialogCtx, 4))
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(errorTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val hpDlg = builder
            .setTitle(ModuleStrings.resolve(ctx, "dlg_rename_title"))
            .setMessage(ModuleStrings.resolve(ctx, "inject_rename_dialog_message"))
            .setView(container)
            .setPositiveButton(ModuleStrings.resolve(ctx, "inject_rename_save"), null)
            .setNegativeButton(ModuleStrings.resolve(ctx, "inject_cancel"), null)
            .create()
        host.showDialog(hpDlg)
        val wired = hpDlg.setPositiveAction {
            val name = input.text?.toString().orEmpty().trim()
            if (name.isEmpty()) {
                showInlineError(ModuleStrings.resolve(ctx, "inject_rename_empty"))
                return@setPositiveAction
            }
            // 与服务端两道上限一致；保留草稿供用户就地改短。
            if (name.length > 32 || name.toByteArray(Charsets.UTF_8).size > 64) {
                showInlineError(ModuleStrings.resolve(ctx, "inject_rename_too_long"))
                return@setPositiveAction
            }
            val current = runCatching { NativeUiSnapshotTransaction.read(c) }.getOrNull()
            val currentAddress = current?.deviceAddress.orEmpty()
            if (expectedAddress.isNotBlank() && currentAddress.isNotBlank() &&
                !currentAddress.equals(expectedAddress, ignoreCase = true)) {
                showInlineError(ModuleStrings.resolve(ctx, "rename_target_changed"))
                return@setPositiveAction
            }
            val code = try {
                if (current == null || current.sessionId <= 0 || expectedAddress.isBlank()) {
                    me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY
                } else c.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedRenameEdit(
                    expectedAddress, current.sessionId, name).encode())
            } catch (t: Throwable) {
                log("setDeviceName: ${t.message}")
                -1
            }
            val connected = try {
                c.isConnected
            } catch (_: Throwable) {
                false
            }
            Toast.makeText(
                ctx,
                when {
                    code == 0 && connected -> RenameOfflineNotice.message(true, false, name)
                    code == 0 -> {
                        val multi = try {
                            c.isMultiDeviceEnabled
                        } catch (_: Throwable) {
                            // 读不到就按默认（双设备开）处理，避免承诺一次不会发生的写入。
                            true
                        }
                        RenameOfflineNotice.message(false, multi, name)
                    }
                    code == -3 -> ModuleStrings.resolve(ctx, "inject_rename_invalid")
                    else -> ModuleStrings.resolve(ctx, "inject_rename_failed", code)
                },
                Toast.LENGTH_SHORT
            ).show()
            if (code == 0) hpDlg.dismiss()
            host.refresh(screen)
        }
        if (!wired) {
            hpDlg.dismiss()
            Toast.makeText(ctx, UiCopy.failure(ctx, -1), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Find charging case speaker via Find My BLE (AirGuard / SEEMOO protocol).
     * Nearby only — not iCloud map tracking.
     */
    fun showFindCase(ctx: Context) {
        val c = host.controlOrRetry(ctx) { showFindCase(ctx) } ?: return
        val caseOk = try {
            c.isCaseConnected
        } catch (_: Throwable) {
            false
        }
        if (!caseOk) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "inject_case_features_unavailable"), Toast.LENGTH_LONG).show()
            return
        }
        val code = try {
            c.playCaseFindSound()
        } catch (t: Throwable) {
            log("playCaseFindSound: ${t.message}")
            -1
        }
        if (code != 0) {
            val msg = when (code) {
                -7 -> ModuleStrings.resolve(ctx, "inject_case_features_unavailable")
                -1 -> ModuleStrings.resolve(ctx, "inject_case_not_connected")
                else -> ModuleStrings.resolve(ctx, "inject_find_case_failed", code)
            }
            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            return
        }
        val dlg = HpDialogBuilder.of(ctx)
            .setTitle(ModuleStrings.resolve(ctx, "dlg_find_case_experimental_title"))
            .setMessage(ModuleStrings.resolve(ctx, "dlg_find_case_body"))
            .setPositiveButton(ModuleStrings.resolve(ctx, "btn_stop_play")) { d, _ ->
                try {
                    c.stopCaseFindSound()
                } catch (_: Throwable) {
                }
                d.dismiss()
            }
            .setOnDismissListener {
                try {
                    c.stopCaseFindSound()
                } catch (_: Throwable) {
                }
            }
            .setCancelable(true)
            .create()
        host.showDialog(dlg)
        // 这里原本挂着一个每 500ms 自投递、体内只有一个空 try 的轮询（注释写着
        // "Poll status message from service for a bit"，但 AIDL 根本没有 getStatus）——
        // 弹窗开着时白跑最多 40 拍。查找进度由 FindMyCaseSound 的 statusCallback 主动推，
        // 不需要轮询。
        Toast.makeText(ctx, ModuleStrings.resolve(ctx, "inject_finding_case"), Toast.LENGTH_SHORT).show()
    }

    /** Native dialogs only; audio is silent until the target AirPods route is confirmed. */
    fun showFindAirPods(ctx: Context) {
        val c = host.controlOrRetry(ctx) { showFindAirPods(ctx) } ?: return
        val expectedSession = host.controlSession()
        val expectedPhysical = try {
            NativeUiSnapshotTransaction.read(c)
        } catch (_: NativeUiSnapshotTransaction.Unsupported) {
            null // Only a proven absent transaction keeps the legacy address/UI-session contract.
        } catch (_: Throwable) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "toast_find_unavailable"), Toast.LENGTH_SHORT).show()
            return
        }
        if (expectedSession.second.isBlank() || (expectedPhysical != null &&
                (!expectedPhysical.connected || expectedPhysical.sessionId <= 0 ||
                    !expectedPhysical.deviceAddress.equals(expectedSession.second, true)))) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "inject_find_target_unknown"), Toast.LENGTH_SHORT).show()
            return
        }
        val picker = HpDialogBuilder.of(ctx)
            .setTitle(ModuleStrings.resolve(ctx, "dlg_find_airpods_title"))
            .setItems(arrayOf<CharSequence>(
                ModuleStrings.resolve(ctx, "app_battery_left"),
                ModuleStrings.resolve(ctx, "app_battery_right")
            )) { _, which ->
                if (which in 0..1) confirmFindAirPod(ctx, which == 0, c, expectedSession, expectedPhysical?.sessionId)
            }
            .setNegativeButton(ModuleStrings.resolve(ctx, "btn_cancel"), null).create()
        host.showDialog(picker)
    }

    private fun confirmFindAirPod(
        ctx: Context, left: Boolean, expectedControl: IAirPodsControl, expectedSession: Pair<Long, String>,
        expectedPhysicalSession: Long?
    ) {
        if (host.control !== expectedControl || host.controlSession() != expectedSession) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "toast_find_unavailable"), Toast.LENGTH_SHORT).show()
            return
        }
        val confirmation = HpDialogBuilder.of(ctx)
            .setTitle(ModuleStrings.resolve(ctx, if (left) "dlg_find_side_left" else "dlg_find_side_right"))
            .setMessage(ModuleStrings.resolve(ctx, "dlg_find_tone_body"))
            .setPositiveButton(ModuleStrings.resolve(ctx, "btn_find_play")) { _, _ ->
                startNativeFind(ctx, left, expectedControl, expectedSession, expectedPhysicalSession)
            }
            .setNegativeButton(ModuleStrings.resolve(ctx, "btn_cancel"), null).create()
        host.showDialog(confirmation)
    }

    private fun startNativeFind(
        ctx: Context, left: Boolean, expectedControl: IAirPodsControl, expectedSession: Pair<Long, String>,
        expectedPhysicalSession: Long?
    ) {
        val c = host.control ?: run {
            Toast.makeText(ctx, UiCopy.controlDisconnected(ctx), Toast.LENGTH_SHORT).show()
            log("find tone: control 为空，提示后返回")
            return
        }
        if (c !== expectedControl || host.controlSession() != expectedSession) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "toast_find_unavailable"), Toast.LENGTH_SHORT).show()
            return
        }
        val address = expectedSession.second
        val physical = runCatching { NativeUiSnapshotTransaction.read(c) }.getOrNull()
        if (expectedPhysicalSession != null && (physical == null || !physical.connected ||
                physical.sessionId != expectedPhysicalSession || !physical.deviceAddress.equals(address, true))) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "toast_find_unavailable"), Toast.LENGTH_SHORT).show()
            return
        }
        // Only a current confirmation may replace the current dialog/player.
        host.closeOpenNative()
        stopNativeFind()
        if (me.hyperpods.bridge.backend.FindWearSafety.callActive(physical)) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "find_call_blocked"), Toast.LENGTH_LONG).show()
            return
        }
        if (me.hyperpods.bridge.backend.FindWearSafety.isWorn(physical, address, physical?.sessionId,
                left, android.os.SystemClock.elapsedRealtime())) {
            Toast.makeText(ctx, ModuleStrings.resolve(ctx, "find_worn_blocked"), Toast.LENGTH_LONG).show()
            return
        }
        val startPlayer = {
            AudioPlayer.playFindMyToneSession(ctx.applicationContext, address, if (left) 1f else 0f, if (left) 0f else 1f) {
                physical == null || me.hyperpods.bridge.backend.FindWearSafety.mayUnmute(
                    NativeUiSnapshotTransaction.read(c), address, physical.sessionId, left, android.os.SystemClock.elapsedRealtime())
            }
        }
        val immediateToken = startPlayer()
        val session = findSession
        val failReason = AudioPlayer.lastFailureReason
        if (failReason != AudioPlayer.FAILURE_COMMUNICATION_ACTIVE &&
            failReason != AudioPlayer.FAILURE_COMMUNICATION_UNAVAILABLE) {
            findRouteLease = physical?.let { FindRouteHandle.acquire(c, address, it.sessionId) }
        }
        val awaitingRoute = immediateToken == null && findRouteLease != null
        if (immediateToken == null && !awaitingRoute) {
            stopNativeFind()
            Toast.makeText(ctx, ModuleStrings.resolve(ctx,
                when (failReason) {
                    AudioPlayer.FAILURE_COMMUNICATION_ACTIVE -> "find_call_blocked"
                    AudioPlayer.FAILURE_COMMUNICATION_UNAVAILABLE -> "find_audio_state_unavailable"
                    else -> "toast_find_unavailable"
                }), Toast.LENGTH_SHORT).show()
            return
        }
        findPlaybackToken = immediateToken
        var activeToken = immediateToken
        val routeDeadline = android.os.SystemClock.uptimeMillis() + 2_500L
        val deadline = android.os.SystemClock.uptimeMillis() + 30_000L
        // 用户主动点「停止」与"路由没确认被自动停掉"在 UI 上是两件事，前者不该弹解释。
        var userStopped = false
        val dialog = HpDialogBuilder.of(ctx)
            .setTitle(ModuleStrings.resolve(ctx, if (left) "dlg_find_side_left" else "dlg_find_side_right"))
            .setMessage(ModuleStrings.resolve(ctx, "dlg_find_route_confirm_body"))
            .setPositiveButton(ModuleStrings.resolve(ctx, "btn_stop_play")) { d, _ ->
                userStopped = true
                d.dismiss()
            }
            .setOnDismissListener { if (findSession == session) stopNativeFind() }
            .setCancelable(true).create()
        try { host.showDialog(dialog) } catch (t: Throwable) { stopNativeFind(); throw t }
        val poll = object : Runnable {
            override fun run() {
                // 自循环跑在设置主线程：一抛就是闪退，而且铃声会一直响到 30 秒截止。失败就停播、关窗。
                try {
                    tick()
                } catch (t: Throwable) {
                    log("find poll failed: ${t.javaClass.simpleName} ${t.message}")
                    runCatching { stopNativeFind() }
                    runCatching { dialog.dismiss() }
                }
            }

            private fun tick() {
                if (findSession != session) return
                val connected = runCatching { c.isConnected && c.connectedDeviceAddress == address }.getOrDefault(false)
                val current = runCatching { NativeUiSnapshotTransaction.read(c) }.getOrNull()
                val changed = physical != null && current?.sessionId != physical.sessionId
                val worn = me.hyperpods.bridge.backend.FindWearSafety.isWorn(current, address,
                    physical?.sessionId, left, android.os.SystemClock.elapsedRealtime())
                val now = android.os.SystemClock.uptimeMillis()
                val call = me.hyperpods.bridge.backend.FindWearSafety.callActive(current)
                if (!connected || changed || worn || call || now >= deadline) {
                    if (!userStopped) {
                        when {
                            call -> Toast.makeText(ctx, ModuleStrings.resolve(ctx, "find_call_blocked"), Toast.LENGTH_LONG).show()
                            worn -> Toast.makeText(ctx, ModuleStrings.resolve(ctx, "find_worn_blocked"), Toast.LENGTH_LONG).show()
                            changed -> Toast.makeText(ctx, UiCopy.controlDisconnected(ctx), Toast.LENGTH_SHORT).show()
                            !connected -> Toast.makeText(ctx, UiCopy.controlDisconnected(ctx), Toast.LENGTH_SHORT).show()
                        }
                    }
                    stopNativeFind()
                    runCatching { dialog.dismiss() }
                    return
                }
                if (activeToken == null) {
                    // Another window may have taken over while we waited for the audio device.
                    if (findRouteLease?.renew() != true) {
                        stopNativeFind()
                        dialog.dismiss()
                        return
                    }
                    val token = startPlayer()
                    if (token != null) {
                        activeToken = token
                        findPlaybackToken = token
                    } else if (AudioPlayer.lastFailureReason == AudioPlayer.FAILURE_COMMUNICATION_ACTIVE ||
                        AudioPlayer.lastFailureReason == AudioPlayer.FAILURE_COMMUNICATION_UNAVAILABLE ||
                        now >= routeDeadline) {
                        if (!userStopped) {
                            Toast.makeText(ctx, ModuleStrings.resolve(ctx,
                                when (AudioPlayer.lastFailureReason) {
                                    AudioPlayer.FAILURE_COMMUNICATION_ACTIVE -> "find_call_blocked"
                                    AudioPlayer.FAILURE_COMMUNICATION_UNAVAILABLE -> "find_audio_state_unavailable"
                                    else -> "toast_find_unavailable"
                                }), Toast.LENGTH_SHORT).show()
                        }
                        stopNativeFind()
                        runCatching { dialog.dismiss() }
                        return
                    }
                    postDelayed(this, 150L)
                    return
                }
                if (!AudioPlayer.isPlayingSession(activeToken!!)) {
                    // 自动结束要说一句：原先这里只是关掉弹窗，用户听到的是"点了查找，没声音也没提示"。
                    if (!userStopped && now < deadline) {
                        Toast.makeText(
                            ctx,
                            ModuleStrings.resolve(ctx,
                                when (AudioPlayer.lastFailureReason) {
                                    AudioPlayer.FAILURE_COMMUNICATION_ACTIVE -> "find_call_blocked"
                                    AudioPlayer.FAILURE_COMMUNICATION_UNAVAILABLE -> "find_audio_state_unavailable"
                                    else -> "find_route_lost"
                                }),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    stopNativeFind()
                    runCatching { dialog.dismiss() }
                    return
                }
                postDelayed(this, 200L)
            }
        }
        postDelayed(poll, 200L)
    }
}
