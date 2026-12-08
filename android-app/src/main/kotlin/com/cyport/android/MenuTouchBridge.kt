package com.cyport.android

import android.view.MotionEvent
import android.view.ViewConfiguration
import android.content.Context
import kotlin.math.abs

/** Hardware controllers must not prevent mouse gestures in text pages and menus. */
class MenuTouchBridge(ctx: Context, private val move: (Float, Float) -> Unit) {
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val step = 24f * ctx.resources.displayMetrics.density
    private var startX = 0f
    private var startY = 0f
    private var lastY = 0f
    private var accum = 0f
    private var dragging = false
    fun touch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = e.x; startY = e.y; lastY = e.y; accum = 0f; dragging = false
                move(e.x, e.y)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(e.y - startY) > slop && abs(e.y - startY) > abs(e.x - startX)) dragging = true
                if (dragging) {
                    accum += e.y - lastY
                    while (abs(accum) >= step) {
                        val dir = if (accum > 0) 1f else -1f
                        CyPortJni.nativeMouseScroll(0f, dir)
                        accum -= dir * step
                    }
                }
                lastY = e.y
            }
            MotionEvent.ACTION_UP -> {
                if (!dragging && abs(e.x-startX) <= slop && abs(e.y-startY) <= slop) {
                    move(e.x, e.y)
                    CyPortJni.nativeMouseButton(0, true)
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ CyPortJni.nativeMouseButton(0, false) }, 50)
                }
            }
            MotionEvent.ACTION_CANCEL -> { dragging = false; accum = 0f }
        }
        return true
    }
}
