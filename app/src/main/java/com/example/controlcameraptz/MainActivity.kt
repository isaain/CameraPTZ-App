package com.robotx30.controlcameraptz

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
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

class MainActivity : AppCompatActivity() {

    private lateinit var libVLC: LibVLC
    private var mediaPlayerRgb: MediaPlayer? = null
    private var mediaPlayerThermal: MediaPlayer? = null
    private val ptzController = PTZController()
    private var isRecording = false
    private var isDarkMode = true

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
        setupThemeToggle()
        setupIpField()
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

    private fun setupViewModes() {
        val spinnerView = findViewById<Spinner>(R.id.spinnerViewMode)
        val frameRgb = findViewById<FrameLayout>(R.id.frameRgb)
        val frameThermal = findViewById<FrameLayout>(R.id.frameThermal)

        val options = arrayOf("RGB (Full)", "Thermal (Full)", "Dual Split")
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, options)
        spinnerView.adapter = adapter

        // Default: RGB Fullscreen
        spinnerView.setSelection(0)

        spinnerView.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                when (position) {
                    0 -> { // RGB Fullscreen
                        frameRgb.visibility = View.VISIBLE
                        frameThermal.visibility = View.GONE
                    }
                    1 -> { // Thermal Fullscreen
                        frameRgb.visibility = View.GONE
                        frameThermal.visibility = View.VISIBLE
                    }
                    2 -> { // Dual Split
                        frameRgb.visibility = View.VISIBLE
                        frameThermal.visibility = View.VISIBLE
                    }
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun setupThemeToggle() {
        val btnToggleTheme = findViewById<Button>(R.id.btnToggleTheme)
        btnToggleTheme?.setOnClickListener {
            isDarkMode = !isDarkMode
            applyTheme(isDarkMode)
        }
    }

    private fun applyTheme(dark: Boolean) {
        val rootLayout = findViewById<View>(R.id.rootLayout)
        val topBar = findViewById<View>(R.id.topBar)
        val controlPanel = findViewById<View>(R.id.controlPanel)
        val btnToggleTheme = findViewById<Button>(R.id.btnToggleTheme)
        val etIp = findViewById<EditText>(R.id.etIpVideo)

        val tvViewLabel = findViewById<TextView>(R.id.tvViewLabel)
        val tvHideDataLabel = findViewById<TextView>(R.id.tvHideDataLabel)
        val tvAiLabel = findViewById<TextView>(R.id.tvAiLabel)
        val tvOptMagLabel = findViewById<TextView>(R.id.tvOptMagLabel)
        val tvOptMagValue = findViewById<TextView>(R.id.tvOptMagValue)

        if (dark) {
            rootLayout?.setBackgroundColor(Color.parseColor("#121212"))
            topBar?.setBackgroundColor(Color.parseColor("#16191C"))
            controlPanel?.setBackgroundColor(Color.parseColor("#16191C"))
            etIp?.setBackgroundColor(Color.parseColor("#1E2328"))
            etIp?.setTextColor(Color.parseColor("#00FF88"))

            tvViewLabel?.setTextColor(Color.parseColor("#AAAAAA"))
            tvHideDataLabel?.setTextColor(Color.parseColor("#AAAAAA"))
            tvAiLabel?.setTextColor(Color.parseColor("#AAAAAA"))
            tvOptMagLabel?.setTextColor(Color.parseColor("#888888"))
            tvOptMagValue?.setTextColor(Color.parseColor("#FFFFFF"))

            btnToggleTheme?.text = "☀️ LIGHT"
        } else {
            rootLayout?.setBackgroundColor(Color.parseColor("#EAECEF"))
            topBar?.setBackgroundColor(Color.parseColor("#FFFFFF"))
            controlPanel?.setBackgroundColor(Color.parseColor("#FFFFFF"))
            etIp?.setBackgroundColor(Color.parseColor("#E1E4E8"))
            etIp?.setTextColor(Color.parseColor("#007ACC"))

            tvViewLabel?.setTextColor(Color.parseColor("#333333"))
            tvHideDataLabel?.setTextColor(Color.parseColor("#333333"))
            tvAiLabel?.setTextColor(Color.parseColor("#333333"))
            tvOptMagLabel?.setTextColor(Color.parseColor("#666666"))
            tvOptMagValue?.setTextColor(Color.parseColor("#121212"))

            btnToggleTheme?.text = "🌙 DARK"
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
            Toast.makeText(this, "Control Panel Hidden (100% Fullscreen Video)", Toast.LENGTH_SHORT).show()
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

        switchHideData.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                overlayCh1.visibility = View.GONE
                overlayCh2.visibility = View.GONE
            } else {
                overlayCh1.visibility = View.VISIBLE
                overlayCh2.visibility = View.VISIBLE
            }
        }

        val switchAi = findViewById<SwitchMaterial>(R.id.switchAi)
        switchAi.setOnCheckedChangeListener { _, isChecked ->
            val msg = if (isChecked) "AI Detection Enabled" else "AI Detection Disabled"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupIpField() {
        val etIp = findViewById<EditText>(R.id.etIpVideo)
        if (etIp.text.isEmpty() || etIp.text.toString() == "rtsp://192.168.1.108:554") {
            etIp.setText("rtsp://admin:admin123@192.168.1.108:554")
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
        // Continuous touch movement (Press & Hold to move, Release to stop)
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
            CoroutineScope(Dispatchers.Main).launch { ptzController.stopMove("Up") }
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

            val successRgb = mediaPlayerRgb?.record(publicMoviesDir.absolutePath) ?: false

            var successThermal = false
            if (findViewById<FrameLayout>(R.id.frameThermal).visibility == View.VISIBLE) {
                successThermal = mediaPlayerThermal?.record(publicMoviesDir.absolutePath) ?: false
            }

            if (successRgb || successThermal || mediaPlayerRgb != null) {
                isRecording = true
                val btnRecord = findViewById<Button>(R.id.btnRecordVideo)
                btnRecord.text = "⏹ STOP RECORDING"
                btnRecord.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#AA2222"))
                Toast.makeText(this, "🔴 Recording video to Movies / ControlCameraPTZ...", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "⚠️ Connect camera to start recording", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "Recording error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopRecording() {
        try {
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
                    val paths = files.map { it.absolutePath }.toTypedArray()
                    MediaScannerConnection.scanFile(this, paths, arrayOf("video/mp4", "video/ts")) { _, _ -> }
                }
            }

            Toast.makeText(this, "💾 Video saved in Gallery under Movies / ControlCameraPTZ", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPtzButton(buttonId: Int, code: String) {
        val button = findViewById<Button>(buttonId) ?: return
        button.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    updatePtzCredentialsFromUi()
                    lifecycleScope.launch {
                        val result = ptzController.startMove(code)
                        if (result != "OK") {
                            Toast.makeText(this@MainActivity, "PTZ: $result", Toast.LENGTH_SHORT).show()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    lifecycleScope.launch {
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
            return "rtsp://admin:admin123@192.168.1.108:554/cam/realmonitor?channel=$channel&subtype=0"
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
        val url1 = getStreamUrl(1)
        val url2 = getStreamUrl(2)

        mediaPlayerRgb?.media = Media(libVLC, Uri.parse(url1)).apply {
            setHWDecoderEnabled(true, false)
        }
        mediaPlayerRgb?.play()

        mediaPlayerThermal?.media = Media(libVLC, Uri.parse(url2)).apply {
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
                        "📷 Photos saved in Gallery under Pictures / ControlCameraPTZ",
                        Toast.LENGTH_LONG
                    ).show()
                } else if (savedRgb || savedThermal) {
                    Toast.makeText(
                        this@MainActivity,
                        "📷 Photo saved in Gallery",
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
        if (view.width <= 0 || view.height <= 0) {
            continuation.resume(getFallbackBitmap(view))
            return@suspendCancellableCoroutine
        }

        val surfaceView = findSurfaceView(view)
        if (surfaceView != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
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
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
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
        } else {
            continuation.resume(getFallbackBitmap(view))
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
