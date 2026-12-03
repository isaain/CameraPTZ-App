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
import kotlinx.coroutines.channels.Channel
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

    companion object {
        private const val JOYSTICK_DEADZONE = 0.15f
        private const val JOYSTICK_LOG_INTERVAL_MS = 250L
        /** Intervalo mínimo entre envíos de comandos PTZ (ms) para evitar inundar la red. */
        private const val joystickMinSendIntervalMs = 200L
    }

    private data class AxisPair(val x: Float, val y: Float, val name: String)

    private lateinit var libVLC: LibVLC
    private var mediaPlayerRgb: MediaPlayer? = null
    private var mediaPlayerThermal: MediaPlayer? = null
    private val ptzController by lazy { PTZController() }
    private var isRecording = false
    private var hideReadingRunnable: Runnable? = null
    private var ptzJob: Job? = null
    private var thermalJob: Job? = null
    /** Indica si LibVLC se inicializó correctamente. Se usa para evitar usar libVLC si falló el arranque. */

    // --- Joystick PTZ (gamepad / control remoto) ---
    /** Zona muerta del joystick (0.0 .. 1.0). Por debajo de este valor se considera reposo. */
    private var joystickDeadzone = 0.18f
    /** Última dirección enviada para evitar repetir comandos idénticos (ej. "Up", "Down", "Left", "Right", "Stop"). */
    private var lastJoystickDirection = ""
    /** Velocidad PTZ calculada del joystick (1..8). */
    private var lastJoystickSpeed = 1
    /** Job que ejecuta el envío diferido de startMove para no inundar la red. */
    private var joystickSendJob: Job? = null
    /** Marca de tiempo del último envío de comando PTZ por joystick. */
    private var lastJoystickSendTimeMs = 0L

    private val joystickTargets = Channel<String?>(Channel.CONFLATED)
    private val joystickWorkerScope = CoroutineScope(Dispatchers.IO)
    private var joystickCommandWorker: Job? = null
    private var requestedJoystickCode: String? = null
    private var lastJoystickLogAt = 0L
    private lateinit var tvJoystickDiagnostic: TextView
    private var lastJoystickDiagnosticCommand: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_main)
        } catch (e: Throwable) {
            android.util.Log.e("AppStartup", "Error crítico al inflar el layout activity_main", e)
            return
        }

        safelyRunInit("hideSystemUI") { hideSystemUI() }
        safelyRunInit("checkPermissions") { checkPermissions() }
        safelyRunInit("setupViewModes") { setupViewModes() }
        safelyRunInit("setupSwitches") { setupSwitches() }
        safelyRunInit("setupTouchPad") { setupTouchPad() }
        safelyRunInit("setupRecordButton") { setupRecordButton() }
        safelyRunInit("setupPanelToggle") { setupPanelToggle() }
        safelyRunInit("setupIpField") { setupIpField() }
        safelyRunInit("setupThermalTapListener") { setupThermalTapListener() }
        safelyRunInit("initJoystickDiagnostic") { initJoystickDiagnostic() }
        safelyRunInit("initLibVlcStreams") { initLibVlcStreams() }
        safelyRunInit("startJoystickCommandWorker") { startJoystickCommandWorker() }
    }

    private inline fun safelyRunInit(stepName: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            android.util.Log.e("AppStartup", "Error durante inicialización: $stepName", e)
        }
    }

    private fun formatNonZeroAxes(event: MotionEvent): String {
        val sb = StringBuilder()
        for (axis in 0..47) {
            val value = event.getAxisValue(axis)
            if (kotlin.math.abs(value) > 0.01f) {
                val axisName = MotionEvent.axisToString(axis)
                if (sb.isNotEmpty()) sb.append(", ")
                sb.append("$axisName($axis)=").append(String.format(Locale.US, "%.3f", value))
            }
        }
        return if (sb.isEmpty()) "none" else sb.toString()
    }

    private fun findActiveJoystickAxes(event: MotionEvent): AxisPair {
        val rawX = event.getAxisValue(MotionEvent.AXIS_X)
        val rawY = event.getAxisValue(MotionEvent.AXIS_Y)
        val rawZ = event.getAxisValue(MotionEvent.AXIS_Z)
        val rawRz = event.getAxisValue(MotionEvent.AXIS_RZ)
        val rawRx = event.getAxisValue(MotionEvent.AXIS_RX)
        val rawRy = event.getAxisValue(MotionEvent.AXIS_RY)
        val rawHatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val rawHatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)

        val pairs = listOf(
            AxisPair(rawX, rawY, "X/Y"),
            AxisPair(rawZ, rawRz, "Z/RZ"),
            AxisPair(rawRx, rawRy, "RX/RY"),
            AxisPair(rawHatX, rawHatY, "HAT_X/HAT_Y")
        )

        val bestPair = pairs.maxByOrNull { maxOf(kotlin.math.abs(it.x), kotlin.math.abs(it.y)) }
            ?: AxisPair(0f, 0f, "center")

        val maxMag = maxOf(kotlin.math.abs(bestPair.x), kotlin.math.abs(bestPair.y))
        return if (maxMag <= JOYSTICK_DEADZONE) {
            AxisPair(0f, 0f, "center")
        } else {
            bestPair
        }
    }

    private fun joystickTargetForAxes(x: Float, y: Float): String? {
        val horizontal = when {
            x <= -JOYSTICK_DEADZONE -> "Left"
            x >= JOYSTICK_DEADZONE -> "Right"
            else -> null
        }
        // En Android, AXIS_Y positivo corresponde a empujar el stick hacia abajo.
        val vertical = when {
            y <= -JOYSTICK_DEADZONE -> "Up"
            y >= JOYSTICK_DEADZONE -> "Down"
            else -> null
        }

        return when (vertical) {
            null -> horizontal
            "Up" -> when (horizontal) {
                "Left" -> "LeftUp"
                "Right" -> "RightUp"
                else -> "Up"
            }
            "Down" -> when (horizontal) {
                "Left" -> "LeftDown"
                "Right" -> "RightDown"
                else -> "Down"
            }
            else -> null
        }
    }

    private fun processJoystickMotionEvent(event: MotionEvent) {
        val source = event.source
        val deviceName = event.device?.name ?: "unknown"
        val nonZeroAxes = formatNonZeroAxes(event)
        val activePair = findActiveJoystickAxes(event)
        val targetCode = joystickTargetForAxes(activePair.x, activePair.y)

        val stateChanged = targetCode != requestedJoystickCode
        val now = android.os.SystemClock.uptimeMillis()

        if (stateChanged || now - lastJoystickLogAt >= JOYSTICK_LOG_INTERVAL_MS) {
            val direction = targetCode ?: "center"
            android.util.Log.d(
                "JoystickPTZ",
                "device=$deviceName source=0x${source.toString(16)} " +
                        "axes=[$nonZeroAxes] selected=${activePair.name} " +
                        "direction=$direction"
            )
            lastJoystickLogAt = now
        }

        // Diagnóstico visual en pantalla (se actualiza en cada evento MOVE del joystick)
        updateJoystickDiagnostic(
            source = source,
            deviceName = deviceName,
            axes = nonZeroAxes,
            keyCode = "n/a",
            command = targetCode ?: "center/stop"
        )

        if (stateChanged) {
            requestedJoystickCode = targetCode
            val result = joystickTargets.trySend(targetCode)
            if (result.isFailure) {
                android.util.Log.e(
                    "JoystickPTZ",
                    "No se pudo encolar el estado PTZ del joystick",
                    result.exceptionOrNull()
                )
            }
        }
    }

    /**
     * Determina si un evento de entrada proviene de un joystick/gamepad/d-pad.
     * Usa máscaras de clase bitwise (SOURCE_CLASS_*) porque `isFromSource()` no
     * funciona correctamente con máscaras de clase en todos los dispositivos
     * (p. ej. CUAV H16 reporta SOURCE_GAMEPAD como valor combinado).
     */
    private fun isJoystickOrGamepadSource(source: Int): Boolean {
        return (source and InputDevice.SOURCE_CLASS_JOYSTICK) != 0 ||
                (source and InputDevice.SOURCE_CLASS_BUTTON) != 0 ||
                source == InputDevice.SOURCE_JOYSTICK ||
                source == InputDevice.SOURCE_GAMEPAD ||
                source == InputDevice.SOURCE_DPAD
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val source = event.source
        if (isJoystickOrGamepadSource(source) && event.action == MotionEvent.ACTION_MOVE) {
            processJoystickMotionEvent(event)
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val source = event.source
        if (isJoystickOrGamepadSource(source) && event.action == MotionEvent.ACTION_MOVE) {
            processJoystickMotionEvent(event)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val source = event.source
        val deviceName = event.device?.name ?: "unknown"
        if (isJoystickOrGamepadSource(source)) {
            android.util.Log.d(
                "JoystickPTZ",
                "KeyEvent: device=$deviceName source=0x${source.toString(16)} " +
                        "keyCode=${KeyEvent.keyCodeToString(event.keyCode)}(${event.keyCode}) " +
                        "action=${event.action}"
            )
            if (handleControllerKeyEvent(event)) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleControllerKeyEvent(event: KeyEvent): Boolean {
        val source = event.source
        val deviceName = event.device?.name ?: "unknown"
        val code = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> "Up"
            KeyEvent.KEYCODE_DPAD_DOWN -> "Down"
            KeyEvent.KEYCODE_DPAD_LEFT -> "Left"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "Right"
            else -> null
        } ?: return false

        val command: String? = when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    code
                } else {
                    null // no reportar repetición como nuevo comando
                }
            }
            KeyEvent.ACTION_UP -> {
                if (requestedJoystickCode == code) {
                    null
                } else {
                    null
                }
            }
            else -> null
        }

        // Diagnóstico visual en pantalla para eventos de tecla del gamepad/DPAD
        updateJoystickDiagnostic(
            source = source,
            deviceName = deviceName,
            axes = "none",
            keyCode = KeyEvent.keyCodeToString(event.keyCode) + "(${event.keyCode})",
            command = command
        )

        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            requestedJoystickCode = code
            joystickTargets.trySend(code)
            return true
        } else if (event.action == KeyEvent.ACTION_UP) {
            if (requestedJoystickCode == code) {
                requestedJoystickCode = null
                joystickTargets.trySend(null)
            }
            return true
        }
        return false
    }

    private fun startJoystickCommandWorker() {
        joystickCommandWorker = joystickWorkerScope.launch {
            var activeCode: String? = null
            for (nextCode in joystickTargets) {
                if (nextCode == activeCode) continue

                try {
                    withContext(Dispatchers.Main) {
                        updatePtzCredentialsFromUi()
                    }

                    activeCode?.let { previous ->
                        val stopResult = ptzController.stopMove(previous)
                        if (stopResult != "OK") {
                            android.util.Log.w("JoystickPTZ", "stop($previous): $stopResult")
                        }
                    }

                    nextCode?.let { next ->
                        val startResult = ptzController.startMove(next, 8)
                        if (startResult != "OK") {
                            android.util.Log.e("JoystickPTZ", "start($next, 8): $startResult")
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("JoystickPTZ", "Error enviando comando PTZ desde el joystick", e)
                }
                activeCode = nextCode
            }
        }
    }

    override fun onPause() {
        requestJoystickStop()
        super.onPause()
    }

    private fun requestJoystickStop() {
        if (requestedJoystickCode != null) {
            requestedJoystickCode = null
            joystickTargets.trySend(null)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            safelyRunInit("hideSystemUI_onFocus") { hideSystemUI() }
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
            absX >= absY -> (absX * 8f).coerceIn(1f, 8f).toInt()
            else -> (absY * 8f).coerceIn(1f, 8f).toInt()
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
            android.util.Log.e("AppStartup", "Error en hideSystemUI", e)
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
        val spinnerView = findViewById<Spinner>(R.id.spinnerViewMode) ?: return
        val frameRgb = findViewById<FrameLayout>(R.id.frameRgb)
        val frameThermal = findViewById<FrameLayout>(R.id.frameThermal)
        val videoRgb = findViewById<VLCVideoLayout>(R.id.videoRgb)
        val videoThermal = findViewById<VLCVideoLayout>(R.id.videoThermal)

        val options = arrayOf("RGB", "Thermal", "Dual Split")
        val adapter = ArrayAdapter(this, R.layout.spinner_view_mode_item, options).apply {
            setDropDownViewResource(R.layout.spinner_view_mode_dropdown_item)
        }
        spinnerView.adapter = adapter
        spinnerView.setSelection(0)

        spinnerView.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                safelyRunInit("onViewModeSelected") {
                    if (frameRgb == null || frameThermal == null) return@safelyRunInit
                    val paramsRgb = frameRgb.layoutParams as? LinearLayout.LayoutParams
                        ?: return@safelyRunInit
                    val paramsThermal = frameThermal.layoutParams as? LinearLayout.LayoutParams
                        ?: return@safelyRunInit

                    // Both frames use weighted width so the visible stream fills the available area.
                    paramsRgb.width = 0
                    paramsThermal.width = 0

                    when (position) {
                        0 -> { // RGB fullscreen
                            frameRgb.visibility = View.VISIBLE
                            frameThermal.visibility = View.GONE
                            videoRgb?.visibility = View.VISIBLE
                            videoThermal?.visibility = View.GONE
                            paramsRgb.weight = 1f
                            paramsThermal.weight = 0f
                            frameRgb.layoutParams = paramsRgb
                            frameThermal.layoutParams = paramsThermal
                            videoRgb?.let { mediaPlayerRgb?.attachViews(it, null, false, false) }
                            mediaPlayerRgb?.play()
                        }
                        1 -> { // Thermal fullscreen: use the thermal player's configured channel 2 / subtype 0.
                            frameRgb.visibility = View.GONE
                            frameThermal.visibility = View.VISIBLE
                            videoRgb?.visibility = View.GONE
                            videoThermal?.visibility = View.VISIBLE
                            paramsRgb.weight = 0f
                            paramsThermal.weight = 1f
                            frameRgb.layoutParams = paramsRgb
                            frameThermal.layoutParams = paramsThermal
                            videoThermal?.let { mediaPlayerThermal?.attachViews(it, null, false, false) }
                            mediaPlayerThermal?.play()
                        }
                        2 -> { // Dual split
                            frameRgb.visibility = View.VISIBLE
                            frameThermal.visibility = View.VISIBLE
                            videoRgb?.visibility = View.VISIBLE
                            videoThermal?.visibility = View.VISIBLE
                            paramsRgb.weight = 1f
                            paramsThermal.weight = 1f
                            frameRgb.layoutParams = paramsRgb
                            frameThermal.layoutParams = paramsThermal
                            videoRgb?.let { mediaPlayerRgb?.attachViews(it, null, false, false) }
                            videoThermal?.let { mediaPlayerThermal?.attachViews(it, null, false, false) }
                            mediaPlayerRgb?.play()
                            mediaPlayerThermal?.play()
                        }
                    }
                    videoRgb?.requestLayout()
                    videoThermal?.requestLayout()
                    frameRgb.requestLayout()
                    frameThermal.requestLayout()
                    findViewById<View>(R.id.videoContainer)?.requestLayout()
                }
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

    /** Identificador de la consulta térmica en curso para descartar respuestas desactualizadas. */
    private var thermalRequestId = 0L

    /**
     * Configura el listener táctil sobre el overlay térmico para medición puntual de temperatura.
     *
     * - En modo Thermal y Dual Split habilita la medición; en RGB la deshabilita.
     * - Solo consulta en ACTION_UP (no en ACTION_DOWN) para evitar peticiones duplicadas.
     * - Descarta toques fuera del área útil de video (márgenes negros).
     * - Muestra "Consultando temperatura..." mientras la petición está en vuelo.
     * - Utiliza un requestId creciente para que una respuesta antigua no sobrescriba un toque más reciente.
     * - Respeta el switch HIDE DATA: si está activo, oculta el resultado y no consulta.
     */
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

                    val result = mapViewTapToSensorPoint(
                        touchX = event.x,
                        touchY = event.y,
                        viewWidth = v.width,
                        viewHeight = v.height,
                        sensorWidth = 640,
                        sensorHeight = 512
                    )

                    if (!result.insideImage || result.point == null) {
                        tvReading.text = "Seleccione un punto dentro del área térmica"
                        tvReading.visibility = View.VISIBLE
                        hideReadingRunnable?.let { tvReading.removeCallbacks(it) }
                        hideReadingRunnable = Runnable { tvReading.visibility = View.GONE }
                        hideReadingRunnable?.let { tvReading.postDelayed(it, 4000L) }
                        return@setOnTouchListener true
                    }

                    val point = result.point
                    android.util.Log.d(
                        "ThermalTap",
                        "Tap en visor térmico (${event.x}, ${event.y}) -> Sensor 640x512: (${point.x}, ${point.y})"
                    )

                    tvReading.text = "Consultando temperatura..."
                    tvReading.visibility = View.VISIBLE

                    val currentRequestId = ++thermalRequestId
                    onThermalPointTapped(point.x, point.y, tvReading, currentRequestId)
                    v.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    tvReading.visibility = View.GONE
                    true
                }
                else -> true
            }
        }
    }

    /**
     * Consulta la temperatura radiométrica del punto seleccionado en el sensor térmico y actualiza la UI.
     *
     * Flujo de trabajo:
     * 1. Respeta el conmutador `switchHideData`: si está activo, oculta cualquier indicador y sale.
     * 2. Cancela cualquier consulta térmica previa en vuelo para evitar condiciones de carrera.
     * 3. Consulta [PTZController.getSpotTemperature] con las coordenadas del sensor.
     * 4. Utiliza [requestId] para ignorar respuestas de toques obsoletos.
     * 5. Muestra la temperatura puntual solo cuando el controlador confirma el formato y la unidad.
     * 6. Si no hay medición válida o falla la comunicación, muestra el motivo recibido sin inventar valores.
     * 7. Oculta el indicador automáticamente tras 4 segundos.
     *
     * @param sensorX Coordenada X en el sensor térmico (`0..639`).
     * @param sensorY Coordenada Y en el sensor térmico (`0..511`).
     * @param tvReading Componente TextView para mostrar el resultado térmico.
     * @param requestId Identificador de la petición; se ignora si ya llegó una más reciente.
     */
    @SuppressLint("SetTextI18n")
    private fun onThermalPointTapped(sensorX: Int, sensorY: Int, tvReading: TextView, requestId: Long) {
        val switchHideData = findViewById<SwitchMaterial>(R.id.switchHideData)
        if (switchHideData?.isChecked == true) {
            tvReading.visibility = View.GONE
            return
        }

        updatePtzCredentialsFromUi()

        thermalJob?.cancel()
        thermalJob = lifecycleScope.launch(Dispatchers.Main) {
            val result = try {
                ptzController.getSpotTemperature(sensorX, sensorY)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e(
                    "ThermalTap",
                    "Fallo inesperado al consultar el punto: " + e.javaClass.simpleName
                )
                ThermalReadingResult(
                    null,
                    null,
                    null,
                    "Error de comunicación al consultar la cámara (" + e.javaClass.simpleName + ")."
                )
            }

            if (requestId != thermalRequestId) {
                android.util.Log.d("ThermalTap", "Respuesta obsoleta ignorada para requestId=" + requestId)
                return@launch
            }

            if (switchHideData?.isChecked == true) {
                tvReading.visibility = View.GONE
                return@launch
            }

            if (result.temperature != null && result.temperature.isFinite()) {
                val formattedTemp = String.format(Locale.getDefault(), "%.1f", result.temperature)
                tvReading.text =
                    "Temperatura: " + formattedTemp + " °C\nPunto: (" + sensorX + ", " + sensorY + ")"
                android.util.Log.d("ThermalTap", "UI muestra temperatura válida para requestId=" + requestId)
            } else {
                val errorMessage = result.errorMessage ?: "la cámara no devolvió una medición válida"
                tvReading.text =
                    "Temperatura no disponible: " + errorMessage +
                        "\nPunto: (" + sensorX + ", " + sensorY + ")"
                android.util.Log.w(
                    "ThermalTap",
                    "Consulta sin temperatura para requestId=" + requestId + ": " + errorMessage
                )
            }
            tvReading.visibility = View.VISIBLE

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

        switchHideData?.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                thermalJob?.cancel()
                overlayCh1?.visibility = View.GONE
                overlayCh2?.visibility = View.GONE
                tvReading?.visibility = View.GONE
            } else {
                overlayCh1?.visibility = View.VISIBLE
                overlayCh2?.visibility = View.VISIBLE
            }
        }
    }

    private fun setupIpField() {
        val etIp = findViewById<EditText>(R.id.etIpVideo)
            ?: run {
                android.util.Log.e("AppStartup", "No se encontró etIpVideo; se omite su listener")
                return
            }
        if (etIp.text.isEmpty() || etIp.text.toString() == "rtsp://192.168.1.108:554") {
            etIp.setText("rtsp://admin:admin@192.168.1.108:554")
        }

        etIp.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_NULL) {
                updatePtzCredentialsFromUi()
                reloadStreams()
                etIp.clearFocus()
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

        findViewById<Button>(R.id.btnStop)?.setOnClickListener {
            updatePtzCredentialsFromUi()
            ptzJob?.cancel()
            ptzJob = lifecycleScope.launch(Dispatchers.IO) {
                runCatching { ptzController.stopMove("Up") }
                    .onFailure { android.util.Log.e("AppStartup", "Error al detener PTZ", it) }
            }
        }

        findViewById<Button>(R.id.btnTakeFoto)?.setOnClickListener {
            takeDualPhoto()
        }

        findViewById<Button>(R.id.btnFrontPosition)?.setOnClickListener {
            moveToCameraPosition("FRONT") {
                ptzController.moveToFrontPosition()
            }
        }
        findViewById<Button>(R.id.btnProtectedPosition)?.setOnClickListener {
            moveToCameraPosition("STOW") {
                ptzController.moveToProtectedPosition()
            }
        }
        findViewById<Button>(R.id.btnAbsoluteGo)?.setOnClickListener {
            submitAbsolutePositionFromInputs()
        }
    }

    private fun submitAbsolutePositionFromInputs() {
        val status = findViewById<TextView>(R.id.tvAbsolutePositionStatus)
        val pan = findViewById<EditText>(R.id.etAbsolutePan)?.text?.toString()?.trim()?.replace(',', '.')?.toDoubleOrNull()
        val tilt = findViewById<EditText>(R.id.etAbsoluteTilt)?.text?.toString()?.trim()?.replace(',', '.')?.toDoubleOrNull()
        val zoomText = findViewById<EditText>(R.id.etAbsoluteZoom)?.text?.toString()?.trim().orEmpty()
        val zoom = if (zoomText.isEmpty()) null else zoomText.replace(',', '.').toDoubleOrNull()

        if (pan == null) {
            status?.text = "Enter a valid pan angle"
            status?.setTextColor(Color.parseColor("#FF6666"))
            return
        }
        if (tilt == null) {
            status?.text = "Enter a valid tilt angle"
            status?.setTextColor(Color.parseColor("#FF6666"))
            return
        }
        if (zoomText.isNotEmpty() && zoom == null) {
            status?.text = "Enter a valid zoom value"
            status?.setTextColor(Color.parseColor("#FF6666"))
            return
        }
        if (!pan.isFinite() || pan !in PTZController.ABSOLUTE_PAN_MIN_DEGREES..PTZController.ABSOLUTE_PAN_MAX_DEGREES) {
            status?.text = "Pan range: -180° to 180°"
            status?.setTextColor(Color.parseColor("#FF6666"))
            return
        }
        if (!tilt.isFinite() || tilt !in PTZController.ABSOLUTE_TILT_MIN_DEGREES..PTZController.ABSOLUTE_TILT_MAX_DEGREES) {
            status?.text = "Tilt range: 0° to 90°"
            status?.setTextColor(Color.parseColor("#FF6666"))
            return
        }
        if (zoom != null &&
            (!zoom.isFinite() || zoom !in PTZController.ABSOLUTE_ZOOM_MIN..PTZController.ABSOLUTE_ZOOM_MAX)
        ) {
            status?.text = "Zoom range: ${PTZController.ABSOLUTE_ZOOM_MIN} to ${PTZController.ABSOLUTE_ZOOM_MAX}"
            status?.setTextColor(Color.parseColor("#FF6666"))
            return
        }

        moveCameraToAbsolutePosition(pan, tilt, zoom)
    }

    /**
     * Envía una posición absoluta desde código en grados; un zoom nulo conserva el zoom actual.
     * La llamada de red se ejecuta en Dispatchers.IO.
     */
    fun moveCameraToAbsolutePosition(pan: Double, tilt: Double, zoom: Double? = null) {
        updatePtzCredentialsFromUi()
        requestJoystickStop()
        val goButton = findViewById<Button>(R.id.btnAbsoluteGo)
        val status = findViewById<TextView>(R.id.tvAbsolutePositionStatus)
        goButton?.isEnabled = false
        status?.text = "Positioning..."
        status?.setTextColor(Color.parseColor("#FFC107"))

        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    ptzController.moveToAbsolutePosition(pan = pan, tilt = tilt, zoom = zoom)
                }
            }.getOrElse { error ->
                error.message ?: "Error"
            }

            if (result == "OK") {
                status?.text = "Position command sent"
                status?.setTextColor(Color.parseColor("#00FF88"))
            } else {
                status?.text = "Position failed: $result"
                status?.setTextColor(Color.parseColor("#FF6666"))
            }
            goButton?.isEnabled = true
        }
    }

    private fun moveToCameraPosition(label: String, move: suspend () -> String) {
        updatePtzCredentialsFromUi()
        val positionButtons = listOf(
            findViewById<Button>(R.id.btnFrontPosition),
            findViewById<Button>(R.id.btnProtectedPosition)
        )
        val status = findViewById<TextView>(R.id.tvPresetPositionStatus)
        positionButtons.forEach { it?.isEnabled = false }
        status?.text = "Sending $label..."
        status?.setTextColor(Color.parseColor("#FFC107"))

        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { move() }
            }.getOrElse { error ->
                error.message ?: "Error"
            }

            if (result == "OK") {
                status?.text = "$label command sent"
                status?.setTextColor(Color.parseColor("#00FF88"))
            } else {
                status?.text = "$label failed: $result"
                status?.setTextColor(Color.parseColor("#FF6666"))
            }
            positionButtons.forEach { it?.isEnabled = true }
        }
    }

    private fun setupRecordButton() {
        val btnRecord = findViewById<Button>(R.id.btnRecordVideo)
            ?: run {
                android.util.Log.e("AppStartup", "No se encontró btnRecordVideo; se omite su listener")
                return
            }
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
            val input = findViewById<EditText>(R.id.etIpVideo)?.text?.toString()?.trim().orEmpty()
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
        val input = findViewById<EditText>(R.id.etIpVideo)?.text?.toString() ?: ""
        return buildCameraStreamUrl(input, channel)
    }

    private fun reloadStreams() {
        if (!::libVLC.isInitialized) {
            android.util.Log.e("AppStartup", "No se pueden recargar streams: LibVLC no se inicializó")
            return
        }

        try {
            val urlOptical = getStreamUrl(1) // Channel 1 = Optical / RGB
            val urlThermal = getStreamUrl(2) // Channel 2 = Thermal

            android.util.Log.d("StreamChannelDebug", "RELOAD -> RGB MediaPlayer (Ch 1) URL: $urlOptical")
            android.util.Log.d("StreamChannelDebug", "RELOAD -> Thermal MediaPlayer (Ch 2) URL: $urlThermal")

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
            android.util.Log.e("AppStartup", "Error al recargar streams RTSP", e)
        }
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

    private suspend fun saveToGallery(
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
            val fallback = withContext(Dispatchers.Main) {
                val view = findViewById<View>(R.id.videoContainer)
                getFallbackBitmap(view)
            }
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

    private fun initJoystickDiagnostic() {
        tvJoystickDiagnostic = findViewById(R.id.tvJoystickDiagnostic) ?: run {
            android.util.Log.e("AppStartup", "tvJoystickDiagnostic no encontrado en el layout")
            return
        }
    }

    /**
     * Actualiza el texto de diagnóstico de joystick en pantalla para verificar
     * qué envía el CUAV H16 (u otro gamepad) sin depender de Logcat por USB.
     *
     * @param source Valor de source del MotionEvent/KeyEvent (hexadecimal).
     * @param deviceName Nombre del dispositivo de entrada.
     * @param axes Ejes no nulos (puede ser "none").
     * @param keyCode Tecla recibida o "n/a".
     * @param command Comando PTZ disparado (`startMove`/`stopMove`/`null`).
     */
    @SuppressLint("SetTextI18n")
    private fun updateJoystickDiagnostic(
        source: Int,
        deviceName: String,
        axes: String,
        keyCode: String,
        command: String?
    ) {
        val sourceStr = "0x${source.toString(16)}"
        val cmdStr = command ?: "center/stop"
        val text = buildString {
            append("Joystick | src=$sourceStr dev=$deviceName | axes=[$axes] | key=$keyCode | cmd=$cmdStr")
        }
        tvJoystickDiagnostic.text = text
        lastJoystickDiagnosticCommand = command
    }

    private fun initLibVlcStreams() {
        val vlc = try {
            val options = arrayListOf("--network-caching=150", "--rtsp-tcp")
            LibVLC(this, options).also { libVLC = it }
        } catch (e: Throwable) {
            android.util.Log.e("AppStartup", "No se pudo inicializar LibVLC; la app continuará sin video", e)
            return
        }

        fun createPlayer(streamName: String, layout: VLCVideoLayout?, channel: Int): MediaPlayer? {
            if (layout == null) {
                android.util.Log.e("AppStartup", "No se encontró el layout del stream $streamName")
                return null
            }

            var player: MediaPlayer? = null
            try {
                val url = getStreamUrl(channel)
                android.util.Log.d("StreamChannelDebug", "INIT -> $streamName (Ch $channel) URL: $url")
                player = MediaPlayer(vlc)
                player.attachViews(layout, null, false, false)
                player.media = Media(vlc, Uri.parse(url)).apply {
                    setHWDecoderEnabled(true, false)
                }
                // La conexión RTSP es asíncrona; si la cámara está desconectada,
                // LibVLC reporta el error de reproducción sin impedir abrir la UI.
                player.play()
                return player
            } catch (e: Throwable) {
                try {
                    player?.release()
                } catch (releaseError: Throwable) {
                    android.util.Log.e("AppStartup", "Error liberando el reproductor $streamName", releaseError)
                }
                android.util.Log.e("AppStartup", "No se pudo iniciar el stream $streamName; se continuará con la app", e)
                return null
            }
        }

        mediaPlayerRgb = createPlayer(
            streamName = "RGB",
            layout = findViewById(R.id.videoRgb),
            channel = 1
        )
        mediaPlayerThermal = createPlayer(
            streamName = "Thermal",
            layout = findViewById(R.id.videoThermal),
            channel = 2
        )
    }

    override fun onDestroy() {
        requestJoystickStop()
        joystickTargets.close()
        super.onDestroy()
        try {
            mediaPlayerRgb?.release()
            mediaPlayerThermal?.release()
            if (::libVLC.isInitialized) {
                libVLC.release()
            }
        } catch (e: Throwable) {
            android.util.Log.e("AppStartup", "Error liberando recursos de MainActivity", e)
        }
    }
}
