package me.hyperpods.bridge.ui

import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.backend.SharedSettingUi
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.CapabilityGate
import java.util.concurrent.CopyOnWriteArrayList

/**
 * App 界面 ↔ AIDL 服务之间的**唯一出口**。
 *
 * 行的视图不认识 [IAirPodsControl]：它们只认 feature 名，读写都从这里过。
 * service 的绑定/解绑仍然只发生在 MainActivity（那里才有生命周期），
 * 绑定成功就 [attach]，断开就 [attach](null)。
 *
 * 为什么要这样一个中转：页面上有 40+ 行，如果每行都自己拿着 Binder 引用去 try/catch，
 * 断连时的行为会到处不一样。集中在一处后，规则收敛成两条 ——
 *   · **值读取**（电量 / 开关状态…）共享设置只认本次会话的读取状态；缺失值保持未知；
 *   · **能力判定与写入**必须有「服务在 + 耳机连着」两个前提，否则一律 false / -1
 *     （见 [supportsCapability] / [isModelKnown] / [write]）—— 只靠行级置灰挡不住延迟写和动态页。
 */
object HpControlBus {
    private val sessionMetadataLock = Any()
    private val notificationLock = Any()
    // 惰性且可空：单测（无 Looper）只要不碰"合并扇出"就不该被迫创建 Handler。
    private var handlerRef: android.os.Handler? = null
    private val handler: android.os.Handler
        get() = synchronized(notificationLock) {
            handlerRef ?: android.os.Handler(android.os.Looper.getMainLooper()).also { handlerRef = it }
        }
    private var pendingMode: Int? = null
    private var requestedAt = 0L
    private var sessionGeneration = 0L
    private var sessionObservationRevision = 0L
    private var committedSessionObservationRevision = 0L
    private var lastSession = ""
    @Volatile private var settingsSnapshot: ControlUiSnapshot? = null
    private var observedSnapshot: ControlUiSnapshot? = null
    private data class Presentation(val owner: IAirPodsControl, val generation: Long, val snapshot: ControlUiSnapshot)
    private val presentation = ThreadLocal<Presentation>()
    private var settingsReadRevision = 0L
    private val settingsOrder = me.hyperpods.bridge.backend.ControlSnapshotOrder()
    private var physicalSessionId = 0L
    @Volatile private var presentationModel = ""
    private var presentationAddress = ""
    private val modeFeedback = ModeRequestFeedback()
    private val modeOperations = ModeOperationFeedback()
    private val strengthFeedback = AdaptiveStrengthFeedback()
    private val expireSelection = Runnable {
        synchronized(sessionMetadataLock) { pendingMode = null }
        notifyChanged()
    }
    private val expireStrength = Runnable { notifyChanged() }
    private val coalescer = NotifyCoalescer()
    private val coalescedNotify = Runnable {
        // A worker can promote a delayed task just as the main thread starts it.
        // Retire any queued copy before painting; events during the paint may queue the next one.
        cancelCoalesced()
        fanOut()
    }

    internal fun invalidateSession() {
        synchronized(sessionMetadataLock) {
            committedSessionObservationRevision = ++sessionObservationRevision
            sessionGeneration++
            clearSessionFeedbackLocked()
        }
    }

    internal fun sessionToken(): Pair<Long, String> {
        if (mainDisplayRead()) return synchronized(sessionMetadataLock) { sessionGeneration to lastSession }
        // Binder reads stay outside the metadata lock. A worker may be delayed here while the
        // main thread observes a newer session. A committed observation (even an unchanged
        // address) retires earlier reads; a pending read cannot hide a completed observation.
        val (capturedApi, capturedRevision) = synchronized(sessionMetadataLock) {
            api to ++sessionObservationRevision
        }
        val session = runCatching {
            if (capturedApi?.isConnected == true) capturedApi.connectedDeviceAddress.orEmpty() else ""
        }.getOrDefault("")
        synchronized(sessionMetadataLock) {
            if (api !== capturedApi || capturedRevision <= committedSessionObservationRevision) {
                return sessionGeneration to lastSession
            }
            committedSessionObservationRevision = capturedRevision
            if (lastSession != session) {
                lastSession = session
                physicalSessionId = 0L
                sessionGeneration++
                clearSessionFeedbackLocked()
            }
            return sessionGeneration to session
        }
    }

    private fun clearSessionFeedbackLocked() {
        invalidateConnectionRead()
        settingsSnapshot = null
        observedSnapshot = null
        settingsReadRevision++
        allowOffSnapshot = null
        modeFeedback.clear()
        modeOperations.clear()
        if (strengthFeedback.isPending) handler.removeCallbacks(expireStrength)
        strengthFeedback.clear()
        if (pendingMode != null) handler.removeCallbacks(expireSelection)
        pendingMode = null
    }

    internal fun displayedNoiseMode(): Int? {
        if (presentationSnapshot() == null) sessionToken()
        modeOperations.observe(presentationSnapshot() ?: settingsSnapshot, android.os.SystemClock.uptimeMillis())?.let { return it.mode }
        val reported = read(-1) { it.noiseMode }
        val failed = me.hyperpods.bridge.ListeningModePresentation.requestFailed(read("") { it.statusMessage })
        val (pending, requested) = synchronized(sessionMetadataLock) {
            if (pendingMode == reported || failed) {
                if (pendingMode != null) handler.removeCallbacks(expireSelection)
                pendingMode = null
            }
            pendingMode to requestedAt
        }
        return me.hyperpods.bridge.ListeningModePresentation.display(
            isConnected, reported, pending, requested, android.os.SystemClock.uptimeMillis()
        )
    }

    internal fun displayedNoiseModePending(): Boolean {
        if (presentationSnapshot() == null) sessionToken()
        val now = android.os.SystemClock.uptimeMillis()
        modeOperations.observe(presentationSnapshot() ?: settingsSnapshot, now)?.let { return it.pending }
        val displayed = displayedNoiseMode()
        val (pending, requested) = synchronized(sessionMetadataLock) { pendingMode to requestedAt }
        return pending != null && displayed == pending &&
            now - requested in 0 until me.hyperpods.bridge.ListeningModePresentation.GRACE_MS
    }

    internal fun selectNoiseMode(mode: Int): Int {
        val expectedSession = sessionToken()
        val (owner, target) = synchronized(sessionMetadataLock) {
            if (expectedSession != (sessionGeneration to lastSession)) return -1
            val snapshot = settingsSnapshot?.takeIf {
                it.connected && it.sessionId > 0 && it.deviceAddress == expectedSession.second
            } ?: return -1
            (api ?: return -1) to snapshot
        }
        val edit = me.hyperpods.bridge.backend.ScopedNoiseModeEdit(target.deviceAddress, target.sessionId, mode)
        synchronized(sessionMetadataLock) {
            if (api !== owner || expectedSession != (sessionGeneration to lastSession)) return -1
            modeOperations.begin(target, edit.token, mode, android.os.SystemClock.uptimeMillis())
            // A read begun before this gesture cannot publish the old operation afterward.
            settingsReadRevision++
        }
        val code = write {
            if (it !== owner) -1
            else it.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedNoiseModeEditCodec.encode(
                edit))
        }
        modeOperations.complete(edit.token, code == 0)
        synchronized(sessionMetadataLock) {
            if (api !== owner || expectedSession != (sessionGeneration to lastSession))
                return if (code == 0) me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY else code
            handler.removeCallbacks(expireSelection)
            pendingMode = if (code == 0) mode else null
            if (me.hyperpods.bridge.backend.SharedModeOperation.from(target) == null)
                modeFeedback.requested(mode, accepted = code == 0)
            else modeFeedback.clear()
            requestedAt = android.os.SystemClock.uptimeMillis()
            if (code == 0) handler.postDelayed(expireSelection, me.hyperpods.bridge.ListeningModePresentation.GRACE_MS)
        }
        notifyChanged()
        return code
    }

    internal fun takeModeFailure() = modeOperations.takeFailure() ?: modeFeedback.takeFailure()
    internal fun clearModeFeedback() { modeFeedback.clear(); modeOperations.clear() }
    internal fun displayedNoiseModeFailure() = ModeOperationFeedback.currentFailure(presentationSnapshot() ?: settingsSnapshot)

    internal fun displayedAdaptiveStrength(): AdaptiveStrengthFeedback.Display {
        if (presentationSnapshot() == null) sessionToken()
        return adaptiveStrengthDisplay(presentationSnapshot() ?: settingsSnapshot)
    }

    internal fun adaptiveStrengthObservation(): AdaptiveStrengthObservation {
        if (presentationSnapshot() == null) sessionToken()
        val snapshot = presentationSnapshot() ?: settingsSnapshot
        return AdaptiveStrengthObservation(adaptiveStrengthDisplay(snapshot).value,
            snapshot?.capturedAtElapsedMs ?: 0L)
    }

    private fun adaptiveStrengthDisplay(snapshot: ControlUiSnapshot?): AdaptiveStrengthFeedback.Display {
        // The service owns accepted edits from every entry. A process-local target must
        // not conceal a newer native/notification request, failure or physical observation.
        me.hyperpods.bridge.backend.CurrentAdaptiveStrength.from(snapshot)?.let { shared ->
            val resolved = shared.value ?: me.hyperpods.bridge.backend.CurrentAdaptiveStrength.editorValue(snapshot)
            return AdaptiveStrengthFeedback.Display(resolved ?: -1, shared.confirmed, when {
                resolved == null -> AdaptiveStrengthFeedback.Phase.UNKNOWN
                shared.requested -> AdaptiveStrengthFeedback.Phase.PENDING
                shared.value == null -> AdaptiveStrengthFeedback.Phase.EDITOR
                else -> AdaptiveStrengthFeedback.Phase.REPORTED
            })
        }
        // Older snapshots have no shared-operation metadata; retain their local contract.
        val legacy = strengthFeedback.display(read(50) { it.adaptiveAncStrength },
            android.os.SystemClock.elapsedRealtime())
        if (legacy.phase != AdaptiveStrengthFeedback.Phase.UNKNOWN) return legacy
        val initial = me.hyperpods.bridge.backend.CurrentAdaptiveStrength.editorValue(snapshot) ?: return legacy
        return legacy.copy(value = initial, phase = AdaptiveStrengthFeedback.Phase.EDITOR)
    }

    internal fun selectAdaptiveStrength(value: Int, expectedSession: Pair<Long, String> = sessionToken()): Int {
        val before = displayedAdaptiveStrength()
        // Capture the UI's physical scope under the same lock as its queue generation. Live
        // connected/address getters cannot distinguish a reconnect to the same earphones.
        val (owner, target, request) = synchronized(sessionMetadataLock) {
            if (expectedSession != (sessionGeneration to lastSession)) return -1
            val snapshot = settingsSnapshot?.takeIf {
                it.connected && it.sessionId > 0 && it.deviceAddress == expectedSession.second
            } ?: return -1
            Triple(api ?: return -1, snapshot,
                strengthFeedback.begin(value, before.value, android.os.SystemClock.elapsedRealtime()))
        }
        val code = write {
            if (it !== owner) -1
            else it.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedStrengthEditCodec.encode(
                me.hyperpods.bridge.backend.ScopedStrengthEdit(target.deviceAddress, target.sessionId, value)))
        }
        if (code != 0) strengthFeedback.rejected(request)
        handler.removeCallbacks(expireStrength)
        if (strengthFeedback.isPending) handler.postDelayed(expireStrength, AdaptiveStrengthFeedback.CONFIRM_MS)
        notifyChanged()
        return code
    }

    /** Only the App's correlated, same-UID state message supplies physical strength observations. */
    internal fun acceptAdaptiveStrengthReport(report: me.hyperpods.bridge.protocol.AdaptiveStrengthReadback) {
        sessionToken()
        if (strengthFeedback.observe(report)) {
            if (!strengthFeedback.isPending) handler.removeCallbacks(expireStrength)
            notifyChanged()
        }
    }

    @Volatile
    var api: IAirPodsControl? = null
        private set

    /** 需要跟着服务状态刷新自己的视图。 */
    interface Client {
        fun onHpStateChanged()
    }

    private val clients = CopyOnWriteArrayList<Client>()

    val isBound: Boolean get() = api != null

    private val connectedCache = ConnectedReadCache()
    private var connectionReadRevision = 0L
    private var committedConnectionReadRevision = 0L

    /** A coalesced service event must be read before its subsequent per-row fan-out. */
    internal fun invalidateConnectionRead() = synchronized(sessionMetadataLock) {
        committedConnectionReadRevision = ++connectionReadRevision
        connectedCache.invalidate()
    }

    /** allow_off 三态快照：true=允许关闭 / false=确认不允许 / null=读不到。 */
    @Volatile private var allowOffSnapshot: Boolean? = null

    /** 单调时钟。单测可替换：JVM 单测里直接调 `SystemClock` 会抛 not-mocked。 */
    internal var monotonicMs: () -> Long = {
        runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)
    }

    /**
     * 服务在且耳机连着。
     *
     * **短缓存**：一次刷新后的扇出里，每个可见行都会问它（40+ 行 = 40+ 次同步 Binder）。
     * 只缓存界面可用性；[write] / [connectedApi] 照旧读实时值。
     */
    val isConnected: Boolean
        get() {
            presentationSnapshot()?.let { return it.connected }
            if (mainDisplayRead()) return observedSnapshot?.connected == true
            val now = monotonicMs()
            val (owner, revision) = synchronized(sessionMetadataLock) {
                connectedCache.hit(now)?.let { return it }
                api to ++connectionReadRevision
            }
            // Binder must not hold the metadata lock while another thread replaces the binding.
            val fresh = runCatching { owner?.isConnected == true }.getOrDefault(false)
            val completedAt = monotonicMs()
            return synchronized(sessionMetadataLock) {
                // Only a completed read or invalidation retires earlier results, not a pending read.
                if (api !== owner || revision <= committedConnectionReadRevision) {
                    connectedCache.hit(completedAt) ?: false
                } else {
                    committedConnectionReadRevision = revision
                    connectedCache.store(now, fresh)
                    fresh
                }
            }
        }

    /** 充电盒在旁边（盒相关的行要靠它决定是否可用）。 */
    val isCaseConnected: Boolean get() = presentationSnapshot()?.let {
        it.connected && it.booleanValues["case_connected"] == true
    } ?: read(false) { it.isCaseConnected }

    /** One synchronous paint shares an accepted capture. Commands still use live session checks. */
    internal fun withPresentation(block: () -> Unit) {
        val previous = presentation.get()
        if (presentation.get() != null && presentationSnapshot() != null) { block(); return }
        val frame = synchronized(sessionMetadataLock) {
            val owner = api
            val snapshot = observedSnapshot
            if (owner != null && snapshot != null) Presentation(owner, sessionGeneration, snapshot) else null
        }
        if (frame == null) { block(); return }
        presentation.set(frame)
        try { block() } finally {
            if (previous == null) presentation.remove() else presentation.set(previous)
        }
    }

    internal fun presentationSnapshot(owner: IAirPodsControl? = api): ControlUiSnapshot? {
        val frame = presentation.get() ?: return if (mainDisplayRead() && owner === api) observedSnapshot else null
        return synchronized(sessionMetadataLock) {
            frame.snapshot.takeIf { frame.owner === owner && api === owner && frame.generation == sessionGeneration }
        }
    }

    /** A missing field stays unknown within a paint; only legacy/unscoped reads use live getters. */
    internal fun <T> readForDisplay(fallback: T, snapshot: (ControlUiSnapshot) -> T,
        live: (IAirPodsControl) -> T): T {
        val frame = presentationSnapshot()
        return if (frame != null) snapshot(frame) else read(fallback, live)
    }

    internal fun displayedTransparency() = readForDisplay(true,
        { AirPodsModels.of(it.textValues[ControlUiSnapshot.MODEL_NUMBER].orEmpty()).transparency }) {
        AirPodsModels.of(it.modelNumber.orEmpty()).transparency
    }

    internal fun displayedFirmware() = readForDisplay("",
        { it.textValues[ControlUiSnapshot.FIRMWARE].orEmpty() }) { it.firmwareVersion.orEmpty() }

    // In-memory preview controls have no transport. Bound Android services always use
    // the reader, including local Stubs whose getters otherwise run on the UI thread.
    @Volatile private var liveBinding = false
    private fun mainDisplayRead() = liveBinding && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
    private val stateReader = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "HpStateReader").apply { isDaemon = true }
    }
    private val waitingPaints = linkedMapOf<Any, () -> Unit>()
    private var readTicket = 0L
    private var activeRead: Long? = null

    /**
     * allow_off 三态快照（由 [observeNow] 每次状态变化刷新）。
     *
     * 为什么不让绘制路径自己读：扇出时每个可见行都会重建，直接读会额外打 Binder；而且
     * 读失败被折成 false 会在冷启动那一瞬少一格（OI-K173/K174）。绘制路径只读快照即可。
     */
    fun allowOffOrNull(): Boolean? {
        val frame = presentationSnapshot() ?: return allowOffSnapshot
        return SharedSettingUi.from(frame, "allow_off").takeIf { it.settled }?.confirmedBoolean()
    }

    @JvmOverloads
    fun attach(next: IAirPodsControl?, live: Boolean = false) {
        liveBinding = live && next != null
        waitingPaints.clear()
        activeRead = null
        readTicket++
        synchronized(sessionMetadataLock) {
            invalidateConnectionRead()
            if (api !== next) {
                settingsOrder.clear()
                committedSessionObservationRevision = ++sessionObservationRevision
                sessionGeneration++
                clearSessionFeedbackLocked()
                allowOffSnapshot = null
                presentationModel = ""
                presentationAddress = ""
                physicalSessionId = 0L
            }
            api = next
        }
        notifyChanged()
    }

    fun register(client: Client) {
        if (!clients.contains(client)) clients.add(client)
    }

    fun unregister(client: Client) {
        clients.remove(client)
    }

    /** 状态有变（服务回调 / 自己写完）时广播一次。单个视图抛异常不连累其他视图。 */
    fun notifyChanged() {
        if (mainDisplayRead()) {
            refreshBound(this) { scheduleNotify(immediate = true) }
            return
        }
        observeNow()
        // 扇出必须在主线程：`onHpStateChanged` 里全是 setTextColor / invalidate / layout 参数。
        // 而写路径自己也会 notifyChanged（例如强度拖动的写队列跑在 worker 线程上）——
        // 在 worker 上直接扇出会抛 CalledFromWrongThreadException，被这里 runCatching 吞掉，
        // 结果是那次写入的界面刷新整段丢失、且完全静默（拖动时每 200ms 丢一次）。
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            cancelCoalesced()
            fanOut()
        } else {
            scheduleNotify(immediate = true)
        }
    }

    /**
     * 合并版：状态广播 / 页面刷新这类**成串**的调用方用它。
     *
     * 观察（模式失败反馈 & allow_off 校正）必须同步做 —— 调用方紧接着就会 `takeModeFailure()`
     * 去弹提示，延后就会丢；只有昂贵的"逐行重读"扇出被推迟到一个短窗口里，一次性做完。
     */
    fun notifyChangedSoon() {
        if (mainDisplayRead()) {
            refreshBound(this) { scheduleNotify(immediate = false) }
            return
        }
        observeNow()
        scheduleNotify(immediate = false)
    }

    // Main-thread requests share one in-flight capture and at most one follow-up.
    // A newer request invalidates the previous read without losing other visible windows.
    internal fun refreshBound(client: Any, paint: () -> Unit) {
        waitingPaints[client] = paint
        readTicket++
        if (activeRead == null) readBoundState()
    }

    // The legacy getter is a read-only fallback, not a writable session. A failed query or
    // contradictory pair is a local observation failure, never a new AIDL status code.
    private fun unreadConnection() = ControlUiSnapshot(0, monotonicMs(), "", false, LinkStateReadPolicy.UNKNOWN)

    internal fun legacyConnection(owner: IAirPodsControl): ControlUiSnapshot = runCatching {
        val online = owner.isConnected
        val code = owner.linkState
        if (code !in 0..2 || online != (code == 0)) return@runCatching unreadConnection()
        ControlUiSnapshot(0, monotonicMs(), if (online) owner.connectedDeviceAddress.orEmpty() else "",
            online, code, textValues = mapOf("model_number" to owner.modelNumber.orEmpty()))
    }.getOrElse { unreadConnection() }

    private fun readBoundState() {
        val owner = api ?: return
        val ticket = readTicket
        val generation = synchronized(sessionMetadataLock) { sessionGeneration }
        activeRead = ticket
        stateReader.execute {
            val snapshot = runCatching {
                val bundle = owner.uiSnapshot
                if (bundle == null) legacyConnection(owner) else ControlUiSnapshotCodec.decode(bundle)
            }.getOrElse { unreadConnection() }
            handler.post {
                if (activeRead != ticket) return@post
                activeRead = null
                if (ticket != readTicket || api !== owner || generation != sessionGeneration) {
                    if (waitingPaints.isNotEmpty()) readBoundState()
                    return@post
                }
                synchronized(sessionMetadataLock) {
                    // Keep the ordering watermark on a failed read, but revoke the stale display.
                    val failedRead = snapshot.version == null && snapshot.linkState == LinkStateReadPolicy.UNKNOWN
                    if (failedRead || settingsOrder.accept(snapshot.version)) {
                        val address = snapshot.takeIf { it.connected }?.deviceAddress.orEmpty()
                        committedSessionObservationRevision = ++sessionObservationRevision
                        if (lastSession != address) {
                            lastSession = address
                            physicalSessionId = 0L
                            sessionGeneration++
                            clearSessionFeedbackLocked()
                        }
                        settingsReadRevision++
                        installSnapshot(snapshot)
                    }
                }
                val paints = waitingPaints.values.toList()
                waitingPaints.clear()
                updateFeedback()
                withPresentation { paints.forEach { it() } }
                scheduleNotify(immediate = false)
            }
        }
    }

    private fun scheduleNotify(immediate: Boolean) = synchronized(notificationLock) {
        if (coalescer.request(immediate)) {
            handler.removeCallbacks(coalescedNotify)
            handler.postDelayed(coalescedNotify, if (immediate) 0L else NotifyCoalescer.WINDOW_MS)
        }
    }

    private fun observeNow() {
        sessionToken()
        // 三态：只有设备**确认不允许**才把待写的 OFF 清掉；读不到（null）保持原判断（不清）。
        observeSettings()
        updateFeedback()
    }

    private fun updateFeedback() {
        if (modeOperations.observe(settingsSnapshot, android.os.SystemClock.uptimeMillis()) == null) {
            if (liveBinding) modeFeedback.observe(settingsSnapshot?.connected == true,
                settingsSnapshot?.intValues?.get("noise_mode") ?: -1, settingsSnapshot?.textValues?.get("status").orEmpty())
            else modeFeedback.observe(isConnected, read(-1) { it.noiseMode }, read("") { it.statusMessage })
        } else modeFeedback.clear()
        // Observation may run inside an older paint. Publish from the new accepted state.
        val allowOff = SharedSettingUi.from(settingsSnapshot, "allow_off").takeIf { it.settled }?.confirmedBoolean()
        allowOffSnapshot = allowOff
        if (allowOff == false) {
            synchronized(sessionMetadataLock) {
                if (pendingMode == me.hyperpods.bridge.NoiseMode.OFF) {
                    handler.removeCallbacks(expireSelection)
                    pendingMode = null
                }
            }
        }
    }

    /** One immutable read per update. Late Binder results cannot replace a newer observation. */
    private fun observeSettings() {
        val owner: IAirPodsControl
        val revision: Long
        val generation: Long
        synchronized(sessionMetadataLock) {
            owner = api ?: return
            revision = ++settingsReadRevision
            generation = sessionGeneration
        }
        val snapshot = runCatching { owner.uiSnapshot?.let(ControlUiSnapshotCodec::decode) }.getOrNull()
        synchronized(sessionMetadataLock) {
            if (api !== owner || revision != settingsReadRevision || generation != sessionGeneration) return
            if (snapshot != null && !settingsOrder.accept(snapshot.version)) return
            installSnapshot(snapshot)
        }
    }

    private fun installSnapshot(snapshot: ControlUiSnapshot?) {
        if (snapshot != null && snapshot.connected && snapshot.sessionId > 0 &&
            snapshot.deviceAddress.isNotBlank() && snapshot.deviceAddress.equals(lastSession, true)) {
            if (physicalSessionId != 0L && physicalSessionId != snapshot.sessionId) {
                sessionGeneration++
                clearSessionFeedbackLocked()
            }
            physicalSessionId = snapshot.sessionId
            settingsSnapshot = snapshot
            val model = snapshot.textValues["model_number"].orEmpty()
            if (presentationAddress != snapshot.deviceAddress) presentationModel = ""
            presentationAddress = snapshot.deviceAddress
            if (AirPodsModels.isKnown(model)) presentationModel = model
        } else {
            settingsSnapshot = null
            if (snapshot?.deviceAddress?.isNotBlank() == true &&
                !snapshot.deviceAddress.equals(presentationAddress, true)) {
                presentationModel = ""
                presentationAddress = snapshot.deviceAddress
            }
        }
        observedSnapshot = if (snapshot?.connected == true && snapshot.sessionId > 0) settingsSnapshot else snapshot
    }

    internal data class SwitchTarget(val owner: IAirPodsControl, val generation: Long,
        val address: String, val sessionId: Long)

    /** Never call the service on the click path, even to resolve the target. */
    internal fun switchTarget(local: Boolean = false, rendered: Boolean = false): SwitchTarget? =
        synchronized(sessionMetadataLock) {
            val snapshot = (if (rendered) presentationSnapshot() else null)
                ?: (if (local) observedSnapshot else settingsSnapshot) ?: return null
            val address = if (local) {
                val selected = snapshot.textValues["preference_target"] ?: snapshot.deviceAddress
                selected.takeIf { it.isNotBlank() && it.equals(snapshot.textValues["preference_owner"], true) }
                    ?: return null
            } else snapshot.deviceAddress.takeIf { snapshot.connected && snapshot.sessionId > 0 } ?: return null
            SwitchTarget(api ?: return null, sessionGeneration, address, snapshot.sessionId)
        }

    private val switchWriter = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "HpSwitchWriter").apply { isDaemon = true }
    }

    // View generations govern feedback only. A queued explicit edit survives the last
    // Activity unbinding, but the original service must still validate its physical scope.
    private data class SwitchKey(val owner: IAirPodsControl, val address: String, val session: Long, val id: String)
    private val latestSwitch = java.util.concurrent.ConcurrentHashMap<SwitchKey, Any>()

    internal fun submitSwitch(target: SwitchTarget, id: String, command: String?, complete: (Int) -> Unit) {
        val key = SwitchKey(target.owner, target.address, target.sessionId, id)
        val ticket = Any()
        latestSwitch[key] = ticket
        fun current() = switchTarget(local = id == "auto_connect") == target
        switchWriter.execute {
            if (latestSwitch[key] !== ticket) return@execute
            val result = runCatching {
                if (command == null) me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY
                else target.owner.setExtendedConfigJson(command)
            }.getOrDefault(-1)
            if (current()) observeSettings()
            handler.post {
                if (latestSwitch.remove(key, ticket) && current()) {
                    complete(result)
                    scheduleNotify(immediate = true)
                }
            }
        }
    }

    internal fun toneEdit() = me.hyperpods.bridge.backend.ScopedToneEdit.from(presentationSnapshot() ?: settingsSnapshot)

    internal fun applyToneEdit(edit: me.hyperpods.bridge.backend.ScopedToneEdit): Int = write { control ->
        control.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedToneEditCodec.encode(edit))
    }

    internal fun eqSnapshot() = me.hyperpods.bridge.backend.SharedEqSnapshot.from(presentationSnapshot() ?: settingsSnapshot)

    /** Feedback only: neither a pending target nor same-session sent history is an edit baseline. */
    internal fun eqAwaitingReadback(): Boolean {
        val frame = presentationSnapshot() ?: settingsSnapshot ?: return false
        if (!frame.connected || frame.sessionId <= 0 || frame.deviceAddress.isBlank()) return false
        return listOf("eq_enabled", "eq_low", "eq_mid", "eq_high").any { id ->
            val value = SharedSettingUi.from(frame, id)
            value.phase == SharedSettingUi.Phase.REQUESTED ||
                (value.recalledApplied && !value.writeFailed && frame.textValues["setting_${id}_accepted_current"] == "true")
        }
    }

    internal fun applyEq(edit: me.hyperpods.bridge.backend.SharedEqEdit): Int = write { control ->
        control.setExtendedConfigJson(me.hyperpods.bridge.backend.SharedEqEditCodec.encode(edit))
    }

    internal fun listeningMaskSnapshot() =
        me.hyperpods.bridge.backend.SharedListeningMaskSnapshot.from(presentationSnapshot() ?: settingsSnapshot)

    internal fun applyListeningMask(edit: me.hyperpods.bridge.backend.SharedListeningMaskEdit): Int = write { control ->
        control.setExtendedConfigJson(me.hyperpods.bridge.backend.SharedListeningMaskEditCodec.encode(edit))
    }

    internal data class ChoiceTarget(val scope: SwitchTarget, val offline: Boolean)

    internal fun choiceTarget(id: String): ChoiceTarget? = synchronized(sessionMetadataLock) {
        val offline = (presentationSnapshot() ?: observedSnapshot)?.connected == false
        if (offline && id !in AppFeature.LOCAL_CHOICES) return null
        ChoiceTarget(switchTarget(local = offline, rendered = true) ?: return null, offline)
    }

    internal fun applyChoice(target: ChoiceTarget?, id: String, index: Int): Int {
        if (target == null || choiceTarget(id) != target) return me.hyperpods.bridge.AirPodsResult.ERR_SUPERSEDED
        val scope = target.scope
        val command = me.hyperpods.bridge.backend.ScopedChoiceEdit(scope.address, scope.sessionId, id, index, target.offline)
        val result = runCatching { scope.owner.setExtendedConfigJson(command.encode()) }.getOrDefault(-1)
        observeSettings()
        return result
    }

    internal fun applyScopedGesture(edit: me.hyperpods.bridge.backend.ScopedGestureEdit): Int = write { control ->
        control.setExtendedConfigJson(me.hyperpods.bridge.backend.ScopedGestureEditCodec.encode(edit))
    }

    internal fun currentSnapshot(): ControlUiSnapshot? = presentationSnapshot() ?: settingsSnapshot

    internal fun setting(id: String): SharedSettingUi = SharedSettingUi.from(presentationSnapshot() ?: settingsSnapshot, id)

    internal fun fallbackNamedBool(name: String): Boolean {
        val snap = presentationSnapshot() ?: settingsSnapshot
        snap?.booleanValues?.get(name)?.let { return it }
        return name == "ear_detection" || name == "in_case_tone"
    }
    internal fun fallbackBoolFeature(id: String): Boolean {
        val snap = presentationSnapshot() ?: settingsSnapshot
        snap?.toggles?.get(id)?.let { return it }
        return me.hyperpods.bridge.protocol.BoolFeature.byId(id)?.defaultOn ?: false
    }
    internal fun earPlaybackNeedsSetup() =
        me.hyperpods.bridge.backend.EarPlaybackUi.needsSetup(presentationSnapshot() ?: settingsSnapshot, android.os.Build.VERSION.SDK_INT)
    internal fun earPlaybackStatusKey() =
        me.hyperpods.bridge.backend.EarPlaybackUi.detail(presentationSnapshot() ?: settingsSnapshot, android.os.Build.VERSION.SDK_INT)
    internal fun confirmedSettingInt(id: String): Int? = setting(id).takeIf { it.settled }?.confirmedInt()
    internal fun confirmedSettingBoolean(id: String): Boolean? = setting(id).takeIf { it.settled }?.confirmedBoolean()

    /** Presentation only. These methods must never authorize a device write. */
    internal fun visibleModelNumber(): String {
        presentationSnapshot()?.let { snapshot ->
            return if (snapshot.connected) snapshot.textValues[ControlUiSnapshot.MODEL_NUMBER].orEmpty() else presentationModel
        }
        return if (isConnected) read("") { it.modelNumber.orEmpty() } else presentationModel
    }
    internal fun isPresentationModelKnown() = AirPodsModels.isKnown(visibleModelNumber())
    internal fun showsCapability(name: String) = CapabilityGate.supports(visibleModelNumber(), name)
    internal fun showsFeature(id: String) = me.hyperpods.bridge.protocol.ModelFeaturePolicy.supports(visibleModelNumber(), id)

    /** Only explicit local preferences use this entry point; shared settings use [write]. */
    internal fun writeLocal(block: (IAirPodsControl) -> Int): Int {
        val owner = api ?: return -1
        return runCatching { block(owner) }.getOrDefault(-1)
    }

    private fun fanOut() {
        // 扇出是「状态刚变过」的时刻：先失效缓存，让第一行读到实时值、其余行走缓存。
        invalidateConnectionRead()
        withPresentation {
            for (c in clients) {
                // Stopped Activities keep their views attached. Another visible window
                // must not fan state work into them. A row's own GONE state is ignored
                // because a new device/readback may make that row available again.
                if (c is View && c.findViewTreeLifecycleOwner()?.lifecycle?.currentState?.isAtLeast(
                        Lifecycle.State.STARTED) == false) continue
                runCatching { c.onHpStateChanged() }
            }
        }
    }

    private fun cancelCoalesced(): Unit = synchronized(notificationLock) {
        handlerRef?.removeCallbacks(coalescedNotify)
        coalescer.fired()
    }

    /** 读：未绑定或抛异常 → 返回 [fallback]。 */
    fun <T> read(fallback: T, block: (IAirPodsControl) -> T): T {
        val a = api ?: return fallback
        return runCatching { block(a) }.getOrDefault(fallback)
    }

    /**
     * 连接中的耳机是否支持某个能力（名字同 [me.hyperpods.bridge.protocol.Capability] 的枚举名）。
     *
     * 约束放在 bus 这一层，而不是只靠行级置灰：动态页 / 延迟写 / 别处直接调用都可能绕过视图。
     * 三条失败都**收起**：
     *   · 服务没绑定，**或耳机没连上** → false（老服务可能还报着上一次的型号，不检查连接会漏显示）；
     *   · 型号还没到（AACP INFORMATION 没来）→ false；
     *   · 能力名空 / 拼错 → false。
     * 判据全在纯策略 [CapabilityGate]，这里负责先确认「在且连着」再把型号交给它。
     */
    fun supportsCapability(name: String): Boolean {
        presentationSnapshot()?.let {
            return it.connected && CapabilityGate.supports(it.textValues[ControlUiSnapshot.MODEL_NUMBER].orEmpty(), name)
        }
        val a = connectedApi() ?: return false
        return runCatching { CapabilityGate.supports(a.getModelNumber(), name) }.getOrDefault(false)
    }

    /**
     * 型号是否**认得**（[AirPodsModels.isKnown]），且耳机连着 —— 型号未知 / 断连都算 false。
     *
     * 供行级 [AppRowVisibility] 判「没有能力映射的通用行」要不要显示：与 [supportsCapability]
     * 同一口径，**同样检查连接**（老服务可能还报着上一次的旧型号，不检查就会漏显示）。
     */
    fun isModelKnown(): Boolean {
        presentationSnapshot()?.let {
            return it.connected && AirPodsModels.isKnown(it.textValues[ControlUiSnapshot.MODEL_NUMBER].orEmpty())
        }
        val a = connectedApi() ?: return false
        return runCatching { AirPodsModels.isKnown(a.getModelNumber()) }.getOrDefault(false)
    }

    /** Device controls require a supported model and its specific capability. */
    fun supportsFeature(feature: String): Boolean {
        presentationSnapshot()?.let {
            return it.connected && me.hyperpods.bridge.protocol.ModelFeaturePolicy.supports(
                it.textValues[ControlUiSnapshot.MODEL_NUMBER].orEmpty(), feature)
        }
        val a = connectedApi() ?: return false
        return runCatching { me.hyperpods.bridge.protocol.ModelFeaturePolicy.supports(a.modelNumber.orEmpty(), feature) }
            .getOrDefault(false)
    }

    /**
     * 写：返回 AIDL 的返回码；**未绑定或未连接或抛异常 → -1**（调用方据此提示失败）。
     *
     * 这是**唯一**的写入口，所以连接约束放在这里 —— 只把行置灰挡不住延迟写 / 动态页。
     * 显式「重新连接」(requestConnect) 不走这里（由宿主直接安全调用），因此不会被这道守卫锁死。
     */
    fun write(block: (IAirPodsControl) -> Int): Int {
        val a = connectedApi() ?: return -1
        val result = runCatching { block(a) }.getOrDefault(-1)
        observeSettings()
        return result
    }

    /**
     * 服务在**且耳机连着**才返回 api（在同一个实例上读 `isConnected`，避免两次读之间换了绑定）；
     * 否则 null。写 / 能力判定这类「必须连着才成立」的操作都从这里取 api。
     */
    private fun connectedApi(): IAirPodsControl? {
        val a = api ?: return null
        return runCatching { if (a.isConnected) a else null }.getOrDefault(null)
    }
}
