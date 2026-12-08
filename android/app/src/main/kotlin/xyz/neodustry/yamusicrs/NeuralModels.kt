package xyz.neodustry.yamusicrs

import android.os.Build
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import java.io.File
import java.io.InputStream

internal val tensorG4Supported: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        Build.SOC_MODEL.equals("Tensor G4", ignoreCase = true)

internal enum class NeuralAccelerator(val title: String) {
    Cpu("CPU"),
    Gpu("GPU"),
    Tpu("TPU"),
}

internal enum class NeuralVariant(val title: String, val accelerators: Set<NeuralAccelerator>) {
    GigaCtc("GigaAM-v4 CTC E2E", setOf(NeuralAccelerator.Tpu, NeuralAccelerator.Cpu)),
    SyllaSingle("Sylla · одно окно", setOf(NeuralAccelerator.Tpu)),
    SyllaBatch("Sylla · четыре окна", setOf(NeuralAccelerator.Tpu)),
    SyllaCpu("Sylla · INT8", setOf(NeuralAccelerator.Cpu)),
    SyllaGpu("Sylla · FP32 для GPU", setOf(NeuralAccelerator.Gpu)),
    Modnet("MODNet · портреты", NeuralAccelerator.entries.toSet()),
    PpMatting("PP-MattingV2", setOf(NeuralAccelerator.Tpu)),
    Echora("Echora Kara", setOf(NeuralAccelerator.Tpu));

    fun unavailableReason(accelerator: NeuralAccelerator): String? = when {
        accelerator == NeuralAccelerator.Tpu && !tensorG4Supported -> "Сборка TPU доступна только на Tensor G4"
        accelerator !in accelerators -> "Для этой модели нет сборки под " + accelerator.title
        else -> null
    }
}

internal data class NeuralBuildFiles(val bytes: Long, val installed: Boolean)

internal fun NeuralAccelerator.liteRtOptions(): CompiledModel.Options {
    val target = when (this) {
        NeuralAccelerator.Cpu -> Accelerator.CPU
        NeuralAccelerator.Gpu -> Accelerator.GPU
        NeuralAccelerator.Tpu -> Accelerator.NPU
    }
    val options = CompiledModel.Options(target)
    return if (this == NeuralAccelerator.Cpu) {
        options.apply { cpuOptions = CompiledModel.CpuOptions(numThreads = 4) }
    } else {
        options.disableAutoFallbackToCpu()
    }
}

internal class NeuralModelFile(
    val file: File,
    val size: Long,
    private val sha256: String,
    private val url: String,
) {
    fun installed(): Boolean = file.isFile && file.length() == size

    fun buildFiles() = NeuralBuildFiles(size, installed())

    @Synchronized
    fun delete() {
        check(!file.exists() || file.delete()) { "Не удалось удалить файл модели" }
    }

    @Synchronized
    fun download(progress: (Long) -> Unit) {
        if (installed()) return
        val directory = checkNotNull(file.parentFile)
        check(directory.isDirectory || directory.mkdirs()) { "Не удалось создать каталог модели" }
        val partial = File(directory, file.name + ".download")
        try {
            var reported = -1L
            downloadNeuralAsset(url) { input ->
                copyNeuralAsset(input, partial, NeuralAsset(size, sha256)) { bytes ->
                    val percent = bytes * 100 / size
                    if (percent != reported) {
                        reported = percent
                        progress(bytes)
                    }
                }
            }
            check(partial.renameTo(file)) { "Не удалось сохранить модель" }
        } finally {
            partial.delete()
        }
    }

    @Synchronized
    fun importZip(input: InputStream, progress: (Long) -> Unit) {
        val partial = File(file.parentFile, "${file.name}.import")
        check(partial.deleteRecursively() && partial.mkdirs()) { "Не удалось создать каталог импорта" }
        try {
            unpackNeuralArchive(input, partial, mapOf(file.name to NeuralAsset(size, sha256)), progress)
            check(File(partial, file.name).renameTo(file)) { "Не удалось сохранить модель" }
        } finally {
            partial.deleteRecursively()
        }
    }
}
