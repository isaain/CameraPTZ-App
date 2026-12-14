package com.robotx30.controlcameraptz

import android.util.Log
import com.burgstaller.okhttp.AuthenticationCacheInterceptor
import com.burgstaller.okhttp.CachingAuthenticatorDecorator
import com.burgstaller.okhttp.digest.CachingAuthenticator
import com.burgstaller.okhttp.digest.Credentials
import com.burgstaller.okhttp.digest.DigestAuthenticator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Authenticator
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

/**
 * Resultado de una lectura de temperatura puntual o radiométrica en el sensor térmico.
 *
 * @property temperature Temperatura puntual en grados Celsius.
 * @property minTemp Temperatura mínima detectada en la escena o sensor.
 * @property maxTemp Temperatura máxima detectada en la escena o sensor.
 * @property errorMessage Mensaje de error si la lectura no estuvo disponible.
 */
data class ThermalReadingResult(
    val temperature: Double?,
    val minTemp: Double?,
    val maxTemp: Double?,
    val errorMessage: String?
)

/**
 * Controlador de la cámara PTZ (Óptica y Térmica) mediante comandos CGI HTTP (Digest/Basic Auth).
 *
 * @property cameraIp Dirección IP de la cámara.
 * @property username Nombre de usuario para autenticación.
 * @property password Contraseña para autenticación.
 */
class PTZController(
    var cameraIp: String = "192.168.1.108",
    var username: String = "admin",
    var password: String = "admin"
) {

    private val authCache = ConcurrentHashMap<String, CachingAuthenticator>()
    private val ptzCommandMutex = Mutex()
    private val activeContinuousCodes = ConcurrentHashMap.newKeySet<String>()
    private var successfulPtzMethod: Int = 1 // 1: with channel=1, 2: without channel

    private val client: OkHttpClient by lazy {
        val digestAuth = DigestAuthenticator(Credentials(username, password))
        val cachingDecorator = CachingAuthenticatorDecorator(digestAuth, authCache)

        val combinedAuth = object : Authenticator {
            override fun authenticate(route: Route?, response: Response): Request? {
                val header = response.header("WWW-Authenticate") ?: ""
                return if (header.contains("Digest", ignoreCase = true)) {
                    cachingDecorator.authenticate(route, response)
                } else {
                    val basicCred = okhttp3.Credentials.basic(username, password)
                    response.request.newBuilder().header("Authorization", basicCred).build()
                }
            }
        }

        OkHttpClient.Builder()
            .connectTimeout(800, TimeUnit.MILLISECONDS)
            .readTimeout(800, TimeUnit.MILLISECONDS)
            .writeTimeout(800, TimeUnit.MILLISECONDS)
            .connectionPool(okhttp3.ConnectionPool(10, 5, TimeUnit.MINUTES))
            .authenticator(combinedAuth)
            .addInterceptor(AuthenticationCacheInterceptor(authCache))
            .build()
    }

    /**
     * Extrae y limpia la dirección IP operativa de la cámara desde el campo configurado.
     *
     * @return Dirección IP en formato limpio (ej. `192.168.1.108`).
     */
    fun getCleanIp(): String {
        return try {
            var clean = cameraIp.trim()
            if (clean.contains("@")) {
                clean = clean.split("@")[1]
            }
            clean = clean.replace("rtsp://", "").replace("http://", "")
            clean.split(":")[0].split("/")[0]
        } catch (e: Exception) {
            "192.168.1.108"
        }
    }

    /**
     * Inicia el movimiento PTZ de la cámara con la velocidad especificada.
     *
     * @param code Código de movimiento PTZ (ej. `"Up"`, `"Down"`, `"Left"`, `"Right"`, `"ZoomTele"`).
     * @param speed Velocidad de movimiento (`1..8`, por defecto `8`).
     * @return `"OK"` si la petición fue exitosa, o código/mensaje de error.
     */
    suspend fun startMove(code: String, speed: Int = 8): String = withContext(Dispatchers.IO) {
        val boundedSpeed = speed.coerceIn(1, 8)
        ptzCommandMutex.withLock {
            val result = startMoveRequest(code, boundedSpeed)
            if (result == "OK") activeContinuousCodes.add(code)
            result
        }
    }

    private fun startMoveRequest(code: String, speed: Int): String {
        return try {
            val ip = getCleanIp()
            val url1 = "http://$ip/cgi-bin/ptz.cgi?action=start&channel=1&code=$code&arg1=$speed&arg2=$speed&arg3=$speed&arg4=0"
            val url2 = "http://$ip/cgi-bin/ptz.cgi?action=start&code=$code&arg1=$speed&arg2=$speed&arg3=$speed&arg4=0"

            if (successfulPtzMethod == 1) {
                val req1 = Request.Builder().url(url1).build()
                client.newCall(req1).execute().use { response ->
                    if (response.isSuccessful) return "OK"
                }
                successfulPtzMethod = 2
                val req2 = Request.Builder().url(url2).build()
                client.newCall(req2).execute().use { response ->
                    if (response.isSuccessful) return "OK"
                    "HTTP ${response.code}"
                }
            } else {
                val req2 = Request.Builder().url(url2).build()
                client.newCall(req2).execute().use { response ->
                    if (response.isSuccessful) return "OK"
                }
                successfulPtzMethod = 1
                val req1 = Request.Builder().url(url1).build()
                client.newCall(req1).execute().use { response ->
                    if (response.isSuccessful) return "OK"
                    "HTTP ${response.code}"
                }
            }
        } catch (e: Exception) {
            e.message ?: "Error"
        }
    }

    /**
     * Detiene el movimiento PTZ en curso.
     *
     * @param code Código de comando PTZ asociado.
     * @return `"OK"` si se detuvo correctamente, o error.
     */
    suspend fun stopMove(code: String = "Up"): String = withContext(Dispatchers.IO) {
        ptzCommandMutex.withLock {
            val result = stopMoveRequest(code)
            if (result == "OK") activeContinuousCodes.remove(code)
            result
        }
    }

    /**
     * Cambia la velocidad de los movimientos continuos activos sin dejar comandos en curso.
     * Detiene cada dirección registrada y la reinicia con la velocidad elegida (1..8).
     */
    suspend fun updateContinuousMoveSpeed(speed: Int): String = withContext(Dispatchers.IO) {
        val boundedSpeed = speed.coerceIn(1, 8)
        ptzCommandMutex.withLock {
            val activeCodes = activeContinuousCodes.toList()

            for (code in activeCodes) {
                val stopResult = stopMoveRequest(code)
                if (stopResult != "OK") {
                    return@withLock "Could not stop $code: $stopResult"
                }
                activeContinuousCodes.remove(code)
            }

            for (code in activeCodes) {
                val startResult = startMoveRequest(code, boundedSpeed)
                if (startResult != "OK") {
                    return@withLock "Could not restart $code: $startResult"
                }
                activeContinuousCodes.add(code)
            }
            "OK"
        }
    }

    private fun stopMoveRequest(code: String): String {
        return try {
            val ip = getCleanIp()
            val url1 = "http://$ip/cgi-bin/ptz.cgi?action=stop&channel=1&code=$code&arg1=0&arg2=0&arg3=0&arg4=0"
            val url2 = "http://$ip/cgi-bin/ptz.cgi?action=stop&code=$code&arg1=0&arg2=0&arg3=0&arg4=0"

            if (successfulPtzMethod == 1) {
                val req1 = Request.Builder().url(url1).build()
                client.newCall(req1).execute().use { response ->
                    if (response.isSuccessful) return "OK"
                }
                val req2 = Request.Builder().url(url2).build()
                client.newCall(req2).execute().use { response ->
                    if (response.isSuccessful) return "OK"
                    "HTTP ${response.code}"
                }
            } else {
                val req2 = Request.Builder().url(url2).build()
                client.newCall(req2).execute().use { response ->
                    if (response.isSuccessful) return "OK"
                }
                val req1 = Request.Builder().url(url1).build()
                client.newCall(req1).execute().use { response ->
                    if (response.isSuccessful) return "OK"
                    "HTTP ${response.code}"
                }
            }
        } catch (e: Exception) {
            e.message ?: "Error"
        }
    }

    /**
     * Envía un comando PTZ por un tiempo determinado y luego lo detiene.
     *
     * @param code Código de movimiento.
     * @param speed Velocidad (`1..8`).
     * @param durationMs Duración en milisegundos.
     * @return Resultado del comando.
     */
    suspend fun sendCommand(code: String, speed: Int = 8, durationMs: Long = 500): String {
        return withContext(Dispatchers.IO) {
            val startRes = startMove(code, speed)
            if (startRes != "OK") {
                return@withContext startRes
            }
            delay(durationMs.milliseconds)
            stopMove(code)
        }
    }

    /**
     * Toma una instantánea (fotografía) desde el canal indicado de la cámara.
     *
     * @param channel Canal de la cámara (`1` para térmico u óptico según modelo, `2` para el alternativo).
     * @return Arreglo de bytes con la imagen JPEG, o `null` si falla.
     */
    suspend fun takeSnapshot(channel: Int): ByteArray? {
        return withContext(Dispatchers.IO) {
            try {
                val ip = getCleanIp()
                val url = "http://$ip/cgi-bin/snapshot.cgi?channel=$channel"
                val request = Request.Builder().url(url).build()

                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        response.body?.bytes()
                    } else {
                        null
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }
        }
    }

    /**
     * Valida que la temperatura puntual en °C sea finita y esté en el rango físico del sensor.
     */
    private fun isValidThermalTemperature(temp: Double?): Boolean {
        if (temp == null || !temp.isFinite()) return false
        return temp in -40.0..550.0
    }

    /**
     * Consulta la temperatura puntual de un píxel térmico usando RadiometryManager.
     * Solo devuelve °C cuando la configuración de la cámara confirma Centigrade o Fahrenheit.
     * El endpoint de punto documenta TemperAver; no devuelve min/max de escena.
     *
     * @param sensorX Coordenada horizontal del sensor (0..639).
     * @param sensorY Coordenada vertical del sensor (0..511).
     */
    suspend fun getSpotTemperature(sensorX: Int, sensorY: Int): ThermalReadingResult =
        withContext(Dispatchers.IO) {
            val clampedX = sensorX.coerceIn(0, 639)
            val clampedY = sensorY.coerceIn(0, 511)
            val apiX = (clampedX * (THERMAL_API_COORDINATE_MAX.toDouble() / 639.0)).toInt()
            val apiY = (clampedY * (THERMAL_API_COORDINATE_MAX.toDouble() / 511.0)).toInt()

            Log.d(
                THERMAL_LOG_TAG,
                "coords controller=(" + sensorX + "," + sensorY + ") clamped=(" +
                    clampedX + "," + clampedY + ") apiScale=(" + apiX + "," + apiY +
                    ") channel=" + THERMAL_VIDEO_CHANNEL
            )

            val unitResponse = try {
                executeThermalGet(
                    endpoint = "/cgi-bin/configManager.cgi",
                    query = linkedMapOf("action" to "getConfig", "name" to "HeatImagingThermometry")
                )
            } catch (e: Exception) {
                Log.e(THERMAL_LOG_TAG, "Unit configuration communication error: " + describeCommunicationFailure(e))
                null
            }
            val unit = unitResponse?.takeIf { it.code in 200..299 }?.let { response ->
                parseThermalUnit(response.body).also { parsed ->
                    Log.d(THERMAL_LOG_TAG, "unit parse result=" + (parsed ?: "unrecognized"))
                }
            }

            val pointResponse = try {
                executeThermalGet(
                    endpoint = "/cgi-bin/RadiometryManager.cgi",
                    query = linkedMapOf(
                        "action" to "getRandomPointTemper",
                        "channel" to THERMAL_VIDEO_CHANNEL.toString(),
                        "coordinate[0]" to apiX.toString(),
                        "coordinate[1]" to apiY.toString()
                    )
                )
            } catch (e: Exception) {
                val cause = describeCommunicationFailure(e)
                Log.e(THERMAL_LOG_TAG, "point request communication failure: " + cause)
                return@withContext ThermalReadingResult(null, null, null, "Could not communicate with the camera: " + cause)
            }

            if (pointResponse.code !in 200..299) {
                val message = when (pointResponse.code) {
                    401, 403 -> "The camera rejected HTTP authentication (" + pointResponse.code + ")."
                    404 -> "The camera does not expose RadiometryManager.cgi (HTTP 404); spot measurement may not be supported."
                    else -> "The radiometry request returned HTTP " + pointResponse.code + "."
                }
                Log.e(THERMAL_LOG_TAG, "point request failed: HTTP " + pointResponse.code)
                return@withContext ThermalReadingResult(null, null, null, message)
            }

            val pointType = parseDahuaPointType(pointResponse.body)
            val rawTemperature = parseDahuaPointTemperature(pointResponse.body)
            Log.d(
                THERMAL_LOG_TAG,
                "point parse format=key-value type=" + (pointType ?: "missing/any") +
                    " rawTemperature=" + (rawTemperature?.toString() ?: "missing") +
                    " unit=" + (unit?.toString() ?: "unconfirmed")
            )

            if (rawTemperature == null) {
                val snippet = formatResponseSnippetForError(pointResponse.body, maxLen = 120)
                val reason = if (pointResponse.body.isBlank()) {
                    "The camera returned HTTP 200 with an empty body."
                } else {
                    "HTTP 200 with no recognizable temperature. Response: $snippet"
                }
                Log.e(THERMAL_LOG_TAG, "parse failure: " + reason)
                return@withContext ThermalReadingResult(null, null, null, reason)
            }

            val confirmedUnit = unit ?: run {
                Log.w(THERMAL_LOG_TAG, "TemperatureUnit was not explicitly reported by configManager; assuming CENTIGRADE")
                ThermalTemperatureUnit.CENTIGRADE
            }

            val temperatureC = when (confirmedUnit) {
                ThermalTemperatureUnit.CENTIGRADE -> rawTemperature
                ThermalTemperatureUnit.FAHRENHEIT -> (rawTemperature - 32.0) * 5.0 / 9.0
            }
            if (!isValidThermalTemperature(temperatureC)) {
                val snippet = formatResponseSnippetForError(pointResponse.body, maxLen = 120)
                val reason = "Temperature ($rawTemperature) is outside the expected physical range (-40..550 °C). Response: $snippet"
                Log.e(THERMAL_LOG_TAG, "parse validation failure: raw=" + rawTemperature + " unit=" + confirmedUnit + " celsius=" + temperatureC)
                return@withContext ThermalReadingResult(null, null, null, reason)
            }

            Log.i(
                THERMAL_LOG_TAG,
                "temperature result=" + String.format(java.util.Locale.US, "%.2f", temperatureC) + " °C sourceUnit=" + confirmedUnit
            )
            ThermalReadingResult(temperatureC, null, null, null)
        }

    private enum class ThermalTemperatureUnit {
        CENTIGRADE,
        FAHRENHEIT
    }

    private data class ThermalHttpResponse(val code: Int, val body: String)

    /**
     * Aplica la configuración de imagen térmica replicando exactamente los valores que usa la
     * interfaz web Karelics (camera.js -> `attr_picture`):
     *
     * - Paleta / pseudo-color: `VideoColor.Style` = valor de `VideoInColor.Style.SupportList`.
     * - Estilo: `VideoColor.Style` para canales no térmicos (`Gentle`/`Standard`/`Flamboyant`).
     * - Nitidez: `VideoInSharpness.Sharpness` (0..15).
     * - Orientación: `VideoImageControl.Flip` + `VideoImageControl.Rotate90`, con equivalencia
     *   0 = sin rotación, 1 = 90° horario, 3 = Flip 180°, 2 = 90° antihorario. `Mirror` se deja
     *   intacto porque la web Karelics no lo combina con Flip.
     * - FFC: `VideoInFFC.Mode` (Manual/Auto) y `VideoInFFC.Period` solo cuando el modo no es Manual.
     *
     * @param palette Valor de pseudo-color, p. ej. `WhiteHot`, `IronRed`, `RainbowEx`.
     * @param style Estilo de imagen (`Gentle`, `Standard`, `Flamboyant`).
     * @param sharpness Nitidez (0..15).
     * @param flipMode Modo de orientación (ver [ThermalFlipMode]).
     * @param ffcPeriodSeconds Periodo de FFC en segundos (1..86400). Se ignora si `ffcMode` es `Manual`.
     * @param ffcMode Modo de FFC (`Manual` o `Auto`). `null` mantiene el modo actual.
     */
    suspend fun applyThermalSettings(
        palette: String,
        style: String,
        sharpness: Int,
        flipMode: ThermalFlipMode,
        ffcPeriodSeconds: Int?,
        ffcMode: String? = null
    ): String = withContext(Dispatchers.IO) {
        if (palette !in THERMAL_PALETTE_VALUES) return@withContext "Unsupported thermal palette"
        if (style !in THERMAL_STYLE_VALUES) return@withContext "Unsupported thermal image style"
        if (sharpness !in 0..15) return@withContext "Sharpness must be between 0 and 15"
        if (ffcMode != null && ffcMode !in THERMAL_FFC_MODES) return@withContext "Unsupported FFC mode"
        if (ffcMode != "Manual" && ffcPeriodSeconds != null && ffcPeriodSeconds !in 1..86400) {
            return@withContext "FFC period must be between 1 and 86400 seconds"
        }

        Log.i(
            THERMAL_LOG_TAG,
            "applyThermalSettings requested: palette=" + palette + " style=" + style +
                " sharpness=" + sharpness + " flipMode=" + flipMode +
                " ffcMode=" + (ffcMode ?: "<keep>") + " ffcPeriod=" + (ffcPeriodSeconds ?: "<keep>")
        )

        val channelIndex = THERMAL_VIDEO_CHANNEL - 1
        val coreTables = try {
            mapOf(
                "ThermographyOptions" to readThermalConfigTable("ThermographyOptions"),
                "VideoInSharpness" to readThermalConfigTable("VideoInSharpness")
            )
        } catch (e: Exception) {
            Log.e(THERMAL_LOG_TAG, "Thermal config preflight failed", e)
            return@withContext "Could not read thermal config tables: " + describeCommunicationFailure(e)
        }

        // En la web Karelics la paleta de un canal térmico se publica como
        // `VideoInColor.Style` con los valores de `SupportList` (WhiteHot, IronRed, ...),
        // y en el backend se persiste con `setConfig` sobre la tabla VideoColor.
        // Se prueba VideoColor primero y luego VideoInColor por compatibilidad.
        val paletteField = try {
            val videoColor = readThermalConfigTable("VideoColor")
            findThermalConfigField(videoColor.body, "VideoColor", channelIndex, "Style")
                ?: findThermalConfigField(videoColor.body, "VideoColor", channelIndex, "Colorization")
                ?: runCatching {
                    val videoInColor = readThermalConfigTable("VideoInColor")
                    findThermalConfigField(videoInColor.body, "VideoInColor", channelIndex, "Colorization")
                }.getOrNull()
        } catch (e: Exception) {
            null
        } ?: findThermalConfigField(
            coreTables.getValue("ThermographyOptions").body, "ThermographyOptions", channelIndex, "Colorization"
        ) ?: return@withContext "Thermal channel Colorization/Style is not exposed (tried VideoColor, VideoInColor, ThermographyOptions)"

        Log.i(THERMAL_LOG_TAG, "thermal palette field resolved: " + paletteField + " -> " + palette)

        val styleField = try {
            val videoColor = readThermalConfigTable("VideoColor")
            findThermalConfigField(videoColor.body, "VideoColor", channelIndex, "Style")
                ?: run {
                    val legacy = readThermalConfigTable("VideoInColor")
                    findThermalConfigField(legacy.body, "VideoInColor", channelIndex, "Style")
                }
        } catch (e: Exception) {
            Log.w(THERMAL_LOG_TAG, "VideoColor config lookup failed; trying VideoInColor", e)
            runCatching {
                val legacy = readThermalConfigTable("VideoInColor")
                findThermalConfigField(legacy.body, "VideoInColor", channelIndex, "Style")
            }.getOrNull()
        } ?: return@withContext "Thermal channel Style is not exposed by VideoColor or VideoInColor"

        val sharpnessField = findThermalConfigField(
            coreTables.getValue("VideoInSharpness").body, "VideoInSharpness", channelIndex, "Sharpness"
        ) ?: return@withContext "Thermal channel Sharpness is not exposed by VideoInSharpness"

        // Orientación tal como la implementa camera.js en `#attr_pic_flip`:
        //   valor "0" -> Flip=false, Rotate90=0
        //   valor "1" -> Flip=false, Rotate90=1
        //   valor "3" -> Flip=true,  Rotate90=0
        //   valor "2" -> Flip=false, Rotate90=2
        // Es decir: Flip solo se activa en la opción 3 (180°) y Rotate90 toma el valor del modo.
        val videoImageControl = runCatching { readThermalConfigTable("VideoImageControl") }.getOrNull()
        val videoInRotate = runCatching { readThermalConfigTable("VideoInRotate") }.getOrNull()

        fun resolveOrientationField(field: String): String? {
            val fromImageControl = videoImageControl?.let {
                findThermalConfigField(it.body, "VideoImageControl", channelIndex, field)
            }
            if (fromImageControl != null) return fromImageControl
            return videoInRotate?.let {
                findThermalConfigField(it.body, "VideoInRotate", channelIndex, field)
            }
        }

        val flipField = resolveOrientationField("Flip")
            ?: return@withContext "Thermal channel Flip is not exposed by VideoImageControl or VideoInRotate"
        val rotate90Field = resolveOrientationField("Rotate90")

        val coreSettings = listOf(
            "thermal palette" to (paletteField to palette),
            "thermal style" to (styleField to style),
            "thermal sharpness" to (sharpnessField to sharpness.toString())
        )

        val orientationSettings = buildList {
            add("thermal flip" to (flipField to if (flipMode.flip) "true" else "false"))
            if (rotate90Field != null) {
                add("thermal rotate90" to (rotate90Field to flipMode.rotate90.toString()))
            }
        }

        for ((group, setting) in coreSettings + orientationSettings) {
            val response = try {
                executeThermalGet(
                    "/cgi-bin/configManager.cgi",
                    linkedMapOf("action" to "setConfig", setting.first to setting.second)
                )
            } catch (e: Exception) {
                Log.e(THERMAL_LOG_TAG, "Could not apply " + group + " field " + setting.first, e)
                return@withContext group + " communication error: " + describeCommunicationFailure(e)
            }
            val body = response.body.trim()
            if (response.code !in 200..299 || !body.equals("OK", ignoreCase = true)) {
                Log.w(
                    THERMAL_LOG_TAG,
                    "Camera rejected " + group + " field=" + setting.first +
                        " HTTP " + response.code + " body=" + body
                )
                return@withContext group + " rejected by camera (HTTP " + response.code + "): " + body
            }
        }
        Log.i(
            THERMAL_LOG_TAG,
            "thermal orientation applied: flip=" + flipMode.flip + " rotate90=" + flipMode.rotate90
        )

        // FFC: `VideoInFFC.Mode` (Manual/Auto) controla si se muestra y aplica el periodo.
        val ffcTable = runCatching { readThermalConfigTable("VideoInFFC") }.getOrNull()
        val ffcModeField = ffcTable?.let {
            findThermalConfigField(it.body, "VideoInFFC", channelIndex, "Mode")
        }
        val ffcPeriodField = ffcTable?.let {
            findThermalConfigField(it.body, "VideoInFFC", channelIndex, "Period")
        }

        var ffcWarning: String? = null
        if (ffcModeField != null && ffcMode != null) {
            try {
                val response = executeThermalGet(
                    "/cgi-bin/configManager.cgi",
                    linkedMapOf("action" to "setConfig", ffcModeField to ffcMode)
                )
                val body = response.body.trim()
                if (response.code !in 200..299 || !body.equals("OK", ignoreCase = true)) {
                    Log.w(THERMAL_LOG_TAG, "FFC mode rejected: HTTP " + response.code + " body=" + body)
                    ffcWarning = "FFC Mode was rejected (HTTP " + response.code + "): " + body
                }
            } catch (e: Exception) {
                Log.e(THERMAL_LOG_TAG, "Could not apply FFC mode", e)
                ffcWarning = "FFC Mode failed: " + describeCommunicationFailure(e)
            }
        }

        // En modo Manual la web Karelics oculta el periodo: no lo envía.
        val effectiveFfcMode = ffcMode ?: ffcTable?.let {
            Regex("(?im)table\\.VideoInFFC\\[" + channelIndex + "]\\.Mode\\s*=\\s*(\\w+)")
                .find(it.body)?.groupValues?.getOrNull(1)
        }
        val shouldApplyPeriod = effectiveFfcMode != "Manual" && ffcPeriodSeconds != null

        if (shouldApplyPeriod) {
            if (ffcPeriodField == null) {
                ffcWarning = "VideoInFFC does not expose Period for this channel"
            } else {
                try {
                    val response = executeThermalGet(
                        "/cgi-bin/configManager.cgi",
                        linkedMapOf("action" to "setConfig", ffcPeriodField to ffcPeriodSeconds.toString())
                    )
                    val body = response.body.trim()
                    if (response.code !in 200..299 || !body.equals("OK", ignoreCase = true)) {
                        Log.w(THERMAL_LOG_TAG, "FFC period rejected: HTTP " + response.code + " body=" + body)
                        ffcWarning = "FFC Period was rejected (HTTP " + response.code + "): " + body
                    }
                } catch (e: Exception) {
                    Log.e(THERMAL_LOG_TAG, "Could not apply FFC period field " + ffcPeriodField, e)
                    ffcWarning = "FFC Period failed: " + describeCommunicationFailure(e)
                }
            }
        }

        return@withContext ffcWarning ?: "OK"
    }

    /**
     * Inicializa la lente térmica (`ThermalLensInit`), equivalente al botón `onLensInit` de
     * camera.js que ejecuta `PTZ.start("ThermalLensInit", 0, 0, 0)`.
     */
    suspend fun thermalLensInit(): String = withContext(Dispatchers.IO) {
        try {
            val ip = getCleanIp()
            val url = "http://$ip/cgi-bin/ptz.cgi?action=start&channel=1&code=ThermalLensInit&arg1=0&arg2=0&arg3=0&arg4=0"
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                val body = response.body?.string().orEmpty().trim()
                Log.d(THERMAL_LOG_TAG, "ThermalLensInit HTTP " + response.code + " body=" + body)
                if (response.isSuccessful && (body.isEmpty() || body.equals("OK", ignoreCase = true))) {
                    "OK"
                } else {
                    "ThermalLensInit rejected (HTTP " + response.code + "): " + body
                }
            }
        } catch (e: Exception) {
            "ThermalLensInit failed: " + describeCommunicationFailure(e)
        }
    }

    private fun readThermalConfigTable(name: String): ThermalHttpResponse {
        val response = executeThermalGet(
            "/cgi-bin/configManager.cgi",
            linkedMapOf("action" to "getConfig", "name" to name)
        )
        if (response.code !in 200..299 || response.body.startsWith("Error", ignoreCase = true)) {
            throw IOException("getConfig $name returned HTTP " + response.code + ": " + response.body)
        }
        return response
    }

    private fun findThermalConfigField(
        body: String,
        table: String,
        channelIndex: Int,
        field: String
    ): String? {
        val pattern = Regex(
            """(?im)^table\.(""" + Regex.escape(table) + """\[""" + channelIndex +
                """\](?:\[\d+\])?\.""" + Regex.escape(field) + """)\s*="""
        )
        return pattern.findAll(body).map { it.groupValues[1] }.firstOrNull()
    }

    private fun formatPtzDegrees(value: Double): String =
        if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()

    private fun executeThermalGet(endpoint: String, query: Map<String, String>): ThermalHttpResponse {
        val urlBuilder = HttpUrl.Builder()
            .scheme("http")
            .host(getCleanIp())
            .addPathSegments(endpoint.trimStart('/'))
        query.forEach { (name, value) -> urlBuilder.addQueryParameter(name, value) }

        val url = urlBuilder.build()
        val request = Request.Builder().url(url).get().build()
        Log.d(THERMAL_LOG_TAG, "request method=GET url=" + url + " channelIndex=1 thermalVideoChannel=" + THERMAL_VIDEO_CHANNEL)

        return client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            Log.d(THERMAL_LOG_TAG, "response url=" + url + " http=" + response.code)
            Log.d(THERMAL_LOG_TAG, "response full body=" + body)
            ThermalHttpResponse(response.code, body)
        }
    }

    private fun parseThermalUnit(body: String): ThermalTemperatureUnit? {
        val match = Regex(
            """(?im)(?:^|[\s;,{}"'])(?:table\.)?(?:TemperatureUnit|TempUnit|Unit)\s*[:=]\s*["']?(Centigrade|Celsius|Fahrenheit|C|F)\b"""
        ).find(body) ?: return null
        return when (match.groupValues[1].lowercase()) {
            "centigrade", "celsius", "c" -> ThermalTemperatureUnit.CENTIGRADE
            "fahrenheit", "f" -> ThermalTemperatureUnit.FAHRENHEIT
            else -> null
        }
    }

    private fun parseDahuaPointType(body: String): String? {
        if (body.isBlank()) return null
        val regex = Regex(
            """(?i)(?:^|[\s;,{}"'])(?:table\.)?TempInfo(?:\s*\[\s*\d+\])?\.(?:Type|type)\s*[:=]\s*["']?([A-Za-z0-9_]+)"""
        )
        return regex.find(body)?.groupValues?.get(1)
    }

    private fun parseDahuaPointTemperature(body: String): Double? {
        if (body.isBlank()) return null

        // 1. TempInfo keys: TempInfo.TemperAver, TempInfo[0].Temper, TempInfo.SpotTemperature, etc.
        val tempInfoRegex = Regex(
            """(?i)(?:^|[\s;,{}"'])(?:table\.)?TempInfo(?:\s*\[\s*\d+\])?\.(?:TemperAver|SpotTemperature|Temper|Temperature|TemperMax|TemperMin|temp|spot_temp|point_temp|value|val)\s*[:=]\s*["']?([+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?)"""
        )
        tempInfoRegex.find(body)?.groupValues?.get(1)?.toDoubleOrNull()?.let { return it }

        // 2. Direct keys: TemperAver, SpotTemperature, Temper, Temperature, TemperMax, TemperMin, temp, etc.
        val directKeyRegex = Regex(
            """(?i)(?:^|[\s;,{}"'])(?:TemperAver|SpotTemperature|Temper|Temperature|TemperMax|TemperMin|spot_temp|point_temp)\s*[:=]\s*["']?([+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?)"""
        )
        directKeyRegex.find(body)?.groupValues?.get(1)?.toDoubleOrNull()?.let { return it }

        // 3. JSON or key-value style with quotes/colon: "temperature": 36.5, "temp": 36.5, etc.
        val jsonKeyRegex = Regex(
            """(?i)["']?(?:TempInfo(?:\s*\[\s*\d+\])?\.)?(?:TemperAver|SpotTemperature|Temper|Temperature|TemperMax|TemperMin|spot_temp|point_temp|temp)["']?\s*[:=]\s*["']?([+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?)"""
        )
        jsonKeyRegex.find(body)?.groupValues?.get(1)?.toDoubleOrNull()?.let { return it }

        // 4. Broad fallback: any key containing "temp" followed by = or : and a number
        val genericTempRegex = Regex(
            """(?i)(?:^|[\s;,{}"'])[^=:\s"'{}]*temp(?:erature|er|aver|max|min|spot)?[^=:\s"'{}]*\s*[:=]\s*["']?([+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?)"""
        )
        genericTempRegex.find(body)?.groupValues?.get(1)?.toDoubleOrNull()?.let { return it }

        return null
    }

    private fun formatResponseSnippetForError(body: String, maxLen: Int = 120): String {
        if (body.isBlank()) return "(empty)"
        val cleaned = body.replace("\r", "")
            .split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("; ")
        val sanitized = sanitizeThermalDiagnosticBody(cleaned)
        return if (sanitized.length > maxLen) {
            sanitized.take(maxLen) + "…"
        } else {
            sanitized
        }
    }

    private fun describeCommunicationFailure(error: Exception): String = when (error) {
        is SocketTimeoutException -> "request timed out"
        is UnknownHostException -> "could not resolve the camera host"
        is ConnectException -> "could not establish an HTTP connection"
        is IOException -> "network failure (" + error.javaClass.simpleName + ")"
        else -> error.javaClass.simpleName + " during the HTTP request"
    }

    private fun sanitizeThermalDiagnosticBody(body: String): String {
        val sensitiveAssignment = Regex(
            """(?i)(["']?(?:password|passwd|token|access_token|authorization|cookie|secret|credential|session|api[_-]?key)["']?\s*[=:]\s*)(["']?)([^"'\s,;&}]+)(["']?)"""
        )
        val withoutSecrets = sensitiveAssignment.replace(body) { match ->
            match.groupValues[1] + match.groupValues[2] + "<redacted>" + match.groupValues[4]
        }
        val withoutUrls = Regex("""(?i)https?://[^\s"'<>]+""").replace(withoutSecrets, "<url-redacted>")
        return if (withoutUrls.length > 500) withoutUrls.take(500) + "…" else withoutUrls
    }

    /**
     * Moves the camera to an absolute position in degrees or to a saved preset.
     *
     * Pan is accepted in -180..180 degrees and sent as its equivalent 0..360 degree bearing.
     * Tilt is 0..90 degrees, zoom is 1..30, and speed is 1..8.
     * Any active continuous PTZ move started by this controller is stopped before positioning.
     *
     * @param presetIndex Saved camera preset (1..255). When provided, pan, tilt, and zoom are ignored.
     * @return `"OK"` when the camera accepts the command, or a descriptive error.
     */
    suspend fun moveToPosition(
        pan: Double = 0.0,
        tilt: Double = 0.0,
        zoom: Double = 1.0,
        speed: Int = ABSOLUTE_POSITION_DEFAULT_SPEED,
        presetIndex: Int? = null,
        timeoutMs: Long = ABSOLUTE_POSITION_TIMEOUT_MS
    ): String {
        if (speed !in 1..8) return "PTZ speed must be between 1 and 8"
        if (presetIndex != null) {
            if (presetIndex !in 1..255) return "Preset index must be between 1 and 255"
        } else {
            if (!pan.isFinite() || pan !in ABSOLUTE_PAN_MIN_DEGREES..ABSOLUTE_PAN_MAX_DEGREES) {
                return "Pan must be between $ABSOLUTE_PAN_MIN_DEGREES° and $ABSOLUTE_PAN_MAX_DEGREES°"
            }
            if (!tilt.isFinite() || tilt !in ABSOLUTE_TILT_MIN_DEGREES..ABSOLUTE_TILT_MAX_DEGREES) {
                return "Tilt must be between $ABSOLUTE_TILT_MIN_DEGREES° and $ABSOLUTE_TILT_MAX_DEGREES°"
            }
            if (!zoom.isFinite() || zoom !in ABSOLUTE_ZOOM_MIN..ABSOLUTE_ZOOM_MAX) {
                return "Zoom must be between $ABSOLUTE_ZOOM_MIN and $ABSOLUTE_ZOOM_MAX"
            }
        }

        return withContext(Dispatchers.IO) {
            ptzCommandMutex.withLock {
                try {
                    withTimeout(timeoutMs) {
                        for (code in activeContinuousCodes.toList()) {
                            val stopResult = stopMoveRequest(code)
                            if (stopResult != "OK") {
                                Log.w(ABSOLUTE_PTZ_LOG_TAG, "Could not stop continuous movement code=$code: $stopResult")
                                return@withTimeout "Could not stop $code: $stopResult"
                            }
                            activeContinuousCodes.remove(code)
                            Log.d(ABSOLUTE_PTZ_LOG_TAG, "Continuous movement stopped code=$code")
                        }

                        val ip = getCleanIp()
                        val requestChannels = listOf<Int?>(ABSOLUTE_POSITION_CHANNEL, 0, null).distinct()
                        val requestUrls = requestChannels.map { channel ->
                            val urlBuilder = HttpUrl.Builder()
                                .scheme(ABSOLUTE_POSITION_SCHEME)
                                .host(ip)
                                .addPathSegments(ABSOLUTE_POSITION_PATH)
                                .addQueryParameter("action", ABSOLUTE_POSITION_ACTION)
                            if (channel != null) {
                                urlBuilder.addQueryParameter("channel", channel.toString())
                            }

                            if (presetIndex != null) {
                                urlBuilder
                                    .addQueryParameter("code", "GotoPreset")
                                    .addQueryParameter("arg1", "0")
                                    .addQueryParameter("arg2", presetIndex.toString())
                                    .addQueryParameter("arg3", "0")
                                    .addQueryParameter("arg4", "0")
                            } else {
                                val panDegrees = (((pan % 360.0) + 360.0) % 360.0)
                                urlBuilder
                                    .addQueryParameter("code", ABSOLUTE_POSITION_CODE)
                                    .addQueryParameter("arg1", formatPtzDegrees(panDegrees))
                                    .addQueryParameter("arg2", formatPtzDegrees(tilt))
                                    .addQueryParameter("arg3", zoom.toString())
                                    .addQueryParameter("arg4", speed.toString())
                            }
                            urlBuilder.build().toString()
                        }

                        var lastError = "Error positioning the camera"
                        for (url in requestUrls) {
                            Log.d(ABSOLUTE_PTZ_LOG_TAG, "PTZ position request GET $url")
                            try {
                                client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                                    val body = response.body?.string().orEmpty().trim()
                                    val result = if (response.isSuccessful &&
                                        (body.isEmpty() || body.equals("OK", ignoreCase = true))
                                    ) {
                                        "OK"
                                    } else if (response.isSuccessful) {
                                        body.ifEmpty { "Unrecognized CGI response" }.take(120)
                                    } else {
                                        "HTTP ${response.code}"
                                    }
                                    val logMessage =
                                        "PTZ position response URL=$url HTTP ${response.code}: body=${sanitizeThermalDiagnosticBody(body)} result=$result"
                                    if (result == "OK") {
                                        Log.d(ABSOLUTE_PTZ_LOG_TAG, logMessage)
                                        return@withTimeout "OK"
                                    }
                                    Log.w(ABSOLUTE_PTZ_LOG_TAG, logMessage)
                                    lastError = result
                                }
                            } catch (e: Exception) {
                                lastError = e.message ?: "Communication error"
                                Log.w(ABSOLUTE_PTZ_LOG_TAG, "Error sending PTZ position request URL=$url", e)
                            }
                        }
                        lastError
                    }
                } catch (e: TimeoutCancellationException) {
                    "Positioning timed out ($timeoutMs ms)"
                } catch (e: Exception) {
                    e.message ?: "Error moving to position"
                }
            }
        }
    }

    /**
     * Moves the camera to an absolute position in degrees.
     *
     * Pan accepts -180..180 degrees and is sent as its equivalent 0..360 bearing; tilt accepts 0..90 degrees.
     * When [zoom] is null, the current zoom is queried and preserved.
     */
    suspend fun moveToAbsolutePosition(
        pan: Double,
        tilt: Double,
        zoom: Double? = null,
        speed: Int = ABSOLUTE_POSITION_DEFAULT_SPEED,
        timeoutMs: Long = ABSOLUTE_POSITION_TIMEOUT_MS
    ): String {
        if (!pan.isFinite() || pan !in ABSOLUTE_PAN_MIN_DEGREES..ABSOLUTE_PAN_MAX_DEGREES) {
            return "Pan must be between $ABSOLUTE_PAN_MIN_DEGREES° and $ABSOLUTE_PAN_MAX_DEGREES°"
        }
        if (!tilt.isFinite() || tilt !in ABSOLUTE_TILT_MIN_DEGREES..ABSOLUTE_TILT_MAX_DEGREES) {
            return "Tilt must be between $ABSOLUTE_TILT_MIN_DEGREES° and $ABSOLUTE_TILT_MAX_DEGREES°"
        }
        if (zoom != null && (!zoom.isFinite() || zoom !in ABSOLUTE_ZOOM_MIN..ABSOLUTE_ZOOM_MAX)) {
            return "Zoom must be between $ABSOLUTE_ZOOM_MIN and $ABSOLUTE_ZOOM_MAX"
        }

        val resolvedZoom = zoom ?: withContext(Dispatchers.IO) {
            queryCurrentZoom()?.toDouble()
        } ?: return "Could not read the current zoom; enter a zoom value"

        return moveToPosition(
            pan = pan,
            tilt = tilt,
            zoom = resolvedZoom,
            speed = speed,
            timeoutMs = timeoutMs
        )
    }

    private fun queryCurrentZoom(): Int? {
        val ip = getCleanIp()
        val urls = listOf(true, false).map { includeChannel ->
            val urlBuilder = HttpUrl.Builder()
                .scheme(ABSOLUTE_POSITION_SCHEME)
                .host(ip)
                .addPathSegments(ABSOLUTE_POSITION_PATH)
                .addQueryParameter("action", ABSOLUTE_STATUS_ACTION)
            if (includeChannel) {
                urlBuilder.addQueryParameter("channel", ABSOLUTE_POSITION_CHANNEL.toString())
            }
            urlBuilder.build()
        }
        val zoomRegex = Regex(
            """(?im)status\.(?:Abs)?Position\s*=\s*[-+\d.]+\s*,\s*[-+\d.]+\s*,\s*([-+\d.]+)"""
        )

        for (url in urls) {
            Log.i(ABSOLUTE_PTZ_LOG_TAG, "request GET $url")
            try {
                client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    val zoom = if (response.isSuccessful) {
                        zoomRegex.find(body)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.roundToInt()
                    } else {
                        null
                    }
                    Log.i(
                        ABSOLUTE_PTZ_LOG_TAG,
                        "status response HTTP ${response.code}: ${sanitizeThermalDiagnosticBody(body)}"
                    )
                    if (zoom != null && zoom in ABSOLUTE_ZOOM_MIN.toInt()..ABSOLUTE_ZOOM_MAX.toInt()) {
                        return zoom
                    }
                }
            } catch (e: Exception) {
                Log.w(ABSOLUTE_PTZ_LOG_TAG, "Could not query PTZ zoom", e)
            }
        }
        return null
    }

    /**
     * Reads current pan and zoom from PositionABS status so Stow can change tilt without panning or zooming.
     */
    private fun queryCurrentPanAndZoom(): Pair<Double, Double>? {
        val positionRegex = Regex(
            """(?im)status\.(?:Abs)?Position\s*=\s*([-+\d.]+)\s*,\s*[-+\d.]+\s*,\s*([-+\d.]+)"""
        )
        val ip = getCleanIp()
        for (channel in listOf(ABSOLUTE_POSITION_CHANNEL, 0, null).distinct()) {
            val urlBuilder = HttpUrl.Builder()
                .scheme(ABSOLUTE_POSITION_SCHEME)
                .host(ip)
                .addPathSegments(ABSOLUTE_POSITION_PATH)
                .addQueryParameter("action", ABSOLUTE_STATUS_ACTION)
            if (channel != null) urlBuilder.addQueryParameter("channel", channel.toString())
            val url = urlBuilder.build()
            try {
                client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    val match = if (response.isSuccessful) positionRegex.find(body) else null
                    val pan = match?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                    val zoom = match?.groupValues?.getOrNull(2)?.toDoubleOrNull()
                    Log.d(
                        ABSOLUTE_PTZ_LOG_TAG,
                        "Stow status response URL=$url HTTP " + response.code + ": " +
                            sanitizeThermalDiagnosticBody(body)
                    )
                    if (pan != null && pan.isFinite() && zoom != null &&
                        zoom in ABSOLUTE_ZOOM_MIN..ABSOLUTE_ZOOM_MAX
                    ) {
                        return pan to zoom
                    }
                }
            } catch (e: Exception) {
                Log.w(ABSOLUTE_PTZ_LOG_TAG, "Could not read PTZ position before Stow: $url", e)
            }
        }
        return null
    }

    /**
     * Mueve la cámara usando la **escala absoluta exacta de la interfaz Karelics**
     * (ptzSetting.js: `ptz_set_abs_x` 0..3600, `ptz_set_abs_y` 0..900, `ptz_set_abs_zoom` 1..128).
     *
     * Envía `PTZ.start("PositionABS", x, y, zoom)` como décimas de grado:
     * `arg1 = x/10`, `arg2 = y/10`, `arg3 = zoom`, `arg4 = speed`.
     *
     * @param panUnits Pan en décimas de grado (0..3600 = 0.0°..360.0°).
     * @param tiltUnits Tilt en décimas de grado (0..900 = 0.0°..90.0°).
     * @param zoom Zoom absoluto (1..128).
     * @param speed Velocidad (`1..8`).
     * @return `"OK"` o mensaje de error.
     */
    suspend fun moveToKarelicsPosition(
        panUnits: Int,
        tiltUnits: Int,
        zoom: Int,
        speed: Int = ABSOLUTE_POSITION_DEFAULT_SPEED,
        timeoutMs: Long = ABSOLUTE_POSITION_TIMEOUT_MS
    ): String {
        if (panUnits !in KARELICS_PAN_UNIT_MIN..KARELICS_PAN_UNIT_MAX) {
            return "Pan must be between $KARELICS_PAN_UNIT_MIN and $KARELICS_PAN_UNIT_MAX (tenths of degree)"
        }
        if (tiltUnits !in KARELICS_TILT_UNIT_MIN..KARELICS_TILT_UNIT_MAX) {
            return "Tilt must be between $KARELICS_TILT_UNIT_MIN and $KARELICS_TILT_UNIT_MAX (tenths of degree)"
        }
        if (zoom !in KARELICS_ZOOM_MIN..KARELICS_ZOOM_MAX) {
            return "Zoom must be between $KARELICS_ZOOM_MIN and $KARELICS_ZOOM_MAX"
        }
        if (speed !in 1..8) return "PTZ speed must be between 1 and 8"

        val panDegrees = panUnits / KARELICS_UNITS_PER_DEGREE
        val tiltDegrees = tiltUnits / KARELICS_UNITS_PER_DEGREE
        Log.d(
            ABSOLUTE_PTZ_LOG_TAG,
            "Karelics PositionABS pan=$panUnits(\"$panDegrees°\") tilt=$tiltUnits(" +
                "\"$tiltDegrees°\") zoom=$zoom speed=$speed"
        )
        return moveToPosition(
            pan = panDegrees,
            tilt = tiltDegrees,
            zoom = zoom.toDouble(),
            speed = speed,
            timeoutMs = timeoutMs
        )
    }

    /**
     * Mueve la cámara a la **Posición Protegida** (cámara apuntando hacia abajo / al suelo).
     *
     * Protege el lente óptico y térmico del viento, gravilla y luz solar durante desplazamientos.
     * Usa la escala Karelics: conserva el pan actual (o [DEFAULT_FORWARD_PAN_UNITS]) y lleva el
     * tilt a `y=900` (90° hacia abajo, límite máximo de tilt en Karelics) con `zoom=1`.
     *
     * @param speed Velocidad de movimiento (`1..8`, por defecto `8`).
     * @param usePreset Se conserva por compatibilidad; Stow siempre usa tilt abajo en escala Karelics.
     * @return `"OK"` si la operación se ejecutó correctamente, o mensaje de error.
     */
    suspend fun moveToProtectedPosition(
        speed: Int = ABSOLUTE_POSITION_DEFAULT_SPEED,
        usePreset: Boolean = false
    ): String {
        Log.d(
            ABSOLUTE_PTZ_LOG_TAG,
            "Stow requests tilt-only movement in Karelics scale; preserving current pan, zoom=1 (usePreset=$usePreset)"
        )
        val currentPosition = withContext(Dispatchers.IO) { queryCurrentPanAndZoom() }
        val panDegrees = if (currentPosition != null) {
            (((currentPosition.first + 180.0) % 360.0) + 360.0) % 360.0 - 180.0
        } else {
            DEFAULT_FORWARD_PAN
        }
        val panUnits = normalizePanUnits((panDegrees * KARELICS_UNITS_PER_DEGREE).roundToInt())
        Log.d(
            ABSOLUTE_PTZ_LOG_TAG,
            "Stow Karelics pan=$panUnits tilt=$DEFAULT_PROTECTED_TILT_UNITS zoom=$KARELICS_ZOOM_MIN speed=$speed"
        )
        return moveToKarelicsPosition(
            panUnits = panUnits,
            tiltUnits = DEFAULT_PROTECTED_TILT_UNITS,
            zoom = KARELICS_ZOOM_MIN,
            speed = speed
        )
    }

    /** Normaliza un pan en décimas de grado al rango 0..3600 de Karelics. */
    private fun normalizePanUnits(panUnits: Int): Int {
        val normalized = ((panUnits % KARELICS_PAN_UNIT_MAX) + KARELICS_PAN_UNIT_MAX) % KARELICS_PAN_UNIT_MAX
        return normalized
    }

    /**
     * Mueve la cámara hacia el frente nivelado usando la escala absoluta de Karelics.
     *
     * Front: `x=900` (90°), `y=0` (nivelado), `zoom=1`.
     *
     * @param speed PTZ movement speed (1..8).
     * @param usePreset When true, moves to [DEFAULT_FORWARD_PRESET]; otherwise uses the Karelics coordinates.
     */
    suspend fun moveToFrontPosition(
        speed: Int = ABSOLUTE_POSITION_DEFAULT_SPEED,
        usePreset: Boolean = false
    ): String {
        return if (usePreset) {
            moveToPosition(presetIndex = DEFAULT_FORWARD_PRESET, speed = speed)
        } else {
            Log.d(
                ABSOLUTE_PTZ_LOG_TAG,
                "Front Karelics pan=$DEFAULT_FORWARD_PAN_UNITS tilt=$DEFAULT_FORWARD_TILT_UNITS " +
                    "zoom=${KARELICS_ZOOM_MIN} speed=$speed"
            )
            moveToKarelicsPosition(
                panUnits = DEFAULT_FORWARD_PAN_UNITS,
                tiltUnits = DEFAULT_FORWARD_TILT_UNITS,
                zoom = KARELICS_ZOOM_MIN,
                speed = speed
            )
        }
    }

    /** Backward-compatible name for the front position. */
    suspend fun moveToForwardPosition(
        speed: Int = ABSOLUTE_POSITION_DEFAULT_SPEED,
        usePreset: Boolean = false
    ): String {
        return moveToFrontPosition(speed, usePreset)
    }

    /**
     * Modos de orientación térmica, equivalentes a las opciones de `#attr_pic_flip` en
     * camera.js: valor 0 = sin rotación, 1 = 90° horario, 3 = Flip 180°, 2 = 90° antihorario.
     *
     * `Flip` solo se activa en el modo 180°; `Rotate90` toma el número del modo.
     */
    enum class ThermalFlipMode(val flip: Boolean, val rotate90: Int) {
        NONE(false, 0),
        CLOCKWISE_90(false, 1),
        FLIP_180(true, 0),
        CLOCKWISE_270(false, 2);

        companion object {
            fun from(flip: Boolean, rotate90: Int): ThermalFlipMode = when {
                flip -> FLIP_180
                rotate90 == 1 -> CLOCKWISE_90
                rotate90 == 2 -> CLOCKWISE_270
                else -> NONE
            }
        }
    }

    companion object {
        private const val THERMAL_LOG_TAG = "ThermalReading"
        private const val THERMAL_VIDEO_CHANNEL = 2
        private const val THERMAL_API_COORDINATE_MAX = 8192
        private val THERMAL_PALETTE_VALUES = linkedSetOf(
            "WhiteHot", "BlackHot", "IronRed", "Rainbow", "Lava", "RainbowEx",
            "Fusion", "BluishRed", "Amber", "AmberReversed", "IceBlue",
            "HighContrast", "GrayReversed", "HighTempRed", "LowTempBlue",
            "HotIron", "Medical", "Arctic", "Tint"
        )
        private val THERMAL_STYLE_VALUES = linkedSetOf("Gentle", "Standard", "Flamboyant")

        /** `VideoInFFC.Modes`: la cámara expone Manual y Auto. */
        val THERMAL_FFC_MODES: Set<String> = linkedSetOf("Manual", "Auto")

        /** `VideoInFFC.TemperMode.Levels` (B = Low/Middle/High en camera.js). */
        val THERMAL_TEMPER_MODE_LEVELS: Set<String> = linkedSetOf("Low", "Middle", "High")

        private const val ABSOLUTE_PTZ_LOG_TAG = "AbsolutePTZ"
        const val ABSOLUTE_POSITION_SCHEME = "http"
        const val ABSOLUTE_POSITION_PATH = "cgi-bin/ptz.cgi"
        const val ABSOLUTE_POSITION_ACTION = "start"
        const val ABSOLUTE_POSITION_CODE = "PositionABS"
        const val ABSOLUTE_STATUS_ACTION = "getStatus"
        /** Matches the PTZ channel used by the working directional movement commands. */
        const val ABSOLUTE_POSITION_CHANNEL = 1

        // --- Escala absoluta idéntica a la interfaz Karelics (ptzSetting.js) ---
        // ptz_set_abs_x  : 0..3600  (décimas de grado => 0.0°..360.0°)
        // ptz_set_abs_y  : 0..900   (décimas de grado => 0.0°..90.0°)
        // ptz_set_abs_zoom: 1..128
        const val KARELICS_PAN_UNIT_MIN = 0
        const val KARELICS_PAN_UNIT_MAX = 3600
        const val KARELICS_TILT_UNIT_MIN = 0
        const val KARELICS_TILT_UNIT_MAX = 900
        const val KARELICS_ZOOM_MIN = 1
        const val KARELICS_ZOOM_MAX = 128
        const val KARELICS_UNITS_PER_DEGREE = 10.0

        const val ABSOLUTE_PAN_MIN_DEGREES = -180.0
        const val ABSOLUTE_PAN_MAX_DEGREES = 180.0
        const val ABSOLUTE_TILT_MIN_DEGREES = 0.0
        const val ABSOLUTE_TILT_MAX_DEGREES = 90.0
        const val ABSOLUTE_ZOOM_MIN = KARELICS_ZOOM_MIN.toDouble()
        const val ABSOLUTE_ZOOM_MAX = KARELICS_ZOOM_MAX.toDouble()
        const val ABSOLUTE_POSITION_DEFAULT_SPEED = 8
        const val ABSOLUTE_POSITION_TIMEOUT_MS = 5_000L

        /** Front position is the robot's neutral 90-degree heading (Karelics x=900). */
        const val DEFAULT_FORWARD_PAN_BASE = 90.0
        const val FRONT_PAN_OFFSET = 0.0
        const val DEFAULT_FORWARD_PAN = DEFAULT_FORWARD_PAN_BASE + FRONT_PAN_OFFSET
        const val DEFAULT_FORWARD_PAN_UNITS = (DEFAULT_FORWARD_PAN * KARELICS_UNITS_PER_DEGREE).toInt()

        /** Stow tilt in degrees; 90 degrees points straight down (Karelics y=900). */
        const val DEFAULT_PROTECTED_TILT = 90.0
        const val DEFAULT_PROTECTED_TILT_UNITS = (DEFAULT_PROTECTED_TILT * KARELICS_UNITS_PER_DEGREE).toInt()

        /** Default Stow preset index retained for compatibility with older callers. */
        const val DEFAULT_PROTECTED_PRESET = 1

        /** Front tilt in degrees; 0 degrees is level. */
        const val DEFAULT_FORWARD_TILT = 0.0
        const val DEFAULT_FORWARD_TILT_UNITS = 0

        /** Default Front zoom (1x). */
        const val DEFAULT_FORWARD_ZOOM = 1.0

        /** Default Front preset index. */
        const val DEFAULT_FORWARD_PRESET = 2
    }
}
