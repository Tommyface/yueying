package com.yueying.player

import com.yueying.player.ui.BackdropGate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 批次E单测：真 backdrop blur 门禁纯逻辑（任一条件不满足回落假玻璃）。 */
class BackdropGateTest {

    @Test fun allConditionsMetEnables() {
        assertTrue(BackdropGate.enabled(
            sdkInt = 37, hasBackdropApi = true, isLowRamDevice = false,
            memoryClassMb = 256, powerSaveMode = false))
        assertTrue(BackdropGate.enabled(
            sdkInt = 38, hasBackdropApi = true, isLowRamDevice = false,
            memoryClassMb = 129, powerSaveMode = false))
    }

    @Test fun oldSdkFallsBack() {
        assertFalse(BackdropGate.enabled(
            sdkInt = 36, hasBackdropApi = true, isLowRamDevice = false,
            memoryClassMb = 256, powerSaveMode = false))
    }

    @Test fun missingBackdropApiFallsBack() {
        // SDK 37 但非 37.2（无 setBackdropRenderEffect）仍回落
        assertFalse(BackdropGate.enabled(
            sdkInt = 37, hasBackdropApi = false, isLowRamDevice = false,
            memoryClassMb = 256, powerSaveMode = false))
    }

    @Test fun lowEndFallsBack() {
        assertFalse(BackdropGate.enabled(
            sdkInt = 37, hasBackdropApi = true, isLowRamDevice = true,
            memoryClassMb = 256, powerSaveMode = false))
        assertFalse(BackdropGate.enabled(
            sdkInt = 37, hasBackdropApi = true, isLowRamDevice = false,
            memoryClassMb = 128, powerSaveMode = false))
    }

    @Test fun progressiveGate() {
        assertTrue(BackdropGate.progressiveEnabled(33, false, 256, false))
        assertFalse(BackdropGate.progressiveEnabled(32, false, 256, false))
        assertFalse(BackdropGate.progressiveEnabled(37, true, 256, false))
        assertFalse(BackdropGate.progressiveEnabled(37, false, 128, false))
        assertFalse(BackdropGate.progressiveEnabled(37, false, 256, true))
    }

    @Test fun windowBlurGate() {
        assertTrue(BackdropGate.windowBlurEnabled(31, false, 256, false))
        assertFalse(BackdropGate.windowBlurEnabled(30, false, 256, false))
        assertFalse(BackdropGate.windowBlurEnabled(37, true, 256, false))
        assertFalse(BackdropGate.windowBlurEnabled(37, false, 256, true))
    }

    @Test fun powerSaveFallsBack() {
        assertFalse(BackdropGate.enabled(
            sdkInt = 37, hasBackdropApi = true, isLowRamDevice = false,
            memoryClassMb = 256, powerSaveMode = true))
    }
}
