package app.lanscreenshare

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureSizeTest {
    @Test fun `scales the short side to 720 and keeps the shape`() {
        assertEquals(CaptureSize(720, 1600), CaptureSize.fit(1080, 2400))
        assertEquals(CaptureSize(1600, 720), CaptureSize.fit(2400, 1080))
    }

    @Test fun `never enlarges and always returns even sizes`() {
        assertEquals(CaptureSize(320, 640), CaptureSize.fit(321, 641))
    }

    @Test fun `survives a missing size`() {
        assertEquals(CaptureSize(720, 1280), CaptureSize.fit(0, 0))
    }
}
