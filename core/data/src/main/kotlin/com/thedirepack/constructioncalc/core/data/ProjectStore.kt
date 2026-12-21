package com.thedirepack.constructioncalc.core.data

import android.content.Context
import com.thedirepack.constructioncalc.core.model.Project
import com.thedirepack.constructioncalc.core.model.ProjectCodec
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Stores project metadata. Original drawing PDFs are kept separately by [PlanFiles]. */
interface ProjectStore {
    fun loadAll(): List<Project>
    fun save(project: Project)
    fun delete(projectId: String)
    /** Commits the entire batch, or retains the prior files when the batch fails. */
    fun writeBatch(upserts: List<Project>, removals: Set<String>)

    /** Files the last [loadAll] couldn't read. They are kept aside (never deleted) so nothing is lost silently. */
    fun damaged(): List<String> = emptyList()

    companion object {
        fun files(context: Context): ProjectStore = FileProjectStore(File(context.filesDir, "projects"))
    }
}

class FileProjectStore(private val dir: File) : ProjectStore {

    private var damaged: List<String> = emptyList()
    private val restoreJournal = File(dir, ".restore-undo.zip")

    /** Where unreadable project files are moved, so they stop loading but can still be recovered. */
    val damagedDir: File get() = File(dir, "damaged")

    override fun loadAll(): List<Project> {
        ensureDirectory()
        cleanupOrphanedTemps()
        val bad = mutableListOf<String>()
        recoverInterruptedRestore()?.let { bad += it }
        val projects = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().mapNotNull { file ->
            try {
                val text = file.inputStream().use { it.readBounded(PlanFiles.MAX_JSON_BYTES) }.decodeToString()
                ProjectCodec.decode(text)
            } catch (_: Exception) {
                quarantine(file)
                bad += file.name
                null
            }
        }
        damaged = bad
        return projects
    }

    override fun damaged(): List<String> = damaged

    override fun save(project: Project) {
        ensureDirectory()
        recoverInterruptedRestore()?.let { damaged = (damaged + it).distinct() }
        writeProject(project)
    }

    override fun delete(projectId: String) {
        ensureDirectory()
        recoverInterruptedRestore()?.let { damaged = (damaged + it).distinct() }
        AtomicFiles.delete(fileFor(projectId))
    }

    override fun writeBatch(upserts: List<Project>, removals: Set<String>) {
        ensureDirectory()
        recoverInterruptedRestore()?.let { damaged = (damaged + it).distinct() }
        val writtenIds = upserts.mapTo(mutableSetOf()) { it.id }
        val changes = writtenIds + removals
        if (changes.isEmpty()) return

        // Publish the undo journal before changing any project files. Removing it commits the batch.
        // A fresh process can replay the journal if the app stops before that point.
        writeAtomically(restoreJournal) { raw ->
            ZipOutputStream(raw).use { zip ->
                for (id in changes) {
                    val file = fileFor(id)
                    val exists = file.exists()
                    if (exists && !file.isFile) throw IOException("Could not read project $id.")
                    zip.putNextEntry(ZipEntry(if (exists) "$id.json" else "$id.absent"))
                    if (exists) file.inputStream().use { it.copyBounded(zip, PlanFiles.MAX_JSON_BYTES.toLong()) }
                    zip.closeEntry()
                }
                zip.finish()
            }
        }
        try {
            upserts.forEach { writeProject(it) }
            (removals - writtenIds).forEach { AtomicFiles.delete(fileFor(it)) }
            AtomicFiles.delete(restoreJournal)
        } catch (error: Throwable) {
            try {
                recoverInterruptedRestore()
            } catch (recoveryError: Throwable) {
                error.addSuppressed(recoveryError)
            }
            if (error is Error) throw error
            throw IOException("Could not restore projects: ${error.message ?: "a storage write failed"}", error)
        }
    }

    /**
     * Replays an unfinished [restoreJournal] after a crash/failure.
     * Returns the filename if the journal itself was corrupt and had to be quarantined (so startup is never bricked).
     */
    private fun recoverInterruptedRestore(): String? {
        if (!restoreJournal.exists()) return null
        val addedIds = mutableListOf<String>()
        val originalEntries = mutableListOf<Pair<String, File>>()
        val discard = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
        }
        try {
            ZipFile(restoreJournal).use { journal ->
                val entries = journal.entries().asSequence().toList()
                for (entry in entries) {
                    when {
                        entry.name.endsWith(".absent") -> {
                            val id = entry.name.removeSuffix(".absent")
                            fileFor(id) // validates id format
                            addedIds += id
                        }
                        entry.name.endsWith(".json") -> {
                            val id = entry.name.removeSuffix(".json")
                            val destination = fileFor(id)
                            journal.getInputStream(entry).use { it.copyBounded(discard, PlanFiles.MAX_JSON_BYTES.toLong()) }
                            originalEntries += entry.name to destination
                        }
                        else -> throw IOException("Invalid project restore journal.")
                    }
                }
            }
        } catch (_: Exception) {
            // A truncated or invalid undo journal must never brick all future project loads/saves.
            quarantine(restoreJournal)
            return restoreJournal.name
        }

        // Remove files created by the failed restore first to make space for the originals.
        for (id in addedIds) {
            AtomicFiles.delete(fileFor(id))
        }
        ZipFile(restoreJournal).use { journal ->
            for ((entryName, destination) in originalEntries) {
                val entry = journal.getEntry(entryName) ?: throw IOException("Missing entry in restore journal.")
                writeAtomically(destination) { out ->
                    journal.getInputStream(entry).use { it.copyBounded(out, PlanFiles.MAX_JSON_BYTES.toLong()) }
                }
            }
        }
        AtomicFiles.delete(restoreJournal)
        return null
    }

    private fun quarantine(file: File) {
        if (!damagedDir.isDirectory && !damagedDir.mkdirs() && !damagedDir.isDirectory) return
        var aside = File(damagedDir, file.name)
        if (aside.exists()) {
            val base = file.nameWithoutExtension
            val ext = file.extension.takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()
            var index = 1
            do {
                aside = File(damagedDir, "${base}_$index$ext")
                index++
            } while (aside.exists())
        }
        try {
            AtomicFiles.moveIntoPlace(file, aside)
            AtomicFiles.syncDirectory(dir)
        } catch (_: Exception) {
            if (!file.renameTo(aside)) {
                runCatching {
                    file.copyTo(aside, overwrite = false)
                    AtomicFiles.delete(file)
                }
            } else {
                AtomicFiles.syncDirectory(damagedDir)
                AtomicFiles.syncDirectory(dir)
            }
        }
    }

    private fun cleanupOrphanedTemps() {
        var deletedAny = false
        dir.listFiles { f -> f.isFile && f.name.endsWith(".tmp") }.orEmpty().forEach { temp ->
            if (temp.delete()) deletedAny = true
        }
        if (deletedAny) AtomicFiles.syncDirectory(dir)
    }

    private fun writeProject(project: Project) {
        ensureDirectory()
        val bytes = try {
            ProjectCodec.encode(project).encodeToByteArray()
        } catch (error: OutOfMemoryError) {
            throw IOException("Not enough memory to save this project.", error)
        }
        if (bytes.size > PlanFiles.MAX_JSON_BYTES) throw IOException("Project is too large to save.")
        writeAtomically(fileFor(project.id)) { it.write(bytes) }
    }

    private fun ensureDirectory() {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Could not open project storage.")
    }

    private fun writeAtomically(target: File, write: (OutputStream) -> Unit) =
        AtomicFiles.write(target, ".project-", write)

    private fun fileFor(id: String): File {
        require(id.length in 1..64 && id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }) {
            "Invalid project id."
        }
        val file = File(dir, "$id.json")
        require(file.canonicalFile.parentFile == dir.canonicalFile) { "Invalid project path." }
        return file
    }
}
