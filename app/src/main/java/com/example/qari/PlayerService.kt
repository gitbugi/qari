package com.example.qari

import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.*
import android.net.Uri
import android.os.*
import android.util.Log
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import kotlin.concurrent.thread

class PlayerService : Service() {

    companion object {
        const val ACTION_QUIT = "com.example.qari.BEENDEN"
        private const val CHANNEL = "player"
        private const val RATE = 16000
        private const val MODEL = "model-de"
        private const val GRAMMAR = """["stopp", "stop", "weiter", "[unk]"]"""

        var status = "Nicht gestartet"
            private set
        var listener: ((String) -> Unit)? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val voiceAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private var player: MediaPlayer? = null
    private var tone: ToneGenerator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var focus: AudioFocusRequest? = null
    private var prepared = false
    private var micReady = false
    private var playWanted = true
    @Volatile private var listening = false
    private var micThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_QUIT) {
            stopSelf()
            return START_NOT_STICKY
        }
        val uri = intent?.data
        if (uri == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(
            1, notification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )
        if (player == null) start(uri) else log("Läuft schon. Erst beenden.")
        return START_NOT_STICKY
    }

    private fun start(uri: Uri) {
        routeToHeadset() // Kein Headset (z. B. Emulator) ist kein Fehler: dann Standard-Mikrofon/Lautsprecher nutzen.
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioSteuerung:mic")
            .apply { acquire() }
        tone = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 80)
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(voiceAttributes)
            .setOnAudioFocusChangeListener {
                // z. B. Anruf: pausieren, danach "weiter" sagen
                if (it < 0) { playWanted = false; apply() }
            }
            .build()
            .also { audio.requestAudioFocus(it) }
        player = MediaPlayer().apply {
            setAudioAttributes(voiceAttributes)
            setDataSource(this@PlayerService, uri)
            setOnPreparedListener { prepared = true; this@PlayerService.apply() }
            setOnErrorListener { _, what, extra -> log("Player-Fehler $what/$extra"); true }
            prepareAsync()
        }
        startListening()
    }

    private fun routeToHeadset() {
        try {
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            val headset = audio.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            if (headset != null && audio.setCommunicationDevice(headset)) {
                log("Headset: ${headset.productName}")
            } else {
                log("Kein Bluetooth-Headset gefunden – nutze Standardgerät")
            }
        } catch (e: SecurityException) {
            // Ohne BLUETOOTH_CONNECT-Berechtigung: weiter mit Standardgerät.
            log("Headset-Zugriff verweigert – nutze Standardgerät")
        }
    }

    /** Bringt den Player in den gewünschten Zustand. */
    private fun apply() {
        val p = player ?: return
        if (!prepared || !micReady) return
        if (playWanted && !p.isPlaying) p.start()
        if (!playWanted && p.isPlaying) p.pause()
    }

    private fun startListening() {
        listening = true
        log("Lade Sprachmodell …")
        micThread = thread {
            try {
                Model(copyModel().absolutePath).use { model ->
                    Recognizer(model, RATE.toFloat(), GRAMMAR).use { record(it) }
                }
            } catch (e: Throwable) {
                Log.e("AudioSteuerung", "Spracherkennung", e)
                log("Fehler: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun record(recognizer: Recognizer) {
        if (!listening) return
        val min = AudioRecord.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val mic = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(min, RATE)
        )
        try {
            mic.startRecording()
            main.post {
                micReady = true
                apply()
                log("Bereit. Mikrofon: ${mic.routedDevice?.productName ?: "?"}")
            }
            val buffer = ShortArray(RATE / 10)
            while (listening) {
                val n = mic.read(buffer, 0, buffer.size)
                if (n < 0) error("Mikrofonfehler $n")
                if (recognizer.acceptWaveForm(buffer, n)) {
                    val text = JSONObject(recognizer.result).getString("text")
                    if (text.isNotBlank()) main.post { onCommand(text) }
                }
            }
        } finally {
            mic.release()
        }
    }

    private fun onCommand(text: String) {
        if (!listening) return
        log("Erkannt: $text")
        when (text) {
            "stopp", "stop" -> {
                playWanted = false
                apply()
                tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 200)
            }
            "weiter" -> {
                tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
                playWanted = true
                apply()
            }
        }
    }

    private fun copyModel(): File {
        val target = File(filesDir, MODEL)
        val done = File(target, ".fertig")
        if (!done.exists()) {
            target.deleteRecursively()
            copyAsset(MODEL, target)
            done.createNewFile()
        }
        return target
    }

    private fun copyAsset(path: String, target: File) {
        val children = assets.list(path).orEmpty()
        if (children.isEmpty()) {
            target.parentFile?.mkdirs()
            assets.open(path).use { input -> target.outputStream().use { input.copyTo(it) } }
        } else {
            children.forEach { copyAsset("$path/$it", File(target, it)) }
        }
    }

    private fun log(message: String) {
        Log.i("AudioSteuerung", message)
        status = message
        main.post { listener?.invoke(message) }
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Wiedergabe", NotificationManager.IMPORTANCE_LOW)
        )
        val quit = PendingIntent.getService(
            this, 0,
            Intent(this, PlayerService::class.java).setAction(ACTION_QUIT),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("AudioSteuerung")
            .setContentText("Sag „stopp“ oder „weiter“")
            .addAction(Notification.Action.Builder(null, "Beenden", quit).build())
            .build()
    }

    override fun onDestroy() {
        listening = false
        micThread?.join(1000)
        main.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        tone?.release()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        focus?.let { audio.abandonAudioFocusRequest(it) }
        try {
            audio.clearCommunicationDevice()
            audio.mode = AudioManager.MODE_NORMAL
        } catch (e: SecurityException) {
            Log.w("AudioSteuerung", "Audio-Reset übersprungen", e)
        }
        log("Beendet")
        super.onDestroy()
    }
}