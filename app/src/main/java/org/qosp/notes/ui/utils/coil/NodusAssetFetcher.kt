package org.qosp.notes.ui.utils.coil

import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.request.Options
import kotlinx.coroutines.CancellationException
import okio.buffer
import okio.source
import org.qosp.notes.data.sync.nodus.integration.NodusLocalAssets
import java.io.IOException

internal data class NodusAssetImage(val noteId: Long, val destination: String)

/** Coil never receives a Nodus HTTP URL, bearer credential or unverified local path. */
internal class NodusAssetFetcher(
    private val data: NodusAssetImage, private val options: Options, private val assets: NodusLocalAssets
) : Fetcher {
    override suspend fun fetch(): SourceResult {
        try {
            val asset = assets.resolve(data.noteId, data.destination, inlineImage = true)
            val stream = assets.open(asset)
            return try { SourceResult(ImageSource(stream.source().buffer(), options.context), asset.mediaType, DataSource.DISK) }
            catch (error: Throwable) { stream.close(); throw error }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { throw IOException("Image unavailable") }
    }

    class Factory(private val assets: NodusLocalAssets) : Fetcher.Factory<NodusAssetImage> {
        override fun create(data: NodusAssetImage, options: Options, imageLoader: ImageLoader): Fetcher = NodusAssetFetcher(data, options, assets)
    }
}
