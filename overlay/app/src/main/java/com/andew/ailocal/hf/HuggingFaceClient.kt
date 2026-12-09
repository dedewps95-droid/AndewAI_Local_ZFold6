package com.andew.ailocal.hf

import android.content.Context
import android.os.StatFs
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

data class HfModel(val id: String, val downloads: Long, val likes: Long, val gated: Boolean)

data class HfFile(val path: String, val size: Long) {
    val sizeLabel: String
        get() = when {
            size >= 1L shl 30 -> "%.2f GB".format(size / (1L shl 30).toDouble())
            size >= 1L shl 20 -> "%.0f MB".format(size / (1L shl 20).toDouble())
            size > 0 -> "$size B"
            else -> "?"
        }
}

/**
 * Minimal Hugging Face Hub client: search GGUF repos, list their .gguf files
 * and download one into the app's model folder (resumable, optional token).
 *
 * Only used to fetch model files. Inference stays 100% local.
 */
class HuggingFaceClient(private val context: Context) {
    private val prefs = context.getSharedPreferences("huggingface", Context.MODE_PRIVATE)
    private val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
    private val cancelled = AtomicBoolean(false)

    var token: String
        get() = prefs.getString(KEY_TOKEN, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_TOKEN, value.trim()).apply() }

    fun cancel() = cancelled.set(true)

    /** Search repositories tagged gguf, most downloaded first. */
    fun search(query: String, limit: Int = 25): List<HfModel> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val json = getText("$API/models?search=$q&filter=gguf&sort=downloads&direction=-1&limit=$limit")
        val arr = JSONArray(json)
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            HfModel(
                id = o.optString("id", o.optString("modelId")),
                downloads = o.optLong("downloads"),
                likes = o.optLong("likes"),
                // "gated" is false or a string such as "auto"/"manual".
                gated = o.opt("gated").let { it != null && it != false && it.toString() != "false" }
            )
        }.filter { it.id.isNotBlank() }
    }

    /** List every .gguf file in a repo (recursive), smallest first. */
    fun listGguf(repoId: String, revision: String = "main"): List<HfFile> {
        val repo = validRepo(repoId)
        val json = getText("$API/models/$repo/tree/${enc(revision)}?recursive=true")
        val arr = JSONArray(json)
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val path = o.optString("path")
            if (o.optString("type") != "file" || !path.lowercase().endsWith(".gguf")) return@mapNotNull null
            val size = o.optJSONObject("lfs")?.optLong("size") ?: o.optLong("size")
            HfFile(path, size)
        }.sortedBy { it.size }
    }

    /**
     * Download [file] from [repoId] into the model folder.
     * Resumes a previous partial download when possible.
     * [onProgress] receives (downloadedBytes, totalBytes or -1).
     */
    fun download(
        repoId: String,
        file: HfFile,
        revision: String = "main",
        onProgress: (Long, Long) -> Unit
    ): File {
        cancelled.set(false)
        val repo = validRepo(repoId)
        val baseName = file.path.substringAfterLast('/')
        val safe = baseName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        require(safe.lowercase().endsWith(".gguf")) { "Bukan file GGUF: ${file.path}" }

        if (file.size > 0) {
            val free = StatFs(modelsDir.absolutePath).availableBytes
            require(free > file.size + 512L * 1024 * 1024) {
                "Storage tidak cukup. Butuh sekitar ${file.size / 1024 / 1024} MB + ruang kerja."
            }
        }

        val target = File(modelsDir, safe)
        val temp = File(modelsDir, ".$safe.partial")
        val encodedPath = file.path.split('/').joinToString("/") { enc(it) }
        val url = "$BASE/$repo/resolve/${enc(revision)}/$encodedPath?download=true"

        var existing = if (temp.exists()) temp.length() else 0L
        val conn = open(url).apply {
            if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
        }
        try {
            val code = conn.responseCode
            when {
                code == HttpURLConnection.HTTP_PARTIAL -> Unit
                code == HttpURLConnection.HTTP_OK -> existing = 0L // server ignored Range: restart
                code == 416 && file.size > 0 && existing == file.size -> Unit // already complete
                else -> throw IOException(httpError(code, conn))
            }
            val total = when (code) {
                HttpURLConnection.HTTP_PARTIAL -> existing + conn.contentLengthLong.coerceAtLeast(0)
                HttpURLConnection.HTTP_OK -> conn.contentLengthLong
                else -> file.size
            }.let { if (it <= 0) file.size else it }

            if (code != 416) {
                conn.inputStream.use { input ->
                    FileOutputStream(temp, existing > 0).use { output ->
                        val buf = ByteArray(1024 * 1024)
                        var done = existing
                        var lastReport = 0L
                        onProgress(done, total)
                        while (true) {
                            if (cancelled.get()) throw IOException("Download dibatalkan.")
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            done += n
                            if (done - lastReport >= 4L * 1024 * 1024) {
                                lastReport = done
                                onProgress(done, total)
                            }
                        }
                        output.flush()
                        output.fd.sync()
                        onProgress(done, total)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }

        if (file.size > 0) {
            require(temp.length() == file.size) {
                "Ukuran file tidak cocok (${temp.length()} / ${file.size}). Coba download lagi untuk melanjutkan."
            }
        }
        FileInputStream(temp).use { input ->
            val magic = ByteArray(4)
            if (input.read(magic) != 4 || !magic.contentEquals(byteArrayOf(0x47, 0x47, 0x55, 0x46))) {
                temp.delete()
                throw IOException("Header GGUF tidak valid. File rusak, silakan download ulang.")
            }
        }
        if (target.exists()) require(target.delete()) { "Gagal mengganti model lama." }
        check(temp.renameTo(target)) { "Gagal menyimpan model." }
        return target
    }

    private fun getText(url: String): String {
        val conn = open(url)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException(httpError(code, conn))
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true // resolve/ redirects to the CDN
            setRequestProperty("User-Agent", "AndewAI-Local/1.0")
            token.takeIf { it.isNotBlank() }?.let { setRequestProperty("Authorization", "Bearer $it") }
        }

    private fun httpError(code: Int, conn: HttpURLConnection): String {
        val body = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull()
            ?.take(200).orEmpty()
        return when (code) {
            401 -> "401: Token Hugging Face diperlukan / tidak valid."
            403 -> "403: Akses ditolak. Untuk repo gated, setujui lisensinya di huggingface.co lalu isi token."
            404 -> "404: Repo atau file tidak ditemukan."
            429 -> "429: Terlalu banyak request, coba lagi nanti."
            else -> "HTTP $code $body".trim()
        }
    }

    private fun validRepo(repoId: String): String {
        val r = repoId.trim().removePrefix("$BASE/").trim('/')
        require(Regex("^[A-Za-z0-9][A-Za-z0-9._-]*/[A-Za-z0-9][A-Za-z0-9._-]*$").matches(r)) {
            "Format repo harus pemilik/nama, contoh: Qwen/Qwen2.5-1.5B-Instruct-GGUF"
        }
        return r
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    companion object {
        private const val BASE = "https://huggingface.co"
        private const val API = "$BASE/api"
        private const val KEY_TOKEN = "token"
    }
}
