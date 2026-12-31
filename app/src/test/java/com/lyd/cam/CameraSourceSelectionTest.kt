package com.lyd.cam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraSourceSelectionTest {
    private val devices=listOf("camera:0","camera:1","usb:/dev/bus/usb/001/002")
    @Test fun exactCameraSelectionIsRetained(){
        assertEquals("camera:1",resolveCameraSourceId("camera:1",devices))
    }
    @Test fun removedPhysicalCameraMigratesToParent(){
        assertEquals("camera:1",resolveCameraSourceId("camera:1:23",devices))
    }
    @Test fun directlyExposedIdTakesPrecedenceOverLegacyPrefix(){
        assertEquals("camera:1:23",resolveCameraSourceId("camera:1:23",devices+"camera:1:23"))
    }
    @Test fun usbSelectionIsRetainedAndUnavailableUsbFallsBack(){
        assertEquals(devices.last(),resolveCameraSourceId(devices.last(),devices))
        assertEquals("camera:0",resolveCameraSourceId(devices.last(),devices.dropLast(1)))
    }
    @Test fun missingCamerasUseAvailableDefaultOrNull(){
        assertEquals("camera:0",resolveCameraSourceId("camera:9:50",devices))
        assertEquals("camera:0",resolveCameraSourceId(null,devices))
        assertNull(resolveCameraSourceId("camera:0",emptyList()))
    }
}
