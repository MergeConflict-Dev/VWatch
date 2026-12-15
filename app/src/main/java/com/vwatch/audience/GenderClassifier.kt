package com.vwatch.audience

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import java.nio.FloatBuffer

/**
 * Perceived-gender estimate for one face crop, run on the phone.
 *
 * The model (assets/gender.onnx) is a small MobileNetV3 trained on FairFace
 * (Karkkainen & Joo, WACV 2021, CC BY 4.0) by tools/gender/train.py. It takes an
 * upright RGB face crop, [SIZE] x [SIZE], channel-first, values 0..1, and returns
 * the probability that the face is perceived as male. Nothing is stored: the crop
 * exists only for the duration of the call.
 *
 * Use from one thread (the analysis thread).
 */
class GenderClassifier(context: Context) : Closeable {

    // ONNX Runtime's own usage reporting is switched off: the VWatch server is the only place data goes.
    private val env = OrtEnvironment.getEnvironment().apply { runCatching { setTelemetry(false) } }
    private val session: OrtSession = env.createSession(
        context.assets.open(MODEL).use { it.readBytes() },
        OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        },
    )
    private val shape = longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())

    /** Reusable crop buffer for [ImageMath.cropRgb]. */
    val input = FloatArray(3 * SIZE * SIZE)

    /** Time of one run, measured at load on a grey crop: the first run is slow, so it is done here, not on a face. */
    val inferenceMs: Long

    init {
        input.fill(0.5f)
        maleProb()
        val t = SystemClock.elapsedRealtime()
        maleProb()
        inferenceMs = SystemClock.elapsedRealtime() - t
        Log.i("VWatch", "gender model ready, ${inferenceMs} ms per face")
    }

    /** P(perceived male) for the crop currently in [input]. */
    fun maleProb(): Float {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), shape).use { tensor ->
            session.run(mapOf(INPUT to tensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val v = result[0].value
                return when (v) {
                    is FloatArray -> v[0]
                    is Array<*> -> (v[0] as FloatArray)[0]
                    else -> error("unexpected model output ${v?.javaClass}")
                }
            }
        }
    }

    override fun close() = session.close()

    companion object {
        const val MODEL = "gender.onnx"
        const val INPUT = "image"
        /** Crop size the model was trained on. */
        const val SIZE = 96
        /** Crop side = face box side x this: FairFace crops carry a 25% margin each side. */
        const val CROP_MARGIN = 1.5f
    }
}
