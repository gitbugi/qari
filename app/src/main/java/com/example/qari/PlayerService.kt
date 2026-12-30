package com.example.qari

import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.*
import android.net.Uri
import android.os.*
import android.speech.*
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.concurrent.thread

class PlayerService : Service() {

    data class PlayerState(
        val running: Boolean = false,
        val prepared: Boolean = false,
        val isPlaying: Boolean = false,
        val playWanted: Boolean = true,
        val positionMs: Int = 0,
        val durationMs: Int = 0,
        val speed: Float = 1.0f,
        val status: String = "Nicht gestartet"
    )

    companion object {
        const val ACTION_QUIT = "com.example.qari.BEENDEN"
        private const val CHANNEL = "player"
        private const val RATE = 16000
        private const val MODEL = "model-de"
        var status = "Nicht gestartet"
            private set
        var listener: ((String) -> Unit)? = null

        private val _state = MutableStateFlow(PlayerState())
        val state: StateFlow<PlayerState> = _state.asStateFlow()

        @Volatile
        private var instance: PlayerService? = null

        fun togglePlayPause() {
            instance?.let { service -> service.main.post { service.handleTogglePlayPause() } }
        }

        fun seekTo(positionMs: Int) {
            instance?.let { service -> service.main.post { service.handleSeekTo(positionMs) } }
        }

        fun seekBy(deltaMs: Int) {
            instance?.let { service -> service.main.post { service.handleSeekBy(deltaMs) } }
        }

        fun setSpeed(speed: Float) {
            instance?.let { service -> service.main.post { service.handleSetSpeed(speed) } }
        }

        fun reloadCommands() {
            instance?.reloadGrammar = true
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val voice = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    private var player: MediaPlayer? = null
    private var tts: TextToSpeech? = null
    private var asr: SpeechRecognizer? = null
    private var tone: ToneGenerator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var focus: AudioFocusRequest? = null
    private var transcript: Transcript? = null
    private var posKey = ""

    private var prepared = false
    private var micReady = false
    private var playWanted = true
    private var busy = false      // Übersetzung läuft
    private var resume = true     // danach weiterspielen?
    private var rewindAfterTts = false
    private var job = 0           // verwirft veraltete Antworten
    private var word = 0          // Wortnummer beim letzten Befehl
    private var hits = emptyList<String>()
    private var hit = 0
    private var activeWordPrompt: String? = null
    @Volatile private var capture: ByteArrayOutputStream? = null
    @Volatile private var listening = false
    @Volatile private var reloadGrammar = false
    private var micThread: Thread? = null
    private var running = false
    @Volatile private var extracting = false
    private var playbackSpeed = 1.0f

    private val ticker = object : Runnable {
        override fun run() {
            publishState()
            if (running) {
                val intervalMs = if (prepared && player?.isPlaying == true) {
                    (150L / playbackSpeed).toLong().coerceIn(50L, 250L)
                } else {
                    250L
                }
                main.postDelayed(this, intervalMs)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_QUIT) {
            stopSelf()
            return START_NOT_STICKY
        }
        instance = this
        running = true
        startForeground(
            1, notification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )
        if (player != null || extracting) log("Läuft schon. Erst beenden.")
        else try {
            start()
            main.removeCallbacks(ticker)
            main.post(ticker)
        } catch (e: Exception) {
            log("Start fehlgeschlagen: ${e.message}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun read(uri: Uri) =
        contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }

    private fun start() {
        val mode = sourceMode()
        playbackSpeed = playbackSpeed()

        if (mode == SOURCE_MODE_YOUTUBE) {
            val ytUrl = youtubeUrl().trim()
            transcript = Transcript.fromSrt(read(Uri.parse(srtUri())))
            posKey = positionKeyForSource(SOURCE_MODE_YOUTUBE, "", ytUrl)
            setupAudioSession()
            extracting = true
            log("Lade YouTube-Audio…")
            thread {
                val result = runCatching { YouTubeAudioExtractor.extractAudio(this@PlayerService, ytUrl) }
                main.post {
                    extracting = false
                    if (!running) return@post
                    result.fold(
                        onSuccess = { extracted ->
                            preparePlayer { setDataSource(extracted.streamUrl) }
                            startListening()
                        },
                        onFailure = { error ->
                            log("YouTube-Fehler: ${error.message ?: error.javaClass.simpleName}")
                            stopSelf()
                        }
                    )
                }
            }
        } else {
            val uri = Uri.parse(setting("audio"))
            transcript = Transcript(read(Uri.parse(setting("text"))), read(Uri.parse(setting("anker"))))
            posKey = positionKeyForSource(SOURCE_MODE_FILES, uri.toString(), "")
            setupAudioSession()
            preparePlayer { setDataSource(this@PlayerService, uri) }
            startListening()
        }
    }

    private fun setupAudioSession() {
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        val headset = audio.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
        if (headset != null && audio.setCommunicationDevice(headset)) {
            log("Headset: ${headset.productName}")
        } else log("Kein Headset, nutze Standardgerät")

        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qari:mic").apply { acquire() }
        tone = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 80)
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(voice)
            .setOnAudioFocusChangeListener { if (it < 0 && !busy) onCommand("stopp") }
            .build().also { audio.requestAudioFocus(it) }
        initTts()
    }

    private fun preparePlayer(configureDataSource: MediaPlayer.() -> Unit) {
        player = MediaPlayer().apply {
            setAudioAttributes(voice)
            configureDataSource()
            setOnPreparedListener {
                it.seekTo(prefs().getInt(posKey, 0))
                prepared = true
                sync()
                publishState()
            }
            setOnCompletionListener {
                playWanted = false
                prefs().edit().putInt(posKey, it.duration).apply()
                publishState()
            }
            setOnErrorListener { _, a, b -> log("Player-Fehler $a/$b"); true }
            prepareAsync()
        }
    }

    private fun initTts() {
        tts = TextToSpeech(this) { result ->
            if (result != TextToSpeech.SUCCESS) log("TTS nicht verfügbar")
            tts?.setAudioAttributes(voice)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) = finished(id)
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) = finished(id)
            })
        }
    }

    private fun finished(id: String?) {
        main.post {
            if (busy && id == "ende$job") {
                busy = false
                playWanted = resume
                if (playWanted && rewindAfterTts) {
                    applyAfterTranslationRewind()
                }
                rewindAfterTts = false
                sync()
            }
        }
    }

    private fun applyAfterTranslationRewind() {
        val p = player ?: return
        if (!prepared) return
        val targetMs = when (afterTranslationMode()) {
            "sentence" -> {
                val startIdx = transcript?.sentenceStartIndex(word) ?: word
                val sec = transcript?.timeAt(startIdx)
                if (sec != null) (sec * 1000.0).toInt() else p.currentPosition
            }
            "seconds" -> p.currentPosition - afterTranslationSeconds() * 1000
            else -> return
        }.coerceIn(0, p.duration.coerceAtLeast(0))
        p.seekTo(targetMs)
        prefs().edit().putInt(posKey, targetMs).apply()
        publishState(positionOverride = targetMs)
    }

    private fun speak(text: String, lang: String, last: Boolean = true) {
        tts?.setLanguage(Locale.forLanguageTag(lang.trim()))
        tts?.speak(text, TextToSpeech.QUEUE_ADD, null, if (last) "ende$job" else "teil")
    }

    private fun applyPlaybackSpeed(p: MediaPlayer) {
        runCatching {
            val params = p.playbackParams
            if (params.speed != playbackSpeed) {
                p.playbackParams = params.setSpeed(playbackSpeed)
            }
        }.onFailure {
            Log.w("qari", "Geschwindigkeit $playbackSpeed nicht unterstützt: ${it.message}")
        }
    }

    private fun sync() {
        val p = player ?: return
        if (!prepared || !micReady) return
        if (playWanted && !p.isPlaying) {
            p.start()
            applyPlaybackSpeed(p)
        }
        if (!playWanted && p.isPlaying) {
            p.pause()
            prefs().edit().putInt(posKey, p.currentPosition).apply()
        }
        publishState()
    }

    private fun handleTogglePlayPause() {
        cancel()
        busy = false
        playWanted = !playWanted
        sync()
    }

    private fun handleSeekTo(positionMs: Int) {
        val p = player ?: return
        if (!prepared) return
        val clamped = positionMs.coerceIn(0, p.duration.coerceAtLeast(0))
        p.seekTo(clamped)
        prefs().edit().putInt(posKey, clamped).apply()
        publishState(positionOverride = clamped)
    }

    private fun handleSeekBy(deltaMs: Int) {
        val p = player ?: return
        if (!prepared) return
        handleSeekTo(p.currentPosition + deltaMs)
    }

    private fun handleSetSpeed(newSpeed: Float) {
        val normalized = normalizePlaybackSpeed(newSpeed)
        playbackSpeed = normalized
        setPlaybackSpeed(normalized)
        val p = player
        if (prepared && p != null && p.isPlaying) {
            applyPlaybackSpeed(p)
        }
        publishState()
    }

    private fun publishState(positionOverride: Int? = null) {
        val p = player
        val pos = positionOverride ?: if (prepared && p != null) p.currentPosition else 0
        val dur = if (prepared && p != null) p.duration.coerceAtLeast(0) else 0
        val playing = prepared && p != null && p.isPlaying
        _state.value = PlayerState(
            running = running,
            prepared = prepared,
            isPlaying = playing,
            playWanted = playWanted,
            positionMs = pos,
            durationMs = dur,
            speed = playbackSpeed,
            status = status
        )
    }

    private fun cancel() {
        job++
        rewindAfterTts = false
        tts?.stop()
        asr?.destroy()
        asr = null
        capture = null
    }

    private fun beep() {
        tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
    }

    /** Pausiert das Audio und merkt sich die aktuelle Stelle. */
    private fun begin() {
        cancel()
        if (!busy) resume = playWanted
        busy = true
        playWanted = false
        val ms = if (prepared) player?.currentPosition ?: 0 else 0
        // 2 s zurück: Reaktionszeit und Erkennung (skaliert mit Wiedergabegeschwindigkeit)
        word = transcript?.indexAt(ms / 1000.0 - 2.0 * playbackSpeed) ?: 0
        sync()
        beep()
    }

    private fun onCommand(text: String) {
        if (!listening) return
        log("Erkannt: $text")
        when (text) {
            "stopp", "stop", "weiter" -> {
                activeWordPrompt = null
                cancel()
                busy = false
                playWanted = text == "weiter"
                beep()
                sync()
            }
            "zurück" -> {
                activeWordPrompt = null
                cancel()
                busy = false
                beep()
                handleSeekBy(-voiceBackSeconds() * 1000)
                sync()
            }
            "übersetzen" -> {
                activeWordPrompt = null
                begin()
                val section = transcript?.section(word, translateSentences()) ?: return
                askPrompt(setting("pText"), "", section)
            }
            "wort" -> {
                activeWordPrompt = null
                begin()
                capture = ByteArrayOutputStream()
            }
            "nein" -> if (hits.isNotEmpty()) {
                begin()
                hit++
                speakHit()
            }
            else -> {
                val normalized = normalizeVoiceCommand(text)
                val custom = customVoiceCommands().firstOrNull {
                    it.enabled && normalizeVoiceCommand(it.command) == normalized
                } ?: return
                if (custom.prompt.contains("{wort}")) {
                    activeWordPrompt = custom.prompt
                    begin()
                    capture = ByteArrayOutputStream()
                } else {
                    activeWordPrompt = null
                    begin()
                    val section = transcript?.section(word, translateSentences()).orEmpty()
                    if (custom.prompt.contains("{text}") && section.isBlank()) {
                        speak("Kein Text geladen", "de")
                        return
                    }
                    askPrompt(custom.prompt, "", section)
                }
            }
        }
    }

    private fun askPrompt(template: String, w: String, text: String) {
        val id = job
        val lang = setting("lang").trim()
        val prompt = formatOllamaPrompt(template, lang, w, text)
        val url = setting("url")
        val model = setting("model")
        thread {
            val answer = runCatching { ollama(this@PlayerService, url, model, prompt) }
            main.post {
                if (id != job) return@post
                answer.fold(
                    {
                        rewindAfterTts = true
                        speak(it, lang)
                    },
                    {
                        val message = it.message?.takeIf(String::isNotBlank)
                            ?: it.javaClass.simpleName
                        recordOllamaLog("service=failure url=${setting("url")} model=${setting("model")}", it)
                        log("Ollama Fehler: $message")
                        speak("Ollama Fehler: $message", "de")
                    }
                )
            }
        }
    }

    private fun speakHit() {
        val w = hits.getOrNull(hit)
        if (w == null) {
            speak("Kein weiterer Treffer", "de")
            return
        }
        log("Treffer: $w")
        speak(w, "ar", last = false)
        askPrompt(activeWordPrompt ?: setting("pWort"), w, transcript?.section(word) ?: "")
    }

    private fun recognizeArabic(data: ByteArray) {
        if (!busy) return
        val id = job
        val (source, sink) = ParcelFileDescriptor.createPipe()
        thread {
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(sink).use { it.write(data) } }
        }
        asr = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle) {
                    source.close()
                    if (id != job) return
                    val heard = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        .orEmpty()
                    log("Gehört: $heard")
                    hits = transcript?.matches(word, heard).orEmpty()
                    hit = 0
                    if (hits.isEmpty()) speak("Nicht gefunden", "de") else speakHit()
                }

                override fun onError(error: Int) {
                    source.close()
                    if (id != job) return
                    log("Spracherkennung Fehler $error")
                    speak("Nicht verstanden", "de")
                }

                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-SA")
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, source)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    .putExtra(
                        RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING,
                        AudioFormat.ENCODING_PCM_16BIT
                    )
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
                    .putStringArrayListExtra(
                        RecognizerIntent.EXTRA_BIASING_STRINGS,
                        ArrayList(transcript?.window(word).orEmpty())
                    )
            )
        }
    }

    private fun startListening() {
        listening = true
        log("Lade Sprachmodell …")
        micThread = thread {
            try {
                Model(copyModel().absolutePath).use { model ->
                    while (listening) {
                        reloadGrammar = false
                        val grammar = buildVoskGrammar(customVoiceCommands())
                        Recognizer(model, RATE.toFloat(), grammar).use { record(it) }
                    }
                }
            } catch (e: Throwable) {
                Log.e("qari", "Spracherkennung", e)
                log("Fehler: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun record(recognizer: Recognizer) {
        if (!listening) return
        val minSize = AudioRecord.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val mic = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minSize, RATE)
        )
        try {
            mic.startRecording()
            main.post {
                val wasReady = micReady
                micReady = true
                sync()
                if (!wasReady) log("Bereit")
            }
            val buffer = ShortArray(RATE / 10)
            while (listening && !reloadGrammar) {
                val n = mic.read(buffer, 0, buffer.size)
                if (n < 0) error("Mikrofonfehler $n")
                val out = capture
                if (out != null) {
                    // arabisches Wort aufnehmen: 3,5 s, die ersten 0,4 s sind der Piepton
                    val bytes = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                    bytes.asShortBuffer().put(buffer, 0, n)
                    out.write(bytes.array())
                    if (out.size() >= RATE * 7) {
                        capture = null
                        recognizer.reset()
                        val data = out.toByteArray().copyOfRange(RATE * 4 / 5, out.size())
                        main.post { recognizeArabic(data) }
                    }
                } else if (recognizer.acceptWaveForm(buffer, n)) {
                    val text = JSONObject(recognizer.result).getString("text")
                    if (text.isNotBlank()) main.post { onCommand(text) }
                }
            }
        } finally {
            mic.release()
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
        } else children.forEach { copyAsset("$path/$it", File(target, it)) }
    }

    private fun log(message: String) {
        Log.i("qari", message)
        status = message
        publishState()
        main.post { listener?.invoke(message) }
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Wiedergabe", NotificationManager.IMPORTANCE_LOW)
        )
        val quit = PendingIntent.getService(
            this, 0, Intent(this, PlayerService::class.java).setAction(ACTION_QUIT),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Qari")
            .setContentText("stopp, weiter, zurück, übersetzen, wort, nein")
            .addAction(Notification.Action.Builder(null, "Beenden", quit).build())
            .build()
    }

    override fun onDestroy() {
        running = false
        extracting = false
        instance = null
        listening = false
        micThread?.join(1000)
        cancel()
        main.removeCallbacksAndMessages(null)
        if (prepared) player?.let { prefs().edit().putInt(posKey, it.currentPosition).apply() }
        player?.release()
        player = null
        prepared = false
        tts?.shutdown()
        tone?.release()
        wakeLock?.release()
        focus?.let { audio.abandonAudioFocusRequest(it) }
        audio.clearCommunicationDevice()
        audio.mode = AudioManager.MODE_NORMAL
        log("Beendet")
        super.onDestroy()
    }
}