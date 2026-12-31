package com.lyd.cam

import org.junit.Assert.*
import org.junit.Test

class PhotoViewerMathTest{
    @Test fun fitGeometryCentersLandscapeImageInPortrait(){
        val geometry=PhotoViewport(1000,1600,4000,3000)
        assertEquals(1000f,geometry.fittedWidth,.001f)
        assertEquals(750f,geometry.fittedHeight,.001f)
        assertEquals(PhotoTransform(),geometry.bound(PhotoTransform(1f,500f,-500f)))
    }
    @Test fun pinchAnchorsPointUnderCentroid(){
        val geometry=PhotoViewport(1000,1000,1000,1000)
        val first=geometry.gesture(PhotoTransform(),2f,250f,750f,0f,0f)
        assertEquals(PhotoTransform(2f,250f,-250f),first)
        val moved=geometry.gesture(first,1f,250f,750f,30f,-40f)
        assertEquals(PhotoTransform(2f,280f,-290f),moved)
    }
    @Test fun panIsClampedToActualImageNotViewport(){
        val geometry=PhotoViewport(1000,1600,4000,3000)
        val twoX=geometry.bound(PhotoTransform(2f,3000f,-3000f))
        assertEquals(500f,twoX.x,0f)
        assertEquals(0f,twoX.y,0f)
        val threeX=geometry.bound(PhotoTransform(3f,-9999f,9999f))
        assertEquals(-1000f,threeX.x,0f)
        assertEquals(325f,threeX.y,0f)
    }
    @Test fun zoomLimitsAndFitReset(){
        val geo=PhotoViewport(1000,1000,2000,2000)
        val max=geo.gesture(PhotoTransform(),100f,500f,500f,0f,0f)
        assertEquals(8f,max.scale,0f)
        assertEquals(PhotoTransform(),geo.gesture(max,.001f,500f,500f,900f,900f))
        assertEquals(PhotoTransform(),geo.bound(PhotoTransform(Float.NaN,Float.NaN,Float.NaN)))
    }
    @Test fun resizingReboundsExistingZoom(){
        val landscape=PhotoViewport(1600,1000,4000,3000)
        val adjusted=landscape.bound(PhotoTransform(2f,5000f,5000f))
        assertEquals(533.3334f,adjusted.x,.01f)
        assertEquals(500f,adjusted.y,.01f)
    }
    @Test fun pagerKeepsSingleFingerSwipeAndPinchOwnsRemainingFinger(){
        val swipe=PhotoGestureOwnership(false)
        assertFalse(swipe.update(1,1))
        assertFalse(swipe.update(0,1))
        val pinch=PhotoGestureOwnership(false)
        assertFalse(pinch.update(1,1))
        assertTrue(pinch.update(2,1))
        assertTrue(pinch.update(1,2))
        assertTrue(pinch.update(1,1))
        assertTrue(pinch.update(0,1))
        assertTrue(PhotoGestureOwnership(true).update(1,1))
    }
    @Test fun boundedDecodingPreservesNormalPhoneResolution(){
        assertEquals(1,PhotoViewerMath.sampleSize(4000,3000,4096))
        assertEquals(2,PhotoViewerMath.sampleSize(8000,6000,4096))
        assertEquals(4,PhotoViewerMath.sampleSize(12000,9000,4096))
        assertEquals(8,PhotoViewerMath.sampleSize(4000,3000,640))
        assertEquals(1,PhotoViewerMath.sampleSize(-1,-1,4096))
    }
    @Test fun photoSequenceMatchesGridOrderAndFilters(){
        fun asset(id:String,kind:FileKind)=Asset(id,"gallery","$id.jpg",kind,id,0,0,id,null)
        val entries=listOf(asset("a",FileKind.PHOTO),asset("v",FileKind.VIDEO),asset("b",FileKind.RAW),asset("c",FileKind.PHOTO))
        val all=PhotoViewerMath.photos(entries,null)
        assertEquals(listOf("a","b","c"),all.map{it.id})
        assertEquals(1,PhotoViewerMath.initialPage(all,"b"))
        assertEquals(0,PhotoViewerMath.initialPage(all,"missing"))
        assertEquals(listOf("a","c"),PhotoViewerMath.photos(entries,FileKind.PHOTO).map{it.id})
        assertEquals(listOf("b"),PhotoViewerMath.photos(entries,FileKind.RAW).map{it.id})
        assertTrue(PhotoViewerMath.photos(entries,FileKind.VIDEO).isEmpty())
    }
}
