package xyz.neodustry.yamusicrs

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.InputStream

internal class UltraModel(private val context: Context) {
    val directory = File(context.filesDir, "models/parakeet-ultra-g4")

    private val assets = mapOf(
        "encoder.tflite" to NeuralAsset(1_207_867_744, "bdef436552f9551dd292dc86dfae1954e92ba51917a618912de63fe29739fe61"),
        "mel.tflite" to NeuralAsset(1_167_760, "d9cab69a831d3a5691f60c97d0edb4fb2e77390cb2d3cdea95c56f3dbcca13af"),
        "decoder.tflite" to NeuralAsset(19_122_624, "9fd5f1f4f5d4bb67f08095926bed06e18f60a495a00aea95e118789979d96d1d"),
        "tokenizer.json" to NeuralAsset(1_159_960, "bd321b096832a3f270bd3b2a88823957920f1a5c5ada71114a26ea729d0cbe91"),
    )
    val bytes get() = assets.values.sumOf { it.bytes }

    fun installed() = assets.all { (name, asset) ->
        File(directory, name).let { it.isFile && it.length() == asset.bytes }
    }

    fun install(uri: Uri, progress: (Long) -> Unit) {
        val input = checkNotNull(context.contentResolver.openInputStream(uri)) { "Не удалось открыть пакет" }
        input.use { install(it, progress) }
    }

    fun download(progress: (Long) -> Unit) {
        downloadNeuralAsset(
            "https://huggingface.co/MichaaAI/parakeet-ultra-litert-g4/resolve/c5ec44548f5a72100b592085d997ad2eef310ed2/parakeet-ultra-g4.zip",
        ) { install(it, progress) }
    }

    private fun install(input: InputStream, progress: (Long) -> Unit) {
        check(tensorG4Supported) { "Эта сборка рассчитана на Tensor G4" }
        if (installed()) return
        val partial = File(directory.parentFile, "${directory.name}.import")
        check(partial.deleteRecursively() && partial.mkdirs()) { "Не удалось создать каталог импорта" }
        try {
            unpackNeuralArchive(input, partial, assets, progress)
            check(directory.deleteRecursively() && partial.renameTo(directory)) { "Не удалось сохранить модель" }
        } finally {
            partial.deleteRecursively()
        }
    }

    fun delete() {
        check(directory.deleteRecursively()) { "Не удалось удалить Parakeet Ultra" }
    }
}
