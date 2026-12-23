package me.hyperpods.bridge.protocol

import android.content.Intent

/** Additive protected broadcast. Old profile broadcasts and AIDL transactions keep their contract. */
internal object AudioReturnRouteChannel {
    const val ACTION = "me.hyperpods.bridge.action.AUDIO_RETURN_ROUTE"
    const val CONNECT = "connect"
    const val CANCEL = "cancel"

    fun intent(command: AudioReturnRouteCommand, operation: String): Intent {
        val request = command.request
        return Intent(ACTION)
            .putExtra("command", operation).putExtra("address", request.address)
            .putExtra("support_publisher", command.publisher).putExtra("support_session", request.session)
            .putExtra("return_id", request.id).putExtra("occupancy", request.occupancy)
            .putExtra("started", request.startedAt).putExtra("deadline", request.deadline)
            .putExtra("select", command.select)
            .putExtra("enabled", command.enabled).putExtra("worn", command.worn)
            .putExtra("inCase", command.inCase).putExtra("bothOut", command.bothOut)
    }

    fun read(intent: Intent): AudioReturnRouteCommand? {
        if (intent.action != ACTION || intent.getStringExtra("command") !in setOf(CONNECT, CANCEL)) return null
        val address = me.hyperpods.bridge.protocol.utils.FastBleCrypto.normalizeExactMac(
            intent.getStringExtra("address"), rejectZero = true) ?: return null
        val request = AudioReturnRouteRequest(
            intent.getLongExtra("return_id", -1), address, intent.getLongExtra("support_session", -1),
            intent.getLongExtra("occupancy", -1), intent.getLongExtra("started", -1),
            intent.getLongExtra("deadline", -1))
        return AudioReturnRouteCommand(request, intent.getLongExtra("support_publisher", -1),
            intent.getBooleanExtra("select", false),
            intent.getBooleanExtra("enabled", false), intent.getBooleanExtra("worn", false),
            intent.getBooleanExtra("inCase", false), intent.getBooleanExtra("bothOut", false))
    }
}
