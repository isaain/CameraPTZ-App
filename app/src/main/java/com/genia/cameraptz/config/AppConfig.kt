package com.genia.cameraptz.config

object AppConfig {
    // Red Local (Cámara y Robot)
    const val CAMERA_IP = "192.168.1.108"
    const val CAMERA_RTSP_PORT = 554
    const val CAMERA_RTSP_URL = "rtsp://10.0.2.2:8554/camara_fake"

    // Configuración Servidor en la Nube (Pendiente de confirmación)
    var VPS_DOMAIN_OR_IP = "genia.net.ar" // O la IP del VPS cuando te la asignen
    const val CLOUD_RTSP_PORT = 8554
    const val CLOUD_STREAM_PATH = "live_cam"

    // Rango térmico real del sensor 640x512 (in820T640V1)
    const val THERMAL_DEFAULT_MIN_C = 20.0
    const val THERMAL_DEFAULT_MAX_C = 35.0
}
