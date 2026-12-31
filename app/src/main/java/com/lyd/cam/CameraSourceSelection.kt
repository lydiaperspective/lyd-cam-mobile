package com.lyd.cam

/** Retain an exact device selection; migrate old camera:parent:physical IDs
 * to the directly exposed parent device when possible. A missing USB device
 * falls back to the first available camera until it is connected again. */
internal fun resolveCameraSourceId(savedId:String?,availableIds:List<String>):String? {
    if(savedId!=null){
        if(savedId in availableIds)return savedId
        if(savedId.startsWith("camera:")){
            availableIds.filter{it.startsWith("camera:")&&savedId.startsWith("$it:")}
                .maxByOrNull{it.length}?.let{return it}
        }
    }
    return availableIds.firstOrNull()
}
