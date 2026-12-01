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
import okhttp3.Authenticator
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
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
    suspend fun startMove(code: String, speed: Int = 8): String {
        return withContext(Dispatchers.IO) {
            try {
                val ip = getCleanIp()
                val url1 = "http://$ip/cgi-bin/ptz.cgi?action=start&channel=1&code=$code&arg1=$speed&arg2=$speed&arg3=$speed&arg4=0"
                val url2 = "http://$ip/cgi-bin/ptz.cgi?action=start&code=$code&arg1=$speed&arg2=$speed&arg3=$speed&arg4=0"

                if (successfulPtzMethod == 1) {
                    val req1 = Request.Builder().url(url1).build()
                    client.newCall(req1).execute().use { resp ->
                        if (resp.isSuccessful) return@withContext "OK"
                    }
                    successfulPtzMethod = 2
                    val req2 = Request.Builder().url(url2).build()
                    client.newCall(req2).execute().use { resp ->
                        if (resp.isSuccessful) return@withContext "OK"
                        return@withContext "HTTP ${resp.code}"
                    }
                } else {
                    val req2 = Request.Builder().url(url2).build()
                    client.newCall(req2).execute().use { resp ->
                        if (resp.isSuccessful) return@withContext "OK"
                    }
                    successfulPtzMethod = 1
                    val req1 = Request.Builder().url(url1).build()
                    client.newCall(req1).execute().use { resp ->
                        if (resp.isSuccessful) return@withContext "OK"
                        return@withContext "HTTP ${resp.code}"
                    }
                }
            } catch (e: Exception) {
                e.message ?: "Error"
            }
        }
    }

    /**
     * Detiene el movimiento PTZ en curso.
     *
     * @param code Código de comando PTZ asociado.
     * @return `"OK"` si se detuvo correctamente, o error.
     */
    suspend fun stopMove(code: String = "Up"): String {
        return withContext(Dispatchers.IO) {
            try {
                val ip = getCleanIp()
                val url1 = "http://$ip/cgi-bin/ptz.cgi?action=stop&channel=1&code=$code&arg1=0&arg2=0&arg3=0&arg4=0"
                val url2 = "http://$ip/cgi-bin/ptz.cgi?action=stop&code=$code&arg1=0&arg2=0&arg3=0&arg4=0"

                if (successfulPtzMethod == 1) {
                    val req1 = Request.Builder().url(url1).build()
                    client.newCall(req1).execute().use { resp ->
                        if (resp.isSuccessful) return@withContext "OK"
                    }
                    val req2 = Request.Builder().url(url2).build()
                    client.newCall(req2).execute().use { resp ->
                        if (resp.isSuccessful) return@withContext "OK"
                        return@withContext "HTTP ${resp.code}"
                    }
                } else {
                    val req2 = Request.Builder().url(url2).build()
                    client.newCall(req2).execute().use { resp ->
                        if (resp.isSuccessful) return@withContext "OK"
                    }
                    val req1 = Request.Builder().url(url1).build()
                    client.newCall(req1).execute().use { resp ->
                        if (resp.isSuccessful) return@withContext "OK"
                        return@withContext "HTTP ${resp.code}"
                    }
                }
            } catch (e: Exception) {
                e.message ?: "Error"
            }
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
     * Valida si un valor de temperatura puntual devuelto por la cámara es numéricamente válido,
     * finito y coherente dentro del rango de medición físico admisible (`-40.0°C .. 550.0°C`).
     *
     * @param temp Valor numérico de temperatura a validar.
     * @param minTemp Límite mínimo opcional de temperatura reportado por la escena.
     * @param maxTemp Límite máximo opcional de temperatura reportado por la escena.
     * @return `true` si el valor es numéricamente válido y coherente; `false` en caso contrario.
     */
    private fun isValidThermalTemperature(
        temp: Double?,
        minTemp: Double?,
        maxTemp: Double?
    ): Boolean {
        if (temp == null || !temp.isFinite()) return false
        val minPhysical = -40.0
        val maxPhysical = 550.0
        if (temp !in minPhysical..maxPhysical) return false
        if (minTemp != null && maxTemp != null && minTemp <= maxTemp) {
            val margin = 10.0
            if (temp !in (minTemp - margin)..(maxTemp + margin)) return false
        }
        return true
    }

    /**
     * Consulta la temperatura puntual en las coordenadas del sensor térmico ([sensorX], [sensorY]).
     *
     * ### Validación de Escala Radiométrica y Linealidad:
     * * Las paletas térmicas visuales (White-Hot, Black-Hot, Ironbow) aplican ecualización no lineal de histograma (HEQ/AGC).
     *   Por ello, esta función consulta directamente las APIs radiométricas CGI de la cámara para obtener lecturas térmicas reales
     *   en grados Celsius, evitando estimaciones basadas en brillo/intensidad de píxeles visuales.
     *
     * ### Validación de Rango Coherente:
     * * Mapea y delimita las coordenadas al rango nativo del sensor `640x512` (`sensorX in 0..639`, `sensorY in 0..511`).
     * * Descarta valores finitos no válidos (`NaN`, `Infinity`).
     * * Comprueba que la temperatura se encuentre dentro del rango físico admisible de la cámara (`-40.0°C .. 550.0°C`).
     *
     * @param sensorX Coordenada horizontal en el sensor (`0..639`).
     * @param sensorY Coordenada vertical en el sensor (`0..511`).
     * @return [ThermalReadingResult] con el valor numérico en Celsius, min/max detectados o mensaje de error.
     */
    suspend fun getSpotTemperature(sensorX: Int, sensorY: Int): ThermalReadingResult {
        return withContext(Dispatchers.IO) {
            val clampedX = sensorX.coerceIn(0, 639)
            val clampedY = sensorY.coerceIn(0, 511)
            val ip = getCleanIp()

            val urls = listOf(
                "http://$ip/cgi-bin/thermal.cgi?action=getTemp&channel=2&point=$clampedX,$clampedY",
                "http://$ip/cgi-bin/thermal.cgi?action=getTemp&channel=1&point=$clampedX,$clampedY",
                "http://$ip/cgi-bin/thermal.cgi?action=getTemp&channel=2&x=$clampedX&y=$clampedY",
                "http://$ip/cgi-bin/radiometry.cgi?action=getPointTemp&x=$clampedX&y=$clampedY",
                "http://$ip/cgi-bin/radiometry.cgi?action=getPointTemp&channel=2&x=$clampedX&y=$clampedY",
                "http://$ip/cgi-bin/thermalMatrix.cgi?action=getTemp&point=$clampedX,$clampedY",
                "http://$ip/cgi-bin/devicemanager.cgi?action=getSpotTemp&x=$clampedX&y=$clampedY"
            )

            for (url in urls) {
                try {
                    val request = Request.Builder().url(url).build()
                    client.newCall(request).execute().use { response ->
                        val code = response.code
                        val bodyStr = response.body?.string() ?: ""
                        val truncatedBody = if (bodyStr.length > 300) bodyStr.substring(0, 300) else bodyStr

                        if (response.isSuccessful && bodyStr.isNotBlank()) {
                            val tempMatch = Regex("(?:temp(?:erature)?|spotTemp|value|Celsius|t)=([+-]?[0-9.]+)").find(bodyStr)
                            val minMatch = Regex("(?:min(?:Temp)?)=([+-]?[0-9.]+)").find(bodyStr)
                            val maxMatch = Regex("(?:max(?:Temp)?)=([+-]?[0-9.]+)").find(bodyStr)

                            val rawTemp = tempMatch?.groupValues?.get(1)?.toDoubleOrNull()
                                ?: bodyStr.trim().toDoubleOrNull()
                            val min = minMatch?.groupValues?.get(1)?.toDoubleOrNull()
                            val max = maxMatch?.groupValues?.get(1)?.toDoubleOrNull()

                            val isValid = isValidThermalTemperature(rawTemp, min, max)

                            Log.d(
                                "ThermalReading",
                                "Endpoint: $url | Code: $code | RawBody: $truncatedBody | RawTemp: $rawTemp | Min: $min | Max: $max | Valid: $isValid"
                            )

                            if (isValid && rawTemp != null) {
                                return@withContext ThermalReadingResult(rawTemp, min, max, null)
                            }
                        } else {
                            Log.w("ThermalReading", "Endpoint falló: $url | Code: $code | Body: $truncatedBody")
                        }
                    }
                } catch (e: Exception) {
                    Log.e("ThermalReading", "Excepción al consultar $url: ${e.message}")
                }
            }

            Log.w("ThermalReading", "Ningún endpoint devolvió lectura radiométrica válida para ($clampedX, $clampedY)")
            ThermalReadingResult(null, null, null, "Temperatura: No disponible")
        }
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
     * @param pan Ángulo o posición horizontal Pan (rango estándar `0..3600` en décimas de grado o grados `0..360`).
     * @param tilt Ángulo o posición vertical Tilt (rango estándar `-900..900` en décimas de grado; `-900` = mirando al suelo).
     * @param zoom Nivel de zoom óptico (`1..30`).
     * @param speed Velocidad de desplazamiento (`1..8`, por defecto `8`).
     * @param presetIndex Índice de preset almacenado en la cámara (`1..255`). Si no es `null`, invalida [pan], [tilt] y [zoom].
     * @param timeoutMs Tiempo máximo de espera en milisegundos para la respuesta HTTP (por defecto `2000L`).
     * @return `"OK"` si la solicitud fue aceptada exitosamente por la cámara, o un mensaje de error descriptivo.
     *
     * @note **Ajustes de Protocolo Karelics / Dahua:**
     * Si el protocolo CGI de Karelics requiere parámetros específicos adicionales (ej. `channel=1` vs `channel=2` o comandos de movimiento
     * `http://<ip>/cgi-bin/ptz.cgi?action=moveTo&code=PositionAbs&arg1=P&arg2=T&arg3=Z`), validar las URLs en las pruebas de campo.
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
                            "http://$ip/cgi-bin/ptz.cgi?action=moveTo&channel=1&code=PositionAbs&arg1=$pan&arg2=$tilt&arg3=$zoom&arg4=$speed",
                            "http://$ip/cgi-bin/ptz.cgi?action=moveTo&code=PositionAbs&arg1=$pan&arg2=$tilt&arg3=$zoom",
                            "http://$ip/cgi-bin/ptz.cgi?action=start&channel=1&code=PositionAbs&arg1=$pan&arg2=$tilt&arg3=$zoom&arg4=$speed"
                        )
                    }

                    for (url in urls) {
                        try {
                            val request = Request.Builder().url(url).build()
                            client.newCall(request).execute().use { response ->
                                if (response.isSuccessful) {
                                    return@withTimeout "OK"
                                }
                            }
                        } catch (e: Exception) {
                            Log.w("PTZController", "Error intentando moveToPosition url ($url): ${e.message}")
                        }
                    }
                    "HTTP Error en posicionamiento"
                }
            } catch (e: TimeoutCancellationException) {
                "Timeout al mover ($timeoutMs ms)"
            } catch (e: Exception) {
                e.message ?: "Error al mover posición"
            }
        }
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
    suspend fun moveToForwardPosition(speed: Int = 8, usePreset: Boolean = false): String {
        return if (usePreset) {
            moveToPosition(presetIndex = DEFAULT_FORWARD_PRESET, speed = speed)
        } else {
            moveToPosition(pan = DEFAULT_FORWARD_PAN, tilt = DEFAULT_FORWARD_TILT, zoom = DEFAULT_FORWARD_ZOOM, speed = speed)
        }
    }

    companion object {
        /**
         * Coordenada/Ángulo Tilt para Posición Protegida (apuntando verticalmente abajo, `-900` décimas de grado o `-90°`).
         * Ajustar este valor de acuerdo a los límites físicos del gimbal del robot.
         */
        const val DEFAULT_PROTECTED_TILT = -900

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
