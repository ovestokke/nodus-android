package org.qosp.notes.data.sync.nodus.engine

import android.graphics.BitmapFactory
import java.io.InputStream

/** Preview policy only; rejected previews remain retained/downloadable attachment bytes. */
internal object NodusImagePreview {
    const val MAX_BYTES = 32L * 1024 * 1024
    const val MAX_PIXELS = 64L * 1024 * 1024
    val TYPES = setOf("image/png", "image/jpeg", "image/webp", "image/gif", "image/avif")

    fun mediaType(input: InputStream): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeStream(input, null, bounds)
        return bounds.outMimeType?.takeIf {
            it in TYPES && bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outWidth.toLong() * bounds.outHeight <= MAX_PIXELS
        }
    }
}
