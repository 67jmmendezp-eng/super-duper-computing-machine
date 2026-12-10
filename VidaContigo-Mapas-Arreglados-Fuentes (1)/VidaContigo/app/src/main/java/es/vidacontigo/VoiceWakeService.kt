package es.vidacontigo

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat

/**
 * Servicio rápido en primer plano para activación por voz tipo Siri («Hola Siri» / «Hola VidaContigo» / «Oye Aura»).
 * Cuando detecta la palabra de activación (incluso con la app cerrada), abre directamente la pantalla de IA.
 */
class VoiceWakeService : Service() {
    companion object {
        const val CH_ID = "voice_wake"
        const val CH_LAUNCH = "voice_wake_launch"
        const val NOTIF_ID = 4401
        const val LAUNCH_NOTIF_ID = 4402
        const val ACTION_STOP = "es.vidacontigo.STOP_WAKE"
        const val EXTRA_OPEN_VOICE = "open_voice_chat"
        const val EXTRA_VOICE_CMD = "voice_cmd"

        fun start(c: Context): Boolean {
            if (!DeviceActions.hasMic(c) || !SpeechRecognizer.isRecognitionAvailable(c)) return false
            return runCatching {
                val i = Intent(c, VoiceWakeService::class.java)
                if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
                true
            }.getOrDefault(false)
        }

        fun stop(c: Context) {
            runCatching { c.stopService(Intent(c, VoiceWakeService::class.java)) }
        }

        /** Detecta "hola <nombre>", "oye <nombre>" o "ok <nombre>" tolerando espacios (ej. "vida contigo") y variantes fonéticas. */
        fun extractWakeCommand(raw: String, assistantName: String): Pair<Boolean, String> {
            val n = Assistant.norm(raw)
            val bot = Assistant.norm(assistantName).ifBlank { "aura" }
            val variants = linkedSetOf(bot)
            if ("vidacontigo" in bot) variants.add("vida contigo")
            if (bot == "siri") { variants.add("siria"); variants.add("serie") }
            if (bot == "aura") { variants.add("ahora"); variants.add("laura") }
            val namesPattern = variants.joinToString("|") { Regex.escape(it) }
            val re = Regex("(?:^|\\b)(?:hola|oye|ok|okay)\\s+(?:$namesPattern)\\b[,.:\\s]*(.*)$")
            val m = re.find(n) ?: return false to ""
            return true to m.groupValues[1].trim()
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var running = false
    private var pauseUntilMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // IMPORTANTE: En Android 8-15, si se llamó startForegroundService() debemos llamar SIEMPRE a startForeground() antes de cualquier return/stopSelf().
        val openIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VoiceWakeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val bot = Store.assistantName
        val notification = NotificationCompat.Builder(this, CH_ID)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Escucha activa: «Hola $bot»")
            .setContentText("Di «Hola $bot» en cualquier momento para abrir la IA")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Desactivar", stopIntent)
            .build()

        val fgStarted = runCatching {
            if (Build.VERSION.SDK_INT >= 30) {
                ServiceCompat.startForeground(this, NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
            true
        }.getOrDefault(false)

        if (!fgStarted || intent?.action == ACTION_STOP || !DeviceActions.hasMic(this) || !SpeechRecognizer.isRecognitionAvailable(this)) {
            if (intent?.action == ACTION_STOP || !fgStarted) {
                Store.wakeWordEnabled = false
                Store.savePrefs()
            }
            stopSelf()
            return START_NOT_STICKY
        }

        running = true
        if (!setupRecognizer()) {
            Store.wakeWordEnabled = false
            Store.savePrefs()
            stopSelf()
            return START_NOT_STICKY
        }
        scheduleListen(150L)
        return START_STICKY
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CH_ID, "Activación por voz", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Notificación necesaria mientras «Hola asistente» está activo"
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_LAUNCH, "Abrir asistente por voz", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Abre la IA al decir la palabra de activación"
            }
        )
    }

    private fun setupRecognizer(): Boolean {
        runCatching { recognizer?.destroy() }
        recognizer = runCatching {
            SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(partialResults: Bundle?) {
                        val part = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        val (matched, cmd) = extractWakeCommand(part, Store.assistantName)
                        if (matched && cmd.isBlank() && System.currentTimeMillis() > pauseUntilMs) {
                            pauseUntilMs = System.currentTimeMillis() + 3500L
                            runCatching { recognizer?.cancel() }
                            openAssistantVoiceScreen("")
                        }
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                    override fun onError(error: Int) {
                        if (!running) return
                        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                            stopSelf()
                            return
                        }
                        val delay = when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 180L
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 900L
                            else -> 1200L
                        }
                        scheduleListen(delay)
                    }

                    override fun onResults(results: Bundle?) {
                        if (!running) return
                        val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        val (matched, cmd) = extractWakeCommand(spoken, Store.assistantName)
                        if (matched && System.currentTimeMillis() > pauseUntilMs) {
                            pauseUntilMs = System.currentTimeMillis() + 3500L
                            openAssistantVoiceScreen(cmd)
                            scheduleListen(4000L)
                        } else {
                            scheduleListen(160L)
                        }
                    }
                })
            }
        }.getOrNull()
        return recognizer != null
    }

    private fun openAssistantVoiceScreen(command: String) {
        val launchIntent = Intent(applicationContext, MainActivity::class.java).apply {
            putExtra(EXTRA_OPEN_VOICE, true)
            putExtra(EXTRA_VOICE_CMD, command)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        runCatching { startActivity(launchIntent) }

        val pi = PendingIntent.getActivity(
            this,
            LAUNCH_NOTIF_ID,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(this, CH_LAUNCH)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("${Store.assistantName} te escucha")
            .setContentText(if (command.isBlank()) "Toca para hablar con tu asistente" else command)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setTimeoutAfter(4000L)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .build()
        runCatching { NotificationManagerCompat.from(this).notify(LAUNCH_NOTIF_ID, n) }
    }

    private fun scheduleListen(delayMs: Long) {
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({
            if (!running) return@postDelayed
            if (System.currentTimeMillis() < pauseUntilMs) {
                scheduleListen(600L)
                return@postDelayed
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 850L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
            }
            runCatching { recognizer?.startListening(intent) }.onFailure { scheduleListen(1500L) }
        }, delayMs)
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        runCatching { recognizer?.destroy() }
        super.onDestroy()
    }
}
