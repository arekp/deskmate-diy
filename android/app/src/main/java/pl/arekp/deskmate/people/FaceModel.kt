package pl.arekp.deskmate.people

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import androidx.camera.core.ImageProxy
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.tflite.java.TfLite
import org.tensorflow.lite.DataType
import org.tensorflow.lite.InterpreterApi
import pl.arekp.deskmate.Privacy
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal class FaceModel(context: Context, file: File) : AutoCloseable {
    private val engine: InterpreterApi
    private val side: Int
    val dimensions: Int
    val version: ByteArray

    init {
        require(file.length() in 8L..MAX_BYTES)
        version = file.inputStream().buffered().use { stream ->
            val digest = MessageDigest.getInstance("SHA-256")
            val block = ByteArray(8192)
            while (true) {
                val n = stream.read(block)
                if (n < 0) break
                digest.update(block, 0, n)
            }
            digest.digest()
        }
        check(!Privacy.active(context))
        Tasks.await(TfLite.initialize(context), 60, TimeUnit.SECONDS)
        check(!Privacy.active(context))
        engine = InterpreterApi.create(file, InterpreterApi.Options()
            .setRuntime(InterpreterApi.Options.TfLiteRuntime.FROM_SYSTEM_ONLY))
        try {
            require(engine.inputTensorCount == 1 && engine.outputTensorCount == 1)
            val input = engine.getInputTensor(0)
            val output = engine.getOutputTensor(0)
            require(input.dataType() == DataType.FLOAT32 && output.dataType() == DataType.FLOAT32)
            val shape = input.shape()
            side = shape[1]
            require(side in 96..224 && shape.contentEquals(intArrayOf(1, side, side, 3)))
            val out = output.shape()
            dimensions = out[1]
            require(dimensions in 64..1024 && out.contentEquals(intArrayOf(1, dimensions)))
        } catch (e: Exception) {
            engine.close()
            throw e
        }
    }

    fun embed(proxy: ImageProxy, box: Rect): FloatArray {
        val raw = proxy.toBitmap()
        val rotate = Matrix().apply { setRotate(proxy.imageInfo.rotationDegrees.toFloat()) }
        val upright = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, rotate, false)
        val crop = Bitmap.createBitmap(upright, box.left, box.top, box.width(), box.height())
        val scaled = Bitmap.createScaledBitmap(crop, side, side, true)
        val pixels = IntArray(side * side)
        try {
            scaled.getPixels(pixels, 0, side, 0, 0, side, side)
        } finally {
            listOf(scaled, crop, upright, raw).distinct().forEach { it.recycle() }
        }
        val rgb = ByteBuffer.allocateDirect(pixels.size * 12).order(ByteOrder.nativeOrder())
        for (pixel in pixels) {
            for (shift in 16 downTo 0 step 8) {
                rgb.putFloat(((pixel shr shift) and 255) / 127.5f - 1f)
            }
        }
        rgb.rewind()
        val output = arrayOf(FloatArray(dimensions))
        engine.run(rgb, output)
        return unitVector(output.single())
    }

    override fun close() = engine.close()

    companion object {
        const val MAX_BYTES = 32L * 1024 * 1024
    }
}
