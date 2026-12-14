package com.vwatch.audience

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import java.util.Locale
import kotlin.math.max

/**
 * Draws face boxes over the camera preview for setup and testing.
 * Green = facing the screen, yellow = counted viewer, white = not facing.
 * Shown only while the phone is upright (portrait), when preview and analysis line up.
 */
class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var frame: FrameResult? = null
    private var labels: Map<Int, AudienceTracker.Label> = emptyMap()
    private var show = true
    private var distanceOf: (Float) -> Float? = { null }
    private var isFacing: (FaceObs) -> Boolean = { false }

    private val density = resources.displayMetrics.density
    private val box = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }
    private val label = Paint().apply {
        textSize = 12f * density
        isAntiAlias = true
    }
    private val labelBg = Paint().apply { color = Color.argb(160, 0, 0, 0) }

    fun update(
        frame: FrameResult,
        labels: Map<Int, AudienceTracker.Label>,
        show: Boolean,
        isFacing: (FaceObs) -> Boolean,
        distanceOf: (Float) -> Float?,
    ) {
        this.frame = frame
        this.labels = labels
        this.show = show
        this.isFacing = isFacing
        this.distanceOf = distanceOf
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val f = frame ?: return
        if (!show || f.imageWidth == 0 || f.imageHeight == 0) return

        // PreviewView defaults to FILL_CENTER: scale to cover, crop the overflow equally.
        val scale = max(width / f.imageWidth.toFloat(), height / f.imageHeight.toFloat())
        val dx = (width - f.imageWidth * scale) / 2f
        val dy = (height - f.imageHeight * scale) / 2f

        for (face in f.faces) {
            val tag = face.trackingId?.let { labels[it] }
            val viewer = tag?.viewer == true
            val facing = isFacing(face)
            val color = when {
                viewer -> Color.YELLOW
                facing -> Color.GREEN
                else -> Color.WHITE
            }
            box.color = color
            label.color = color
            val l = dx + face.left * scale
            val t = dy + face.top * scale
            val r = dx + face.right * scale
            val b = dy + face.bottom * scale
            canvas.drawRect(l, t, r, b, box)

            val dist = distanceOf(f.widthFraction(face))?.let { String.format(Locale.US, " %.1fm", it) } ?: ""
            val text = String.format(
                Locale.US, "P%s yaw %.0f%s%s",
                tag?.person?.toString() ?: "?", face.yaw, dist, if (viewer) " VIEWER" else "",
            )
            val textW = label.measureText(text)
            val textH = label.textSize
            canvas.drawRect(l, t - textH - 6 * density, l + textW + 8 * density, t, labelBg)
            canvas.drawText(text, l + 4 * density, t - 4 * density, label)
        }
    }
}
