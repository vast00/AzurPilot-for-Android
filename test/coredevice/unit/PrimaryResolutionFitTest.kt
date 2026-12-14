package com.azurpilot.ghio.coredevice.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 验证主屏 16:9 换算取物理尺寸内最大的 16 与 9 整倍数，方向跟随原屏，过小时不切换。
 *
 * Verifies the primary 16:9 fit picks the largest 16/9 multiple within the physical size,
 * follows the display orientation, and refuses screens that are too small.
 */
class PrimaryResolutionFitTest {
    @Test
    fun fitsTheLargest16x9WithinThePhysicalSize() {
        assertEquals(1440 to 2560, PrimaryResolutionSwitch.fit16x9(1600, 2560))
        assertEquals(2560 to 1440, PrimaryResolutionSwitch.fit16x9(2560, 1600))
        assertEquals(1280 to 720, PrimaryResolutionSwitch.fit16x9(1280, 720))
        assertEquals(1080 to 1920, PrimaryResolutionSwitch.fit16x9(1080, 2400))
    }

    @Test
    fun refusesScreensBelow720p() {
        assertNull(PrimaryResolutionSwitch.fit16x9(720, 1200))
        assertNull(PrimaryResolutionSwitch.fit16x9(0, 0))
    }
}
