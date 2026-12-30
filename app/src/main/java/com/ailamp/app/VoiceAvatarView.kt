package com.ailamp.app

import android.content.Context
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs

class VoiceAvatarView(context: Context, attrs: AttributeSet) : AppCompatImageView(context, attrs) {
    private val preferences = VoiceSettings.preferences(context)
    private var horizontal = preferences.getFloat(POSITION, 0f).coerceIn(-1f, 1f)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val edgeMargin = 8f * resources.displayMetrics.density
    private var startX = 0f
    private var initialX = 0f
    private var dragging = false

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (!dragging) translationX = horizontal * travel()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                initialX = translationX
                dragging = false
                parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> if (event.pointerCount == 1) {
                val distance = event.rawX - startX
                if (dragging || abs(distance) >= touchSlop) {
                    dragging = true
                    val range = travel()
                    translationX = (initialX + distance).coerceIn(-range, range)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val range = travel()
                if (dragging && range > 0) savePosition(translationX / range)
                else if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                dragging = false
                parent.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (travel() > 0) {
            if (horizontal > -1f) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT)
            if (horizontal < 1f) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT)
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        when (action) {
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id -> savePosition(horizontal - 0.5f)
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id -> savePosition(horizontal + 0.5f)
            else -> return super.performAccessibilityAction(action, arguments)
        }
        return true
    }

    private fun travel(): Float {
        val area = parent as? View ?: return 0f
        val leftSpace = left - area.paddingLeft
        val rightSpace = area.width - area.paddingRight - right
        return (minOf(leftSpace, rightSpace) - edgeMargin).coerceAtLeast(0f)
    }

    private fun savePosition(position: Float) {
        horizontal = position.coerceIn(-1f, 1f)
        translationX = horizontal * travel()
        preferences.edit().putFloat(POSITION, horizontal).apply()
    }

    private companion object {
        const val POSITION = "voice_avatar_x"
    }
}
