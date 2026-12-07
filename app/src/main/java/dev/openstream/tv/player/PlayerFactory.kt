package dev.openstream.tv.player

import android.content.Context
import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.AudioAttributes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import dev.openstream.tv.data.BufferPreset
import dev.openstream.tv.data.DecoderPreference
import dev.openstream.tv.data.Preferences
import dev.openstream.tv.BuildConfig
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
object PlayerFactory {
    fun liveOffsetMs(preferences: Preferences): Long =
        if (BuildConfig.IS_MOBILE) preferences.liveOffsetMs.toLong().coerceAtLeast(3_000L)
        else preferences.liveOffsetMs.toLong().coerceIn(3_000L, 8_000L)

    private val ffmpegSupportMethod by lazy {
        runCatching {
            val library = Class.forName("androidx.media3.decoder.ffmpeg.FfmpegLibrary")
            if (library.getMethod("isAvailable").invoke(null) == true) {
                library.getMethod("supportsFormat", String::class.java)
            } else null
        }.getOrNull()
    }

    private fun hasSoftwareAudioDecoder(mime: String?): Boolean = mime != null &&
        runCatching { ffmpegSupportMethod?.invoke(null, mime) == true }.getOrDefault(false)

    fun create(
        context: Context,
        preferences: Preferences,
        videoDecoderOverride: () -> DecoderPreference? = { null },
        audioDecoderOverride: () -> DecoderPreference? = { null },
        preferPcmForDolby: Boolean = false,
    ): ExoPlayer {
        val preset = preferences.bufferPreset
        val minMs = if (preset == BufferPreset.PERSONALIZADO) preferences.customMinMs else preset.minMs
        val maxMs = if (preset == BufferPreset.PERSONALIZADO) preferences.customMaxMs else preset.maxMs
        val playMs = if (preset == BufferPreset.PERSONALIZADO) preferences.customPlayMs else preset.playMs
        val rebufferMs = if (preset == BufferPreset.PERSONALIZADO) preferences.customRebufferMs else preset.rebufferMs
        val loadControl = DefaultLoadControl.Builder().apply {
            if (BuildConfig.IS_MOBILE) {
                setBufferDurationsMs(minMs, maxMs.coerceAtLeast(minMs), playMs, rebufferMs)
                setPrioritizeTimeOverSizeThresholds(true)
            } else {
                val minimum = minMs.coerceIn(3_000, 12_000)
                setBufferDurationsMs(minimum, maxMs.coerceIn(minimum, 30_000),
                    playMs.coerceIn(500, 1_500), rebufferMs.coerceIn(1_000, 3_000))
                setTargetBufferBytes(24 * 1024 * 1024)
                setPrioritizeTimeOverSizeThresholds(false)
            }
        }.build()
        val codecSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val available = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
            val preference = when {
                mimeType.startsWith("video/") -> videoDecoderOverride() ?: preferences.videoDecoder
                mimeType.startsWith("audio/") -> audioDecoderOverride() ?: preferences.audioDecoder
                else -> DecoderPreference.AUTOMATICO
            }
            when (preference) {
                DecoderPreference.AUTOMATICO -> available
                DecoderPreference.HARDWARE -> available.sortedByDescending { it.hardwareAccelerated }
                DecoderPreference.SOFTWARE -> available.sortedByDescending { it.softwareOnly }
            }
        }
        val useSoftwareAudio = preferPcmForDolby && !BuildConfig.IS_MOBILE &&
            hasSoftwareAudioDecoder(MimeTypes.AUDIO_E_AC3)
        val renderers = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean,
            ): AudioSink? {
                if (!preferPcmForDolby) {
                    return super.buildAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParams)
                }
                val output = AudioTrackAudioOutputProvider.Builder(context).build()
                val pcmPreferredOutput = object : ForwardingAudioOutputProvider(output) {
                    override fun getFormatSupport(config: AudioOutputProvider.FormatConfig): AudioOutputProvider.FormatSupport {
                        val format = config.format
                        if (!config.enableTunneling && VodAudioPolicy.shouldPreferPcm(
                                format.sampleMimeType, format.drmInitData != null,
                            ) {
                                if (useSoftwareAudio && hasSoftwareAudioDecoder(format.sampleMimeType)) true
                                else try {
                                    MediaCodecUtil.getDecoderInfosSoftMatch(codecSelector, format, false, false)
                                        .any { it.isFormatSupported(context, format) }
                                } catch (_: MediaCodecUtil.DecoderQueryException) {
                                    false
                                }
                            }
                        ) {
                            // ExoPlayer will decode to PCM instead of sending Dolby over HDMI.
                            return AudioOutputProvider.FormatSupport.Builder().build()
                        }
                        return super.getFormatSupport(config)
                    }
                }
                val stereoMix = ChannelMixingAudioProcessor().apply {
                    // Android channel order: use Media3's surround-to-stereo coefficients.
                    for (channels in 1..32) {
                        val matrix = if (channels in 3..6) {
                            ChannelMixingMatrix.createForConstantPower(channels, 2).scaleBy(0.7f)
                        } else {
                            ChannelMixingMatrix.createForConstantGain(channels, channels)
                        }
                        putChannelMixingMatrix(matrix)
                    }
                }
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false)
                    .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                    .setAudioProcessors(arrayOf(stereoMix))
                    .setAudioOutputProvider(pcmPreferredOutput)
                    .build()
            }
        }.setExtensionRendererMode(
            if (useSoftwareAudio) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
            else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
        ).setMediaCodecSelector(codecSelector)
            .setEnableDecoderFallback(preferences.decoderFallback)
            .also {
                if (preferences.asynchronousCodecQueueing && Build.VERSION.SDK_INT in 23..30) {
                    it.forceEnableMediaCodecAsynchronousQueueing()
                }
            }
        val httpClient = OkHttpClient.Builder()
            .connectTimeout(preferences.connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(preferences.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(preferences.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
        val dataSource = OkHttpDataSource.Factory(httpClient)
            .setUserAgent(preferences.userAgent)
        val mediaSourceFactory = DefaultMediaSourceFactory(context)
            .setDataSourceFactory(dataSource)
            .setLoadErrorHandlingPolicy(StableLoadErrorPolicy())
            .setLiveTargetOffsetMs(liveOffsetMs(preferences))
        return ExoPlayer.Builder(context, renderers)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .setReleaseTimeoutMs(1_500L)
            .setDetachSurfaceTimeoutMs(1_000L)
            .setLivePlaybackSpeedControl(
                DefaultLivePlaybackSpeedControl.Builder()
                    .setFallbackMinPlaybackSpeed(0.98f)
                    .setFallbackMaxPlaybackSpeed(1.02f)
                    .setTargetLiveOffsetIncrementOnRebufferMs(3_000)
                    .build()
            )
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
            .apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .setUsage(C.USAGE_MEDIA)
                        .build(),
                    true,
                )
                trackSelectionParameters = trackSelectionParameters.buildUpon().apply {
                    if (preferences.maxVideoHeight > 0) {
                        val width = preferences.maxVideoHeight * 16 / 9
                        setMaxVideoSize(width, preferences.maxVideoHeight)
                    }
                    if (preferences.preferredAudioLanguage.isNotBlank()) setPreferredAudioLanguage(preferences.preferredAudioLanguage)
                    if (preferences.preferredSubtitleLanguage.isNotBlank()) setPreferredTextLanguage(preferences.preferredSubtitleLanguage)
                }.build()
            }
    }
}
