package com.robotx30.controlcameraptz

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

class WatermarkedVideoRecorder(
    private val context: Context,
    private val viewContainer: View,
    private val outputFile: File
) {
    private var mediaCodec: MediaCodec? = null
    private var mediaMuxer: MediaMuxer? = null
    private var inputSurface: Surface? = null
    private var recordingJob: Job? = null
    private var isRecording = false
    private var trackIndex = -1
    private var muxerStarted = false

    fun start() {
        try {
            val width = if (viewContainer.width > 0) viewContainer.width else 1280
            val height = if (viewContainer.height > 0) viewContainer.height else 720
            val encWidth = (width / 2) * 2
            val encHeight = (height / 2) * 2

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encWidth, encHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 3000000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 20)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            mediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = createInputSurface()
                start()
            }

            mediaMuxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            isRecording = true

            recordingJob = CoroutineScope(Dispatchers.IO).launch {
                val bufferInfo = MediaCodec.BufferInfo()
                val frameIntervalMs = 50L

                while (isRecording) {
                    val startTime = System.currentTimeMillis()
                    try {
                        val canvas = inputSurface?.lockCanvas(null)
                        if (canvas != null) {
                            drawFrameWithPixelCopy(canvas, encWidth, encHeight)
                            inputSurface?.unlockCanvasAndPost(canvas)
                        }
                        drainEncoder(bufferInfo, false)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }

                    val elapsed = System.currentTimeMillis() - startTime
                    if (elapsed < frameIntervalMs) {
                        delay(frameIntervalMs - elapsed)
                    }
                }

                drainEncoder(bufferInfo, true)
                release()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            isRecording = false
        }
    }

    private suspend fun drawFrameWithPixelCopy(canvas: Canvas, encWidth: Int, encHeight: Int) {
        try {
            var drawnVideo = false
            val surfaceView = findSurfaceView(viewContainer)
            if (surfaceView != null && surfaceView.width > 0 && surfaceView.height > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val bitmap = Bitmap.createBitmap(surfaceView.width, surfaceView.height, Bitmap.Config.ARGB_8888)
                val latch = java.util.concurrent.CountDownLatch(1)
                PixelCopy.request(surfaceView, bitmap, { result ->
                    if (result == PixelCopy.SUCCESS) {
                        canvas.drawBitmap(bitmap, null, Rect(0, 0, encWidth, encHeight), null)
                        drawnVideo = true
                    }
                    latch.countDown()
                }, Handler(Looper.getMainLooper()))
                try {
                    latch.await(35, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            if (!drawnVideo) {
                canvas.drawColor(Color.parseColor("#12161A"))
            }
            withContext(Dispatchers.Main) {
                viewContainer.draw(canvas)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun drainEncoder(bufferInfo: MediaCodec.BufferInfo, endOfStream: Boolean) {
        val codec = mediaCodec ?: return
        val muxer = mediaMuxer ?: return

        if (endOfStream) {
            try {
                codec.signalEndOfInputStream()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        while (true) {
            val outputBufferId = codec.dequeueOutputBuffer(bufferInfo, 10000)
            if (outputBufferId == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break
            } else if (outputBufferId == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxerStarted) break
                val newFormat = codec.outputFormat
                trackIndex = muxer.addTrack(newFormat)
                muxer.start()
                muxerStarted = true
            } else if (outputBufferId < 0) {
                // ignore
            } else {
                val encodedData = codec.getOutputBuffer(outputBufferId) ?: continue
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    bufferInfo.size = 0
                }
                if (bufferInfo.size != 0) {
                    if (muxerStarted) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        muxer.writeSampleData(trackIndex, encodedData, bufferInfo)
                    }
                }
                codec.releaseOutputBuffer(outputBufferId, false)
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            }
        }
    }

    fun stop() {
        isRecording = false
        try {
            recordingJob?.cancel()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun release() {
        try {
            mediaCodec?.stop()
            mediaCodec?.release()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            if (muxerStarted) {
                mediaMuxer?.stop()
            }
            mediaMuxer?.release()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}

class MainActivity : AppCompatActivity() {

    private lateinit var libVLC: LibVLC
    private var mediaPlayerRgb: MediaPlayer? = null
    private var mediaPlayerThermal: MediaPlayer? = null
    private val ptzController = PTZController()
    private var isRecording = false
    private var hideReadingRunnable: Runnable? = null
    private var ptzJob: Job? = null
    private var thermalJob: Job? = null
    private var videoRecorder: WatermarkedVideoRecorder? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        hideSystemUI()

        checkPermissions()
        setupViewModes()
        setupSwitches()
        setupTouchPad()
        setupRecordButton()
        setupPanelToggle()
        setupIpField()
        setupThermalTapListener()
        initLibVlcStreams()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemUI()
        }
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUI() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.hide(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun checkPermissions() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            val permissions = arrayOf(
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                android.Manifest.permission.READ_EXTERNAL_STORAGE
            )
            val needed = permissions.filter {
                checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }
            if (needed.isNotEmpty()) {
                requestPermissions(needed.toTypedArray(), 101)
            }
        }
    }

    /**
     * Configura el selector de modos de visualización en el Spinner superior (`spinnerViewMode`).
     *
     * Modos soportados:
     * - **0 (RGB):** Muestra el canal óptico/RGB a pantalla completa (`frameRgb` visible, `frameThermal` oculto).
     * - **1 (Thermal):** Muestra el flujo térmico a pantalla completa 100% (`frameRgb` oculto, `frameThermal` visible con `weight = 1f`), asegurando la reproducción activa del reproductor térmico.
     * - **2 (Dual Split):** Muestra ambas transmisiones lado a lado (`frameRgb` y `frameThermal` visibles con `weight = 1f` cada uno).
     */
    private fun setupViewModes() {
        val spinnerView = findViewById<Spinner>(R.id.spinnerViewMode)
        val frameRgb = findViewById<FrameLayout>(R.id.frameRgb)
        val frameThermal = findViewById<FrameLayout>(R.id.frameThermal)

        val options = arrayOf("RGB", "Thermal", "Dual Split")
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, options)
        spinnerView.adapter = adapter

        spinnerView.setSelection(0)

        spinnerView.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val paramsRgb = frameRgb.layoutParams as LinearLayout.LayoutParams
                val paramsThermal = frameThermal.layoutParams as LinearLayout.LayoutParams

                when (position) {
                    0 -> { // RGB Fullscreen
                        frameRgb.visibility = View.VISIBLE
                        frameThermal.visibility = View.GONE
                        paramsRgb.weight = 1f
                        paramsThermal.weight = 0f
                        frameRgb.layoutParams = paramsRgb
                        frameThermal.layoutParams = paramsThermal
                        mediaPlayerRgb?.play()
                        findViewById<VLCVideoLayout>(R.id.videoRgb)?.post {
                            findViewById<VLCVideoLayout>(R.id.videoRgb)?.requestLayout()
                        }
                    }
                    1 -> { // Thermal Fullscreen
                        frameRgb.visibility = View.GONE
                        frameThermal.visibility = View.VISIBLE
                        paramsRgb.weight = 0f
                        paramsThermal.weight = 1f
                        frameRgb.layoutParams = paramsRgb
                        frameThermal.layoutParams = paramsThermal
                        mediaPlayerThermal?.play()
                        findViewById<VLCVideoLayout>(R.id.videoThermal)?.post {
                            findViewById<VLCVideoLayout>(R.id.videoThermal)?.requestLayout()
                            frameThermal.requestLayout()
                            findViewById<View>(R.id.videoContainer)?.requestLayout()
                        }
                    }
                    2 -> { // Dual Split
                        frameRgb.visibility = View.VISIBLE
                        frameThermal.visibility = View.VISIBLE
                        paramsRgb.weight = 1f
                        paramsThermal.weight = 1f
                        frameRgb.layoutParams = paramsRgb
                        frameThermal.layoutParams = paramsThermal
                        mediaPlayerRgb?.play()
                        mediaPlayerThermal?.play()
                        findViewById<VLCVideoLayout>(R.id.videoRgb)?.post {
                            findViewById<VLCVideoLayout>(R.id.videoRgb)?.requestLayout()
                        }
                        findViewById<VLCVideoLayout>(R.id.videoThermal)?.post {
                            findViewById<VLCVideoLayout>(R.id.videoThermal)?.requestLayout()
                        }
                    }
                }
                findViewById<View>(R.id.videoContainer)?.requestLayout()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    /**
     * Comprueba si el modo térmico está activo (ya sea en modo Thermal Fullscreen o Dual Split).
     *
     * @return `true` si la vista térmica está visible para lectura de temperatura táctil; `false` en caso contrario.
     */
    private fun isThermalModeActive(): Boolean {
        val spinnerView = findViewById<Spinner>(R.id.spinnerViewMode)
        return spinnerView?.selectedItemPosition == 1 || spinnerView?.selectedItemPosition == 2
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupThermalTapListener() {
        val touchOverlay = findViewById<View>(R.id.thermalTouchOverlay) ?: return
        val tvReading = findViewById<TextView>(R.id.tvThermalReading) ?: return
        val switchHideData = findViewById<SwitchMaterial>(R.id.switchHideData)

        touchOverlay.setOnTouchListener { v, event ->
            if (!isThermalModeActive()) {
                return@setOnTouchListener false
            }

            when (event.action) {
                MotionEvent.ACTION_DOWN -> true
                MotionEvent.ACTION_UP -> {
                    if (switchHideData?.isChecked == true) {
                        tvReading.visibility = View.GONE
                        return@setOnTouchListener true
                    }

                    val point = mapViewTapToSensorPoint(
                        touchX = event.x,
                        touchY = event.y,
                        viewWidth = v.width,
                        viewHeight = v.height,
                        sensorWidth = 640,
                        sensorHeight = 512
                    )

                    android.util.Log.d(
                        "ThermalTap",
                        "Tap en visor térmico (${event.x}, ${event.y}) -> Mapeado exacto a Sensor 640x512: (${point.x}, ${point.y})"
                    )

                    onThermalPointTapped(point.x, point.y, tvReading)
                    v.performClick()
                    true
                }
                else -> true
            }
        }
    }

    /**
     * Consulta la temperatura radiométrica del punto seleccionado en el sensor térmico y actualiza la UI.
     *
     * Muestra la temperatura puntual junto con el rango mínimo y máximo de la escena cuando la cámara
     * los provee, gestiona la cancelación de tareas previas para evitar condiciones de carrera,
     * respeta el conmutador de ocultamiento de datos (`switchHideData`) y programa
     * el ocultamiento automático tras 4 segundos.
     *
     * @param sensorX Coordenada X en el sensor térmico (`0..639`).
     * @param sensorY Coordenada Y en el sensor térmico (`0..511`).
     * @param tvReading Componente TextView para mostrar el resultado térmico.
     */
    @SuppressLint("SetTextI18n")
    private fun onThermalPointTapped(sensorX: Int, sensorY: Int, tvReading: TextView) {
        val switchHideData = findViewById<SwitchMaterial>(R.id.switchHideData)
        if (switchHideData?.isChecked == true) {
            tvReading.visibility = View.GONE
            return
        }

        updatePtzCredentialsFromUi()

        // Cancelar consulta térmica previa en vuelo para prevenir condiciones de carrera en UI
        thermalJob?.cancel()
        thermalJob = lifecycleScope.launch(Dispatchers.Main) {
            val result = ptzController.getSpotTemperature(sensorX, sensorY)

            if (switchHideData?.isChecked == true) {
                tvReading.visibility = View.GONE
                return@launch
            }

            if (result.temperature != null && result.temperature.isFinite()) {
                val tempC = result.temperature
                val formattedTemp = String.format(Locale.getDefault(), "%.1f", tempC)

                val textToShow = if (result.minTemp != null && result.minTemp.isFinite() && result.maxTemp != null && result.maxTemp.isFinite()) {
                    val minF = String.format(Locale.getDefault(), "%.1f", result.minTemp)
                    val maxF = String.format(Locale.getDefault(), "%.1f", result.maxTemp)
                    "Spot: ${formattedTemp}°C\nMin: ${minF}°C | Max: ${maxF}°C"
                } else {
                    "${formattedTemp}°C"
                }

                tvReading.text = textToShow
                tvReading.visibility = View.VISIBLE
            } else {
                tvReading.text = "Temperatura: No disponible"
                tvReading.visibility = View.VISIBLE
            }

            hideReadingRunnable?.let { tvReading.removeCallbacks(it) }
            hideReadingRunnable = Runnable {
                tvReading.visibility = View.GONE
            }.also {
                tvReading.postDelayed(it, 4000L)
            }
        }
    }

    private fun setupPanelToggle() {
        val controlPanel = findViewById<View>(R.id.controlPanel)
        val btnTogglePanel = findViewById<Button>(R.id.btnTogglePanel)
        val btnShowPanelFloating = findViewById<Button>(R.id.btnShowPanelFloating)

        fun hidePanel() {
            controlPanel?.visibility = View.GONE
            btnShowPanelFloating?.visibility = View.VISIBLE
            btnTogglePanel?.text = "SHOW PANEL ◀"
            Toast.makeText(this, "Fullscreen Video", Toast.LENGTH_SHORT).show()
        }

        fun showPanel() {
            controlPanel?.visibility = View.VISIBLE
            btnShowPanelFloating?.visibility = View.GONE
            btnTogglePanel?.text = "HIDE PANEL ▶"
        }

        btnTogglePanel?.setOnClickListener {
            if (controlPanel?.visibility == View.VISIBLE) {
                hidePanel()
            } else {
                showPanel()
            }
        }

        btnShowPanelFloating?.setOnClickListener {
            showPanel()
        }
    }

    private fun setupSwitches() {
        val switchHideData = findViewById<SwitchMaterial>(R.id.switchHideData)
        val overlayCh1 = findViewById<LinearLayout>(R.id.overlayCh1)
        val overlayCh2 = findViewById<LinearLayout>(R.id.overlayCh2)
        val tvReading = findViewById<TextView>(R.id.tvThermalReading)

        switchHideData.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                thermalJob?.cancel()
                overlayCh1.visibility = View.GONE
                overlayCh2.visibility = View.GONE
                tvReading?.visibility = View.GONE
            } else {
                overlayCh1.visibility = View.VISIBLE
                overlayCh2.visibility = View.VISIBLE
            }
        }
    }

    private fun setupIpField() {
        val etIp = findViewById<EditText>(R.id.etIpVideo)
        if (etIp.text.isEmpty() || etIp.text.toString() == "rtsp://192.168.1.108:554") {
            etIp.setText("rtsp://admin:admin@192.168.1.108:554")
        }

        etIp.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_NULL) {
                updatePtzCredentialsFromUi()
                reloadStreams()
                true
            } else {
                false
            }
        }
    }

    private fun setupTouchPad() {
        setupPtzButton(R.id.btnUp, "Up")
        setupPtzButton(R.id.btnDown, "Down")
        setupPtzButton(R.id.btnLeft, "Left")
        setupPtzButton(R.id.btnRight, "Right")

        setupPtzButton(R.id.btnUpLeft, "LeftUp")
        setupPtzButton(R.id.btnUpRight, "RightUp")
        setupPtzButton(R.id.btnDownLeft, "LeftDown")
        setupPtzButton(R.id.btnDownRight, "RightDown")

        setupPtzButton(R.id.btnZoomIn, "ZoomTele")
        setupPtzButton(R.id.btnZoomOut, "ZoomWide")

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            updatePtzCredentialsFromUi()
            ptzJob?.cancel()
            ptzJob = lifecycleScope.launch(Dispatchers.IO) {
                ptzController.stopMove("Up")
            }
        }

        findViewById<Button>(R.id.btnTakeFoto).setOnClickListener {
            takeDualPhoto()
        }
    }

    private fun setupRecordButton() {
        val btnRecord = findViewById<Button>(R.id.btnRecordVideo)
        btnRecord.setOnClickListener {
            if (!isRecording) {
                startRecording()
            } else {
                stopRecording()
            }
        }
    }

    private fun startRecording() {
        try {
            @Suppress("DEPRECATION")
            val publicMoviesDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "ControlCameraPTZ")
            if (!publicMoviesDir.exists()) {
                publicMoviesDir.mkdirs()
            }

            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
            val mp4File = File(publicMoviesDir, "PTZ_Record_$timestamp.mp4")

            val videoContainer = findViewById<View>(R.id.videoContainer)
            videoRecorder = WatermarkedVideoRecorder(this, videoContainer, mp4File)
            videoRecorder?.start()

            // Activar grabación nativa RTSP de LibVLC en la carpeta Movies (cero pantalla negra)
            mediaPlayerRgb?.record(publicMoviesDir.absolutePath)
            if (findViewById<FrameLayout>(R.id.frameThermal).visibility == View.VISIBLE) {
                mediaPlayerThermal?.record(publicMoviesDir.absolutePath)
            }

            isRecording = true
            val btnRecord = findViewById<Button>(R.id.btnRecordVideo)
            btnRecord.text = "⏹ STOP RECORDING"
            btnRecord.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#AA2222"))
            Toast.makeText(this, "🔴 Recording video to Movies/ControlCameraPTZ", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "Recording error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopRecording() {
        try {
            videoRecorder?.stop()
            videoRecorder = null
            mediaPlayerRgb?.record(null)
            mediaPlayerThermal?.record(null)
            isRecording = false

            val btnRecord = findViewById<Button>(R.id.btnRecordVideo)
            btnRecord.text = "🔴 RECORD VIDEO"
            btnRecord.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#1E2328"))

            @Suppress("DEPRECATION")
            val publicMoviesDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "ControlCameraPTZ")
            if (publicMoviesDir.exists()) {
                val files = publicMoviesDir.listFiles()
                if (files != null && files.isNotEmpty()) {
                    val latestFile = files.maxByOrNull { it.lastModified() }
                    if (latestFile != null) {
                        MediaScannerConnection.scanFile(this, arrayOf(latestFile.absolutePath), arrayOf("video/mp4")) { path, _ ->
                            runOnUiThread {
                                Toast.makeText(this, "💾 Video saved: $path", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                } else {
                    Toast.makeText(this, "💾 Recording stopped", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "Stop recording error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPtzButton(buttonId: Int, code: String) {
        val button = findViewById<Button>(buttonId) ?: return
        button.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    updatePtzCredentialsFromUi()
                    ptzJob?.cancel()
                    ptzJob = lifecycleScope.launch(Dispatchers.IO) {
                        val result = ptzController.startMove(code, 8)
                        if (result != "OK") {
                            withContext(Dispatchers.Main) {
                                Toast.makeText(this@MainActivity, "PTZ: $result", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    ptzJob?.cancel()
                    ptzJob = lifecycleScope.launch(Dispatchers.IO) {
                        ptzController.stopMove(code)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun updatePtzCredentialsFromUi() {
        try {
            val input = findViewById<EditText>(R.id.etIpVideo).text.toString().trim()
            if (input.isNotEmpty()) {
                if (input.contains("@")) {
                    val userPassPart = input.split("@")[0].replace("rtsp://", "").replace("http://", "")
                    if (userPassPart.contains(":")) {
                        ptzController.username = userPassPart.split(":")[0]
                        ptzController.password = userPassPart.split(":")[1]
                    }
                }
                ptzController.cameraIp = input
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun getStreamUrl(channel: Int): String {
        val input = findViewById<EditText>(R.id.etIpVideo).text.toString().trim()
        if (input.isEmpty()) {
            return "rtsp://admin:admin@192.168.1.108:554/cam/realmonitor?channel=$channel&subtype=0"
        }

        if (input.contains("channel=")) {
            return input.replace(Regex("channel=\\d+"), "channel=$channel")
        }

        var clean = input
        if (!clean.startsWith("rtsp://") && !clean.startsWith("http://")) {
            clean = "rtsp://$clean"
        }

        val scheme = clean.substringBefore("://")
        val rest = clean.substringAfter("://")
        val hostAndPort = rest.substringBefore("/")

        val host = hostAndPort.substringBefore(":")
        val port = if (hostAndPort.contains(":")) hostAndPort.substringAfter(":") else "554"

        return "$scheme://$host:$port/cam/realmonitor?channel=$channel&subtype=0"
    }

    private fun reloadStreams() {
        val urlOptical = getStreamUrl(1) // Channel 1 = Optical / RGB
        val urlThermal = getStreamUrl(2) // Channel 2 = Thermal

        mediaPlayerRgb?.media = Media(libVLC, Uri.parse(urlOptical)).apply {
            setHWDecoderEnabled(true, false)
        }
        mediaPlayerRgb?.play()

        mediaPlayerThermal?.media = Media(libVLC, Uri.parse(urlThermal)).apply {
            setHWDecoderEnabled(true, false)
        }
        mediaPlayerThermal?.play()

        Toast.makeText(this, "Reconnecting RTSP streams...", Toast.LENGTH_SHORT).show()
    }

    private fun takeDualPhoto() {
        updatePtzCredentialsFromUi()
        lifecycleScope.launch(Dispatchers.IO) {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())

            val bytesRgb = ptzController.takeSnapshot(1)
            var bitmapRgb: Bitmap? = null
            if (bytesRgb == null) {
                withContext(Dispatchers.Main) {
                    val layoutRgb = findViewById<VLCVideoLayout>(R.id.videoRgb)
                    bitmapRgb = captureViewBitmap(layoutRgb)
                }
            }
            val savedRgb = saveToGallery(bytesRgb, bitmapRgb, "PTZ_RGB_$timestamp.jpg")

            val bytesThermal = ptzController.takeSnapshot(2)
            var bitmapThermal: Bitmap? = null
            if (bytesThermal == null) {
                withContext(Dispatchers.Main) {
                    val layoutThermal = findViewById<VLCVideoLayout>(R.id.videoThermal)
                    bitmapThermal = captureViewBitmap(layoutThermal)
                }
            }
            val savedThermal = saveToGallery(bytesThermal, bitmapThermal, "PTZ_Thermal_$timestamp.jpg")

            withContext(Dispatchers.Main) {
                if (savedRgb && savedThermal) {
                    Toast.makeText(
                        this@MainActivity,
                        "📷 Photos saved",
                        Toast.LENGTH_LONG
                    ).show()
                } else if (savedRgb || savedThermal) {
                    Toast.makeText(
                        this@MainActivity,
                        "📷 Photo saved",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "⚠️ Error saving screenshots",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun addGeniaWatermark(srcBitmap: Bitmap): Bitmap {
        return try {
            val mutableBitmap = srcBitmap.copy(Bitmap.Config.ARGB_8888, true)
            val canvas = Canvas(mutableBitmap)
            val logoDrawable = ContextCompat.getDrawable(this, R.drawable.genia_logo)
            if (logoDrawable != null) {
                val watermarkWidth = (srcBitmap.width * 0.22).toInt()
                val watermarkHeight = (watermarkWidth * 0.25).toInt()
                val margin = (srcBitmap.width * 0.02).toInt()
                logoDrawable.setBounds(margin, margin, margin + watermarkWidth, margin + watermarkHeight)
                logoDrawable.draw(canvas)
            }
            mutableBitmap
        } catch (e: Exception) {
            srcBitmap
        }
    }

    private fun saveToGallery(
        bytes: ByteArray?,
        bitmap: Bitmap?,
        filename: String
    ): Boolean {
        val finalBitmap = if (bitmap != null) {
            addGeniaWatermark(bitmap)
        } else if (bytes != null) {
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (decoded != null) addGeniaWatermark(decoded) else null
        } else {
            val view = findViewById<View>(R.id.videoContainer)
            val fallback = getFallbackBitmap(view)
            addGeniaWatermark(fallback)
        }

        val finalBytes = if (finalBitmap != null) {
            val stream = ByteArrayOutputStream()
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream)
            stream.toByteArray()
        } else {
            bytes
        } ?: return false

        return try {
            @Suppress("DEPRECATION")
            val publicPicturesDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "ControlCameraPTZ")
            if (!publicPicturesDir.exists()) {
                publicPicturesDir.mkdirs()
            }

            val imageFile = File(publicPicturesDir, filename)
            FileOutputStream(imageFile).use { out ->
                out.write(finalBytes)
            }

            MediaScannerConnection.scanFile(this, arrayOf(imageFile.absolutePath), arrayOf("image/jpeg")) { _, _ -> }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val resolver = contentResolver
                    val contentValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ControlCameraPTZ")
                    }
                    val imageUri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
                    if (imageUri != null) {
                        resolver.openOutputStream(imageUri)?.use { out ->
                            out.write(finalBytes)
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    private suspend fun captureViewBitmap(view: View): Bitmap? = suspendCancellableCoroutine { continuation ->
        if (view.width <= 0 || view.height <= 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            continuation.resume(getFallbackBitmap(view))
            return@suspendCancellableCoroutine
        }

        val surfaceView = findSurfaceView(view)
        if (surfaceView != null) {
            val bitmap = Bitmap.createBitmap(surfaceView.width, surfaceView.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(
                surfaceView,
                bitmap,
                { result ->
                    if (result == PixelCopy.SUCCESS) {
                        continuation.resume(bitmap)
                    } else {
                        continuation.resume(getFallbackBitmap(view))
                    }
                },
                Handler(Looper.getMainLooper())
            )
        } else {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            val location = IntArray(2)
            view.getLocationInWindow(location)
            val rect = Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
            PixelCopy.request(
                window,
                rect,
                bitmap,
                { result ->
                    if (result == PixelCopy.SUCCESS) {
                        continuation.resume(bitmap)
                    } else {
                        continuation.resume(getFallbackBitmap(view))
                    }
                },
                Handler(Looper.getMainLooper())
            )
        }
    }

    private fun getFallbackBitmap(view: View): Bitmap {
        val w = if (view.width > 0) view.width else 1280
        val h = if (view.height > 0) view.height else 720
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.parseColor("#12161A"))
        view.draw(canvas)
        return bitmap
    }

    private fun findSurfaceView(view: View): SurfaceView? {
        if (view is SurfaceView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = findSurfaceView(view.getChildAt(i))
                if (child != null) return child
            }
        }
        return null
    }

    private fun initLibVlcStreams() {
        val options = ArrayList<String>().apply {
            add("--network-caching=150")
            add("--rtsp-tcp")
        }

        libVLC = LibVLC(this, options)

        val url1 = getStreamUrl(1)
        val url2 = getStreamUrl(2)

        val layoutRgb = findViewById<VLCVideoLayout>(R.id.videoRgb)
        mediaPlayerRgb = MediaPlayer(libVLC).apply {
            attachViews(layoutRgb, null, false, false)
            media = Media(libVLC, Uri.parse(url1)).apply {
                setHWDecoderEnabled(true, false)
            }
            play()
        }

        val layoutThermal = findViewById<VLCVideoLayout>(R.id.videoThermal)
        mediaPlayerThermal = MediaPlayer(libVLC).apply {
            attachViews(layoutThermal, null, false, false)
            media = Media(libVLC, Uri.parse(url2)).apply {
                setHWDecoderEnabled(true, false)
            }
            play()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mediaPlayerRgb?.release()
        mediaPlayerThermal?.release()
        libVLC.release()
    }
}
