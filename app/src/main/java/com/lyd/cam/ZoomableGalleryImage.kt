package com.lyd.cam

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangedIgnoreConsumed
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/**
 * The pager owns single-finger drags at fit scale. Once two fingers appear,
 * or the image is zoomed, this page owns the rest of that gesture instead.
 * A pinch that returns to fit cannot turn into a swipe on the final finger.
 */
@Composable internal fun ZoomableGalleryImage(
    bitmap:Bitmap,description:String,active:Boolean,onPagerLock:(Boolean)->Unit
){
    var viewport by remember{mutableStateOf(IntSize.Zero)}
    var transform by remember(bitmap){mutableStateOf(PhotoTransform())}
    val rendered=remember(bitmap){bitmap.asImageBitmap()}
    val notifyLock by rememberUpdatedState(onPagerLock)
    LaunchedEffect(active,bitmap){
        if(!active)transform=PhotoTransform()
        notifyLock(active&&transform.zoomed)
    }
    DisposableEffect(bitmap){onDispose{notifyLock(false)}}
    Box(Modifier.fillMaxSize().clipToBounds().onSizeChanged{size->
        viewport=size
        if(size.width>0&&size.height>0)
            transform=PhotoViewport(size.width,size.height,bitmap.width,bitmap.height).bound(transform)
    }){
        Box(Modifier.matchParentSize().pointerInput(bitmap,active,viewport){
            if(!active||viewport.width<=0||viewport.height<=0)return@pointerInput
            val geometry=PhotoViewport(viewport.width,viewport.height,bitmap.width,bitmap.height)
            awaitEachGesture{
                awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
                val ownership=PhotoGestureOwnership(transform.zoomed)
                try{
                    do{
                        val event=awaitPointerEvent(PointerEventPass.Initial)
                        if(ownership.update(event.changes.count{it.pressed},event.changes.count{it.previousPressed})){
                            notifyLock(true)
                            val centroid=event.calculateCentroid(useCurrent=false)
                            if(centroid.isSpecified){
                                val pan=event.calculatePan()
                                transform=geometry.gesture(transform,event.calculateZoom(),centroid.x,centroid.y,pan.x,pan.y)
                            }
                            // Initial pass consumes transforms before the horizontal pager
                            // handles scroll deltas in Main. Leave normal swipes alone.
                            event.changes.forEach{if(it.positionChangedIgnoreConsumed())it.consume()}
                        }
                    }while(event.changes.any{it.pressed})
                }finally{notifyLock(active&&transform.zoomed)}
            }
        }){
            Image(rendered,description,Modifier.fillMaxSize().graphicsLayer{
                scaleX=transform.scale;scaleY=transform.scale
                translationX=transform.x;translationY=transform.y
            },contentScale=ContentScale.Fit)
        }
        if(active&&transform.zoomed){
            TextButton(onClick={transform=PhotoTransform();notifyLock(false)},
                modifier=Modifier.align(Alignment.TopEnd).padding(8.dp).background(Color.Black.copy(alpha=.65f),RoundedCornerShape(20.dp))){
                Text("Fit",color=Color.White)
            }
        }
    }
}
