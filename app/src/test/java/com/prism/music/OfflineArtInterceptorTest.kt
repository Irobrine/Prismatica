package com.prism.music

import android.app.Application
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import androidx.test.core.app.ApplicationProvider
import coil3.asImage
import coil3.decode.DataSource
import coil3.disk.DiskCache
import coil3.intercept.Interceptor
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.SuccessResult
import coil3.size.Dimension
import coil3.size.Size
import com.prism.music.data.DataSaverInterceptor
import com.prism.music.data.OfflineArtInterceptor
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OfflineArtInterceptorTest {
    @get:Rule val temp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun newDiskCache(): DiskCache =
        DiskCache.Builder()
            .directory(temp.newFolder("image_cache").absolutePath.toPath())
            .maxSizeBytes(1024L * 1024L)
            .build()

    private fun DiskCache.putDummy(key: String) {
        val editor = openEditor(key) ?: error("Could not open disk cache editor for $key")
        fileSystem.write(editor.data) { writeUtf8("img") }
        fileSystem.write(editor.metadata) { writeUtf8("meta") }
        editor.commit()
    }

    private class FakeChain(
        override val request: ImageRequest,
        override val size: Size = Size(Dimension(1080), Dimension(1080)),
        private val handler: suspend (ImageRequest) -> ImageResult,
    ) : Interceptor.Chain {
        override fun withRequest(request: ImageRequest): Interceptor.Chain = FakeChain(request, size, handler)
        override fun withSize(size: Size): Interceptor.Chain = FakeChain(request, size, handler)
        override suspend fun proceed(): ImageResult = handler(request)
    }

    private fun ok(req: ImageRequest) = SuccessResult(ColorDrawable(Color.BLUE).asImage(), req, DataSource.DISK)
    private fun err(req: ImageRequest) = ErrorResult(null, req, IOException("offline"))

    @Test
    fun cachedVariantsCoverGoogleAndYouTubeSizesAndExcludeSelf() {
        val url1200 = "https://lh3.googleusercontent.com/abc123=w1200-h1200-l90-rj"
        val google = OfflineArtInterceptor.cachedVariants(url1200, "https://lh3.googleusercontent.com/abc123=w144-h144-l70-rj")
        assertFalse(url1200 in google)
        assertTrue(google.indexOf("https://lh3.googleusercontent.com/abc123=w544-h544-l90-rj") < google.indexOf("https://lh3.googleusercontent.com/abc123=w226-h226-l90-rj"))
        assertTrue("https://lh3.googleusercontent.com/abc123=w144-h144-l70-rj" in google)
        assertTrue("https://lh3.googleusercontent.com/abc123" in google)

        val yt = OfflineArtInterceptor.cachedVariants("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg")
        assertFalse("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg" in yt)
        assertTrue("https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg" in yt)
        assertTrue("https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg" in yt)

        assertTrue(OfflineArtInterceptor.cachedVariants("content://media/external/audio/albumart/42").isEmpty())
    }

    @Test
    fun offlinePlayerRequestFallsBackToHighestCachedSizeWithoutPoisoningCacheKeys() = runBlocking {
        val cache = newDiskCache()
        val url226 = "https://lh3.googleusercontent.com/track1=w226-h226-l90-rj"
        val url544 = "https://lh3.googleusercontent.com/track1=w544-h544-l90-rj"
        val url1200 = "https://lh3.googleusercontent.com/track1=w1200-h1200-l90-rj"
        cache.putDummy(url226)
        cache.putDummy(url544)

        val interceptor = OfflineArtInterceptor(store = { null }, diskCache = { cache })
        val seen = mutableListOf<ImageRequest>()
        val req = ImageRequest.Builder(context)
            .data(url1200)
            .memoryCacheKey("custom-mem")
            .diskCacheKey("custom-disk")
            .build()

        val result = interceptor.intercept(FakeChain(req) { r ->
            seen += r
            if (r.data == url544 && r.networkCachePolicy == CachePolicy.DISABLED) ok(r) else err(r)
        })

        assertTrue(result is SuccessResult)
        assertEquals(2, seen.size)
        assertEquals(url1200, seen[0].data)
        assertEquals(url544, seen[1].data)
        assertEquals(CachePolicy.DISABLED, seen[1].networkCachePolicy)
        assertNull(seen[1].memoryCacheKey)
        assertNull(seen[1].diskCacheKey)
    }

    @Test
    fun offlineRequestFallsBackToRememberedDataSaverUrl() = runBlocking {
        val cache = newDiskCache()
        val url226 = "https://lh3.googleusercontent.com/track2=w226-h226-l90-rj"
        val urlDataSaver = "https://lh3.googleusercontent.com/track2=w144-h144-l70-rj"
        val url1200 = "https://lh3.googleusercontent.com/track2=w1200-h1200-l90-rj"
        cache.putDummy(urlDataSaver)

        val interceptor = OfflineArtInterceptor(store = { null }, diskCache = { cache })

        // First: online load rewritten by DataSaverInterceptor to an arbitrary pixel size.
        val onlineReq = ImageRequest.Builder(context).data(url226).build()
        val onlineRes = interceptor.intercept(FakeChain(onlineReq) { r ->
            ok(r.newBuilder().data(urlDataSaver).build())
        })
        assertTrue(onlineRes is SuccessResult)

        // Later: offline player requests 1200 px and falls back to the remembered cached Data Saver variant.
        val offlineReq = ImageRequest.Builder(context).data(url1200).build()
        val offlineRes = interceptor.intercept(FakeChain(offlineReq) { r ->
            if (r.data == urlDataSaver && r.networkCachePolicy == CachePolicy.DISABLED) ok(r) else err(r)
        })
        assertTrue(offlineRes is SuccessResult)
        assertEquals(urlDataSaver, offlineRes.request.data)
    }

    @Test
    fun dataSaverDoesNotRewriteCacheOnlyFallbackRequests() = runBlocking {
        val url544 = "https://lh3.googleusercontent.com/track3=w544-h544-l90-rj"
        val req = ImageRequest.Builder(context)
            .data(url544)
            .networkCachePolicy(CachePolicy.DISABLED)
            .build()

        var forwardedUrl: Any? = null
        val res = DataSaverInterceptor(active = { true }).intercept(FakeChain(req) { r ->
            forwardedUrl = r.data
            ok(r)
        })

        assertTrue(res is SuccessResult)
        assertEquals(url544, forwardedUrl)
    }
}
