package com.lyd.cam

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import java.util.Base64

enum class FileKind { RAW, PHOTO, VIDEO;
    companion object {
        fun of(name: String): FileKind? = when (name.substringAfterLast('.', "").lowercase()) {
            "cr2","cr3","dng","nef","arw","raf","rw2","orf","pef","srw" -> RAW
            "jpg","jpeg","png","heic","heif","webp","tif","tiff" -> PHOTO
            "mp4","mov","m4v","avi","mts","mkv","3gp" -> VIDEO
            else -> null
        }
    }
}
enum class AlbumKind { STANDARD, RAW }
enum class LockKind { NONE, DEVICE, PASSWORD }
data class Album(val id: String, val title: String, val kind: AlbumKind, val directory: String,
                 val lock: LockKind, val secret: String, val minutes: Int)
data class Asset(val id: String, val albumId: String, val name: String, val kind: FileKind,
                 val path: String, val date: Long, val importedAt: Long, val sourceName: String,
                 val editRecipe: String?, val sha256: String? = null)
data class ImportCandidate(val uri: Uri, val name: String, val kind: FileKind, val modified: Long, val bytes: Long)
data class CopiedSource(val uri: Uri, val hash: String, val assetId: String)
enum class DuplicatePolicy { SKIP, OVERWRITE }
enum class ImportDecision { COPY, OVERWRITE, SKIP }
object DuplicateRules {
    fun decision(alreadyCopied:Boolean, hasExisting:Boolean, authorizedMatch:Boolean, policy:DuplicatePolicy):ImportDecision =
        when {
            alreadyCopied -> ImportDecision.SKIP
            !hasExisting -> ImportDecision.COPY
            policy==DuplicatePolicy.OVERWRITE && authorizedMatch -> ImportDecision.OVERWRITE
            else -> ImportDecision.SKIP
        }
}
data class PlannedFile(val source: ImportCandidate, val digest: String, val duplicateIds: List<String>,
                       val repeatedSelection: Boolean, val duplicateAlbumIds: Set<String> = emptySet())
data class ImportPlan(val date: LocalDate, val entries: List<PlannedFile>, val failures: List<String>) {
    val duplicateCount get() = entries.count { it.duplicateIds.isNotEmpty() || it.repeatedSelection }
    val newCount get() = entries.size - duplicateCount
}
data class ImportResult(val albumId: String?, val copied: List<CopiedSource>,
                        val failures: List<String>, val skipped: Int, val overwritten: Int)

object GalleryRules {
    fun safeName(s: String): String = s.replace(Regex("[/\\\\:*?\"<>|\\p{Cntrl}]"), "_").trim().trim('.').take(160).ifBlank { "untitled" }
    fun importPath(importDate: LocalDate, fileDate: LocalDate): String =
        "Import/$importDate/%04d/%02d/%02d".format(java.util.Locale.ROOT, fileDate.year, fileDate.monthValue, fileDate.dayOfMonth)
    fun dateOf(time: Long): LocalDate = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate()
    fun hash(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        while (true) { val n = input.read(buffer); if (n < 0) break; md.update(buffer, 0, n) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
    fun passwordHash(password: String, salt: ByteArray = ByteArray(16).also(SecureRandom()::nextBytes)): String {
        val key = PBEKeySpec(password.toCharArray(), salt, 210_000, 256)
        val hash = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(key).encoded }
        finally { key.clearPassword() }
        return Base64.getEncoder().encodeToString(salt) + ":" + Base64.getEncoder().encodeToString(hash)
    }
    fun matches(password: String, stored: String): Boolean = runCatching {
        val salt = Base64.getDecoder().decode(stored.substringBefore(":"))
        MessageDigest.isEqual(passwordHash(password, salt).toByteArray(), stored.toByteArray())
    }.getOrDefault(false)
}

class GalleryStore(private val context: Context) : SQLiteOpenHelper(context, "gallery.db", null, 3) {
    private val root = File(context.filesDir, "Library").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE albums(id TEXT PRIMARY KEY,title TEXT NOT NULL,kind TEXT NOT NULL,dir TEXT NOT NULL UNIQUE,lockKind TEXT NOT NULL DEFAULT 'NONE',secret TEXT NOT NULL DEFAULT '',minutes INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE assets(id TEXT PRIMARY KEY,albumId TEXT NOT NULL REFERENCES albums(id) ON DELETE CASCADE,name TEXT NOT NULL,kind TEXT NOT NULL,path TEXT NOT NULL UNIQUE,date INTEGER NOT NULL,importedAt INTEGER NOT NULL,sourceName TEXT NOT NULL,editRecipe TEXT,sha256 TEXT)")
        db.execSQL("CREATE INDEX album_dates ON assets(albumId,date DESC)")
        db.execSQL("CREATE INDEX imported_hash ON assets(sha256) WHERE importedAt > 0")
        db.execSQL("INSERT INTO albums(id,title,kind,dir) VALUES('camera','Camera','STANDARD','Camera')")
        createRemoteTables(db)
    }
    private fun createRemoteTables(db:SQLiteDatabase){
        db.execSQL("CREATE TABLE remote_albums(albumId TEXT PRIMARY KEY REFERENCES albums(id) ON DELETE CASCADE,provider TEXT NOT NULL,connectionId TEXT NOT NULL,remoteId TEXT,automatic INTEGER NOT NULL DEFAULT 0,lastSync INTEGER NOT NULL DEFAULT 0,lastError TEXT NOT NULL DEFAULT '')")
        db.execSQL("CREATE TABLE remote_assets(assetId TEXT PRIMARY KEY REFERENCES assets(id) ON DELETE CASCADE,provider TEXT NOT NULL,connectionId TEXT NOT NULL,remoteId TEXT NOT NULL,remoteAlbumId TEXT NOT NULL,sha256 TEXT NOT NULL,sha1 TEXT NOT NULL,bytes INTEGER NOT NULL,backedAt INTEGER NOT NULL,verifiedAt INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX remote_asset_connection ON remote_assets(connectionId)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if(oldVersion < 2) {
            db.execSQL("ALTER TABLE assets ADD COLUMN sha256 TEXT")
            db.execSQL("CREATE INDEX imported_hash ON assets(sha256) WHERE importedAt > 0")
        }
        if(oldVersion<3)createRemoteTables(db)
    }
    fun albums(): List<Album> = readableDatabase.rawQuery("SELECT id,title,kind,dir,lockKind,secret,minutes FROM albums ORDER BY rowid DESC", null).use { c ->
        buildList { while(c.moveToNext()) add(Album(c.getString(0),c.getString(1),AlbumKind.valueOf(c.getString(2)),c.getString(3),LockKind.valueOf(c.getString(4)),c.getString(5),c.getInt(6))) }
    }
    fun album(id: String) = albums().firstOrNull { it.id == id }
    private val assetColumns = "id,albumId,name,kind,path,date,importedAt,sourceName,editRecipe,sha256"
    private fun readAssets(where: String, args: Array<String>? = null): List<Asset> =
        readableDatabase.rawQuery("SELECT $assetColumns FROM assets WHERE $where ORDER BY date DESC",args).use { c ->
            buildList { while(c.moveToNext()) add(Asset(c.getString(0),c.getString(1),c.getString(2),
                FileKind.valueOf(c.getString(3)),c.getString(4),c.getLong(5),c.getLong(6),c.getString(7),
                if(c.isNull(8)) null else c.getString(8),if(c.isNull(9)) null else c.getString(9))) }
        }
    fun assets(album: String): List<Asset> = readAssets("albumId=?", arrayOf(album))
    fun asset(id: String): Asset? = readAssets("id=?",arrayOf(id)).firstOrNull()
    private fun importedAssets(): List<Asset> = readAssets("importedAt > 0")
    fun file(asset: Asset) = File(root, asset.path)
    fun create(title: String, kind: AlbumKind, importDate: LocalDate? = null): Album {
        require(title.isNotBlank())
        val dir = importDate?.let { "Import/$it" } ?: "Albums/" + UUID.randomUUID()
        if (importDate != null) albums().firstOrNull { it.directory == dir }?.let { return it }
        val id = UUID.randomUUID().toString()
        File(root, dir).mkdirs()
        writableDatabase.insertOrThrow("albums",null,ContentValues().apply {
            put("id",id); put("title",title.trim()); put("kind",kind.name); put("dir",dir)
        })
        return requireNotNull(album(id))
    }
    fun rename(id: String, title: String) {
        require(title.isNotBlank())
        writableDatabase.update("albums",ContentValues().apply { put("title",title.trim()) },"id=?",arrayOf(id))
    }
    fun setLock(id: String, lock: LockKind, password: String, minutes: Int) {
        require(minutes in 0..1440)
        require(lock != LockKind.PASSWORD || password.length >= 6)
        writableDatabase.update("albums",ContentValues().apply {
            put("lockKind",lock.name); put("minutes",minutes)
            put("secret",if(lock == LockKind.PASSWORD) GalleryRules.passwordHash(password) else "")
        },"id=?",arrayOf(id))
        if(lock!=LockKind.NONE)writableDatabase.update("remote_albums",ContentValues().apply{put("automatic",0)},"albumId=?",arrayOf(id))
    }
    fun deleteAlbum(id: String) {
        val album = requireNotNull(album(id))
        val files = assets(id)
        files.forEach { deleteAsset(it) }
        writableDatabase.delete("albums","id=?",arrayOf(id))
        File(root,album.directory).deleteRecursively()
    }
    fun deleteAsset(asset: Asset) {
        val f = file(asset)
        check(!f.exists() || f.delete()) { "Could not delete ${asset.name}" }
        writableDatabase.delete("assets","id=?",arrayOf(asset.id))
    }
    private fun destination(directory: File, name: String): File {
        check(directory.exists() || directory.mkdirs()) { "Couldn't create destination folder" }
        val safe = GalleryRules.safeName(name)
        val base = safe.substringBeforeLast('.',safe); val ext = safe.substringAfterLast('.', "")
        var result = File(directory,safe); var n = 1
        fun reserved(f:File)=readableDatabase.rawQuery("SELECT 1 FROM assets WHERE path=?",arrayOf(f.relativeTo(root).path)).use{it.moveToFirst()}
        while(result.exists() || reserved(result)) { result = File(directory, "${base}_${n++}" + if(ext.isNotEmpty()) ".$ext" else "") }
        return result
    }
    private fun add(album: Album, f: File, kind: FileKind, date: Long, importedAt: Long, source: String, hash: String? = null): Asset {
        val a = Asset(UUID.randomUUID().toString(),album.id,f.name,kind,f.relativeTo(root).path,date,importedAt,source,null,hash)
        writableDatabase.insertOrThrow("assets",null,ContentValues().apply {
            put("id",a.id);put("albumId",a.albumId);put("name",a.name);put("kind",a.kind.name)
            put("path",a.path);put("date",a.date);put("importedAt",a.importedAt);put("sourceName",a.sourceName);put("sha256",a.sha256)
        })
        return a
    }
    fun temp(ext: String): File = File.createTempFile("capture-", ".$ext", context.cacheDir)
    /** Preserve the authoritative original. A chosen external folder receives an optional copy. */
    @Synchronized fun saveCapture(temp: File, raw: Boolean = false): String {
        val album = album("camera") ?: run {
            writableDatabase.execSQL("INSERT INTO albums(id,title,kind,dir) VALUES('camera','Camera','STANDARD','Camera')")
            requireNotNull(album("camera"))
        }
        val time = System.currentTimeMillis()
        val name = (if(temp.extension == "mp4") "VID_" else "IMG_")+
            LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")) + "." + temp.extension
        val f = destination(File(root,album.directory),name)
        try {
            check(temp.length() > 0) { "Empty capture" }
            temp.copyTo(f)
            add(album,f,if(raw) FileKind.RAW else FileKind.of(f.name)!!,time,0,name)
        } catch(t: Throwable) { f.delete(); throw t }
        finally { temp.delete() }
        runCatching{BackupScheduler.kickIfNeeded(context,this,album.id)}
        val external = prefs.getString("captureFolder",null)
        if (external != null) {
            var document: DocumentFile? = null
            try {
                val folder = requireNotNull(DocumentFile.fromTreeUri(context, Uri.parse(external)))
                document = requireNotNull(folder.createFile(if(f.extension == "mp4") "video/mp4" else "image/jpeg", f.name))
                requireNotNull(context.contentResolver.openOutputStream(document.uri)).use { out -> f.inputStream().use { it.copyTo(out) } }
            } catch(e: Exception) { document?.delete(); return "Saved in Camera; external copy failed: ${e.message}" }
        }
        return "Saved to Camera"
    }
    @Synchronized fun move(asset: Asset, target: Album) {
        if(asset.albumId == target.id) return
        val source = file(asset)
        val subdir = if(target.directory.startsWith("Import/")) {
            val d = GalleryRules.dateOf(asset.date)
            File(root,target.directory + "/%04d/%02d/%02d".format(java.util.Locale.ROOT,d.year,d.monthValue,d.dayOfMonth))
        } else File(root,target.directory)
        val f = destination(subdir,asset.name)
        if(!source.isFile) {
            check(remoteAsset(asset.id)?.verifiedAt?.let{it>0}==true){"Original is missing"}
            check(writableDatabase.update("assets",ContentValues().apply{
                put("albumId",target.id);put("path",f.relativeTo(root).path);put("name",f.name)
            },"id=?",arrayOf(asset.id))==1)
            runCatching{BackupScheduler.kickIfNeeded(context,this,target.id)}
            return
        }
        // Copy, verify and index before deleting the previous physical original.
        try {
            source.copyTo(f)
            check(source.inputStream().use(GalleryRules::hash) == f.inputStream().use(GalleryRules::hash))
            check(writableDatabase.update("assets",ContentValues().apply {
                put("albumId",target.id);put("path",f.relativeTo(root).path);put("name",f.name)
            },"id=?",arrayOf(asset.id)) == 1)
        } catch(t: Throwable) { f.delete(); throw t }
        source.delete()
        runCatching{BackupScheduler.kickIfNeeded(context,this,target.id)}
    }
    fun scan(tree: Uri): List<ImportCandidate> {
        val rootDoc = requireNotNull(DocumentFile.fromTreeUri(context,tree))
        val todo = ArrayDeque<DocumentFile>(); todo.add(rootDoc)
        val seen = mutableSetOf<Uri>(); val result = mutableListOf<ImportCandidate>()
        while(todo.isNotEmpty()) {
            val d = todo.removeFirst(); if(!seen.add(d.uri)) continue
            if(d.isDirectory) d.listFiles().forEach(todo::addLast)
            else if(d.isFile) {
                val name = d.name ?: continue; val kind = FileKind.of(name) ?: continue
                result.add(ImportCandidate(d.uri,name,kind,d.lastModified(),d.length()))
            }
        }
        return result.sortedByDescending { it.modified }
    }
    private fun captureDate(f: File, fallback: Long): Long {
        if(FileKind.of(f.name) == FileKind.VIDEO) return runCatching {
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setDataSource(f.absolutePath)
                val date = requireNotNull(r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE))
                java.text.SimpleDateFormat("yyyyMMdd'T'HHmmss.SSS'Z'",java.util.Locale.ROOT).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }.parse(date)?.time ?: fallback
            } finally { r.release() }
        }.getOrDefault(fallback)
        return runCatching {
            val exif = ExifInterface(f)
            val date = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
            if(date == null) fallback else LocalDateTime.parse(date,DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss"))
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrDefault(fallback)
    }
    /** Compare source contents, not interchangeable DSLR filenames or timestamps. Lazy migration
     * indexes old imports without converting their bytes. Matching stored files are reverified. */
    @Synchronized fun planImport(selected: List<ImportCandidate>, progress: (Int,Int)->Unit): ImportPlan {
        require(selected.isNotEmpty())
        val byHash = mutableMapOf<String,MutableList<Asset>>()
        for(a in importedAssets()) {
            val f=file(a)
            val remote=remoteAsset(a.id)
            if(!f.isFile && (remote==null || remote.verifiedAt<=0))continue
            val hash=a.sha256 ?: remote?.sha256 ?: runCatching {
                f.inputStream().use(GalleryRules::hash).also { value ->
                    writableDatabase.update("assets",ContentValues().apply{put("sha256",value)},"id=?",arrayOf(a.id))
                }
            }.getOrNull() ?: continue
            byHash.getOrPut(hash){mutableListOf()}.add(a)
        }
        val seen = mutableSetOf<String>()
        val entries = mutableListOf<PlannedFile>(); val failures = mutableListOf<String>()
        // Cache disk verification for repeated selections of the same file content.
        val verified = mutableMapOf<String,List<String>>()
        selected.forEachIndexed { index,item ->
            try {
                val hash = requireNotNull(context.contentResolver.openInputStream(item.uri)).use(GalleryRules::hash)
                val matches=verified.getOrPut(hash) {
                    byHash[hash].orEmpty().filter { a ->
                        if(file(a).isFile)runCatching { file(a).inputStream().use(GalleryRules::hash)==hash }.getOrDefault(false)
                        else remoteAsset(a.id)?.let{it.verifiedAt>0&&it.sha256==hash}==true
                    }.map{it.id}
                }
                entries.add(PlannedFile(item,hash,matches,!seen.add(hash),byHash[hash].orEmpty().filter{it.id in matches}.map{it.albumId}.toSet()))
            } catch(e:Exception) {failures.add("${item.name}: ${e.message}")}
            finally {progress(index+1,selected.size)}
        }
        return ImportPlan(LocalDate.now(),entries,failures)
    }

    /** A duplicate overwrite replaces an existing verified original in place, retaining its asset
     * ID, gallery and edit recipe. The staged replacement is written/verified before atomic rename.
     * Never replace a different file just because it shares a name. */
    private fun replaceOriginal(asset: Asset, staged: File, hash: String) {
        val current=file(asset)
        if(current.isFile)check(current.inputStream().use(GalleryRules::hash)==hash) { "Existing original changed; rescan the card" }
        else check(remoteAsset(asset.id)?.let{it.verifiedAt>0&&it.sha256==hash}==true){"Existing original is missing"}
        check(current.parentFile?.let{it.exists()||it.mkdirs()}==true)
        val pending=File.createTempFile(".reimport-",".pending",requireNotNull(current.parentFile))
        try {
            FileOutputStream(pending).use{out->staged.inputStream().use{it.copyTo(out)};out.fd.sync()}
            check(pending.inputStream().use(GalleryRules::hash)==hash){"Replacement verification failed"}
            Files.move(pending.toPath(),current.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        } finally {pending.delete()}
    }

    @Synchronized fun import(plan: ImportPlan, policy: DuplicatePolicy, permittedAlbum: (Album) -> Boolean, progress: (Int,Int)->Unit): ImportResult {
        var destinationAlbum: Album?=null
        val successes=mutableListOf<CopiedSource>();val failures=plan.failures.toMutableList()
        var skipped=0;var overwritten=0
        val importedThisRun=mutableSetOf<String>()
        plan.entries.forEachIndexed { i,entry ->
            val item=entry.source
            try {
                // Only use live, authorized duplicate destinations; protected gallery files
                // cannot be overwritten without explicit authorization.
                val matches=entry.duplicateIds.mapNotNull(::asset)
                val existing=matches.firstOrNull{a->album(a.albumId)?.let(permittedAlbum)==true}
                val decision=DuplicateRules.decision(entry.digest in importedThisRun,entry.duplicateIds.isNotEmpty(),existing!=null,policy)
                if(decision==ImportDecision.SKIP){skipped++;return@forEachIndexed}
                val staged=temp(item.name.substringAfterLast('.', "bin"))
                try {
                    requireNotNull(context.contentResolver.openInputStream(item.uri)).use { input ->
                        FileOutputStream(staged).use{out->input.copyTo(out);out.fd.sync()}
                    }
                    check(staged.length()>0 && (item.bytes<=0||staged.length()==item.bytes)){"File length changed"}
                    check(staged.inputStream().use(GalleryRules::hash)==entry.digest){"Source changed after duplicate check; rescan the card"}
                    val added=if(decision==ImportDecision.OVERWRITE) {
                        val original=requireNotNull(existing)
                        replaceOriginal(original,staged,entry.digest);overwritten++;original
                    } else {
                        val album=destinationAlbum ?: create(plan.date.toString(),AlbumKind.RAW,plan.date).also{destinationAlbum=it}
                        check(permittedAlbum(album)){"Unlock today's import gallery first"}
                        val date=captureDate(staged,item.modified.takeIf{it>0}?:System.currentTimeMillis())
                        val path=GalleryRules.importPath(plan.date,GalleryRules.dateOf(date))
                        val target=destination(File(root,path),item.name)
                        try {
                            FileOutputStream(target).use{out->staged.inputStream().use{it.copyTo(out)};out.fd.sync()}
                            check(target.inputStream().use(GalleryRules::hash)==entry.digest){"Verification failed"}
                            add(album,target,item.kind,date,System.currentTimeMillis(),item.name,entry.digest)
                        } catch(e:Exception){target.delete();throw e}
                    }
                    successes.add(CopiedSource(item.uri,entry.digest,added.id))
                    importedThisRun.add(entry.digest)
                } finally {staged.delete()}
            } catch(e:Exception){failures.add("${item.name}: ${e.message}")}
            finally {progress(i+1,plan.entries.size)}
        }
        destinationAlbum?.let{ a -> runCatching{BackupScheduler.afterImport(context,this,a.id)} }
        return ImportResult(destinationAlbum?.id,successes,failures,skipped,overwritten)
    }
    fun remoteAlbum(albumId:String):RemoteAlbumLink?=readableDatabase.rawQuery(
        "SELECT albumId,provider,connectionId,remoteId,automatic,lastSync,lastError FROM remote_albums WHERE albumId=?",arrayOf(albumId)).use{c->
        if(!c.moveToFirst())null else RemoteAlbumLink(c.getString(0),c.getString(1),c.getString(2),if(c.isNull(3))null else c.getString(3),c.getInt(4)!=0,c.getLong(5),c.getString(6))
    }
    fun remoteAsset(assetId:String):RemoteAssetLink?=readableDatabase.rawQuery(
        "SELECT assetId,provider,connectionId,remoteId,remoteAlbumId,sha256,sha1,bytes,backedAt,verifiedAt FROM remote_assets WHERE assetId=?",arrayOf(assetId)).use{c->
        if(!c.moveToFirst())null else RemoteAssetLink(c.getString(0),c.getString(1),c.getString(2),c.getString(3),c.getString(4),c.getString(5),c.getString(6),c.getLong(7),c.getLong(8),c.getLong(9))
    }
    fun autoBackupAlbums(connectionId:String):List<String> =readableDatabase.rawQuery(
        "SELECT r.albumId FROM remote_albums r JOIN albums a ON a.id=r.albumId WHERE r.connectionId=? AND r.automatic=1 AND a.lockKind='NONE'",arrayOf(connectionId)
    ).use{c->buildList{while(c.moveToNext())add(c.getString(0))}}
    @Synchronized fun ensureRemoteAlbum(albumId:String,connection:ProviderConnection,remoteId:String?=null):RemoteAlbumLink {
        val existing=remoteAlbum(albumId)
        if(existing!=null) {
            check(existing.connectionId==connection.id&&existing.provider==connection.provider){"Gallery belongs to another remote account"}
            if(remoteId!=null)writableDatabase.update("remote_albums",ContentValues().apply{put("remoteId",remoteId)},"albumId=?",arrayOf(albumId))
        } else writableDatabase.insertOrThrow("remote_albums",null,ContentValues().apply{
            put("albumId",albumId);put("provider",connection.provider);put("connectionId",connection.id);put("remoteId",remoteId)
        })
        return requireNotNull(remoteAlbum(albumId))
    }
    @Synchronized fun automaticBackup(albumId:String,connection:ProviderConnection,enabled:Boolean){
        if(enabled)check(album(albumId)?.lock==LockKind.NONE){"Locked galleries cannot upload automatically"}
        ensureRemoteAlbum(albumId,connection)
        writableDatabase.update("remote_albums",ContentValues().apply{put("automatic",if(enabled)1 else 0)},"albumId=?",arrayOf(albumId))
    }
    fun recordSync(albumId:String,error:String){
        writableDatabase.update("remote_albums",ContentValues().apply{put("lastSync",System.currentTimeMillis());put("lastError",error.take(500))},"albumId=?",arrayOf(albumId))
    }
    @Synchronized fun recordRemoteAsset(link:RemoteAssetLink,expectedPath:String){
        val a=requireNotNull(asset(link.assetId)){"Asset removed while backing up"}
        check(a.path==expectedPath){"Asset moved; retry backup"}
        writableDatabase.insertWithOnConflict("remote_assets",null,ContentValues().apply{
            put("assetId",link.assetId);put("provider",link.provider);put("connectionId",link.connectionId)
            put("remoteId",link.remoteId);put("remoteAlbumId",link.remoteAlbumId);put("sha256",link.sha256);put("sha1",link.sha1);put("bytes",link.bytes)
            put("backedAt",link.backedAt);put("verifiedAt",link.verifiedAt)
        },SQLiteDatabase.CONFLICT_REPLACE).also{check(it!=-1L){"Could not record remote original"}}
    }
    fun storageToken():String=readableDatabase.rawQuery(
        "SELECT (SELECT COUNT(*) FROM remote_assets), (SELECT COALESCE(MAX(backedAt),0) FROM remote_assets), (SELECT COALESCE(MAX(verifiedAt),0) FROM remote_assets), (SELECT COALESCE(MAX(lastSync),0) FROM remote_albums)",null
    ).use{c->c.moveToFirst();(0..3).joinToString(":"){c.getLong(it).toString()}}
    fun storageSummary(albumId:String):StorageSummary {
        var local=0;var remote=0;var offloaded=0;var missing=0;var localBytes=0L;var backedBytes=0L
        for(a in assets(albumId)){
            val f=file(a);val link=remoteAsset(a.id)
            if(f.isFile){local++;localBytes+=f.length()}
            if(link!=null){remote++;backedBytes+=link.bytes}
            if(!f.isFile){if(link!=null&&link.verifiedAt>0)offloaded++ else missing++}
        }
        return StorageSummary(local,remote,offloaded,missing,localBytes,backedBytes)
    }
    fun anyRemoteOnly():Boolean=albums().any{a->assets(a.id).any{!file(it).isFile && remoteAsset(it.id)!=null}}
    fun hasRemoteLinks():Boolean=readableDatabase.rawQuery("SELECT 1 FROM remote_assets LIMIT 1",null).use{it.moveToFirst()}
    @Synchronized fun forgetRemoteLinks(){
        check(!anyRemoteOnly()){"Restore all remote-only originals before disconnecting or changing account"}
        val db=writableDatabase;db.beginTransaction()
        try{db.delete("remote_assets",null,null);db.delete("remote_albums",null,null);db.setTransactionSuccessful()}finally{db.endTransaction()}
    }
    /** The server original must have been downloaded and byte-verified first. Persist proof
     * before removing the local copy so a crash never leaves an untracked remote original. */
    @Synchronized fun offloadVerified(assetId:String,expected:RemoteAssetLink,proof:ContentDigest):Long{
        val a=requireNotNull(asset(assetId));val link=requireNotNull(remoteAsset(assetId))
        check(link.remoteId==expected.remoteId&&link.connectionId==expected.connectionId&&link.sha256==expected.sha256)
        check(StorageRules.verified(link.sha256,link.bytes,proof)){"Remote bytes failed verification"}
        val f=file(a)
        if(!f.isFile)return 0
        val local=f.inputStream().use(StorageRules::digest)
        check(StorageRules.verified(link.sha256,link.bytes,local)){"Local original changed"}
        check(writableDatabase.update("remote_assets",ContentValues().apply{put("verifiedAt",System.currentTimeMillis())},"assetId=?",arrayOf(assetId))==1)
        check(f.delete()){"Could not remove local original"}
        return local.bytes
    }
    @Synchronized fun restoreVerified(assetId:String,expected:RemoteAssetLink,staged:File){
        val a=requireNotNull(asset(assetId));val link=requireNotNull(remoteAsset(assetId))
        check(link.remoteId==expected.remoteId&&link.connectionId==expected.connectionId&&link.sha256==expected.sha256)
        check(StorageRules.verified(link.sha256,link.bytes,staged.inputStream().use(StorageRules::digest))){"Downloaded original failed verification"}
        val f=file(a)
        if(f.isFile){check(StorageRules.verified(link.sha256,link.bytes,f.inputStream().use(StorageRules::digest))){"Local original already exists with different content"};return}
        val dir=requireNotNull(f.parentFile);check(dir.exists()||dir.mkdirs())
        val pending=File.createTempFile(".restore-",".pending",dir)
        try{
            FileOutputStream(pending).use{out->staged.inputStream().use{it.copyTo(out)};out.fd.sync()}
            check(StorageRules.verified(link.sha256,link.bytes,pending.inputStream().use(StorageRules::digest)))
            Files.move(pending.toPath(),f.toPath(),StandardCopyOption.ATOMIC_MOVE)
        }finally{pending.delete()}
    }
    /** Revalidate both source and stored original immediately before deleting any SD file. */
    @Synchronized fun deleteImportedSources(result: ImportResult): Pair<Int,List<String>> {
        var count = 0; val errors = mutableListOf<String>()
        for(source in result.copied) {
            try {
                val a = requireNotNull(asset(source.assetId)) { "Original no longer in library" }
                check(file(a).inputStream().use(GalleryRules::hash) == source.hash) { "Copied original changed" }
                check(requireNotNull(context.contentResolver.openInputStream(source.uri)).use(GalleryRules::hash) == source.hash) { "SD source changed" }
                check(android.provider.DocumentsContract.deleteDocument(context.contentResolver,source.uri)) { "SD card refused deletion" }
                count++
            } catch(e: Exception) { errors.add(e.message ?: "Unable to delete file") }
        }
        return count to errors
    }
}
