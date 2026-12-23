package me.hyperpods.bridge.head

/** Main-thread state machine. Message text lives only in the active session. */
class HeadInteractionMachine(private val port: Port) {
    enum class Kind { CALL, MESSAGE, NOTICE, TEST }
    enum class Phase { ANNOUNCING, OFFER, AUTHORIZING, LISTENING, READBACK, CONFIRM, EXECUTING, TEST }
    enum class Action { ACCEPT, REJECT, REPLY }
    enum class Result { SUBMITTED, CONFIRMED, FAILED, UNKNOWN }
    data class Scope(val address: String, val connection: Long, val wearGeneration: Long = 0)
    data class Target(val id: String, val kind: Kind, val source: String, val title: String,
        val body: String, val canReply: Boolean, val requiresUnlock: Boolean,
        val replyOrigin: HeadReplyOrigin = HeadReplyOrigin.NOTIFICATION, val simSlot: Int = -1)
    data class Policy(val reversed: Boolean = false, val locked: Boolean = false, val lockMode: Int = 0)
    interface Port {
        fun valid(scope: Scope, target: Target): Boolean
        fun track(scope: Scope, enabled: Boolean): Boolean
        fun speak(token: String, text: String)
        fun prepareReply(token: String, target: Target)
        fun listen(token: String)
        fun cancelVoice(token: String)
        fun abandon(target: Target)
        fun execute(token: String, target: Target, action: Action, text: String?)
        fun changed(status: String)
        fun feedback(nod: Boolean)
    }
    private data class Session(val scope: Scope, val target: Target, var token: String,
        var phase: Phase, var deadline: Long, var draft: String = "", var voiceToken: String = token)
    private var generation = 0L
    private var session: Session? = null
    private var unresolvedAction = false
    private val unknownResult = "结果不明，请到原应用核对；不会自动重发"
    var policy = Policy()
        private set
    val active get() = session != null
    val targetId get() = session?.target?.id
    val currentToken get() = session?.token
    val phase get() = session?.phase

    fun updatePolicy(value: Policy) {
        val privacyChanged = policy.locked != value.locked || policy.lockMode != value.lockMode
        policy = value
        if (privacyChanged && session?.target?.kind != Kind.CALL) cancel("锁屏状态已变化")
    }

    fun begin(scope: Scope, target: Target, now: Long, announceCall: Boolean = true): Boolean {
        if (target.replyOrigin == HeadReplyOrigin.AUTHENTICATED_PAGE &&
            (policy.locked || target.kind != Kind.MESSAGE || !target.requiresUnlock ||
                !target.canReply || target.title.isBlank() || target.simSlot < 0)) return false
        val current = session
        if (current?.target?.id == target.id) return false
        // The visible trial is a sandbox: a real event cannot change its gestures into
        // call/message commands while the user is practising.
        if (current?.target?.kind == Kind.TEST && target.kind != Kind.TEST) return false
        if (current?.target?.kind == Kind.CALL && target.kind != Kind.CALL) return false
        // Notifications never interrupt a user's ongoing dictation/readback.
        if (current != null && target.kind != Kind.CALL && target.kind != Kind.TEST) return false
        cancel("")
        if (!port.valid(scope, target) || !port.track(scope, true)) {
            status("耳机追踪尚未就绪")
            return false
        }
        val silentCall = target.kind == Kind.CALL && !announceCall
        val s = Session(scope, target, nextToken(),
            if (target.kind == Kind.TEST) Phase.TEST else if (silentCall) Phase.OFFER else Phase.ANNOUNCING, now + 30_000)
        if (s.phase == Phase.ANNOUNCING) s.deadline = now + me.hyperpods.bridge.head.voice.HeadVoiceTiming.SPEECH_OPERATION_MS
        session = s
        if (target.kind == Kind.TEST) status("请点头或摇头")
        else if (silentCall) status(mappedPrompt("来电：点头接听，摇头拒绝；本次不播报"))
        else {
            status(if (target.kind == Kind.CALL) "来电：等待头部动作" else "正在播报")
            val text = if (target.kind == Kind.CALL) "${target.source}来电。" + mappedPrompt("点头接听，摇头拒绝。")
                else if (target.replyOrigin == HeadReplyOrigin.AUTHENTICATED_PAGE)
                    "回复${target.source}，${target.title}，使用 SIM 卡 ${target.simSlot.toLong() + 1}。" +
                        mappedPrompt("点头口述回复，摇头取消。")
                else if ((policy.locked && policy.lockMode == 0) || target.body.isBlank()) "${target.source}有新通知。"
                else listOf(target.source, target.title, target.body).filter { it.isNotBlank() }.joinToString("。")
            port.speak(s.token, text)
        }
        return true
    }

    private fun mappedPrompt(text: String): String = if (!policy.reversed) text else
        text.replace("点头", "{accept}").replace("摇头", "点头").replace("{accept}", "摇头")

    private fun canReply(s: Session) = s.target.canReply && s.target.title.isNotBlank() &&
        (if (s.target.replyOrigin == HeadReplyOrigin.AUTHENTICATED_PAGE)
            s.target.kind == Kind.MESSAGE && s.target.requiresUnlock && s.target.simSlot >= 0 && !policy.locked
        else s.target.body.isNotBlank()) &&
        (!policy.locked || (policy.lockMode == 2 && !s.target.requiresUnlock))

    fun gesture(nod: Boolean, scope: Scope, now: Long) {
        val s = checked(now) ?: return
        if (s.scope != scope) return
        if (s.phase == Phase.TEST) {
            port.feedback(nod)
            status(if (nod) "识别到点头" else "识别到摇头")
            return
        }
        val accept = nod != policy.reversed
        if (s.phase == Phase.EXECUTING) return
        if (!accept) {
            if (s.target.kind == Kind.CALL) perform(s, Action.REJECT, now)
            else cancel(if (s.target.replyOrigin == HeadReplyOrigin.AUTHENTICATED_PAGE) "已取消本次回复" else "已取消，通知仍保留")
            return
        }
        if (s.target.kind == Kind.CALL) {
            perform(s, Action.ACCEPT, now)
        } else when (s.phase) {
            Phase.OFFER -> if (canReply(s)) {
                advance(s, Phase.AUTHORIZING, now)
                s.deadline = now + 8_000
                status("正在检查回复权限")
                port.prepareReply(s.token, s.target)
            }
            Phase.CONFIRM -> if (canReply(s) && s.draft.isNotBlank()) perform(s, Action.REPLY, now)
            else -> Unit // A nod during speech/ASR cannot confirm the next phase.
        }
    }

    fun replyPrepared(token: String, authorization: HeadReplyAuthorization, now: Long) {
        // Reject stale callbacks before checking time/validity of an unrelated newer interaction.
        val expected = session ?: return
        if (expected.token != token || expected.phase != Phase.AUTHORIZING) return
        // Denial can arrive after the host has revoked its target; preserve the bounded reason.
        if (authorization != HeadReplyAuthorization.ALLOWED) { cancel(authorization.reason); return }
        val s = checked(now) ?: return
        if (!canReply(s)) { cancel("当前不允许口述回复"); return }
        advance(s, Phase.LISTENING, now)
        status("正在准备口述，请等提示音")
        port.listen(s.token)
    }

    fun speechFinished(token: String, now: Long) {
        if (session?.token != token) return
        val s = checked(now) ?: return
        if (token != s.token) return
        when (s.phase) {
            Phase.ANNOUNCING -> {
                s.phase = Phase.OFFER
                s.deadline = now + 20_000
                status(mappedPrompt(if (s.target.kind == Kind.CALL) "等待接听或拒绝"
                    else if (canReply(s)) "点头口述回复，摇头关闭" else "摇头关闭本次播报"))
            }
            Phase.READBACK -> {
                s.phase = Phase.CONFIRM
                s.deadline = now + 20_000
                status(mappedPrompt("点头发送，摇头取消"))
            }
            else -> Unit
        }
    }

    fun recognition(token: String, text: String, now: Long) {
        if (session?.token != token) return
        val s = checked(now) ?: return
        if (s.token != token || s.phase != Phase.LISTENING) return
        if (!canReply(s) || text.isBlank() || text.length > 2000) { cancel("未取得有效回复"); return }
        s.draft = text.trim()
        advance(s, Phase.READBACK, now)
        status("正在回读回复")
        val recipient = if (s.target.replyOrigin == HeadReplyOrigin.AUTHENTICATED_PAGE)
            "使用 SIM 卡 ${s.target.simSlot.toLong() + 1}，回复${s.target.source}给${s.target.title}"
        else "回复${s.target.source}，${s.target.title}"
        port.speak(s.token, "$recipient：${s.draft}。" + mappedPrompt("点头发送，摇头取消。"))
    }

    fun listeningStarted(token: String, headsetMicrophone: Boolean, now: Long): Boolean {
        if (session?.token != token) return false
        val s = checked(now) ?: return false
        if (s.token != token || s.phase != Phase.LISTENING) return false
        status(if (headsetMicrophone) "请口述回复（耳机麦克风）" else "请靠近手机口述回复")
        return true
    }

    private fun perform(s: Session, action: Action, now: Long) {
        advance(s, Phase.EXECUTING, now)
        status("正在提交")
        // State changes before invoking the app: a synchronous callback cannot execute twice.
        port.execute(s.token, s.target, action, if (action == Action.REPLY) s.draft else null)
        s.draft = ""
        // Gestures are ignored during EXECUTING; stop the high-rate headset IMU stream immediately.
        if (session === s && s.phase == Phase.EXECUTING) port.track(s.scope, false)
    }

    fun result(token: String, result: Result) {
        val s = session ?: return
        if (s.token != token || s.phase != Phase.EXECUTING) return
        // Normal completion releases local resources without a new host cancellation.
        release(cancelPending = false)
        status(when (result) {
            Result.SUBMITTED -> "已提交给应用"
            Result.CONFIRMED -> if (s.target.kind == Kind.MESSAGE) "应用已确认发送" else "通话操作已确认"
            Result.FAILED -> "执行失败"
            Result.UNKNOWN -> unknownResult
        })
    }

    fun interrupted(token: String, reason: String) {
        val s = session ?: return
        if (s.token == token || s.voiceToken == token) cancel(reason)
    }
    fun removed(id: String) {
        // A consumed PendingIntent/Call leaves the target inventory before its result arrives.
        if (session?.target?.id == id && session?.phase != Phase.EXECUTING) cancel("目标已失效")
    }
    fun tick(now: Long) { checked(now) }
    private fun checked(now: Long): Session? {
        val s = session ?: return null
        if (now >= s.deadline) { cancel(when (s.phase) { Phase.EXECUTING -> unknownResult; Phase.AUTHORIZING -> HeadReplyAuthorization.TIMEOUT.reason; else -> "本次交互已超时" }); return null }
        if (s.phase != Phase.EXECUTING && !port.valid(s.scope, s.target)) { cancel("连接或目标已失效"); return null }
        return s
    }
    private fun advance(s: Session, phase: Phase, now: Long) {
        val oldVoice = s.voiceToken
        s.token = nextToken()
        s.phase = phase
        s.deadline = now + when (phase) {
            Phase.ANNOUNCING, Phase.READBACK -> me.hyperpods.bridge.head.voice.HeadVoiceTiming.SPEECH_OPERATION_MS
            Phase.LISTENING -> me.hyperpods.bridge.head.voice.HeadVoiceTiming.LISTEN_OPERATION_MS
            else -> 30_000L
        }
        // Keep the completed announcement's assistant-preemption lease during authorization.
        if (phase != Phase.AUTHORIZING) {
            s.voiceToken = s.token
            port.cancelVoice(oldVoice)
        }
    }
    private fun nextToken() = "head-${++generation}"
    fun cancel(reason: String) {
        if (session?.phase == Phase.EXECUTING) unresolvedAction = true
        release(cancelPending = true)
        if (reason.isNotBlank() || unresolvedAction) status(reason)
    }
    private fun status(value: String) {
        // A new incoming call must not erase uncertainty about the reply it interrupted.
        port.changed(if (unresolvedAction && !value.contains(unknownResult))
            listOf(value, "先前操作$unknownResult").filter { it.isNotBlank() }.joinToString("；") else value)
    }
    private fun release(cancelPending: Boolean) {
        val s = session
        session = null
        if (s != null) {
            s.draft = ""
            port.cancelVoice(s.voiceToken)
            port.track(s.scope, false)
            // EXECUTING only means queued. The adapter decides whether native commit won;
            // cancellation after that boundary must retain its result observer.
            if (cancelPending && s.target.kind != Kind.TEST)
                port.abandon(s.target)
        }
    }
}
