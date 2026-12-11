package com.wmods.cinefy.enhance

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Swipes on the player: vertical ones change the brightness (left half) or the media volume (right
 * half), horizontal ones seek.
 *
 * Touches reach the player untouched until the finger has clearly moved, so taps keep working.
 * Main thread only.
 *
 * @param onSeek receives the seconds to skip, negative to go back, when the finger is lifted.
 */
class SwipeGesture(private val activity: Activity, private val onSeek: (Int) -> Unit) {

    enum class Action { PASS, CANCEL_PLAYER, CONSUME }

    private enum class State { IDLE, PENDING, DRAGGING }

    private enum class Target { BRIGHTNESS, VOLUME, SEEK }

    private val audio = activity.getSystemService(AudioManager::class.java)
    private val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
    private val density = activity.resources.displayMetrics.density

    private var state = State.IDLE
    private var startX = 0f
    private var startY = 0f
    private var startLevel = 0f
    private var seekSeconds = 0
    private var target = Target.VOLUME

    /** Window brightness before the first swipe, or null if it was never changed. */
    private var originalBrightness: Float? = null

    private var indicator: TextView? = null
    private val hideIndicator = Runnable { indicator?.animate()?.alpha(0f)?.setDuration(200)?.start() }

    fun onTouch(event: MotionEvent): Action = when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            state = if (startsInGestureArea(event)) State.PENDING else State.IDLE
            target = if (event.x < activity.window.decorView.width / 2f) {
                Target.BRIGHTNESS
            } else {
                Target.VOLUME
            }
            startX = event.x
            startY = event.y
            Action.PASS
        }
        MotionEvent.ACTION_MOVE -> onMove(event)
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
            val wasDragging = state == State.DRAGGING
            state = State.IDLE
            if (wasDragging) {
                indicator?.postDelayed(hideIndicator, INDICATOR_TIMEOUT_MS)
                val lifted = event.actionMasked == MotionEvent.ACTION_UP
                if (lifted && target == Target.SEEK && seekSeconds != 0) onSeek(seekSeconds)
                Action.CONSUME
            } else {
                Action.PASS
            }
        }
        else -> if (state == State.DRAGGING) {
            Action.CONSUME
        } else {
            // A second finger means pinch or another multi-touch gesture.
            state = State.IDLE
            Action.PASS
        }
    }

    fun release() {
        originalBrightness?.let { applyBrightness(it) }
        originalBrightness = null
        indicator?.let {
            it.removeCallbacks(hideIndicator)
            it.animate().cancel()
            (it.parent as? ViewGroup)?.removeView(it)
        }
        indicator = null
        state = State.IDLE
    }

    private fun onMove(event: MotionEvent): Action = when (state) {
        State.IDLE -> Action.PASS
        State.PENDING -> {
            val dx = abs(event.x - startX)
            val dy = abs(event.y - startY)
            if (dy > touchSlop && dy > dx) {
                state = State.DRAGGING
                // Measure from here so the value doesn't jump by the slop distance.
                startY = event.y
                startLevel = currentLevel()
                showLevel(startLevel)
                Action.CANCEL_PLAYER
            } else if (dx > touchSlop && dx > dy) {
                if (startY < activity.window.decorView.height * SEEK_AREA_FRACTION) {
                    state = State.DRAGGING
                    target = Target.SEEK
                    startX = event.x
                    seekSeconds = 0
                    showSeek()
                    Action.CANCEL_PLAYER
                } else {
                    // The player's own progress bar is down there.
                    state = State.IDLE
                    Action.PASS
                }
            } else {
                Action.PASS
            }
        }
        State.DRAGGING -> {
            if (target == Target.SEEK) updateSeek(event.x) else updateLevel(event.y)
            Action.CONSUME
        }
    }

    /** Skips the screen edges, which belong to the system (back gesture, status and navigation bars). */
    private fun startsInGestureArea(event: MotionEvent): Boolean {
        val decor = activity.window.decorView
        val edge = EDGE_DP * density
        return event.x >= edge && event.x <= decor.width - edge &&
            event.y >= edge && event.y <= decor.height - edge
    }

    private fun updateSeek(x: Float) {
        val width = activity.window.decorView.width
        if (width <= 0) return
        seekSeconds = ((x - startX) / width * SEEK_FULL_WIDTH_SECONDS).roundToInt()
        showSeek()
    }

    private fun updateLevel(y: Float) {
        val fullRange = activity.window.decorView.height * FULL_RANGE_FRACTION
        if (fullRange <= 0f) return
        val level = (startLevel + (startY - y) / fullRange).coerceIn(0f, 1f)
        when (target) {
            Target.VOLUME -> setVolume(level)
            Target.BRIGHTNESS -> setBrightness(level)
            Target.SEEK -> Unit
        }
    }

    private fun currentLevel(): Float = when (target) {
        Target.VOLUME -> volumeLevel(audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        Target.BRIGHTNESS -> sqrt(currentBrightness())
        Target.SEEK -> 0f
    }

    private fun volumeLevel(volume: Int): Float {
        val min = audio.getStreamMinVolume(AudioManager.STREAM_MUSIC)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return if (max > min) (volume - min).toFloat() / (max - min) else 0f
    }

    private fun setVolume(level: Float) {
        val min = audio.getStreamMinVolume(AudioManager.STREAM_MUSIC)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val volume = min + (level * (max - min)).roundToInt()
        if (volume != audio.getStreamVolume(AudioManager.STREAM_MUSIC)) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
        }
        showLevel(volumeLevel(volume))
    }

    /** The window override if one is set, otherwise the system brightness, from 0 to 1. */
    private fun currentBrightness(): Float {
        val override = activity.window.attributes.screenBrightness
        val value = if (override >= 0f) {
            override
        } else {
            Settings.System.getInt(
                activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128
            ) / 255f
        }
        return value.coerceIn(0f, 1f)
    }

    /** Only overrides this window's brightness, so it needs no permission and [release] undoes it. */
    private fun setBrightness(level: Float) {
        if (originalBrightness == null) {
            originalBrightness = activity.window.attributes.screenBrightness
        }
        // Squared because the eye is more sensitive to changes at low brightness.
        applyBrightness((level * level).coerceIn(MIN_BRIGHTNESS, 1f))
        showLevel(level)
    }

    private fun applyBrightness(value: Float) {
        val window = activity.window
        window.attributes = window.attributes.apply { screenBrightness = value }
    }

    private fun showLevel(level: Float) {
        val percent = "${(level * 100).roundToInt()}%"
        if (target == Target.VOLUME) {
            showIndicator("Volume $percent", Gravity.END or Gravity.CENTER_VERTICAL)
        } else {
            showIndicator("Brilho $percent", Gravity.START or Gravity.CENTER_VERTICAL)
        }
    }

    private fun showSeek() {
        val sign = if (seekSeconds < 0) "−" else "+"
        val total = abs(seekSeconds)
        showIndicator("$sign%d:%02d".format(total / 60, total % 60), Gravity.CENTER)
    }

    private fun showIndicator(text: String, gravity: Int) {
        val view = indicator ?: createIndicator().also { indicator = it }
        val params = view.layoutParams as FrameLayout.LayoutParams
        if (params.gravity != gravity) {
            params.gravity = gravity
            view.layoutParams = params
        }
        view.removeCallbacks(hideIndicator)
        view.animate().cancel()
        view.alpha = 1f
        view.text = text
    }

    private fun createIndicator() = TextView(activity).apply {
        val padH = (16 * density).toInt()
        val padV = (8 * density).toInt()
        setPadding(padH, padV, padH, padV)
        setTextColor(Color.WHITE)
        textSize = 16f
        background = GradientDrawable().apply {
            setColor(0xB3000000.toInt())
            cornerRadius = 20 * density
        }
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL
        ).apply {
            marginStart = (64 * density).toInt()
            marginEnd = marginStart
        }
        (activity.window.decorView as ViewGroup).addView(this, params)
    }

    private companion object {
        const val EDGE_DP = 32
        /** Fraction of the screen height that sweeps the value from minimum to maximum. */
        const val FULL_RANGE_FRACTION = 0.7f
        /** Seeking only starts above this fraction of the screen height. */
        const val SEEK_AREA_FRACTION = 0.75f
        /** How far a swipe across the whole screen seeks. */
        const val SEEK_FULL_WIDTH_SECONDS = 180
        /** Low enough for a dark room without turning the screen black. */
        const val MIN_BRIGHTNESS = 0.01f
        const val INDICATOR_TIMEOUT_MS = 600L
    }
}
