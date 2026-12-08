package xyz.neodustry.yamusicrs

import android.content.Context
import android.util.Log
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/** Runs all windows through one AOT stage before opening the next stage. */
internal class SyllaRunner(context: Context) {
    private val environment = Environment.create(
        mapOf(Environment.Option.DispatchLibraryDir to context.applicationInfo.nativeLibraryDir)
    )

    @Synchronized
    fun run(modelDir: String, features: ByteArray, progress: (UInt) -> Unit = {}): ByteArray {
        require(features.isNotEmpty() && features.size % (FRAMES * FEATURES * Float.SIZE_BYTES) == 0)
        val windows = features.size / (FRAMES * FEATURES * Float.SIZE_BYTES)
        val dir = File(modelDir)
        val manifest = SyllaModels.Manifest(File(dir, "manifest.json").readText())
        val batchSize = manifest.batchSize
        val batchCount = (windows + batchSize - 1) / batchSize
        val packed = ByteBuffer.wrap(features).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        var hidden = Array(batchCount) {
            val batch = FloatArray(batchSize * FRAMES * FEATURES)
            packed.get(batch, 0, minOf(packed.remaining(), batch.size))
            batch
        }
        val reason = manifest.variant.unavailableReason(manifest.accelerator)
        check(reason == null) { reason.orEmpty() }
        val weights = if (manifest.accelerator == NeuralAccelerator.Tpu) {
            loadMatrix(File(dir, "position-matrix.fp16"))
        } else null
        val gpuWeights = if (manifest.accelerator == NeuralAccelerator.Gpu) {
            loadGpuMatrix(File(dir, "position-matrix.fp32"))
        } else null

        progress(5u)
        for (part in 0..3) {
            val options = manifest.accelerator.liteRtOptions()
            val started = System.nanoTime()
            CompiledModel.create(File(dir, "part-$part.tflite").path, options, environment).use { model ->
                val inputs = model.createInputBuffers()
                try {
                    check(inputs.size == if (weights == null && gpuWeights == null) 1 else 2) { "Sylla part $part: incompatible inputs" }
                    val outputs = model.createOutputBuffers()
                    try {
                        check(outputs.size == 1) { "Sylla part $part: expected one output" }
                        if (weights != null) inputs[1].writeInt16(weights)
                        if (gpuWeights != null) inputs[1].writeFloat(gpuWeights)
                        var inferenceNanos = 0L
                        val outputSize = batchSize * FRAMES * if (part == 3) VOCABULARY else HIDDEN
                        for (i in hidden.indices) {
                            inputs[0].writeFloat(hidden[i])
                            model.run(inputs, outputs)
                            inferenceNanos += model.lastNativeInferenceDurationNanoseconds
                            progress((5 + (part * batchCount + i + 1) * 90 / (4 * batchCount)).toUInt())
                            hidden[i] = outputs[0].readFloat().also {
                                check(it.size == outputSize) { "Sylla part $part: got ${it.size} output values, expected $outputSize" }
                            }
                        }
                        Log.i("Sylla", "Part $part: $windows windows in $batchCount batches of $batchSize, inference ${inferenceNanos / 1_000_000} ms, total ${(System.nanoTime() - started) / 1_000_000} ms")
                    } finally {
                        outputs.forEach { it.close() }
                    }
                } finally {
                    inputs.forEach { it.close() }
                }
            }
        }

        val logits = ByteBuffer.allocate(windows * FRAMES * VOCABULARY * Float.SIZE_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
        val output = logits.asFloatBuffer()
        hidden.forEach { output.put(it, 0, minOf(output.remaining(), it.size)) }
        return logits.array()
    }

    private fun loadMatrix(file: File): ShortArray {
        require(file.isFile && file.length() == MATRIX_FILE_BYTES) { "Sylla position matrix is missing or incomplete" }
        val matrix = ShortArray(MATRIX_VALUES)
        val bytes = ByteArray(128 * 1024)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        FileInputStream(file).use { stream ->
            var offset = 0
            while (offset < matrix.size) {
                val count = minOf(buffer.capacity(), matrix.size - offset)
                val byteCount = count * Short.SIZE_BYTES
                var read = 0
                while (read < byteCount) {
                    val n = stream.read(bytes, read, byteCount - read)
                    check(n > 0) { "Unexpected end of Sylla position matrix" }
                    read += n
                }
                buffer.rewind()
                buffer.get(matrix, offset, count)
                offset += count
            }
        }
        return matrix
    }

    private fun loadGpuMatrix(file: File): FloatArray {
        require(file.isFile && file.length() == GPU_MATRIX_FILE_BYTES) { "Sylla GPU position matrix is missing or incomplete" }
        val values = FloatArray(MATRIX_VALUES)
        FileInputStream(file).channel.use { channel ->
            channel.map(FileChannel.MapMode.READ_ONLY, 0, MATRIX_VALUES.toLong() * Float.SIZE_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(values)
        }
        return values
    }

    private companion object {
        const val FRAMES = 599
        const val FEATURES = 160
        const val HIDDEN = 1024
        const val VOCABULARY = 921
        const val MATRIX_VALUES = FRAMES * 73 * FRAMES
        const val MATRIX_FILE_BYTES = 52_384_960L
        const val GPU_MATRIX_FILE_BYTES = 104_769_920L
    }
}
