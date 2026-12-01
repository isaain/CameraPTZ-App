package com.robotx30.controlcameraptz

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Posiciones predefinidas estándar para la cámara PTZ del Payload.
 */
enum class CameraPredefinedPosition {
    /** Posición protegida: Cámara orientada verticalmente hacia abajo (-90° Tilt). */
    PROTECTED,

    /** Posición al frente: Cámara orientada horizontalmente hacia adelante (0° Tilt). */
    FORWARD
}

/**
 * Función helper de conveniencia para ordenar el posicionamiento de la cámara PTZ desde la integración con el Payload / Karelics.
 *
 * @param controller Instancia de [PTZController] a utilizar.
 * @param targetPosition Posición predefinida objetivo ([CameraPredefinedPosition.PROTECTED] o [CameraPredefinedPosition.FORWARD]).
 * @param speed Velocidad del movimiento (`1..8`, por defecto `8`).
 * @param usePreset Si es `true`, ejecuta el comando mediante el índice de Preset guardado en la cámara; si es `false`, por coordenadas absolutas.
 * @return `"OK"` si la operación fue exitosa, o una descripción limpia del error.
 */
suspend fun movePayloadCameraToPredefinedPosition(
    controller: PTZController,
    targetPosition: CameraPredefinedPosition,
    speed: Int = 8,
    usePreset: Boolean = false
): String = withContext(Dispatchers.IO) {
    try {
        when (targetPosition) {
            CameraPredefinedPosition.PROTECTED -> {
                Log.d("PayloadCameraHelpers", "Moviendo payload a Posición Protegida (usePreset=$usePreset)")
                controller.moveToProtectedPosition(speed = speed, usePreset = usePreset)
            }
            CameraPredefinedPosition.FORWARD -> {
                Log.d("PayloadCameraHelpers", "Moviendo payload a Posición al Frente (usePreset=$usePreset)")
                controller.moveToForwardPosition(speed = speed, usePreset = usePreset)
            }
        }
    } catch (e: Exception) {
        Log.e("PayloadCameraHelpers", "Error al mover cámara a $targetPosition: ${e.message}")
        e.message ?: "Error desconocido en posicionamiento del payload"
    }
}
