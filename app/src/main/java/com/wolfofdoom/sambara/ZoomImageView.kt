package com.wolfofdoom.sambara

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView

class ZoomImageView(context: Context) : ImageView(context) {
    var onSwipeLeft: (() -> Unit)? = null
    var onSwipeRight: (() -> Unit)? = null
    var onSwipeDown: (() -> Unit)? = null
    var onTap: (() -> Unit)? = null
    private val matrix = Matrix()
    private var bmp: Bitmap? = null
    private var baseScale = 1f
    private var scaleFactor = 1f
    private var lastX = 0f; private var lastY = 0f
    private var downX = 0f; private var downY = 0f

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val target = (scaleFactor * detector.scaleFactor).coerceIn(1f, 5f)
                val factor = target / scaleFactor
                scaleFactor = target
                matrix.postScale(factor, factor, detector.focusX, detector.focusY)
                imageMatrix = matrix
                return true
            }
        })
    private val gestureDetector = GestureDetector(context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onTap?.invoke()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (scaleFactor > 1.1f) fit()
                else {
                    scaleFactor = 2.5f
                    matrix.postScale(2.5f, 2.5f, e.x, e.y)
                    imageMatrix = matrix
                }
                return true
            }
        })

    init { scaleType = ScaleType.MATRIX; setBackgroundColor(Color.BLACK) }

    fun showBitmap(bitmap: Bitmap) {
        bmp = bitmap
        setImageBitmap(bitmap)
        fit()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fit()
    }

    private fun fit() {
        val b = bmp ?: return
        if (width == 0 || height == 0) return
        baseScale = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
        scaleFactor = 1f
        matrix.reset()
        matrix.postScale(baseScale, baseScale)
        matrix.postTranslate(
            (width - b.width * baseScale) / 2f,
            (height - b.height * baseScale) / 2f
        )
        imageMatrix = matrix
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y; lastX = event.x; lastY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (scaleFactor > 1.05f && event.pointerCount == 1) {
                    matrix.postTranslate(event.x - lastX, event.y - lastY)
                    imageMatrix = matrix
                }
                lastX = event.x; lastY = event.y
            }
            MotionEvent.ACTION_UP -> {
                val dx = event.x - downX
                val dy = event.y - downY
                if (scaleFactor <= 1.05f && dy > 140 && dy > kotlin.math.abs(dx) * 1.5f) {
                    onSwipeDown?.invoke()
                } else if (scaleFactor <= 1.05f && kotlin.math.abs(dx) > 120 && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f) {
                    if (dx < 0) onSwipeLeft?.invoke() else onSwipeRight?.invoke()
                }
            }
        }
        return true
    }
}

