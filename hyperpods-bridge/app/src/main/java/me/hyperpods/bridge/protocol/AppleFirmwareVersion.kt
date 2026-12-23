package me.hyperpods.bridge.protocol

/** Formats the short build label carried by AACP INFORMATION and older metadata caches. */
object AppleFirmwareVersion {
    private val shortVersion = Regex("[0-9]+[A-Za-z][0-9]+[a-z]?")

    fun format(value: String): String {
        val text = value.trim()
        return decodePacked(text) ?: text
    }

    /** Prefer a build label over the dotted internal version in the other INFORMATION fields. */
    fun select(vararg values: String): String? {
        val versions = values.map(String::trim).filter(String::isNotEmpty)
        return versions.firstOrNull { shortVersion.matches(it) }
            ?: versions.firstNotNullOfOrNull(::decodePacked)
            ?: versions.firstOrNull()
    }

    private fun decodePacked(text: String): String? {
        if (text.isEmpty() || text.any { it !in '0'..'9' }) return null
        val packed = text.toIntOrNull()?.takeIf { it in 0x100000..0xFFFFFFF } ?: return null
        val majorBcd = packed ushr 20
        val tens = majorBcd ushr 4
        val ones = majorBcd and 0xF
        if (tens > 9 || ones > 9) return null
        val major = tens * 10 + ones
        val train = 'A' + ((packed ushr 16) and 0xF)
        val build = (packed ushr 4) and 0xFFF
        val suffix = packed and 0xF
        return "$major$train$build" + if (suffix == 0) "" else ('a' + suffix - 1).toString()
    }
}
