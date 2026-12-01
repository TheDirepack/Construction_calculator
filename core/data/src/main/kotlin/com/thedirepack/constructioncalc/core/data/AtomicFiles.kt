package com.thedirepack.constructioncalc.core.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * The one way app data files are replaced: write a temp file next to [target], fsync it, then move it
 * over [target] atomically and fsync its parent directory. A crash leaves either the old file or the
 * new one, never a truncated mix, and there is no delete-then-rename window in which neither exists.
 */
object AtomicFiles {
    fun write(target: File, payload: ByteArray, tempPrefix: String = ".atomic-") =
        write(target, tempPrefix) { it.write(payload) }

    fun write(target: File, tempPrefix: String = ".atomic-", write: (OutputStream) -> Unit) {
        val directory = target.absoluteFile.parentFile ?: throw IOException("No folder for ${target.name}.")
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Couldn't create folder for ${target.name}.")
        }
        val temp = File.createTempFile(tempPrefix, ".tmp", directory)
        try {
            FileOutputStream(temp).use { output ->
                // Writers such as ZipOutputStream close what they wrap; keep the real stream open to sync it.
                write(object : OutputStream() {
                    override fun write(b: Int) = output.write(b)
                    override fun write(bytes: ByteArray, offset: Int, length: Int) = output.write(bytes, offset, length)
                    override fun flush() = output.flush()
                })
                output.flush()
                output.fd.sync()
            }
            moveIntoPlace(temp, target)
        } finally {
            temp.delete()
        }
    }

    /** Moves an already-written and synced [temp] file over [target], then fsyncs the parent directory. */
    fun moveIntoPlace(temp: File, target: File) {
        val directory = target.absoluteFile.parentFile ?: throw IOException("No folder for ${target.name}.")
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Couldn't create folder for ${target.name}.")
        }
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        syncDirectory(directory)
    }

    /** Deletes [target] if it exists and fsyncs its parent directory so the unlink is durable. */
    fun delete(target: File): Boolean {
        val deleted = Files.deleteIfExists(target.toPath())
        if (deleted) {
            target.absoluteFile.parentFile?.let(::syncDirectory)
        }
        return deleted
    }

    /** Best-effort directory fsync so renames and unlinks survive sudden power loss. */
    fun syncDirectory(directory: File) {
        if (!directory.isDirectory) return
        try {
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { channel ->
                channel.force(true)
            }
        } catch (_: IOException) {
            // Some filesystems (e.g. FUSE / tmpfs / emulated storage) don't support opening a directory channel.
        } catch (_: UnsupportedOperationException) {
        }
    }
}
