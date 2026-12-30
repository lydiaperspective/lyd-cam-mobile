package com.lyd.cam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

data class RemoteAlbumLink(val albumId:String,val provider:String,val connectionId:String,val remoteId:String?,
                           val automatic:Boolean,val lastSync:Long,val lastError:String)
data class RemoteAssetLink(val assetId:String,val provider:String,val connectionId:String,val remoteId:String,
                           val remoteAlbumId:String,val sha256:String,val sha1:String,val bytes:Long,val backedAt:Long,val verifiedAt:Long)
data class StorageSummary(val local:Int,val backed:Int,val remoteOnly:Int,val missing:Int,val localBytes:Long,val backedBytes:Long){
    val label:String get()=when{
        missing>0->"Missing originals"
        remoteOnly>0 && local==0->"Immich only"
        remoteOnly>0->"Mixed storage"
        backed>0&&backed==local->"Local + Immich"
        backed>0->"Partially backed up"
        else->"Local only"
    }
}
data class SyncReport(val successful:Int,val skipped:Int,val failures:List<String>,val bytes:Long=0L){
    fun message(action:String):String="$action: $successful files, $skipped skipped, ${failures.size} failed."+
        if(bytes>0)" ${formatBytes(bytes)}." else ""
}
fun formatBytes(bytes:Long):String=when{
    bytes>=1024L*1024*1024->"%.2f GiB".format(bytes/(1024.0*1024*1024))
    bytes>=1024L*1024->"%.1f MiB".format(bytes/(1024.0*1024))
    bytes>=1024L->"%.1f KiB".format(bytes/1024.0)
    else->"$bytes B"
}

object RemoteSync {
    // Serialize manual operations, account changes and automatic uploads across store instances.
    private val lock=Any()
    private data class Session(val connection:ProviderConnection,val provider:RemoteStorageProvider,val installation:String)
    fun connect(context:Context,store:GalleryStore,url:String,key:String,allowHttp:Boolean):ProviderConnection=synchronized(lock){
        val settings=RemoteConnectionStore(context)
        val endpoint=StorageRules.endpoint(url,allowHttp)
        val old=settings.connection()
        val candidate=ProviderConnection(UUID.randomUUID().toString(),"immich",endpoint,"","",2,
            old?.enabled?:true,old?.wifiOnly?:true,old?.chargingOnly?:false,old?.autoImports?:false,old?.cacheMiB?:128,allowHttp)
        val account=StorageProviders.open(candidate,key.trim()).account()
        val same=old!=null&&old.endpoint==endpoint&&old.accountId==account.id&&old.provider==candidate.provider
        if(old!=null&&!same)check(!store.anyRemoteOnly()){"Restore all remote-only originals using the current server before changing it"}
        val saved=candidate.copy(id=if(same)old!!.id else candidate.id,accountId=account.id,accountName=account.display,majorVersion=account.majorVersion)
        // A reconnect with the same account keeps stable mappings. A different connection can
        // only be installed once all originals are local, and never deletes anything remotely.
        if(old!=null&&!same)store.forgetRemoteLinks()
        settings.save(saved,key.trim())
        BackupScheduler.configure(context)
        saved
    }
    fun disconnect(context:Context,store:GalleryStore)=synchronized(lock){
        store.forgetRemoteLinks()
        RemoteConnectionStore(context).clear()
        BackupScheduler.configure(context)
    }
    private fun session(context:Context):Session{
        val settings=RemoteConnectionStore(context);val c=requireNotNull(settings.connection()){"Connect Immich in Settings first"}
        val provider=StorageProviders.open(c,settings.secret())
        val account=provider.account()
        check(account.id==c.accountId){"API key belongs to a different Immich account"}
        // Use the installed server's current API version, including after server upgrades.
        return Session(c.copy(majorVersion=account.majorVersion),StorageProviders.open(c.copy(majorVersion=account.majorVersion),settings.secret()),settings.installationId())
    }
    private fun validate(info:RemoteInfo,s:Session){
        check(info.ownerId==s.connection.accountId){"Remote original belongs to a different account"}
        check(info.available){"Remote original is in trash or offline"}
    }
    private fun setupAlbum(store:GalleryStore,album:Album,s:Session):String{
        val mapping=store.ensureRemoteAlbum(album.id,s.connection)
        val remote=s.provider.album(album.id,album.title,mapping.remoteId)
        store.ensureRemoteAlbum(album.id,s.connection,remote)
        return remote
    }
    private fun ensureBacked(store:GalleryStore,a:Asset,s:Session,remoteAlbum:String):RemoteAssetLink{
        val old=store.remoteAsset(a.id)?.takeIf{it.connectionId==s.connection.id&&it.provider==s.connection.provider}
        val f=store.file(a)
        if(!f.isFile){
            val linked=requireNotNull(old){"Local original missing and no remote copy is recorded"}
            check(linked.verifiedAt>0){"Missing local original has no verified remote backup"}
            validate(s.provider.info(linked.remoteId),s)
            s.provider.addToAlbum(remoteAlbum,linked.remoteId)
            val updated=linked.copy(remoteAlbumId=remoteAlbum,backedAt=System.currentTimeMillis())
            store.recordRemoteAsset(updated,a.path)
            return updated
        }
        val digest=f.inputStream().use(StorageRules::digest)
        check(digest.bytes>0){"Empty local original"}
        // The original is immutable in LYD Cam. If the previous mapping was lost server-side,
        // upload the local bytes again; a server-side duplicate returns its existing asset ID.
        var remote=old?.takeIf{it.sha256==digest.sha256&&it.bytes==digest.bytes}?.remoteId
        var info:RemoteInfo?=null
        if(remote!=null)try{info=s.provider.info(remote);validate(info,s)}catch(e:RemoteHttpException){if(e.code==404)remote=null else throw e}
        if(remote==null){remote=s.provider.upload(a,f,digest,s.installation);info=s.provider.info(remote);validate(info,s)}
        val remoteInfo=requireNotNull(info)
        check(remoteInfo.id==remote)
        // Immich exposes a SHA-1 checksum. If absent/unrecognized, prove the original by reading
        // it back. Actual offload always does a second full SHA-256 verification, regardless.
        var verified=old?.takeIf{it.remoteId==remote&&it.sha256==digest.sha256}?.verifiedAt?:0L
        if(!StorageRules.checksumMatches(remoteInfo.checksum,digest.sha1)){
            val proof=s.provider.original(remote).use(StorageRules::digest)
            check(StorageRules.verified(digest.sha256,digest.bytes,proof)){"Remote original checksum does not match"}
            verified=System.currentTimeMillis()
        }
        s.provider.addToAlbum(remoteAlbum,remote)
        val link=RemoteAssetLink(a.id,s.connection.provider,s.connection.id,remote,remoteAlbum,digest.sha256,digest.sha1,digest.bytes,System.currentTimeMillis(),verified)
        store.recordRemoteAsset(link,a.path)
        return link
    }
    fun backup(context:Context,store:GalleryStore,albumId:String,allowLocked:Boolean=false,automatic:Boolean=false,
               limit:Int=Int.MAX_VALUE,stopped:()->Boolean={false},progress:(Int,Int,String)->Unit={_,_,_->}):SyncReport=synchronized(lock){
        val s=session(context)
        val album=requireNotNull(store.album(albumId)){"Gallery no longer exists"}
        check(album.lock==LockKind.NONE||(!automatic&&allowLocked)){"Locked gallery requires explicit authorization"}
        val remoteAlbum=setupAlbum(store,album,s)
        val all=store.assets(album.id)
        val pending=if(automatic)all.filter{a->
            val r=store.remoteAsset(a.id)
            r==null||r.connectionId!=s.connection.id||r.remoteAlbumId!=remoteAlbum||
                (store.file(a).isFile&&store.file(a).length()!=r.bytes)
        }.take(limit)else all
        var done=0;val failures=mutableListOf<String>()
        for((i,a) in pending.withIndex()){
            if(stopped())break
            if(automatic&&(store.album(albumId)?.lock!=LockKind.NONE||store.remoteAlbum(albumId)?.automatic!=true))break
            progress(i,pending.size,a.name)
            try{ensureBacked(store,a,s,remoteAlbum);done++}catch(e:Exception){failures.add("${a.name}: ${e.message?:"Backup failed"}")}
            progress(i+1,pending.size,a.name)
        }
        store.recordSync(albumId,failures.firstOrNull().orEmpty())
        SyncReport(done,all.size-pending.size+(pending.size-done-failures.size),failures)
    }
    /** User-confirmed only; always read the server original back and compare its SHA-256
     * and byte length before permitting the gallery store to remove one local file. */
    fun offload(context:Context,store:GalleryStore,albumId:String,allowLocked:Boolean,
                progress:(Int,Int,String)->Unit):SyncReport=synchronized(lock){
        val s=session(context);val album=requireNotNull(store.album(albumId))
        check(album.lock==LockKind.NONE||allowLocked){"Unlock this gallery first"}
        val remoteAlbum=setupAlbum(store,album,s)
        val all=store.assets(albumId);val local=all.filter{store.file(it).isFile}
        var done=0;var freed=0L;val failures=mutableListOf<String>()
        local.forEachIndexed{i,a->
            progress(i,local.size,"Verifying ${a.name}")
            try{
                val link=ensureBacked(store,a,s,remoteAlbum)
                validate(s.provider.info(link.remoteId),s)
                val proof=s.provider.original(link.remoteId).use(StorageRules::digest)
                check(StorageRules.verified(link.sha256,link.bytes,proof)){"Remote verification failed; local original retained"}
                freed+=store.offloadVerified(a.id,link,proof)
                done++
            }catch(e:Exception){failures.add("${a.name}: ${e.message?:"Offload failed; original retained"}")}
            progress(i+1,local.size,a.name)
        }
        store.recordSync(albumId,failures.firstOrNull().orEmpty())
        SyncReport(done,all.size-local.size,failures,freed)
    }
    fun restore(context:Context,store:GalleryStore,albumId:String,progress:(Int,Int,String)->Unit):SyncReport=synchronized(lock){
        val s=session(context);val all=store.assets(albumId);val missing=all.filter{!store.file(it).isFile}
        var done=0;var bytes=0L;val failures=mutableListOf<String>()
        missing.forEachIndexed{i,a->
            progress(i,missing.size,"Downloading ${a.name}")
            val temp=store.temp(a.name.substringAfterLast('.', "bin"))
            try{
                val link=requireNotNull(store.remoteAsset(a.id)){"No remote original recorded"}
                check(link.connectionId==s.connection.id){"Reconnect the original Immich account"}
                validate(s.provider.info(link.remoteId),s)
                s.provider.original(link.remoteId).use{input->writeLimited(input,temp,link.bytes)}
                store.restoreVerified(a.id,link,temp);done++;bytes+=link.bytes
            }catch(e:Exception){failures.add("${a.name}: ${e.message?:"Restore failed"}")}
            finally{temp.delete();progress(i+1,missing.size,a.name)}
        }
        SyncReport(done,all.size-missing.size,failures,bytes)
    }
    internal fun writeLimited(input:InputStream,file:File,limit:Long){
        FileOutputStream(file).use{out->
            val buffer=ByteArray(128*1024);var total=0L
            while(true){val n=input.read(buffer);if(n<0)break;total+=n;check(total<=limit){"Server sent more data than expected"};out.write(buffer,0,n)}
            out.fd.sync()
        }
    }
}

/** Thumbnails/previews are cached separately from original storage and can be purged safely.
 * A remote-only video's temporary verified original is deleted when its viewer closes. */
object RemoteMediaCache {
    private fun cacheDir(context:Context)=File(context.cacheDir,"immich-previews").apply{mkdirs()}
    fun clear(context:Context){cacheDir(context).deleteRecursively()}
    private fun provider(context:Context,link:RemoteAssetLink):RemoteStorageProvider{
        val settings=RemoteConnectionStore(context)
        val c=requireNotNull(settings.connection()){"Reconnect Immich to view this original"}
        check(c.id==link.connectionId&&c.provider==link.provider){"Reconnect the original Immich server"}
        return StorageProviders.open(c,settings.secret())
    }
    private fun trim(context:Context,keep:File){
        val cap=(RemoteConnectionStore(context).connection()?.cacheMiB?:128)*1024L*1024
        val files=cacheDir(context).listFiles().orEmpty().filter{it.isFile&&!it.name.endsWith(".pending")}.sortedBy{it.lastModified()}
        var size=files.sumOf{it.length()}
        for(f in files)if(f!=keep&&size>cap){val n=f.length();if(f.delete())size-=n}
    }
    fun bitmap(context:Context,link:RemoteAssetLink,large:Boolean):Bitmap?{
        val cache=File(cacheDir(context),"${StorageRules.id(link.connectionId)}-${StorageRules.id(link.remoteId)}-${if(large)"preview" else "thumb"}.jpg")
        if(!cache.isFile){
            val pending=File.createTempFile("thumb-",".pending",cacheDir(context))
            try{
                provider(context,link).preview(link.remoteId,large).use{RemoteSync.writeLimited(it,pending,24L*1024*1024)}
                if(!pending.renameTo(cache)&&!cache.isFile)error("Preview cache failed")
            }finally{pending.delete()}
        }
        cache.setLastModified(System.currentTimeMillis());trim(context,cache)
        val bounds=BitmapFactory.Options().apply{inJustDecodeBounds=true}
        BitmapFactory.decodeFile(cache.path,bounds);var sample=1;val limit=if(large)1800 else 320
        while(maxOf(bounds.outWidth,bounds.outHeight)/sample>limit*2)sample*=2
        return BitmapFactory.decodeFile(cache.path,BitmapFactory.Options().apply{inSampleSize=sample})
    }
    fun video(context:Context,asset:Asset,link:RemoteAssetLink):File{
        val temp=File.createTempFile("remote-video-",".${asset.name.substringAfterLast('.', "mp4")}",context.cacheDir)
        try{
            provider(context,link).original(link.remoteId).use{RemoteSync.writeLimited(it,temp,link.bytes)}
            check(StorageRules.verified(link.sha256,link.bytes,temp.inputStream().use(StorageRules::digest))){"Remote video verification failed"}
            return temp
        }catch(e:Exception){temp.delete();throw e}
    }
}
object BackupScheduler {
    private const val PERIODIC="lyd-cam-provider-periodic"
    private const val IMMEDIATE="lyd-cam-provider-pending"
    private fun constraints(c:ProviderConnection)=Constraints.Builder()
        .setRequiredNetworkType(if(c.wifiOnly)NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresCharging(c.chargingOnly).build()
    fun configure(context:Context){
        val wm=WorkManager.getInstance(context);val c=RemoteConnectionStore(context).connection()
        if(c==null||!c.enabled){wm.cancelUniqueWork(PERIODIC);wm.cancelUniqueWork(IMMEDIATE);return}
        wm.enqueueUniquePeriodicWork(PERIODIC,ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<ProviderBackupWorker>(15,TimeUnit.MINUTES).setConstraints(constraints(c)).build())
        kick(context)
    }
    fun kick(context:Context){
        val c=RemoteConnectionStore(context).connection()?:return
        if(!c.enabled)return
        WorkManager.getInstance(context).enqueueUniqueWork(IMMEDIATE,ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<ProviderBackupWorker>().setConstraints(constraints(c)).build())
    }
    fun kickIfNeeded(context:Context,store:GalleryStore,albumId:String){
        if(store.remoteAlbum(albumId)?.automatic==true&&store.album(albumId)?.lock==LockKind.NONE)kick(context)
    }
    fun afterImport(context:Context,store:GalleryStore,albumId:String){
        val c=RemoteConnectionStore(context).connection()?:return
        if(c.autoImports&&store.album(albumId)?.lock==LockKind.NONE){store.automaticBackup(albumId,c,true);kick(context)}
    }
}
class ProviderBackupWorker(context:Context,parameters:WorkerParameters):Worker(context,parameters){
    override fun doWork():Result{
        val context=applicationContext
        val c=RemoteConnectionStore(context).connection()?:return Result.success()
        if(!c.enabled)return Result.success()
        val deadline=android.os.SystemClock.elapsedRealtime()+7*60_000L
        fun stopped():Boolean{
            if(isStopped||android.os.SystemClock.elapsedRealtime()>deadline)return true
            val current=RemoteConnectionStore(context).connection()?:return true
            if(!current.enabled||current.id!=c.id)return true
            val network=context.getSystemService(ConnectivityManager::class.java)
            val caps=network.getNetworkCapabilities(network.activeNetwork)?:return true
            if(current.wifiOnly&&!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))return true
            if(current.chargingOnly&&!context.getSystemService(BatteryManager::class.java).isCharging)return true
            return false
        }
        val store=GalleryStore(context)
        try{
            val albums=store.autoBackupAlbums(c.id)
            for(album in albums){
                if(stopped())break
                try{
                    RemoteSync.backup(context,store,album,automatic=true,limit=10,stopped=::stopped)
                }catch(e:Exception){store.recordSync(album,e.message?:"Background backup failed")}
            }
            return Result.success()
        }finally{store.close()}
    }
}
