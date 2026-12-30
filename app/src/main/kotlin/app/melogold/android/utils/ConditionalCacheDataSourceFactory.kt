package app.melogold.android.utils

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/** Route each open independently. The cache has its own network source; local files bypass both. */
@OptIn(UnstableApi::class)
class ConditionalCacheDataSourceFactory(
    private val cacheDataSourceFactory: DataSource.Factory,
    private val directDataSourceFactory: DataSource.Factory,
    private val shouldCache: (DataSpec) -> Boolean
) : DataSource.Factory {
    override fun createDataSource() = object : DataSource {
        private val cached = cacheDataSourceFactory.createDataSource()
        private val direct = directDataSourceFactory.createDataSource()
        private var source: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            cached.addTransferListener(transferListener)
            direct.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val selected = if (shouldCache(dataSpec)) cached else direct
            source = selected // close() is required even if open() fails.
            return selected.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int) =
            checkNotNull(source).read(buffer, offset, length)

        override fun getUri() = source?.uri

        override fun getResponseHeaders() = source?.responseHeaders.orEmpty()

        override fun close() {
            val current = source
            source = null
            current?.close()
        }
    }
}
