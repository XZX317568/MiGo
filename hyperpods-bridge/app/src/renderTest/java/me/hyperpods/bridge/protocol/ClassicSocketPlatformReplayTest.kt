package me.hyperpods.bridge.protocol

import android.app.Application
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import me.hyperpods.bridge.protocol.bluetooth.createBluetoothSocket
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import java.io.FileDescriptor
import java.util.UUID

/** Production transport/factory and the platform's real socket constructors; no radio I/O. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class ClassicSocketPlatformReplayTest {
    private val adapter get() = RuntimeEnvironment.getApplication()
        .getSystemService(BluetoothManager::class.java).adapter
    private val device get() = adapter.getRemoteDevice("00:11:22:33:44:55")

    @Test fun minimumSdkAacpTransportCreatesAnUnopenedClassicSocket() {
        val selected = device
        val socket = BluetoothSessionSocketIo().create(adapter, selected)
        assertClassicSocket(socket, ProtocolSession.AACP_PSM,
            ParcelUuid.fromString(ProtocolSession.AACP_UUID), selected.address)
        assertEquals("A new outgoing socket must not own a process descriptor", -1, field(socket, "mFd"))
        closeWithoutAdoptingAProcessDescriptor(socket)
    }

    @Test fun minimumSdkAttFactoryRetainsItsDistinctClassicPsm() {
        val selected = device
        val uuid = ParcelUuid(UUID(0L, 0L))
        val socket = createBluetoothSocket(adapter, selected, uuid, 31)
        assertClassicSocket(socket, 31, uuid, selected.address)
        assertEquals(-1, field(socket, "mFd"))
        closeWithoutAdoptingAProcessDescriptor(socket)
    }

    @Test @Config(sdk = [35])
    fun currentSdkAacpTransportStillUsesItsExistingClassicConstructor() {
        val selected = device
        val socket = BluetoothSessionSocketIo().create(adapter, selected)
        assertClassicSocket(socket, ProtocolSession.AACP_PSM,
            ParcelUuid.fromString(ProtocolSession.AACP_UUID), selected.address)
        closeWithoutAdoptingAProcessDescriptor(socket)
    }

    private fun assertClassicSocket(socket: BluetoothSocket, psm: Int, uuid: ParcelUuid, address: String) {
        assertEquals("Classic L2CAP is distinct from LE CoC", 3, socket.connectionType)
        assertEquals(address, socket.remoteDevice.address)
        assertEquals(psm, field(socket, "mPort"))
        assertEquals(uuid, field(socket, "mUuid"))
        assertEquals(true, field(socket, "mAuth"))
        assertEquals(true, field(socket, "mEncrypt"))
        assertEquals("INIT", field(socket, "mSocketState").toString())
        assertNull(field(socket, "mPfd"))
        assertNull(field(socket, "mSocket"))
    }

    private fun closeWithoutAdoptingAProcessDescriptor(socket: BluetoothSocket) {
        val stdoutWasValid = FileDescriptor.out.valid()
        // ShadowBluetoothSocket.close only changes its own fake state. Invoke the real
        // platform close here so the constructor's unconnected resource state is exercised.
        Shadow.directlyOn<Void, BluetoothSocket>(socket, BluetoothSocket::class.java, "close")
        assertEquals("CLOSED", field(socket, "mSocketState").toString())
        assertEquals(stdoutWasValid, FileDescriptor.out.valid())
    }

    private fun field(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
}
