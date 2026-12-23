package me.hyperpods.bridge.testing

import java.io.File

/** Logical source units. A unit is an explicit, ordered file list (paths relative to src/main/java/me/hyperpods/bridge).
 *  When code is extracted out of the anchor file, ADD the new file here — tests then keep seeing it. */
enum class SourceUnit(vararg val paths: String) {
    PROTOCOL_SESSION("protocol/ProtocolSession.kt"),
    MAIN_ACTIVITY("ui/MainActivity.kt"),
    SETTINGS_INJECTOR("xposed/SettingsInjector.kt", "xposed/HostViewQuery.kt", "xposed/NativeModeRowPainter.kt"),
}

object SourceTree {
    private const val BASE = "src/main/java/me/hyperpods/bridge"

    /** Module dir = first ancestor of user.dir containing src/main/AndroidManifest.xml
     *  (accepts "<dir>/hyperpods-bridge/app" and "<dir>/app" like DailyPathGuardTest's search). */
    val moduleRoot: File by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return@lazy dir
            dir = dir.parentFile
        }
        throw AssertionError("SourceTree: module root not found (user.dir=" + System.getProperty("user.dir") + ")")
    }

    /** Exact single file, path relative to src/main/java/me/hyperpods/bridge. */
    fun read(path: String): String {
        val f = File(moduleRoot, "$BASE/$path")
        if (!f.isFile) throw AssertionError("SourceTree: missing " + f.absolutePath)
        val text = f.readText()
        if (text.isEmpty()) throw AssertionError("SourceTree: empty " + f.absolutePath)
        return text
    }

    /** All files of the unit concatenated in declared order, each preceded by a marker comment. */
    fun unit(unit: SourceUnit): String {
        val sb = StringBuilder()
        for (p in unit.paths) {
            sb.append("\n// ==== SourceTree: ").append(p).append(" ====\n")
            sb.append(read(p))
        }
        return sb.toString()
    }
}