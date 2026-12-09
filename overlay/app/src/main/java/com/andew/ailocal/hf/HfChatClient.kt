package com.andew.ailocal.hf

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference

/**
 * Online chat through Hugging Face Inference Providers
 * (OpenAI-compatible endpoint at router.huggingface.co, streamed via SSE).
 * Needs a Hugging Face token with the "Make calls to Inference Providers" permission.
 */
class HfChatClient(context: Context) {
    private val prefs = context.getSharedPreferences("huggingface", Context.MODE_PRIVATE)
    private val active = AtomicReference<HttpURLConnection?>(null)

    var model: String
        get() = prefs.getString(KEY_MODEL, DEFAULT_MODEL).orEmpty().ifBlank { DEFAULT_MODEL }
        set(value) { prefs.edit().putString(KEY_MODEL, value.trim()).apply() }

    var online: Boolean
        get() = prefs.getBoolean(KEY_ONLINE, false)
        set(value) { prefs.edit().putBoolean(KEY_ONLINE, value).apply() }

    /** Interrupts a running request (a blocking read does not see coroutine cancellation). */
    fun cancel() { active.getAndSet(null)?.disconnect() }

    /**
     * Streams the assistant reply.
     * [history] is (role, text) pairs with role "user" or "assistant", oldest first.
     */
    fun generate(
        token: String,
        history: List<Pair<String, String>>,
        maxTokens: Int,
        temperature: Float
    ): Flow<String> = flow {
        require(token.isNotBlank()) { "Isi token Hugging Face dulu di menu Model untuk chat online." }
        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
            history.takeLast(MAX_HISTORY).forEach { (role, text) ->
                put(JSONObject().put("role", role).put("content", text))
            }
        }
        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("stream", true)
            .put("max_tokens", maxTokens)
            .put("temperature", temperature.toDouble())
            .toString()

        val conn = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 120_000
            setRequestProperty("Authorization", "Bearer ${token.trim()}")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "text/event-stream")
            setRequestProperty("User-Agent", "AndewAI-Local/1.0")
        }
        active.set(conn)
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) throw IOException(httpError(code, conn))
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    if (data.isEmpty()) continue
                    val obj = JSONObject(data)
                    obj.optJSONObject("error")?.let { throw IOException(it.optString("message", it.toString())) }
                    val delta = obj.optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("delta")?.optString("content", "").orEmpty()
                    if (delta.isNotEmpty()) emit(delta)
                }
            }
        } finally {
            active.compareAndSet(conn, null)
            conn.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    private fun httpError(code: Int, conn: HttpURLConnection): String {
        val raw = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
        val msg = runCatching {
            val o = JSONObject(raw)
            o.optJSONObject("error")?.optString("message") ?: o.optString("error")
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: raw.take(200)
        return when (code) {
            401 -> "401: Token Hugging Face tidak valid."
            403 -> "403: Token tidak punya izin Inference Providers, atau model gated belum disetujui. $msg"
            404 -> "404: Model \"$model\" tidak tersedia di Inference Providers. $msg"
            402 -> "402: Kuota/kredit Inference Hugging Face habis. $msg"
            429 -> "429: Terlalu banyak request, coba lagi nanti."
            else -> "HTTP $code $msg"
        }.trim()
    }

    companion object {
        private const val ENDPOINT = "https://router.huggingface.co/v1/chat/completions"
        const val DEFAULT_MODEL = "Qwen/Qwen2.5-7B-Instruct"
        private const val KEY_MODEL = "chat_model"
        private const val KEY_ONLINE = "chat_online"
        private const val MAX_HISTORY = 20
        private const val SYSTEM_PROMPT =
            "Anda adalah Andew AI, asisten untuk pekerjaan teknis, dokumen, RAB/BOQ, dan analisis data. " +
                "Jawab dalam bahasa yang dipakai pengguna, ringkas dan tepat."
    }
}
