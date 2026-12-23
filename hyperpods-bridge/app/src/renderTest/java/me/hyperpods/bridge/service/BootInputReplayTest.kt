package me.hyperpods.bridge.service

import android.app.ActivityManager
import android.app.Application
import android.content.pm.PackageManager
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Component admission complements the receiver behavior in BootRecoveryReceiverReplayTest. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE, application = Application::class)
class BootInputReplayTest {
    private fun sourceManifest(): File {
        System.getProperty("hyperpods.replay.manifest")?.let { return File(it) }
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val source = File(dir, "src/main/AndroidManifest.xml")
            if (source.isFile) return source
            dir = dir.parentFile
        }
        error("source manifest missing")
    }

    @Test fun frameworkAllowsSystemAndOwnRetryButRefusesOtherApplicationUids() {
        val ns = "http://schemas.android.com/apk/res/android"
        val document = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(sourceManifest())
        val receivers = document.getElementsByTagName("receiver")
        val boot = (0 until receivers.length).map { receivers.item(it) as org.w3c.dom.Element }
            .single { it.getAttributeNS(ns, "name") == ".service.BootReceiver" }
        val exported = boot.getAttributeNS(ns, "exported").toBoolean()
        val permission = boot.getAttributeNS(ns, "permission").takeIf { it.isNotBlank() }
        val check = ActivityManager::class.java.getDeclaredMethod("checkComponentPermission",
            String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        fun admitted(uid: Int) = check.invoke(null, permission, uid, 12001, exported) as Int
        assertEquals("system boot/update sender remains admitted", PackageManager.PERMISSION_GRANTED, admitted(1000))
        assertEquals("the App-owned PendingIntent remains admitted", PackageManager.PERMISSION_GRANTED, admitted(12001))
        assertEquals("private retry must not be exposed to another App",
            PackageManager.PERMISSION_DENIED, admitted(12002))
    }
}
