package com.lyd.cam

import org.junit.Assert.*
import org.junit.Test

class ViewfinderGeometryTest {
    private fun assertPoint(expectedX:Float,expectedY:Float,point:Pair<Float,Float>?) {
        assertNotNull(point)
        val p=requireNotNull(point)
        assertEquals(expectedX,p.first,.0001f)
        assertEquals(expectedY,p.second,.0001f)
    }

    @Test fun tallPortraitShowsEntireFourThreeBuffer(){
        val g=ViewfinderGeometry(1080,2424,1920,1440,90,0,false)
        assertEquals(1440f,g.naturalWidth,0f)
        assertEquals(1920f,g.naturalHeight,0f)
        assertEquals(0,g.additionalRotation)
        assertEquals(1080f,g.contentWidth,.001f)
        assertEquals(1440f,g.contentHeight,.001f)
        assertEquals(492f,g.top,.001f)
        assertPoint(0f,1f,g.viewToBuffer(0f,g.top))
        assertPoint(1f,0f,g.viewToBuffer(1080f,g.top+g.contentHeight))
        assertNull(g.viewToBuffer(540f,100f))
        assertNull(g.viewToBuffer(540f,2300f))
    }

    @Test fun fillUsesUniformScaleAndCenterCrop(){
        val g=ViewfinderGeometry(1080,2424,1920,1440,90,0,false,fill=true)
        assertEquals(2424f,g.contentHeight,.001f)
        assertTrue(g.contentWidth>1080f)
        assertTrue(g.left<0)
        assertPoint(.5f,.5f,g.viewToBuffer(540f,1212f))
        val visibleLeft=requireNotNull(g.viewToBuffer(0f,1212f))
        assertTrue(visibleLeft.second<1f)
        assertTrue(visibleLeft.second>.5f)
    }

    @Test fun landscapeOnlyCounterRotatesDisplay(){
        val g=ViewfinderGeometry(1920,1080,1920,1080,90,90,false)
        assertEquals(-90,g.additionalRotation)
        assertEquals(1920f,g.contentWidth,.001f)
        assertEquals(1080f,g.contentHeight,.001f)
        assertPoint(0f,0f,g.viewToBuffer(0f,0f))
        assertPoint(1f,1f,g.viewToBuffer(1920f,1080f))
    }

    @Test fun mirroredFrontPreviewMapsToUnmirroredBuffer(){
        val g=ViewfinderGeometry(1080,1440,1920,1440,270,0,true)
        assertPoint(1f,1f,g.viewToBuffer(0f,0f))
        assertPoint(0f,0f,g.viewToBuffer(1080f,1440f))
        assertPoint(.5f,.5f,g.viewToBuffer(540f,720f))
    }

    @Test fun allQuarterTurnsAndMirrorStatesRoundTrip(){
        for(sensor in listOf(0,90,180,270))for(display in listOf(0,90,180,270))for(mirrored in listOf(false,true)){
            val g=ViewfinderGeometry(1333,977,1920,1080,sensor,display,mirrored)
            for(nx in listOf(.1f,.5f,.9f))for(ny in listOf(.1f,.5f,.9f)){
                val (x,y)=g.bufferToView(nx,ny)
                assertPoint(nx,ny,g.viewToBuffer(x,y))
            }
        }
    }

    @Test fun usbPreservesNativeLandscapeAspectInPortrait(){
        val g=ViewfinderGeometry(1080,2424,1920,1080,0,0,false)
        assertEquals(1080f,g.contentWidth,.001f)
        assertEquals(607.5f,g.contentHeight,.001f)
        assertPoint(.25f,.75f,g.viewToBuffer(g.left+g.contentWidth*.25f,g.top+g.contentHeight*.75f))
    }

    @Test fun captureOrientationIsNotTheViewfinderCorrection(){
        assertEquals(90,ViewfinderOrientation.captureDegrees(90,0,false))
        assertEquals(0,ViewfinderOrientation.captureDegrees(90,90,false))
        assertEquals(0,ViewfinderOrientation.captureDegrees(270,90,true))
        assertEquals(180,ViewfinderOrientation.captureDegrees(90,270,false))
    }
}
