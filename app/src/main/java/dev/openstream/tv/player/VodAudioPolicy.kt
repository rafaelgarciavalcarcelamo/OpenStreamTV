package dev.openstream.tv.player

/** Leave direct output available for formats without a usable local decoder. */
internal object VodAudioPolicy {
    fun isDolbyDigital(mime: String?): Boolean =
        mime == "audio/ac3" || mime == "audio/eac3" || mime == "audio/eac3-joc"

    fun shouldPreferPcm(mime: String?, protectedContent: Boolean, hasDecoder: () -> Boolean): Boolean =
        !protectedContent && isDolbyDigital(mime) && hasDecoder()
}
