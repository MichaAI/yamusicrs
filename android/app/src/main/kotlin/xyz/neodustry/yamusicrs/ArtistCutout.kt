package xyz.neodustry.yamusicrs

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.AtomicFile
import android.util.LruCache
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import java.io.File
import java.security.MessageDigest
import kotlin.math.roundToInt
import android.os.Process
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class NeuralPortrait(val key: String, val name: String, val accelerator: NeuralAccelerator, val model: NeuralVariant = NeuralVariant.Modnet)

/** MODNet photographic, compiled ahead of time for Tensor G4. */
internal class ArtistCutout(private val context: Context) {
    private val portraitsDir = File(context.filesDir, "modnet-portraits")
    private val index = context.getSharedPreferences("modnet-portraits", Context.MODE_PRIVATE)
    val portraits = MutableStateFlow(index.all.mapNotNull { (key, value) ->
        runCatching {
            val row = JSONObject(value as String)
            NeuralPortrait(key, row.getString("name"), NeuralAccelerator.valueOf(row.getString("accelerator")),
                row.optString("model").let { name -> NeuralVariant.entries.find { it.name == name } ?: NeuralVariant.Modnet })
        }.getOrNull()?.takeIf { photoFile(key).isFile }
    })
    private val tpuWeights = NeuralModelFile(
        File(context.filesDir, "models/modnet-photographic-g4/artist-portrait-g4.tflite"),
        15_382_176L,
        "fb96e24211cee7bef073bae1df3ef5b9338aa4dd395730261eb56fa888bcf7f7",
        "https://huggingface.co/MichaaAI/modnet-photographic-litert-g4/resolve/f7446b380c0ba817ffdfaa2d3aadebb91d604077/artist-portrait-g4.tflite",
    )

    private val portableWeights = NeuralModelFile(
        File(context.filesDir, "models/modnet-photographic/modnet-photographic-portable.tflite"),
        PORTABLE_SIZE,
        "1c3ce1e48b550b198a177fb567af32ded4ec330b5c78f4afc4897260231cd7fa",
        "https://huggingface.co/MichaaAI/modnet-photographic-litert-g4/resolve/54ce5f8e33a7249be6cbf7e2c670de8b9446e61d/modnet-photographic-portable.tflite",
    )

    fun weights(accelerator: NeuralAccelerator): NeuralModelFile =
        if (accelerator == NeuralAccelerator.Tpu) tpuWeights else portableWeights

    private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }
    private val environment by lazy {
        Environment.create(mapOf(
            Environment.Option.DispatchLibraryDir to context.applicationInfo.nativeLibraryDir
        ))
    }
    val ppWeights = TensorModelPackage(
        context, "pp-matting-v2-g4", "portrait-g4-assets.json",
        "https://huggingface.co/MichaaAI/pp-matting-v2-litert-g4/resolve/cbc0e27d3adefb8ff03b6d0828423fe1f456d483/pp-matting-v2-g4.zip",
    )
    private var ppModel: PpMatting? = null

    @Synchronized
    fun deletePpMatting() {
        ppModel?.close()
        ppModel = null
        ppWeights.delete()
        cache.evictAll()
    }

    private var loaded: Pair<NeuralAccelerator, CompiledModel>? = null

    @Synchronized
    fun delete(accelerator: NeuralAccelerator) {
        val file = weights(accelerator)
        loaded?.takeIf { weights(it.first) === file }?.let {
            loaded = null
            it.second.close()
        }
        file.delete()
        cache.evictAll()
    }

    private val worker by lazy {
        Executors.newSingleThreadExecutor { task ->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                    .onFailure { android.util.Log.w("ArtistCutout", "Unable to lower inference priority", it) }
                task.run()
            }, "portrait-inference")
        }.asCoroutineDispatcher()
    }

    suspend fun render(artistId: String, name: String, url: String, image: Bitmap, accelerator: NeuralAccelerator, model: NeuralVariant): Bitmap =
        withContext(worker) { process(artistId, name, url, image, accelerator, model) }

    suspend fun deletePortrait(key: String) = withContext(worker) {
        if (portraits.value.none { it.key == key }) return@withContext
        val file = photoFile(key)
        check(!file.exists() || file.delete()) { "Не удалось удалить портрет" }
        cache.remove(key)
        index.edit().remove(key).apply()
        portraits.value = portraits.value.filterNot { it.key == key }
    }

    private fun photoFile(key: String) = File(portraitsDir, "$key.png")

    @Synchronized
    private fun process(artistId: String, name: String, url: String, image: Bitmap, accelerator: NeuralAccelerator, model: NeuralVariant): Bitmap {
        val pp = model == NeuralVariant.PpMatting
        val cacheSource = if (pp) model.name else accelerator.name
        val key = MessageDigest.getInstance("SHA-256")
            .digest("$cacheSource\n$artistId\n$url".toByteArray()).joinToString("") { "%02x".format(it) }
        cache.get(key)?.let { return it }
        if (photoFile(key).isFile) BitmapFactory.decodeFile(photoFile(key).path)?.let {
            cache.put(key, it)
            return it
        }
        if (model.unavailableReason(accelerator) != null ||
            !(if (pp) ppWeights.installed() else weights(accelerator).installed())) return image
        val result = try {
            if (pp) {
                val runner = ppModel ?: PpMatting(ppWeights.directory, environment).also { ppModel = it }
                cutout(image, PpMatting.SIZE, runner::alpha)
            } else {
                val runner = load(accelerator)
                cutout(image, SIZE) { runner.infer(it).single() }
            }
        } catch (e: Exception) {
            android.util.Log.w("ArtistCutout", "Portrait matting failed on " + accelerator.title, e)
            image
        }
        // A failed inference must be retriable, and original covers already have their own cache.
        if (result !== image) {
            cache.put(key, result)
            runCatching { savePortrait(key, name, accelerator, model, result) }
                .onFailure { android.util.Log.w("ArtistCutout", "Unable to save portrait", it) }
        }
        return result
    }

    private fun savePortrait(key: String, name: String, accelerator: NeuralAccelerator, model: NeuralVariant, bitmap: Bitmap) {
        check(portraitsDir.isDirectory || portraitsDir.mkdirs())
        val file = AtomicFile(photoFile(key))
        val output = file.startWrite()
        try {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
        val row = JSONObject().put("name", name).put("accelerator", accelerator.name).put("model", model.name)
        index.edit().putString(key, row.toString()).apply()
        portraits.value = portraits.value.filterNot { it.key == key } + NeuralPortrait(key, name, accelerator, model)
    }

    private fun load(accelerator: NeuralAccelerator): CompiledModel {
        loaded?.let { (active, model) ->
            if (active == accelerator) return model
            model.close()
            loaded = null
        }
        return CompiledModel.create(weights(accelerator).file.path, accelerator.liteRtOptions(), environment).also {
            loaded = accelerator to it
        }
    }

    private fun cutout(image: Bitmap, size: Int, matte: (FloatArray) -> FloatArray): Bitmap {
        val resize = size.toFloat() / maxOf(image.width, image.height)
        val width = (image.width * resize).roundToInt().coerceIn(1, size)
        val height = (image.height * resize).roundToInt().coerceIn(1, size)
        val xOffset = (size - width) / 2
        val yOffset = (size - height) / 2
        val scaled = Bitmap.createScaledBitmap(image, width, height, true)
        val pixels = IntArray(width * height)
        scaled.getPixels(pixels, 0, width, 0, 0, width, height)
        val rgb = FloatArray(size * size * 3)
        for ((i, pixel) in pixels.withIndex()) {
            val offset = ((i / width + yOffset) * size + i % width + xOffset) * 3
            rgb[offset] = (Color.red(pixel) - 127.5f) / 127.5f
            rgb[offset + 1] = (Color.green(pixel) - 127.5f) / 127.5f
            rgb[offset + 2] = (Color.blue(pixel) - 127.5f) / 127.5f
        }
        val alpha = matte(rgb)
        check(alpha.size >= size * size)
        var foreground = 0
        var left = width
        var top = height
        var right = 0
        var bottom = 0
        for (i in pixels.indices) {
            val x = i % width
            val y = i / width
            val opacity = alpha[(y + yOffset) * size + x + xOffset]
            check(opacity.isFinite()) { "Некорректная маска портрета" }
            if (opacity >= 0.5f) {
                foreground++
                left = minOf(left, x)
                top = minOf(top, y)
                right = maxOf(right, x + 1)
                bottom = maxOf(bottom, y + 1)
            }
            pixels[i] = (opacity.coerceIn(0f, 1f) * 255).roundToInt() shl 24
        }
        // Artist avatars can be band logos or artwork with no people.
        if (foreground < (pixels.size / 50).coerceAtLeast(1)) return image
        // A small margin retains soft edges while removing empty space from the original photo.
        val margin = (maxOf(right - left, bottom - top) * 0.04f).roundToInt().coerceAtLeast(2)
        val maskBounds = android.graphics.Rect(
            (left - margin).coerceAtLeast(0), (top - margin).coerceAtLeast(0),
            (right + margin).coerceAtMost(width), (bottom + margin).coerceAtMost(height),
        )
        val photoBounds = android.graphics.Rect(
            maskBounds.left * image.width / width, maskBounds.top * image.height / height,
            (maskBounds.right * image.width + width - 1) / width,
            (maskBounds.bottom * image.height + height - 1) / height,
        )
        val mask = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        val scale = minOf(1f, 768f / maxOf(photoBounds.width(), photoBounds.height()))
        val result = Bitmap.createBitmap(
            (photoBounds.width() * scale).roundToInt().coerceAtLeast(1),
            (photoBounds.height() * scale).roundToInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        val canvas = android.graphics.Canvas(result)
        val bounds = android.graphics.Rect(0, 0, result.width, result.height)
        val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(image, photoBounds, bounds, paint)
        paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
        canvas.drawBitmap(mask, maskBounds, bounds, paint)
        return result
    }

    private companion object {
        const val SIZE = 256
        const val PORTABLE_SIZE = 26124144L
    }
}
