package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.*
import org.junit.Test

class DeviceToolsTest {
    @Test fun relativeAndAbsoluteDeviceLevelsRespectHardwareBounds() {
        assertEquals(5, deviceLevel(2, 0, 10, 50, null))
        assertEquals(3, deviceLevel(2, 0, 10, null, 1))
        assertEquals(1, deviceLevel(2, 0, 10, null, -1))
        assertEquals(10, deviceLevel(9, 0, 10, null, 50))
        assertEquals(1, deviceLevel(10, 1, 255, null, -100))
        assertEquals(2, deviceLevel(2, 0, 10, null, 0))
    }
}
