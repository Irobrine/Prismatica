package com.prism.music

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * I510 (1.9.2, #935): Listen together's words still sounded as if both phones had to be on one network, though a party
 * link works from anywhere. A session's own lines still say Wi-Fi; the feature's don't stop there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ListenTogetherWordsTest {
    private fun words(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    @Test fun theFeatureIsNotPutAsSameWiFiOnly() {
        assertFalse(words(R.string.with_friends_on_the_same_wi).contains("Wi-Fi"))
        assertTrue(words(R.string.listen_together_plays_in_step_with).contains("party link"))
        assertTrue(words(R.string.everyone_needs_prism_on_the_same).contains("party link"))
    }
}
