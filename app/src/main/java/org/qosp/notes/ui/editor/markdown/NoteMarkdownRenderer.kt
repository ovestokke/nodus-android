package org.qosp.notes.ui.editor.markdown

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import coil.ImageLoader
import coil.request.CachePolicy
import coil.request.Disposable
import coil.request.ImageRequest
import io.noties.markwon.LinkResolver
import io.noties.markwon.Markwon
import io.noties.markwon.image.AsyncDrawable
import kotlinx.coroutines.Dispatchers
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import org.qosp.notes.R
import org.qosp.notes.data.sync.nodus.integration.NodusLocalAssets
import org.qosp.notes.di.MarkwonModule
import org.qosp.notes.preferences.PreferenceRepository
import org.qosp.notes.ui.utils.coil.CoilImagesPlugin
import org.qosp.notes.ui.utils.coil.NodusAssetFetcher
import org.qosp.notes.ui.utils.coil.NodusAssetImage
import org.qosp.notes.ui.utils.openHttpLink

/** Each rendered document captures its own note identity; no mutable global image context. */
class NoteMarkdownRenderer internal constructor(
    private val context: Context, private val preferences: PreferenceRepository, assets: NodusLocalAssets
) {
    private val loader = ImageLoader.Builder(context)
        .okHttpClient(OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE).build())
        .components {
            add(NodusAssetFetcher.Factory(assets))
            add(CoilImagesPlugin.AuthInterceptor(preferences))
        }
        .build()

    fun forNote(
        noteId: Long,
        renderContext: Context = context,
        interactiveTasks: Boolean = false,
        onFileLink: (String) -> Unit = {},
    ): Markwon {
        val images = CoilImagesPlugin.create(object : CoilImagesPlugin.CoilStore {
            override fun load(drawable: AsyncDrawable): ImageRequest {
                val destination = drawable.destination
                val builder = if (NodusLocalAssets.blobId(destination) != null) {
                    ImageRequest.Builder(context).data(NodusAssetImage(noteId, destination)).fetcherDispatcher(Dispatchers.IO)
                        // The local byte store is the cache. A cached bitmap must not bypass
                        // membership, realm or hash checks after detach/re-pairing/corruption.
                        .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED)
                        .networkCachePolicy(CachePolicy.DISABLED)
                } else {
                    ImageRequest.Builder(context).data(CoilImagesPlugin.imageUrl(destination)?.toString())
                }
                return builder.size(2048, 2048).error(UnavailableImage(context)).fallback(UnavailableImage(context)).build()
            }
            override fun cancel(disposable: Disposable) { disposable.dispose() }
        }, loader)
        val links = LinkResolver { view, destination ->
            if (NodusLocalAssets.blobId(destination) != null) onFileLink(destination)
            else openHttpLink(view.context, destination)
        }
        return MarkwonModule.getMarkwon(
            context = renderContext,
            preferenceRepository = preferences,
            images = images,
            links = links,
            interactiveTasks = interactiveTasks,
        )
    }
}

private class UnavailableImage(context: Context) : Drawable() {
    private val label = context.getString(R.string.nodus_image_unavailable)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.GRAY
        textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,14f,context.resources.displayMetrics)
    }
    private val padding = 8 * context.resources.displayMetrics.density
    override fun getIntrinsicWidth() = (paint.measureText(label) + padding * 2).toInt()
    override fun getIntrinsicHeight() = (paint.fontSpacing + padding * 2).toInt()
    override fun draw(canvas: Canvas) { canvas.drawText(label, bounds.left + padding, bounds.top + padding - paint.fontMetrics.top, paint) }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
