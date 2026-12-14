package com.wangzan101.mika.hotupdate

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Local transport boundary, disk and presenter tests; no assertion of UI rendering on Android. */
@OptIn(ExperimentalCoroutinesApi::class)
class BannerPageTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("banner-page") }
    private val fixture = BannerFixture.envelope()

    private fun response(data: ByteArray = fixture) = Response.Builder()
        .request(BannerTransport.request).code(200).message("OK").protocol(Protocol.HTTP_1_1)
        .header("Content-Type", "application/json").body(data.toResponseBody())

    @Test fun transportAcceptsOnlyOneBoundedUnencodedSnapshotAtTheApprovedOrigin() {
        val request = BannerTransport.request
        assertEquals("GET", request.method)
        assertEquals("https://mika-relay.tail049c43.ts.net/api/v1/resources/status-banner/v2", request.url.toString())
        assertEquals(setOf("Accept", "Accept-Encoding"), request.headers.names())
        assertEquals("identity", request.header("Accept-Encoding"))
        assertArrayEquals(fixture, response().build().use(BannerTransport::read))
        for (response in listOf(
            response().code(304), response().code(206), response().header("Content-Encoding", "gzip"),
            response().header("Content-Range", "bytes 0-19/20"), response().header("Content-Type", "text/plain"),
            response().request(request.newBuilder().url("https://example.invalid/").build()),
            response(byteArrayOf()), response(ByteArray(StatusBannerV2.MAX_ENVELOPE + 1)),
        )) {
            assertThrows(Exception::class.java) { response.build().use(BannerTransport::read) }
        }
    }

    @Test fun noTrustedTimeMeansNoFetchAndNoSlots() = runTest {
        var calls = 0
        val page = BannerPage(root, BannerFixture.verifier(time = BannerTime { null }), { 0L }) {
            calls++
            fixture
        }
        page.onAbout { assertNull(it) }
        assertEquals(0, calls)
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun aboutEntryPromotesOnlyAfterRenderSignalAndElapsedTrial() = runTest {
        val verifier = BannerFixture.verifier()
        val journal = BannerJournal(root, verifier) { testScheduler.currentTime }
        var calls = 0
        val page = BannerPage(root, verifier, { testScheduler.currentTime }) {
            calls++
            response().build().use(BannerTransport::read)
        }
        val events = mutableListOf<Pair<Boolean, Long>>()
        page.onAbout { frame ->
            if (frame != null) {
                events += frame.display.trial to testScheduler.currentTime
                assertEquals("TEST ONLY 说明", frame.display.banner.text)
                frame.drawn.complete(Unit)
            }
        }
        assertEquals(listOf(true to 0L, false to 60_000L), events)
        assertEquals(1, calls)
        assertEquals(41L, journal.stable()?.banner?.sequence)
        val offline = BannerPage(root, verifier, { testScheduler.currentTime }) { throw java.io.IOException() }
        val observed = mutableListOf<Long>()
        offline.onAbout { if (it != null) observed += it.display.banner.sequence }
        assertEquals(listOf(41L), observed)
    }

    @Test fun missedDrawTimeoutCannotStartASecondTrialOnReentry() = runTest {
        val verifier = BannerFixture.verifier()
        val page = BannerPage(root, verifier, { testScheduler.currentTime }) { fixture }
        var trials = 0
        repeat(2) { page.onAbout { if (it != null) trials++ } }
        assertEquals(1, trials)
        assertEquals(10_000L, testScheduler.currentTime)
        assertNull(BannerJournal(root, verifier) { testScheduler.currentTime }.stable())
    }
}
