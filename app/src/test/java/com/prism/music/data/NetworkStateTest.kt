package com.prism.music.data

import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [34])
class NetworkStateTest {
    @Test
    fun `null capabilities is offline and metered`() {
        assertEquals(false to true, networkStateOf(null))
    }

    @Test
    fun `missing not-metered capability is metered`() {
        val caps = ShadowNetworkCapabilities.newInstance()
        Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val (online, metered) = networkStateOf(caps)
        assertTrue(online)
        assertTrue(metered)
    }

    @Test
    fun `not-metered capability is unmetered`() {
        val caps = ShadowNetworkCapabilities.newInstance()
        Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val (online, metered) = networkStateOf(caps)
        assertTrue(online)
        assertFalse(metered)
    }
}
