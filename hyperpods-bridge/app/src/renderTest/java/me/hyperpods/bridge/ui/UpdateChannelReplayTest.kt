package me.hyperpods.bridge.ui

import android.app.Application
import android.os.Looper
import me.hyperpods.bridge.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.ByteArrayInputStream
import java.net.URI
import java.security.cert.Certificate
import java.util.concurrent.Executor
import javax.net.ssl.HttpsURLConnection

/** Fixed release metadata only: no sockets, APK bytes, installer or visual UI. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class UpdateChannelReplayTest {
    private val api = "https://api.github.com/repos/XZX317568/MiGo/releases"
    private val calls = mutableListOf<String>()
    private val answers = ArrayDeque<Response>()
    private val pending = ArrayDeque<Runnable>()
    private data class Response(val code: Int, val body: String = "")

    private class Fake(uri: URI, private val answer: Response) : HttpsURLConnection(uri.toURL()) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getResponseCode() = answer.code
        override fun getContentLengthLong() = answer.body.toByteArray().size.toLong()
        override fun getInputStream() = ByteArrayInputStream(answer.body.toByteArray())
    }

    private fun session() = UpdateSession(Executor { pending.addLast(it) }) {
        UpdateClient { uri ->
            calls += uri.toString()
            Fake(uri, answers.removeFirst())
        }
    }

    private fun drain() {
        while (pending.isNotEmpty()) pending.removeFirst().run()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun release(tag: String, debug: Boolean = true, prerelease: Boolean = false, draft: Boolean = false): JSONObject {
        val name = "MiGo-${tag.removePrefix("v")}${if (debug) "-debug" else ""}.apk"
        return JSONObject().put("tag_name", tag).put("body", "Fixture release notes")
            .put("prerelease", prerelease).put("draft", draft).put("assets", JSONArray().put(
                JSONObject().put("name", name).put("state", "uploaded").put("size", 4)
                    .put("browser_download_url", "https://github.com/XZX317568/MiGo/releases/download/$tag/$name")))
    }

    private fun list(vararg releases: JSONObject) = JSONArray(releases.toList()).toString()

    private fun nonStablePage(page: Int) = JSONArray((0 until 10).map {
        val tag = "v2.${40 - page * 10 - it}.0"
        when (it % 3) {
            0 -> release("$tag-preview")
            1 -> release(tag, prerelease = true)
            else -> release(tag, draft = true)
        }
    }).toString()

    @Test fun publishedPreviewDoesNotBlockTheAlreadyInstalledStableRelease() {
        // Public repository shape: v0.3.0-preview is not marked prerelease; v0.2.0 has a release APK.
        val preview = release("v0.3.0-preview", debug = false)
        val installed = release("v" + BuildConfig.VERSION_NAME.substringBefore('+'), debug = false)
        answers += Response(200, preview.toString())
        answers += Response(200, list(preview, installed))
        val update = session()
        update.check(); drain()
        assertEquals("A preview marked latest must not turn an installed stable version into a metadata failure",
            UpdatePhase.CURRENT, update.current.phase)
        assertEquals(installed.getString("tag_name"), update.current.release?.tag)
        assertNull(update.current.issue)
        assertEquals(listOf("$api/latest", "$api?per_page=10"), calls)
    }

    @Test fun previewFallbackOffersTheFirstSupportedReleaseAndSkipsDraftsAndPrereleases() {
        val preview = release("v1.11.0-preview")
        val stable = release("v1.10.0")
        answers += Response(200, preview.toString())
        answers += Response(200, list(preview, release("v1.12.0", draft = true),
            release("v1.11.0", prerelease = true), stable))
        val update = session()
        update.check(); drain()
        assertEquals(UpdatePhase.AVAILABLE, update.current.phase)
        assertEquals(stable.getString("tag_name"), update.current.release?.tag)
        assertEquals(stable.getJSONArray("assets").getJSONObject(0).getString("name"), update.current.release?.asset)
        assertNull(update.current.issue)
    }

    @Test fun previewOnlyFirstPageDoesNotHideAStableReleaseOnTheNextPage() {
        val preview = release("v1.11.0-preview")
        answers += Response(200, preview.toString())
        answers += Response(200, JSONArray((20 downTo 11).map { release("v1.$it.0-preview") }).toString())
        answers += Response(200, list(release("v1.10.0")))
        val update = session()
        update.check(); drain()
        assertEquals(UpdatePhase.AVAILABLE, update.current.phase)
        assertEquals("v1.10.0", update.current.release?.tag)
        assertEquals(listOf("$api/latest", "$api?per_page=10", "$api?per_page=10&page=2"), calls)
    }

    @Test fun threeFullNonStablePagesStopWithoutFetchingTheFourthAndAllowExplicitRetry() {
        answers += Response(200, release("v2.0.0-preview").toString())
        for (page in 1..3) answers += Response(200, nonStablePage(page))
        val fourthPage = Response(200, list(release("v1.10.0")))
        answers += fourthPage
        val update = session()
        update.check(); update.check(); drain()
        val boundedCalls = listOf("$api/latest", "$api?per_page=10", "$api?per_page=10&page=2",
            "$api?per_page=10&page=3")
        assertEquals("Three full pages must not trigger a fourth list request", boundedCalls, calls)
        assertEquals(UpdatePhase.FAILED, update.current.phase)
        assertEquals(UpdateIssue.METADATA, update.current.issue)
        assertNull(update.current.release)
        assertEquals("The unused fourth-page fixture must remain unconsumed", fourthPage, answers.removeFirst())
        assertTrue(answers.isEmpty())

        answers += Response(200, release("v1.10.0").toString())
        update.check(); update.check(); drain()
        assertEquals(UpdatePhase.AVAILABLE, update.current.phase)
        assertEquals("v1.10.0", update.current.release?.tag)
        assertNull(update.current.issue)
        assertEquals(boundedCalls + "$api/latest", calls)
    }

    @Test fun aStableReleaseInTheLastSlotOfTheLastAllowedPageIsStillFound() {
        answers += Response(200, release("v2.0.0-preview").toString())
        answers += Response(200, nonStablePage(1))
        answers += Response(200, nonStablePage(2))
        val lastPage = JSONArray(nonStablePage(3)).put(9, release("v1.10.0"))
        answers += Response(200, lastPage.toString())
        val update = session()
        update.check(); drain()
        assertEquals(UpdatePhase.AVAILABLE, update.current.phase)
        assertEquals("v1.10.0", update.current.release?.tag)
        assertNull(update.current.issue)
        assertEquals(listOf("$api/latest", "$api?per_page=10", "$api?per_page=10&page=2",
            "$api?per_page=10&page=3"), calls)
    }

    @Test fun aConfirmedListEndOnTheLastAllowedPageCanReturnEmpty() {
        answers += Response(200, release("v2.0.0-preview").toString())
        answers += Response(200, nonStablePage(1))
        answers += Response(200, nonStablePage(2))
        val lastPage = JSONArray(nonStablePage(3)).apply { remove(9) }
        answers += Response(200, lastPage.toString())
        val update = session()
        update.check(); drain()
        assertEquals(UpdatePhase.EMPTY, update.current.phase)
        assertNull(update.current.release)
        assertNull(update.current.issue)
        assertEquals(listOf("$api/latest", "$api?per_page=10", "$api?per_page=10&page=2",
            "$api?per_page=10&page=3"), calls)
    }

    @Test fun fallbackDoesNotSkipAnUnknownTagToOfferALaterStableRelease() {
        answers += Response(200, release("v2.0.0-preview").toString())
        answers += Response(200, list(release("v2.0.0-preview"), release("unknown-tag"), release("v1.10.0")))
        val update = session()
        update.check(); drain()
        assertEquals(UpdatePhase.FAILED, update.current.phase)
        assertEquals(UpdateIssue.METADATA, update.current.issue)
        assertNull(update.current.release)
        assertEquals(listOf("$api/latest", "$api?per_page=10"), calls)
    }

    @Test fun aRepositoryWithOnlyPreviewReleasesHasNoStableUpdate() {
        val preview = release("v1.10.0-preview")
        answers += Response(200, preview.toString())
        answers += Response(200, list(preview))
        val update = session()
        update.check(); drain()
        assertEquals(UpdatePhase.EMPTY, update.current.phase)
        assertNull(update.current.release)
        assertNull(update.current.issue)
        assertEquals(2, calls.size)
    }

    @Test fun supportedLatestUsesOneRequestAndUnknownTagsStillFailMetadata() {
        answers += Response(200, release("v1.10.0").toString())
        val update = session()
        update.check(); drain()
        assertEquals(UpdatePhase.AVAILABLE, update.current.phase)
        assertEquals(listOf("$api/latest"), calls)
        answers += Response(200, release("not-a-version-preview").toString())
        update.check(); drain()
        assertEquals(UpdatePhase.FAILED, update.current.phase)
        assertEquals(UpdateIssue.METADATA, update.current.issue)
        assertEquals(listOf("$api/latest", "$api/latest"), calls)
    }

    @Test fun fallbackFailureCanBeRetriedExplicitlyWithoutDuplicatingChecks() {
        val preview = release("v1.11.0-preview")
        val update = session()
        answers += Response(200, preview.toString())
        answers += Response(429)
        update.check(); update.check(); drain()
        assertEquals(UpdatePhase.FAILED, update.current.phase)
        assertEquals(UpdateIssue.LIMITED, update.current.issue)
        assertNull(update.current.release)
        answers += Response(200, preview.toString())
        answers += Response(200, list(preview, release("v1.10.0")))
        update.check(); update.check(); drain()
        assertEquals(UpdatePhase.AVAILABLE, update.current.phase)
        assertEquals("v1.10.0", update.current.release?.tag)
        assertNull(update.current.issue)
        assertEquals(listOf("$api/latest", "$api?per_page=10", "$api/latest", "$api?per_page=10"), calls)
    }

    @Test fun fallbackStillRejectsWrongChannelAndUntrustedAssetSources() {
        val preview = release("v1.11.0-preview")
        answers += Response(200, preview.toString())
        answers += Response(200, list(release("v1.10.0", debug = false)))
        val update = session()
        update.check(); drain()
        assertEquals(UpdatePhase.FAILED, update.current.phase)
        assertEquals(UpdateIssue.WRONG_CHANNEL, update.current.issue)
        val wrongSource = release("v1.10.0")
        wrongSource.getJSONArray("assets").getJSONObject(0)
            .put("browser_download_url", "https://example.invalid/fixture.apk")
        answers += Response(200, preview.toString())
        answers += Response(200, list(wrongSource))
        update.check(); drain()
        assertEquals(UpdatePhase.FAILED, update.current.phase)
        assertEquals(UpdateIssue.SOURCE, update.current.issue)
    }
}
