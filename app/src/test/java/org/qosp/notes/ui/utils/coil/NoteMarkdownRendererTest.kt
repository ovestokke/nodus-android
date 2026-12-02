package org.qosp.notes.ui.utils.coil

import android.content.Context
import android.graphics.drawable.Drawable
import android.view.ContextThemeWrapper
import android.widget.TextView
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.ImageResult
import coil.size.Size
import com.tfcporciuncula.flow.FlowSharedPreferences
import io.mockk.*
import io.noties.markwon.core.spans.LinkSpan
import io.noties.markwon.image.AsyncDrawableSpan
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.R
import org.qosp.notes.data.sync.nodus.integration.MemoryPreferences
import org.qosp.notes.data.sync.nodus.integration.NodusLocalAssets
import org.qosp.notes.preferences.*
import org.qosp.notes.ui.editor.markdown.NoteMarkdownRenderer
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NoteMarkdownRendererTest {
    private val context: Context get()=ContextThemeWrapper(RuntimeEnvironment.getApplication(),R.style.AppTheme)

    @Test fun canonicalImageDestinationsStayCanonicalAndFileLinksUseTheNoteCallback() {
        val preferences=PreferenceRepository(MemoryPreferences(),mockk(relaxed=true))
        val assets=mockk<NodusLocalAssets>()
        val renderer=NoteMarkdownRenderer(context,preferences,assets)
        val path="/api/v2/blobs/blob-one/content"
        val source="![Original alt]($path)\n\n[Download]($path)\n\n<script>inactive</script>"
        val clicks=mutableListOf<String>()
        val markdown=renderer.forNote(41){clicks+="one:$it"}
        val display=markdown.toMarkdown(source)
        val images=display.getSpans(0,display.length,AsyncDrawableSpan::class.java)
        assertEquals(1,images.size)
        assertEquals(path,images.single().drawable.destination)
        val links=display.getSpans(0,display.length,LinkSpan::class.java)
        assertEquals(1,links.size)
        val other=renderer.forNote(42){clicks+="two:$it"}.toMarkdown("[Other]($path)")
        other.getSpans(0,other.length,LinkSpan::class.java).single().onClick(TextView(context))
        links.single().onClick(TextView(context))
        assertEquals(listOf("two:$path","one:$path"),clicks)
        coVerify(exactly=0){assets.resolve(any(),any(),any())} // Rendering itself never starts an authenticated HTTP fetch.
        assertTrue(display.toString().contains("Original alt"))
    }

    @Test fun arbitraryLocalAndUnsafeImageDestinationsAreNotSentToCoil() {
        for(value in listOf("/api/v2/blobs/b/content","file:///private/secret","content://private/secret","data:image/svg+xml,<svg/>","javascript:alert(1)","http://plain.example/image","https://user:secret@example.com/image"))
            assertNull(value,CoilImagesPlugin.imageUrl(value))
        assertNotNull(CoilImagesPlugin.imageUrl("https://external.example/image.png"))
    }

    @Test fun storedNextcloudAuthenticationNeverAccompaniesForeignOrNodusReferences():Unit=runBlocking {
        val shared=mockk<FlowSharedPreferences>()
        every {shared.getString(PreferenceRepository.NEXTCLOUD_INSTANCE_URL,"").asFlow()} returns flowOf("https://cloud.example/path/")
        every {shared.getString(PreferenceRepository.NEXTCLOUD_USERNAME,"").asFlow()} returns flowOf("synthetic-user")
        every {shared.getString(PreferenceRepository.NEXTCLOUD_PASSWORD,"").asFlow()} returns flowOf("synthetic-password")
        val preferences=PreferenceRepository(MemoryPreferences(),shared)
        preferences.set(CloudService.NEXTCLOUD)
        assertNotNull(CoilImagesPlugin.request(context,preferences,"https://cloud.example/image.png").headers["Authorization"])
        for(url in listOf("https://other.example/image.png","https://cloud.example.evil/image.png","https://cloud.example:444/image.png","/api/v2/blobs/b/content"))
            assertNull(CoilImagesPlugin.request(context,preferences,url).headers["Authorization"])
        clearMocks(shared,answers=false)
        preferences.set(CloudService.NODUS)
        assertNull(CoilImagesPlugin.request(context,preferences,"https://cloud.example/image.png").headers["Authorization"])
        verify(exactly=0){shared.getString(any(),any())}
    }

    @Test fun authInterceptorAttachesNextcloudAuthAsynchronouslyOnlyForOwnOrigin():Unit=runBlocking {
        val shared=mockk<FlowSharedPreferences>()
        every {shared.getString(PreferenceRepository.NEXTCLOUD_INSTANCE_URL,"").asFlow()} returns flowOf("https://cloud.example/path/")
        every {shared.getString(PreferenceRepository.NEXTCLOUD_USERNAME,"").asFlow()} returns flowOf("synthetic-user")
        every {shared.getString(PreferenceRepository.NEXTCLOUD_PASSWORD,"").asFlow()} returns flowOf("synthetic-password")
        val preferences=PreferenceRepository(MemoryPreferences(),shared)
        val interceptor=CoilImagesPlugin.AuthInterceptor(preferences)

        suspend fun interceptData(data:Any?):ImageRequest {
            val initial=ImageRequest.Builder(context).data(data).build()
            var proceeded:ImageRequest?=null
            @OptIn(coil.annotation.ExperimentalCoilApi::class)
            class TestChain(override val request: ImageRequest, override val size: Size) : Interceptor.Chain {
                override fun withRequest(request: ImageRequest) = TestChain(request, size)
                override fun withSize(size: Size) = TestChain(request, size)
                override suspend fun proceed(request:ImageRequest):ImageResult {
                    proceeded=request
                    return ErrorResult(null,request,RuntimeException("stub"))
                }
            }
            interceptor.intercept(TestChain(initial, Size.ORIGINAL))
            return requireNotNull(proceeded)
        }

        preferences.set(CloudService.NEXTCLOUD)
        assertNotNull(interceptData("https://cloud.example/image.png").headers["Authorization"])
        assertNull(interceptData("https://other.example/image.png").headers["Authorization"])
        assertNull(interceptData("https://cloud.example:444/image.png").headers["Authorization"])
        assertNull(interceptData(NodusAssetImage(1,"/api/v2/blobs/b/content")).headers["Authorization"])
        assertNull(interceptData(null).headers["Authorization"])

        clearMocks(shared,answers=false)
        preferences.set(CloudService.NODUS)
        assertNull(interceptData("https://cloud.example/image.png").headers["Authorization"])
        verify(exactly=0){shared.getString(any(),any())}
    }

    @Test fun externalImageSchedulingDoesNotBlockOnPreferences() {
        val hangingStore=object:DataStore<Preferences> {
            override val data=flow<Preferences> { awaitCancellation() }
            override suspend fun updateData(transform:suspend (Preferences)->Preferences):Preferences=awaitCancellation()
        }
        val preferences=PreferenceRepository(hangingStore,mockk(relaxed=true))
        val renderer=NoteMarkdownRenderer(context,preferences,mockk())
        val display=renderer.forNote(41).toMarkdown("![External](https://external.example/image.png)")
        val drawable=display.getSpans(0,display.length,AsyncDrawableSpan::class.java).single().drawable
        val callback=mockk<Drawable.Callback>(relaxed=true)
        drawable.setCallback2(callback)
        drawable.setCallback2(null)
    }
}
