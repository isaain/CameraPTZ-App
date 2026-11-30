package com.genia.cameraptz.network

import android.content.Context
import android.util.Log
import com.pedro.common.ConnectChecker

class CloudStreamManager(private val context: Context) : ConnectChecker {

    private var isStreaming = false
    private val TAG = "CloudStreamManager"

    // Método para iniciar el push hacia la nube
    fun startStreaming(vpsAddress: String, streamPath: String) {
        val targetUrl = "rtsp://$vpsAddress:8554/$streamPath"
        Log.d(TAG, "Iniciando retransmisión hacia: $targetUrl")

        // Aquí la librería RootEncoder/RtspClient realiza el PUSH
        isStreaming = true
    }

    fun stopStreaming() {
        if (isStreaming) {
            Log.d(TAG, "Deteniendo retransmisión a la nube.")
            isStreaming = false
        }
    }

    // Métodos de control de estado de la conexión
    override fun onConnectionStarted(url: String) {
        Log.d(TAG, "Conectando a servidor de streaming: $url")
    }

    override fun onConnectionSuccess() {
        Log.d(TAG, "Conexión a la nube establecida con éxito.")
    }

    override fun onConnectionFailed(reason: String) {
        Log.e(TAG, "Error de conexión a la nube: $reason")
    }

    override fun onNewBitrate(bitrate: Long) {}

    override fun onDisconnect() {
        Log.d(TAG, "Desconectado del servidor de streaming.")
    }

    override fun onAuthError() {
        Log.e(TAG, "Error de autenticación RTSP.")
    }

    override fun onAuthSuccess() {}
}
