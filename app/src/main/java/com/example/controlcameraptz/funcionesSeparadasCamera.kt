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
    val hostAndPort = rest.substringBefore("/")
    val host = hostAndPort.substringBefore(":")
    val port = if (hostAndPort.contains(":")) hostAndPort.substringAfter(":") else "554"

    return "$scheme://$host:$port/cam/realmonitor?channel=$channel&subtype=$subtype"
}

/**
 * Coordenadas enteras discretizadas sobre el sensor térmico.
 *
 * @property x Coordenada horizontal en píxeles (`0..639`).
 * @property y Coordenada vertical en píxeles (`0..511`).
 */
data class SensorPoint(val x: Int, val y: Int)

/**
 * Convierte una coordenada táctil de pantalla al espacio nativo del sensor térmico `640x512`.
 *
 * Compensa bandas negras (letterbox o pillarbox) cuando la relación de aspecto de la vista
 * no coincide con la del sensor (`640 / 512 = 1.25`).
 *
 * @param touchX Posición horizontal del toque en píxeles dentro de la vista.
 * @param touchY Posición vertical del toque en píxeles dentro de la vista.
 * @param viewWidth Ancho actual de la vista en píxeles.
 * @param viewHeight Alto actual de la vista en píxeles.
 * @param sensorWidth Ancho nativo del sensor térmico (por defecto `640`).
 * @param sensorHeight Alto nativo del sensor térmico (por defecto `512`).
 * @return [SensorPoint] acotado dentro de los límites válidos del sensor.
 */
fun mapViewTapToSensorPoint(
    touchX: Float,
    touchY: Float,
    viewWidth: Int,
    viewHeight: Int,
    sensorWidth: Int = 640,
    sensorHeight: Int = 512
): SensorPoint {
    val safeW = viewWidth.coerceAtLeast(1).toFloat()
    val safeH = viewHeight.coerceAtLeast(1).toFloat()
    val sensorAspect = sensorWidth.toFloat() / sensorHeight.toFloat()
    val viewAspect = safeW / safeH

    val normX: Float
    val normY: Float

    when {
        viewAspect > sensorAspect -> {
            val actualWidth = safeH * sensorAspect
            val offsetX = (safeW - actualWidth) / 2f
            normX = ((touchX - offsetX) / actualWidth).coerceIn(0f, 1f)
            normY = (touchY / safeH).coerceIn(0f, 1f)
        }
        viewAspect < sensorAspect -> {
            val actualHeight = safeW / sensorAspect
            val offsetY = (safeH - actualHeight) / 2f
            normX = (touchX / safeW).coerceIn(0f, 1f)
            normY = ((touchY - offsetY) / actualHeight).coerceIn(0f, 1f)
        }
        else -> {
            normX = (touchX / safeW).coerceIn(0f, 1f)
            normY = (touchY / safeH).coerceIn(0f, 1f)
        }
    }

    val x = (normX * sensorWidth).toInt().coerceIn(0, sensorWidth - 1)
    val y = (normY * sensorHeight).toInt().coerceIn(0, sensorHeight - 1)
    return SensorPoint(x, y)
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
 * Inicia o detiene la grabación de video del contenedor indicado y notifica el resultado.
 *
 * @param context Contexto para acceder al almacenamiento y escanear el video generado.
 * @param currentRecorder Instancia activa de [WatermarkedVideoRecorder], o `null` si no está grabando.
 * @param videoContainer Vista cuyo contenido se capturará en el video.
 * @param subFolder Subcarpeta dentro de `Environment.DIRECTORY_MOVIES`.
 * @param filePrefix Prefijo del archivo MP4 generado.
 * @param onRecordingStarted Callback ejecutado con la nueva instancia al iniciar la grabación.
 * @param onRecordingStopped Callback ejecutado con la ruta del archivo guardado (o `null`) al detener.
 */
@Suppress("DEPRECATION")
fun toggleContainerRecording(
    context: Context,
    currentRecorder: WatermarkedVideoRecorder?,
    videoContainer: View,
    subFolder: String = "ControlCameraPTZ",
    filePrefix: String = "PTZ_Record",
    onRecordingStarted: (WatermarkedVideoRecorder) -> Unit,
    onRecordingStopped: (savedPath: String?) -> Unit
) {
    if (currentRecorder == null) {
        val moviesRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        val outputDir = File(moviesRoot, subFolder).apply {
            if (!exists()) mkdirs()
        }
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val outputFile = File(outputDir, "${filePrefix}_$timestamp.mp4")

        val recorder = WatermarkedVideoRecorder(context, videoContainer, outputFile).apply {
            start()
        }
        onRecordingStarted(recorder)
    } else {
        currentRecorder.stop()
        val moviesRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        val outputDir = File(moviesRoot, subFolder)
        val latestFile = outputDir.listFiles()?.maxByOrNull { it.lastModified() }

        if (latestFile != null) {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(latestFile.absolutePath),
                arrayOf("video/mp4"),
                null
            )
        }
        onRecordingStopped(latestFile?.absolutePath)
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