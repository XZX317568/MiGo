package me.hyperpods.bridge.preferences

import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import java.io.InputStream
import java.io.StringReader
import java.io.StringWriter

/** The file contains choices, never connection identity, headset values or runtime authority. */
internal data class PhonePreferences(
    val lidPopup: Boolean? = null,
    val batteryIsland: Boolean? = null,
    val caseAlert: Boolean? = null,
    val multiDevice: Boolean? = null,
    val automaticAudioReturn: Boolean? = null,
    val peerIsland: Boolean? = null
)

internal data class HeadPreferences(
    val calls: Boolean? = null,
    val notifications: Boolean? = null,
    val reversed: Boolean? = null,
    val lockMode: Int? = null,
    val apps: Set<String>? = null
)

internal data class DevicePreferences(
    val automaticConnection: Boolean? = null,
    val single: Int? = null,
    val double: Int? = null,
    val triple: Int? = null
) {
    fun values(): Map<String, Any> = buildMap {
        automaticConnection?.let { put("automatic_connection", it) }
        single?.let { put("stem_single", it) }
        double?.let { put("stem_double", it) }
        triple?.let { put("stem_triple", it) }
    }
}

internal data class LocalPreferenceTransfer(
    val sourceVersion: String,
    val phone: PhonePreferences? = null,
    val head: HeadPreferences? = null,
    val device: DevicePreferences? = null
)

/** Closed, versioned schema. Reject a whole document before any setting is touched. */
internal object LocalPreferenceCodec {
    const val MAX_BYTES = 65_536
    private const val FORMAT = "hyperpods-local-preferences"
    private val version = Regex("[A-Za-z0-9+._-]{1,96}")
    private val packageName = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")

    fun validate(value: LocalPreferenceTransfer) {
        require(version.matches(value.sourceVersion))
        require(value.phone != null || value.head != null || value.device != null)
        value.phone?.let { require(listOf(it.lidPopup, it.batteryIsland, it.caseAlert,
            it.multiDevice, it.automaticAudioReturn, it.peerIsland).any { v -> v != null }) }
        value.head?.let {
            require(it.calls != null || it.notifications != null || it.reversed != null || it.lockMode != null || it.apps != null)
            require(it.lockMode == null || it.lockMode in 0..2)
            require(it.apps == null || it.apps.size <= 200 &&
                it.apps.all { p -> p.length <= 255 && packageName.matches(p) })
        }
        value.device?.let {
            require(it.values().isNotEmpty())
            require(listOf(it.single, it.double, it.triple).all { n -> n == null || n in 0..4 })
        }
    }

    fun read(input: InputStream): LocalPreferenceTransfer {
        val bytes = input.readBytesBounded()
        val text = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        return decode(text)
    }

    fun decode(text: String): LocalPreferenceTransfer {
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        JsonReader(StringReader(text)).use { reader ->
            var format: String? = null
            var schema: Int? = null
            var source: String? = null
            var phone: PhonePreferences? = null
            var head: HeadPreferences? = null
            var device: DevicePreferences? = null
            reader.fields { key ->
                when (key) {
                    "format" -> format = reader.string()
                    "version" -> schema = reader.integer()
                    "source_version" -> source = reader.string()
                    "phone" -> {
                        var popup: Boolean? = null; var island: Boolean? = null
                        var alert: Boolean? = null; var multi: Boolean? = null
                        var automaticReturn: Boolean? = null
                        var peerIsland: Boolean? = null
                        reader.fields { name ->
                            when (name) {
                                "lid_popup" -> popup = reader.boolean()
                                "battery_island" -> island = reader.boolean()
                                "case_alert" -> alert = reader.boolean()
                                "multi_device" -> multi = reader.boolean()
                                "automatic_audio_return" -> automaticReturn = reader.boolean()
                                "peer_island" -> peerIsland = reader.boolean()
                                else -> error("Unknown phone field")
                            }
                        }
                        phone = PhonePreferences(popup, island, alert, multi, automaticReturn, peerIsland)
                    }
                    "head" -> {
                        var calls: Boolean? = null; var notifications: Boolean? = null
                        var reversed: Boolean? = null; var lock: Int? = null
                        var apps: Set<String>? = null
                        reader.fields { name ->
                            when (name) {
                                "calls" -> calls = reader.boolean()
                                "notifications" -> notifications = reader.boolean()
                                "reversed" -> reversed = reader.boolean()
                                "lock_mode" -> lock = reader.integer()
                                "apps" -> {
                                    val list = linkedSetOf<String>()
                                    require(reader.peek() == JsonToken.BEGIN_ARRAY)
                                    reader.beginArray()
                                    var count = 0
                                    while (reader.hasNext()) {
                                        require(++count <= 200)
                                        require(list.add(reader.string()))
                                    }
                                    reader.endArray()
                                    apps = list
                                }
                                else -> error("Unknown head field")
                            }
                        }
                        head = HeadPreferences(calls, notifications, reversed, lock, apps)
                    }
                    "device" -> {
                        var auto: Boolean? = null; var single: Int? = null
                        var double: Int? = null; var triple: Int? = null
                        reader.fields { name ->
                            when (name) {
                                "automatic_connection" -> auto = reader.boolean()
                                "stem_single" -> single = reader.integer()
                                "stem_double" -> double = reader.integer()
                                "stem_triple" -> triple = reader.integer()
                                else -> error("Unknown device field")
                            }
                        }
                        device = DevicePreferences(auto, single, double, triple)
                    }
                    else -> error("Unknown document field")
                }
            }
            require(format == FORMAT && schema == 1 && source != null)
            require(reader.peek() == JsonToken.END_DOCUMENT)
            return LocalPreferenceTransfer(source!!, phone, head, device).also(::validate)
        }
    }

    fun encode(value: LocalPreferenceTransfer): String {
        validate(value)
        val text = StringWriter()
        JsonWriter(text).use { writer ->
            writer.setIndent("  ")
            writer.beginObject().name("format").value(FORMAT).name("version").value(1)
                .name("source_version").value(value.sourceVersion)
            value.phone?.let {
                writer.name("phone").beginObject()
                writer.put("lid_popup", it.lidPopup); writer.put("battery_island", it.batteryIsland)
                writer.put("case_alert", it.caseAlert); writer.put("multi_device", it.multiDevice)
                writer.put("automatic_audio_return", it.automaticAudioReturn)
                writer.put("peer_island", it.peerIsland)
                writer.endObject()
            }
            value.head?.let {
                writer.name("head").beginObject()
                writer.put("calls", it.calls); writer.put("notifications", it.notifications)
                writer.put("reversed", it.reversed); writer.put("lock_mode", it.lockMode)
                it.apps?.let { apps ->
                    writer.name("apps").beginArray()
                    apps.sorted().forEach(writer::value)
                    writer.endArray()
                }
                writer.endObject()
            }
            value.device?.let {
                writer.name("device").beginObject()
                writer.put("automatic_connection", it.automaticConnection)
                writer.put("stem_single", it.single); writer.put("stem_double", it.double); writer.put("stem_triple", it.triple)
                writer.endObject()
            }
            writer.endObject()
        }
        return (text.toString() + "\n").also { require(it.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) }
    }

    private fun JsonReader.fields(read: (String) -> Unit) {
        require(peek() == JsonToken.BEGIN_OBJECT)
        beginObject()
        val seen = hashSetOf<String>()
        while (hasNext()) {
            val name = nextName()
            require(seen.add(name))
            read(name)
        }
        endObject()
    }
    private fun JsonReader.string(): String { require(peek() == JsonToken.STRING); return nextString() }
    private fun JsonReader.boolean(): Boolean { require(peek() == JsonToken.BOOLEAN); return nextBoolean() }
    private fun JsonReader.integer(): Int {
        require(peek() == JsonToken.NUMBER)
        val raw = nextString()
        require(raw.matches(Regex("0|[1-9][0-9]*")))
        return requireNotNull(raw.toIntOrNull())
    }
    private fun JsonWriter.put(name: String, value: Boolean?) { if (value != null) name(name).value(value) }
    private fun JsonWriter.put(name: String, value: Int?) { if (value != null) name(name).value(value) }
    private fun InputStream.readBytesBounded(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val count = read(buffer, 0, minOf(buffer.size, MAX_BYTES + 1 - out.size()))
            if (count < 0) return out.toByteArray()
            require(count > 0)
            out.write(buffer, 0, count)
            require(out.size() <= MAX_BYTES)
        }
    }
}
