package com.ailamp.app

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.ScrollView

/** The transcript follows new text. Touch gestures belong to the dictation screen. */
class VoiceTranscriptScrollView(context: Context, attrs: AttributeSet) : ScrollView(context, attrs) {
    override fun onInterceptTouchEvent(event: MotionEvent): Boolean = true

    override fun onTouchEvent(event: MotionEvent): Boolean = true

    override fun onGenericMotionEvent(event: MotionEvent): Boolean = false

    override fun executeKeyEvent(event: KeyEvent): Boolean = false
}
