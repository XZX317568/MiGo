package me.hyperpods.bridge.ui

import me.hyperpods.bridge.NoiseMode
import org.json.JSONArray
import org.json.JSONObject

internal object WorkbenchScenarios {
    val names = listOf("normal", "delayed", "stale", "rapid", "send_failure", "timeout", "reconnect", "drag_refresh")

    fun scenario(name: String): JSONObject {
        require(name in names)
        val events = JSONArray()
        fun add(at: Int, kind: String, value: Any? = null) {
            events.put(JSONObject().put("atMs", at).put("kind", kind).apply {
                if (value != null) put("value", value)
            })
        }
        var end = 1200
        var expectedMode = NoiseMode.ADAPTIVE
        var requests = 1
        var attempts = 1
        var phase = "observed_match"
        when (name) {
            "normal" -> {
                listOf(3, 1, 3, 2, 0).forEachIndexed { index, mode -> add(index * 700, "tap", mode) }
                end = 3500; expectedMode = 0; requests = 5; attempts = 5
            }
            "delayed" -> { add(0, "delay", 650); add(20, "tap", 3) }
            "stale" -> {
                add(0, "delay", -1); add(20, "tap", 3); add(120, "report", 2)
                add(350, "tap", 1); add(450, "report", 3); add(700, "report", 1)
                expectedMode = 1; requests = 2; attempts = 2
            }
            "rapid" -> {
                add(0, "delay", 180)
                listOf(3, 1, 3, 2).forEachIndexed { index, mode -> add(20 + index * 65, "tap", mode) }
                expectedMode = 2; requests = 4; attempts = 4
            }
            "send_failure" -> {
                add(0, "fail", true); add(20, "tap", 3)
                expectedMode = 2; requests = 0; phase = "send_failed"
            }
            "timeout" -> {
                add(0, "delay", -1); add(20, "tap", 3)
                end = 4700; expectedMode = 2; phase = "expired_no_new_report"
            }
            "reconnect" -> {
                add(0, "delay", -1); add(20, "tap", 3); add(150, "connected", false)
                add(400, "connected", true); add(550, "old_session_report", 3)
                add(700, "delay", 80); add(750, "tap", 1)
                end = 1400; expectedMode = 1; requests = 2; attempts = 2
            }
            "drag_refresh" -> {
                add(100, "down", 50); add(220, "move", 65); add(260, "refresh")
                add(350, "move", 80); add(450, "up", 80); add(550, "refresh")
                requests = 0; attempts = 0; phase = "idle"
            }
        }
        return JSONObject().put("schema", 1).put("origin", "synthetic").put("name", name)
            .put("initialMode", if (name == "drag_refresh") 3 else 2)
            .put("durationMs", end).put("events", events)
            .put("expected", JSONObject().put("mode", expectedMode).put("writes", requests)
                .put("attempts", attempts).put("phase", phase)
                .apply { if (name == "drag_refresh") put("strength", 80) })
    }

    fun parse(text: String): JSONObject {
        require(text.length <= 65536)
        val value = JSONObject(text)
        require(value.getInt("schema") == 1)
        require(value.getString("origin") in listOf("synthetic", "recorded"))
        require(value.getString("name").matches(Regex("[a-zA-Z0-9_-]{1,64}")))
        require(value.getInt("initialMode") in 0..3)
        val duration = value.getLong("durationMs")
        require(duration in 100..30000)
        val events = value.getJSONArray("events")
        require(events.length() in 1..200)
        var previous = 0L
        repeat(events.length()) { index ->
            val event = events.getJSONObject(index)
            val at = event.getLong("atMs")
            require(at in previous..duration)
            previous = at
            when (event.getString("kind")) {
                "tap", "report", "old_session_report" -> require(event.getInt("value") in 0..3)
                "down", "move", "up" -> require(event.getInt("value") in 0..100)
                "delay" -> require(event.getLong("value") in -1..10000)
                "connected", "fail" -> event.getBoolean("value")
                "refresh" -> Unit
                else -> error("Unsupported replay event")
            }
        }
        return value
    }
}
