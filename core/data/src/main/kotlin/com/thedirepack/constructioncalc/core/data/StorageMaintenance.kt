package com.thedirepack.constructioncalc.core.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Coordinates safe cleanup of unreferenced PDF/photo blobs and orphaned temp/staging files.
 *
 * Media GC never deletes while initial project loading is incomplete, writes are pending/failing,
 * or damaged project files are present, and always preserves hashes referenced by active UI dialogs
 * or in-flight imports via [protectPdf] / [protectPhoto].
 */
object StorageMaintenance {
    private const val EXPORT_RETENTION_MS = 24L * 60 * 60 * 1000L

    private val protectLock = Any()
    private val protectedPdfs = LinkedHashMap<String, Int>()
    private val protectedPhotos = LinkedHashMap<String, Int>()

    fun protectPdf(sha256: String) {
        if (!PlanFiles.isValidHash(sha256)) return
        synchronized(protectLock) {
            protectedPdfs[sha256] = (protectedPdfs[sha256] ?: 0) + 1
        }
    }

    fun unprotectPdf(sha256: String) {
        synchronized(protectLock) {
            val count = protectedPdfs[sha256] ?: return
            if (count <= 1) protectedPdfs.remove(sha256) else protectedPdfs[sha256] = count - 1
        }
    }

    fun protectPhoto(sha256: String) {
        if (!PlanFiles.isValidHash(sha256)) return
        synchronized(protectLock) {
            protectedPhotos[sha256] = (protectedPhotos[sha256] ?: 0) + 1
        }
    }

    fun unprotectPhoto(sha256: String) {
        synchronized(protectLock) {
            val count = protectedPhotos[sha256] ?: return
            if (count <= 1) protectedPhotos.remove(sha256) else protectedPhotos[sha256] = count - 1
        }
    }

    internal fun protectedPdfHashes(): Set<String> = synchronized(protectLock) { protectedPdfs.keys.toSet() }

    internal fun protectedPhotoHashes(): Set<String> = synchronized(protectLock) { protectedPhotos.keys.toSet() }

    suspend fun garbageCollectMedia(context: Context, projects: ProjectRepository): Pair<Int, Int> {
        val app = context.applicationContext
        projects.loaded.first { it }
        return withContext(Dispatchers.IO + NonCancellable) {
            projects.flush()
            if (projects.saveError.value != null || projects.damaged.value.isNotEmpty() || projects.hasPendingWrites) {
                return@withContext 0 to 0
            }
            val currentProjects = projects.projects.value
            val pdfHashes = buildSet {
                currentProjects.forEach { project ->
                    project.drawings.forEach { add(it.sha256) }
                }
                addAll(protectedPdfHashes())
            }
            val photoHashes = buildSet {
                currentProjects.forEach { project ->
                    project.drawings.forEach { drawing ->
                        addAll(drawing.referencedPhotoHashes())
                    }
                }
                addAll(protectedPhotoHashes())
            }
            // Re-check just before deleting in case an edit started while computing the sets.
            if (projects.saveError.value != null || projects.damaged.value.isNotEmpty() || projects.hasPendingWrites) {
                return@withContext 0 to 0
            }
            val deletedPdfs = PlanFiles(app).garbageCollect(pdfHashes)
            val deletedPhotos = PlanPhotos(app).garbageCollect(photoHashes)
            deletedPdfs to deletedPhotos
        }
    }

    fun cleanupStaleTemps(context: Context, processStartMs: Long = System.currentTimeMillis()) {
        val app = context.applicationContext
        cleanupStaleTemps(app.filesDir, app.cacheDir, processStartMs)
    }

    internal fun cleanupStaleTemps(filesDir: File, cacheDir: File?, processStartMs: Long = System.currentTimeMillis()) {
        PlanFiles.cleanupOrphanedTemps(File(filesDir, "plan-pdfs"), olderThanMs = processStartMs)
        PlanPhotos.cleanupOrphanedTemps(File(filesDir, "plan-photos"), olderThanMs = processStartMs)
        PlanSymbols.cleanupOrphanedTemps(File(filesDir, "plan-symbols"), olderThanMs = processStartMs)

        val cache = cacheDir ?: return
        val exportCutoff = processStartMs - EXPORT_RETENTION_MS

        cache.listFiles().orEmpty().forEach { entry ->
            val name = entry.name
            val mtime = entry.lastModified()
            when {
                entry.isFile && name.startsWith("photo-raw-") && name.endsWith(".tmp") && mtime < processStartMs ->
                    entry.delete()
                entry.isFile && (name.startsWith("plan-overlay-") || name.startsWith("plan-sheet-overlay-")) &&
                    name.endsWith(".pdf") && mtime < processStartMs ->
                    entry.delete()
                name.startsWith("PDFBox") && mtime < processStartMs ->
                    entry.deleteRecursively()
                entry.isFile && isStagedExportFile(name) && mtime < exportCutoff ->
                    entry.delete()
            }
        }

        deleteEntriesOlderThan(File(cache, "pdfbox-scratch"), processStartMs)
        deleteTempFilesOlderThan(File(cache, "plan-lines"), processStartMs)
        deleteTempFilesOlderThan(File(cache, "sheet-index"), processStartMs)
        deleteEntriesOlderThan(File(cache, "shared"), exportCutoff)
    }

    private fun isStagedExportFile(name: String): Boolean =
        (name.startsWith("plan-export-") && name.endsWith(".pdf")) ||
            (name.startsWith("plan-sheet-") && name.endsWith(".pdf")) ||
            (name.startsWith("pull-report-") && name.endsWith(".pdf")) ||
            (name.startsWith("panel-schedule-") && (name.endsWith(".pdf") || name.endsWith(".png")))

    private fun deleteEntriesOlderThan(directory: File, cutoffMs: Long) {
        if (!directory.isDirectory) return
        directory.listFiles().orEmpty().forEach { entry ->
            if (entry.lastModified() < cutoffMs) entry.deleteRecursively()
        }
    }

    private fun deleteTempFilesOlderThan(directory: File, cutoffMs: Long) {
        if (!directory.isDirectory) return
        directory.listFiles { f -> f.isFile && f.name.endsWith(".tmp") }.orEmpty().forEach { entry ->
            if (entry.lastModified() < cutoffMs) entry.delete()
        }
    }
}
