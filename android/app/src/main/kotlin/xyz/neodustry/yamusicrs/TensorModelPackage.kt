package xyz.neodustry.yamusicrs

import android.content.Context
import android.net.Uri
import com.google.ai.edge.litert.CompiledModel
import java.io.File
import java.io.InputStream
import org.json.JSONObject

internal class TensorModelPackage(
    private val context: Context,
    name: String,
    manifest: String,
    private val url: String,
) {
    val directory = File(context.filesDir, "models/$name")
    private val assets = context.assets.open(manifest).bufferedReader().use {
        val json = JSONObject(it.readText())
        json.keys().asSequence().associateWith { key ->
            val file = json.getJSONObject(key)
            NeuralAsset(file.getLong("bytes"), file.getString("sha256"))
        }
    }
    val bytes get() = assets.values.sumOf { it.bytes }
    fun installed() = assets.all { (key, asset) ->
        File(directory, key).let { it.isFile && it.length() == asset.bytes }
    }

    @Synchronized
    fun install(uri: Uri?, progress: (Long) -> Unit) {
        check(tensorG4Supported) { "Эта сборка рассчитана на Tensor G4" }
        if (installed()) return
        if (uri == null) downloadNeuralAsset(url) { unpack(it, progress) }
        else checkNotNull(context.contentResolver.openInputStream(uri)) {
            "Не удалось открыть ZIP модели"
        }.use { unpack(it, progress) }
    }

    private fun unpack(input: InputStream, progress: (Long) -> Unit) {
        val partial = File(directory.parentFile, "${directory.name}.import")
        check(partial.deleteRecursively() && partial.mkdirs()) { "Не удалось создать каталог импорта" }
        try {
            unpackNeuralArchive(input, partial, assets, progress)
            check(directory.deleteRecursively() && partial.renameTo(directory)) { "Не удалось сохранить модель" }
        } finally {
            partial.deleteRecursively()
        }
    }

    @Synchronized
    fun delete() {
        check(directory.deleteRecursively()) { "Не удалось удалить сборку" }
    }
}

internal fun CompiledModel.infer(vararg arguments: FloatArray): List<FloatArray> {
    val inputs = createInputBuffers()
    try {
        check(inputs.size == arguments.size)
        inputs.zip(arguments).forEach { (buffer, argument) -> buffer.writeFloat(argument) }
        val outputs = run(inputs)
        try {
            return outputs.map { it.readFloat() }
        } finally {
            outputs.forEach { it.close() }
        }
    } finally {
        inputs.forEach { it.close() }
    }
}
