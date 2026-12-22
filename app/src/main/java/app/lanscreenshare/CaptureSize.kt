package app.lanscreenshare

data class CaptureSize(val width: Int, val height: Int) {
    companion object {
        private const val SHORT_SIDE = 720

        /** Scales down to a 720-pixel short side; encoders need even dimensions. */
        fun fit(width: Int, height: Int): CaptureSize {
            val short = minOf(width, height)
            if (short <= 0) return CaptureSize(SHORT_SIDE, 1280)
            val scale = minOf(1f, SHORT_SIDE.toFloat() / short)
            fun even(value: Int) = maxOf(2, (value * scale).toInt() / 2 * 2)
            return CaptureSize(even(width), even(height))
        }
    }
}
