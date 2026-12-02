package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.*
import org.junit.Test

class DeviceToolsTest {
    @Test fun legacyOptionsDoNotExpandCapabilities() {
        val old = listOf(LocalToolOption.DeviceBattery, LocalToolOption.DeviceVolume)
        assertEquals(listOf("battery"), deviceKinds(old, LocalToolOption.DeviceInfo))
        assertEquals(listOf("volume"), deviceKinds(old, LocalToolOption.DeviceControl))
        assertTrue(isPartialDeviceGroup(old, LocalToolOption.DeviceControl))
        assertTrue(isLocalToolEnabled(old, LocalToolOption.DeviceInfo))
        val disabled = setLocalToolEnabled(old, LocalToolOption.DeviceControl, false)
        assertEquals(emptyList<String>(), deviceKinds(disabled, LocalToolOption.DeviceControl))
        assertEquals(listOf("battery"), deviceKinds(disabled, LocalToolOption.DeviceInfo))
        val enabled = setLocalToolEnabled(disabled, LocalToolOption.DeviceControl, true)
        assertEquals(listOf("volume", "brightness", "torch"), deviceKinds(enabled, LocalToolOption.DeviceControl))
        assertFalse(isPartialDeviceGroup(enabled, LocalToolOption.DeviceControl))
    }

    @Test fun relativeAndAbsoluteDeviceLevelsRespectHardwareBounds() {
        assertEquals(5, deviceLevel(2, 0, 10, 50, null))
        assertEquals(3, deviceLevel(2, 0, 10, null, 1))
        assertEquals(1, deviceLevel(2, 0, 10, null, -1))
        assertEquals(10, deviceLevel(9, 0, 10, null, 50))
        assertEquals(1, deviceLevel(10, 1, 255, null, -100))
        assertEquals(2, deviceLevel(2, 0, 10, null, 0))
    }
}
