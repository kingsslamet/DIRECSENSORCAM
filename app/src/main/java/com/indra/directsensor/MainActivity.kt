package com.indra.directsensor

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Rational
import android.util.Size
import android.view.KeyEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import java.util.Locale
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var textureView: TextureView
    private lateinit var focusPeakingOverlay: FocusPeakingOverlay
    private lateinit var txtCountdown: TextView
    private lateinit var cameraManager: CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var imageReader: ImageReader? = null

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var isPortraitMode = true
    private var isFlipOn = true
    private var isEisOn = true
    private var isLscOn = true

    // 0 = ON (Sedang), 1 = TINGGI, 2 = KETAT, 3 = OFF
    private var peakingMode = 0
    private var isProcessingPeaking = false

    // Timer: 0 detik (OFF), 3 detik, 10 detik
    private val timerOptions = listOf(0, 3, 10)
    private var timerIndex = 0
    private var activeTimer: CountDownTimer? = null

    private val toneNames = listOf("NETRAL", "NATURE GREEN", "FILM WARM", "TEAL ORANGE")
    private var toneIndex = 0
    private var toneStrength = 0.70f

    private var currentZoom = 1.0f
    private var activeArraySize: Rect? = null

    private var currentIso = 200
    private var currentShutterDiv = 60
    private var currentKelvin = 5200

    private var isRecording = false
    private var mediaRecorder: MediaRecorder? = null
    private var recordingPfd: ParcelFileDescriptor? = null
    private var sensorOrientation = 90
    private var photoSize = Size(4000, 3000)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        setContentView(R.layout.activity_main)

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        textureView = findViewById(R.id.textureView)
        focusPeakingOverlay = findViewById(R.id.focusPeakingOverlay)
        txtCountdown = findViewById(R.id.txtCountdown)

        setupUi()

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                configureTransform(w, h)
                checkPermissionsAndOpen()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                configureTransform(w, h)
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                processFocusPeakingFrame()
            }
        }
    }

    private fun processFocusPeakingFrame() {
        if (!focusPeakingOverlay.isPeakingEnabled || isProcessingPeaking) return
        val handler = backgroundHandler ?: return

        val smallBitmap = textureView.getBitmap(320, 240) ?: return
        isProcessingPeaking = true

        handler.post {
            try {
                if (focusPeakingOverlay.isPeakingEnabled) {
                    focusPeakingOverlay.updateFrame(smallBitmap)
                } else {
                    focusPeakingOverlay.clearPeaking()
                }
            } finally {
                smallBitmap.recycle()
                isProcessingPeaking = false
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (textureView.isAvailable) {
            configureTransform(textureView.width, textureView.height)
        }
    }

    private fun getDisplayRotation(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
    }

    private fun configureTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth == 0 || viewHeight == 0) return
        val rotation = getDisplayRotation()
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val bufferRect = RectF(0f, 0f, 1080f, 1920f)
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()

        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = min(
                viewWidth.toFloat() / 1920f,
                viewHeight.toFloat() / 1080f
            )
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate((90 * (rotation - 2)).toFloat(), centerX, centerY)
        } else {
            val scale = min(
                viewWidth.toFloat() / 1080f,
                viewHeight.toFloat() / 1920f
            )
            val sx = (scale * 1080f) / viewWidth.toFloat()
            val sy = (scale * 1920f) / viewHeight.toFloat()
            matrix.setScale(sx, sy, centerX, centerY)
            if (rotation == Surface.ROTATION_180) {
                matrix.postRotate(180f, centerX, centerY)
            }
        }

        if (isFlipOn) {
            matrix.postScale(-1f, -1f, centerX, centerY)
        }

        textureView.setTransform(matrix)
    }

    private fun setupUi() {
        val btnRotate = findViewById<Button>(R.id.btnRotate)
        val btnPeaking = findViewById<Button>(R.id.btnPeaking)
        val btnTimer = findViewById<Button>(R.id.btnTimer)
        val btnFlip = findViewById<Button>(R.id.btnFlip)
        val btnEis = findViewById<Button>(R.id.btnEis)
        val btnLsc = findViewById<Button>(R.id.btnLsc)
        val btnTone = findViewById<Button>(R.id.btnTone)
        val btnPhoto = findViewById<Button>(R.id.btnPhoto)
        val btnRecord = findViewById<Button>(R.id.btnRecord)

        btnRotate.setOnClickListener {
            isPortraitMode = !isPortraitMode
            if (isPortraitMode) {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                btnRotate.text = "LAYAR: VERTIKAL"
            } else {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                btnRotate.text = "LAYAR: HORIZONTAL"
            }
            textureView.postDelayed({
                configureTransform(textureView.width, textureView.height)
            }, 150)
        }

        btnPeaking.setOnClickListener {
            peakingMode = (peakingMode + 1) % 4
            when (peakingMode) {
                0 -> {
                    focusPeakingOverlay.visibility = View.VISIBLE
                    focusPeakingOverlay.isPeakingEnabled = true
                    focusPeakingOverlay.threshold = 45
                    btnPe
