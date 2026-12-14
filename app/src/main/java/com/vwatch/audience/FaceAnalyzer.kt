package com.vwatch.audience

import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.nio.ByteBuffer
import java.util.concurrent.Executor

/**
 * Runs ML Kit face detection on camera frames, throttled to [Config.TARGET_FPS].
 * Frames are processed in memory and released immediately: nothing is saved.
 */
class FaceAnalyzer(
    private val executor: Executor,
    private val onResult: (FrameResult) -> Unit,
) : ImageAnalysis.Analyzer {

    private val detector: FaceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
            .setMinFaceSize(Config.MIN_FACE_SIZE)
            .enableTracking()
            .build()
    )

    private val minIntervalMs = 1000L / Config.TARGET_FPS
    private var lastProcessedMs = 0L

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(image: ImageProxy) {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed - lastProcessedMs < minIntervalMs) {
            image.close()
            return
        }
        lastProcessedMs = nowElapsed

        val media = image.image
        if (media == null) {
            image.close()
            return
        }
        val rotation = image.imageInfo.rotationDegrees
        val wallClock = System.currentTimeMillis()
        val start = SystemClock.elapsedRealtime()

        detector.process(InputImage.fromMediaImage(media, rotation))
            .addOnCompleteListener(executor) { task ->
                try {
                    if (!task.isSuccessful) {
                        Log.w(TAG, "Face detection failed", task.exception)
                        return@addOnCompleteListener
                    }
                    val inferenceMs = SystemClock.elapsedRealtime() - start
                    val plane = image.planes[0]
                    val luma = YPlane(plane.buffer, plane.rowStride, plane.pixelStride, image.width, image.height)
                    val upright = rotation % 180 == 0
                    val uw = if (upright) image.width else image.height
                    val uh = if (upright) image.height else image.width

                    val faces = task.result.map { f ->
                        val b = f.boundingBox
                        val r = ImageMath.uprightRectToBuffer(
                            b.left, b.top, b.right, b.bottom, rotation, image.width, image.height
                        )
                        FaceObs(
                            trackingId = f.trackingId,
                            left = b.left.toFloat(),
                            top = b.top.toFloat(),
                            right = b.right.toFloat(),
                            bottom = b.bottom.toFloat(),
                            yaw = f.headEulerAngleY,
                            pitch = f.headEulerAngleX,
                            roll = f.headEulerAngleZ,
                            smile = f.smilingProbability,
                            sharpness = ImageMath.laplacianVariance(luma, r[0], r[1], r[2], r[3]),
                        )
                    }
                    onResult(
                        FrameResult(
                            timestampMs = wallClock,
                            imageWidth = uw,
                            imageHeight = uh,
                            rotationDegrees = rotation,
                            faces = faces,
                            inferenceMs = inferenceMs,
                            meanLuma = ImageMath.meanLuma(luma),
                        )
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Frame processing error", e)
                } finally {
                    image.close()
                }
            }
    }

    fun close() = detector.close()

    /** Zero-copy view of the camera's Y plane. Valid only until the frame is closed. */
    private class YPlane(
        private val buf: ByteBuffer,
        private val rowStride: Int,
        private val pixelStride: Int,
        override val width: Int,
        override val height: Int,
    ) : LumaSource {
        override fun at(x: Int, y: Int): Int = buf.get(y * rowStride + x * pixelStride).toInt() and 0xFF
    }

    private companion object {
        const val TAG = "FaceAnalyzer"
    }
}
