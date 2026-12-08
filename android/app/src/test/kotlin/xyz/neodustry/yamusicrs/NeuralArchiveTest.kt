package xyz.neodustry.yamusicrs

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NeuralArchiveTest {
    @get:Rule val folder = TemporaryFolder()

    private val payload = byteArrayOf(1, 2, 3)
    private val asset = NeuralAsset(payload.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) })

    @Test
    fun acceptsKnownModelInOneTopLevelFolder() {
        val destination = folder.newFolder()
        val progress = mutableListOf<Long>()
        unpackNeuralArchive(archive("release/model.tflite", payload), destination,
            mapOf("model.tflite" to asset), progress::add)
        assertArrayEquals(payload, File(destination, "model.tflite").readBytes())
        check(progress.last() == asset.bytes)
    }

    @Test
    fun rejectsTraversalAndChangedWeights() {
        val destination = folder.newFolder()
        assertThrows(IllegalStateException::class.java) {
            unpackNeuralArchive(archive("../escape.tflite", payload), destination,
                mapOf("escape.tflite" to asset), {})
        }
        assertFalse(File(destination.parentFile, "escape.tflite").exists())
        assertThrows(IllegalStateException::class.java) {
            unpackNeuralArchive(archive("model.tflite", byteArrayOf(3, 2, 1)), destination,
                mapOf("model.tflite" to asset), {})
        }
    }

    private fun archive(name: String, data: ByteArray): ByteArrayInputStream {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(data)
            zip.closeEntry()
        }
        return ByteArrayInputStream(bytes.toByteArray())
    }
}
