package me.hyperpods.bridge.xposed

import android.os.IBinder
import android.os.Parcel
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec

/** This project's AIDL generator ignores transact(false). Read the appended transaction directly
 * so only a proven unknown transaction enables legacy reads; malformed replies never do.
 */
internal object NativeUiSnapshotTransaction {
    const val CODE = IBinder.FIRST_CALL_TRANSACTION + 75
    const val DESCRIPTOR = "me.hyperpods.bridge.IAirPodsControl"
    class Unsupported : Exception("UI snapshot transaction unsupported")

    fun read(api: IAirPodsControl): ControlUiSnapshot {
        val binder = api.asBinder()
        if (binder.queryLocalInterface(DESCRIPTOR) === api) {
            return ControlUiSnapshotCodec.decode(requireNotNull(api.uiSnapshot))
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            if (!binder.transact(CODE, data, reply, 0)) throw Unsupported()
            reply.readException()
            check(reply.readInt() != 0) { "Missing UI snapshot Bundle" }
            return ControlUiSnapshotCodec.decode(android.os.Bundle.CREATOR.createFromParcel(reply))
        } finally { reply.recycle(); data.recycle() }
    }
}
