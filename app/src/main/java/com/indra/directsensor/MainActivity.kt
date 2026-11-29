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

    // Mode Remote Bluetooth: false = FOTO, true = VIDEO
    private var isBtVideoMode = false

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
        val btnBtMode = findViewById<Button>(R.id.btnBtMode)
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
                    btnPeaking.text = "PEAK: ON"
                }
                1 -> {
                    focusPeakingOverlay.visibility = View.VISIBLE
                    focusPeakingOverlay.isPeakingEnabled = true
                    focusPeakingOverlay.threshold = 28
                    btnPeaking.text = "PEAK: TINGGI"
                }
                2 -> {
                    focusPeakingOverlay.visibility = View.VISIBLE
                    focusPeakingOverlay.isPeakingEnabled = true
                    focusPeakingOverlay.threshold = 75
                    btnPeaking.text = "PEAK: KETAT"
                }
                3 -> {
                    focusPeakingOverlay.isPeakingEnabled = false
                    focusPeakingOverlay.clearPeaking()
                    focusPeakingOverlay.visibility = View.GONE
                    btnPeaking.text = "PEAK: OFF"
                }
            }
        }

        btnTimer.setOnClickListener {
            cancelActiveTimer()
            timerIndex = (timerIndex + 1) % timerOptions.size
            val sec = timerOptions[timerIndex]
            btnTimer.text = if (sec == 0) "TIMER: OFF" else "TIMER: ${sec}s"
        }

        btnBtMode.setOnClickListener {
            isBtVideoMode = !isBtVideoMode
            btnBtMode.text = if (isBtVideoMode) "BT: VIDEO" else "BT: FOTO"
        }

        btnFlip.setOnClickListener {
            isFlipOn = !isFlipOn
            btnFlip.text = if (isFlipOn) "FLIP: ON" else "FLIP: OFF"
            configureTransform(textureView.width, textureView.height)
        }

        btnEis.setOnClickListener {
            isEisOn = !isEisOn
            btnEis.text = if (isEisOn) "EIS: ON" else "EIS: OFF"
            updateCamera()
        }

        btnLsc.setOnClickListener {
            isLscOn = !isLscOn
            btnLsc.text = if (isLscOn) "LSC FIX: ON" else "LSC FIX: OFF"
            updateCamera()
        }

        btnTone.setOnClickListener {
            toneIndex = (toneIndex + 1) % toneNames.size
            btnTone.text = "TONE: ${toneNames[toneIndex]}"
            updateCamera()
        }

        val txtZoom = findViewById<TextView>(R.id.txtZoom)
        findViewById<SeekBar>(R.id.seekZoom).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                currentZoom = (p.coerceAtLeast(10)) / 10f
                txtZoom.text = String.format(Locale.US, "Zoom: %.1fx", currentZoom)
                updateCamera()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        val txtStrength = findViewById<TextView>(R.id.txtStrength)
        findViewById<SeekBar>(R.id.seekStrength).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                toneStrength = p / 100f
                txtStrength.text = "Kuat Tone: $p%"
                updateCamera()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        val txtIso = findViewById<TextView>(R.id.txtIso)
        findViewById<SeekBar>(R.id.seekIso).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                currentIso = p
                txtIso.text = "ISO: $p"
                updateCamera()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        val txtShutter = findViewById<TextView>(R.id.txtShutter)
        findViewById<SeekBar>(R.id.seekShutter).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                currentShutterDiv = p
                txtShutter.text = "Shutter: 1/${p}s"
                updateCamera()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        val txtWb = findViewById<TextView>(R.id.txtWb)
        findViewById<SeekBar>(R.id.seekWb).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                currentKelvin = p
                txtWb.text = "WB: ${p}K"
                updateCamera()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        btnPhoto.setOnClickListener {
            triggerPhotoWithTimer()
        }

        btnRecord.setOnClickListener {
            if (!isRecording) startRecording(btnRecord) else stopRecording(btnRecord)
        }
    }

    private fun triggerPhotoWithTimer() {
        if (activeTimer != null) {
            cancelActiveTimer()
            Toast.makeText(this, "Timer dibatalkan", Toast.LENGTH_SHORT).show()
            return
        }

        val delaySeconds = timerOptions[timerIndex]
        if (delaySeconds == 0) {
            takePhoto()
            return
        }

        txtCountdown.visibility = View.VISIBLE
        txtCountdown.text = delaySeconds.toString()

        activeTimer = object : CountDownTimer(delaySeconds * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val secLeft = ((millisUntilFinished + 999L) / 1000L).toInt()
                txtCountdown.text = secLeft.toString()
            }

            override fun onFinish() {
                txtCountdown.visibility = View.GONE
                activeTimer = null
                takePhoto()
            }
        }.start()
    }

    private fun cancelActiveTimer() {
        activeTimer?.cancel()
        activeTimer = null
        txtCountdown.visibility = View.GONE
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_CAMERA,
            KeyEvent.KEYCODE_ENTER -> {
                if (isBtVideoMode) {
                    val btnRecord = findViewById<Button>(R.id.btnRecord)
                    if (!isRecording) startRecording(btnRecord) else stopRecording(btnRecord)
                } else {
                    triggerPhotoWithTimer()
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun checkPermissionsAndOpen() {
        val perms = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (perms.all { ActivityCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) {
            openBackCamera()
        } else {
            ActivityCompat.requestPermissions(this, perms, 100)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openBackCamera() {
        val camId = cameraManager.cameraIdList.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: "0"

        val characteristics = cameraManager.getCameraCharacteristics(camId)
        sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        activeArraySize = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)

        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)
        if (!jpegSizes.isNullOrEmpty()) {
            photoSize = jpegSizes.maxByOrNull { it.width * it.height } ?: Size(4000, 3000)
        }

        imageReader?.close()
        imageReader = ImageReader.newInstance(photoSize.width, photoSize.height, ImageFormat.JPEG, 2).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                image.close()
                saveJpegToGallery(bytes)
            }, backgroundHandler)
        }

        cameraManager.openCamera(camId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                cameraDevice = camera
                runOnUiThread { configureTransform(textureView.width, textureView.height) }
                startPreview()
            }
            override fun onDisconnected(camera: CameraDevice) { camera.close() }
            override fun onError(camera: CameraDevice, error: Int) {
                Toast.makeText(this@MainActivity, "Camera Error: $error", Toast.LENGTH_SHORT).show()
            }
        }, backgroundHandler)
    }

    private fun startPreview() {
        val camera = cameraDevice ?: return
        val st = textureView.surfaceTexture ?: return
        val readerSurface = imageReader?.surface ?: return
        st.setDefaultBufferSize(1920, 1080)
        val previewSurface = Surface(st)

        previewBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(previewSurface)
        }
        applyIspSettings(previewBuilder!!)

        camera.createCaptureSession(listOf(previewSurface, readerSurface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                captureSession = session
                session.setRepeatingRequest(previewBuilder!!.build(), null, backgroundHandler)
            }
            override fun onConfigureFailed(session: CameraCaptureSession) {}
        }, backgroundHandler)
    }

    private fun takePhoto() {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val readerSurface = imageReader?.surface ?: return

        try {
            val captureBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(readerSurface)
                set(CaptureRequest.JPEG_ORIENTATION, getMediaOrientationHint())
                set(CaptureRequest.JPEG_QUALITY, 98.toByte())
            }
            applyIspSettings(captureBuilder)
            session.capture(captureBuilder.build(), null, backgroundHandler)
        } catch (e: Exception) {
            Toast.makeText(this, "Gagal memotret: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveJpegToGallery(bytes: ByteArray) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "DirectSensor_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/DirectSensor")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return
        contentResolver.openOutputStream(uri)?.use { out ->
            out.write(bytes)
        }
        runOnUiThread {
            Toast.makeText(this, "Foto tersimpan di Pictures/DirectSensor", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyIspSettings(builder: CaptureRequest.Builder) {
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
        builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0.0f)

        activeArraySize?.let { rect ->
            val centerX = rect.width() / 2
            val centerY = rect.height() / 2
            val deltaX = (rect.width() / (2f * currentZoom)).toInt()
            val deltaY = (rect.height() / (2f * currentZoom)).toInt()
            val cropRect = Rect(
                centerX - deltaX,
                centerY - deltaY,
                centerX + deltaX,
                centerY + deltaY
            )
            builder.set(CaptureRequest.SCALER_CROP_REGION, cropRect)
        }

        builder.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            if (isEisOn) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        )

        builder.set(
            CaptureRequest.SHADING_MODE,
            if (isLscOn) CaptureRequest.SHADING_MODE_HIGH_QUALITY
            else CaptureRequest.SHADING_MODE_OFF
        )

        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, currentIso)
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, 1_000_000_000L / currentShutterDiv)

        builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
        builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, buildColorGains())
        builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, buildColorMatrix())
    }

    private fun buildColorGains(): RggbChannelVector {
        val kFactor = (currentKelvin - 2500f) / 5500f
        var r = 1.05f + (kFactor * 1.35f)
        var g = 1.0f
        var b = 2.35f - (kFactor * 1.25f)

        when (toneIndex) {
            1 -> { g += 0.22f * toneStrength; r -= 0.08f * toneStrength }
            2 -> { r += 0.25f * toneStrength; b -= 0.20f * toneStrength }
            3 -> { b += 0.20f * toneStrength; r += 0.15f * toneStrength }
        }
        return RggbChannelVector(r.coerceAtLeast(0.5f), g, g, b.coerceAtLeast(0.5f))
    }

    private fun buildColorMatrix(): ColorSpaceTransform {
        val s = toneStrength
        val elements = when (toneIndex) {
            1 -> intArrayOf(
                90, 100, 10, 100, 0, 100,
                -5, 100, 112, 100, -5, 100,
                0, 100, 5, 100, 95, 100
            )
            2 -> intArrayOf(
                110, 100, -5, 100, -5, 100,
                5, 100, 100, 100, -5, 100,
                -8, 100, 0, 100, 92, 100
            )
            3 -> intArrayOf(
                115, 100, -10, 100, -5, 100,
                -5, 100, 102, 100, 5, 100,
                -10, 100, 10, 100, 110, 100
            )
            else -> intArrayOf(
                95, 100, 5, 100, 0, 100,
                0, 100, 100, 100, 0, 100,
                0, 100, 5, 100, 95, 100
            )
        }
        val rationals = Array(9) { i ->
            val target = elements[i * 2]
            val neutral = if (i % 4 == 0) 100 else 0
            val blended = (neutral + (target - neutral) * s).toInt()
            Rational(blended, 100)
        }
        return ColorSpaceTransform(rationals)
    }

    private fun updateCamera() {
        val b = previewBuilder ?: return
        val s = captureSession ?: return
        applyIspSettings(b)
        try { s.setRepeatingRequest(b.build(), null, backgroundHandler) } catch (_: Exception) {}
    }

    private fun getMediaOrientationHint(): Int {
        val displayDegrees = when (getDisplayRotation()) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        var orientation = (sensorOrientation - displayDegrees + 360) % 360
        if (isFlipOn) {
            orientation = (orientation + 180) % 360
        }
        return orientation
    }

    private fun startRecording(btn: Button) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "DirectSensor_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/DirectSensor")
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return
        recordingPfd = contentResolver.openFileDescriptor(uri, "w") ?: return

        mediaRecorder = MediaRecorder().apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(recordingPfd!!.fileDescriptor)
            setVideoEncodingBitRate(24_000_000)
            setVideoFrameRate(30)
            setVideoSize(1920, 1080)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setOrientationHint(getMediaOrientationHint())
            prepare()
        }

        val camera = cameraDevice ?: return
        val previewSurface = Surface(textureView.surfaceTexture)
        val recSurface = mediaRecorder!!.surface

        previewBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(previewSurface)
            addTarget(recSurface)
        }
        applyIspSettings(previewBuilder!!)

        camera.createCaptureSession(listOf(previewSurface, recSurface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                captureSession = session
                session.setRepeatingRequest(previewBuilder!!.build(), null, backgroundHandler)
                mediaRecorder?.start()
                isRecording = true
                runOnUiThread { btn.text = "STOP" }
            }
            override fun onConfigureFailed(session: CameraCaptureSession) {}
        }, backgroundHandler)
    }

    private fun stopRecording(btn: Button) {
        try {
            captureSession?.stopRepeating()
            captureSession?.abortCaptures()
        } catch (_: Exception) {}

        try {
            mediaRecorder?.stop()
        } catch (_: Exception) {}

        try {
            mediaRecorder?.reset()
            mediaRecorder?.release()
        } catch (_: Exception) {}

        try {
            recordingPfd?.close()
        } catch (_: Exception) {}

        mediaRecorder = null
        recordingPfd = null
        isRecording = false
        btn.text = "REC"
        startPreview()
        Toast.makeText(this, "Video tersimpan di Movies/DirectSensor", Toast.LENGTH_LONG).show()
    }

    override fun onResume() {
        super.onResume()
        isProcessingPeaking = false
        backgroundThread = HandlerThread("CamBg").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)

        if (peakingMode != 3) {
            focusPeakingOverlay.visibility = View.VISIBLE
            focusPeakingOverlay.isPeakingEnabled = true
        }

        if (textureView.isAvailable) {
            configureTransform(textureView.width, textureView.height)
            checkPermissionsAndOpen()
        }
    }

    override fun onPause() {
        if (isRecording) {
            stopRecording(findViewById(R.id.btnRecord))
        }
        cancelActiveTimer()
        isProcessingPeaking = false
        cameraDevice?.close()
        imageReader?.close()
        backgroundThread?.quitSafely()
        super.onPause()
    }
}
