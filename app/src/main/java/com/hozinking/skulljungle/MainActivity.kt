package com.hozinking.skulljungle

import android.app.Activity
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs

/**
 * Skull Jungle 3D — a 12 s cinematic that recreates the reference video:
 * greybox checker terrain -> abstract shapes -> jungle morph -> giant
 * mossy skull statue -> three horsemen -> dark moody fog, then loops.
 *
 * The UI is deliberately minimal: a splash, an FPS counter, play/pause,
 * a morph-speed slider and a quality selector. Touch drag orbits the
 * camera (which pauses the cinematic); pinch zooms.
 */
class MainActivity : Activity() {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: JungleRenderer
    private lateinit var fpsView: TextView
    private lateinit var fadeView: View
    private lateinit var splashView: View
    private lateinit var playButton: Button
    private lateinit var speedLabel: TextView
    private val uiHandler = Handler(Looper.getMainLooper())
    private var lastFps = -1

    // Touch tracking for orbit + pinch (reused fields, no allocation).
    private var lastX = 0f
    private var lastY = 0f
    private var lastPinch = 0f
    private var pointers = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        glView = findViewById(R.id.gl_view)
        fpsView = findViewById(R.id.fps_text)
        fadeView = findViewById(R.id.fade_view)
        splashView = findViewById(R.id.splash_view)
        playButton = findViewById(R.id.play_button)
        speedLabel = findViewById(R.id.speed_label)

        renderer = JungleRenderer(
            onFps = { fps ->
                if (fps != lastFps) {
                    lastFps = fps
                    uiHandler.post { fpsView.text = getString(R.string.fps_format, fps) }
                }
            },
            onFade = { alpha ->
                uiHandler.post { fadeView.alpha = alpha }
            }
        )
        glView.setEGLContextClientVersion(3)
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        glView.setOnTouchListener { _, event -> handleTouch(event) }

        playButton.setOnClickListener {
            renderer.playing = !renderer.playing
            syncPlayButton()
        }

        val speedBar = findViewById<SeekBar>(R.id.speed_bar)
        speedBar.progress = 100
        speedBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                val p = progress.coerceIn(25, 200)
                renderer.speed = p / 100f
                speedLabel.text = getString(R.string.speed_format, p / 100f)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })

        setupQualityButtons()
        syncPlayButton()

        // Splash: tap to dismiss, or it fades by itself after 2.5 s.
        splashView.setOnClickListener { dismissSplash() }
        uiHandler.postDelayed({ dismissSplash() }, 2500)
    }

    private fun setupQualityButtons() {
        val low = findViewById<Button>(R.id.quality_low)
        val med = findViewById<Button>(R.id.quality_med)
        val high = findViewById<Button>(R.id.quality_high)
        val buttons = listOf(
            low to JungleRenderer.Quality.LOW,
            med to JungleRenderer.Quality.MEDIUM,
            high to JungleRenderer.Quality.HIGH
        )
        fun refresh() {
            for ((b, q) in buttons) {
                val selected = renderer.quality == q
                b.setBackgroundColor(if (selected) 0xFF2E7D32.toInt() else 0xFF333333.toInt())
            }
        }
        for ((b, q) in buttons) {
            b.setOnClickListener { renderer.quality = q; refresh() }
        }
        refresh()
    }

    private fun syncPlayButton() {
        playButton.text = if (renderer.playing) getString(R.string.pause) else getString(R.string.play)
    }

    private fun dismissSplash() {
        if (splashView.visibility != View.VISIBLE) return
        splashView.animate().alpha(0f).setDuration(400).withEndAction {
            splashView.visibility = View.GONE
        }.start()
    }

    private fun handleTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointers = 1
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    pointers = 2
                    lastPinch = pinchDist(event)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (pointers == 1 && event.pointerCount == 1) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    lastX = event.x
                    lastY = event.y
                    if (abs(dx) > 0.5f || abs(dy) > 0.5f) {
                        renderer.onUserDrag(dx, dy)
                        if (!renderer.playing) syncPlayButton()
                    }
                } else if (pointers == 2 && event.pointerCount >= 2) {
                    val d = pinchDist(event)
                    if (lastPinch > 0f && d > 0f) {
                        renderer.onUserPinch(d / lastPinch)
                        if (!renderer.playing) syncPlayButton()
                    }
                    lastPinch = d
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pointers = 0
                lastPinch = 0f
            }
            MotionEvent.ACTION_POINTER_UP -> {
                pointers = 1
                lastX = event.x
                lastY = event.y
            }
        }
        return true
    }

    private fun pinchDist(e: MotionEvent): Float {
        val dx = e.getX(0) - e.getX(1)
        val dy = e.getY(0) - e.getY(1)
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    override fun onPause() {
        super.onPause()
        glView.onPause()
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
    }
}
