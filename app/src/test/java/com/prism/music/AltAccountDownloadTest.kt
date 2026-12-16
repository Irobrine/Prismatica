package com.prism.music

import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.prefs.AppSettings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Test

class AltAccountDownloadTest {
    @Test
    fun signedInPlayer_usesOverrideAuthUserAndDataSyncIdWithoutChangingSettings() {
        var capturedAuthUser: String? = null
        var capturedBody: String? = null
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                capturedAuthUser = req.header("X-Goog-AuthUser")
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedBody = buf.readUtf8()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"playabilityStatus":{"status":"OK"}}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val settings = AppSettings(
            cookie = "SAPISID=abc123; SID=xyz",
            authUser = 0,
            dataSyncId = "mainBrand||mainUser",
            visitorData = "visitor1",
        )
        val innerTube = InnerTube(client, { settings })

        innerTube.signedInPlayer(
            client = InnerTube.PlayerClient.TV_OLD,
            videoId = "dQw4w9WgXcQ",
            signatureTimestamp = 20000,
            authUser = 2,
            dataSyncId = "altBrand||altUser",
        )

        assertEquals("2", capturedAuthUser)
        assertEquals(true, capturedBody?.contains(""""onBehalfOfUser":"altBrand""""))
        assertEquals(0, settings.authUser)
        assertEquals("mainBrand||mainUser", settings.dataSyncId)
    }
}
