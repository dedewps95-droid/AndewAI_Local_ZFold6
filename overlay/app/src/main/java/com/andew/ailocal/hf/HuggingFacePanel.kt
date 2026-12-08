package com.andew.ailocal.hf

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val Accent = Color(0xFF63FF9C)
private val Muted = Color(0xFF7E8995)
private val Body = Color(0xFFB8C1CB)

/**
 * "Model" workspace: search Hugging Face for GGUF repos and download a file
 * straight into the local model folder.
 */
@Composable
fun HuggingFacePanel(
    client: HuggingFaceClient,
    modifier: Modifier = Modifier,
    onDownloaded: (File) -> Unit
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("Qwen2.5 Instruct GGUF") }
    var token by remember { mutableStateOf(client.token) }
    var results by remember { mutableStateOf<List<HfModel>>(emptyList()) }
    var repo by remember { mutableStateOf<String?>(null) }
    var files by remember { mutableStateOf<List<HfFile>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf(0f) }
    var info by remember { mutableStateOf("Cari model GGUF di Hugging Face, atau ketik repo langsung (pemilik/nama).") }

    fun openRepo(id: String) {
        repo = id
        files = emptyList()
        busy = true
        info = "Memuat daftar file $id…"
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { client.listGguf(id) } }
            r.onSuccess {
                files = it
                info = if (it.isEmpty()) "Tidak ada file .gguf di $id." else "${it.size} file GGUF di $id. Q4_K_M biasanya pilihan seimbang."
            }.onFailure { info = "Gagal memuat repo • ${it.message}" }
            busy = false
        }
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                modifier = Modifier.weight(1f),
                label = { Text("Cari model / repo Hugging Face") }
            )
            Button(enabled = !busy && query.isNotBlank(), onClick = {
                val q = query.trim()
                if (Regex("^[\\w.-]+/[\\w.-]+$").matches(q)) { openRepo(q); return@Button }
                busy = true
                repo = null
                files = emptyList()
                info = "Mencari \"$q\"…"
                scope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { client.search(q) } }
                    r.onSuccess {
                        results = it
                        info = if (it.isEmpty()) "Tidak ada hasil." else "${it.size} repo ditemukan. Ketuk untuk melihat file."
                    }.onFailure { info = "Pencarian gagal • ${it.message}" }
                    busy = false
                }
            }) { Text("Cari") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = token, onValueChange = { token = it }, singleLine = true,
                modifier = Modifier.weight(1f),
                visualTransformation = PasswordVisualTransformation(),
                label = { Text("Token HF (wajib untuk chat online & repo gated)") }
            )
            OutlinedButton(onClick = {
                client.token = token
                info = if (token.isBlank()) "Token dihapus." else "Token disimpan di perangkat."
            }) { Text("Simpan") }
        }

        Text(info, color = Body, fontSize = 12.sp)
        if (downloading != null) {
            Text("Mengunduh $downloading • ${(progress * 100).toInt()}%", color = Accent, fontSize = 12.sp)
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = { client.cancel() }) { Text("Batalkan download") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val current = repo
            if (current != null) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(current, color = Color.White, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        if (results.isNotEmpty()) TextButton(onClick = { repo = null; files = emptyList() }) { Text("← Hasil") }
                    }
                }
                items(files, key = { it.path }) { f ->
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(f.path, color = Color(0xFFE8EDF2), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(f.sizeLabel, color = Muted, fontSize = 11.sp)
                        }
                        Button(enabled = downloading == null, onClick = {
                            downloading = f.path
                            progress = 0f
                            info = "Mulai download ${f.path}…"
                            scope.launch {
                                val r = withContext(Dispatchers.IO) {
                                    runCatching {
                                        client.download(current, f) { done, total ->
                                            if (total > 0) progress = (done.toDouble() / total).toFloat().coerceIn(0f, 1f)
                                        }
                                    }
                                }
                                r.onSuccess {
                                    info = "Selesai • ${it.name} siap dipakai."
                                    onDownloaded(it)
                                }.onFailure { info = "Download gagal • ${it.message}" }
                                downloading = null
                            }
                        }) { Text("Download") }
                    }
                }
            } else {
                items(results, key = { it.id }) { m ->
                    Surface(
                        color = Color(0xFF121922), shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().clickable(enabled = !busy) { openRepo(m.id) }
                    ) {
                        Column(Modifier.padding(10.dp)) {
                            Text(m.id, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "↓ ${m.downloads}  ♥ ${m.likes}" + if (m.gated) "  • gated (butuh token)" else "",
                                color = Muted, fontSize = 11.sp
                            )
                        }
                    }
                }
            }
        }
    }
}
