package com.margelo.nitro.pulseeditor.media

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.AdtsExtractor
import androidx.media3.extractor.amr.AmrExtractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.inspector.MediaExtractorCompat

/**
 * Media3's extractors plus [CafExtractor], for every reader of narration takes: the preview's
 * CompositionPlayer, Transformer (merge), the Inspector (probe) and [com.margelo.nitro.pulseeditor.ExtractAudio].
 * The defaults are the ones CompositionPlayer and Transformer build for themselves (constant
 * bitrate seeking for ADTS and AMR, clipping in the media period; the Inspector's for probes). CAF is tried first: its sniff
 * reads 8 bytes, and float PCM could otherwise look like an MP3 frame sync to a later sniffer.
 * Settings Media3 makes on the factory (subtitles, scrubbing's sample dependencies) are passed on.
 */
@OptIn(UnstableApi::class)
internal class PulseExtractorsFactory(mp4Flags: Int = 0) : ExtractorsFactory {
  private val defaults = DefaultExtractorsFactory()
    .setAdtsExtractorFlags(AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
    .setAmrExtractorFlags(AmrExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
    .setMp4ExtractorFlags(mp4Flags)

  override fun createExtractors(): Array<Extractor> = arrayOf<Extractor>(CafExtractor()) + defaults.createExtractors()

  override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
    arrayOf<Extractor>(CafExtractor()) + defaults.createExtractors(uri, responseHeaders)

  @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
  override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
    defaults.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
    return this
  }

  override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
    defaults.setSubtitleParserFactory(subtitleParserFactory)
    return this
  }

  override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int): ExtractorsFactory {
    defaults.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies)
    return this
  }

  override fun setParseHagcMetadata(parseHagcMetadata: Boolean): ExtractorsFactory {
    defaults.setParseHagcMetadata(parseHagcMetadata)
    return this
  }

  companion object {
    /** A media source factory reading through these extractors. */
    fun mediaSourceFactory(context: Context): MediaSource.Factory =
      DefaultMediaSourceFactory(context, PulseExtractorsFactory()).setEnableClippingInMediaPeriod(true)

    /** The Inspector's own media source factory (header-only MP4 reads), plus CAF. */
    fun probeSourceFactory(context: Context): MediaSource.Factory =
      DefaultMediaSourceFactory(context, PulseExtractorsFactory(Mp4Extractor.FLAG_READ_SEF_DATA or Mp4Extractor.FLAG_OMIT_TRACK_SAMPLE_TABLE))

    /** A MediaExtractorCompat reading through these extractors. */
    fun extractor(context: Context): MediaExtractorCompat =
      MediaExtractorCompat(PulseExtractorsFactory(), DefaultDataSource.Factory(context))
  }
}
