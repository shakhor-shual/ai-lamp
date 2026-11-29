package com.ailamp.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

internal class AvatarCropView(context: Context, private val photo: Bitmap) : View(context) {
    private val frame = RectF()
    private val image = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val mask = Path()
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 2
    }
    private var zoom = 1f
    private var minZoom = 1f
    private var left = 0f
    private var top = 0f

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val next = (zoom * detector.scaleFactor).coerceIn(minZoom, minZoom * 5)
            val factor = next / zoom
            left = detector.focusX - (detector.focusX - left) * factor
            top = detector.focusY - (detector.focusY - top) * factor
            zoom = next
            constrain()
            invalidate()
            return true
        }
    })
    private val dragDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (scaleDetector.isInProgress || e2.pointerCount != 1) return false
            left -= distanceX
            top -= distanceY
            constrain()
            invalidate()
            return true
        }
    })

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxHeightDp = (resources.configuration.screenHeightDp - 155).coerceIn(100, 400)
        val maxHeight = (maxHeightDp * resources.displayMetrics.density).toInt()
        val width = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(width, resolveSize(minOf(width, maxHeight), heightMeasureSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val side = minOf(w, h).toFloat()
        frame.set((w - side) / 2, (h - side) / 2, (w + side) / 2, (h + side) / 2)
        mask.rewind()
        mask.fillType = Path.FillType.EVEN_ODD
        mask.addRect(frame, Path.Direction.CW)
        mask.addCircle(frame.centerX(), frame.centerY(), side / 2, Path.Direction.CW)
        minZoom = side / minOf(photo.width, photo.height)
        zoom = minZoom
        left = frame.centerX() - photo.width * zoom / 2
        top = frame.centerY() - photo.height * zoom / 2
    }

    private fun constrain() {
        left = left.coerceIn(minOf(frame.left, frame.right - photo.width * zoom), frame.left)
        top = top.coerceIn(minOf(frame.top, frame.bottom - photo.height * zoom), frame.top)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        canvas.save()
        canvas.clipRect(frame)
        drawPhoto(canvas)
        canvas.restore()
        canvas.drawPath(mask, maskPaint)
        canvas.drawCircle(frame.centerX(), frame.centerY(), (frame.width() - framePaint.strokeWidth) / 2, framePaint)
    }

    private fun drawPhoto(canvas: Canvas) {
        image.set(left, top, left + photo.width * zoom, top + photo.height * zoom)
        canvas.drawBitmap(photo, null, image, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        dragDetector.onTouchEvent(event)
        return true
    }

    fun crop(): Bitmap {
        check(frame.width() > 0)
        return Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888).also { bitmap ->
            val canvas = Canvas(bitmap)
            val factor = bitmap.width / frame.width()
            canvas.scale(factor, factor)
            canvas.translate(-frame.left, -frame.top)
            drawPhoto(canvas)
        }
    }
}
