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

    /** A16, 27 Dec: the song playing and its queue went for a link to no video. It's looked at first now. */
    @Test fun aLinkIsLookedAtBeforeItTakesOver() = kotlinx.coroutines.runBlocking {
        val fake = StreamFakeYouTube(ApplicationProvider.getApplicationContext(), account = false).also { yt = it }
        val id = "Zz9qqX0pLmA"
        val standIn = com.prism.music.data.model.Song(id, "Loading…")
        everyClient.forEach { fake.status[it] = StreamFakeYouTube.UNAVAILABLE }
        assertEquals("This video isn't available", linkIsDead(standIn, "Loading…") { fake.streams.resolve(id) }?.friendlyMessage("fallback"))
        val asked = fake.asked.size
        assertEquals("a song YouTube named plays as before", null, linkIsDead(standIn.copy(title = "Real"), "Loading…") { fake.streams.resolve(id) })
        assertEquals("and isn't asked for", asked, fake.asked.size)
        assertEquals("no internet isn't a dead link", null, linkIsDead(standIn, "Loading…") { throw java.net.UnknownHostException() })
        fake.status.clear()
        assertEquals("one that plays", null, linkIsDead(standIn, "Loading…") { fake.streams.resolve("Zz9qqX0pLmB") })
    }

    private companion object {
        val everyClient = com.prism.music.data.innertube.InnerTube.PlayerClient.entries.map { it.name } + "VISIONOS"
    }
}
