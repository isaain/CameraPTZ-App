package com.robotx30.controlcameraptz

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Construye la URL RTSP para un canal de cámara dado y un subtipo de flujo.
 *
 * Si la entrada ya contiene un parámetro `channel=`, lo reemplaza; en caso contrario,
 * arma una URL estándar `/cam/realmonitor?channel={channel}&subtype={subtype}`.
 *
 * @param baseInput Texto ingresado por el usuario (IP, `host:port`, `rtsp://...` o URL con credenciales).
 * @param channel Número de canal de la cámara (por ejemplo, `1` para flujo térmico y `2` para óptico/RGB).
 * @param subtype Subtipo de flujo (`0` para flujo principal, `1` para subflujo).
 * @param defaultUrl URL de respaldo cuando [baseInput] está vacío.
 * @return URL RTSP lista para abrir con el reproductor.
 */
fun buildCameraStreamUrl(
    baseInput: String,
    channel: Int,
    subtype: Int = 0,
    defaultUrl: String = "rtsp://admin:admin@192.168.1.108:554/cam/realmonitor?channel=$channel&subtype=$subtype"
): String {
    val trimmed = baseInput.trim()
    if (trimmed.isEmpty()) return defaultUrl

    if (trimmed.contains("channel=")) {
        return trimmed.replace(Regex("channel=\\d+"), "channel=$channel")
    }

    var clean = trimmed
    if (!clean.startsWith("rtsp://") && !clean.startsWith("http://")) {
        clean = "rtsp://$clean"
    }

    val scheme = clean.substringBefore("://")
    val rest = clean.substringAfter("://")
    val pathAndQuery = if (rest.contains("/")) "/" + rest.substringAfter("/") else "/cam/realmonitor"
    val hostPortUser = rest.substringBefore("/")

    val query = if (pathAndQuery.contains("?")) {
        "$pathAndQuery&channel=$channel&subtype=$subtype"
    } else {
        "$pathAndQuery?channel=$channel&subtype=$subtype"
    }

    return "$scheme://$hostPortUser$query"
}

/**
 * Coordenadas enteras discretizadas sobre el sensor térmico.
 *
 * @property x Coordenada horizontal en píxeles (`0..639`).
 * @property y Coordenada vertical en píxeles (`0..511`).
 */
data class SensorPoint(val x: Int, val y: Int)

/**
 * Resultado de la conversión de una coordenada táctil a coordenadas del sensor térmico.
 *
 * @property point Coordenadas normalizadas del sensor si el toque cae dentro de la imagen útil.
 * @property insideImage `true` si el toque está dentro del área de video (sin contar márgenes negros).
 */
data class SensorTapResult(
    val point: SensorPoint?,
    val insideImage: Boolean
)

/**
 * Convierte una coordenada táctil de pantalla al espacio nativo del sensor térmico `640x512`.
 *
 * Compensa bandas negras (letterbox o pillarbox) cuando la relación de aspecto de la vista
 * no coincide con la del sensor (`640 / 512 = 1.25`).
 *
 * Si el toque cae en un margen negro (fuera del rectángulo de video visible), devuelve
 * [SensorTapResult] con [insideImage] = `false` y [point] = `null`, para que el llamador
 * pueda descartar el toque sin consultar la cámara.
 *
 * @param touchX Posición horizontal del toque en píxeles dentro de la vista.
 * @param touchY Posición vertical del toque en píxeles dentro de la vista.
 * @param viewWidth Ancho actual de la vista en píxeles.
 * @param viewHeight Alto actual de la vista en píxeles.
 * @param sensorWidth Ancho nativo del sensor térmico (por defecto `640`).
 * @param sensorHeight Alto nativo del sensor térmico (por defecto `512`).
 * @return [SensorTapResult] con las coordenadas del sensor y si el toque está dentro de la imagen útil.
 */
fun mapViewTapToSensorPoint(
    touchX: Float,
    touchY: Float,
    viewWidth: Int,
    viewHeight: Int,
    sensorWidth: Int = 640,
    sensorHeight: Int = 512
): SensorTapResult {
    val safeW = viewWidth.coerceAtLeast(1).toFloat()
    val safeH = viewHeight.coerceAtLeast(1).toFloat()
    val sensorAspect = sensorWidth.toFloat() / sensorHeight.toFloat()
    val viewAspect = safeW / safeH

    val normX: Float
    val normY: Float
    val insideImage: Boolean

    when {
        viewAspect > sensorAspect -> {
            // Letterbox: márgenes horizontales, video centrado verticalmente.
            val actualWidth = safeH * sensorAspect
            val offsetX = (safeW - actualWidth) / 2f
            insideImage = touchX >= offsetX && touchX <= offsetX + actualWidth &&
                          touchY >= 0f && touchY <= safeH
            normX = ((touchX - offsetX) / actualWidth).coerceIn(0f, 1f)
            normY = (touchY / safeH).coerceIn(0f, 1f)
        }
        viewAspect < sensorAspect -> {
            // Pillarbox: márgenes verticales, video centrado horizontalmente.
            val actualHeight = safeW / sensorAspect
            val offsetY = (safeH - actualHeight) / 2f
            insideImage = touchX >= 0f && touchX <= safeW &&
                          touchY >= offsetY && touchY <= offsetY + actualHeight
            normX = (touchX / safeW).coerceIn(0f, 1f)
            normY = ((touchY - offsetY) / actualHeight).coerceIn(0f, 1f)
        }
        else -> {
            insideImage = touchX >= 0f && touchX <= safeW &&
                          touchY >= 0f && touchY <= safeH
            normX = (touchX / safeW).coerceIn(0f, 1f)
            normY = (touchY / safeH).coerceIn(0f, 1f)
        }
    }

    if (!insideImage) {
        return SensorTapResult(null, false)
    }

    val x = (normX * sensorWidth).toInt().coerceIn(0, sensorWidth - 1)
    val y = (normY * sensorHeight).toInt().coerceIn(0, sensorHeight - 1)
    return SensorTapResult(SensorPoint(x, y), true)
}

/**
 * Valida si un valor de temperatura puntual devuelto por la cámara es numéricamente válido,
 * finito y coherente dentro del rango de medición físico admisible (`-40.0°C .. 550.0°C`).
 *
 * Si la cámara expone límites térmicos de escena ([minTemp], [maxTemp]), valida que el valor
 * no presente desviaciones ilógicas respecto a los bordes observados.
 *
 * @param temp Valor numérico de temperatura a validar.
 * @param minTemp Límite mínimo opcional de temperatura reportado por la escena.
 * @param maxTemp Límite máximo opcional de temperatura reportado por la escena.
 * @param minPhysical Límite físico inferior admisible en °C (por defecto `-40.0`).
 * @param maxPhysical Límite físico superior admisible en °C (por defecto `550.0`).
 * @return `true` si el valor es numéricamente válido y coherente; `false` en caso contrario.
 */
fun isValidThermalTemperature(
    temp: Double?,
    minTemp: Double? = null,
    maxTemp: Double? = null,
    minPhysical: Double = -40.0,
    maxPhysical: Double = 550.0
): Boolean {
    if (temp == null || !temp.isFinite()) return false
    if (temp !in minPhysical..maxPhysical) return false
    if (minTemp != null && maxTemp != null && minTemp <= maxTemp) {
        val margin = 10.0
        if (temp !in (minTemp - margin)..(maxTemp + margin)) return false
    }
    return true
}

/**
 * Datos de conexión extraídos de una cadena de cámara.
 *
 * @property rawInput Cadena original normalizada.
 * @property username Usuario si venía embebido en formato `user:pass@host`, o `null`.
 * @property password Contraseña si venía embebida en formato `user:pass@host`, o `null`.
 */
data class CameraConnectionInfo(
    val rawInput: String,
    val username: String?,
    val password: String?
)

/**
 * Extrae credenciales opcionales (`usuario:contraseña`) desde una URL o cadena de cámara.
 *
 * @param input Cadena de conexión de la cámara.
 * @return [CameraConnectionInfo] con los datos detectados, o `null` si la entrada está vacía.
 */
fun parseCameraConnection(input: String): CameraConnectionInfo? {
    val trimmed = input.trim()
    if (trimmed.isEmpty()) return null

    var user: String? = null
    var pass: String? = null

    if (trimmed.contains("@")) {
        val credsPart = trimmed.substringBefore("@")
            .removePrefix("rtsp://")
            .removePrefix("http://")
        if (credsPart.contains(":")) {
            user = credsPart.substringBefore(":")
            pass = credsPart.substringAfter(":")
        }
    }

    return CameraConnectionInfo(
        rawInput = trimmed,
        username = user,
        password = pass
    )
}

/**
 * Dibuja un logotipo como marca de agua en la esquina superior izquierda de un [Bitmap].
 *
 * Crea una copia mutable para no alterar el bitmap original y devuelve el bitmap original
 * si el recurso no puede cargarse o dibujarse.
 *
 * @param context Contexto para resolver el recurso drawable.
 * @param sourceBitmap Imagen base sobre la que se aplicará la marca de agua.
 * @param logoResId Identificador del recurso drawable del logotipo.
 * @param widthRatio Proporción del ancho de la imagen destinada al logo (por defecto `0.22`).
 * @param aspectRatio Relación alto/ancho del logo (por defecto `0.25`).
 * @param marginRatio Margen exterior relativo al ancho de la imagen (por defecto `0.02`).
 * @return Nuevo [Bitmap] con la marca de agua aplicada, o [sourceBitmap] ante fallo.
 */
fun applyLogoWatermark(
    context: Context,
    sourceBitmap: Bitmap,
    logoResId: Int,
    widthRatio: Float = 0.22f,
    aspectRatio: Float = 0.25f,
    marginRatio: Float = 0.02f
): Bitmap {
    return try {
        val mutable = sourceBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(mutable)
        val drawable = ContextCompat.getDrawable(context, logoResId) ?: return sourceBitmap

        val logoWidth = (sourceBitmap.width * widthRatio).toInt().coerceAtLeast(1)
        val logoHeight = (logoWidth * aspectRatio).toInt().coerceAtLeast(1)
        val margin = (sourceBitmap.width * marginRatio).toInt().coerceAtLeast(0)

        drawable.setBounds(margin, margin, margin + logoWidth, margin + logoHeight)
        drawable.draw(canvas)
        mutable
    } catch (_: Exception) {
        sourceBitmap
    }
}

/**
 * Guarda bytes de imagen JPEG en `Pictures/{subFolder}` y registra el archivo en la galería.
 *
 * En Android 10+ (`Build.VERSION_CODES.Q`) también inserta el registro correspondiente en
 * [MediaStore.Images.Media] para mejorar la indexación del sistema.
 *
 * @param context Contexto de aplicación o actividad.
 * @param jpegBytes Contenido codificado en JPEG.
 * @param fileName Nombre final del archivo (por ejemplo, `"PTZ_RGB_20261130_164000.jpg"`).
 * @param subFolder Subcarpeta dentro de `Environment.DIRECTORY_PICTURES`.
 * @return `true` si se escribió el archivo principal correctamente, `false` en caso de error.
 */
@Suppress("DEPRECATION")
fun saveJpegToGallery(
    context: Context,
    jpegBytes: ByteArray,
    fileName: String,
    subFolder: String = "ControlCameraPTZ"
): Boolean {
    return try {
        val baseDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val targetDir = File(baseDir, subFolder)
        if (!targetDir.exists()) {
            targetDir.mkdirs()
        }

        val outFile = File(targetDir, fileName)
        FileOutputStream(outFile).use { stream ->
            stream.write(jpegBytes)
        }

        MediaScannerConnection.scanFile(
            context,
            arrayOf(outFile.absolutePath),
            arrayOf("image/jpeg"),
            null
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$subFolder")
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    values
                )
                if (uri != null) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(jpegBytes)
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

/**
 * Busca recursivamente una vista de tipo [SurfaceView] dentro de una jerarquía de vistas.
 *
 * @param view Vista raíz o contenedor a inspeccionar.
 * @return La primera [SurfaceView] encontrada dentro de la jerarquía, o `null` si no existe.
 */
fun findSurfaceView(view: View): SurfaceView? {
    if (view is android.view.SurfaceView) return view
    if (view is android.view.ViewGroup) {
        for (i in 0 until view.childCount) {
            val child = findSurfaceView(view.getChildAt(i))
            if (child != null) return child
        }
    }
    return null
}