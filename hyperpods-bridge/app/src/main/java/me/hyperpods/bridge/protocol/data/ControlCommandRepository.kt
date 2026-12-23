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

import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.ControlCommandIdentifiers

class ControlCommandRepository(
    private val aacpManager: AACPManager
) {
    fun getValue(
        identifier: ControlCommandIdentifiers
    ): ByteArray? {
        return aacpManager.controlCommandStatusList
            .find { it.identifier == identifier }
            ?.value
    }

    /**
     * 发一条控制命令；**返回是否真的发出去了**。
     *
     * 原实现把 `sendControlCommand` 的 Boolean 丢掉、返回 Unit：没连上（返回 false）或被截断
     * （`AACPManager` 只取前 4 字节）都表现为"成功"。这里也显式拒绝超长值，不再静默截断。
     */
    fun setValue(
        id: ControlCommandIdentifiers,
        value: ByteArray
    ): Boolean {
        require(value.size <= MAX_VALUE_BYTES) {
            "control command value must be <= $MAX_VALUE_BYTES bytes (was ${value.size})"
        }
        return aacpManager.sendControlCommand(id.value, value)
    }

    companion object {
        /** AACP 控制命令的载荷上限（`AACPManager` 内部 `minOf(data.size, 4)`）。 */
        const val MAX_VALUE_BYTES = 4
    }


    fun observe(
        identifier: ControlCommandIdentifiers,
        onChange: (ByteArray) -> Unit
    ): AACPManager.ControlCommandListener {

        val listener = object : AACPManager.ControlCommandListener {
            override fun onControlCommandReceived(controlCommand: AACPManager.ControlCommand) {
                onChange(controlCommand.value)
            }
        }

        aacpManager.registerControlCommandListener(identifier, listener)
        return listener
    }

    fun remove(
        identifier: ControlCommandIdentifiers,
        listener: AACPManager.ControlCommandListener
    ) {
        aacpManager.unregisterControlCommandListener(identifier, listener)
    }

    fun getMap(): Map<ControlCommandIdentifiers, ByteArray> {
        return aacpManager.controlCommandStatusList.associate {
            it.identifier to it.value
        }
    }
}
