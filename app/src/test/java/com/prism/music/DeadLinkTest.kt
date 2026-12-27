package com.prism.music

import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.friendlyMessage
import com.prism.music.data.stream.StreamException
import com.prism.music.data.videoUnplayable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A link to a video that doesn't exist (A16, 27 Dec) said "JSON response is too short", NewPipe's words about its own reading. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeadLinkTest {
    private var yt: StreamFakeYouTube? = null
    @After fun tearDown() { yt?.close() }

    /** NewPipe gets "{}" here, which is too short for it, as for a made-up id on the phone. */
    private fun failed(answer: String): StreamException {
        val fake = StreamFakeYouTube(ApplicationProvider.getApplicationContext(), account = false).also { yt = it }
        everyClient.forEach { fake.status[it] = answer }
        return try { fake.streams.resolve("Zz9qqX0pLmA"); error("it played") } catch (e: StreamException) { e }
    }

    @Test fun whatYouTubeSaidIsTheReason() {
        val e = failed(StreamFakeYouTube.UNAVAILABLE)
        assertEquals("This video isn't available", e.friendlyMessage("fallback"))
        assertTrue(e.videoUnplayable())
    }

    @Test fun neverNewPipesOwnWords() {
        val e = failed(StreamFakeYouTube.UNPLAYABLE)
        assertFalse(e.message.orEmpty(), "JSON" in e.friendlyMessage("fallback"))
        assertFalse("it may play later", e.videoUnplayable())
    }

    private companion object {
        val everyClient = com.prism.music.data.innertube.InnerTube.PlayerClient.entries.map { it.name } + "VISIONOS"
    }
}
