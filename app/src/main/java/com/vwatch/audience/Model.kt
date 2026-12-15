package com.vwatch.audience

/**
 * One detected face in one frame. Coordinates are in the upright image
 * (after rotation), in pixels. Nothing here can identify a person.
 */
data class FaceObs(
    val trackingId: Int?,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    /** Head turn left/right in degrees; 0 = facing the camera. */
    val yaw: Float,
    /** Head tilt up/down in degrees; 0 = facing the camera. */
    val pitch: Float,
    val roll: Float,
    /** 0..1, or null when ML Kit could not classify (usually a side-on face). */
    val smile: Float?,
    /** Variance of the Laplacian on the face's luma. Higher = sharper; low values mean motion blur. */
    val sharpness: Double,
    /** P(perceived male) from the on-phone model, or null when the face was not classified this frame. */
    val maleProb: Float? = null,
    /** P(each of [Config.AGE_BANDS]) from the same model run, or null when not classified this frame. */
    val ageProbs: FloatArray? = null,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/** Result of analysing one camera frame. */
data class FrameResult(
    /** Wall-clock time, ms. */
    val timestampMs: Long,
    /** Upright image size in pixels. */
    val imageWidth: Int,
    val imageHeight: Int,
    val rotationDegrees: Int,
    val faces: List<FaceObs>,
    val inferenceMs: Long,
    /** Mean brightness of the frame, 0..255. Tracks low-light conditions. */
    val meanLuma: Double,
) {
    /** Face width as a fraction of the image's longer side: independent of phone rotation. */
    fun widthFraction(face: FaceObs): Float =
        face.width / maxOf(imageWidth, imageHeight).toFloat()
}
