package com.deeplex.earpage.assessment

import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Extracts a bundled model zip into [root], rejecting entries that escape the
 * target directory. The zip is trusted app content, but the guard keeps a
 * malformed archive from writing outside the model store.
 */
internal fun extractModelArchive(input: InputStream, root: File) {
    ZipInputStream(BufferedInputStream(input)).use { zip ->
        val rootPath = root.canonicalPath + File.separator
        while (true) {
            val entry = zip.nextEntry ?: break
            val target = File(root, entry.name)
            if (!target.canonicalPath.startsWith(rootPath)) {
                throw IllegalStateException("The bundled model contains an invalid entry")
            }
            if (entry.isDirectory) {
                target.mkdirs()
            } else {
                target.parentFile?.mkdirs()
                FileOutputStream(target).use { output -> zip.copyTo(output) }
            }
            zip.closeEntry()
        }
    }
}
