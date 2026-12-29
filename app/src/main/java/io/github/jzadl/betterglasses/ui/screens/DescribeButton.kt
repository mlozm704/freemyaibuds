package io.github.jzadl.betterglasses.ui.screens

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.lifecycle.ViewModelProvider
import io.github.jzadl.betterglasses.domain.ConnectionState
import io.github.jzadl.betterglasses.ui.MainViewModel
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import android.speech.tts.TextToSpeech
import android.util.Base64
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val MODEL = "gemini-3.5-flash-lite"
private const val PROMPT =
    "Describe en español, en máximo tres frases, lo que se ve en esta foto. " +
        "Si hay texto importante, léelo. No uses formato."

// Kept under datastore/, which the backup rules already exclude from cloud backup.
private fun keyFile(context: Context) = File(context.filesDir, "datastore/gemini.key")

/** Sends one photo to Gemini, shows the answer and reads it aloud. */
@Composable
fun DescribeButton(path: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var askKey by remember { mutableStateOf(false) }
    var key by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var answer by remember { mutableStateOf<String?>(null) }
    val speaker = remember { Speaker(context.applicationContext) }
    DisposableEffect(Unit) { onDispose { speaker.close() } }

    fun describe(apiKey: String) {
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { askGemini(apiKey, File(path)) } }
            busy = false
            val text = result.getOrElse { "No se pudo describir: ${it.message}" }
            answer = text
            if (result.isSuccess) speaker.say(text)
        }
    }

    if (busy) {
        CircularProgressIndicator()
    } else {
        IconButton(onClick = {
            val saved = runCatching { keyFile(context).readText().trim() }.getOrDefault("")
            if (saved.isEmpty()) askKey = true else describe(saved)
        }) {
            Icon(Icons.Outlined.RecordVoiceOver, contentDescription = "Describir")
        }
    }

    if (askKey) {
        AlertDialog(
            onDismissRequest = { askKey = false },
            title = { Text("Clave de API de Gemini") },
            text = {
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it },
                    label = { Text("Pega tu clave") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = key.isNotBlank(),
                    onClick = {
                        val clean = key.trim()
                        val file = keyFile(context)
                        file.parentFile?.mkdirs()
                        file.writeText(clean)
                        askKey = false
                        key = ""
                        describe(clean)
                    },
                ) { Text("Guardar") }
            },
            dismissButton = { TextButton(onClick = { askKey = false }) { Text("Cancelar") } },
        )
    }

    answer?.let { text ->
        AlertDialog(
            onDismissRequest = { answer = null; speaker.stop() },
            title = { Text("Gemini") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(text) } },
            confirmButton = {
                TextButton(onClick = { answer = null; speaker.stop() }) { Text("Cerrar") }
            },
            dismissButton = {
                TextButton(onClick = { answer = null; speaker.stop(); askKey = true }) {
                    Text("Cambiar clave")
                }
            },
        )
    }
}

private class Speaker(context: Context) {
    private var ready = false
    private var engine: TextToSpeech? = null

    init {
        engine = TextToSpeech(context) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) engine?.language = Locale("es", "MX")
        }
    }

    fun say(text: String) {
        if (ready) engine?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "describe")
    }

    fun stop() {
        engine?.stop()
    }

    fun close() {
        engine?.shutdown()
        engine = null
    }
}

/** Smaller upload, faster answer. */
private fun shrink(photo: File): ByteArray {
    val full = BitmapFactory.decodeFile(photo.path) ?: return photo.readBytes()
    val scale = 1024f / maxOf(full.width, full.height)
    val small = if (scale < 1f) {
        Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true)
    } else {
        full
    }
    val out = ByteArrayOutputStream()
    small.compress(Bitmap.CompressFormat.JPEG, 80, out)
    return out.toByteArray()
}

/** One tap: take a photo, download it, close the glasses Wi-Fi, describe it aloud. */
@Composable
fun LookButton() {
    val context = LocalContext.current
    // Returns the same activity-wide instance the rest of the app uses.
    val viewModel = remember { ViewModelProvider(context as ComponentActivity)[MainViewModel::class.java] }
    val scope = rememberCoroutineScope()
    var stage by remember { mutableStateOf<String?>(null) }
    var answer by remember { mutableStateOf<String?>(null) }
    var seconds by remember { mutableStateOf(0L) }
    val speaker = remember { Speaker(context.applicationContext) }
    DisposableEffect(Unit) { onDispose { speaker.close() } }

    fun look() {
        val apiKey = runCatching { keyFile(context).readText().trim() }.getOrDefault("")
        if (apiKey.isEmpty()) {
            answer = "Primero guarda tu clave con el icono de la persona junto a una foto."
            return
        }
        val started = System.currentTimeMillis()
        fun announce(text: String) {
            stage = "$text…"
            speaker.say(text)
        }
        announce("Tomando foto")
        scope.launch {
            try {
                val path = captureWithRetry(viewModel) { announce(it) }
                announce("Analizando")
                val text = askKeepingSession(context, viewModel, apiKey, File(path))
                seconds = (System.currentTimeMillis() - started) / 1000
                answer = text
                speaker.say(text)
            } catch (cancelled: CancellationException) {
                if (cancelled !is TimeoutCancellationException) throw cancelled
                answer = "Las gafas tardaron demasiado. Inténtalo de nuevo."
                speaker.say(answer.orEmpty())
            } catch (failure: Exception) {
                answer = "No se pudo: ${failure.message}"
                speaker.say(answer.orEmpty())
            } finally {
                stage = null
            }
        }
    }

    ExtendedFloatingActionButton(onClick = { if (stage == null) look() }) {
        Text(stage ?: "¿Qué veo?")
    }

    answer?.let { text ->
        AlertDialog(
            onDismissRequest = { answer = null; speaker.stop() },
            title = { Text("Gemini · $seconds s") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(text) } },
            confirmButton = {
                TextButton(onClick = { answer = null; speaker.stop() }) { Text("Cerrar") }
            },
        )
    }
}

private fun short(name: String) = name.substringAfterLast('/')

/** Tries the open session first; if it fails, closes it and starts over once. */
private suspend fun captureWithRetry(viewModel: MainViewModel, stage: (String) -> Unit): String {
    check(viewModel.state.value.connection is ConnectionState.Ready) { "conecta primero las gafas." }
    if (viewModel.state.value.media.baseUrl != null) {
        try {
            return capture(viewModel, stage)
        } catch (cancelled: CancellationException) {
            if (cancelled !is TimeoutCancellationException) throw cancelled
        } catch (failure: Exception) {
            // Fall through to a fresh session.
        }
        stage("Reconectando")
        viewModel.endMediaSession()
        delay(6_000)
    }
    return capture(viewModel, stage)
}

/** Returns the local path of a freshly taken photo. Leaves the session open. */
private suspend fun capture(viewModel: MainViewModel, stage: (String) -> Unit): String {
    val state = viewModel.state
    val wasOpen = state.value.media.baseUrl != null
    val old = state.value.media.catalogue.toSet()
    viewModel.takePhoto()
    withTimeout(20_000) { state.first { !it.capture.busy } }
    delay(1_500)

    if (wasOpen) {
        // The glasses may need a moment before the new file is listed.
        var tries = 0
        while (state.value.media.catalogue.all { it in old }) {
            check(tries++ < 5 && state.value.media.error == null) { "no apareció la foto nueva." }
            viewModel.refreshCatalogue()
            delay(1_500)
        }
    } else {
        stage("Conectando")
        viewModel.startMediaSession()
        withTimeout(150_000) {
            state.first { it.media.error != null || it.media.baseUrl != null }
        }
    }
    val ready = state.value
    ready.media.error?.let { error(it.userMessage) }

    val name = ready.media.catalogue
        .filter { it.endsWith(".jpg", ignoreCase = true) }
        .maxByOrNull { short(it) }
        ?: error("las gafas no guardaron la foto.")
    check(ready.media.library.none { short(it.name) == short(name) }) { "no apareció una foto nueva." }

    viewModel.download(name)
    val done = withTimeout(60_000) {
        state.first { current ->
            val transfer = current.media.transfer
            !transfer.running &&
                (transfer.error != null || current.media.library.any { short(it.name) == short(name) })
        }
    }
    done.media.transfer.error?.let { error(it.userMessage) }
    return done.media.library.first { short(it.name) == short(name) }.localPath
        ?: error("no se encontró la foto descargada.")
}

/**
 * Asks Gemini without dropping the glasses Wi-Fi: first over mobile data, then
 * over the default network. Only if both fail is the session closed.
 */
private suspend fun askKeepingSession(
    context: Context,
    viewModel: MainViewModel,
    apiKey: String,
    photo: File,
): String {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val mobile = runCatching {
        @Suppress("DEPRECATION")
        manager.allNetworks.firstOrNull { network ->
            val caps = manager.getNetworkCapabilities(network)
            caps != null &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    }.getOrNull()
    val routes: List<Network?> = if (mobile == null) listOf(null) else listOf(mobile, null)
    for (network in routes) {
        val result = withContext(Dispatchers.IO) {
            runCatching { askGemini(apiKey, photo, network, 15_000) }
        }
        result.onSuccess { return it }
    }
    viewModel.endMediaSession()
    delay(3_000)
    return withContext(Dispatchers.IO) { askGemini(apiKey, photo) }
}

private fun askGemini(
    apiKey: String,
    photo: File,
    network: Network? = null,
    timeoutMs: Int = 60_000,
): String {
    val image = JSONObject()
        .put("mime_type", "image/jpeg")
        .put("data", Base64.encodeToString(shrink(photo), Base64.NO_WRAP))
    val parts = JSONArray()
        .put(JSONObject().put("text", PROMPT))
        .put(JSONObject().put("inline_data", image))
    val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", parts)))

    val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$MODEL:generateContent")
    val connection = (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
    try {
        connection.requestMethod = "POST"
        connection.connectTimeout = minOf(timeoutMs, 15_000)
        connection.readTimeout = timeoutMs
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("x-goog-api-key", apiKey)
        connection.outputStream.use { it.write(body.toString().toByteArray()) }

        val code = connection.responseCode
        if (code !in 200..299) {
            val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val message = runCatching {
                JSONObject(detail).getJSONObject("error").getString("message")
            }.getOrDefault("")
            error("Error $code. $message")
        }
        val reply = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        val replyParts = reply.getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts")
        return (0 until replyParts.length())
            .map { replyParts.getJSONObject(it) }
            .filterNot { it.optBoolean("thought") }
            .joinToString("") { it.optString("text") }
            .trim()
            .ifEmpty { error("Gemini no devolvió texto.") }
    } finally {
        connection.disconnect()
    }
}
