/*
 * LibrePods - AirPods liberated from Apple's ecosystem
 * Copyright (C) 2025 LibrePods contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms
 * of the GNU General Public License as published by the Free Software Foundation, either
 * version 3 of the License, or (at your option) any later version.
 * This program is distributed WITHOUT ANY WARRANTY; without even the implied warranty
 * of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public
 * License for more details. <https://www.gnu.org/licenses/>.
 *
 * Derived from utils/GestureDetector.kt at https://github.com/librepods-org/librepods.
 * HyperPods extracts deterministic detection from the service/audio lifecycle and adds
 * bounded monotonic windows, identity checks, axis isolation and explicit rearming.
 */
package me.hyperpods.bridge.protocol

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Input and result only: no Android, playback, calls, messages, timers or global service. */
class HeadGestureDetector {
    private data class Extreme(val value: Double, val at: Long)

    private class Axis {
        val smoothing = ArrayDeque<Double>()
        val history = ArrayDeque<Pair<Long, Double>>()
        val extremes = ArrayDeque<Extreme>()
        private var increasing: Boolean? = null

        fun clear() { smoothing.clear(); history.clear(); extremes.clear(); increasing = null }

        fun add(value: Int, at: Long) {
            smoothing.addLast(value.toDouble())
            if (smoothing.size > 3) smoothing.removeFirst()
            val smooth = smoothing.average()
            val previous = history.lastOrNull()?.second
            history.addLast(at to smooth)
            while (history.size > 100 || history.first().first < at - WINDOW_MS) history.removeFirst()
            while (extremes.isNotEmpty() && extremes.first().at < at - WINDOW_MS) extremes.removeFirst()
            if (previous == null || history.size < 4) return
            val n = history.size
            val v0 = history[n - 4].second
            val v1 = history[n - 3].second
            val v2 = history[n - 2].second
            val v3 = history[n - 1].second
            val mean = (v0 + v1 + v2 + v3) * 0.25
            val d0 = v0 - mean; val d1 = v1 - mean; val d2 = v2 - mean; val d3 = v3 - mean
            val variance = (d0 * d0 + d1 * d1 + d2 * d2 + d3 * d3) * 0.25
            val threshold = max(50.0, min(150.0, variance / 3))
            val rising = increasing ?: (smooth > previous)
            if ((rising && smooth < previous - threshold) || (!rising && smooth > previous + threshold)) {
                if (abs(previous) > 400) extremes.addLast(Extreme(previous, at))
                increasing = !rising
            } else increasing = rising
        }

        fun confidence(other: Axis): Double {
            if (extremes.size < 3) return 0.0
            val intervals = extremes.takeLast(6).zipWithNext { a, b -> (b.at - a.at).toDouble() }
            val required = if (intervals.average() < 300.0) 4 else 3
            if (extremes.size < required) return 0.0
            val recent = extremes.takeLast(required)
            // Deliberate back-and-forth motion must cross neutral on every turn.
            if (recent.zipWithNext().any { (a, b) -> (a.value > 0) == (b.value > 0) }) return 0.0
            val periods = recent.zipWithNext { a, b -> (b.at - a.at).toDouble() }
            if (periods.any { it < 80 || it > 850 }) return 0.0
            val amplitude = recent.map { abs(it.value) }.average()
            val otherAmplitude = other.history.filter { it.first >= recent.first().at }
                .map { abs(it.second) }.maxOrNull() ?: 0.0
            // The upstream confidence alone also accepted equally large diagonal/walking motion.
            if (amplitude < otherAmplitude * 1.6) return 0.0
            val averagePeriod = periods.average()
            val rhythm = max(0.0, 1 - min(1.0, periods.map {
                val ratio = it / averagePeriod - 1; ratio * ratio
            }.average() / 0.5))
            val isolation = min(1.0, amplitude / (otherAmplitude + 0.1) * 1.2)
            return min(1.0, amplitude / 600) * 0.4 + rhythm * 0.2 + 0.2 + isolation * 0.2
        }
    }

    private val horizontal = Axis()
    private val vertical = Axis()
    private var identity: Triple<String, Long, Long>? = null
    private var lastAt = -1L
    private var lastCalibrationAtMs: Long? = null
    private var cooldownUntil = 0L
    private var quietSince = -1L
    private var armed = true

    fun reset() {
        clearMotion()
        identity = null
        lastAt = -1
        lastCalibrationAtMs = null
        cooldownUntil = 0
        quietSince = -1
        armed = true
    }

    fun accept(sample: HeadTrackingSample, nowMs: Long): HeadGesture? {
        if (sample.address.isBlank() || sample.timestampMs < 0 || sample.timestampMs > nowMs ||
            nowMs - sample.timestampMs > MAX_SAMPLE_AGE_MS) return null
        val key = Triple(sample.address.uppercase(), sample.sessionId, sample.wearGeneration)
        if (key != identity) { reset(); identity = key }
        if (sample.timestampMs <= lastAt) return null
        if (abs(sample.horizontal.toLong()) > 6000 || abs(sample.vertical.toLong()) > 6000) {
            clearMotion()
            quietSince = -1
            lastAt = sample.timestampMs
            return null
        }
        val crossedCalibration = sample.lastCalibrationAtMs?.let {
            it != lastCalibrationAtMs && it in lastAt..sample.timestampMs
        } == true
        if (crossedCalibration) lastCalibrationAtMs = sample.lastCalibrationAtMs
        if (crossedCalibration || (lastAt >= 0 && sample.timestampMs - lastAt > MAX_SAMPLE_GAP_MS)) {
            clearMotion(); quietSince = -1
        }
        lastAt = sample.timestampMs
        if (!armed) {
            if (abs(sample.horizontal) <= 250 && abs(sample.vertical) <= 250) {
                if (quietSince < 0) quietSince = sample.timestampMs
                if (sample.timestampMs >= cooldownUntil && sample.timestampMs - quietSince >= 200) {
                    armed = true; clearMotion()
                }
            } else quietSince = -1
            return null
        }
        horizontal.add(sample.horizontal, sample.timestampMs)
        vertical.add(sample.vertical, sample.timestampMs)
        val nod = vertical.confidence(horizontal)
        val shake = horizontal.confidence(vertical)
        val result = when {
            nod >= 0.7 && shake < 0.7 -> HeadGesture.NOD
            shake >= 0.7 && nod < 0.7 -> HeadGesture.SHAKE
            else -> null
        }
        if (result != null) {
            clearMotion(); armed = false; quietSince = -1
            cooldownUntil = sample.timestampMs + 900
        }
        return result
    }

    private fun clearMotion() { horizontal.clear(); vertical.clear() }

    private companion object {
        const val WINDOW_MS = 2_200L
        const val MAX_SAMPLE_AGE_MS = 300L
        const val MAX_SAMPLE_GAP_MS = 350L
    }
}
