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
import kotlin.math.abs

/**
 * Runs ML Kit face detection on camera frames, throttled to [Config.TARGET_FPS].
 * Frames are processed in memory and released immediately: nothing is saved.
 */
class FaceAnalyzer(
    private val executor: Executor,
    private val onResult: (FrameResult) -> Unit,
    /** The gender model, or null when it is unavailable. Called on the analysis thread. */
    private val gender: () -> GenderClassifier? = { null },
    /** Whether the person with this ML Kit ID still needs gender readings. */
    private val wantsGender: (Int) -> Boolean = { false },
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
                    val planes = image.planes
                    val luma = YuvPlanes(
                        planes[0].buffer, planes[0].rowStride, planes[0].pixelStride,
                        planes[1].buffer, planes[2].buffer, planes[1].rowStride, planes[1].pixelStride,
                        image.width, image.height,
                    )
                    val classifier = gender()
                    var classified = 0
                    val upright = rotation % 180 == 0
                    val uw = if (upright) image.width else image.height
                    val uh = if (upright) image.height else image.width

                    val faces = task.result.map { f ->
                        val b = f.boundingBox
                        val r = ImageMath.uprightRectToBuffer(
                            b.left, b.top, b.right, b.bottom, rotation, image.width, image.height
                        )
                        val sharpness = ImageMath.laplacianVariance(luma, r[0], r[1], r[2], r[3])
                        val id = f.trackingId
                        val w = b.width().toFloat()
                        val maleProb = if (
                            classifier != null && id != null && classified < Config.GENDER_MAX_PER_FRAME &&
                            w >= Config.GENDER_MIN_FACE_PX && sharpness >= Config.GENDER_MIN_SHARPNESS &&
                            abs(f.headEulerAngleY) <= Config.GENDER_MAX_ANGLE_DEG &&
                            abs(f.headEulerAngleX) <= Config.GENDER_MAX_ANGLE_DEG &&
                            wantsGender(id)
                        ) {
                            classified++
                            ImageMath.cropRgb(
                                luma, b.exactCenterX(), b.exactCenterY(),
                                maxOf(w, b.height().toFloat()) * GenderClassifier.CROP_MARGIN,
                                rotation, GenderClassifier.SIZE, classifier.input,
                            )
                            runCatching { classifier.maleProb() }
                                .onFailure { Log.w(TAG, "Gender model failed", it) }.getOrNull()
                        } else null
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
                            sharpness = sharpness,
                            maleProb = maleProb,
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

    /** Zero-copy view of the camera's YUV planes. Valid only until the frame is closed. */
    private class YuvPlanes(
        private val y: ByteBuffer,
        private val yRowStride: Int,
        private val yPixelStride: Int,
        private val u: ByteBuffer,
        private val v: ByteBuffer,
        private val cRowStride: Int,
        private val cPixelStride: Int,
        override val width: Int,
        override val height: Int,
    ) : YuvSource {
        override fun at(x: Int, y: Int): Int = this.y.get(y * yRowStride + x * yPixelStride).toInt() and 0xFF
        override fun u(x: Int, y: Int): Int = u.get((y / 2) * cRowStride + (x / 2) * cPixelStride).toInt() and 0xFF
        override fun v(x: Int, y: Int): Int = v.get((y / 2) * cRowStride + (x / 2) * cPixelStride).toInt() and 0xFF
    }

    private companion object {
        const val TAG = "FaceAnalyzer"
    }
}
