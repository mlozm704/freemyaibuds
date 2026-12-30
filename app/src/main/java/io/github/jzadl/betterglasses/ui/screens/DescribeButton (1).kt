package io.github.jzadl.betterglasses.ui.screens

import android.content.Context
import android.graphics.Bitmap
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
import androidx.compose.runtime.LaunchedEffect
import io.github.jzadl.betterglasses.BetterGlassesApp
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
                check(viewModel.state.value.connection is ConnectionState.Ready) { "conecta primero las gafas." }
                // The glasses cannot reuse a session: close any leftover one first.
                if (viewModel.state.value.media.baseUrl != null) {
                    viewModel.endMediaSession()
                    delay(3_000)
                }
                val path = try {
                    capture(viewModel) { announce(it) }
                } finally {
                    viewModel.endMediaSession()
                }
                announce("Analizando")
                delay(1_000)
                val text = withContext(Dispatchers.IO) {
                    // Short first try: the network may still be coming back.
                    runCatching { askGemini(apiKey, File(path), timeoutMs = 8_000) }
                        .getOrElse { askGemini(apiKey, File(path)) }
                }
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

    // Touchpad hold on the glasses does the same as tapping the button.
    LaunchedEffect(Unit) {
        val app = context.applicationContext as BetterGlassesApp
        app.container.glasses.askRequests.collect { if (stage == null) look() }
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

/** Returns the local path of a freshly taken photo. */
private suspend fun capture(viewModel: MainViewModel, stage: (String) -> Unit): String {
    val state = viewModel.state
    viewModel.takePhoto()
    withTimeout(20_000) { state.first { !it.capture.busy } }
    delay(2_500)

    stage("Conectando")
    viewModel.startMediaSession()
    withTimeout(150_000) {
        state.first { it.media.error != null || it.media.baseUrl != null }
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

private fun askGemini(
    apiKey: String,
    photo: File,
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
    val connection = url.openConnection() as HttpURLConnection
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
