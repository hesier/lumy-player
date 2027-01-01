@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.hesier.lumy.ui.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.SampleQueue
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.SubtitleParser
import com.hesier.lumy.plex.PlexHlsRecovery
import java.util.concurrent.atomic.AtomicInteger

internal fun plexHlsSource(item: MediaItem, sources: DataSource.Factory, subtitles: SubtitleParser.Factory): HlsMediaSource {
    val generation = AtomicInteger()
    val master = checkNotNull(item.localConfiguration).uri.toString()
    val factory = HlsDataSourceFactory { type ->
        val source = sources.createDataSource()
        if (type == C.DATA_TYPE_MEDIA) PlexSegmentSource(source, master, generation) else source
    }
    return HlsMediaSource.Factory(factory).setExtractorFactory(plexHlsExtractors(subtitles, generation)).createMediaSource(item)
}

internal class PlexSegmentSource(
    private val source: DataSource,
    master: String,
    private val generation: AtomicInteger,
) : DataSource by source {
    private val recovery = PlexHlsRecovery(master)
    private var restarted: DataSpec? = null

    override fun getResponseHeaders() = source.responseHeaders

    override fun open(dataSpec: DataSpec): Long {
        // Media3 counts bytes across retries, including the discarded prefix of the old mux.
        val base = restarted?.takeIf { it.uri == dataSpec.uri && it.position <= dataSpec.position }
        restarted = base
        val spec = if (base == null) dataSpec else dataSpec.buildUpon().setPosition(dataSpec.position - base.position).build()
        val length = try {
            source.open(spec)
        } catch (e: InvalidResponseCodeException) {
            if (e.responseCode != 404) throw e
            source.close()
            // A new mux can start at a different keyframe. Byte offsets from the old one are unsafe.
            val whole = dataSpec.buildUpon().setPosition(0).setLength(C.LENGTH_UNSET.toLong()).build()
            if (!recovery.recover(dataSpec.uri.toString()) { status(whole.withUri(Uri.parse(it))) }) throw e
            restarted = dataSpec.takeIf { it.position != 0L }
            generation.incrementAndGet()
            source.open(whole)
        }
        recovery.loaded()
        return length
    }

    private fun status(spec: DataSpec): Int = try {
        source.open(spec)
        200
    } catch (e: InvalidResponseCodeException) {
        e.responseCode
    } finally {
        source.close()
    }
}

private fun plexHlsExtractors(subtitles: SubtitleParser.Factory, generation: AtomicInteger): HlsExtractorFactory {
    val factory = DefaultHlsExtractorFactory().setSubtitleParserFactory(subtitles)
    return HlsExtractorFactory { uri, format, captions, clock, headers, input, playerId ->
        val extractor = factory.createExtractor(uri, format, captions, clock, headers, input, playerId)
        object : HlsMediaChunkExtractor by extractor {
            override fun init(output: ExtractorOutput) {
                extractor.init(object : ForwardingExtractorOutput(output) {
                    override fun track(id: Int, type: Int): TrackOutput {
                        val track = super.track(id, type)
                        if (track !is SampleQueue || (type != C.TRACK_TYPE_AUDIO && type != C.TRACK_TYPE_VIDEO)) return track
                        return SplicingTrack(track, generation)
                    }
                })
            }
        }
    }
}

// Plex can resume at the preceding keyframe under the same playlist URL.
internal class SplicingTrack(private val queue: SampleQueue, private val generation: AtomicInteger) : ForwardingTrackOutput(queue) {
    private var seen = generation.get()

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        if (flags and C.BUFFER_FLAG_KEY_FRAME != 0 && seen != generation.get()) {
            seen = generation.get()
            if (timeUs <= queue.largestQueuedTimestampUs) queue.splice()
        }
        super.sampleMetadata(timeUs, flags, size, offset, cryptoData)
    }
}
