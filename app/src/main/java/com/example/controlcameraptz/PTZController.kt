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
        ptzCommandMutex.withLock {
            val result = startMoveRequest(code, speed)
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
                Log.e(THERMAL_LOG_TAG, "Unit config communication error: " + describeCommunicationFailure(e))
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
                return@withContext ThermalReadingResult(null, null, null, "No se pudo comunicar con la cámara: " + cause)
            }

            if (pointResponse.code !in 200..299) {
                val message = when (pointResponse.code) {
                    401, 403 -> "La cámara rechazó la autenticación HTTP (" + pointResponse.code + ")."
                    404 -> "La cámara no expone RadiometryManager.cgi (HTTP 404); puede no admitir medición puntual."
                    else -> "La consulta radiométrica respondió HTTP " + pointResponse.code + "."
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
                    "La cámara respondió HTTP 200 sin contenido."
                } else {
                    "HTTP 200 sin temperatura reconocible. Resp: $snippet"
                }
                Log.e(THERMAL_LOG_TAG, "parse failure: " + reason)
                return@withContext ThermalReadingResult(null, null, null, reason)
            }

            val confirmedUnit = unit ?: run {
                Log.w(THERMAL_LOG_TAG, "TemperatureUnit no fue informado explícitamente por configManager; se asume CENTIGRADE")
                ThermalTemperatureUnit.CENTIGRADE
            }

            val temperatureC = when (confirmedUnit) {
                ThermalTemperatureUnit.CENTIGRADE -> rawTemperature
                ThermalTemperatureUnit.FAHRENHEIT -> (rawTemperature - 32.0) * 5.0 / 9.0
            }
            if (!isValidThermalTemperature(temperatureC)) {
                val snippet = formatResponseSnippetForError(pointResponse.body, maxLen = 120)
                val reason = "Temperatura recibida ($rawTemperature) fuera del rango físico esperado (-40..550 °C). Resp: $snippet"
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

    private fun executeThermalGet(endpoint: String, query: Map<String, String>): ThermalHttpResponse {
        val urlBuilder = HttpUrl.Builder()
            .scheme("http")
            .host(getCleanIp())
            .addPathSegments(endpoint.trimStart('/'))
        query.forEach { (name, value) -> urlBuilder.addQueryParameter(name, value) }

        val request = Request.Builder().url(urlBuilder.build()).get().build()
        val queryForLog = query.entries.joinToString(" ") { entry -> entry.key + "=" + entry.value }
        Log.d(THERMAL_LOG_TAG, "request method=GET endpoint=" + endpoint + " query=" + queryForLog)

        return client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            Log.d(THERMAL_LOG_TAG, "response endpoint=" + endpoint + " http=" + response.code)
            Log.d(THERMAL_LOG_TAG, "response body=" + sanitizeThermalDiagnosticBody(body))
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
        if (body.isBlank()) return "(vacío)"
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
        is SocketTimeoutException -> "tiempo de espera agotado"
        is UnknownHostException -> "no se pudo resolver el host de la cámara"
        is ConnectException -> "no se pudo establecer conexión HTTP"
        is IOException -> "fallo de red (" + error.javaClass.simpleName + ")"
        else -> error.javaClass.simpleName + " durante la petición HTTP"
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
     * Mueve la cámara PTZ a una posición específica definida por parámetros absolutos o un preset.
     *
     * Ejecuta la petición HTTP de forma asíncrona (`suspend`) utilizando un tiempo límite de espera ([timeoutMs])
     * y un manejo limpio de excepciones de conexión o cancelación.
     *
     * ### Modos de Operación:
     * * **Por Preset ([presetIndex] != null):** Envía el comando CGI `action=gotoserver&code=GotoPreset`.
     * * **Por Coordenadas Ángulo/Zoom ([presetIndex] == null):** Envía el comando CGI `action=moveTo&code=PositionAbs`.
     *
     * @param pan Ángulo horizontal Dahua (normalmente `0..3600`, décimas de grado).
     * @param tilt Ángulo vertical Dahua (normalmente `0..900`, décimas de grado; `900` = 90° hacia abajo).
     * @param zoom Nivel de zoom óptico (`1..30`).
     * @param speed Velocidad de desplazamiento (`1..8`, por defecto `8`).
     * @param presetIndex Índice de preset almacenado en la cámara (`1..255`). Si no es `null`, invalida [pan], [tilt] y [zoom].
     * @param timeoutMs Tiempo máximo de espera en milisegundos para la respuesta HTTP (por defecto `2000L`).
     * @return `"OK"` si la solicitud fue aceptada exitosamente por la cámara, o un mensaje de error descriptivo.
     */
    suspend fun moveToPosition(
        pan: Int = 0,
        tilt: Int = 0,
        zoom: Int = 1,
        speed: Int = 8,
        presetIndex: Int? = null,
        timeoutMs: Long = 2000L
    ): String {
        return withContext(Dispatchers.IO) {
            try {
                withTimeout(timeoutMs) {
                    val ip = getCleanIp()
                    val urls = if (presetIndex != null) {
                        listOf(
                            "http://$ip/cgi-bin/ptz.cgi?action=gotoserver&channel=1&code=GotoPreset&arg1=0&arg2=$presetIndex&arg3=$speed",
                            "http://$ip/cgi-bin/ptz.cgi?action=gotoserver&code=GotoPreset&arg1=0&arg2=$presetIndex&arg3=$speed"
                        )
                    } else {
                        listOf(
                            "http://$ip/cgi-bin/ptz.cgi?action=start&channel=1&code=PositionABS&arg1=$pan&arg2=$tilt&arg3=$zoom&arg4=$speed",
                            "http://$ip/cgi-bin/ptz.cgi?action=start&code=PositionABS&arg1=$pan&arg2=$tilt&arg3=$zoom&arg4=$speed"
                        )
                    }

                    var lastError = "HTTP Error en posicionamiento"
                    for (url in urls) {
                        try {
                            val request = Request.Builder().url(url).build()
                            client.newCall(request).execute().use { response ->
                                val responseBody = response.body?.string().orEmpty().trim()
                                if (response.isSuccessful &&
                                    (responseBody.isEmpty() || responseBody.equals("OK", ignoreCase = true))
                                ) {
                                    return@withTimeout "OK"
                                }
                                lastError = if (response.isSuccessful) {
                                    responseBody.ifEmpty { "Respuesta CGI no reconocida" }.take(120)
                                } else {
                                    "HTTP ${response.code}"
                                }
                            }
                        } catch (e: Exception) {
                            lastError = e.message ?: "Error de comunicación"
                            Log.w("PTZController", "Error intentando moveToPosition url ($url): ${e.message}")
                        }
                    }
                    lastError
                }
            } catch (e: TimeoutCancellationException) {
                "Timeout al mover ($timeoutMs ms)"
            } catch (e: Exception) {
                e.message ?: "Error al mover posición"
            }
        }
    }

    /**
     * Mueve la cámara a una coordenada absoluta expresada en grados.
     *
     * Pan acepta -180..180° (se convierte a 0..3600 décimas); tilt acepta 0..90°
     * (0° horizontal, 90° abajo). Si [zoom] es null, consulta el zoom actual y lo conserva.
     * Detiene primero los movimientos continuos iniciados por este controlador.
     */
    suspend fun moveToAbsolutePosition(
        pan: Double,
        tilt: Double,
        zoom: Double? = null,
        speed: Int = ABSOLUTE_POSITION_DEFAULT_SPEED,
        timeoutMs: Long = ABSOLUTE_POSITION_TIMEOUT_MS
    ): String {
        if (!pan.isFinite() || pan !in ABSOLUTE_PAN_MIN_DEGREES..ABSOLUTE_PAN_MAX_DEGREES) {
            return "Pan debe estar entre $ABSOLUTE_PAN_MIN_DEGREES° y $ABSOLUTE_PAN_MAX_DEGREES°"
        }
        if (!tilt.isFinite() || tilt !in ABSOLUTE_TILT_MIN_DEGREES..ABSOLUTE_TILT_MAX_DEGREES) {
            return "Tilt debe estar entre $ABSOLUTE_TILT_MIN_DEGREES° y $ABSOLUTE_TILT_MAX_DEGREES°"
        }
        if (zoom != null && (!zoom.isFinite() || zoom !in ABSOLUTE_ZOOM_MIN..ABSOLUTE_ZOOM_MAX)) {
            return "Zoom debe estar entre $ABSOLUTE_ZOOM_MIN y $ABSOLUTE_ZOOM_MAX"
        }
        if (speed !in 1..8) return "La velocidad PTZ debe estar entre 1 y 8"

        val panCgi = (((pan % 360.0) + 360.0) % 360.0 * ABSOLUTE_ANGLE_UNITS_PER_DEGREE).roundToInt()
        val tiltCgi = (tilt * ABSOLUTE_ANGLE_UNITS_PER_DEGREE).roundToInt()

        return withContext(Dispatchers.IO) {
            ptzCommandMutex.withLock {
                try {
                    withTimeout(timeoutMs) {
                        for (code in activeContinuousCodes.toList()) {
                            val stopResult = stopMoveRequest(code)
                            if (stopResult != "OK") {
                                Log.e(ABSOLUTE_PTZ_LOG_TAG, "No se pudo detener movimiento continuo code=$code: $stopResult")
                                return@withTimeout "No se pudo detener $code: $stopResult"
                            }
                            activeContinuousCodes.remove(code)
                            Log.d(ABSOLUTE_PTZ_LOG_TAG, "Movimiento continuo detenido code=$code")
                        }

                        val resolvedZoom = zoom?.roundToInt() ?: queryCurrentZoom()
                            ?: return@withTimeout "No se pudo leer el zoom actual; indica un valor de zoom"

                        val ip = getCleanIp()
                        val urls = listOf(true, false).map { includeChannel ->
                            val urlBuilder = HttpUrl.Builder()
                                .scheme(ABSOLUTE_POSITION_SCHEME)
                                .host(ip)
                                .addPathSegments(ABSOLUTE_POSITION_PATH)
                                .addQueryParameter("action", ABSOLUTE_POSITION_ACTION)
                            if (includeChannel) {
                                urlBuilder.addQueryParameter("channel", ABSOLUTE_POSITION_CHANNEL.toString())
                            }
                            urlBuilder
                                .addQueryParameter("code", ABSOLUTE_POSITION_CODE)
                                .addQueryParameter("arg1", panCgi.toString())
                                .addQueryParameter("arg2", tiltCgi.toString())
                                .addQueryParameter("arg3", resolvedZoom.toString())
                                .addQueryParameter("arg4", speed.toString())
                                .build()
                        }

                        var lastError = "Error al posicionar la cámara"
                        for (url in urls) {
                            Log.i(
                                ABSOLUTE_PTZ_LOG_TAG,
                                "request GET $url pan=$panCgi tilt=$tiltCgi zoom=$resolvedZoom speed=$speed"
                            )
                            try {
                                client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                                    val body = response.body?.string().orEmpty().trim()
                                    Log.i(
                                        ABSOLUTE_PTZ_LOG_TAG,
                                        "response HTTP ${response.code}: ${sanitizeThermalDiagnosticBody(body)}"
                                    )
                                    if (response.isSuccessful &&
                                        (body.isEmpty() || body.equals("OK", ignoreCase = true))
                                    ) {
                                        return@withTimeout "OK"
                                    }
                                    lastError = if (response.isSuccessful) {
                                        body.ifEmpty { "Respuesta CGI no reconocida" }.take(120)
                                    } else {
                                        "HTTP ${response.code}"
                                    }
                                }
                            } catch (e: Exception) {
                                lastError = e.message ?: "Error de comunicación"
                                Log.e(ABSOLUTE_PTZ_LOG_TAG, "Error al enviar posicionamiento absoluto", e)
                            }
                        }
                        lastError
                    }
                } catch (e: TimeoutCancellationException) {
                    "Timeout al posicionar ($timeoutMs ms)"
                } catch (e: Exception) {
                    e.message ?: "Error al posicionar"
                }
            }
        }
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
                Log.w(ABSOLUTE_PTZ_LOG_TAG, "No se pudo consultar el zoom PTZ", e)
            }
        }
        return null
    }

    /**
     * Mueve la cámara a la **Posición Protegida** (cámara apuntando hacia abajo / al suelo).
     *
     * Protege el lente óptico y térmico del viento, gravilla y luz solar durante desplazamientos.
     *
     * @param speed Velocidad de movimiento (`1..8`, por defecto `8`).
     * @param usePreset Si es `true`, activa el preset asignado ([DEFAULT_PROTECTED_PRESET]); si es `false`, mueve a coordenadas ([DEFAULT_PROTECTED_PAN], [DEFAULT_PROTECTED_TILT], [DEFAULT_PROTECTED_ZOOM]).
     * @return `"OK"` si la operación se ejecutó correctamente, o mensaje de error.
     */
    suspend fun moveToProtectedPosition(speed: Int = 8, usePreset: Boolean = false): String {
        return if (usePreset) {
            moveToPosition(presetIndex = DEFAULT_PROTECTED_PRESET, speed = speed)
        } else {
            moveToPosition(pan = DEFAULT_PROTECTED_PAN, tilt = DEFAULT_PROTECTED_TILT, zoom = DEFAULT_PROTECTED_ZOOM, speed = speed)
        }
    }

    /**
     * Mueve la cámara a la **Posición al Frente** (cámara apuntando hacia adelante nivelada).
     *
     * Orienta el sensor de forma nivelada al frente para operaciones estándar de inspección y navegación.
     *
     * @param speed Velocidad de movimiento (`1..8`, por defecto `8`).
     * @param usePreset Si es `true`, activa el preset asignado ([DEFAULT_FORWARD_PRESET]); si es `false`, mueve a coordenadas ([DEFAULT_FORWARD_PAN], [DEFAULT_FORWARD_TILT], [DEFAULT_FORWARD_ZOOM]).
     * @return `"OK"` si la operación se ejecutó correctamente, o mensaje de error.
     */
    suspend fun moveToFrontPosition(speed: Int = 8, usePreset: Boolean = false): String {
        return if (usePreset) {
            moveToPosition(presetIndex = DEFAULT_FORWARD_PRESET, speed = speed)
        } else {
            moveToPosition(pan = DEFAULT_FORWARD_PAN, tilt = DEFAULT_FORWARD_TILT, zoom = DEFAULT_FORWARD_ZOOM, speed = speed)
        }
    }

    /** Backward-compatible name for the front position. */
    suspend fun moveToForwardPosition(speed: Int = 8, usePreset: Boolean = false): String {
        return moveToFrontPosition(speed, usePreset)
    }

    companion object {
        private const val THERMAL_LOG_TAG = "ThermalReading"
        private const val THERMAL_VIDEO_CHANNEL = 2
        private const val THERMAL_API_COORDINATE_MAX = 8192

        private const val ABSOLUTE_PTZ_LOG_TAG = "AbsolutePTZ"
        const val ABSOLUTE_POSITION_SCHEME = "http"
        const val ABSOLUTE_POSITION_PATH = "cgi-bin/ptz.cgi"
        const val ABSOLUTE_POSITION_ACTION = "start"
        const val ABSOLUTE_POSITION_CODE = "PositionABS"
        const val ABSOLUTE_STATUS_ACTION = "getStatus"
        const val ABSOLUTE_POSITION_CHANNEL = 1
        const val ABSOLUTE_PAN_MIN_DEGREES = -180.0
        const val ABSOLUTE_PAN_MAX_DEGREES = 180.0
        const val ABSOLUTE_TILT_MIN_DEGREES = 0.0
        const val ABSOLUTE_TILT_MAX_DEGREES = 90.0
        const val ABSOLUTE_ANGLE_UNITS_PER_DEGREE = 10.0
        const val ABSOLUTE_ZOOM_MIN = 1.0
        const val ABSOLUTE_ZOOM_MAX = 30.0
        const val ABSOLUTE_POSITION_DEFAULT_SPEED = 8
        const val ABSOLUTE_POSITION_TIMEOUT_MS = 5_000L

        /**
         * Tilt para la Posición Protegida. Dahua usa 0 para horizontal y 900 para 90° hacia abajo.
         * Ajustar al rango físico y unidades admitidos por el modelo de cámara.
         */
        const val DEFAULT_PROTECTED_TILT = 900

        /** Coordenada Pan por defecto para Posición Protegida (0°). */
        const val DEFAULT_PROTECTED_PAN = 0

        /** Zoom por defecto para Posición Protegida (1x). */
        const val DEFAULT_PROTECTED_ZOOM = 1

        /** Número de preset configurado en la cámara para la Posición Protegida (Preset 1). */
        const val DEFAULT_PROTECTED_PRESET = 1

        /**
         * Coordenada/Ángulo Tilt para Posición al Frente (mirada horizontal nivelada, `0°`).
         * Ajustar este valor de acuerdo a la línea de horizonte deseada.
         */
        const val DEFAULT_FORWARD_TILT = 0

        /** Coordenada Pan por defecto para Posición al Frente (0°). */
        const val DEFAULT_FORWARD_PAN = 0

        /** Zoom por defecto para Posición al Frente (1x). */
        const val DEFAULT_FORWARD_ZOOM = 1

        /** Número de preset configurado en la cámara para la Posición al Frente (Preset 2). */
        const val DEFAULT_FORWARD_PRESET = 2
    }
}
