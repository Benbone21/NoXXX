package com.noxxx.guard.vision

import android.content.Context
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter

/**
 * Catches explicit drawings (hentai, manga scans, black-and-white included), which NudeNet misses
 * because it was trained on photos. Uses the GantMan nsfw_model MobileNetV2 classifier (MIT), but
 * only its "drawn explicit" score: its photo scores flagged ordinary photos of people, which is why it
 * was replaced as the main model. Strict only. Not thread-safe: use from one thread.
 */
class DrawingClassifier(context: Context) : Closeable {
    private val interpreter = Interpreter(loadModel(context), Interpreter.Options().setNumThreads(2))

    /** Square input side, 224. */
    val side: Int
    private val floatInput: Boolean
    private val input: ByteBuffer
    private val output: Array<FloatArray>

    init {
        val t = interpreter.getInputTensor(0)
        side = t.shape()[1] // [1, 224, 224, 3]
        floatInput = t.dataType() == DataType.FLOAT32
        input = ByteBuffer.allocateDirect(side * side * 3 * if (floatInput) 4 else 1).order(ByteOrder.nativeOrder())
        output = arrayOf(FloatArray(interpreter.getOutputTensor(0).shape().last()))
    }

    /** [pixels] is ARGB, exactly side * side. Returns the class scores (see [DrawnExplicit]). */
    fun classify(pixels: IntArray): FloatArray {
        input.rewind()
        for (px in pixels) {
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            if (floatInput) {
                input.putFloat(r / 255f); input.putFloat(g / 255f); input.putFloat(b / 255f)
            } else {
                input.put(r.toByte()); input.put(g.toByte()); input.put(b.toByte())
            }
        }
        input.rewind()
        interpreter.run(input, output)
        return output[0].copyOf()
    }

    override fun close() = interpreter.close()

    private companion object {
        const val MODEL = "nsfw_mobilenet_v2.tflite"

        fun loadModel(context: Context): MappedByteBuffer =
            context.assets.openFd(MODEL).use { fd ->
                FileInputStream(fd.fileDescriptor).use { stream ->
                    stream.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
    }
}

/** The rule for drawn explicit content. Pure, so it is unit-tested without the model. */
object DrawnExplicit {
    // Class order of the model's class_labels.txt.
    const val DRAWING = 0
    const val HENTAI = 1
    const val NEUTRAL = 2
    const val PORN = 3
    const val SEXY = 4

    /** Strict only. High on purpose: anime and comics are everywhere and must not be blocked. */
    const val THRESHOLD = 0.80f

    fun score(p: FloatArray) = p.getOrElse(HENTAI) { 0f }

    /**
     * Flags only when "drawn explicit" is high and is the model's top answer. A photo that scores
     * highest as "porn" is left to NudeNet, so the photo scores that caused false alarms never count.
     */
    fun isFlagged(p: FloatArray): Boolean {
        val h = score(p)
        return h >= THRESHOLD && p.indices.all { it == HENTAI || p[it] < h }
    }
}
