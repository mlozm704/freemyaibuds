package io.github.jzadl.betterglasses.ui.screens

import android.content.Context
import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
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
import io.github.jzadl.betterglasses.data.device.GlassesRepository
import io.github.jzadl.betterglasses.core.AppResult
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

private const val QUESTION_PROMPT =
    "El audio contiene lo que el usuario pregunta o pide sobre la foto. Respóndele en español, " +
        "breve y sin formato. Si el audio no tiene una pregunta clara, describe la foto en máximo tres frases."

private const val VOICE_PROMPT =
    "Eres el asistente de voz de unas gafas con cámara. Escucha el audio del usuario. " +
        "Si para responder necesitas ver lo que tiene enfrente, contesta únicamente la palabra FOTO. " +
        "Si no, responde en español, en máximo tres frases y sin formato. No tienes acceso a internet: " +
        "si piden noticias, clima u otros datos en vivo, dilo."

private fun hasMic(context: Context) =
    context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

/**
 * Records the spoken question from the glasses microphone and returns it as WAV,
 * or null if nothing was heard (also the case when Android mutes a background app).
 */
@SuppressLint("MissingPermission")
private suspend fun recordQuestion(context: Context): ByteArray? {
    val audio = context.getSystemService(AudioManager::class.java)
    var recorder: AudioRecord? = null
    try {
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.availableCommunicationDevices
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                ?.let { audio.setCommunicationDevice(it) }
        }
        delay(1_200) // the Bluetooth microphone needs a moment to open
        val rate = 16_000
        val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val active = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            rate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minimum, rate),
        )
        recorder = active
        active.startRecording()

        val pcm = ByteArrayOutputStream()
        val chunk = ShortArray(rate / 10) // 100 ms
        var heard = false
        var quiet = 0
        for (step in 0 until 80) { // 8 s at most
            val count = active.read(chunk, 0, chunk.size)
            if (count <= 0) break
            var sum = 0.0
            for (i in 0 until count) {
                val value = chunk[i].toInt()
                sum += value.toDouble() * value
                pcm.write(value and 0xFF)
                pcm.write((value shr 8) and 0xFF)
            }
            if (sqrt(sum / count) > 600) {
                heard = true
                quiet = 0
            } else {
                quiet++
            }
            // Stop after 1.5 s of silence, or after 4 s if nobody spoke.
            if ((heard && quiet >= 15) || (!heard && step >= 40)) break
        }
        return if (heard) wav(pcm.toByteArray(), rate) else null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        return null
    } finally {
        runCatching { recorder?.stop() }
        recorder?.release()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audio.clearCommunicationDevice()
        audio.mode = AudioManager.MODE_NORMAL
    }
}

private fun wav(pcm: ByteArray, rate: Int): ByteArray {
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        .put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        .putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        .put("data".toByteArray()).putInt(pcm.size)
    return header.array() + pcm
}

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
        if (!ready) return
        // Short silence first: the Bluetooth speaker takes a moment to wake and clips the first word.
        engine?.playSilentUtterance(600, TextToSpeech.QUEUE_FLUSH, "lead")
        engine?.speak(text, TextToSpeech.QUEUE_ADD, null, "describe")
    }

    /** Speaks and returns only when the speech has finished. */
    suspend fun sayAndWait(text: String) {
        var waited = 0
        while (!ready && waited++ < 20) delay(100)
        say(text)
        // Speech can start late over Bluetooth: wait for it to begin, then to finish.
        var starting = 0
        while (engine?.isSpeaking != true && starting++ < 30) delay(100)
        var talking = 0
        while (engine?.isSpeaking == true && talking++ < 80) delay(100)
        delay(400)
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
    var sessionClosedAt by remember { mutableStateOf(0L) }

    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (!hasMic(context)) micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    fun look() {
        val apiKey = runCatching { keyFile(context).readText().trim() }.getOrDefault("")
        if (apiKey.isEmpty()) {
            answer = "Primero guarda tu clave con el icono de la persona junto a una foto."
            return
        }
        val started = System.currentTimeMillis()
        fun announce(text: String) {
            stage = "$text…"
        }
        // Set at once so a second gesture cannot start a parallel run.
        stage = "Te escucho…"
        scope.launch {
            try {
                var question: ByteArray? = null
                if (hasMic(context)) {
                    delay(700) // let the glasses finish their own gesture sound
                    speaker.sayAndWait("Te escucho")
                    question = withContext(Dispatchers.IO) { recordQuestion(context) }
                    stage = "Pensando…"
                    // Bluetooth switches back to the speaker, and the glasses release the
                    // microphone (they refuse photos until then).
                    delay(2_500)
                }
                // A spoken question is answered directly unless it needs the camera.
                val heard = question
                if (heard != null) {
                    val reply = withContext(Dispatchers.IO) {
                        runCatching { askGemini(apiKey, null, heard, timeoutMs = 12_000) }
                            .getOrElse { askGemini(apiKey, null, heard) }
                    }
                    if (reply.trim().trimEnd('.').uppercase() != "FOTO") {
                        seconds = (System.currentTimeMillis() - started) / 1000
                        answer = reply
                        speaker.say(reply)
                        return@launch
                    }
                }
                check(viewModel.state.value.connection is ConnectionState.Ready) { "conecta primero las gafas." }
                announce("Tomando foto")
                // The glasses cannot reuse a session: close any leftover one first.
                if (viewModel.state.value.media.baseUrl != null) {
                    viewModel.endMediaSession()
                    delay(3_000)
                }
                // Give the glasses time to recover from the previous photo.
                val rest = 5_000 - (System.currentTimeMillis() - sessionClosedAt)
                if (rest > 0) delay(rest)
                suspend fun attempt(): String = try {
                    capture(viewModel, (context.applicationContext as BetterGlassesApp).container.glasses) { announce(it) }
                } finally {
                    viewModel.endMediaSession()
                    sessionClosedAt = System.currentTimeMillis()
                }
                val path = try {
                    attempt()
                } catch (failure: Exception) {
                    if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
                    announce("Intento otra vez")
                    delay(5_000)
                    attempt()
                }
                announce("Analizando")
                delay(2_000) // let Bluetooth audio settle after closing the Wi-Fi link
                val text = withContext(Dispatchers.IO) {
                    // Short first try: the network may still be coming back.
                    runCatching { askGemini(apiKey, File(path), question, timeoutMs = 12_000) }
                        .getOrElse { askGemini(apiKey, File(path), question) }
                }
                seconds = (System.currentTimeMillis() - started) / 1000
                answer = text
                stage = "Respondiendo…"
                val quiet = 8_000 - (System.currentTimeMillis() - sessionClosedAt)
                if (quiet > 0) delay(quiet)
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
        app.container.glasses.askRequests.collect {
            if (stage == null) {
                look()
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

/** Returns the local path of a freshly taken photo. */
private suspend fun capture(
    viewModel: MainViewModel,
    glasses: GlassesRepository,
    stage: (String) -> Unit,
): String {
    val state = viewModel.state
    // Stop here if the glasses refuse, instead of describing an older photo.
    var taken = false
    for (turn in 1..3) {
        if (glasses.takePhoto() is AppResult.Success) {
            taken = true
            break
        }
        delay(2_500)
    }
    check(taken) { "las gafas no quisieron tomar la foto." }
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
    photo: File?,
    question: ByteArray? = null,
    timeoutMs: Int = 60_000,
): String {
    val now = java.text.SimpleDateFormat("EEEE d 'de' MMMM 'de' yyyy, HH:mm", Locale("es", "MX"))
        .format(java.util.Date())
    val prompt = when {
        photo == null -> "$VOICE_PROMPT Fecha y hora actual: $now."
        question == null -> PROMPT
        else -> QUESTION_PROMPT
    }
    val parts = JSONArray().put(JSONObject().put("text", prompt))
    if (photo != null) {
        val image = JSONObject()
            .put("mime_type", "image/jpeg")
            .put("data", Base64.encodeToString(shrink(photo), Base64.NO_WRAP))
        parts.put(JSONObject().put("inline_data", image))
    }
    if (question != null) {
        val audio = JSONObject()
            .put("mime_type", "audio/wav")
            .put("data", Base64.encodeToString(question, Base64.NO_WRAP))
        parts.put(JSONObject().put("inline_data", audio))
    }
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
