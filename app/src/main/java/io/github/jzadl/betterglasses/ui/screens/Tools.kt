package io.github.jzadl.betterglasses.ui.screens

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.PowerManager
import android.provider.ContactsContract
import android.speech.tts.TextToSpeech
import android.telecom.TelecomManager
import android.view.KeyEvent
import java.io.File
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What to say after an action, and whether the conversation should stop there. */
class ToolResult(val text: String, val endConversation: Boolean = false)

/** Voice actions on the phone: music, volume, timers, notes, calls and battery. */
object Tools {
    private val scope = CoroutineScope(Dispatchers.Main)
    private val timers = mutableListOf<Job>()

    /** Something that waits for a spoken "yes" in the very next turn. */
    private var pending: (() -> ToolResult)? = null

    fun reset() {
        pending = null
    }

    fun run(
        context: Context,
        action: String,
        detail: String,
        seconds: Int,
        heard: String,
        glassesBattery: Int?,
    ): ToolResult? {
        val waiting = pending
        pending = null
        return when (action) {
            "confirmar" -> when {
                waiting == null -> ToolResult("No hay nada pendiente por confirmar.")
                saidYes(heard) -> waiting()
                else -> ToolResult("De acuerdo, no lo hago.")
            }
            "musica" -> music(context, detail)
            "volumen" -> volume(context, detail)
            "temporizador" -> timer(context.applicationContext, seconds, detail)
            "cancelar_temporizador" -> cancelTimers()
            "nota" -> addNote(context, detail)
            "leer_notas" -> readNotes(context)
            "borrar_notas" -> {
                pending = {
                    notesFile(context).delete()
                    ToolResult("Listo, borré tus notas.")
                }
                ToolResult("¿Seguro que borro todas tus notas?")
            }
            "llamar" -> prepareCall(context, detail)
            "bateria" -> battery(context, glassesBattery)
            else -> null
        }
    }

    private fun saidYes(heard: String): Boolean {
        val words = plain(heard).split(Regex("[^a-z]+"))
        return "no" !in words &&
            words.any { it in setOf("si", "claro", "dale", "adelante", "confirmo", "ok", "llama", "hazlo", "borralas") }
    }

    private fun plain(text: String) = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
        .trim()

    private fun music(context: Context, order: String): ToolResult {
        val key = when (plain(order)) {
            "pausar" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "siguiente" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "anterior" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> KeyEvent.KEYCODE_MEDIA_PLAY
        }
        val audio = context.getSystemService(AudioManager::class.java)
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        // Stop listening, so the microphone does not interrupt the music.
        return ToolResult("Listo.", endConversation = true)
    }

    private fun volume(context: Context, order: String): ToolResult {
        val audio = context.getSystemService(AudioManager::class.java)
        val direction = if (plain(order) == "bajar") AudioManager.ADJUST_LOWER else AudioManager.ADJUST_RAISE
        repeat(3) { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0) }
        return ToolResult(if (direction == AudioManager.ADJUST_LOWER) "Bajé el volumen." else "Subí el volumen.")
    }

    private fun spoken(seconds: Int): String {
        val parts = mutableListOf<String>()
        val hours = seconds / 3600
        val minutes = seconds % 3600 / 60
        val rest = seconds % 60
        if (hours > 0) parts += if (hours == 1) "1 hora" else "$hours horas"
        if (minutes > 0) parts += if (minutes == 1) "1 minuto" else "$minutes minutos"
        if (rest > 0) parts += if (rest == 1) "1 segundo" else "$rest segundos"
        return parts.joinToString(" y ")
    }

    private fun timer(context: Context, seconds: Int, label: String): ToolResult {
        if (seconds !in 1..6 * 3600) return ToolResult("Dime de cuánto tiempo, hasta 6 horas.")
        val wakeLock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "betterglasses:timer")
        wakeLock.acquire((seconds + 90) * 1000L)
        timers.removeAll { it.isCompleted }
        timers += scope.launch {
            try {
                delay(seconds * 1000L)
                announce(context, if (label.isBlank()) "Terminó tu temporizador." else "Recordatorio: $label")
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
        val about = if (label.isBlank()) "" else " para: $label"
        return ToolResult("Te aviso en ${spoken(seconds)}$about.")
    }

    /** Beeps and speaks twice, even if the conversation ended long ago. */
    private suspend fun announce(context: Context, text: String) {
        var ready = false
        val engine = TextToSpeech(context) { ready = it == TextToSpeech.SUCCESS }
        try {
            var waited = 0
            while (!ready && waited++ < 50) delay(100)
            runCatching {
                val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
                tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 600)
                delay(900)
                tone.release()
            }
            engine.language = Locale("es", "MX")
            engine.playSilentUtterance(500, TextToSpeech.QUEUE_FLUSH, "lead")
            engine.speak(text, TextToSpeech.QUEUE_ADD, null, "first")
            engine.playSilentUtterance(1_000, TextToSpeech.QUEUE_ADD, "gap")
            engine.speak(text, TextToSpeech.QUEUE_ADD, null, "second")
            delay(3_000L + text.length * 200L)
        } finally {
            engine.shutdown()
        }
    }

    private fun cancelTimers(): ToolResult {
        val active = timers.count { it.isActive }
        timers.forEach { it.cancel() }
        timers.clear()
        return ToolResult(if (active == 0) "No tienes temporizadores activos." else "Cancelé tus temporizadores.")
    }

    private fun notesFile(context: Context) = File(context.filesDir, "notas.txt")

    private fun addNote(context: Context, note: String): ToolResult {
        if (note.isBlank()) return ToolResult("¿Qué quieres que anote?")
        notesFile(context).appendText(note.replace('\n', ' ') + "\n")
        return ToolResult("Anotado: $note")
    }

    private fun readNotes(context: Context): ToolResult {
        val file = notesFile(context)
        val notes = if (file.exists()) file.readLines().filter { it.isNotBlank() } else emptyList()
        if (notes.isEmpty()) return ToolResult("No tienes notas.")
        return ToolResult("Tus notas: " + notes.takeLast(15).joinToString(". "))
    }

    private class Contact(val name: String, val number: String, val preferred: Boolean)

    private fun contacts(context: Context): List<Contact> {
        val phone = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val columns = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY,
            ContactsContract.CommonDataKinds.Phone.TYPE,
        )
        val found = mutableListOf<Contact>()
        context.contentResolver.query(phone, columns, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0) ?: continue
                val number = cursor.getString(1) ?: continue
                val preferred = cursor.getInt(2) != 0 ||
                    cursor.getInt(3) == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                found += Contact(name, number, preferred)
            }
        }
        return found
    }

    private fun prepareCall(context: Context, who: String): ToolResult {
        val needed = listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE)
        if (needed.any { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            return ToolResult("Falta el permiso de contactos o de llamadas. Abre la app y acéptalo.")
        }
        val wanted = plain(who)
        if (wanted.isEmpty()) return ToolResult("¿A quién quieres llamar?")
        val all = contacts(context)
        // Exact name first, then names that start with it, then whole-word matches.
        val matches = all.filter { plain(it.name) == wanted }
            .ifEmpty { all.filter { plain(it.name).startsWith("$wanted ") } }
            .ifEmpty { all.filter { " ${plain(it.name)} ".contains(" $wanted ") } }
        val names = matches.map { it.name }.distinct()
        if (names.isEmpty()) return ToolResult("No encontré a $who en tus contactos.")
        if (names.size > 1) {
            return ToolResult("Hay varios: ${names.take(4).joinToString(", ")}. ¿A cuál llamo? Di el nombre completo.")
        }
        val contact = matches.firstOrNull { it.preferred } ?: matches.first()
        pending = {
            val telecom = context.getSystemService(TelecomManager::class.java)
            try {
                telecom.placeCall(Uri.fromParts("tel", contact.number, null), Bundle())
                ToolResult("Llamando a ${contact.name}.", endConversation = true)
            } catch (denied: SecurityException) {
                ToolResult("Android no permitió hacer la llamada.")
            }
        }
        val ending = contact.number.filter { it.isDigit() }.takeLast(4).toList().joinToString(" ")
        return ToolResult("¿Llamo a ${contact.name}, número que termina en $ending?")
    }

    private fun battery(context: Context, glasses: Int?): ToolResult {
        val phone = context.getSystemService(BatteryManager::class.java)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val other = if (glasses == null) "" else " y las gafas en $glasses por ciento"
        return ToolResult("El teléfono está en $phone por ciento$other.")
    }
}
