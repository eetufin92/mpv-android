package `is`.xyz.mpv

import android.content.SharedPreferences
import android.content.res.Resources
import android.graphics.PointF
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import kotlin.math.*

enum class PropertyChange {
    Init,
    Seek,
    Volume,
    Bright,
    Finalize,
    DoubleSpeed,

    /* Tap gestures */
    SeekFixed,
    PlayPause,
    Custom,
}

internal interface TouchGesturesObserver {
    fun onPropertyChange(p: PropertyChange, diff: Float)
}

internal class TouchGestures(private val observer: TouchGesturesObserver) {

    private enum class State {
        Up,
        Down,
        ControlSeek,
        ControlVolume,
        ControlBright,
    }

    private var state = State.Up
    // relevant movement direction for the current state (0=H, 1=V)
    private var stateDirection = 0

    // timestamp of the last tap (ACTION_UP)
    private var lastTapTime = 0L
    // when the current gesture began
    private var lastDownTime = 0L

    // where user initially placed their finger (ACTION_DOWN)
    private var initialPos = PointF()
    // last non-throttled processed position
    private var lastPos = PointF()
    // incremental horizontal seek accumulator
    private var lastSeekX = 0f
    private var accumulatedSeekSec = 0f

    val width: Float get() = _width
    val height: Float get() = _height
    private var _width = 0f
    private var _height = 0f
    // minimum movement which triggers a Control state
    private var trigger = 0f

    // which property change should be invoked where
    private var gestureHoriz = State.Down
    private var gestureVertLeft = State.Down
    private var gestureVertRight = State.Down
    private var tapGestureLeft : PropertyChange? = null
    private var tapGestureCenter : PropertyChange? = null
    private var tapGestureRight : PropertyChange? = null

    private inline fun checkFloat(vararg n: Float): Boolean {
        return !n.any { it.isInfinite() || it.isNaN() }
    }
    private inline fun assertFloat(vararg n: Float) {
        if (!checkFloat(*n))
            throw IllegalArgumentException()
    }

    fun setMetrics(width: Float, height: Float) {
        assertFloat(width, height)
        this._width = width
        this._height = height
        trigger = min(width, height) / TRIGGER_RATE
    }

    companion object {
        private const val TAG = "mpv"

        // ratio for trigger, 1/Xth of minimum dimension
        // for tap gestures this is the distance that must *not* be moved for it to trigger
        private const val TRIGGER_RATE = 30

        // maximum duration between taps (ms) for a double tap to count
        private const val TAP_DURATION = 300L

        // full sweep from left side to right side at normal precision is 60s
        private const val CONTROL_SEEK_MAX = 60f

        // same as below, we rescale it inside MPVActivity
        private const val CONTROL_VOLUME_MAX = 1.5f

        // brightness is scaled 0..1; max's not 1f so that user does not have to start from the bottom
        // if they want to go from none to full brightness
        private const val CONTROL_BRIGHT_MAX = 1.5f

        // do not trigger on X% of screen top/bottom
        // this is so that user can open android status bar
        private const val DEADZONE = 5
    }

    private fun processTap(p: PointF): Boolean {
        if (state == State.Up) {
            lastDownTime = SystemClock.uptimeMillis()
            // 3 is another arbitrary value here that seems good enough
            if (PointF(lastPos.x - p.x, lastPos.y - p.y).length() > trigger * 3)
                lastTapTime = 0 // last tap was too far away, invalidate
            return true
        }
        // discard if any movement gesture took place
        if (state != State.Down)
            return false

        val now = SystemClock.uptimeMillis()
        if (now - lastDownTime >= TAP_DURATION) {
            lastTapTime = 0 // finger was held too long, reset
            return false
        }
        if (now - lastTapTime < TAP_DURATION) {
            // [ Left 28% ] [    Center    ] [ Right 28% ]
            if (p.x <= width * 0.28f)
                tapGestureLeft?.let { sendPropertyChange(it, -1f); return true }
            else if (p.x >= width * 0.72f)
                tapGestureRight?.let { sendPropertyChange(it, 1f); return true }
            else
                tapGestureCenter?.let { sendPropertyChange(it, 0f); return true }
            lastTapTime = 0
        } else {
            lastTapTime = now
        }
        return false
    }

    private fun processMovement(p: PointF): Boolean {
        assertFloat(initialPos.x, initialPos.y)
        val dx = p.x - initialPos.x
        val dy = p.y - initialPos.y

        when (state) {
            State.Up -> {}
            State.Down -> {
                if (PointF(lastPos.x - p.x, lastPos.y - p.y).length() < trigger / 3)
                    return false
                lastPos.set(p)
                // we might get into one of Control states if user moves enough
                if (abs(dx) > trigger) {
                    state = State.ControlSeek
                    stateDirection = 0
                    lastSeekX = p.x
                    accumulatedSeekSec = 0f
                }
                // vertical gestures disabled
                // send Init so that it has a chance to cache values before we start modifying them
                if (state != State.Down)
                    sendPropertyChange(PropertyChange.Init, 0f)
            }
            State.ControlSeek -> {
                val stepDx = p.x - lastSeekX
                if (abs(stepDx) < 0.5f)
                    return true
                lastSeekX = p.x
                lastPos.set(p)
                val minDim = min(width, height).coerceAtLeast(1f)
                val vertRatio = abs(dy) / minDim
                val precision = (1f / (1f + 16f * vertRatio * vertRatio)).coerceIn(0.05f, 1f)
                accumulatedSeekSec += (stepDx / width) * CONTROL_SEEK_MAX * precision
                sendPropertyChange(PropertyChange.Seek, accumulatedSeekSec)
            }
            State.ControlVolume -> {}
            State.ControlBright -> {}
        }
        return state != State.Up && state != State.Down
    }

    private fun sendPropertyChange(p: PropertyChange, diff: Float) {
        observer.onPropertyChange(p, diff)
    }

    fun reset() {
        if (state != State.Up && state != State.Down)
            sendPropertyChange(PropertyChange.Finalize, 0f)
        state = State.Up
        lastTapTime = 0
    }

    fun syncSettings(prefs: SharedPreferences, resources: Resources) {
        gestureHoriz = State.ControlSeek
        gestureVertLeft = State.Down
        gestureVertRight = State.Down
        tapGestureLeft = null
        tapGestureCenter = null
        tapGestureRight = null
    }

    fun onTouchEvent(e: MotionEvent): Boolean {
        if (width < 1 || height < 1) {
            Log.w(TAG, "TouchGestures: width or height not set!")
            return false
        }
        if (!checkFloat(e.x, e.y)) {
            Log.w(TAG, "TouchGestures: ignoring invalid point ${e.x} ${e.y}")
            return false
        }
        var gestureHandled = false
        val point = PointF(e.x, e.y)
        when (e.actionMasked) {
            MotionEvent.ACTION_UP -> {
                if (state == State.Down && (e.eventTime - e.downTime) > 500) {
                    sendPropertyChange(PropertyChange.DoubleSpeed, 0f)
                    gestureHandled = true
                } else {
                    gestureHandled = processMovement(point) or processTap(point)
                }
                if (state != State.Down)
                    sendPropertyChange(PropertyChange.Finalize, 0f)
                state = State.Up
            }
            MotionEvent.ACTION_CANCEL -> {
                if (state == State.Down && (e.eventTime - e.downTime) > 500) {
                    sendPropertyChange(PropertyChange.DoubleSpeed, 0f)
                }
                reset()
                gestureHandled = false
            }
            MotionEvent.ACTION_DOWN -> {
                // deadzone on top/bottom
                if (e.y < height * DEADZONE / 100 || e.y > height * (100 - DEADZONE) / 100)
                    return false
                initialPos.set(point)
                lastPos.set(point)
                state = State.Down
                // always return true on ACTION_DOWN to continue receiving events
                gestureHandled = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (state == State.Down && (e.eventTime - e.downTime) > 500) {
                    // Tap and hold detected
                    sendPropertyChange(PropertyChange.DoubleSpeed, 1f)
                    gestureHandled = true
                } else {
                    gestureHandled = processMovement(point)
                }
            }
        }
        return gestureHandled
    }
}
