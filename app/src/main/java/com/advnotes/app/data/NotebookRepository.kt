package com.advnotes.app.data

import android.content.Context
import com.advnotes.app.model.Notebook
import com.advnotes.app.model.NotebookSummary
import com.advnotes.app.model.TRASH_MILLIS
import com.advnotes.app.model.summary
import com.advnotes.app.model.assetNames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

private const val NO_PAGES = "\"pages\":[]"

private val NOTEBOOK_ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")

/**
 * Notebook ids and asset names come back from Drive sync and imported files, so they are
 * external input: anything that could escape the notebooks/assets folders is rejected.
 * Ids the app generates are UUIDs; asset names are generated single file names.
 */
internal fun isValidNotebookId(id: String): Boolean = NOTEBOOK_ID.matches(id)

internal fun isValidAssetName(name: String): Boolean =
    name.isNotEmpty() && name.length <= 255 && name != "." && name != ".." &&
        name.none { it == '/' || it == '\\' || it == '\u0000' }

val AppJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

/** Sync bookkeeping kept next to the notebooks. */
@Serializable
data class SyncState(
    /** notebookId -> Drive file id */
    val remoteIds: Map<String, String> = emptyMap(),
    /** notebookId -> updatedAt of the version that was last synced */
    val syncedAt: Map<String, Long> = emptyMap(),
    /** notebookIds deleted locally that still need deleting on Drive */
    val tombstones: Set<String> = emptySet(),
    val lastSync: Long = 0,
)

/**
 * Stores each notebook as one JSON file in app-private storage. Writes are atomic
 * (write to temp file, fsync, then rename) so a crash never leaves a half-written
 * notebook, and the previous generation is kept as `<id>.json.bak`: if the main file
 * is ever unreadable, the backup is restored and the damaged file is quarantined as
 * `<id>.json.corrupt-<time>` instead of the notebook silently disappearing.
 */
class NotebookRepository(context: Context) {
    private val dir = File(context.filesDir, "notebooks").apply { mkdirs() }
    private val syncFile = File(context.filesDir, "sync_state.json")
    private val mutex = Mutex()

    private val _summaries = MutableStateFlow<List<NotebookSummary>>(emptyList())
    val summaries: StateFlow<List<NotebookSummary>> = _summaries

    private fun file(id: String): File {
        require(isValidNotebookId(id)) { "Invalid notebook id" }
        return File(dir, "$id.json")
    }

    private fun backupFile(id: String) = File(dir, "$id.json.bak")

    /** The notebook's file, for uploading it as it is. */
    fun notebookFile(id: String): File? =
        if (!isValidNotebookId(id)) null else file(id).takeIf { it.exists() }

    /** Rejects notebooks whose id or asset names could escape app-private storage. */
    private fun validate(nb: Notebook, expectedId: String? = null) {
        require(isValidNotebookId(nb.id)) { "Invalid notebook id" }
        require(expectedId == null || nb.id == expectedId) { "Notebook id mismatch" }
        require(nb.assetNames().all(::isValidAssetName)) { "Invalid asset name" }
    }

    /** Moves [tmp] over [dest] atomically where the filesystem allows it; throws on failure. */
    private fun moveReplacing(tmp: File, dest: File) {
        try {
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        // Best effort: make the rename itself durable. Not every filesystem lets a
        // directory be opened this way, and the file contents are already fsynced.
        runCatching { FileOutputStream(dest.parentFile).use { it.fd.sync() } }
    }

    /** Writes via a temp file in the same folder, then renames over [dest]. */
    private fun writeAtomically(dest: File, write: (File) -> Unit) {
        val tmp = File(dest.path + ".tmp")
        try {
            write(tmp)
            moveReplacing(tmp, dest)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun writeTextAtomically(dest: File, text: String) = writeAtomically(dest) { tmp ->
        withSyncedStream(tmp) { it.write(text.toByteArray()) }
    }

    /** Opens [f] for writing and fsyncs before closing, so a rename never exposes a torn file. */
    private fun withSyncedStream(f: File, block: (OutputStream) -> Unit) {
        FileOutputStream(f).use { fos ->
            val out = BufferedOutputStream(fos, 1 shl 16)
            block(out)
            out.flush()
            fos.fd.sync()
        }
    }

    /**
     * What the library and sync need to know about a notebook file, kept until the file changes.
     * Without it, every return to the library parsed every notebook in full (all their ink) just to
     * list the titles, which made the whole app lag once notebooks grew.
     */
    @Serializable
    private class Info(val file: String, val modified: Long, val length: Long, val summary: NotebookSummary, val assets: List<String>)
    private val infos = ConcurrentHashMap<String, Info>()

    /**
     * [infos] kept on disk, so the library lists the notebooks at once when the app starts instead
     * of showing none until every notebook file has been read in full.
     */
    private val indexFile = File(context.filesDir, "notebook_index.json")
    private val indexSer = kotlinx.serialization.builtins.ListSerializer(Info.serializer())

    init {
        runCatching { AppJson.decodeFromString(indexSer, indexFile.readText()) }.getOrNull()?.let { list ->
            list.forEach { infos[it.file] = it }
            _summaries.value = list.map { it.summary }.sortedByDescending { it.updatedAt }
        }
    }

    @Synchronized
    private fun persistIndex() {
        runCatching { writeTextAtomically(indexFile, AppJson.encodeToString(indexSer, infos.values.toList())) }
    }

    private fun remember(f: File, nb: Notebook): Info =
        Info(f.name, f.lastModified(), f.length(), nb.summary(), nb.assetNames()).also { infos[f.name] = it }

    private fun info(f: File): Info? {
        infos[f.name]?.let { if (it.modified == f.lastModified() && it.length == f.length()) return it }
        val id = f.name.removeSuffix(".json")
        if (!isValidNotebookId(id)) return null
        val nb = loadFromDisk(id)
        if (nb == null) { infos.remove(f.name); return null }
        return remember(file(id), nb)
    }

    /**
     * Reads a notebook from disk, restoring the previous generation if the main file is
     * damaged. A damaged file is quarantined (never deleted) so nothing is silently lost.
     */
    private fun loadFromDisk(id: String): Notebook? {
        val main = file(id)
        if (main.exists()) {
            runCatching { read(main).also { validate(it, id) } }.getOrNull()?.let { return it }
        }
        val bak = backupFile(id)
        val recovered = if (bak.exists()) {
            runCatching { read(bak).also { validate(it, id) } }.getOrNull()
        } else null
        if (main.exists()) {
            val quarantine = File(dir, "$id.json.corrupt-${System.currentTimeMillis()}")
            runCatching { moveReplacing(main, quarantine) }
        }
        if (recovered != null) {
            // Put the good generation back as the main file; keep the backup as it is.
            runCatching {
                writeAtomically(main) { tmp ->
                    withSyncedStream(tmp) { out -> bak.inputStream().use { it.copyTo(out) } }
                }
            }
        }
        return recovered
    }

    /** Names of the imported files, pictures and recordings a notebook uses. */
    suspend fun assetsOf(id: String): List<String> = withContext(Dispatchers.IO) {
        if (!isValidNotebookId(id)) emptyList() else info(file(id))?.assets.orEmpty()
    }

    /** Summary of one notebook (cheap: cached until its file changes). */
    suspend fun summaryOf(id: String): NotebookSummary? = withContext(Dispatchers.IO) {
        if (!isValidNotebookId(id)) null else file(id).takeIf { it.exists() }?.let { info(it)?.summary }
    }

    // Notebooks are streamed to and from their files: building the whole JSON as one string first
    // took several times the notebook's size in memory on every save.
    @OptIn(ExperimentalSerializationApi::class)
    private fun read(f: File): Notebook = f.inputStream().buffered(1 shl 16).use { AppJson.decodeFromStream(Notebook.serializer(), it) }

    @OptIn(ExperimentalSerializationApi::class)
    private fun writeWhole(f: File, nb: Notebook) =
        withSyncedStream(f) { AppJson.encodeToStream(Notebook.serializer(), nb, it) }

    /**
     * The JSON of each page of the notebook saved last, kept while the page is unchanged (pages are
     * immutable, so "unchanged" is "the same object"). A save while writing then encodes only the
     * page being written on instead of the whole notebook: it was all of it after every pause, which
     * got slower with every stroke. Only touched under [mutex].
     */
    private class PageJson(val page: com.advnotes.app.model.Page, val bytes: ByteArray)
    private var pageJsonFor: String? = null
    private val pageJson = HashMap<String, PageJson>()

    /** Writes [nb] to [f]: the same JSON as encoding it whole, with unchanged pages copied from [pageJson]. */
    private fun write(f: File, nb: Notebook) {
        val head = AppJson.encodeToString(Notebook.serializer(), nb.copy(pages = emptyList()))
        val at = head.indexOf(NO_PAGES)
        // Inside a JSON string every quote is escaped, so this can only be the pages field itself.
        if (at < 0 || head.indexOf(NO_PAGES, at + 1) >= 0) { writeWhole(f, nb); return }
        if (pageJsonFor != nb.id) { pageJson.clear(); pageJsonFor = nb.id }
        val split = at + NO_PAGES.length - 1   // just before the "]"
        withSyncedStream(f) { out ->
            out.write(head.substring(0, split).toByteArray())
            nb.pages.forEachIndexed { i, p ->
                if (i > 0) out.write(','.code)
                val cached = pageJson[p.id]?.takeIf { it.page === p }
                    ?: PageJson(p, AppJson.encodeToString(com.advnotes.app.model.Page.serializer(), p).toByteArray()).also { pageJson[p.id] = it }
                out.write(cached.bytes)
            }
            out.write(head.substring(split).toByteArray())
        }
        if (pageJson.size > nb.pages.size) pageJson.keys.retainAll(nb.pages.map { it.id }.toSet())
    }
    private val assetRoot = File(context.filesDir, "assets").apply { mkdirs() }

    /** Folder holding a notebook's imported files (PDFs, images) and audio recordings. */
    fun assetDir(notebookId: String): File {
        require(isValidNotebookId(notebookId)) { "Invalid notebook id" }
        return File(assetRoot, notebookId)
    }

    fun assetFile(notebookId: String, name: String): File {
        require(isValidAssetName(name)) { "Invalid asset name" }
        return File(assetDir(notebookId), name)
    }

    suspend fun refresh() = withContext(Dispatchers.IO) {
        // Temp files from a save interrupted by a crash; only old ones, a save in
        // progress right now owns its temp file.
        val staleBefore = System.currentTimeMillis() - 60 * 60 * 1000
        dir.listFiles { f -> f.name.endsWith(".json.tmp") && f.lastModified() < staleBefore }
            .orEmpty().forEach { it.delete() }
        val files = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        val before = infos.values.toSet()
        infos.keys.retainAll(files.map { it.name }.toSet())
        val list = files.mapNotNull { f -> info(f)?.summary }
        if (infos.values.toSet() != before) persistIndex()
        _summaries.value = list.sortedByDescending { it.updatedAt }
    }

    suspend fun load(id: String): Notebook? = withContext(Dispatchers.IO) {
        if (!isValidNotebookId(id)) null else loadFromDisk(id)
    }

    suspend fun loadAll(): List<Notebook> = withContext(Dispatchers.IO) {
        dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().mapNotNull { f ->
            val id = f.name.removeSuffix(".json")
            if (!isValidNotebookId(id)) null else loadFromDisk(id)
        }
    }

    suspend fun save(nb: Notebook, touch: Boolean = true): Notebook = withContext(Dispatchers.IO) {
        validate(nb)
        mutex.withLock {
            val toSave = if (touch) nb.copy(updatedAt = System.currentTimeMillis()) else nb
            val dest = file(nb.id)
            val tmp = File(dir, "${nb.id}.json.tmp")
            try {
                write(tmp, toSave)
                rotateBackup(nb.id)
                moveReplacing(tmp, dest)
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
            val s = remember(dest, toSave).summary
            persistIndex()
            _summaries.value = (_summaries.value.filter { it.id != nb.id } + s).sortedByDescending { it.updatedAt }
            toSave
        }
    }

    /**
     * Keeps the current main file as the one-generation backup before it is replaced.
     * Best effort: failing to rotate (e.g. disk full) must not block saving the new
     * generation, which is the more important copy.
     */
    private fun rotateBackup(id: String) {
        val main = file(id)
        if (!main.exists()) return
        val bak = backupFile(id)
        val bakTmp = File(bak.path + ".tmp")
        runCatching {
            bakTmp.delete()
            val linked = runCatching { android.system.Os.link(main.path, bakTmp.path) }.isSuccess && bakTmp.exists()
            if (!linked) {
                bakTmp.delete()
                withSyncedStream(bakTmp) { out -> main.inputStream().use { it.copyTo(out) } }
            }
            moveReplacing(bakTmp, bak)
        }.onFailure { bakTmp.delete() }
    }

    /** Moves a notebook to the trash (it syncs like any edit, so other devices trash it too). */
    suspend fun trash(id: String) { load(id)?.let { save(it.copy(trashedAt = System.currentTimeMillis())) } }

    suspend fun restore(id: String) { load(id)?.let { save(it.copy(trashedAt = null)) } }

    /** Deletes notebooks that have been in the trash for more than [TRASH_DAYS] days. Returns how many. */
    suspend fun purgeTrash(now: Long = System.currentTimeMillis()): Int {
        val old = _summaries.value.filter { s -> s.trashedAt?.let { now - it > TRASH_MILLIS } == true }
        old.forEach { delete(it.id) }
        return old.size
    }

    suspend fun emptyTrash() { _summaries.value.filter { it.trashedAt != null }.forEach { delete(it.id) } }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        if (!isValidNotebookId(id)) return@withContext
        mutex.withLock {
            // Main file, backup, temp and any quarantined copies of this notebook.
            dir.listFiles { f -> f.name.startsWith("$id.json") }.orEmpty().forEach { it.delete() }
            assetDir(id).deleteRecursively()
            _summaries.value = _summaries.value.filter { it.id != id }
            infos.remove(file(id).name); persistIndex()
        }
        updateSyncState { st ->
            if (st.remoteIds.containsKey(id)) st.copy(tombstones = st.tombstones + id) else st
        }
    }

    /** Delete without leaving a tombstone (used when the deletion came from Drive). */
    suspend fun deleteLocalOnly(id: String) = withContext(Dispatchers.IO) {
        if (!isValidNotebookId(id)) return@withContext
        mutex.withLock {
            // Main file, backup, temp and any quarantined copies of this notebook.
            dir.listFiles { f -> f.name.startsWith("$id.json") }.orEmpty().forEach { it.delete() }
            assetDir(id).deleteRecursively()
            _summaries.value = _summaries.value.filter { it.id != id }
            infos.remove(file(id).name); persistIndex()
        }
    }

    suspend fun syncState(): SyncState = withContext(Dispatchers.IO) {
        if (!syncFile.exists()) SyncState()
        else runCatching { AppJson.decodeFromString<SyncState>(syncFile.readText()) }.getOrDefault(SyncState())
    }

    suspend fun updateSyncState(block: (SyncState) -> SyncState) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val cur = if (!syncFile.exists()) SyncState()
            else runCatching { AppJson.decodeFromString<SyncState>(syncFile.readText()) }.getOrDefault(SyncState())
            writeTextAtomically(syncFile, AppJson.encodeToString(SyncState.serializer(), block(cur)))
        }
    }
}
