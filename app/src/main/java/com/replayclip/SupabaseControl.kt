package com.replayclip

import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Leitura do status remoto do ReplayClip no Supabase.
 *
 * Uso:
 * SupabaseControl.getStatus { result ->
 *     result.onSuccess { status ->
 *         // status será, por exemplo, "active" ou "maintenance"
 *     }.onFailure { error ->
 *         // Trate a falha de conexão
 *     }
 * }
 *
 * IMPORTANTE:
 * - A tabela app_control precisa permitir SELECT pela política RLS.
 * - A chave Publishable é própria para uso no aplicativo, mas nunca coloque
 *   uma Secret Key ou service_role dentro do APK.
 */
object SupabaseControl {

    private const val PROJECT_URL = "https://kkiqfepxrkdjkjknnjoz.supabase.co"
    private const val PUBLISHABLE_KEY =
        "sb_publishable_Dame9qzZt-41FOlDOVPKLA_shg1XiRS"

    private const val TABLE_NAME = "app_control"
    private const val STATUS_COLUMN = "status"

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Busca o status mais recente da tabela app_control.
     * O callback é executado na thread principal.
     */
    fun getStatus(callback: (Result<String>) -> Unit) {
        executor.execute {
            val result = runCatching { requestLatestStatus() }
            mainHandler.post {
                callback(result)
            }
        }
    }

    @Throws(Exception::class)
    private fun requestLatestStatus(): String {
        val encodedTable = URLEncoder.encode(TABLE_NAME, "UTF-8")
        val endpoint = URL(
            "$PROJECT_URL/rest/v1/$encodedTable" +
                "?select=$STATUS_COLUMN&order=created_at.desc&limit=1"
        )

        val connection = (endpoint.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 15000
            setRequestProperty("apikey", PUBLISHABLE_KEY)
            setRequestProperty("Authorization", "Bearer $PUBLISHABLE_KEY")
            setRequestProperty("Accept", "application/json")
        }

        try {
            val responseCode = connection.responseCode
            val stream = if (responseCode in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }

            val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()

            if (responseCode !in 200..299) {
                throw IllegalStateException(
                    "Supabase respondeu HTTP $responseCode: $response"
                )
            }

            val rows = JSONArray(response)
            if (rows.length() == 0) {
                throw IllegalStateException(
                    "A tabela app_control não retornou registros. Confira os dados e a política SELECT do RLS."
                )
            }

            val status = rows.getJSONObject(0).optString(STATUS_COLUMN)
            if (status.isBlank() || status == "null") {
                throw IllegalStateException("A coluna status está vazia.")
            }

            return status
        } finally {
            connection.disconnect()
        }
    }
}
