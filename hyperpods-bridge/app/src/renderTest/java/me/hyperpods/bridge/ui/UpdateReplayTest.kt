package me.hyperpods.bridge.ui

import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.net.Uri
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.R
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.cert.Certificate
import java.util.concurrent.Executor
import javax.net.ssl.HttpsURLConnection

/** No real sockets or devices. Drive production HTTP, APK identity and recovery boundaries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class UpdateReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val version = "v1.10.0"
    private val artifact = "MiGo-1.10.0-debug.apk"
    private val api = "https://api.github.com/repos/XZX317568/MiGo/releases"
    private val base = "https://github.com/XZX317568/MiGo/releases/download/$version/"
    private val cdn = "https://release-assets.githubusercontent.com/github-production-release-asset/10/abc-123?fixture=1"
    private val calls = mutableListOf<String>()
    private val pending = ArrayDeque<Runnable>()
    private val answers = ArrayDeque<Response>()
    private var checked = 0
    private val restored get() = File(app.filesDir, "migo-updates/release.apk")
    private val partial get() = File(app.filesDir, "migo-update-partial.apk")
    private val record get() = app.getSharedPreferences("migo_update", 0)

    private fun saved(tag: String = version) {
        record.edit().putString("tag", tag).putString("asset", artifact).putLong("bytes", 4).commit()
    }

    private data class Response(val code: Int, val body: String = "", val redirect: String? = null,
        val disconnectAfterBody: Boolean = false)
    private class Fake(uri: URI, private val answer: Response) : HttpsURLConnection(uri.toURL()) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getResponseCode(): Int {
            assertFalse(instanceFollowRedirects)
            assertFalse(useCaches)
            assertTrue(connectTimeout > 0 && readTimeout > 0)
            return answer.code
        }
        override fun getHeaderField(name: String?) = if (name == "Location") answer.redirect else null
        override fun getContentLengthLong() = -1L
        override fun getInputStream() = object : ByteArrayInputStream(answer.body.toByteArray()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (available() == 0 && answer.disconnectAfterBody) throw IOException("connection lost")
                return super.read(bytes, offset, length)
            }
        }
    }

    private fun connect(uri: URI): Fake {
        calls += uri.toString()
        return Fake(uri, answers.removeFirst())
    }
    private fun client() = UpdateClient(::connect)
    private fun session() = UpdateSession(Executor { pending.addLast(it) }, ::client)
    private fun transferClient() = TransferClient(::connect)
    private fun transfer() = TransferSession(app, Executor { pending.addLast(it) }, ::transferClient) { _, file, release ->
        checked++
        assertEquals(artifact, release.asset)
        if (file.readText() != "ABCD") throw UpdateFailure(UpdateIssue.SIGNATURE)
    }
    private fun drain() {
        while (pending.isNotEmpty()) pending.removeFirst().run()
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun file(name: String = artifact, size: Long = 4, url: String = base + name) = JSONObject()
        .put("name", name).put("state", "uploaded").put("size", size).put("browser_download_url", url)
    private fun json(vararg assets: JSONObject) = JSONObject().put("tag_name", version).put("body", "Real notes")
        .put("prerelease", false).put("draft", false).put("assets", JSONArray(assets.toList())).toString()
    private fun rejected(reason: UpdateIssue, call: () -> Unit) {
        assertEquals(reason, assertThrows(UpdateFailure::class.java, call).issue)
    }

    @Test fun sheetCanCheckMetadataButCannotDownloadOrInstallAnAvailableRelease() {
        val field = UpdateSession::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val before = field.get(null)
        val update = session()
        field.set(null, update)
        val controller = Robolectric.buildActivity(UpdateCardRenderTest.Host::class.java).setup()
        val activity = controller.get()
        fun show(): UpdateCard {
            AboutActions(activity).updates()
            return activity.supportFragmentManager.fragments.filterIsInstance<UpdateSheet>().single().requireView() as UpdateCard
        }
        fun visibleTexts(view: View): List<String> = buildList {
            if (view is TextView) add(view.text.toString())
            if (view is ViewGroup) for (i in 0 until view.childCount) addAll(visibleTexts(view.getChildAt(i)))
        }
        try {
            val card = show()
            assertTrue(calls.isEmpty())
            answers += Response(200, json(file()))
            card.action.performClick()
            assertEquals(UpdatePhase.CHECKING, update.current.phase)
            drain()
            assertEquals(UpdatePhase.AVAILABLE, update.current.phase)
            assertEquals(1, calls.size)
            assertEquals(activity.getString(me.hyperpods.bridge.R.string.update_again), card.action.text.toString())
            assertTrue(activity.getString(me.hyperpods.bridge.R.string.update_download_deferred) in visibleTexts(card))
            answers += Response(200, json(file()))
            card.action.performClick()
            assertEquals(UpdatePhase.CHECKING, update.current.phase)
            card.close.performClick()
            activity.supportFragmentManager.executePendingTransactions()
            drain()
            assertEquals(UpdatePhase.AVAILABLE, update.current.phase)
            val reopened = show()
            assertEquals(activity.getString(me.hyperpods.bridge.R.string.update_again), reopened.action.text.toString())
            assertNull(shadowOf(activity).nextStartedActivity)
            assertEquals(2, calls.size)
        } finally {
            controller.close()
            field.set(null, before)
        }
    }

    @Test fun openingTheUpdateSheetDoesNotRestoreOrVerifyAnInstallerPackage() {
        val field = UpdateSession::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val before = field.get(null)
        field.set(null, null)
        try {
            saved()
            partial.writeText("AB")
            assertEquals(UpdatePhase.IDLE, UpdateSession.get().current.phase)
            drain()
            assertEquals(UpdatePhase.IDLE, UpdateSession.get().current.phase)
            assertEquals("AB", partial.readText())
            assertEquals(version, record.getString("tag", null))
        } finally {
            field.set(null, before)
        }
    }

    @Test fun metadataCheckIsSingleFlightAndRejectsRedirectsAndUnboundedBodies() {
        val update = session()
        answers += Response(302, redirect = cdn)
        update.check(); update.check(); drain()
        assertEquals(UpdateIssue.NETWORK, update.current.issue)
        assertEquals(listOf("$api/latest"), calls)
        answers += Response(200, "x".repeat(UpdateReleases.MAX_JSON.toInt() + 1))
        update.check(); drain()
        assertEquals(UpdateIssue.SIZE, update.current.issue)
        assertEquals(listOf("$api/latest", "$api/latest"), calls)
        assertFalse(restored.exists())
        assertFalse(partial.exists())
    }

    // The following transfer cases exercise the renderTest-only fixture, not shipping capabilities.
    @Test fun noRequestUntilTapAndNoDownloadWithoutSecondTap() {
        val update = transfer()
        update.restore(); drain()
        update.download(); drain()
        assertTrue(calls.isEmpty())
        answers += Response(200, json(file()))
        update.check(); update.check()
        assertEquals(TransferPhase.CHECKING, update.current.phase)
        drain()
        assertEquals(TransferPhase.AVAILABLE, update.current.phase)
        assertEquals("Real notes", update.current.release?.notes)
        assertEquals(listOf("$api/latest"), calls)
        answers += Response(302, redirect = cdn)
        answers += Response(200, "ABCD")
        val states = mutableListOf<TransferState>()
        update.state.observeForever { states += it }
        update.download(); update.download()
        assertEquals(TransferPhase.DOWNLOADING, update.current.phase)
        drain()
        assertTrue(states.any { it.percent == 100 })
        assertEquals(TransferPhase.READY, update.current.phase)
        assertEquals(listOf("$api/latest", base + artifact, cdn), calls)
        assertEquals(1, checked)
        val again = transfer()
        again.restore(); drain()
        assertEquals(TransferPhase.READY, again.current.phase)
        assertEquals(2, checked)
        var launches = 0
        again.prepareInstall { launches++ }; drain()
        assertEquals(1, launches)
        restored.writeText("ABCE")
        again.prepareInstall { launches++ }; drain()
        assertEquals(UpdateIssue.SIGNATURE, again.current.issue)
        assertEquals(1, launches)
        assertFalse(restored.exists())
        assertEquals(3, calls.size)
    }

    @Test fun aDismissedMetadataCheckNeverOffersInstallerActions() {
        val field = UpdateSession::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val before = field.get(null)
        val update = session()
        field.set(null, update)
        val controller = Robolectric.buildActivity(UpdateCardRenderTest.Host::class.java).setup()
        val activity = controller.get()
        try {
            AboutActions(activity).updates()
            val card = activity.supportFragmentManager.fragments.filterIsInstance<UpdateSheet>().single()
                .requireView() as UpdateCard
            answers += Response(200, json(file()))
            card.action.performClick(); drain()
            assertEquals(UpdatePhase.AVAILABLE, update.current.phase)
            answers += Response(200, json(file()))
            card.action.performClick()
            controller.pause().stop()
            drain()
            controller.restart().start().resume(); drain()
            val reopened = activity.supportFragmentManager.fragments.filterIsInstance<UpdateSheet>().single()
                .requireView() as UpdateCard
            assertEquals(UpdatePhase.AVAILABLE, update.current.phase)
            assertEquals(activity.getString(me.hyperpods.bridge.R.string.update_again), reopened.action.text.toString())
            assertEquals(listOf("$api/latest", "$api/latest"), calls)
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally {
            controller.close()
            field.set(null, before)
        }
    }

    @Test fun cancelBeforeIoThenImmediateRetryCannotReviveOldWorkOrDownloadTwice() {
        val update = transfer()
        answers += Response(200, json(file()))
        update.check(); drain()
        answers += Response(200, "ABCD")
        update.download(); update.cancel(); update.download(); update.download(); drain()
        assertEquals(TransferPhase.READY, update.current.phase)
        assertEquals(listOf("$api/latest", base + artifact), calls)
        assertEquals(1, checked)
        assertFalse(partial.exists())
        assertTrue(restored.exists())
    }

    @Test fun cancelRejectsEvenCompletionAlreadyQueuedAndRetryIsExplicit() {
        val update = transfer()
        answers += Response(200, json(file()))
        answers += Response(200, "ABCD")
        update.check(); drain()
        update.download(); pending.removeFirst().run()
        update.cancel(); drain()
        assertEquals(TransferPhase.CANCELLED, update.current.phase)
        assertFalse(restored.exists())
        assertEquals(2, calls.size)
        answers += Response(200, "ABCD")
        update.download(); drain()
        assertEquals(TransferPhase.READY, update.current.phase)
        assertEquals(3, calls.size)
    }

    @Test fun interruptedRecordOffersRestartButNeverSchedulesIt() {
        app.getSharedPreferences("migo_update", 0).edit().putString("tag", version)
            .putString("asset", artifact).putLong("bytes", 4).commit()
        val update = transfer()
        update.restore(); drain()
        assertEquals(UpdateIssue.INTERRUPTED, update.current.issue)
        assertTrue(calls.isEmpty())
        answers += Response(200, "ABC")
        update.download(); drain()
        assertEquals(UpdateIssue.SIZE, update.current.issue)
        assertFalse(restored.exists())
    }

    @Test fun lostConnectionRetainsOneTapRetryAcrossColdStart() {
        val first = transfer()
        answers += Response(200, json(file()))
        answers += Response(200, "AB", disconnectAfterBody = true)
        first.check(); drain()
        first.download(); drain()
        assertEquals(TransferPhase.FAILED, first.current.phase)
        assertFalse(partial.exists())
        assertFalse(restored.exists())
        val next = transfer()
        next.restore(); drain()
        assertEquals(UpdateIssue.INTERRUPTED, next.current.issue)
        assertEquals(2, calls.size)
        assertEquals(0, checked)
        answers += Response(200, "ABCD")
        next.download(); next.download(); drain()
        assertEquals(TransferPhase.READY, next.current.phase)
        assertEquals(listOf("$api/latest", base + artifact, base + artifact), calls)
        assertEquals(1, checked)
    }

    @Test fun interruptedPartialNeverAppendsAndCancelErasesTheRecoveryTarget() {
        saved()
        partial.writeText("AB")
        val update = transfer()
        update.restore(); drain()
        assertTrue(update.current.retryDownload)
        assertFalse(partial.exists())
        assertTrue(calls.isEmpty())
        update.download(); update.cancel(); drain()
        assertEquals(TransferPhase.CANCELLED, update.current.phase)
        assertFalse(restored.exists() || partial.exists())
        assertTrue(record.all.isEmpty())
        val next = transfer()
        next.restore(); drain()
        assertEquals(TransferPhase.IDLE, next.current.phase)
        assertTrue(calls.isEmpty())
    }

    @Test fun expiredTargetAndWithdrawnAssetRequireAnotherCheckWithoutReusingTheUrl() {
        saved()
        record.edit().putLong("started", System.currentTimeMillis() - 8L * 86_400_000L).commit()
        val update = transfer()
        update.restore(); drain()
        assertEquals(UpdateIssue.EXPIRED, update.current.issue)
        update.download(); drain()
        assertTrue(calls.isEmpty())
        answers += Response(200, json(file()))
        answers += Response(410)
        update.check(); drain(); update.download(); drain()
        assertEquals(UpdateIssue.EXPIRED, update.current.issue)
        assertFalse(update.current.retryDownload)
        update.download(); drain()
        assertEquals(2, calls.size)
        assertFalse(restored.exists() || partial.exists())
        assertTrue(record.all.isEmpty())
    }

    @Test fun completePrivateStagingFileIsRevalidatedAfterProcessLossWithoutFetchingItAgain() {
        saved()
        partial.writeText("ABCD")
        val update = transfer()
        update.restore(); drain()
        assertEquals(TransferPhase.READY, update.current.phase)
        assertEquals(1, checked)
        assertEquals("ABCD", restored.readText())
        assertFalse(partial.exists())
        update.download(); drain()
        assertTrue(calls.isEmpty())
        assertEquals(1, checked)
    }

    @Test fun sameSizeButInvalidStagingFileIsNeverPromoted() {
        saved()
        partial.writeText("ABCE")
        val update = transfer()
        update.restore(); drain()
        assertEquals(UpdateIssue.SIGNATURE, update.current.issue)
        assertEquals(1, checked)
        assertFalse(partial.exists() || restored.exists())
        update.prepareInstall { fail("invalid package was handed off") }; drain()
        assertTrue(calls.isEmpty())
    }

    @Test fun truncatedPublishedFileIsRemovedAndCanBeRedownloadedInOneStep() {
        saved()
        restored.parentFile!!.mkdirs()
        restored.writeText("AB")
        val update = transfer()
        update.restore(); drain()
        assertEquals(TransferPhase.FAILED, update.current.phase)
        assertFalse(restored.exists())
        assertEquals(0, checked)
        assertTrue(calls.isEmpty())
        answers += Response(200, "ABCD")
        update.download(); drain()
        assertEquals(TransferPhase.READY, update.current.phase)
        assertEquals(listOf(base + artifact), calls)
    }

    @Test fun missingRecordOrAlreadyInstalledVersionCannotReviveOrphanFiles() {
        restored.parentFile!!.mkdirs()
        for (tag in listOf(null, "v0.2.0", "v0.1.0")) {
            if (tag != null) saved(tag)
            restored.writeText("ABCD")
            partial.writeText("A")
            val update = transfer()
            update.restore(); drain()
            assertEquals(TransferPhase.IDLE, update.current.phase)
            assertFalse(restored.exists() || partial.exists())
            assertFalse(record.contains("tag"))
        }
        assertEquals(0, checked)
        assertTrue(calls.isEmpty())
    }

    @Test fun aStaleFileCannotSurviveAWeekAndBeInstalledEvenWhenTheSheetStaysOpen() {
        saved()
        restored.parentFile!!.mkdirs()
        restored.writeText("ABCD")
        val update = transfer()
        update.restore(); drain()
        assertEquals(TransferPhase.READY, update.current.phase)
        assertTrue(restored.setLastModified(System.currentTimeMillis() - 8L * 86_400_000L))
        update.prepareInstall { fail("expired file was handed off") }; drain()
        assertEquals(TransferPhase.FAILED, update.current.phase)
        assertFalse(restored.exists())
        assertTrue(calls.isEmpty())
    }

    @Test fun staleOrClockSkewedFilesAreDiscardedWithoutAnyAutomaticCheck() {
        for (offset in listOf(-8L * 86_400_000L, 86_400_000L)) {
            saved()
            partial.writeText("ABCD")
            assertTrue(partial.setLastModified(System.currentTimeMillis() + offset))
            val update = transfer()
            update.restore(); drain()
            assertEquals(UpdateIssue.EXPIRED, update.current.issue)
            assertFalse(update.current.retryDownload)
            assertFalse(restored.exists() || partial.exists())
            assertTrue(record.all.isEmpty())
        }
        assertTrue(calls.isEmpty())
        assertEquals(0, checked)
    }

    @Test fun losingTheVerifiedFileBeforeInstallAllowsOnlyAnExplicitRestart() {
        saved()
        restored.parentFile!!.mkdirs()
        restored.writeText("ABCD")
        val update = transfer()
        update.restore(); drain()
        assertEquals(TransferPhase.READY, update.current.phase)
        restored.writeText("")
        update.prepareInstall { fail("truncated package was handed off") }; drain()
        assertTrue(update.current.retryDownload)
        assertTrue(calls.isEmpty())
        answers += Response(200, "ABCD")
        update.download(); drain()
        assertEquals(TransferPhase.READY, update.current.phase)
        assertEquals(2, checked)
        assertEquals(listOf(base + artifact), calls)
    }

    @Test fun damagedRecordCannotLeaveAnUnverifiedApkOrRepeatForever() {
        saved()
        record.edit().putString("bytes", "broken").commit()
        restored.parentFile!!.mkdirs()
        restored.writeText("ABCD")
        val update = transfer()
        update.restore(); drain()
        assertEquals(TransferPhase.FAILED, update.current.phase)
        assertFalse(restored.exists())
        assertTrue(record.all.isEmpty())
        update.restore(); drain()
        assertEquals(TransferPhase.IDLE, update.current.phase)
        assertTrue(calls.isEmpty())
    }

    @Test fun missingReleaseIsNotTheSameAsMissingRepoRateLimitOrInvalidMetadata() {
        val update = session()
        answers += Response(404); answers += Response(200, "[]")
        update.check(); drain()
        assertEquals(UpdatePhase.EMPTY, update.current.phase)
        assertEquals(listOf("$api/latest", "$api?per_page=10"), calls)
        answers += Response(404); answers += Response(404)
        update.check(); drain()
        assertEquals(UpdateIssue.NETWORK, update.current.issue)
        answers += Response(429)
        update.check(); drain()
        assertEquals(UpdateIssue.LIMITED, update.current.issue)
        answers += Response(200, "{}")
        update.check(); drain()
        assertEquals(UpdateIssue.METADATA, update.current.issue)
        answers += Response(200, json().replace(version, "v0.2.0"))
        update.check(); drain()
        assertEquals(UpdatePhase.CURRENT, update.current.phase)
    }

    @Test fun onlyOfficialUnambiguousChannelAssetsWithBoundedSize() {
        val stable = "MiGo-arm64.apk"
        val both = json(file(stable), file())
        assertEquals(stable, UpdateReleases.parse(both, false).asset)
        assertEquals(artifact, UpdateReleases.parse(both, true).asset)
        assertEquals(UpdateIssue.WRONG_CHANNEL, UpdateReleases.parse(json(file()), false).unavailable)
        assertEquals(UpdateIssue.WRONG_CHANNEL, UpdateReleases.parse(json(file(stable)), true).unavailable)
        assertEquals(UpdateIssue.NO_ASSET, UpdateReleases.parse(json(file(), file()), true).unavailable)
        assertEquals(UpdateIssue.NO_ASSET, UpdateReleases.parse(json(file("MiGo-private-debug.apk")), true).unavailable)
        rejected(UpdateIssue.SOURCE) { UpdateReleases.parse(json(file(url = base.replace("MiGo/", "Other/") + artifact))) }
        rejected(UpdateIssue.SIZE) { UpdateReleases.parse(json(file(size = UpdateReleases.MAX_APK + 1))) }
        rejected(UpdateIssue.SIZE) { UpdateReleases.parse(json(file(size = 0))) }
        rejected(UpdateIssue.METADATA) { UpdateReleases.parse(json().replace("false", "true")) }
        rejected(UpdateIssue.METADATA) { UpdateReleases.compare("v1.0-beta", "0.2.0") }
        assertTrue(UpdateReleases.compare(version, "1.9.3+abc-debug") > 0)
        assertEquals(0, UpdateReleases.compare(version, "1.10.0"))
        assertTrue(UpdateReleases.compare("v0.1.0", "0.2.0") < 0)
    }

    @Test fun strictRedirectsAndStreamingLimits() {
        listOf("http:" + cdn.substringAfter(":"), cdn.replace(".com/", ".com.evil.invalid/"),
            cdn.replace(".com/", ".com:443/"), cdn.replace(".com/", ".com@evil.invalid/"),
            cdn.replace("/10/", "/../"), cdn + "#fragment", "/other", base + artifact,
            cdn.replace("/10/", "/%2f/"), "https://api.github.com").forEach {
            rejected(UpdateIssue.SOURCE) { UpdateReleases.redirect(it) }
        }
        val release = UpdateReleases.parse(json(file()))
        repeat(4) { answers += Response(302, redirect = cdn) }
        rejected(UpdateIssue.SOURCE) { transferClient().download(release, ByteArrayOutputStream()) {} }
        assertEquals(4, calls.size)
        answers += Response(200, "ABCDE")
        val out = ByteArrayOutputStream()
        rejected(UpdateIssue.SIZE) { transferClient().download(release, out) {} }
        assertTrue(out.size() <= 4)
        answers += Response(302, redirect = cdn)
        rejected(UpdateIssue.NETWORK) { client().latest() }
        val cancelled = transferClient()
        cancelled.cancel()
        assertThrows(java.util.concurrent.CancellationException::class.java) { cancelled.download(release, out) {} }
    }

    @Test fun archiveInfoMustMatchInstalledIdentityAndStrictlyIncreaseCode() {
        val installed = UpdateIdentity(BuildConfig.APPLICATION_ID, true, setOf(Signature("0011")), 4, "0.2.0")
        val new = installed.copy(code = 5, version = "1.10.0+build-debug")
        fun verify(other: UpdateIdentity) = UpdatePackage.verify(installed, other, "1.10.0")
        verify(new)
        rejected(UpdateIssue.PACKAGE) { verify(new.copy(name = "me.hyperpods.bridge")) }
        rejected(UpdateIssue.WRONG_CHANNEL) { verify(new.copy(debug = false)) }
        rejected(UpdateIssue.SIGNATURE) { verify(new.copy(signers = setOf(Signature("0012")))) }
        rejected(UpdateIssue.SIGNATURE) { verify(new.copy(signers = emptySet())) }
        rejected(UpdateIssue.SIGNATURE) { verify(new.copy(signers = new.signers + Signature("0012"))) }
        rejected(UpdateIssue.VERSION) { verify(new.copy(code = 4)) }
        rejected(UpdateIssue.VERSION) { verify(new.copy(code = 3)) }
        rejected(UpdateIssue.VERSION) { verify(new.copy(version = "0.2.0")) }
    }

    @Test fun productionPackageReaderWithRecordedAndroidBoundary() {
        val pm = shadowOf(app.packageManager)
        val release = UpdateReleases.parse(json(file()))
        fun info(code: Long) = PackageInfo().apply {
            packageName = BuildConfig.APPLICATION_ID
            applicationInfo = ApplicationInfo().also { it.packageName = packageName; it.flags = ApplicationInfo.FLAG_DEBUGGABLE }
            versionName = release.version
            longVersionCode = code
            signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(Signature("00112233"))) }
        }
        pm.installPackage(info(3))
        pm.setPackageArchiveInfo(restored.path, info(4))
        UpdatePackage.inspect(app, restored, release)
        pm.setPackageArchiveInfo(restored.path, info(3))
        rejected(UpdateIssue.VERSION) { UpdatePackage.inspect(app, restored, release) }
    }

    private fun resolver(system: Boolean) = ResolveInfo().apply {
        isDefault = true
        activityInfo = ActivityInfo().apply {
            packageName = if (system) "android" else "third.party"
            name = "Fixture"
            exported = true
            applicationInfo = ApplicationInfo().also { it.flags = if (system) ApplicationInfo.FLAG_SYSTEM else 0 }
        }
    }

    @Test fun systemGrantAndInstallationAreSeparateReadOnlyActions() {
        val pm = shadowOf(app.packageManager)
        val controller = Robolectric.buildActivity(UpdateCardRenderTest.Host::class.java).setup()
        val host = controller.get()
        try {
            pm.setCanRequestPackageInstalls(false)
            val auth = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", host.packageName, null))
            pm.addResolveInfoForIntent(auth, resolver(true))
            DeferredInstaller.request(host, restored, installTapped = false)
            val settings = shadowOf(host).nextStartedActivity
            assertEquals(auth.action, settings.action)
            assertEquals(auth.data, settings.data)
            assertNull(shadowOf(host).nextStartedActivity)
            pm.setCanRequestPackageInstalls(true)
            // FileProvider 1.15 requires root + '/' even on Windows. Simulate only the
            // Android child separator, retaining the real manifest, files-path and grant.
            val androidFile = object : File(restored.path) {
                override fun getCanonicalPath() = restored.parentFile!!.canonicalPath + "/" + restored.name
            }
            val uri = FileProvider.getUriForFile(host, host.packageName + ".updates", androidFile)
            assertEquals("/verified/release.apk", uri.path)
            val install = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            pm.addResolveInfoForIntent(install, resolver(false))
            rejected(UpdateIssue.INSTALLER) { DeferredInstaller.request(host, androidFile, installTapped = true) }
            pm.addResolveInfoForIntent(install, resolver(true))
            DeferredInstaller.request(host, androidFile, installTapped = true)
            val intent = shadowOf(host).nextStartedActivity
            assertEquals("android", intent.component?.packageName)
            assertEquals("content", intent.data?.scheme)
            assertEquals(uri, intent.data)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
            assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } finally {
            pm.setCanRequestPackageInstalls(false)
            controller.close()
        }
    }

    @Test fun objectsCdnRedirectAllowsOptionalHexSuffixAndRejectsMalformedPaths() {
        val objectsWithHex = "https://objects.githubusercontent.com/github-production-release-asset-2e65be/10/abc-123?fixture=1"
        val objectsPlain = "https://objects.githubusercontent.com/github-production-release-asset/10/abc-123?fixture=1"
        assertEquals(URI(objectsWithHex), UpdateReleases.redirect(objectsWithHex))
        assertEquals(URI(objectsPlain), UpdateReleases.redirect(objectsPlain))
        assertEquals(URI(cdn), UpdateReleases.redirect(cdn))
        listOf(
            "https://objects.githubusercontent.com/github-production-release-asset-zzzz/10/abc-123?fixture=1",
            "https://objects.githubusercontent.com/github-production-release-asset-/10/abc-123?fixture=1",
            "https://objects.githubusercontent.com/github-production-release-asset-2e65be/../abc-123?fixture=1",
            "https://objects.githubusercontent.com/other/10/abc-123?fixture=1",
            "https://release-assets.githubusercontent.com/github-production-release-asset-2e65be/10/abc-123?fixture=1",
        ).forEach {
            rejected(UpdateIssue.SOURCE) { UpdateReleases.redirect(it) }
        }
        val release = UpdateReleases.parse(json(file()))
        answers += Response(302, redirect = objectsWithHex)
        answers += Response(200, "ABCD")
        val out = ByteArrayOutputStream()
        transferClient().download(release, out) {}
        assertEquals("ABCD", out.toString())
        assertEquals(listOf(base + artifact, objectsWithHex), calls)
    }

    @Test fun downloadDoesNotInheritStaleTimestampFromDifferentRelease() {
        val stale = System.currentTimeMillis() - 8L * 86_400_000L
        record.edit()
            .putString("tag", "v1.9.0")
            .putString("asset", "MiGo-1.9.0-debug.apk")
            .putLong("bytes", 4L)
            .putLong("started", stale)
            .commit()
        val update = transfer()
        answers += Response(200, json(file()))
        answers += Response(200, "ABCD")
        update.check(); drain()
        assertEquals(TransferPhase.AVAILABLE, update.current.phase)
        update.download(); drain()
        assertEquals(TransferPhase.READY, update.current.phase)
        assertTrue(record.getLong("started", 0L) > stale + 86_400_000L)

        val sameTargetUpdate = transfer()
        record.edit().putLong("started", stale).commit()
        answers += Response(200, json(file()))
        sameTargetUpdate.check(); drain()
        assertEquals(TransferPhase.AVAILABLE, sameTargetUpdate.current.phase)
        val callsBefore = calls.size
        sameTargetUpdate.download(); drain()
        assertEquals(TransferPhase.FAILED, sameTargetUpdate.current.phase)
        assertEquals(UpdateIssue.EXPIRED, sameTargetUpdate.current.issue)
        assertEquals(callsBefore, calls.size)
        assertTrue(record.all.isEmpty())
    }

    @Test fun configureFloatingSheetIsIdempotentAndPreservesContentTag() {
        val controller = Robolectric.buildActivity(UpdateCardRenderTest.Host::class.java).setup()
        val activity = controller.get()
        val dialog = BottomSheetDialog(activity, R.style.HpFloatingBottomSheetDialog)
        try {
            val content = FrameLayout(activity).apply {
                tag = "hub-setup-container"
                setPadding(12, 14, 16, 20)
            }
            dialog.setContentView(content)
            dialog.show()
            val navInsets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 48))
                .build()
            configureFloatingSheet(dialog, content)
            ViewCompat.dispatchApplyWindowInsets(content, navInsets)
            assertEquals(68, content.paddingBottom)
            configureFloatingSheet(dialog, content)
            ViewCompat.dispatchApplyWindowInsets(content, navInsets)
            assertEquals(12, content.paddingLeft)
            assertEquals(14, content.paddingTop)
            assertEquals(16, content.paddingRight)
            assertEquals(68, content.paddingBottom)
            assertEquals("hub-setup-container", content.tag)
        } finally {
            if (dialog.isShowing) dialog.dismiss()
            controller.close()
        }
    }

    @Test fun bindStatusBeforeAttachObservesAfterAttachAndCleansUpOnDetach() {
        val field = UpdateSession::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val before = field.get(null)
        val update = session()
        field.set(null, update)
        val controller = Robolectric.buildActivity(UpdateCardRenderTest.Host::class.java).setup()
        val activity = controller.get()
        fun texts(view: View): List<String> = buildList {
            if (view is TextView) add(view.text.toString())
            if (view is ViewGroup) for (i in 0 until view.childCount) addAll(texts(view.getChildAt(i)))
        }
        try {
            val page = activity.layoutInflater.inflate(R.layout.page_about, null)
            val row = page.findViewById<IosRow>(R.id.aboutUpdateRow)
            assertFalse(row.isAttachedToWindow)
            UpdateSheet.bindStatus(activity, row)
            assertFalse(update.state.hasActiveObservers())

            activity.setContentView(page)
            assertTrue(row.isAttachedToWindow)
            assertTrue(update.state.hasActiveObservers())

            answers += Response(429)
            update.check()
            assertTrue(texts(row).contains(activity.getString(R.string.update_checking)))
            drain()
            assertTrue(texts(row).contains(activity.getString(R.string.update_row_failed)))
            answers += Response(200, json(file()))
            update.check(); drain()
            assertTrue(texts(row).contains(activity.getString(R.string.about_version_status)))

            (page.parent as ViewGroup).removeView(page)
            assertFalse(row.isAttachedToWindow)
            assertFalse(update.state.hasActiveObservers())
        } finally {
            controller.close()
            field.set(null, before)
        }
    }

    @Test fun floatingSheetsAutoDismissOnOwnerDestroyAndPadCapsuleButtons() {
        val controller = Robolectric.buildActivity(UpdateCardRenderTest.Host::class.java).setup()
        val activity = controller.get()
        var destroyed = false
        try {
            val wrapped = ContextWrapper(activity)
            val info = showFloatingInfoSheet(wrapped, R.string.about_github, "hello")
            val closeBtn = info.window!!.decorView.findViewWithTag<Button>("floating-info-close")
            assertTrue(closeBtn.paddingLeft > 0 && closeBtn.paddingTop > 0 &&
                closeBtn.paddingRight > 0 && closeBtn.paddingBottom > 0)
            var dismissed = 0
            info.setOnDismissListener { dismissed++ }
            assertTrue(info.isShowing)
            controller.pause().stop().destroy()
            destroyed = true
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(info.isShowing)
            assertEquals(1, dismissed)
        } finally {
            if (!destroyed) controller.close()
        }
    }
}
