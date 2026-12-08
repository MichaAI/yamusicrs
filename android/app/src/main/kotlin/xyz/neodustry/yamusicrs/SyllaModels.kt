package xyz.neodustry.yamusicrs

import android.os.StatFs
import android.system.Os
import android.util.AtomicFile
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import org.json.JSONObject

internal class SyllaModels(private val root: File, private val bundled: Map<NeuralVariant, Manifest>) {
    data class Asset(val name: String, val size: Long, val sha: String) {
        fun matches(file: File) = file.isFile && file.length() == size
    }

    class Manifest(val json: String) {
        private val data = JSONObject(json)
        val version = data.getInt("version")
        val revision: String = data.getString("revision")
        val batchSize = data.getInt("batch_size")
        val assets = data.getJSONArray("assets").let { entries ->
            List(entries.length()) { index ->
                val asset = entries.getJSONObject(index)
                Asset(asset.getString("name"), asset.getLong("bytes"), asset.getString("sha256"))
            }
        }

        val accelerator: NeuralAccelerator = when (data.optString("accelerator", "tpu")) {
            "tpu" -> NeuralAccelerator.Tpu
            "cpu" -> NeuralAccelerator.Cpu
            "gpu" -> NeuralAccelerator.Gpu
            else -> error("Неизвестный ускоритель Sylla")
        }
        val variant: NeuralVariant = when {
            accelerator == NeuralAccelerator.Cpu -> NeuralVariant.SyllaCpu
            accelerator == NeuralAccelerator.Gpu -> NeuralVariant.SyllaGpu
            batchSize == 4 -> NeuralVariant.SyllaBatch
            else -> NeuralVariant.SyllaSingle
        }

        init {
            require(data.getInt("schema") == 1 && version > 0 && batchSize in setOf(1, 4) && (accelerator == NeuralAccelerator.Tpu || batchSize == 1)) {
                "Эта версия модели требует обновления приложения"
            }
            val expectedAssets = when (accelerator) {
                NeuralAccelerator.Cpu -> BASE_ASSET_NAMES
                NeuralAccelerator.Gpu -> BASE_ASSET_NAMES + "position-matrix.fp32"
                NeuralAccelerator.Tpu -> BASE_ASSET_NAMES + "position-matrix.fp16"
            }
            require(REVISION.matches(revision) && assets.size == expectedAssets.size &&
                assets.map { it.name }.toSet() == expectedAssets &&
                assets.all { it.size in 1..MAX_ASSET_BYTES && SHA.matches(it.sha) }) {
                "Некорректный манифест модели"
            }
        }
    }

    private val active = AtomicFile(File(root, "active"))

    fun installed(): Manifest? = runCatching {
        val revision = active.readFully().decodeToString().trim()
        require(REVISION.matches(revision))
        readInstalled(File(root, revision))
    }.getOrNull()

    private fun readInstalled(dir: File): Manifest? = runCatching {
        Manifest(File(dir, "manifest.json").readText()).takeIf { model ->
            model.revision == dir.name && model.assets.all { it.matches(File(dir, it.name)) }
        }
    }.getOrNull()

    private fun cachedBuilds() = root.listFiles().orEmpty().asSequence()
        .filter { it.isDirectory && REVISION.matches(it.name) }
        .mapNotNull(::readInstalled)

    @Synchronized
    fun delete(variant: NeuralVariant) {
        val revisions = cachedBuilds().filter { it.variant == variant }.map { it.revision }.toList()
        if (installed()?.revision in revisions) active.delete()
        for (revision in revisions) {
            check(File(root, revision).deleteRecursively()) { "Не удалось удалить файлы Sylla" }
        }
    }

    fun buildFiles(): Map<NeuralVariant, NeuralBuildFiles> {
        val cachedByVariant = cachedBuilds().groupBy { it.variant }
        val active = installed()
        return bundled.mapValues { (variant, manifest) ->
            val cached = active?.takeIf { it.variant == variant }
                ?: cachedByVariant[variant]?.maxByOrNull { it.version }
            NeuralBuildFiles((cached ?: manifest).assets.sumOf { it.size }, cached != null)
        }
    }

    @Synchronized
    fun selectInstalled(variant: NeuralVariant): Manifest? {
        return installedBuild(variant)?.also { if (installed()?.revision != it.revision) activate(it) }
    }

    fun installedBuild(variant: NeuralVariant): Manifest? {
        val current = installed()
        if (current?.variant == variant) return current
        return cachedBuilds().filter { it.variant == variant }.maxByOrNull { it.version }
    }

    @Synchronized
    fun importZip(variant: NeuralVariant, input: InputStream, activateAfter: Boolean, progress: (Long, Long) -> Unit) {
        val model = bundled.getValue(variant)
        val directory = File(root, model.revision)
        if (readInstalled(directory) != null) {
            if (activateAfter && installed()?.revision != model.revision) activate(model)
            return
        }
        val partial = File(root, "${model.revision}.import")
        val total = model.assets.sumOf { it.size }
        check(partial.deleteRecursively() && partial.mkdirs()) { "Не удалось создать каталог импорта" }
        try {
            val files = model.assets.associate { it.name to NeuralAsset(it.size, it.sha) }
            unpackNeuralArchive(input, partial, files, { progress(it, total) }) { manifestStream ->
                val archived = Manifest(readNeuralManifest(manifestStream))
                check(archived.revision == model.revision && archived.version == model.version &&
                    archived.variant == model.variant && archived.assets.toSet() == model.assets.toSet()) {
                    "Манифест ZIP не соответствует выбранной сборке Sylla"
                }
            }
            File(partial, "manifest.json").outputStream().use {
                it.write(model.json.encodeToByteArray())
                it.fd.sync()
            }
            check(directory.deleteRecursively() && partial.renameTo(directory)) { "Не удалось сохранить модель" }
            if (activateAfter) activate(model)
        } finally {
            partial.deleteRecursively()
        }
    }

    fun latest(variant: NeuralVariant): Manifest {
        val preferred = bundled.getValue(variant)
        if (preferred.accelerator != NeuralAccelerator.Tpu) return preferred
        val remote = request("$BASE/fast-g4/manifest.json") { connection ->
            Manifest(connection.inputStream.use { input ->
                val bytes = ByteArray(64 * 1024)
                var length = 0
                while (length < bytes.size) {
                    val count = input.read(bytes, length, bytes.size - length)
                    if (count < 0) break
                    length += count
                }
                check(length < bytes.size) { "Манифест модели слишком большой" }
                bytes.decodeToString(endIndex = length)
            })
        }
        return remote.takeIf { it.variant == variant && it.version >= preferred.version } ?: preferred
    }

    @Synchronized
    fun install(model: Manifest, activateAfter: Boolean, progress: (Long, Long) -> Unit) {
        val previous = installed()
        check(previous?.revision != model.revision) { "Ревизия этой модели уже установлена" }
        val dir = File(root, model.revision)
        check(dir.isDirectory || dir.mkdirs()) { "Не удалось создать каталог модели" }
        val remaining = model.assets.filterNot { asset ->
            val target = File(dir, asset.name)
            if (asset.matches(target) && digest(target) == asset.sha) return@filterNot true
            val previousAsset = previous?.assets?.find { it == asset }
            val source = if (previous != null && previousAsset != null) {
                File(File(root, previous.revision), asset.name)
            } else {
                File(root, asset.name)
            }
            if (!asset.matches(source) || digest(source) != asset.sha) return@filterNot false
            target.delete()
            if (runCatching { Os.link(source.path, target.path) }.isSuccess) return@filterNot true
            val copy = File(dir, "${asset.name}.download")
            copy.delete()
            if (StatFs(root.path).availableBytes < asset.size) return@filterNot false
            source.inputStream().use { input ->
                copy.outputStream().use { output ->
                    input.copyTo(output, 256 * 1024)
                    output.fd.sync()
                }
            }
            check(copy.renameTo(target)) { "Не удалось сохранить ${asset.name}" }
            true
        }
        remaining.forEach { File(dir, "${it.name}.download").delete() }
        val required = remaining.sumOf { it.size }
        check(StatFs(root.path).availableBytes >= required) {
            "Для обновления нужно ещё ${(required + 1_048_575) / 1_048_576} МБ свободного места"
        }
        var completed = 0L
        if (required > 0) progress(0, required)
        remaining.forEach { asset ->
            val partial = File(dir, "${asset.name}.download")
            val base = when (model.accelerator) {
                NeuralAccelerator.Cpu -> "$PORTABLE_BASE/${model.revision}"
                NeuralAccelerator.Gpu -> "$PORTABLE_BASE/${model.revision}/gpu"
                NeuralAccelerator.Tpu -> "$BASE/${model.revision}"
            }
            request("$base/${asset.name}?download=true") { connection ->
                val sha = MessageDigest.getInstance("SHA-256")
                var bytes = 0L
                var lastPercent = -1
                connection.inputStream.use { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            bytes += count
                            check(bytes <= asset.size) { "Файл ${asset.name} больше ожидаемого" }
                            sha.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            val percent = ((completed + bytes) * 100 / required).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                progress(completed + bytes, required)
                            }
                        }
                        check(bytes == asset.size && sha.digest().hex() == asset.sha) {
                            "Не совпала контрольная сумма или размер ${asset.name}"
                        }
                        output.fd.sync()
                    }
                }
            }
            check(partial.renameTo(File(dir, asset.name))) { "Не удалось сохранить ${asset.name}" }
            completed += asset.size
        }

        File(dir, "manifest.json").outputStream().use {
            it.write(model.json.encodeToByteArray())
            it.fd.sync()
        }
        if (activateAfter) activate(model)
        BASE_ASSET_NAMES.forEach { File(root, it).delete() }
        File(root, "position-matrix.fp16").delete()
    }

    private fun activate(model: Manifest) {
        val pointer = active.startWrite()
        try {
            pointer.write(model.revision.encodeToByteArray())
            active.finishWrite(pointer)
        } catch (e: Exception) {
            active.failWrite(pointer)
            throw e
        }
        check(installed()?.revision == model.revision) { "Не удалось активировать модель" }
    }

    private fun <T> request(url: String, read: (HttpURLConnection) -> T): T {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.useCaches = false
        connection.connectTimeout = 20_000
        connection.readTimeout = 60_000
        return try {
            check(connection.responseCode == 200) { "Hugging Face вернул HTTP ${connection.responseCode}" }
            read(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun digest(file: File): String {
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                sha.update(buffer, 0, count)
            }
        }
        return sha.digest().hex()
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private companion object {
        const val BASE = "https://huggingface.co/MichaaAI/sylla-600m-litert-g4/resolve"
        const val PORTABLE_BASE = "https://huggingface.co/MichaaAI/sylla-600m-litert-portable/resolve"
        const val MAX_ASSET_BYTES = 2L * 1024 * 1024 * 1024
        val REVISION = Regex("[0-9a-f]{40}")
        val SHA = Regex("[0-9a-f]{64}")
        val BASE_ASSET_NAMES = (0..3).map { "part-$it.tflite" }.toSet() + "vocab.json"
    }
}
