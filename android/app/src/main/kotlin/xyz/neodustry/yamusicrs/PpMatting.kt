package xyz.neodustry.yamusicrs

import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import java.io.File

internal class PpMatting(directory: File, environment: Environment) : AutoCloseable {
    private val models = mutableListOf<CompiledModel>()

    init {
        try {
            for (file in listOf("144-stem", "512-backbone-rest", "512-coarse", "512-fine")) {
                models += CompiledModel.create(
                    File(directory, "$file-g4.tflite").path, NeuralAccelerator.Tpu.liteRtOptions(), environment,
                )
            }
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    fun alpha(image: FloatArray): FloatArray {
        val f2 = FloatArray(32 * 256 * 256)
        val f4 = FloatArray(64 * 128 * 128)
        val tile = FloatArray(TILE * TILE * 3)
        for (y in 0 until SIZE step STEP) {
            for (x in 0 until SIZE step STEP) {
                val top = (y - HALO).coerceIn(0, SIZE - TILE)
                val left = (x - HALO).coerceIn(0, SIZE - TILE)
                for (row in 0 until TILE) {
                    val offset = ((top + row) * SIZE + left) * 3
                    image.copyInto(tile, row * TILE * 3, offset, offset + TILE * 3)
                }
                val (first, second) = models[0].infer(tile)
                copyCenter(first, f2, 32, 2, x, y, left, top)
                copyCenter(second, f4, 64, 4, x, y, left, top)
            }
        }
        val (f8, f16, f32) = models[1].infer(f4)
        val coarse = models[2].infer(f4, f8, f16, f32).single()
        return models[3].infer(image, f2, f4, coarse).single()
    }

    private fun copyCenter(
        tile: FloatArray, output: FloatArray, channels: Int, scale: Int,
        x: Int, y: Int, left: Int, top: Int,
    ) {
        val inputSide = TILE / scale
        val outputSide = SIZE / scale
        val width = STEP / scale
        for (channel in 0 until channels) {
            for (row in 0 until width) {
                val src = (channel * inputSide + (y - top) / scale + row) * inputSide + (x - left) / scale
                val dest = (channel * outputSide + y / scale + row) * outputSide + x / scale
                tile.copyInto(output, dest, src, src + width)
            }
        }
    }

    override fun close() = models.asReversed().forEach { it.close() }

    companion object {
        const val SIZE = 512
        private const val STEP = 128
        private const val HALO = 8
        private const val TILE = STEP + HALO * 2
    }
}
