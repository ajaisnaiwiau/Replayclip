package com.replayclip

import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Consulta o estado remoto do ReplayClip.
 * O endpoint usa somente a chave publishable do projeto e a política RLS de SELECT.
 */
object SupabaseControl {

    private const val PROJECT_URL = "https://kkiqfepxrkdjkjknnjoz.supabase.co"
    private const val PUBLISHABLE_KEY = "sb_publishable_Dame9qzZt-41FOlDOVPKLA_shg1XiRS"

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Retorna "active", "maintenance" ou null quando não consegue consultar.
     * O callback sempre é entregue na thread principal.
     */
    fun getStatus(callback: (String?) -> Unit) {
        executor.execute {
            var result: String? = null
            var connection: HttpURLConnection? = null

            try {
                val endpoint =
                    "$PROJECT_URL/rest/v1/app_control?select=status&order=created_at.desc&limit=1"

                connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10000
                    readTimeout = 10000
                    setRequestProperty("apikey", PUBLISHABLE_KEY)
                    setRequestProperty("Accept", "application/json")
                }

                if (connection.responseCode in 200..299) {
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    val rows = JSONArray(body)
                    if (rows.length() > 0) {
                        result = rows.getJSONObject(0).optString("status", null)
                    }
                }
            } catch (_: Exception) {
                result = null
            } finally {
                connection?.disconnect()
            }

            mainHandler.post { callback(result) }
        }
    }
}
