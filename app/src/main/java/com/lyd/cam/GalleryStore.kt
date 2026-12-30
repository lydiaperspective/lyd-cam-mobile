package com.lyd.cam

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileInputStream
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
                 val editRecipe: String?)
data class ImportCandidate(val uri: Uri, val name: String, val kind: FileKind, val modified: Long, val bytes: Long)
data class CopiedSource(val uri: Uri, val hash: String, val assetId: String)
data class ImportResult(val albumId: String, val copied: List<CopiedSource>, val failures: List<String>)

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

class GalleryStore(private val context: Context) : SQLiteOpenHelper(context, "gallery.db", null, 1) {
    private val root = File(context.filesDir, "Library").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE albums(id TEXT PRIMARY KEY,title TEXT NOT NULL,kind TEXT NOT NULL,dir TEXT NOT NULL UNIQUE,lockKind TEXT NOT NULL DEFAULT 'NONE',secret TEXT NOT NULL DEFAULT '',minutes INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE assets(id TEXT PRIMARY KEY,albumId TEXT NOT NULL REFERENCES albums(id) ON DELETE CASCADE,name TEXT NOT NULL,kind TEXT NOT NULL,path TEXT NOT NULL UNIQUE,date INTEGER NOT NULL,importedAt INTEGER NOT NULL,sourceName TEXT NOT NULL,editRecipe TEXT)")
        db.execSQL("CREATE INDEX album_dates ON assets(albumId,date DESC)")
        db.execSQL("INSERT INTO albums(id,title,kind,dir) VALUES('camera','Camera','STANDARD','Camera')")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    fun albums(): List<Album> = readableDatabase.rawQuery("SELECT id,title,kind,dir,lockKind,secret,minutes FROM albums ORDER BY rowid DESC", null).use { c ->
        buildList { while(c.moveToNext()) add(Album(c.getString(0),c.getString(1),AlbumKind.valueOf(c.getString(2)),c.getString(3),LockKind.valueOf(c.getString(4)),c.getString(5),c.getInt(6))) }
    }
    fun album(id: String) = albums().firstOrNull { it.id == id }
    fun assets(album: String): List<Asset> = readableDatabase.rawQuery("SELECT id,albumId,name,kind,path,date,importedAt,sourceName,editRecipe FROM assets WHERE albumId=? ORDER BY date DESC", arrayOf(album)).use { c ->
        buildList { while(c.moveToNext()) add(Asset(c.getString(0),c.getString(1),c.getString(2),FileKind.valueOf(c.getString(3)),c.getString(4),c.getLong(5),c.getLong(6),c.getString(7),if(c.isNull(8)) null else c.getString(8))) }
    }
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
        while(result.exists()) { result = File(directory, "${base}_${n++}" + if(ext.isNotEmpty()) ".$ext" else "") }
        return result
    }
    private fun add(album: Album, f: File, kind: FileKind, date: Long, importedAt: Long, source: String): Asset {
        val a = Asset(UUID.randomUUID().toString(),album.id,f.name,kind,f.relativeTo(root).path,date,importedAt,source,null)
        writableDatabase.insertOrThrow("assets",null,ContentValues().apply {
            put("id",a.id);put("albumId",a.albumId);put("name",a.name);put("kind",a.kind.name)
            put("path",a.path);put("date",a.date);put("importedAt",a.importedAt);put("sourceName",a.sourceName)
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
        // Copy, verify and index before deleting the previous physical original.
        try {
            source.copyTo(f)
            check(source.inputStream().use(GalleryRules::hash) == f.inputStream().use(GalleryRules::hash))
            check(writableDatabase.update("assets",ContentValues().apply {
                put("albumId",target.id);put("path",f.relativeTo(root).path);put("name",f.name)
            },"id=?",arrayOf(asset.id)) == 1)
        } catch(t: Throwable) { f.delete(); throw t }
        source.delete()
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
    @Synchronized fun import(selected: List<ImportCandidate>, permittedAlbum: (Album) -> Boolean, progress: (Int,Int)->Unit): ImportResult {
        require(selected.isNotEmpty())
        val today = LocalDate.now()
        val album = create(today.toString(),AlbumKind.RAW,today)
        check(permittedAlbum(album)) { "Unlock today's import gallery first" }
        val successes = mutableListOf<CopiedSource>(); val failures = mutableListOf<String>()
        selected.forEachIndexed { i, item ->
            var result: File? = null
            val staged = temp(item.name.substringAfterLast('.', "bin"))
            try {
                val hash = requireNotNull(context.contentResolver.openInputStream(item.uri)).use { inStream ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    staged.outputStream().use { out ->
                        val buffer = ByteArray(128*1024)
                        while(true) { val n = inStream.read(buffer); if(n < 0) break; digest.update(buffer,0,n);out.write(buffer,0,n) }
                    }
                    digest.digest().joinToString("") { "%02x".format(it) }
                }
                check(staged.length() > 0 && (item.bytes <= 0 || staged.length() == item.bytes)) { "File length changed" }
                val date = captureDate(staged,item.modified.takeIf { it > 0 } ?: System.currentTimeMillis())
                val path = GalleryRules.importPath(today,GalleryRules.dateOf(date))
                val target = destination(File(root,path),item.name)
                result = target
                staged.copyTo(target)
                check(target.inputStream().use(GalleryRules::hash) == hash) { "Verification failed" }
                val added = add(album,target,item.kind,date,System.currentTimeMillis(),item.name)
                successes.add(CopiedSource(item.uri,hash,added.id))
            } catch(e: Exception) { result?.delete(); failures.add("${item.name}: ${e.message}") }
            finally { staged.delete(); progress(i+1,selected.size) }
        }
        return ImportResult(album.id,successes,failures)
    }
    /** Revalidate both source and stored original immediately before deleting any SD file. */
    @Synchronized fun deleteImportedSources(result: ImportResult): Pair<Int,List<String>> {
        var count = 0; val errors = mutableListOf<String>()
        val assets = assets(result.albumId).associateBy { it.id }
        for(source in result.copied) {
            try {
                val a = requireNotNull(assets[source.assetId]) { "Original no longer in import gallery" }
                check(file(a).inputStream().use(GalleryRules::hash) == source.hash) { "Copied original changed" }
                check(requireNotNull(context.contentResolver.openInputStream(source.uri)).use(GalleryRules::hash) == source.hash) { "SD source changed" }
                check(android.provider.DocumentsContract.deleteDocument(context.contentResolver,source.uri)) { "SD card refused deletion" }
                count++
            } catch(e: Exception) { errors.add(e.message ?: "Unable to delete file") }
        }
        return count to errors
    }
}
