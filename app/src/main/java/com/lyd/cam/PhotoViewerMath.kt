package com.lyd.cam

import kotlin.math.max
import kotlin.math.min

internal data class PhotoTransform(val scale:Float=1f,val x:Float=0f,val y:Float=0f){
    val zoomed get()=scale>1.001f
}

/** Geometry in viewport pixels. Images are initially centered with ContentScale.Fit. */
internal class PhotoViewport(
    val width:Int,val height:Int,val imageWidth:Int,val imageHeight:Int
){
    init{require(width>0&&height>0&&imageWidth>0&&imageHeight>0)}
    private val fit=min(width.toFloat()/imageWidth,height.toFloat()/imageHeight)
    val fittedWidth=imageWidth*fit
    val fittedHeight=imageHeight*fit

    fun bound(value:PhotoTransform):PhotoTransform{
        val scale=if(value.scale.isFinite())value.scale.coerceIn(1f,8f)else 1f
        if(scale<=1.001f)return PhotoTransform()
        val maxX=max(0f,(fittedWidth*scale-width)/2f)
        val maxY=max(0f,(fittedHeight*scale-height)/2f)
        return PhotoTransform(scale,
            (if(value.x.isFinite())value.x else 0f).coerceIn(-maxX,maxX),
            (if(value.y.isFinite())value.y else 0f).coerceIn(-maxY,maxY))
    }

    /** Keep the image point under the pinch centroid in place as scale changes.
     * The supplied centroid is from the preceding event; pan is its movement. */
    fun gesture(previous:PhotoTransform,factor:Float,centroidX:Float,centroidY:Float,panX:Float,panY:Float):PhotoTransform{
        val old=bound(previous)
        val scale=if(factor.isFinite()&&factor>0f)(old.scale.toDouble()*factor).coerceIn(1.0,8.0).toFloat()else old.scale
        val ratio=scale/old.scale
        val cx=if(centroidX.isFinite())centroidX-width/2f else 0f
        val cy=if(centroidY.isFinite())centroidY-height/2f else 0f
        return bound(PhotoTransform(scale,
            old.x*ratio+cx*(1-ratio)+(if(panX.isFinite())panX else 0f),
            old.y*ratio+cy*(1-ratio)+(if(panY.isFinite())panY else 0f)))
    }
}

/** Once a gesture becomes a pinch or starts on a zoomed photo it stays
 * with that photo until all fingers are lifted, even if zoom returns to fit. */
internal class PhotoGestureOwnership(initiallyZoomed:Boolean){
    var owns=initiallyZoomed
        private set
    fun update(pressed:Int,previouslyPressed:Int):Boolean{
        if(pressed>=2||previouslyPressed>=2)owns=true
        return owns
    }
}

internal object PhotoViewerMath{
    /** Bounded power-of-two decoding: a gallery pager may temporarily hold two
     * adjacent bitmaps, so avoid decoding arbitrarily large originals. */
    fun sampleSize(width:Int,height:Int,maxEdge:Int,maxPixels:Long=12_000_000L):Int{
        require(maxEdge>0&&maxPixels>0)
        if(width<=0||height<=0)return 1
        var sample=1
        while(true){
            val w=(width.toLong()+sample-1)/sample
            val h=(height.toLong()+sample-1)/sample
            if(w<=maxEdge&&h<=maxEdge&&w*h<=maxPixels)return sample
            if(sample>=1 shl 30)return sample
            sample*=2
        }
    }

    /** Preserve the grid's order and file filter, but keep movies in their
     * dedicated player instead of starting video playback while swiping photos. */
    fun photos(assets:List<Asset>,filter:FileKind?):List<Asset> =
        assets.filter{it.kind!=FileKind.VIDEO&&(filter==null||it.kind==filter)}

    fun initialPage(photos:List<Asset>,id:String):Int=photos.indexOfFirst{it.id==id}.coerceAtLeast(0)
}
