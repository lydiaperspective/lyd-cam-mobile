package com.lyd.cam

import org.junit.Assert.*
import org.junit.Test

class ZoomControlsTest{
    @Test fun nativeRatioSupportsZoomOutAndIn(){
        val config=ZoomConfiguration.select(true,.5f,10f,true,4f)
        assertEquals(ZoomMethod.RATIO,config.method)
        assertEquals(1f,config.range.normal,0f)
        assertEquals(.5f,config.range.scale(1f,.25f),0f)
        assertEquals(10f,config.range.scale(8f,2f),0f)
        assertEquals(2f,config.range.scale(1f,2f),0f)
    }
    @Test fun fallbackRequiresAdvertisedCropKeyAndMax(){
        val config=ZoomConfiguration.select(false,null,null,true,4f)
        assertEquals(ZoomMethod.CROP,config.method)
        assertEquals(1f,config.range.minimum,0f)
        assertEquals(4f,config.range.maximum,0f)
        assertEquals(ZoomMethod.NONE,ZoomConfiguration.select(false,null,null,false,4f).method)
        assertFalse(ZoomConfiguration.select(true,1f,1f,true,1f).range.available)
    }
    @Test fun invalidLimitsAndGestureFactorsDoNotProduceInvalidRequests(){
        assertEquals(ZoomMethod.NONE,ZoomConfiguration.select(true,Float.NaN,10f,false,null).method)
        assertEquals(ZoomMethod.NONE,ZoomConfiguration.select(false,null,null,true,Float.POSITIVE_INFINITY).method)
        val range=ZoomRange(.5f,8f)
        assertEquals(2f,range.scale(2f,Float.NaN),0f)
        assertEquals(2f,range.scale(2f,0f),0f)
        assertEquals(8f,range.scale(8f,Float.MAX_VALUE),0f)
    }
    @Test fun digitalZoomCropRetainsSensorCenterAndOffset(){
        assertEquals(ZoomCrop(1010,770,3010,2270),ZoomMath.centerCrop(10,20,4000,3000,2f))
        assertEquals(ZoomCrop(10,20,4010,3020),ZoomMath.centerCrop(10,20,4000,3000,1f))
        val crop=ZoomMath.centerCrop(10,20,4000,3000,3f)
        assertTrue(crop.right-crop.left>=4000/3.0)
        assertTrue(crop.bottom-crop.top>=3000/3.0)
    }
    @Test fun legacyCropFocusMappingUsesZoomedFrame(){
        val crop=ZoomMath.centerCrop(0,0,4000,3000,2f)
        val point=FocusMath.sensorPoint(0f,0f,crop.left,crop.top,crop.right-crop.left,crop.bottom-crop.top,1440,1080)
        assertEquals(1000 to 750,point)
    }
    @Test fun usbZoomUsesHardwareLimitsAndRoundsToSupportedUnits(){
        val limits=requireNotNull(UsbZoomLimits.from(100,400))
        assertEquals(4f,limits.range.maximum,0f)
        assertEquals(250,limits.raw(2.5f))
        assertEquals(100,limits.raw(.3f))
        assertEquals(400,limits.raw(12f))
        assertEquals(2.5f,limits.ratio(250),0f)
        assertNull(UsbZoomLimits.from(0,400))
        assertNull(UsbZoomLimits.from(100,100))
    }
    @Test fun onlySingleFingerStationaryTouchTriggersFocus(){
        val touch=ViewfinderTouchState(10f)
        touch.down(100f,100f);touch.move(102f,103f)
        assertTrue(touch.up(103f,100f))
        touch.down(100f,100f);touch.multitouch()
        assertFalse(touch.up(100f,100f))
        touch.down(100f,100f);touch.move(140f,100f);touch.move(100f,100f)
        assertFalse(touch.up(100f,100f))
        touch.down(100f,100f);touch.cancel()
        assertFalse(touch.up(100f,100f))
        touch.down(100f,100f)
        assertFalse(touch.up(120f,100f))
    }
}
