package com.robotx30.controlcameraptz

import android.util.Log
import com.burgstaller.okhttp.AuthenticationCacheInterceptor
import com.burgstaller.okhttp.CachingAuthenticatorDecorator
import com.burgstaller.okhttp.digest.CachingAuthenticator
import com.burgstaller.okhttp.digest.Credentials
import com.burgstaller.okhttp.digest.DigestAuthenticator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

data class ThermalReadingResult(
    val temperature: Double?,
    val minTemp: Double?,
    val maxTemp: Double?,
    val errorMessage: String?
)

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

    suspend fun startMove(code: String, speed: Int = 12): String {
        return withContext(Dispatchers.IO) {
            try {
                val ip = getCleanIp()
                val url1 = "http://$ip/cgi-bin/ptz.cgi?action=start&channel=1&code=$code&arg1=0&arg2=$speed&arg3=0&arg4=0"
                val url2 = "http://$ip/cgi-bin/ptz.cgi?action=start&code=$code&arg1=0&arg2=$speed&arg3=0&arg4=0"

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
                e.message ?: "Error de conexión"
            }
        }
    }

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
                e.message ?: "Error de conexión"
            }
        }
    }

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

    suspend fun getSpotTemperature(sensorX: Int, sensorY: Int): ThermalReadingResult {
        return withContext(Dispatchers.IO) {
            try {
                val ip = getCleanIp()
                val urls = listOf(
                    "http://$ip/cgi-bin/thermal.cgi?action=getTemp&channel=2&point=$sensorX,$sensorY",
                    "http://$ip/cgi-bin/thermal.cgi?action=getTemp&channel=1&point=$sensorX,$sensorY",
                    "http://$ip/cgi-bin/radiometry.cgi?action=getPointTemp&x=$sensorX&y=$sensorY",
                    "http://$ip/cgi-bin/devicemanager.cgi?action=getSpotTemp&x=$sensorX&y=$sensorY"
                )

                for (url in urls) {
                    try {
                        val request = Request.Builder().url(url).build()
                        client.newCall(request).execute().use { response ->
                            val code = response.code
                            val bodyStr = response.body?.string() ?: ""
                            val truncatedBody = if (bodyStr.length > 300) bodyStr.substring(0, 300) else bodyStr
                            Log.d("PTZController", "GET temp url: $url | Code: $code | Body: $truncatedBody")

                            if (response.isSuccessful && bodyStr.isNotBlank()) {
                                val tempMatch = Regex("(?:temp(?:erature)?|spotTemp|value|Celsius|t)=([+-]?[0-9.]+)").find(bodyStr)
                                val minMatch = Regex("(?:min(?:Temp)?)=([+-]?[0-9.]+)").find(bodyStr)
                                val maxMatch = Regex("(?:max(?:Temp)?)=([+-]?[0-9.]+)").find(bodyStr)

                                val temp = tempMatch?.groupValues?.get(1)?.toDoubleOrNull()
                                val min = minMatch?.groupValues?.get(1)?.toDoubleOrNull()
                                val max = maxMatch?.groupValues?.get(1)?.toDoubleOrNull()

                                if (temp != null) {
                                    return@withContext ThermalReadingResult(temp, min, max, null)
                                } else {
                                    val fallbackTemp = bodyStr.trim().toDoubleOrNull()
                                    if (fallbackTemp != null) {
                                        return@withContext ThermalReadingResult(fallbackTemp, null, null, null)
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e("PTZController", "Error calling $url: ${e.message}")
                    }
                }

                ThermalReadingResult(null, null, null, "Temperatura: No disponible")
            } catch (e: Exception) {
                Log.e("PTZController", "getSpotTemperature error: ${e.message}")
                ThermalReadingResult(null, null, null, "Temperatura: No disponible")
            }
        }
    }
}
