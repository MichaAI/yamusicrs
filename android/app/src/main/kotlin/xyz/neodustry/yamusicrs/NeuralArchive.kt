package xyz.neodustry.yamusicrs

import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

internal data class NeuralAsset(val bytes: Long, val sha: String)

internal fun readNeuralManifest(input: InputStream): String {
    val bytes = ByteArray(65_537)
    var size = 0
    while (size < bytes.size) {
        val count = input.read(bytes, size, bytes.size - size)
        if (count < 0) break
        size += count
    }
    check(size < bytes.size) { "Манифест модели слишком большой" }
    return bytes.decodeToString(endIndex = size)
}

internal fun copyNeuralAsset(input: InputStream, file: File, asset: NeuralAsset, onBytes: (Long) -> Unit) {
    val digest = MessageDigest.getInstance("SHA-256")
    var received = 0L
    val buffer = ByteArray(256 * 1024)
    file.outputStream().use { output ->
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            received += count
            check(received <= asset.bytes) { "Файл ${file.name} больше ожидаемого" }
            output.write(buffer, 0, count)
            digest.update(buffer, 0, count)
            onBytes(received)
        }
        check(received == asset.bytes && digest.digest().joinToString("") { "%02x".format(it) } == asset.sha) {
            "Файл ${file.name} не прошёл проверку размера и SHA-256"
        }
        output.fd.sync()
    }
}

internal fun unpackNeuralArchive(
    input: InputStream,
    destination: File,
    assets: Map<String, NeuralAsset>,
    progress: (Long) -> Unit,
    readManifest: ((InputStream) -> Unit)? = null,
) {
    val imported = hashSetOf<String>()
    val total = assets.values.sumOf { it.bytes }
    var received = 0L
    var reported = -1L
    var archiveRoot: List<String>? = null
    ZipInputStream(input.buffered()).use { archive ->
        while (true) {
            val entry = archive.nextEntry ?: break
            val parts = entry.name.trimEnd('/').split('/')
            check(parts.size <= 2 && parts.none { it in setOf("", ".", "..") || '\\' in it }) {
                "Некорректный путь в ZIP"
            }
            if (entry.isDirectory) {
                check(parts.size == 1 && archive.read() == -1) { "Некорректная папка в ZIP" }
                continue
            }
            val root = parts.dropLast(1)
            check(archiveRoot == null || archiveRoot == root) { "Файлы модели должны лежать в одной папке" }
            archiveRoot = root
            val name = parts.last()
            check(imported.add(name)) { "Повторяющийся файл в ZIP" }
            if (name == "manifest.json" && readManifest != null) {
                readManifest(archive)
            } else {
                val asset = assets[name] ?: error("Файл $name не относится к выбранной сборке")
                copyNeuralAsset(archive, File(destination, name), asset) { bytes ->
                    val percent = (received + bytes) * 100 / total
                    if (percent != reported) {
                        reported = percent
                        progress(received + bytes)
                    }
                }
                received += asset.bytes
            }
        }
        check(imported.containsAll(assets.keys)) { "В ZIP не хватает файлов выбранной сборки" }
    }
}

internal fun downloadNeuralAsset(url: String, read: (InputStream) -> Unit) {
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 20_000
    connection.readTimeout = 60_000
    try {
        check(connection.responseCode == 200) { "Hugging Face вернул HTTP ${connection.responseCode}" }
        connection.inputStream.use(read)
    } finally {
        connection.disconnect()
    }
}
