package com.lyd.cam

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class ProviderAccount(val id:String,val display:String,val majorVersion:Int)
data class ProviderConnection(val id:String,val provider:String,val endpoint:String,val accountId:String,val accountName:String,
                              val majorVersion:Int,val enabled:Boolean,val wifiOnly:Boolean,val chargingOnly:Boolean,
                              val autoImports:Boolean,val cacheMiB:Int,val allowHttp:Boolean)
data class RemoteInfo(val id:String,val ownerId:String,val checksum:String,val available:Boolean)
data class ContentDigest(val sha256:String,val sha1:String,val bytes:Long)

object StorageRules {
    /** Canonical API root. No password, token, query or fragment may be embedded in the URL. */
    fun endpoint(input:String,allowHttp:Boolean):String {
        val uri=URI(input.trim().trimEnd('/'))
        val scheme=uri.scheme?.lowercase()
        require(scheme=="https" || (scheme=="http"&&allowHttp)){"Use HTTPS or explicitly allow unencrypted HTTP"}
        require(!uri.host.isNullOrBlank() && uri.rawUserInfo==null && uri.rawQuery==null && uri.rawFragment==null){"Enter only the Immich server address"}
        require(uri.port==-1 || uri.port in 1..65535){"Invalid server port"}
        val path=uri.path.orEmpty().trimEnd('/')
        require(!path.split('/').any{it==".."||it=="."}){"Invalid server path"}
        val base=URI(scheme,null,uri.host,uri.port,path,null,null).toASCIIString().trimEnd('/')
        return if(path.endsWith("/api"))base else "$base/api"
    }
    fun id(raw:String):String {
        val id=UUID.fromString(raw).toString()
        require(id.equals(raw,true)){"Invalid server identifier"}
        return id
    }
    fun digest(input:InputStream):ContentDigest{
        val sha256=MessageDigest.getInstance("SHA-256");val sha1=MessageDigest.getInstance("SHA-1")
        val buffer=ByteArray(128*1024);var count=0L
        while(true){val n=input.read(buffer);if(n<0)break;sha256.update(buffer,0,n);sha1.update(buffer,0,n);count+=n}
        fun hex(value:ByteArray)=value.joinToString(""){"%02x".format(it)}
        return ContentDigest(hex(sha256.digest()),hex(sha1.digest()),count)
    }
    fun checksumMatches(server:String,localSha1:String):Boolean {
        val hex=if(server.length==40&&server.matches(Regex("[a-fA-F0-9]+"))) server.lowercase()
            else runCatching{Base64.getDecoder().decode(server).joinToString(""){"%02x".format(it)}}.getOrDefault("")
        return hex.equals(localSha1,true)
    }
    fun verified(expected:String,expectedBytes:Long,actual:ContentDigest)=
        expectedBytes>0&&expectedBytes==actual.bytes&&expected.equals(actual.sha256,true)
    fun sameOrigin(first:URI,second:URI):Boolean{
        fun port(uri:URI)=if(uri.port!=-1)uri.port else if(uri.scheme=="https")443 else 80
        return first.scheme.equals(second.scheme,true)&&first.host.equals(second.host,true)&&port(first)==port(second)&&second.rawUserInfo==null
    }
}

/** Stable, built-in adapter interface. Add future providers by implementing this contract,
 * not by executing untrusted dynamically downloaded code. */
interface RemoteStorageProvider {
    val id:String
    fun account():ProviderAccount
    fun album(localId:String,title:String,existingId:String?):String
    fun upload(asset:Asset,file:File,digest:ContentDigest,installationId:String):String
    fun info(remoteId:String):RemoteInfo
    fun addToAlbum(albumId:String,assetId:String)
    fun original(remoteId:String):InputStream
    fun preview(remoteId:String,large:Boolean):InputStream
}
interface StorageProviderPlugin {
    val id:String
    val label:String
    fun open(connection:ProviderConnection,secret:String):RemoteStorageProvider
}
object StorageProviders {
    val plugins:List<StorageProviderPlugin> = listOf(ImmichPlugin)
    fun open(connection:ProviderConnection,secret:String):RemoteStorageProvider =
        requireNotNull(plugins.firstOrNull{it.id==connection.provider}){"Storage provider unavailable"}.open(connection,secret)
}

class RemoteConnectionStore(private val context:Context) {
    private val prefs=context.getSharedPreferences("storage_provider",Context.MODE_PRIVATE)
    private val alias="lyd_cam_remote_key_v1"
    private fun secretKey():SecretKey{
        val ks=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
        (ks.getKey(alias,null) as? SecretKey)?.let{return it}
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply{
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        }.generateKey()
    }
    private fun encrypt(value:String):String {
        val c=Cipher.getInstance("AES/GCM/NoPadding").apply{init(Cipher.ENCRYPT_MODE,secretKey())}
        return Base64.getEncoder().encodeToString(c.iv)+":"+Base64.getEncoder().encodeToString(c.doFinal(value.toByteArray(Charsets.UTF_8)))
    }
    fun secret():String {
        val encoded=requireNotNull(prefs.getString("secret",null)){"Connect Immich first"}
        val parts=encoded.split(':',limit=2)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply{
            init(Cipher.DECRYPT_MODE,secretKey(),GCMParameterSpec(128,Base64.getDecoder().decode(parts[0])))
        }
        return cipher.doFinal(Base64.getDecoder().decode(parts[1])).toString(Charsets.UTF_8)
    }
    fun connection():ProviderConnection? {
        val cid=prefs.getString("id",null)?:return null
        return ProviderConnection(cid,prefs.getString("provider","immich")!!,prefs.getString("endpoint","")!!,
            prefs.getString("account","")!!,prefs.getString("name","")!!,prefs.getInt("major",2),prefs.getBoolean("enabled",true),
            prefs.getBoolean("wifi",true),prefs.getBoolean("charging",false),prefs.getBoolean("imports",false),
            prefs.getInt("cache",128),prefs.getBoolean("http",false))
    }
    fun installationId():String {
        prefs.getString("installation",null)?.let{return it}
        return UUID.randomUUID().toString().also{prefs.edit().putString("installation",it).commit()}
    }
    fun save(c:ProviderConnection,key:String) {
        val encrypted=encrypt(key)
        check(prefs.edit().putString("id",c.id).putString("provider",c.provider).putString("endpoint",c.endpoint)
            .putString("account",c.accountId).putString("name",c.accountName).putInt("major",c.majorVersion)
            .putBoolean("enabled",c.enabled).putBoolean("wifi",c.wifiOnly).putBoolean("charging",c.chargingOnly)
            .putBoolean("imports",c.autoImports).putInt("cache",c.cacheMiB).putBoolean("http",c.allowHttp)
            .putString("secret",encrypted).commit()){"Could not save connection"}
    }
    fun preferences(enabled:Boolean,wifi:Boolean,charging:Boolean,imports:Boolean,cache:Int){
        prefs.edit().putBoolean("enabled",enabled).putBoolean("wifi",wifi).putBoolean("charging",charging)
            .putBoolean("imports",imports).putInt("cache",cache.coerceIn(32,1024)).apply()
    }
    fun clear(){
        val installation=installationId()
        check(prefs.edit().clear().putString("installation",installation).commit()){"Could not clear connection"}
    }
}

class RemoteHttpException(val code:Int,message:String):Exception(message)
object ImmichPlugin:StorageProviderPlugin {
    override val id="immich"
    override val label="Immich"
    override fun open(connection:ProviderConnection,secret:String):RemoteStorageProvider=ImmichProvider(connection,secret)
}

private class ImmichProvider(private val connection:ProviderConnection,private val key:String):RemoteStorageProvider {
    override val id="immich"
    private val root=URI(connection.endpoint)
    init { require(key.isNotBlank()&&!key.contains('\n')&&!key.contains('\r')){"Enter a valid API key"} }
    private fun connect(uri:URI,method:String):HttpURLConnection{
        require(StorageRules.sameOrigin(root,uri)&&uri.rawPath.startsWith(root.rawPath+"/")){"Unsafe redirect refused"}
        return (uri.toURL().openConnection() as HttpURLConnection).apply{
            requestMethod=method;instanceFollowRedirects=false;connectTimeout=15_000;readTimeout=60_000
            setRequestProperty("x-api-key",key);setRequestProperty("Accept","application/json")
            setRequestProperty("User-Agent","LYD Cam / Immich provider")
            useCaches=false
        }
    }
    private fun failure(code:Int):RemoteHttpException=RemoteHttpException(code,when(code){
        401,403->"Immich rejected the API key or its permissions (HTTP $code)"
        404->"Immich resource or API endpoint not found (HTTP 404)"
        413->"Immich or its reverse proxy refused the upload size (HTTP 413)"
        429->"Immich is rate limiting requests (HTTP 429)"
        else->"Immich request failed (HTTP $code)"
    })
    private fun boundedText(input:InputStream):String{
        val out=java.io.ByteArrayOutputStream();val buf=ByteArray(16*1024);var size=0
        input.use{while(true){val n=it.read(buf);if(n<0)break;size+=n;check(size<=16*1024*1024){"Immich response too large"};out.write(buf,0,n)}}
        return out.toString("UTF-8")
    }
    private fun json(method:String,path:String,body:JSONObject?=null):String{
        val c=connect(URI(connection.endpoint+path),method)
        try{
            if(body!=null){
                val data=body.toString().toByteArray(Charsets.UTF_8)
                c.doOutput=true;c.setRequestProperty("Content-Type","application/json")
                c.setFixedLengthStreamingMode(data.size);c.outputStream.use{it.write(data)}
            }
            val code=c.responseCode
            if(code !in 200..299)throw failure(code)
            return boundedText(c.inputStream)
        }finally{c.disconnect()}
    }
    private fun obj(method:String,path:String,body:JSONObject?=null)=JSONObject(json(method,path,body))
    override fun account():ProviderAccount{
        val me=obj("GET","/users/me")
        val version=obj("GET","/server/version").optInt("major",2)
        require(version>=1){"Unrecognized Immich server version"}
        return ProviderAccount(StorageRules.id(me.getString("id")),me.optString("name").ifBlank{me.optString("email","Immich user")},version)
    }
    private fun privateAlbum(album:JSONObject):String{
        check(!album.optBoolean("shared",false)&&!album.optBoolean("hasSharedLink",false)){"Immich album is shared; remove sharing or use a different gallery"}
        val owner=album.optJSONObject("owner")?.optString("id").orEmpty().ifBlank{album.optString("ownerId")}
        check(owner.isBlank()||owner==connection.accountId){"Immich album is not owned by this account"}
        return StorageRules.id(album.getString("id"))
    }
    override fun album(localId:String,title:String,existingId:String?):String{
        if(existingId!=null)try{return privateAlbum(obj("GET","/albums/${StorageRules.id(existingId)}"))}
        catch(e:RemoteHttpException){if(e.code!=404)throw e}
        val marker="LYD Cam gallery: $localId"
        // Use the stable local gallery identifier, not the display name, to avoid accidentally
        // merging into someone else's existing/shared album after a retry.
        val albums=JSONArray(json("GET","/albums"))
        for(i in 0 until albums.length()){
            val a=albums.getJSONObject(i)
            if(a.optString("description")==marker)return privateAlbum(a)
        }
        return privateAlbum(obj("POST","/albums",JSONObject().put("albumName",title).put("description",marker).put("assetIds",JSONArray())))
    }
    override fun info(remoteId:String):RemoteInfo{
        val o=obj("GET","/assets/${StorageRules.id(remoteId)}")
        return RemoteInfo(StorageRules.id(o.getString("id")),o.getString("ownerId"),o.optString("checksum"),
            !o.optBoolean("isTrashed")&&!o.optBoolean("isOffline"))
    }
    override fun upload(asset:Asset,file:File,digest:ContentDigest,installationId:String):String{
        val boundary="lydcam-"+UUID.randomUUID().toString().replace("-","")
        val fields=linkedMapOf("fileCreatedAt" to Instant.ofEpochMilli(asset.date).toString(),
            "fileModifiedAt" to Instant.ofEpochMilli(file.lastModified().takeIf{it>0}?:asset.date).toString(),
            "isFavorite" to "false")
        if(connection.majorVersion<3){fields["deviceAssetId"]=asset.id;fields["deviceId"]=installationId}
        val parts=fields.map{(name,value)->"--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray()}
        val filename=GalleryRules.safeName(asset.sourceName).replace('"','_')
        val mime=when(asset.kind){FileKind.RAW->when(filename.substringAfterLast('.').lowercase()){"cr2"->"image/x-canon-cr2";"cr3"->"image/x-canon-cr3";"dng"->"image/x-adobe-dng";else->"application/octet-stream"}
            FileKind.PHOTO->when(filename.substringAfterLast('.').lowercase()){"png"->"image/png";"jpg","jpeg"->"image/jpeg";else->"application/octet-stream"}
            FileKind.VIDEO->if(filename.endsWith(".mov",true))"video/quicktime" else "video/mp4"}
        val head="--$boundary\r\nContent-Disposition: form-data; name=\"assetData\"; filename=\"$filename\"\r\nContent-Type: $mime\r\n\r\n".toByteArray()
        val tail="\r\n--$boundary--\r\n".toByteArray()
        val c=connect(URI(connection.endpoint+"/assets"),"POST")
        try{
            c.doOutput=true;c.setRequestProperty("Content-Type","multipart/form-data; boundary=$boundary")
            c.setRequestProperty("x-immich-checksum",digest.sha1)
            c.setFixedLengthStreamingMode(parts.sumOf{it.size.toLong()}+head.size+digest.bytes+tail.size)
            c.outputStream.use{out->parts.forEach(out::write);out.write(head);file.inputStream().use{it.copyTo(out,128*1024)};out.write(tail)}
            val code=c.responseCode;if(code !in 200..299)throw failure(code)
            val result=JSONObject(boundedText(c.inputStream))
            check(result.optString("status") in listOf("created","duplicate")){"Immich did not acknowledge the upload"}
            return StorageRules.id(result.getString("id"))
        }finally{c.disconnect()}
    }
    override fun addToAlbum(albumId:String,assetId:String){
        val aid=StorageRules.id(assetId)
        val response=JSONArray(json("PUT","/albums/${StorageRules.id(albumId)}/assets",JSONObject().put("ids",JSONArray().put(aid))))
        check((0 until response.length()).any{
            val r=response.getJSONObject(it);r.optString("id")==aid&&(r.optBoolean("success")||r.optString("error")=="duplicate")
        }){"Immich refused album membership"}
    }
    /** Keep credentials on the configured origin, even if a proxy sends a redirect. */
    private fun stream(path:String):InputStream{
        var uri=URI(connection.endpoint+path)
        repeat(4){
            val c=connect(uri,"GET");c.setRequestProperty("Accept","*/*")
            val code=try{c.responseCode}catch(e:Exception){c.disconnect();throw e}
            if(code in 300..399){
                val location=c.getHeaderField("Location");c.disconnect()
                uri=uri.resolve(requireNotNull(location){"Immich redirect missing location"})
                require(StorageRules.sameOrigin(root,uri)){"Cross-origin Immich redirect refused"}
            }else{
                if(code !in 200..299){c.disconnect();throw failure(code)}
                return object:java.io.FilterInputStream(c.inputStream){override fun close(){try{super.close()}finally{c.disconnect()}}}
            }
        }
        error("Too many Immich redirects")
    }
    override fun original(remoteId:String)=stream("/assets/${StorageRules.id(remoteId)}/original")
    override fun preview(remoteId:String,large:Boolean)=stream("/assets/${StorageRules.id(remoteId)}/thumbnail?size="+if(large)"preview" else "thumbnail")
}
