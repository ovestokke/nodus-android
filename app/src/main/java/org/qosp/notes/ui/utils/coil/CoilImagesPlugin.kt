package org.qosp.notes.ui.utils.coil

import android.content.Context
import android.graphics.drawable.Drawable
import android.text.Spanned
import android.widget.TextView
import coil.Coil.imageLoader
import coil.ImageLoader
import coil.intercept.Interceptor
import coil.request.Disposable
import coil.request.ImageRequest
import coil.request.ImageResult
import coil.target.Target
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.MarkwonSpansFactory
import io.noties.markwon.image.AsyncDrawable
import io.noties.markwon.image.AsyncDrawableLoader
import io.noties.markwon.image.AsyncDrawableScheduler
import io.noties.markwon.image.DrawableUtils
import io.noties.markwon.image.ImageSpanFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import org.commonmark.node.Image
import org.qosp.notes.data.sync.nextcloud.NextcloudConfig
import org.qosp.notes.preferences.PreferenceRepository
import org.qosp.notes.preferences.CloudService
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Nextcloud image authentication is restricted to the selected provider's exact origin.
 * Canonical Nodus assets are handled separately by the note-scoped local-byte reader.
 *
 * Original version:
 * @author Tyler Wong
 * @since 4.2.0
 */
class CoilImagesPlugin internal constructor(coilStore: CoilStore, imageLoader: ImageLoader) :
    AbstractMarkwonPlugin() {
    interface CoilStore {
        fun load(drawable: AsyncDrawable): ImageRequest
        fun cancel(disposable: Disposable)
    }

    private val coilAsyncDrawableLoader: CoilAsyncDrawableLoader = CoilAsyncDrawableLoader(coilStore, imageLoader)

    override fun configureSpansFactory(builder: MarkwonSpansFactory.Builder) {
        builder.setFactory(Image::class.java, ImageSpanFactory())
    }

    override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
        builder.asyncDrawableLoader(coilAsyncDrawableLoader)
    }

    override fun beforeSetText(textView: TextView, markdown: Spanned) {
        AsyncDrawableScheduler.unschedule(textView)
    }

    override fun afterSetText(textView: TextView) {
        AsyncDrawableScheduler.schedule(textView)
    }

    private class CoilAsyncDrawableLoader(
        private val coilStore: CoilStore,
        private val imageLoader: ImageLoader,
    ) :
        AsyncDrawableLoader() {
        private val cache: MutableMap<AsyncDrawable, Disposable?> = HashMap(2)
        override fun load(drawable: AsyncDrawable) {
            val loaded = AtomicBoolean(false)
            val target: Target = AsyncDrawableTarget(drawable, loaded)
            val request = coilStore.load(drawable).newBuilder()
                .target(target)
                .build()
            // @since 4.5.1 execute can return result _before_ disposable is created,
            //  thus `execute` would finish before we put disposable in cache (and thus result is
            //  not delivered)
            val disposable = imageLoader.enqueue(request)
            // if flag was not set, then job is running (else - finished before we got here)
            if (!loaded.get()) {
                // mark flag
                loaded.set(true)
                cache[drawable] = disposable
            }
        }

        override fun cancel(drawable: AsyncDrawable) {
            val disposable = cache.remove(drawable)
            if (disposable != null) {
                coilStore.cancel(disposable)
            }
        }

        override fun placeholder(drawable: AsyncDrawable): Drawable? {
            return null
        }

        private inner class AsyncDrawableTarget(
            private val drawable: AsyncDrawable,
            private val loaded: AtomicBoolean,
        ) : Target {
            override fun onSuccess(result: Drawable) {
                // @since 4.5.1 check finished flag (result can be delivered _before_ disposable is created)
                if (cache.remove(drawable) != null ||
                    !loaded.get()
                ) {
                    // mark
                    loaded.set(true)
                    if (drawable.isAttached) {
                        DrawableUtils.applyIntrinsicBoundsIfEmpty(result)
                        drawable.result = result
                    }
                }
            }

            override fun onStart(placeholder: Drawable?) {
                if (placeholder != null && drawable.isAttached) {
                    DrawableUtils.applyIntrinsicBoundsIfEmpty(placeholder)
                    drawable.result = placeholder
                }
            }

            override fun onError(error: Drawable?) {
                if (cache.remove(drawable) != null || !loaded.get()) {
                    loaded.set(true)
                    if (error != null && drawable.isAttached) {
                        DrawableUtils.applyIntrinsicBoundsIfEmpty(error)
                        drawable.result = error
                    }
                }
            }
        }
    }

    internal class AuthInterceptor(private val preferences: PreferenceRepository) : Interceptor {
        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
            val destination = chain.request.data as? String ?: return chain.proceed(chain.request)
            val headers = withContext(Dispatchers.IO) { authHeaders(preferences, destination) }
            val request = if (headers.isEmpty()) {
                chain.request
            } else {
                chain.request.newBuilder().apply {
                    headers.forEach { (key, value) -> addHeader(key, value) }
                }.build()
            }
            return chain.proceed(request)
        }
    }

    companion object {
        fun create(context: Context, preferenceRepository: PreferenceRepository): CoilImagesPlugin {
            val loader = imageLoader(context).newBuilder()
                .components { add(AuthInterceptor(preferenceRepository)) }
                .build()
            return create(
                object : CoilStore {
                    override fun load(drawable: AsyncDrawable): ImageRequest {
                        return ImageRequest.Builder(context).data(imageUrl(drawable.destination)?.toString()).build()
                    }

                    override fun cancel(disposable: Disposable) {
                        disposable.dispose()
                    }
                },
                loader
            )
        }

        internal fun imageUrl(destination: String): HttpUrl? = destination.toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.username.isEmpty() && it.password.isEmpty()
        }

        internal suspend fun authHeaders(preferences: PreferenceRepository, destination: String): Map<String, String> {
            val url = imageUrl(destination) ?: return emptyMap()
            // Canonical relative references belong to the note-scoped Nodus reader.
            // Stale Nextcloud credentials must not accompany arbitrary Markdown URLs.
            if (preferences.get<CloudService>().firstOrNull() != CloudService.NEXTCLOUD) return emptyMap()
            val config = NextcloudConfig.fromPreferences(preferences).firstOrNull() ?: return emptyMap()
            val origin = config.remoteAddress.toHttpUrlOrNull() ?: return emptyMap()
            return if (url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port) {
                config.authenticationHeaders
            } else {
                emptyMap()
            }
        }

        internal suspend fun request(context: Context, preferences: PreferenceRepository, destination: String): ImageRequest {
            val url = imageUrl(destination)
            val builder = ImageRequest.Builder(context).data(url?.toString())
            if (url != null) {
                authHeaders(preferences, url.toString()).forEach { (key, value) -> builder.addHeader(key, value) }
            }
            return builder.build()
        }

        fun create(
            coilStore: CoilStore,
            imageLoader: ImageLoader,
        ): CoilImagesPlugin {
            return CoilImagesPlugin(coilStore, imageLoader)
        }
    }
}
