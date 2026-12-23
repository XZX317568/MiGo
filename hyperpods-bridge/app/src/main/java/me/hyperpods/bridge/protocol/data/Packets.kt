/*
 * Vendored into HyperPods Bridge from LibrePods (GPL-3.0).
 * Upstream: https://github.com/librepods-org/librepods
 * Package renamed for the HyperPods standalone module.
 */

/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.hyperpods.bridge.protocol.data

import android.os.Parcelable
import android.util.Log
import kotlinx.parcelize.Parcelize

// TODO: Remove everything but Battery-related stuff

enum class Enums(val value: ByteArray) {
    NOISE_CANCELLATION(byteArrayOf(0x0d)),
    PREFIX(byteArrayOf(0x04, 0x00, 0x04, 0x00)),
    SETTINGS(byteArrayOf(0x09, 0x00)),
    NOISE_CANCELLATION_PREFIX(PREFIX.value + SETTINGS.value + NOISE_CANCELLATION.value),
    CONVERSATION_AWARENESS_RECEIVE_PREFIX(PREFIX.value + byteArrayOf(0x4b, 0x00, 0x02, 0x00)),
}

object BatteryComponent {
    const val LEFT = 4
    const val RIGHT = 2
    const val CASE = 8
}

object BatteryStatus {
    const val CHARGING = 1
    const val NOT_CHARGING = 2
    const val DISCONNECTED = 4
    const val OPTIMIZED_CHARGING = 5
}

@Parcelize
data class Battery(val component: Int, val level: Int, val status: Int) : Parcelable {
    fun getComponentName(): String? {
        return when (component) {
            BatteryComponent.LEFT -> "LEFT"
            BatteryComponent.RIGHT -> "RIGHT"
            BatteryComponent.CASE -> "CASE"
            else -> null
        }
    }

    fun getStatusName(): String? {
        return when (status) {
            BatteryStatus.CHARGING -> "CHARGING"
            BatteryStatus.NOT_CHARGING -> "NOT_CHARGING"
            BatteryStatus.DISCONNECTED -> "DISCONNECTED"
            BatteryStatus.OPTIMIZED_CHARGING -> "OPTIMIZED_CHARGING"
            else -> null
        }
    }
}

enum class NoiseControlMode {
    OFF,  NOISE_CANCELLATION, TRANSPARENCY, ADAPTIVE
}

class AirPodsNotifications {
    companion object {
        const val AIRPODS_CONNECTED = "me.hyperpods.bridge.protocol.AIRPODS_CONNECTED"
        const val AIRPODS_L2CAP_CONNECTED = "me.hyperpods.bridge.protocol.AIRPODS_CONNECTED"
        const val AIRPODS_DATA = "me.hyperpods.bridge.protocol.AIRPODS_DATA"
        const val EAR_DETECTION_DATA = "me.hyperpods.bridge.protocol.EAR_DETECTION_DATA"
        const val ANC_DATA = "me.hyperpods.bridge.protocol.ANC_DATA"
        const val BATTERY_DATA = "me.hyperpods.bridge.protocol.BATTERY_DATA"
        const val CA_DATA = "me.hyperpods.bridge.protocol.CA_DATA"
        const val AIRPODS_DISCONNECTED = "me.hyperpods.bridge.protocol.AIRPODS_DISCONNECTED"
        const val AIRPODS_CONNECTION_DETECTED = "me.hyperpods.bridge.protocol.AIRPODS_CONNECTION_DETECTED"
        const val DISCONNECT_RECEIVERS = "me.hyperpods.bridge.protocol.DISCONNECT_RECEIVERS"
        const val EQ_DATA = "me.hyperpods.bridge.protocol.HEADPHONE_ACCOMMODATION"
        const val AIRPODS_INFORMATION_UPDATED = "me.hyperpods.bridge.protocol.AIRPODS_INFORMATION_UPDATED"
    }

    class EarDetection {
        private val notificationBit = 6.toByte()
        private val notificationPrefix = Enums.PREFIX.value + notificationBit

        var status: List<Byte> = listOf(0x01, 0x01)

        fun setStatus(data: ByteArray) {
            status = listOf(data[6], data[7])
        }

        fun isEarDetectionData(data: ByteArray): Boolean {
            if (data.size != 8) {
                return false
            }
            return data.hasPrefix(notificationPrefix)
        }
    }

    class ANC {
        private val notificationPrefix = Enums.NOISE_CANCELLATION_PREFIX.value

        var status: Int = 1
            private set

        fun isANCData(data: ByteArray): Boolean {
            if (data.size != 11) {
                return false
            }
            return data.hasPrefix(notificationPrefix)
        }

        fun setStatus(data: ByteArray) {
            when (data.size) {
                // if the whole packet is given
                11 -> {
                    // `Byte.toInt()` 有符号：0x80 以上会变成负数，下面的 when(status) 就永远不匹配。
                    status = data[7].toInt() and 0xFF
                }
                // if only the data is given
                1 -> {
                    status = data[0].toInt() and 0xFF
                }
                // if the value of control command is given
                4 -> {
                    status = data[0].toInt() and 0xFF
                }
                else -> {
                    Log.d("ANC", "Invalid ANC data size: ${data.size}")
                }
            }
        }

        /**
         * 模式名。**必须是 getter**：它原来在构造期求值，而 `status` 是之后由 [setData] 才改的，
         * 于是 `setData(2/3/4)` 之后读 `.name` 永远还是 `"OFF"`（目前零调用方，接入 UI 即错）。
         */
        val name: String
            get() = when (status) {
                1 -> "OFF"
                2 -> "ON"
                3 -> "TRANSPARENCY"
                4 -> "ADAPTIVE"
                else -> "UNKNOWN"
            }

    }

    class BatteryNotification {
        private var first: Battery = Battery(BatteryComponent.LEFT, 0, BatteryStatus.DISCONNECTED)
        private var second: Battery = Battery(BatteryComponent.RIGHT, 0, BatteryStatus.DISCONNECTED)
        private var case: Battery = Battery(BatteryComponent.CASE, 0, BatteryStatus.DISCONNECTED)

        fun isBatteryData(data: ByteArray): Boolean = BatteryPacketLayout.offsets(data) != null

        fun setBatteryDirect(
            leftLevel: Int,
            leftCharging: Boolean,
            rightLevel: Int,
            rightCharging: Boolean,
            caseLevel: Int,
            caseCharging: Boolean
        ) {
            first = Battery(BatteryComponent.LEFT, leftLevel, if (leftCharging) BatteryStatus.CHARGING else BatteryStatus.NOT_CHARGING)
            second = Battery(BatteryComponent.RIGHT, rightLevel, if (rightCharging) BatteryStatus.CHARGING else BatteryStatus.NOT_CHARGING)
            case = Battery(BatteryComponent.CASE, caseLevel, if (caseCharging) BatteryStatus.CHARGING else BatteryStatus.NOT_CHARGING)
        }

        /**
         * Parse the declared component count, including reports without a case and Max's single battery.
         *
         * @return false for malformed/truncated packets; the caller must not publish cached values.
         *   原来它是 `Unit` 且尺寸不符就静默 return，而 `ProtocolSession` 照样把**上一包的旧值**
         *   发布出去、还打一行"电量 L=…"，等于把旧读数反复当成新读数确认。
         */
        @JvmOverloads // 保留既有 Java 单参数入口；singleUnit 只影响显式开启的新用法。
        fun setBattery(data: ByteArray, singleUnit: Boolean = false): Boolean {
            val offsets = BatteryPacketLayout.offsets(data) ?: return false
            // Wire order is not identity: the first slot can be RIGHT. Move level and status
            // together using each slot's component ID; never relabel a positional reading.
            val slots = offsets.map { offset ->
                Battery(byteAt(data, offset), levelAt(data, offset + 2), byteAt(data, offset + 3))
            }
            // Only a confirmed over-ear model may label one non-case component as the whole headset.
            // A single LEFT/RIGHT on earbuds still means that ear, never a synthetic pair.
            if (singleUnit && slots.size == 1 && slots[0].component != BatteryComponent.CASE) {
                first = slots[0].copy(component = BatteryComponent.LEFT)
                second = Battery(BatteryComponent.RIGHT, -1, BatteryStatus.DISCONNECTED)
                case = Battery(BatteryComponent.CASE, -1, BatteryStatus.DISCONNECTED)
                return true
            }
            fun component(id: Int): Battery = slots.singleOrNull { it.component == id }
                ?: Battery(id, -1, BatteryStatus.DISCONNECTED)
            // Missing/ambiguous components become unknown in this report, not old cached values.
            first = component(BatteryComponent.LEFT)
            second = component(BatteryComponent.RIGHT)
            case = component(BatteryComponent.CASE)
            return true
        }

        /** 无符号读一个字节（`Byte.toInt()` 会把 0xFF 读成 -1）。 */
        private fun byteAt(data: ByteArray, index: Int): Int = data[index].toInt() and 0xFF

        /** 电量字节：0xFF 与越界一律当"未知"（-1），不许变成 0%（那是"真的没电"）。 */
        private fun levelAt(data: ByteArray, index: Int): Int {
            val raw = byteAt(data, index)
            return if (raw in 0..100) raw else -1
        }

        fun getBattery(): List<Battery> = listOf(first, second, case)
    }

    class ConversationalAwarenessNotification {
        @Suppress("PrivatePropertyName")
        private val NOTIFICATION_PREFIX = Enums.CONVERSATION_AWARENESS_RECEIVE_PREFIX.value

        var status: Byte = 0
            private set

        fun isConversationalAwarenessData(data: ByteArray): Boolean {
            if (data.size != 10) {
                return false
            }
            return data.hasPrefix(NOTIFICATION_PREFIX)
        }

        fun setData(data: ByteArray) {
            status = data[9]
        }
    }
}

fun isHeadTrackingData(data: ByteArray): Boolean {
    if (data.size <= 60) return false

    val prefixPattern = byteArrayOf(
        0x04, 0x00, 0x04, 0x00, 0x17, 0x00, 0x00, 0x00,
        0x10, 0x00
    )

    for (i in prefixPattern.indices) {
        if (data[i] != prefixPattern[i]) return false
    }

    if (data[10] != 0x44.toByte() && data[10] != 0x45.toByte()) return false

    if (data[11] != 0x00.toByte()) return false

    return true
}
