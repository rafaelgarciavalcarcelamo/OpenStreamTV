package dev.openstream.tv.player

internal object VodSeekPosition {
    fun clamp(requestedMs: Long, durationMs: Long, seekable: Boolean): Long? =
        if (seekable && durationMs > 0L) requestedMs.coerceIn(0L, durationMs) else null
}
