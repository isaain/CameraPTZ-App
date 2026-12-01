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
import android.view.InputDevice
import android.view.KeyEvent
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

class MainActivity : AppCompatActivity() {

    private lateinit var libVLC: LibVLC
    private var mediaPlayerRgb: MediaPlayer? = null
    private var mediaPlayerThermal: MediaPlayer? = null
    private val ptzController = PTZController()
    private var isRecording = false
    private var hideReadingRunnable: Runnable? = null
    private var ptzJob: Job? = null
    private var thermalJob: Job? = null
    /** Indica si LibVLC se inicializó correctamente. Se usa para evitar usar libVLC si falló el arranque. */
    private var isLibVlcInitialized = false

    // --- Joystick PTZ (gamepad / control remoto) ---
    /** Zona muerta del joystick (0.0 .. 1.0). Por debajo de este valor se considera reposo. */
    private var joystickDeadzone = 0.18f
    /** Última dirección enviada para evitar repetir comandos idénticos (ej. "Up", "Down", "Left", "Right", "Stop"). */
    private var lastJoystickDirection = ""
    /** Velocidad PTZ calculada del joystick (1..8). */
    private var lastJoystickSpeed = 1
    /** Job que ejecuta el envío diferido de startMove para no inundar la red. */
    private var joystickSendJob: Job? = null
    /** Intervalo mínimo entre envíos de comandos PTZ (ms) para evitar inundar la red. */
    private const val joystickMinSendIntervalMs = 200L
    /** Marca de tiempo del último envío de comando PTZ por joystick. */
    private var lastJoystickSendTimeMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_main)
            hideSystemUI()

            checkPermissions()
            initLibVlcStreams()
            setupViewModes()
            setupSwitches()
            setupTouchPad()
            setupRecordButton()
            setupPanelToggle()
            setupIpField()
            setupThermalTapListener()
        } catch (e: Throwable) {
            android.util.Log.e("AppStartup", "onCreate -> Error fatal al iniciar: ${e.message}", e)
            Toast.makeText(this, "Error fatal al iniciar: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemUI()
        }
    }

    /**
     * Control PTZ mediante joystick/gamepad (control remoto).
     *
     * Captura eventos de movimiento de joystick (SOURCE_JOYSTICK / SOURCE_GAMEPAD), aplica una
     * zona muerta configurable [joystickDeadzone], mapea el eje horizontal a Left/Right y el eje
     * vertical a Up/Down (con signo reversible), calcula una velocidad proporcional (1..8), y
     * evita inundar la red enviando startMove/stopMove solo cuando cambia la dirección o la
     * velocidad, con un intervalo mínimo entre envíos.
     *
     * Ejes principales registrados en Logcat (JoystickPTZ) para identificar el stick elegido:
     * AXIS_X, AXIS_Y, AXIS_Z, AXIS_RZ.
     *
     * @param event Evento de movimiento del dispositivo de entrada.
     * @return true si el evento fue consumido como joystick PTZ; false para delegar al comportamiento por defecto.
     */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val source = event.source
        if (source and InputDevice.SOURCE_JOYSTICK == 0 && source and InputDevice.SOURCE_GAMEPAD == 0) {
            return super.onGenericMotionEvent(event)
        }

        val action = event.action
        when (action) {
            MotionEvent.ACTION_MOVE -> {
                val x = event.getAxisValue(MotionEvent.AXIS_X)
                val y = event.getAxisValue(MotionEvent.AXIS_Y)
                val z = event.getAxisValue(MotionEvent.AXIS_Z)
                val rz = event.getAxisValue(MotionEvent.AXIS_RZ)

                android.util.Log.d(
                    "JoystickPTZ",
                    "AXIS_X=%.2f AXIS_Y=%.2f AXIS_Z=%.2f AXIS_RZ=%.2f".format(x, y, z, rz)
                )

                var dx = x
                var dy = -y // invertir Y para que arriba sea Up (cambia el signo si hace falta)

                if (Math.abs(dx) < joystickDeadzone) dx = 0f
                if (Math.abs(dy) < joystickDeadzone) dy = 0f

                if (dx == 0f && dy == 0f) {
                    sendJoystickStop()
                    return true
                }

                val (dir, speed) = computeJoystickDirectionAndSpeed(dx, dy)
                sendJoystickMove(dir, speed)
                return true
            }

            MotionEvent.ACTION_BUTTON_PRESS,
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                return true
            }

            else -> return super.onGenericMotionEvent(event)
        }
    }

    /**
     * Calcula la dirección PTZ dominante y la velocidad proporcional a partir de los valores
     * normalizados del joystick (rango aprox. -1 .. 1).
     *
     * @param dx Desplazamiento horizontal (positivo = derecha).
     * @param dy Desplazamiento vertical (positivo = arriba, ya invertido).
     * @return Par (dirección, velocidad) donde dirección es uno de "Up","Down","Left","Right".
     */
    private fun computeJoystickDirectionAndSpeed(dx: Float, dy: Float): Pair<String, Int> {
        val absX = Math.abs(dx)
        val absY = Math.abs(dy)

        val speed = when {
            absX >= absY -> (absX * 8).coerceIn(1, 8).toInt()
            else -> (absY * 8).coerceIn(1, 8).toInt()
        }

        val direction = if (absX >= absY) {
            if (dx > 0) "Right" else "Left"
        } else {
            if (dy > 0) "Up" else "Down"
        }

        return Pair(direction, speed)
    }

    /**
     * Envía un comando startMove al PTZ solo si cambió la dirección o la velocidad, respetando
     * el intervalo mínimo entre envíos para no inundar la red. Cancela cualquier envío pendiente
     * anterior de forma segura.
     *
     * @param direction Código de movimiento PTZ ("Up", "Down", "Left", "Right").
     * @param speed Velocidad PTZ (1..8).
     */
    private fun sendJoystickMove(direction: String, speed: Int) {
        if (direction == lastJoystickDirection && speed == lastJoystickSpeed) return

        val now = System.currentTimeMillis()
        if (now - lastJoystickSendTimeMs < joystickMinSendIntervalMs) return

        joystickSendJob?.cancel()

        joystickSendJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                updatePtzCredentialsFromUi()
                val result = ptzController.startMove(direction, speed)
                withContext(Dispatchers.Main) {
                    android.util.Log.d(
                        "JoystickPTZ",
                        "startMove($direction, $speed) -> $result"
                    )
                    if (result != "OK") {
                        Toast.makeText(this@MainActivity, "PTZ: $result", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("JoystickPTZ", "Error en startMove joystick: ${e.message}", e)
            }
        }

        lastJoystickDirection = direction
        lastJoystickSpeed = speed
        lastJoystickSendTimeMs = now
    }

    /**
     * Detiene el movimiento PTZ en curso enviado por joystick y limpia el estado de dirección
     * para que el próximo movimiento desde el centro genere un nuevo comando.
     */
    private fun sendJoystickStop() {
        if (lastJoystickDirection.isEmpty()) return

        joystickSendJob?.cancel()

        joystickSendJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                updatePtzCredentialsFromUi()
                val result = ptzController.stopMove(lastJoystickDirection)
                withContext(Dispatchers.Main) {
                    android.util.Log.d(
                        "JoystickPTZ",
                        "stopMove($lastJoystickDirection) -> $result"
                    )
                }
            } catch (e: Exception) {
                android.util.Log.e("JoystickPTZ", "Error en stopMove joystick: ${e.message}", e)
            }
        }

        lastJoystickDirection = ""
        lastJoystickSpeed = 1
        lastJoystickSendTimeMs = 0L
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
        val videoRgb = findViewById<VLCVideoLayout>(R.id.videoRgb)
        val videoThermal = findViewById<VLCVideoLayout>(R.id.videoThermal)

        val options = arrayOf("RGB", "Thermal", "Dual Split")
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, options)
        spinnerView.adapter = adapter

        spinnerView.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                try {
                    val paramsRgb = (frameRgb.layoutParams as? LinearLayout.LayoutParams)
                        ?: LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                    val paramsThermal = (frameThermal.layoutParams as? LinearLayout.LayoutParams)
                        ?: LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)

                    // Si LibVLC no se inicializó, no se pueden crear Media ni reproducir streams
                    if (!isLibVlcInitialized) {
                        android.util.Log.e("StreamChannelDebug", "VIEW_MODE -> LibVLC no inicializado, omitiendo reproducción")
                        return
                    }

                    // URL por canal: 2 = Optical/RGB, 1 = Thermal. Nunca se cruzan.
                    val urlRgb = getStreamUrl(2)
                    val urlThermal = getStreamUrl(1)

                    android.util.Log.d(
                        "StreamChannelDebug",
                        "VIEW_MODE_CHANGE -> RGB(Ch2) URL: $urlRgb | Thermal(Ch1) URL: $urlThermal | Mode: $position"
                    )

                    // Asigna cada canal a su propio reproductor. mediaPlayerThermal NUNCA recibe la URL de RGB.
                    mediaPlayerRgb?.media = Media(libVLC, Uri.parse(urlRgb)).apply {
                        setHWDecoderEnabled(true, false)
                    }
                    mediaPlayerThermal?.media = Media(libVLC, Uri.parse(urlThermal)).apply {
                        setHWDecoderEnabled(true, false)
                    }

                    // Desvincula vistas previas para evitar superficies congeladas o cruzadas al cambiar de modo.
                    mediaPlayerRgb?.detachViews()
                    mediaPlayerThermal?.detachViews()

                    when (position) {
                        0 -> { // RGB Fullscreen: solo canal óptico visible
                            frameRgb.visibility = View.VISIBLE
                            frameThermal.visibility = View.GONE
                            paramsRgb.weight = 1f
                            paramsThermal.weight = 0f
                            frameRgb.layoutParams = paramsRgb
                            frameThermal.layoutParams = paramsThermal
                            mediaPlayerRgb?.attachViews(videoRgb, null, false, false)
                            mediaPlayerRgb?.play()
                            mediaPlayerThermal?.stop()
                            android.util.Log.d(
                                "StreamChannelDebug",
                                "VIEW_MODE RGB Fullscreen -> mediaPlayerRgb(Ch2) URL: $urlRgb | mediaPlayerThermal STOPPED"
                            )
                            videoRgb?.post { videoRgb.requestLayout() }
                        }
                        1 -> { // Thermal Fullscreen: solo canal térmico visible
                            frameRgb.visibility = View.GONE
                            frameThermal.visibility = View.VISIBLE
                            paramsRgb.weight = 0f
                            paramsThermal.weight = 1f
                            frameRgb.layoutParams = paramsRgb
                            frameThermal.layoutParams = paramsThermal
                            mediaPlayerRgb?.stop()
                            mediaPlayerThermal?.attachViews(videoThermal, null, false, false)
                            mediaPlayerThermal?.play()
                            android.util.Log.d(
                                "StreamChannelDebug",
                                "VIEW_MODE Thermal Fullscreen -> mediaPlayerThermal(Ch1) URL: $urlThermal | mediaPlayerRgb STOPPED"
                            )
                            videoThermal?.post {
                                videoThermal.requestLayout()
                                frameThermal.requestLayout()
                                findViewById<View>(R.id.videoContainer)?.requestLayout()
                            }
                        }
                        2 -> { // Dual Split: ambos canales visibles, lado a lado
                            frameRgb.visibility = View.VISIBLE
                            frameThermal.visibility = View.VISIBLE
                            paramsRgb.weight = 1f
                            paramsThermal.weight = 1f
                            frameRgb.layoutParams = paramsRgb
                            frameThermal.layoutParams = paramsThermal
                            mediaPlayerRgb?.attachViews(videoRgb, null, false, false)
                            mediaPlayerThermal?.attachViews(videoThermal, null, false, false)
                            mediaPlayerRgb?.play()
                            mediaPlayerThermal?.play()
                            android.util.Log.d(
                                "StreamChannelDebug",
                                "VIEW_MODE Dual Split -> mediaPlayerRgb(Ch2) URL: $urlRgb | mediaPlayerThermal(Ch1) URL: $urlThermal"
                            )
                            videoRgb?.post { videoRgb.requestLayout() }
                            videoThermal?.post { videoThermal.requestLayout() }
                        }
                    }
                    findViewById<View>(R.id.videoContainer)?.requestLayout()
                } catch (e: Throwable) {
                    android.util.Log.e("StreamChannelDebug", "Error en onItemSelected: ${e.message}", e)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        spinnerView.setSelection(0)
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
        try {
            val touchOverlay = findViewById<View>(R.id.thermalTouchOverlay) ?: return
            val tvReading = findViewById<TextView>(R.id.tvThermalReading) ?: return
            val switchHideData = findViewById<SwitchMaterial>(R.id.switchHideData)

            touchOverlay.setOnTouchListener { v, event ->
                try {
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
                                "Tap en visor térmico (${event.x}, ${event.y}) -> Mapeado a Sensor 640x512: (${point.x}, ${point.y})"
                            )

                            onThermalPointTapped(point.x, point.y, tvReading)
                            v.performClick()
                            true
                        }
                        else -> true
                    }
                } catch (e: Exception) {
                    android.util.Log.e("ThermalTap", "Error en touch listener: ${e.message}", e)
                    return@setOnTouchListener false
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("ThermalTap", "Error configurando touch listener: ${e.message}", e)
        }
    }

    /**
     * Consulta la temperatura radiométrica del punto seleccionado en el sensor térmico y actualiza la UI.
     *
     * Esta función se invoca tras un tap sobre la vista térmica (modo Thermal Fullscreen o Dual Split).
     * Las coordenadas del toque ya fueron mapeadas al espacio del sensor (`0..639` en X, `0..511` en Y)
     * por [mapViewTapToSensorPoint] antes de llegar aquí, por lo que no se ve afectada por márgenes,
     * letterbox/pillarbox ni por si la vista RGB está visible en Dual Split.
     *
     * Flujo de trabajo:
     * 1. Respeta el conmutador `switchHideData`: si está activo, oculta cualquier indicador y sale.
     * 2. Cancela cualquier consulta térmica previa en vuelo para evitar condiciones de carrera y
     *    mostrar únicamente el resultado del toque más reciente.
     * 3. Consulta [PTZController.getSpotTemperature] con las coordenadas del sensor.
     * 4. Si hay temperatura válida y min/max de la escena, calcula la **posición relativa** del punto
     *    dentro del rango `minTemp..maxTemp` (ej. "45% del rango") y la muestra junto con Spot/Min/Max.
     * 5. Si faltan min/max o el valor no es válido, muestra un mensaje claro sin inventar valores.
     * 6. Oculta el indicador automáticamente tras 4 segundos.
     *
     * @param sensorX Coordenada X en el sensor térmico (`0..639`).
     * @param sensorY Coordenada Y en el sensor térmico (`0..511`).
     * @param tvReading Componente TextView para mostrar el resultado térmico.
     */
    @SuppressLint("SetTextI18n")
    private fun onThermalPointTapped(sensorX: Int, sensorY: Int, tvReading: TextView) {
        try {
            val switchHideData = findViewById<SwitchMaterial>(R.id.switchHideData)
            if (switchHideData?.isChecked == true) {
                tvReading.visibility = View.GONE
                return
            }

            updatePtzCredentialsFromUi()

            // Cancelar consulta térmica previa en vuelo para prevenir condiciones de carrera en UI
            thermalJob?.cancel()
            thermalJob = lifecycleScope.launch(Dispatchers.Main) {
                try {
                    val result = ptzController.getSpotTemperature(sensorX, sensorY)

                    if (switchHideData?.isChecked == true) {
                        tvReading.visibility = View.GONE
                        return@launch
                    }

                    if (result.temperature != null && result.temperature.isFinite()) {
                        val tempC = result.temperature
                        val formattedTemp = String.format(Locale.getDefault(), "%.1f", tempC)

                        val textToShow = if (result.minTemp != null && result.minTemp.isFinite() &&
                            result.maxTemp != null && result.maxTemp.isFinite()) {

                            val minTemp = result.minTemp!!
                            val maxTemp = result.maxTemp!!
                            val minF = String.format(Locale.getDefault(), "%.1f", minTemp)
                            val maxF = String.format(Locale.getDefault(), "%.1f", maxTemp)

                            // Calcular posición relativa del punto dentro del rango min..max
                            val range = maxTemp - minTemp
                            val relativePos = if (range > 0) {
                                ((tempC - minTemp) / range * 100.0).coerceIn(0.0, 100.0)
                            } else {
                                50.0 // rango inválido/cero: punto en el centro por definición
                            }
                            val posF = String.format(Locale.getDefault(), "%.0f", relativePos)

                            "Spot: ${formattedTemp}°C (${posF}% del rango)\n" +
                                    "Min: ${minF}°C | Max: ${maxF}°C\n" +
                                    "Sensor: ($sensorX, $sensorY)"
                        } else {
                            "${formattedTemp}°C\n" +
                                    "Sensor: ($sensorX, $sensorY)\n" +
                                    "Rango min/max: No disponible"
                        }

                        tvReading.text = textToShow
                        tvReading.visibility = View.VISIBLE
                    } else {
                        val errorMsg = if (result.errorMessage != null) result.errorMessage else "Temperatura: No disponible"
                        tvReading.text = errorMsg + "\nSensor: ($sensorX, $sensorY)"
                        tvReading.visibility = View.VISIBLE
                    }

                    hideReadingRunnable?.let { tvReading.removeCallbacks(it) }
                    hideReadingRunnable = Runnable {
                        tvReading.visibility = View.GONE
                    }.also {
                        tvReading.postDelayed(it, 4000L)
                    }
                } catch (e: Exception) {
                    android.util.Log.e("ThermalReading", "Error en corrutina de temperatura: ${e.message}", e)
                    try {
                        tvReading.text = "Error: ${e.message}"
                        tvReading.visibility = View.VISIBLE
                    } catch (e2: Exception) {
                        android.util.Log.e("ThermalReading", "No se pudo actualizar TextView de temperatura: ${e2.message}", e2)
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("ThermalReading", "Error configurando lectura de temperatura: ${e.message}", e)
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
        try {
            val switchHideData = findViewById<SwitchMaterial>(R.id.switchHideData) ?: return
            val overlayCh1 = findViewById<LinearLayout>(R.id.overlayCh1)
            val overlayCh2 = findViewById<LinearLayout>(R.id.overlayCh2)
            val tvReading = findViewById<TextView>(R.id.tvThermalReading)

            switchHideData.setOnCheckedChangeListener { _, isChecked ->
                try {
                    if (isChecked) {
                        thermalJob?.cancel()
                        overlayCh1?.visibility = View.GONE
                        overlayCh2?.visibility = View.GONE
                        tvReading?.visibility = View.GONE
                    } else {
                        overlayCh1?.visibility = View.VISIBLE
                        overlayCh2?.visibility = View.VISIBLE
                    }
                } catch (e: Exception) {
                    android.util.Log.e("SetupSwitches", "Error en listener de switch: ${e.message}", e)
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("SetupSwitches", "Error configurando switches: ${e.message}", e)
        }
    }

    private fun setupIpField() {
        try {
            val etIp = findViewById<EditText>(R.id.etIpVideo) ?: return
            if (etIp.text.isEmpty() || etIp.text.toString() == "rtsp://192.168.1.108:554") {
                etIp.setText("rtsp://admin:admin@192.168.1.108:554")
            }

            etIp.setOnEditorActionListener { _, actionId, _ ->
                try {
                    if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_NULL) {
                        updatePtzCredentialsFromUi()
                        reloadStreams()
                        true
                    } else {
                        false
                    }
                } catch (e: Exception) {
                    android.util.Log.e("SetupIpField", "Error en editor action: ${e.message}", e)
                    false
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("SetupIpField", "Error configurando campo IP: ${e.message}", e)
        }
    }

    private fun setupTouchPad() {
        try {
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

            val btnStop = findViewById<Button>(R.id.btnStop)
            btnStop?.setOnClickListener {
                try {
                    updatePtzCredentialsFromUi()
                    ptzJob?.cancel()
                    ptzJob = lifecycleScope.launch(Dispatchers.IO) {
                        try {
                            ptzController.stopMove("Up")
                        } catch (e: Exception) {
                            android.util.Log.e("SetupTouchPad", "Error en stopMove: ${e.message}", e)
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("SetupTouchPad", "Error en btnStop click: ${e.message}", e)
                }
            }

            val btnTakeFoto = findViewById<Button>(R.id.btnTakeFoto)
            btnTakeFoto?.setOnClickListener {
                try {
                    takeDualPhoto()
                } catch (e: Exception) {
                    android.util.Log.e("SetupTouchPad", "Error en btnTakeFoto click: ${e.message}", e)
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("SetupTouchPad", "Error configurando touch pad: ${e.message}", e)
        }
    }

    private fun setupRecordButton() {
        try {
            val btnRecord = findViewById<Button>(R.id.btnRecordVideo) ?: return
            btnRecord.setOnClickListener {
                try {
                    if (!isRecording) {
                        startRecording()
                    } else {
                        stopRecording()
                    }
                } catch (e: Exception) {
                    android.util.Log.e("SetupRecordButton", "Error en click de record: ${e.message}", e)
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("SetupRecordButton", "Error configurando botón de grabación: ${e.message}", e)
        }
    }

    private fun startRecording() {
        try {
            @Suppress("DEPRECATION")
            val publicMoviesDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "ControlCameraPTZ")
            if (!publicMoviesDir.exists()) {
                publicMoviesDir.mkdirs()
            }

            // Activar grabación nativa RTSP de LibVLC en la carpeta Movies (cero pantalla negra)
            mediaPlayerRgb?.record(publicMoviesDir.absolutePath)
            mediaPlayerThermal?.record(publicMoviesDir.absolutePath)

            isRecording = true
            val btnRecord = findViewById<Button>(R.id.btnRecordVideo)
            btnRecord.text = "⏹ STOP RECORDING"
            btnRecord.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#AA2222"))
            Toast.makeText(this, "🔴 Recording RTSP video streams to Movies/ControlCameraPTZ", Toast.LENGTH_LONG).show()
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
        try {
            val button = findViewById<Button>(buttonId) ?: return
            button.setOnTouchListener { _, event ->
                try {
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            updatePtzCredentialsFromUi()
                            ptzJob?.cancel()
                            ptzJob = lifecycleScope.launch(Dispatchers.IO) {
                                try {
                                    val result = ptzController.startMove(code, 8)
                                    if (result != "OK") {
                                        withContext(Dispatchers.Main) {
                                            try {
                                                Toast.makeText(this@MainActivity, "PTZ: $result", Toast.LENGTH_SHORT).show()
                                            } catch (e2: Exception) {
                                                android.util.Log.e("SetupPtzButton", "Error mostrando toast PTZ: ${e2.message}", e2)
                                            }
                                        }
                                    }
                                } catch (e: Exception) {
                                    android.util.Log.e("SetupPtzButton", "Error en startMove ($code): ${e.message}", e)
                                }
                            }
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            ptzJob?.cancel()
                            ptzJob = lifecycleScope.launch(Dispatchers.IO) {
                                try {
                                    ptzController.stopMove(code)
                                } catch (e: Exception) {
                                    android.util.Log.e("SetupPtzButton", "Error en stopMove ($code): ${e.message}", e)
                                }
                            }
                            true
                        }
                        else -> false
                    }
                } catch (e: Exception) {
                    android.util.Log.e("SetupPtzButton", "Error en onTouchListener ($code): ${e.message}", e)
                    false
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("SetupPtzButton", "Error configurando botón PTZ ($code): ${e.message}", e)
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
        try {
            if (!isLibVlcInitialized) {
                android.util.Log.e("ReloadStreams", "LibVLC no inicializado, omitiendo recarga de streams")
                return
            }

            val urlOptical = getStreamUrl(2) // Channel 2 = Optical / RGB
            val urlThermal = getStreamUrl(1) // Channel 1 = Thermal

            android.util.Log.d("StreamChannelDebug", "RELOAD -> RGB MediaPlayer (Ch 2) URL: $urlOptical")
            android.util.Log.d("StreamChannelDebug", "RELOAD -> Thermal MediaPlayer (Ch 1) URL: $urlThermal")

            mediaPlayerRgb?.media = Media(libVLC, Uri.parse(urlOptical)).apply {
                setHWDecoderEnabled(true, false)
            }
            mediaPlayerRgb?.play()

            mediaPlayerThermal?.media = Media(libVLC, Uri.parse(urlThermal)).apply {
                setHWDecoderEnabled(true, false)
            }
            mediaPlayerThermal?.play()

            Toast.makeText(this, "Reconnecting RTSP streams...", Toast.LENGTH_SHORT).show()
        } catch (e: Throwable) {
            android.util.Log.e("ReloadStreams", "Error recargando streams: ${e.message}", e)
            Toast.makeText(this, "Error recargando streams: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun takeDualPhoto() {
        try {
            updatePtzCredentialsFromUi()
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())

                    val bytesRgb = ptzController.takeSnapshot(2)
                    var bitmapRgb: Bitmap? = null
                    if (bytesRgb == null) {
                        withContext(Dispatchers.Main) {
                            val layoutRgb = findViewById<VLCVideoLayout>(R.id.videoRgb)
                            bitmapRgb = captureViewBitmap(layoutRgb)
                        }
                    }
                    val savedRgb = saveToGallery(bytesRgb, bitmapRgb, "PTZ_RGB_$timestamp.jpg")

                    val bytesThermal = ptzController.takeSnapshot(1)
                    var bitmapThermal: Bitmap? = null
                    if (bytesThermal == null) {
                        withContext(Dispatchers.Main) {
                            val layoutThermal = findViewById<VLCVideoLayout>(R.id.videoThermal)
                            bitmapThermal = captureViewBitmap(layoutThermal)
                        }
                    }
                    val savedThermal = saveToGallery(bytesThermal, bitmapThermal, "PTZ_Thermal_$timestamp.jpg")

                    withContext(Dispatchers.Main) {
                        try {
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
                        } catch (e: Exception) {
                            android.util.Log.e("TakeDualPhoto", "Error mostrando toast de fotos: ${e.message}", e)
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("TakeDualPhoto", "Error tomando fotos: ${e.message}", e)
                    withContext(Dispatchers.Main) {
                        try {
                            Toast.makeText(this@MainActivity, "Error tomando fotos: ${e.message}", Toast.LENGTH_SHORT).show()
                        } catch (e2: Exception) {
                            android.util.Log.e("TakeDualPhoto", "No se pudo mostrar toast: ${e2.message}", e2)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("TakeDualPhoto", "Error configurando toma de fotos: ${e.message}", e)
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
        try {
            val options = ArrayList<String>().apply {
                add("--network-caching=150")
                add("--rtsp-tcp")
            }

            android.util.Log.d("AppStartup", "INIT -> Creando instancia LibVLC...")
            libVLC = LibVLC(this, options)
            android.util.Log.d("AppStartup", "INIT -> LibVLC instanciada correctamente")

            val urlOptical = getStreamUrl(2) // Channel 2 = Optical / RGB
            val urlThermal = getStreamUrl(1) // Channel 1 = Thermal

            android.util.Log.d("StreamChannelDebug", "INIT -> RGB MediaPlayer (Ch 2) URL: $urlOptical")
            android.util.Log.d("StreamChannelDebug", "INIT -> Thermal MediaPlayer (Ch 1) URL: $urlThermal")

            val layoutRgb = findViewById<VLCVideoLayout>(R.id.videoRgb)
            if (layoutRgb != null) {
                mediaPlayerRgb = MediaPlayer(libVLC).apply {
                    attachViews(layoutRgb, null, false, false)
                    media = Media(libVLC, Uri.parse(urlOptical)).apply {
                        setHWDecoderEnabled(true, false)
                    }
                    play()
                }
                android.util.Log.d("StreamChannelDebug", "INIT -> mediaPlayerRgb creado y reproduciendo")
            } else {
                android.util.Log.e("StreamChannelDebug", "INIT -> No se encontró la vista videoRgb (R.id.videoRgb)")
            }

            val layoutThermal = findViewById<VLCVideoLayout>(R.id.videoThermal)
            if (layoutThermal != null) {
                mediaPlayerThermal = MediaPlayer(libVLC).apply {
                    attachViews(layoutThermal, null, false, false)
                    media = Media(libVLC, Uri.parse(urlThermal)).apply {
                        setHWDecoderEnabled(true, false)
                    }
                    play()
                }
                android.util.Log.d("StreamChannelDebug", "INIT -> mediaPlayerThermal creado y reproduciendo")
            } else {
                android.util.Log.e("StreamChannelDebug", "INIT -> No se encontró la vista videoThermal (R.id.videoThermal)")
            }

            // Solo se marca como inicializado si todo terminó sin lanzar
            isLibVlcInitialized = true
            android.util.Log.d("AppStartup", "INIT -> LibVLC completamente inicializado")
        } catch (e: Throwable) {
            isLibVlcInitialized = false
            android.util.Log.e("AppStartup", "INIT -> Error inicializando LibVLC: ${e.message}", e)
            Toast.makeText(this, "Error inicializando LibVLC: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            mediaPlayerRgb?.release()
            mediaPlayerThermal?.release()
            if (isLibVlcInitialized) {
                libVLC.release()
            }
        } catch (e: Throwable) {
            android.util.Log.e("AppStartup", "onDestroy -> Error liberando recursos: ${e.message}", e)
        }
    }
}
