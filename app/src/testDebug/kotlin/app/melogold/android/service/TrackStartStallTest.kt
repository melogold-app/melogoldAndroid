package app.melogold.android.service

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.NoOpExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.test.core.app.ApplicationProvider
import app.melogold.android.Database
import app.melogold.android.MainApplication
import app.melogold.android.internal
import app.melogold.android.models.Format
import app.melogold.android.models.Song
import app.melogold.core.data.utils.UriCache
import app.melogold.providers.innertube.requests.StreamVisitor
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.net.InetSocketAddress
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * tasks/0019: the track must start from any state of the two caches. The real chain of the player
 * ([PlayerService.createYouTubeDataSourceResolverFactory] under the read-only downloads cache), a local server with
 * ranges instead of googlevideo and the WebM extractor. Each logical read must finish in a single open,
 * even when a block spans HTTP requests or different caches (tasks/0039).
 */
@RunWith(RobolectricTestRunner::class)
@Suppress("TooManyFunctions") // The playback cases share the HTTP server and both caches.
class TrackStartStallTest {
    private val context: Context = ApplicationProvider.getApplicationContext<MainApplication>()
    private var data = ByteArray(300_000) { (it % 251).toByte() }
    private val videoId = "stallTestId1"
    private val chunk = 64L * 1024

    private lateinit var server: HttpServer
    private val requests = mutableListOf<String>()

    @Volatile
    private var refuseAt: Long? = null
    private lateinit var playerCache: SimpleCache
    private lateinit var downloadsCache: SimpleCache
    private lateinit var dir: File

    private fun <T> io(block: () -> T): T = runBlocking(Dispatchers.IO) { block() }

    private val streamUri get() = Uri.parse("http://127.0.0.1:${server.address.port}/stream")

    @Before
    fun setUp() {
        dir = kotlin.io.path.createTempDirectory("stall").toFile()
        openCaches()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            requests += range.orEmpty()
            var start = 0
            var end = data.size - 1
            if (range != null) {
                val parts = range.removePrefix("bytes=").split("-")
                start = parts[0].toInt()
                parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.let { end = minOf(end, it.toInt()) }
            }
            if (start.toLong() == refuseAt) {
                ex.sendResponseHeaders(403, -1)
                ex.close()
                return@createContext
            }
            val body = data.copyOfRange(start, end + 1)
            if (range != null) {
                ex.responseHeaders.add("Content-Range", "bytes $start-$end/${data.size}")
                ex.sendResponseHeaders(206, body.size.toLong())
            } else ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        io {
            Database.internal.clearAllTables()
            Database.insert(Song(id = videoId, title = "t", durationText = "3:00", thumbnailUrl = null))
            Database.insert(Format(songId = videoId, contentLength = data.size.toLong()))
        }
    }

    @After
    fun tearDown() {
        server.stop(0)
        closeCaches()
        dir.deleteRecursively()
    }

    private fun openCaches() {
        val provider = StandaloneDatabaseProvider(context)
        playerCache = SimpleCache(File(dir, "player"), NoOpCacheEvictor(), provider)
        downloadsCache = SimpleCache(File(dir, "downloads"), NoOpCacheEvictor(), provider)
    }

    private fun closeCaches() {
        playerCache.release()
        downloadsCache.release()
    }

    private fun emptyCaches() {
        closeCaches()
        File(dir, "player").deleteRecursively()
        File(dir, "downloads").deleteRecursively()
        openCaches()
    }

    private fun uriCache() = UriCache<String, StreamMeta>().also {
        it.push(videoId, StreamMeta(data.size.toLong(), null), streamUri)
    }

    /** As the player has it: the resolving source (the player's cache under it) in the read-only downloads cache. */
    private fun playerSource(urls: UriCache<String, StreamMeta> = uriCache()): DataSource =
        PlayerService.createYouTubeDataSourceResolverFactory(
            context = context,
            cache = playerCache,
            downloadsCache = downloadsCache,
            chunkLength = chunk,
            uriCache = urls
        ).createDataSource()

    /**
     * Puts [length] bytes from [position] of the stream into [cache], as a play or a download would. A whole track
     * carries its length, as the downloader and `CachedTracks` leave it.
     */
    private fun preload(cache: Cache, position: Long, length: Long) {
        val source = CacheDataSource.Factory().setCache(cache)
            .setUpstreamDataSourceFactory(DefaultHttpDataSource.Factory())
            .createDataSource()
        val spec = DataSpec.Builder().setUri(streamUri).setKey(videoId).setPosition(position).setLength(length).build()
        CacheWriter(source, spec, null, null).cache()
        if (position == 0L && length == data.size.toLong()) {
            cache.applyContentMetadataMutations(
                videoId,
                ContentMetadataMutations().also { ContentMetadataMutations.setContentLength(it, length) }
            )
        }
        requests.clear()
    }

    private fun spec(position: Long) = DataSpec.Builder().setUri(videoId).setKey(videoId).setPosition(position)
        .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION or DataSpec.FLAG_DONT_CACHE_IF_LENGTH_UNKNOWN)
        .build()

    /** A clean end is final for a container parser. Never reopen the source to hide a short read. */
    private fun load(from: Long, source: DataSource = playerSource(), length: Long = C.LENGTH_UNSET.toLong()) {
        val to = if (length == C.LENGTH_UNSET.toLong()) data.size else (from + length).toInt()
        try {
            val opened = source.open(spec(from).buildUpon().setLength(length).build())
            if (opened != C.LENGTH_UNSET.toLong()) assertEquals(to - from, opened)
            assertContentEquals(data.copyOfRange(from.toInt(), to), DataSourceUtil.readToEnd(source))
        } finally {
            source.close()
        }
    }

    @Test
    fun uncachedTrackArrivesWholeAndPlaysAgainOffline() = io {
        load(0)
        assertEquals(5, requests.size, "one request per chunk")
        requests.clear()
        load(0)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun preloadedPrefixesAreNotRequestedAgain() = io {
        for (prefix in listOf(1_000L, 64L * 1024, 100_000L, 131_072L)) {
            emptyCaches()
            preload(playerCache, 0, prefix)
            load(0)
            assertTrue(requests.none { it.startsWith("bytes=0-") }, "cached prefix=$prefix requests=$requests")
        }
    }

    @Test
    fun onlyTheHoleInThePlayerCacheIsReadFromTheNetwork() = io {
        preload(playerCache, 0, 70_000)
        preload(playerCache, 200_000, 100_000)
        load(0)
        assertEquals(listOf("bytes=70000-135535", "bytes=135536-199999"), requests)
    }

    @Test
    fun wholePlayerCacheEntrySeeksOffline() = io {
        preload(playerCache, 0, data.size.toLong())
        for (from in listOf(0L, 1L, 150_000L, 299_999L)) load(from)
        assertEquals(emptyList(), requests)
    }

    @Test
    fun legacyCacheSpansPlayOfflineBeforeTheMetadataScan() = io {
        preload(playerCache, 0, 130_000)
        preload(playerCache, 130_000, 170_000)
        load(0)
        load(210_000)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun serverSuppliesMissingLengthAndTheLastRangeIsShorter() = io {
        val urls = UriCache<String, StreamMeta>().also {
            it.push(videoId, StreamMeta(null, null), streamUri)
        }
        Database.insert(Format(songId = videoId, contentLength = null))
        load(0, playerSource(urls))
        assertEquals("bytes=262144-299999", requests.last())
        requests.clear()
        load(0)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun completeDownloadPlaysOffline() = io {
        preload(downloadsCache, 0, data.size.toLong())
        load(0)
        assertEquals(emptyList(), requests)
    }

    @Test
    fun trackInBothCachesPlaysOffline() = io {
        preload(downloadsCache, 0, data.size.toLong())
        preload(playerCache, 0, data.size.toLong())
        load(0)
        assertEquals(emptyList(), requests)
    }

    @Test
    fun unfinishedDownloadContinuesFromNetwork() = io {
        preload(downloadsCache, 0, 100_000)
        load(0)
        assertTrue(requests.first().startsWith("bytes=100000-"), requests.toString())
    }

    @Test
    fun downloadAndPlayerCacheCanSupplyDifferentPartsOfTheSameRead() = io {
        preload(downloadsCache, 0, 40_000)
        preload(playerCache, 40_000, 60_000)
        preload(downloadsCache, 150_000, 150_000)
        load(0)
        assertEquals(listOf("bytes=100000-149999"), requests)
    }

    @Test
    fun cachedTrackOpensWithTheFullRemainingLength() = io {
        preload(playerCache, 0, data.size.toLong())
        val source = playerSource()
        try {
            assertEquals(data.size - 137L, source.open(spec(137)))
        } finally {
            source.close()
        }
        load(137)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun boundedSeekOnlyRequestsMissingBytes() = io {
        load(from = 70_000, length = 100_000)
        assertEquals(listOf("bytes=70000-135535", "bytes=135536-169999"), requests)
        requests.clear()
        load(from = 70_000, length = 100_000)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun cachedPrefixIsPlayableBeforeResolvingAnyNetworkAddress() = io {
        preload(playerCache, 0, 20_000)
        val source = playerSource()
        try {
            source.open(spec(0))
            assertContentEquals(data.copyOfRange(0, 20_000), DataSourceUtil.readExactly(source, 20_000))
            assertTrue(requests.isEmpty())
        } finally {
            source.close()
        }
    }

    @Test
    fun refusalAtALaterRangeInvalidatesTheAddressAndKeepsThePrefix() = io {
        val urls = uriCache()
        StreamVisitor.visitorData = "flagged"
        refuseAt = chunk
        val error = assertFailsWith<InvalidResponseCodeException> { load(0, playerSource(urls)) }
        assertEquals(403, error.responseCode)
        assertNull(urls[videoId])
        assertNull(StreamVisitor.visitorData)
        assertTrue(playerCache.isCached(videoId, 0, chunk))

        refuseAt = null
        requests.clear()
        load(0)
        assertEquals("bytes=65536-131071", requests.first())
    }

    @Test
    fun localFileAndRemoteTrackCanUseTheSameSource() = io {
        val source = playerSource()
        val file = File(dir, "local").apply { writeBytes(data) }
        val local = DataSpec.Builder().setUri(Uri.fromFile(file)).setKey("local:probe").build()
        try {
            source.open(local)
            assertContentEquals(data, DataSourceUtil.readToEnd(source))
        } finally {
            source.close()
        }
        assertTrue(requests.isEmpty())
        assertTrue(playerCache.keys.isEmpty())
        load(0, source)
        assertEquals(5, requests.size)
    }

    @Test
    fun webmBlockStartingOnAChunkBoundaryIsNotMistakenForEndOfTrack() = io {
        checkWebmFrames(0)
    }

    @Test
    fun webmBlockSpanningTwoChunksDoesNotNeedALoadRetry() = io {
        checkWebmFrames(1)
    }

    @Test
    fun webmReadAcrossTwoHttpRangesYieldsBothPackets() = io {
        checkWebmFrames(0, cached = false)
    }

    /** Two Opus silence packets, one per WebM cluster. A Void element positions the first cluster's end. */
    private fun checkWebmFrames(overlap: Int, cached: Boolean = true) {
        val header = (
            "1a45dfa38b4282847765626d42858102" + // EBML, WebM
                "1853806701ffffffffffffff1549a966872ad7b1830f4240" + // segment, time base 1 ms
                "1654ae6babaea9d781018381028686415f4f505553" + // audio track 1, A_OPUS
                "63a2934f707573486561640102380180bb0000000000e1839f8102" // OpusHead, stereo
            ).hexToByteArray()
        val first = "1f43b6758ce78100a38781000080f8fffe".hexToByteArray()
        val second = "1f43b6758ce78114a38781000080f8fffe".hexToByteArray()
        val padding = chunk.toInt() + overlap - header.size - first.size - 4
        val void = byteArrayOf(0xec.toByte(), 0x20, (padding shr 8).toByte(), padding.toByte())
        data = header + void + ByteArray(padding) + first + second
        Database.insert(Format(songId = videoId, contentLength = data.size.toLong()))
        if (cached) preload(playerCache, 0, data.size.toLong())

        val source = playerSource()
        val extractor = MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED)
        try {
            val input = DefaultExtractorInput(source, 0, source.open(spec(0)))
            extractor.init(NoOpExtractorOutput())
            val seek = PositionHolder()
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(input, seek))
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(input, seek), "the second packet is still there")
            assertEquals(Extractor.RESULT_END_OF_INPUT, extractor.read(input, seek))
            assertEquals(data.size.toLong(), input.position)
            assertEquals(if (cached) 0 else 2, requests.size)
        } finally {
            extractor.release()
            source.close()
        }
    }
}
