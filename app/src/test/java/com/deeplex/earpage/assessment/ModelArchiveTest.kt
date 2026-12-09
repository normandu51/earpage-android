package com.deeplex.earpage.assessment

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ModelArchiveTest {
    private val bundle = File("src/main/assets/models/vosk-model-small-en-us-0.15.zip")

    @Test
    fun extractsTheBundledModel() {
        val root = Files.createTempDirectory("vosk-model-test").toFile()
        try {
            bundle.inputStream().use { input -> extractModelArchive(input, root) }
            assertTrue(File(root, "vosk-model-small-en-us-0.15/am/final.mdl").isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun truncatedArchiveCannotProduceACompleteModel() {
        val root = Files.createTempDirectory("vosk-model-test").toFile()
        try {
            val bytes = bundle.inputStream().use { it.readNBytes(256) }
            val failed = runCatching {
                extractModelArchive(ByteArrayInputStream(bytes), root)
            }.isFailure
            val complete = File(root, "vosk-model-small-en-us-0.15/am/final.mdl").isFile
            assertTrue("truncated model must not be complete", failed || !complete)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsEntriesOutsideTheModelRoot() {
        val root = Files.createTempDirectory("vosk-model-test").toFile()
        try {
            val malicious = ByteArrayOutputStream()
            ZipOutputStream(malicious).use { zip ->
                zip.putNextEntry(ZipEntry("../escape.txt"))
                zip.write("escape".toByteArray())
                zip.closeEntry()
            }

            assertThrows(IllegalStateException::class.java) {
                extractModelArchive(ByteArrayInputStream(malicious.toByteArray()), root)
            }
            assertFalse(File(root.parentFile, "escape.txt").exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
