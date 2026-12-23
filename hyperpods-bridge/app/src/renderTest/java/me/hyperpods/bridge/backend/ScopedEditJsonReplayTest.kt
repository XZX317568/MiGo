package me.hyperpods.bridge.backend

import android.app.Application
import java.io.File
import java.lang.reflect.InvocationTargetException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises all public codecs, including malformed cross-schema input and exact wire output. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class ScopedEditJsonReplayTest {
    private val address = "aA:Bb:CC:dd:EE:ff"
    private val session = Long.MAX_VALUE
    private data class Codec(val name: String, val edits: List<Any>)
    private val codecs get() = listOf(
        Codec("ScopedStrengthEditCodec", listOf(ScopedStrengthEdit(address, session, 0), ScopedStrengthEdit(address, 1, 100))),
        Codec("ScopedToneEditCodec", listOf(ScopedToneEdit(address, session, 100), ScopedToneEdit(address, 1, 0))),
        Codec("SharedListeningMaskEditCodec", listOf(SharedListeningMaskEdit(address, session, 1, 15))),
        Codec("SharedEqEditCodec", listOf(SharedEqEdit(address, session, SharedEqValue(false, 0, 50, 100),
            SharedEqValue(true, 100, 0, 50)))),
        Codec("ScopedNoiseModeEditCodec", listOf(ScopedNoiseModeEdit(address, session, 0, "click-1", false),
            ScopedNoiseModeEdit(address, 1, 3, "t".repeat(128), true))),
        Codec("ScopedGestureEditCodec", listOf(ScopedGestureEdit.Actions(address, session, 0, 1),
            ScopedGestureEdit.Modes(address, session, 15)) + HoldActionSource.entries.map {
                ScopedGestureEdit.Side(address, session, false, 1, HoldActionValue(0, it))
            })
    )

    private fun type(name: String, loader: ClassLoader = javaClass.classLoader!!) =
        Class.forName("me.hyperpods.bridge.backend.$name", true, loader)
    private fun encode(type: Class<*>, edit: Any): String =
        type.methods.single { it.name == "encode" }.invoke(type.getField("INSTANCE").get(null), edit) as String
    private fun decode(type: Class<*>, json: String): Any =
        type.getMethod("decode", String::class.java).invoke(type.getField("INSTANCE").get(null), json)!!
    private fun value(result: Any): Any? = if (result.javaClass.simpleName == "Edit")
        result.javaClass.getMethod("getValue").invoke(result) else null

    @Test fun everySchemaRetainsExactTypesScopeAndMalformedInputClassification() {
        for (codec in codecs) {
            val type = type(codec.name)
            for (edit in codec.edits) {
                val json = encode(type, edit)
                assertEquals(edit, value(decode(type, json)))
                assertEquals(edit, value(decode(type, " \n$json\t")))
                for (input in malformed(json)) {
                    assertEquals("${codec.name}: $input", "Invalid", decode(type, input).javaClass.simpleName)
                }
                for (input in listOf("{}", "{\"schema\":\"future.v9\"}",
                    JSONObject(json).put("schema", "future.v9").put("address", false).toString())) {
                    assertEquals("Unsupported schema before field validation", "Unsupported",
                        decode(type, input).javaClass.simpleName)
                }
            }
        }
    }

    @Test fun invalidEncoderValuesRemainRejected() {
        val edits = listOf(
            "ScopedStrengthEditCodec" to ScopedStrengthEdit(address, 0, 50),
            "ScopedStrengthEditCodec" to ScopedStrengthEdit(address, 1, 101),
            "ScopedToneEditCodec" to ScopedToneEdit("device", 1, 50),
            "ScopedToneEditCodec" to ScopedToneEdit(address, 1, -1),
            "SharedListeningMaskEditCodec" to SharedListeningMaskEdit(address, 1, 0, 1),
            "SharedEqEditCodec" to SharedEqEdit(address, 1, SharedEqValue(true, -1, 50, 100), SharedEqValue.RECOMMENDED),
            "ScopedNoiseModeEditCodec" to ScopedNoiseModeEdit(address, 1, 4, "token"),
            "ScopedNoiseModeEditCodec" to ScopedNoiseModeEdit(address, 1, 0, " "),
            "ScopedGestureEditCodec" to ScopedGestureEdit.Actions(address, 1, 2, 0),
            "ScopedGestureEditCodec" to ScopedGestureEdit.Side(address, 1, true, 1, HoldActionValue(2, HoldActionSource.LOCAL)),
            "ScopedGestureEditCodec" to ScopedGestureEdit.Modes(address, 1, 16)
        )
        for ((name, edit) in edits) {
            try { encode(type(name), edit); fail("Accepted $edit") }
            catch (error: InvocationTargetException) { assertTrue(error.cause is IllegalArgumentException) }
        }
    }

    @Test fun deviceSwitchesCarryTheirOwnAddressAndPhysicalSession() {
        for (id in listOf("ear_detection", "hearing_aid", "in_case_tone", "multi_device", "automatic_audio_return", "hrm")) {
            val edit = ScopedBooleanEdit(address, session, id, true)
            val json = ScopedBooleanEditCodec.encode(edit)
            assertEquals(ScopedBooleanEditCodec.Decoded.Edit(edit), ScopedBooleanEditCodec.decode(json))
            for (bad in malformed(json) + JSONObject(json).put("id", "auto_connect").toString()) {
                assertEquals(bad, ScopedBooleanEditCodec.Decoded.Invalid, ScopedBooleanEditCodec.decode(bad))
            }
        }
    }

    @Test fun booleanEditsRequireTypedValueAndAnExplicitSupportedSetting() {
        for (id in listOf("adaptive_volume", "conversation")) {
            val edit = ScopedBooleanEdit(address, session, id, true)
            val json = ScopedBooleanEditCodec.encode(edit)
            assertEquals(ScopedBooleanEditCodec.Decoded.Edit(edit), ScopedBooleanEditCodec.decode(json))
            for (bad in malformed(json) + listOf(
                JSONObject(json).put("id", "multi_device").toString(),
                JSONObject(json).put("target", "true").toString(),
                JSONObject(json).put("target", 1).toString())) {
                assertEquals(bad, ScopedBooleanEditCodec.Decoded.Invalid, ScopedBooleanEditCodec.decode(bad))
            }
        }
    }

    @Test fun frozenCompiledCodecsMatchTheNewWireBytesAndAllDecodeOutcomes() {
        // Optional baseline comes from the frozen nativeperf1 build, outside production/test
        // source. The ordinary tests above remain standalone on a clean checkout.
        val path = System.getenv("HP_SCOPED_CODEC_BASELINE")
        assumeNotNull(path)
        val root = File(path!!)
        val names = codecs.map { "me.hyperpods.bridge.backend.${it.name}" }
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (names.none { name == it || name.startsWith(it + "$" ) }) return super.loadClass(name, resolve)
                val loaded = findLoadedClass(name) ?: File(root, name.replace('.', '/') + ".class").readBytes().let {
                    defineClass(name, it, 0, it.size)
                }
                if (resolve) resolveClass(loaded)
                return loaded
            }
        }
        var checked = 0
        for (codec in codecs) {
            val old = type(codec.name, loader)
            val current = type(codec.name)
            for (edit in codec.edits) {
                val json = encode(old, edit)
                assertEquals("Wire bytes for $edit", json, encode(current, edit))
                val inputs = listOf(json, " \n$json\t", "{}", "{\"schema\":\"future.v9\"}") +
                    malformed(json) + mutateFields(JSONObject(json))
                for (input in inputs) {
                    val expected = decode(old, input)
                    val actual = decode(current, input)
                    assertEquals("${codec.name}: $input", expected.javaClass.simpleName, actual.javaClass.simpleName)
                    assertEquals("${codec.name}: $input", value(expected), value(actual))
                    checked++
                }
            }
        }
        println("Frozen codec comparison: $checked inputs, exact encode bytes and decoded classifications/values match")
        File(root.parentFile, "codec-differential.txt").writeText("$checked inputs; all matched\n")
    }

    private fun malformed(json: String): List<String> = buildList {
        addAll(listOf("", "[]", "null", "$json {}", "$json trailing", " ".repeat(1025)))
        add(JSONObject(json).put("extra", true).toString())
        for (key in listOf("address", "session")) add(JSONObject(json).apply { remove(key) }.toString())
        for (value in listOf<Any>(JSONObject.NULL, true, 10, "", "AA:BB:CC:DD:EE", "GG:BB:CC:DD:EE:FF"))
            add(JSONObject(json).put("address", value).toString())
        for (value in listOf<Any>(JSONObject.NULL, true, "17", 1.5, 0L, -1L, Double.MAX_VALUE))
            add(JSONObject(json).put("session", value).toString())
        val obj = JSONObject(json)
        for (key in obj.keys().asSequence().filter { it !in setOf("schema", "address", "session") }.toList())
            add(JSONObject(json).apply { remove(key) }.toString())
    }

    private fun mutateFields(obj: JSONObject): List<String> = buildList {
        val replacements = listOf<Any>(JSONObject.NULL, "", "17", "true", false, true, -1, 0, 1, 15, 100,
            101, Long.MAX_VALUE, Long.MIN_VALUE, 1.5, JSONObject(), org.json.JSONArray())
        for (key in obj.keys().asSequence().toList()) {
            replacements.forEach { add(JSONObject(obj.toString()).put(key, it).toString()) }
            val nested = obj.opt(key) as? JSONObject ?: continue
            for (field in nested.keys().asSequence().toList()) {
                replacements.forEach {
                    add(JSONObject(obj.toString()).put(key, JSONObject(nested.toString()).put(field, it)).toString())
                }
            }
        }
    }
}
