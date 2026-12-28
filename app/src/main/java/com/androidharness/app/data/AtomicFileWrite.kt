package com.androidharness.app.data

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.UUID

/** Write to a same-directory temp file, fsync, then atomic rename. */
internal object AtomicFileWrite {
    fun writeBytes(file: File, bytes: ByteArray) = write(file) { it.write(bytes) }

    fun write(file: File, block: (OutputStream) -> Unit) {
        val parent = file.absoluteFile.parentFile
            ?: throw IllegalArgumentException("File has no parent: $file")
        check(parent.mkdirs() || parent.isDirectory) { "Cannot create $parent" }
        val tmp = File(parent, ".${file.name}.tmp-${UUID.randomUUID()}")
        try {
            FileOutputStream(tmp).use { out ->
                block(out)
                out.flush()
                out.fd.sync()
            }
            check(tmp.renameTo(file)) { "Atomic rename failed for ${file.name}" }
            syncDirectory(parent)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun syncDirectory(dir: File) {
        runCatching {
            java.io.RandomAccessFile(dir, "r").use { it.fd.sync() }
        }
    }
}
