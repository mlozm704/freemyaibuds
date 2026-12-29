package io.github.jzadl.betterglasses.ui.screens

import android.content.Context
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

private const val MODEL = "gemini-flash-latest"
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

private fun askGemini(apiKey: String, photo: File): String {
    val image = JSONObject()
        .put("mime_type", "image/jpeg")
        .put("data", Base64.encodeToString(photo.readBytes(), Base64.NO_WRAP))
    val parts = JSONArray()
        .put(JSONObject().put("text", PROMPT))
        .put(JSONObject().put("inline_data", image))
    val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", parts)))

    val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$MODEL:generateContent")
    val connection = url.openConnection() as HttpURLConnection
    try {
        connection.requestMethod = "POST"
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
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
