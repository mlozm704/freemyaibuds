package io.github.jzadl.betterglasses.ui.screens

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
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
import kotlinx.coroutines.Job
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
        "breve y sin formato. La foto ya está tomada: si solo pidió tomarla, descríbela. Si el audio no tiene una pregunta clara, describe la foto en máximo tres frases."

private const val VOICE_PROMPT =
    "Eres el asistente de voz personal de unas gafas con cámara. Ayudas a resolver dudas y a hacer tareas " +
        "(explicar, calcular, traducir, redactar, planear). Habla en español de México, natural y sin formato. " +
        "Sé breve (una a tres frases) salvo que pidan más detalle. Usa la conversación anterior para entender " +
        "a qué se refiere. El último audio es lo que el usuario acaba de decir. " +
        "Vive en México: pon mucha atención a los nombres de personas y de poblaciones mexicanas. " +
        "Sí tienes acceso a datos en vivo: la app los consulta cuando eliges la acción correcta, " +
        "así que nunca digas que no tienes internet.\n" +
        "Devuelve en 'pregunta' lo que dijo el usuario y en 'accion' una de estas:\n" +
        "foto: pregunta qué ve, pide describir o leer algo, o hace falta ver lo que tiene enfrente.\n" +
        "capturar: solo pide tomar o sacar una foto, sin pedir que la describas.\n" +
        "clima: pregunta por temperatura, clima, lluvia o pronóstico. En 'texto' pon solo la ciudad " +
        "seguida de coma y el estado si lo sabes. Si no dice ciudad o dice 'aquí', deja 'texto' vacío.\n" +
        "resumen: pide el resumen del día, o saluda con buenos días.\n" +
        "noticias: pide noticias, resultados o algo reciente. En 'texto' pon solo el tema (vacío para las principales).\n" +
        "musica: controlar la música. En 'texto' pon reproducir, pausar, siguiente o anterior.\n" +
        "volumen: cambiar el volumen. En 'texto' pon subir o bajar.\n" +
        "temporizador: poner un temporizador, alarma o recordatorio. En 'segundos' pon cuánto falta " +
        "(calcúlalo si dice una hora) y en 'texto' qué recordar, o vacío.\n" +
        "cancelar_temporizador: cancelar temporizadores o recordatorios.\n" +
        "nota: anotar algo o agregar a una lista. En 'texto' pon lo que hay que anotar.\n" +
        "leer_notas: leer sus notas o listas.\n" +
        "borrar_notas: borrar sus notas.\n" +
        "llamar: llamar a un contacto. En 'texto' pon solo el nombre del contacto.\n" +
        "confirmar: contesta sí o no a una pregunta de confirmación que acabas de hacer.\n" +
        "bateria: pregunta cuánta batería queda.\n" +
        "Nunca digas que hiciste algo del teléfono sin elegir su acción. No puedes enviar mensajes ni " +
        "correos, ni buscar una canción específica; si lo piden, dilo.\n" +
        "terminar: no hay una petición clara, se despide o dice que es todo.\n" +
        "responder: todo lo demás. En 'texto' pon tu respuesta."

/** The last exchanges, so follow-up questions make sense. Kept in memory only. */
private object Memory {
    private val turns = ArrayDeque<Pair<String, String>>()
    private var lastUsed = 0L

    @Synchronized
    fun recent(): List<Pair<String, String>> {
        if (System.currentTimeMillis() - lastUsed > 30 * 60_000) turns.clear()
        return turns.toList()
    }

    @Synchronized
    fun add(question: String, answer: String) {
        turns.addLast(question to answer)
        while (turns.size > 10) turns.removeFirst()
        lastUsed = System.currentTimeMillis()
    }
}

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
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 80)
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 200)
            delay(250)
            tone.release()
        }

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
        while (engine?.isSpeaking == true && talking++ < 1_200) delay(100)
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

/**
 * Keeps the assistant allowed to use the microphone while the app is in the background
 * or the phone is locked. Android only lets it start while the app is on screen.
 */
class AssistantService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("assistant", "Asistente de voz", NotificationManager.IMPORTANCE_LOW),
            )
            val notification = Notification.Builder(this, "assistant")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Asistente de las gafas activo")
                .setContentText("Mantén el panel táctil para hablar")
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (Tools.hasLocation(this)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                startForeground(4201, notification, types)
            } else {
                startForeground(4201, notification)
            }
        } catch (failure: Exception) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    // Closing the app from the recent apps list ends the assistant.
    override fun onTaskRemoved(rootIntent: Intent?) {
        stopSelf()
    }
}

private fun startAssistantService(context: Context) {
    runCatching { context.startForegroundService(Intent(context, AssistantService::class.java)) }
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
    var job by remember { mutableStateOf<Job?>(null) }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasMic(context)) startAssistantService(context.applicationContext)
    }
    LaunchedEffect(Unit) {
        val missing = listOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ).filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (hasMic(context)) startAssistantService(context.applicationContext)
        if (missing.isNotEmpty()) permissions.launch(missing.toTypedArray())
    }

    fun look() {
        val apiKey = runCatching { keyFile(context).readText().trim() }.getOrDefault("")
        if (apiKey.isEmpty()) {
            answer = "Primero guarda tu clave con el icono de la persona junto a una foto."
            return
        }
        fun announce(text: String) {
            stage = "$text…"
        }

        /** Takes a photo and returns what Gemini says about it. */
        suspend fun describeView(question: ByteArray?): String {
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
            val history = Memory.recent()
            val text = withContext(Dispatchers.IO) {
                // Short first try: the network may still be coming back.
                runCatching { askGemini(apiKey, File(path), question, history, timeoutMs = 12_000) }
                    .getOrElse { askGemini(apiKey, File(path), question, history) }
            }
            // The glasses keep beeping while they shut their Wi-Fi down.
            val quiet = 8_000 - (System.currentTimeMillis() - sessionClosedAt)
            if (quiet > 0) delay(quiet)
            return text
        }

        // Set at once so a second gesture cannot start a parallel run.
        stage = "Te escucho…"
        val wakeLock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "betterglasses:assistant")
        job = scope.launch {
            try {
                wakeLock.acquire(10 * 60_000L)
                Tools.reset()
                // A conversation: after each answer it listens again until there is silence.
                for (round in 0 until 8) {
                    var started = System.currentTimeMillis()
                    var question: ByteArray? = null
                    if (hasMic(context)) {
                        stage = "Te escucho…"
                        if (round == 0) delay(700) // let the glasses finish their own gesture sound
                        speaker.sayAndWait(if (round == 0) "Te escucho" else "Dime")
                        question = withContext(Dispatchers.IO) { recordQuestion(context) }
                        started = System.currentTimeMillis()
                        stage = "Pensando…"
                        // Bluetooth switches back to the speaker, and the glasses release the
                        // microphone (they refuse photos until then).
                        delay(2_500)
                    }
                    val heard = question
                    var asked = "(sin pregunta) ¿Qué veo?"
                    val text: String
                    var stop = false
                    if (heard == null) {
                        if (round > 0) break // silence ends the conversation
                        text = describeView(null)
                    } else {
                        val history = Memory.recent()
                        val reply = withContext(Dispatchers.IO) {
                            runCatching { askGemini(apiKey, null, heard, history, timeoutMs = 12_000) }
                                .getOrElse { askGemini(apiKey, null, heard, history) }
                        }
                        val decision = JSONObject(reply)
                        asked = decision.optString("pregunta").trim()
                        val detail = decision.optString("texto").trim()
                        var action = decision.optString("accion")
                        // An explicit request for a photo always uses the camera.
                        if (Regex("(toma|saca)\\w* .*foto", RegexOption.IGNORE_CASE).containsMatchIn(asked)) {
                            val wantsDescription =
                                Regex("dime|describe|descríbe|qué|que veo|lee", RegexOption.IGNORE_CASE)
                                    .containsMatchIn(asked)
                            action = if (wantsDescription) "foto" else "capturar"
                        }
                        if (action == "terminar") break
                        text = when (action) {
                            "foto" -> describeView(heard)
                            "capturar" -> {
                                check(viewModel.state.value.connection is ConnectionState.Ready) {
                                    "conecta primero las gafas."
                                }
                                announce("Tomando foto")
                                val glasses = (context.applicationContext as BetterGlassesApp).container.glasses
                                var taken = false
                                for (turn in 1..3) {
                                    if (glasses.takePhoto() is AppResult.Success) {
                                        taken = true
                                        break
                                    }
                                    delay(2_500)
                                }
                                if (taken) "Foto tomada." else "Las gafas no quisieron tomar la foto."
                            }
                            "clima" -> {
                                val here = if (detail.isBlank()) Tools.locate(context.applicationContext) else null
                                val notice = if (detail.isNotBlank() || here != null) {
                                    ""
                                } else {
                                    "No pude saber dónde estás; revisa el permiso y la ubicación del teléfono. " +
                                        "Te doy el de Ciudad de México. "
                                }
                                notice + withContext(Dispatchers.IO) {
                                    lookUp(apiKey, asked, "el clima") { weather(detail, here) }
                                }
                            }
                            "resumen" -> {
                                val app = context.applicationContext
                                val here = Tools.locate(app)
                                val glassesBattery = viewModel.state.value.snapshot.batteryPercent
                                withContext(Dispatchers.IO) {
                                    lookUp(apiKey, asked, "el resumen") { summary(app, here, glassesBattery) }
                                }
                            }
                            "noticias" -> withContext(Dispatchers.IO) {
                                lookUp(apiKey, asked, "las noticias") { news(detail) }
                            }
                            else -> {
                                val result = withContext(Dispatchers.IO) {
                                    Tools.run(
                                        context.applicationContext,
                                        action,
                                        detail,
                                        decision.optInt("segundos"),
                                        asked,
                                        viewModel.state.value.snapshot.batteryPercent,
                                    )
                                }
                                stop = result?.endConversation == true
                                result?.text ?: detail.ifEmpty { "No entendí, ¿puedes repetirlo?" }
                            }
                        }
                    }
                    Memory.add(asked, text)
                    seconds = (System.currentTimeMillis() - started) / 1000
                    answer = text
                    stage = "Respondiendo…"
                    speaker.sayAndWait(text)
                    if (stop || !hasMic(context)) break
                }
            } catch (cancelled: CancellationException) {
                if (cancelled !is TimeoutCancellationException) throw cancelled
                answer = "Las gafas tardaron demasiado. Inténtalo de nuevo."
                speaker.say(answer.orEmpty())
            } catch (failure: Exception) {
                answer = "No se pudo: ${failure.message}"
                speaker.say(answer.orEmpty())
            } finally {
                stage = null
                if (wakeLock.isHeld) wakeLock.release()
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
        Text(stage ?: "Asistente")
    }

    answer?.let { text ->
        AlertDialog(
            onDismissRequest = { answer = null; job?.cancel(); speaker.stop() },
            title = { Text("Gemini · $seconds s") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(text) } },
            confirmButton = {
                TextButton(onClick = { answer = null; job?.cancel(); speaker.stop() }) { Text("Cerrar") }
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

private fun fetch(address: String): String {
    val connection = URL(address).openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        return connection.inputStream.bufferedReader().use { it.readText() }
    } finally {
        connection.disconnect()
    }
}

private fun encode(text: String) = java.net.URLEncoder.encode(text, "UTF-8")

/** Everything for the daily briefing; a part that fails does not stop the rest. */
private fun summary(context: Context, here: Place?, glassesBattery: Int?): String {
    fun tool(action: String) = Tools.run(context, action, "", 0, "", glassesBattery)?.text.orEmpty()
    val climate = runCatching { weather("", here) }.getOrDefault("No disponible.")
    val headlines = runCatching { news("") }.getOrDefault("No disponibles.")
    return "Haz un resumen del día, de máximo ocho frases: saludo y hora, clima de hoy, tres noticias, " +
        "notas pendientes y batería.\n$climate\n$headlines\n${tool("leer_notas")}\n${tool("bateria")}"
}

/** Current weather and three days from Open-Meteo (free, no key). */
private fun weather(city: String, here: Place? = null): String {
    val town = city.substringBefore(',').trim()
    val state = city.substringAfter(',', "").trim()
    val found = if (town.isBlank()) {
        null
    } else {
        val results = JSONObject(
            fetch("https://geocoding-api.open-meteo.com/v1/search?count=10&language=es&name=${encode(town)}"),
        ).optJSONArray("results")
        val places = (0 until (results?.length() ?: 0)).map { results!!.getJSONObject(it) }
        val mexican = places.filter { it.optString("country_code") == "MX" }
        mexican.firstOrNull { state.isNotEmpty() && it.optString("admin1").contains(state, true) }
            ?: mexican.firstOrNull()
            ?: places.firstOrNull()
    }
    val isMexicoCity = city.isBlank() || city.contains("CDMX", true) || city.contains("de México", true)
    val current = if (town.isBlank() && here != null) {
        JSONObject().put("name", here.name).put("latitude", here.latitude).put("longitude", here.longitude)
    } else {
        null
    }
    val place = current ?: found
        ?: if (isMexicoCity) {
            JSONObject().put("name", "Ciudad de México").put("latitude", 19.4326).put("longitude", -99.1332)
        } else {
            error("no encontré la ciudad $city")
        }
    val report = fetch(
        "https://api.open-meteo.com/v1/forecast?latitude=${place.getDouble("latitude")}" +
            "&longitude=${place.getDouble("longitude")}" +
            "&current=temperature_2m,apparent_temperature,relative_humidity_2m,wind_speed_10m,weather_code" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
            "&timezone=auto&forecast_days=3",
    )
    return "Clima en ${place.getString("name")}, ${place.optString("admin1")} (códigos de clima WMO): $report"
}

/** Recent headlines from Google News (free, no key). */
private fun news(topic: String): String {
    val region = "hl=es-419&gl=MX&ceid=MX:es-419"
    val address = if (topic.isBlank()) {
        "https://news.google.com/rss?$region"
    } else {
        "https://news.google.com/rss/search?q=${encode(topic)}&$region"
    }
    val headlines = Regex("<item>.*?<title>(.*?)</title>.*?<pubDate>(.*?)</pubDate>", RegexOption.DOT_MATCHES_ALL)
        .findAll(fetch(address))
        .take(8)
        .joinToString("\n") { "- ${it.groupValues[1]} (${it.groupValues[2]})" }
    check(headlines.isNotEmpty()) { "sin titulares" }
    return "Titulares de Google News:\n$headlines"
}

private fun now() = java.text.SimpleDateFormat("EEEE d 'de' MMMM 'de' yyyy, HH:mm", Locale("es", "MX"))
    .format(java.util.Date())

private fun textContent(role: String, text: String) = JSONObject()
    .put("role", role)
    .put("parts", JSONArray().put(JSONObject().put("text", text)))

/** Fetches live data and has Gemini turn it into a spoken answer. */
private fun lookUp(apiKey: String, question: String, what: String, fetchData: () -> String): String {
    val data = try {
        fetchData()
    } catch (failure: Exception) {
        return "No pude consultar $what: ${failure.message}"
    }
    val prompt = "Hoy es ${now()}. El usuario preguntó: $question\n" +
        "Responde en español, hablado, breve y sin formato, usando solo estos datos. " +
        "Si no contienen la respuesta, dilo.\n$data"
    return generate(apiKey, JSONArray().put(textContent("user", prompt)), 30_000)
}

/** Makes the voice call answer as {pregunta, accion, texto}, so orders cannot be misread. */
private fun decisionFormat(): JSONObject {
    fun string() = JSONObject().put("type", "STRING")
    val actions = JSONArray(
        listOf(
            "responder", "foto", "capturar", "resumen", "clima", "noticias", "terminar", "musica", "volumen", "temporizador",
            "cancelar_temporizador", "nota", "leer_notas", "borrar_notas", "llamar", "confirmar", "bateria",
        ),
    )
    val properties = JSONObject()
        .put("pregunta", string())
        .put("accion", string().put("enum", actions))
        .put("texto", string())
        .put("segundos", JSONObject().put("type", "INTEGER"))
    val schema = JSONObject()
        .put("type", "OBJECT")
        .put("properties", properties)
        .put("required", JSONArray(listOf("pregunta", "accion", "texto")))
        .put("propertyOrdering", JSONArray(listOf("pregunta", "accion", "texto", "segundos")))
    return JSONObject().put("responseMimeType", "application/json").put("responseSchema", schema)
}

private fun askGemini(
    apiKey: String,
    photo: File?,
    question: ByteArray? = null,
    history: List<Pair<String, String>> = emptyList(),
    timeoutMs: Int = 60_000,
): String {
    val prompt = when {
        photo == null -> "$VOICE_PROMPT\nFecha y hora actual: ${now()}."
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
    if (history.isNotEmpty()) {
        val earlier = history.joinToString("\n") { (asked, answered) -> "Usuario: $asked\nAsistente: $answered" }
        parts.put(JSONObject().put("text", "Conversación anterior:\n$earlier"))
    }
    val contents = JSONArray().put(JSONObject().put("role", "user").put("parts", parts))
    return generate(apiKey, contents, timeoutMs, if (photo == null) decisionFormat() else null)
}

private fun generate(
    apiKey: String,
    contents: JSONArray,
    timeoutMs: Int,
    format: JSONObject? = null,
): String {
    val body = JSONObject().put("contents", contents)
    if (format != null) body.put("generationConfig", format)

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
