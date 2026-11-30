package com.hozinking.skulljungle

import android.app.Activity
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * Skull Jungle 3D — a 12 s cinematic that recreates the reference video:
 * greybox checker terrain -> abstract shapes -> jungle morph -> giant
 * mossy skull statue -> three horsemen -> dark moody fog, then loops.
 *
 * Fullscreen immersive, no system bars. Tour mode orbits the scene
 * automatically. The record button exports one 12 s loop as an MP4
 * (MediaRecorder surface fed by the renderer — no readback).
 * Target FPS 60/90/120 requests the matching display mode; if the
 * frame time blows the budget the renderer drops quality one notch.
 *
 * The UI is deliberately minimal: a splash, an FPS counter, play/pause,
 * a morph-speed slider, quality + target-FPS selectors, tour and record.
 * Touch drag orbits the camera (which pauses the cinematic); pinch zooms.
 */
class MainActivity : Activity() {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: JungleRenderer
    private lateinit var fpsView: TextView
    private lateinit var fadeView: View
    private lateinit var splashView: View
    private lateinit var playButton: Button
    private lateinit var tourButton: Button
    private lateinit var recordButton: Button
    private lateinit var fpsTargetButton: Button
    private lateinit var recIndicator: TextView
    private lateinit var speedLabel: TextView
    private val uiHandler = Handler(Looper.getMainLooper())
    private var lastFps = -1

    private var videoRecorder: VideoRecorder? = null
    private var recording = false

    // Touch tracking for orbit + pinch (reused fields, no allocation).
    private var lastX = 0f
    private var lastY = 0f
    private var lastPinch = 0f
    private var pointers = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applyImmersive()

        glView = findViewById(R.id.gl_view)
        fpsView = findViewById(R.id.fps_text)
        fadeView = findViewById(R.id.fade_view)
        splashView = findViewById(R.id.splash_view)
        playButton = findViewById(R.id.play_button)
        tourButton = findViewById(R.id.tour_button)
        recordButton = findViewById(R.id.record_button)
        fpsTargetButton = findViewById(R.id.fps_target_button)
        recIndicator = findViewById(R.id.rec_indicator)
        speedLabel = findViewById(R.id.speed_label)

        renderer = JungleRenderer(
            onFps = { fps ->
                if (fps != lastFps) {
                    lastFps = fps
                    uiHandler.post {
                        fpsView.text = getString(R.string.fps_format, fps)
                        // Green while the target is met, amber while it lags.
                        val ok = fps >= (renderer.targetFps * 0.85f).toInt()
                        fpsView.setTextColor(if (ok) 0xFF8FFF9E.toInt() else 0xFFFFC44D.toInt())
                    }
                }
            },
            onFade = { alpha ->
                uiHandler.post { fadeView.alpha = alpha }
            },
            onAutoQuality = { q ->
                uiHandler.post {
                    refreshQualityButtons()
                    Toast.makeText(
                        this,
                        getString(R.string.auto_quality, qualityName(q)),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            },
            onRecordEvent = { event ->
                uiHandler.post { handleRecordEvent(event) }
            }
        )
        glView.setEGLContextClientVersion(3)
        // RGBA8888 + 24-bit depth: matches the encoder config the renderer
        // picks for recording, so the shared context stays compatible.
        glView.setEGLConfigChooser(8, 8, 8, 8, 24, 0)
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        glView.setOnTouchListener { _, event -> handleTouch(event) }

        playButton.setOnClickListener {
            renderer.playing = !renderer.playing
            syncPlayButton()
        }

        tourButton.setOnClickListener {
            renderer.tour = !renderer.tour
            if (renderer.tour) renderer.playing = true
            syncTourButton()
            syncPlayButton()
        }

        recordButton.setOnClickListener {
            if (!recording) startRecording() else renderer.requestStopRecording()
        }

        fpsTargetButton.setOnClickListener {
            val next = when (renderer.targetFps) {
                60 -> 90
                90 -> 120
                else -> 60
            }
            renderer.targetFps = next
            renderer.resetAutoQuality()
            applyDisplayMode(next)
            syncFpsTargetButton()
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
        syncTourButton()
        syncFpsTargetButton()
        applyDisplayMode(60)

        // Splash: tap to dismiss, or it fades by itself after 2.5 s.
        splashView.setOnClickListener { dismissSplash() }
        uiHandler.postDelayed({ dismissSplash() }, 2500)
    }

    // ================= Fullscreen + display mode =================

    private fun applyImmersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN)
        }
    }

    /** Ask the system for a display mode that can sustain [targetFps]. */
    private fun applyDisplayMode(targetFps: Int) {
        if (Build.VERSION.SDK_INT < 30) return
        val display = display ?: return
        val mode = if (targetFps <= 60) null
        else display.supportedModes
            .filter { it.refreshRate >= targetFps - 1f }
            .minByOrNull { it.refreshRate }
        val attrs = window.attributes
        attrs.preferredDisplayModeId = mode?.modeId ?: 0
        window.attributes = attrs
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    // ================= Recording =================

    private fun startRecording() {
        val rec = VideoRecorder(this)
        val surface = try {
            rec.prepare()
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.rec_failed, e.message ?: "?"), Toast.LENGTH_LONG).show()
            return
        }
        videoRecorder = rec
        renderer.requestStartRecording(surface)
        // STARTED / FAILED arrives via onRecordEvent on the GL thread.
    }

    private fun handleRecordEvent(event: JungleRenderer.RecordEvent) {
        when (event) {
            JungleRenderer.RecordEvent.STARTED -> {
                recording = true
                recordButton.text = getString(R.string.stop_record)
                recIndicator.visibility = View.VISIBLE
                Toast.makeText(this, R.string.rec_started, Toast.LENGTH_SHORT).show()
            }
            JungleRenderer.RecordEvent.STOPPED -> {
                recording = false
                recordButton.text = getString(R.string.record)
                recIndicator.visibility = View.GONE
                val label = videoRecorder?.stop()
                videoRecorder = null
                if (label != null) {
                    Toast.makeText(this, getString(R.string.rec_saved, label), Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, R.string.rec_failed_empty, Toast.LENGTH_LONG).show()
                }
            }
            JungleRenderer.RecordEvent.FAILED -> {
                recording = false
                recordButton.text = getString(R.string.record)
                recIndicator.visibility = View.GONE
                videoRecorder?.discard()
                videoRecorder = null
                Toast.makeText(
                    this,
                    getString(R.string.rec_failed, renderer.recordFailure),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    // ================= UI sync =================

    private var qualityButtons: List<Pair<Button, JungleRenderer.Quality>> = emptyList()

    private fun setupQualityButtons() {
        val low = findViewById<Button>(R.id.quality_low)
        val med = findViewById<Button>(R.id.quality_med)
        val high = findViewById<Button>(R.id.quality_high)
        qualityButtons = listOf(
            low to JungleRenderer.Quality.LOW,
            med to JungleRenderer.Quality.MEDIUM,
            high to JungleRenderer.Quality.HIGH
        )
        for ((b, q) in qualityButtons) {
            b.setOnClickListener { renderer.quality = q; renderer.resetAutoQuality(); refreshQualityButtons() }
        }
        refreshQualityButtons()
    }

    private fun refreshQualityButtons() {
        for ((b, q) in qualityButtons) {
            val selected = renderer.quality == q
            b.setBackgroundColor(if (selected) 0xFF2E7D32.toInt() else 0xFF333333.toInt())
        }
    }

    private fun qualityName(q: JungleRenderer.Quality): String = when (q) {
        JungleRenderer.Quality.LOW -> getString(R.string.quality_low)
        JungleRenderer.Quality.MEDIUM -> getString(R.string.quality_med)
        JungleRenderer.Quality.HIGH -> getString(R.string.quality_high)
    }

    private fun syncPlayButton() {
        playButton.text = if (renderer.playing) getString(R.string.pause) else getString(R.string.play)
    }

    private fun syncTourButton() {
        tourButton.setBackgroundColor(if (renderer.tour) 0xFF2E7D32.toInt() else 0xFF333333.toInt())
    }

    private fun syncFpsTargetButton() {
        fpsTargetButton.text = getString(R.string.fps_target_format, renderer.targetFps)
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
                        syncTourButton()
                    }
                } else if (pointers == 2 && event.pointerCount >= 2) {
                    val d = pinchDist(event)
                    if (lastPinch > 0f && d > 0f) {
                        renderer.onUserPinch(d / lastPinch)
                        if (!renderer.playing) syncPlayButton()
                        syncTourButton()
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
        if (recording) {
            // GL thread is about to stop: abort the recording here instead
            // of waiting for a frame that will never come.
            renderer.abortRecording()
            videoRecorder?.discard()
            videoRecorder = null
            recording = false
        }
        super.onPause()
        glView.onPause()
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
        applyImmersive()
        applyDisplayMode(renderer.targetFps)
        recordButton.text = getString(R.string.record)
        recIndicator.visibility = View.GONE
    }
}
