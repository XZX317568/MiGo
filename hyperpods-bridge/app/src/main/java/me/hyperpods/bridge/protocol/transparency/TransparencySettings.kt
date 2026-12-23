/*
 * Transparency wire layout derived from LibrePods data/Transparency.kt.
 * Copyright (C) 2025 LibrePods contributors. SPDX-License-Identifier: GPL-3.0-or-later
 * https://github.com/librepods-org/librepods/blob/main/android/app/src/main/java/me/kavishdevar/librepods/data/Transparency.kt
 */
package me.hyperpods.bridge.protocol.transparency

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

enum class TransparencyEar { LEFT, RIGHT }

sealed interface TransparencyEdit {
    data class Enabled(val value: Boolean) : TransparencyEdit
    data class Amplification(val value: Float) : TransparencyEdit
    /** Half the right-minus-left gain; zero means equal gain. */
    data class Balance(val value: Float) : TransparencyEdit
    data class Tone(val ear: TransparencyEar, val value: Float) : TransparencyEdit
    data class NoiseReduction(val ear: TransparencyEar, val value: Float) : TransparencyEdit
    data class ConversationBoost(val ear: TransparencyEar, val value: Boolean) : TransparencyEdit
}

/** Immutable complete value. No reconstructed packet can discard EQ, the other ear or extensions. */
class TransparencySettings private constructor(private val original: ByteArray) {
    private fun value(offset: Int) = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN).getFloat(offset)
    val enabled: Boolean get() = value(0) > .5f
    val leftAmplification: Float get() = value(36)
    val rightAmplification: Float get() = value(84)
    val amplification: Float get() = (leftAmplification + rightAmplification) / 2f
    val balance: Float get() = (rightAmplification - leftAmplification) / 2f
    val amplificationLimit: Float get() = (1f - abs(balance)).coerceAtLeast(0f)
    val balanceLimit: Float get() = (1f - abs(amplification)).coerceAtLeast(0f)
    fun tone(ear: TransparencyEar) = value(if (ear == TransparencyEar.LEFT) 40 else 88)
    fun noiseReduction(ear: TransparencyEar) = value(if (ear == TransparencyEar.LEFT) 48 else 96)
    fun conversationBoost(ear: TransparencyEar) = value(if (ear == TransparencyEar.LEFT) 44 else 92) > .5f
    fun bytes(): ByteArray = original.copyOf()

    fun edited(edit: TransparencyEdit): TransparencySettings {
        val copy = original.copyOf()
        val output = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN)
        fun put(offset: Int, value: Float, low: Float = -1f, high: Float = 1f) {
            require(value.isFinite() && value >= low - EPSILON && value <= high + EPSILON) { "Value outside supported range" }
            output.putFloat(offset, value.coerceIn(low, high))
        }
        when (edit) {
            is TransparencyEdit.Enabled -> put(0, if (edit.value) 1f else 0f)
            is TransparencyEdit.Amplification -> {
                require(edit.value.isFinite() && abs(edit.value) <= amplificationLimit + EPSILON)
                put(36, edit.value - balance)
                put(84, edit.value + balance)
            }
            is TransparencyEdit.Balance -> {
                require(edit.value.isFinite() && abs(edit.value) <= balanceLimit + EPSILON)
                put(36, amplification - edit.value)
                put(84, amplification + edit.value)
            }
            is TransparencyEdit.Tone -> put(if (edit.ear == TransparencyEar.LEFT) 40 else 88, edit.value)
            is TransparencyEdit.NoiseReduction -> put(if (edit.ear == TransparencyEar.LEFT) 48 else 96, edit.value, 0f, 1f)
            is TransparencyEdit.ConversationBoost -> put(if (edit.ear == TransparencyEar.LEFT) 44 else 92, if (edit.value) 1f else 0f)
        }
        return decode(copy)
    }

    /** Compare only edited coordinates. Firmware may update unrelated settings during the readback. */
    fun confirms(edit: TransparencyEdit, requested: TransparencySettings): Boolean = when (edit) {
        is TransparencyEdit.Enabled -> enabled == requested.enabled
        is TransparencyEdit.Amplification, is TransparencyEdit.Balance ->
            close(leftAmplification, requested.leftAmplification) && close(rightAmplification, requested.rightAmplification)
        is TransparencyEdit.Tone -> close(tone(edit.ear), requested.tone(edit.ear))
        is TransparencyEdit.NoiseReduction -> close(noiseReduction(edit.ear), requested.noiseReduction(edit.ear))
        is TransparencyEdit.ConversationBoost -> conversationBoost(edit.ear) == requested.conversationBoost(edit.ear)
    }

    companion object {
        const val MIN_BYTES = 100
        const val MAX_BYTES = 512
        private const val EPSILON = .00001f
        private fun close(a: Float, b: Float) = abs(a - b) <= .001f

        fun decode(bytes: ByteArray): TransparencySettings {
            require(bytes.size in MIN_BYTES..MAX_BYTES) { "Incomplete or oversized transparency value" }
            val value = TransparencySettings(bytes.copyOf())
            // Validate the complete known body, including EQ; opaque extensions remain untouched.
            for (offset in 0 until MIN_BYTES step 4) require(value.value(offset).isFinite()) { "Invalid transparency value" }
            for (offset in listOf(0, 44, 48, 92, 96)) require(value.value(offset) in 0f..1f)
            for (offset in listOf(36, 40, 84, 88)) require(value.value(offset) in -1f..1f)
            return value
        }
    }
}
