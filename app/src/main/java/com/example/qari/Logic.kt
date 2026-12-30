package com.example.qari

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.net.InetAddress
import java.net.URI
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private val ollamaLogLines = ArrayDeque<String>(100)

fun recordOllamaLog(message: String, throwable: Throwable? = null) {
    val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
    synchronized(ollamaLogLines) {
        ollamaLogLines.addLast("$timestamp $message")
        if (throwable != null) {
            val stack = StringWriter().also { throwable.printStackTrace(PrintWriter(it)) }.toString()
            stack.lineSequence().forEach { ollamaLogLines.addLast(it) }
        }
        while (ollamaLogLines.size > 100) ollamaLogLines.removeFirst()
    }
    if (throwable == null) Log.i("QariOllama", message)
    else Log.e("QariOllama", message, throwable)
}

fun ollamaLogText(): String = synchronized(ollamaLogLines) {
    "Qari Ollama diagnostics\n" +
        "Android: ${android.os.Build.VERSION.RELEASE} (${android.os.Build.MODEL})\n" +
        "SDK: ${android.os.Build.VERSION.SDK_INT}\n\n" +
        ollamaLogLines.joinToString("\n")
}

val DEFAULTS = mapOf(
    "url" to "http://192.168.1.10:11434",
    "model" to "",
    "lang" to "de",
    "pText" to "Übersetze den arabischen Text ins {sprache}. Gib nur die Übersetzung aus.\n\n{text}",
    "pWort" to "Was bedeutet das arabische Wort „{wort}“ in diesem Kontext: {text}\nAntworte kurz auf {sprache}, nur mit der Bedeutung."
)

fun Context.prefs() = getSharedPreferences("qari", Context.MODE_PRIVATE)
fun Context.setting(key: String) = prefs().getString(key, null) ?: DEFAULTS[key] ?: ""
fun Context.darkMode(): Boolean = prefs().getBoolean("darkMode", true)
fun Context.setDarkMode(enabled: Boolean) = prefs().edit().putBoolean("darkMode", enabled).apply()

fun Context.afterTranslationMode(): String =
    prefs().getString("afterTranslationMode", "seconds") ?: "seconds"

fun Context.setAfterTranslationMode(mode: String) =
    prefs().edit().putString("afterTranslationMode", mode).apply()

fun Context.afterTranslationSeconds(): Int =
    prefs().getInt("afterTranslationSeconds", 5).coerceIn(1, 120)

fun Context.setAfterTranslationSeconds(seconds: Int) =
    prefs().edit().putInt("afterTranslationSeconds", seconds.coerceIn(1, 120)).apply()

fun Context.translateSentences(): Int =
    prefs().getInt("translateSentences", 2).coerceIn(1, 20)

fun Context.setTranslateSentences(count: Int) =
    prefs().edit().putInt("translateSentences", count.coerceIn(1, 20)).apply()

fun Context.voiceBackSeconds(): Int =
    prefs().getInt("voiceBackSeconds", 10).coerceIn(1, 300)

fun Context.setVoiceBackSeconds(seconds: Int) =
    prefs().edit().putInt("voiceBackSeconds", seconds.coerceIn(1, 300)).apply()

val BUILTIN_VOICE_COMMANDS = listOf(
    "stopp", "stop", "weiter", "zurück", "übersetzen", "wort", "nein"
)

data class CustomVoiceCommand(
    val id: String = UUID.randomUUID().toString(),
    val command: String,
    val prompt: String,
    val enabled: Boolean = true
)

fun normalizeVoiceCommand(raw: String): String =
    raw.trim().replace(Regex("\\s+"), " ").lowercase(Locale.GERMAN)

fun parseCustomVoiceCommands(json: String?): List<CustomVoiceCommand> {
    if (json.isNullOrBlank()) return emptyList()
    return runCatching {
        val array = JSONArray(json)
        buildList {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val command = obj.optString("command").trim()
                val prompt = obj.optString("prompt")
                if (command.isBlank() || prompt.isBlank()) continue
                val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
                val enabled = obj.optBoolean("enabled", true)
                add(CustomVoiceCommand(id = id, command = command, prompt = prompt, enabled = enabled))
            }
        }
    }.getOrDefault(emptyList())
}

fun serializeCustomVoiceCommands(commands: List<CustomVoiceCommand>): String {
    val array = JSONArray()
    commands.forEach { cmd ->
        array.put(
            JSONObject()
                .put("id", cmd.id)
                .put("command", cmd.command.trim())
                .put("prompt", cmd.prompt)
                .put("enabled", cmd.enabled)
        )
    }
    return array.toString()
}

fun Context.customVoiceCommands(): List<CustomVoiceCommand> =
    parseCustomVoiceCommands(prefs().getString("customVoiceCommands", null))

fun Context.setCustomVoiceCommands(commands: List<CustomVoiceCommand>) {
    prefs().edit()
        .putString("customVoiceCommands", serializeCustomVoiceCommands(commands))
        .apply()
}

fun buildVoskGrammar(customCommands: List<CustomVoiceCommand>): String {
    val phrases = (BUILTIN_VOICE_COMMANDS + customCommands
        .filter { it.enabled }
        .map { normalizeVoiceCommand(it.command) }
        .filter { it.isNotBlank() })
        .distinct() + "[unk]"
    return JSONArray(phrases).toString()
}

fun formatOllamaPrompt(template: String, langTag: String, word: String, text: String): String {
    val languageName = Locale.forLanguageTag(langTag.trim()).getDisplayLanguage(Locale.GERMAN)
    return template
        .replace("{sprache}", languageName)
        .replace("{wort}", word)
        .replace("{text}", text)
}

const val SOURCE_MODE_FILES = "files"
const val SOURCE_MODE_YOUTUBE = "youtube"

fun Context.sourceMode(): String =
    prefs().getString("sourceMode", SOURCE_MODE_FILES) ?: SOURCE_MODE_FILES

fun Context.setSourceMode(mode: String) =
    prefs().edit().putString(
        "sourceMode",
        if (mode == SOURCE_MODE_YOUTUBE) SOURCE_MODE_YOUTUBE else SOURCE_MODE_FILES
    ).apply()

fun Context.youtubeUrl(): String =
    prefs().getString("youtubeUrl", "") ?: ""

fun Context.setYoutubeUrl(url: String) =
    prefs().edit().putString("youtubeUrl", url).apply()

fun Context.srtUri(): String =
    prefs().getString("srt", "") ?: ""

fun Context.setSrtUri(uri: String) =
    prefs().edit().putString("srt", uri).apply()

fun positionKeyForSource(mode: String, audioUri: String, youtubeUrl: String): String =
    if (mode == SOURCE_MODE_YOUTUBE) "pos|yt|${youtubeUrl.trim()}"
    else "pos|$audioUri"

object YouTubeAudioExtractor {
    data class ExtractedAudio(
        val streamUrl: String,
        val title: String?,
        val durationMs: Int
    )

    @Volatile
    private var initialized = false
    private val initLock = Any()

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(initLock) {
            if (!initialized) {
                YoutubeDL.getInstance().init(context.applicationContext)
                initialized = true
            }
        }
    }

    fun extractAudio(context: Context, youtubeUrl: String): ExtractedAudio {
        val url = youtubeUrl.trim()
        require(url.startsWith("http://") || url.startsWith("https://")) {
            "Bitte einen gültigen YouTube-Link eingeben."
        }
        ensureInitialized(context)
        val request = YoutubeDLRequest(url).apply {
            addOption("-f", "bestaudio[ext=m4a]/bestaudio[ext=mp4]/bestaudio")
            addOption("--no-playlist")
        }
        val info = YoutubeDL.getInstance().getInfo(request)
        val streamUrl = info.url?.takeIf { it.isNotBlank() }
            ?: error("Kein Audiostream für diesen YouTube-Link gefunden.")
        val durationMs = (info.duration * 1000L).coerceAtLeast(0L).toInt()
        return ExtractedAudio(
            streamUrl = streamUrl,
            title = info.title?.takeIf { it.isNotBlank() },
            durationMs = durationMs
        )
    }

    fun updateExtractor(context: Context): String {
        ensureInitialized(context)
        val status = YoutubeDL.getInstance().updateYoutubeDL(
            context.applicationContext,
            YoutubeDL.UpdateChannel.STABLE
        )
        return when (status) {
            YoutubeDL.UpdateStatus.DONE -> "Extractor wurde aktualisiert."
            YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "Extractor ist bereits aktuell."
            null -> "Extractor-Update abgeschlossen."
        }
    }
}

const val MIN_PLAYBACK_SPEED = 0.5f
const val MAX_PLAYBACK_SPEED = 3.0f
const val PLAYBACK_SPEED_STEP = 0.1f

fun normalizePlaybackSpeed(speed: Float): Float {
    val stepped = kotlin.math.round(speed * 10f) / 10f
    return stepped.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)
}

fun Context.playbackSpeed(): Float =
    normalizePlaybackSpeed(prefs().getFloat("playbackSpeed", 1.0f))

fun Context.setPlaybackSpeed(speed: Float) =
    prefs().edit().putFloat("playbackSpeed", normalizePlaybackSpeed(speed)).apply()

fun formatDurationMs(ms: Int): String {
    val totalSeconds = max(0, ms / 1000)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    else String.format(Locale.US, "%02d:%02d", minutes, seconds)
}

fun ollama(context: Context, url: String, model: String, prompt: String): String {
    val baseUrl = url.trim().trimEnd('/')
        .replace(Regex("/api/(generate|chat)$"), "")
    val endpoint = "$baseUrl/api/generate"
    require(baseUrl.startsWith("http://") || baseUrl.startsWith("https://")) {
        "Ollama-Adresse muss mit http:// oder https:// beginnen"
    }

    val uri = URI(endpoint)
    val host = uri.host
    val port = if (uri.port >= 0) uri.port else if (uri.scheme == "https") 443 else 80
    recordOllamaLog("request=start endpoint=$endpoint host=$host port=$port")
    recordOllamaLog("request=config model=${model.trim()} promptBytes=${prompt.toByteArray().size}")

    val c = try {
        val addresses = InetAddress.getAllByName(host).joinToString {
            "${it.hostAddress}(${it.javaClass.simpleName})"
        }
        recordOllamaLog("dns=resolved host=$host addresses=$addresses")

        val localNetworks: List<Pair<Network, String>> = runCatching {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            connectivity?.allNetworks?.mapNotNull { network ->
                val capabilities = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
                val types = buildList {
                    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
                    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ethernet")
                    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
                    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
                }
                val transport = types.joinToString("+").ifEmpty { "unknown" }
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                ) network to transport
                else null
            }.orEmpty()
        }.onFailure {
            recordOllamaLog("network=query-failure", it)
        }.getOrDefault(emptyList())
        val localNetwork = localNetworks.firstOrNull()?.first
        recordOllamaLog(
            "network=available local=${localNetworks.joinToString { "${it.first}:${it.second}" }}"
        )
        if (localNetwork != null) {
            recordOllamaLog("network=selected ${localNetwork}:${localNetworks.firstOrNull()?.second}")
            localNetwork.openConnection(URL(endpoint)) as HttpURLConnection
        } else {
            recordOllamaLog("network=selected-system-default")
            URL(endpoint).openConnection() as HttpURLConnection
        }
    } catch (t: Throwable) {
        recordOllamaLog("dns-or-open=failure host=$host", t)
        throw t
    }

    c.connectTimeout = 5000
    c.readTimeout = 120000
    c.requestMethod = "POST"
    c.doOutput = true
    c.setRequestProperty("Content-Type", "application/json")
    c.setRequestProperty("Accept", "application/json")
    val body = JSONObject()
        .put("model", model.trim())
        .put("prompt", prompt)
        .put("stream", false)
        .put("think", false)
    recordOllamaLog("request=headers method=POST contentType=application/json bodyBytes=${body.toString().toByteArray().size}")

    try {
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        recordOllamaLog("socket=body-written endpoint=$endpoint")
        val responseCode = c.responseCode
        recordOllamaLog("response=status=$responseCode message=${c.responseMessage}")
        val stream = if (responseCode in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        recordOllamaLog("response=received status=$responseCode bytes=${text.toByteArray().size}")
        if (responseCode !in 200..299) {
            val details = text.trim()
            val suffix = if (details.isNotEmpty()) ": $details" else ""
            error("HTTP $responseCode$suffix")
        }
        return JSONObject(text).getString("response")
            .replace(Regex("(?s)<think>.*?</think>"), "")
            .trim()
    } catch (t: Throwable) {
        recordOllamaLog("request=failure endpoint=$endpoint", t)
        throw t
    } finally {
        c.disconnect()
        recordOllamaLog("request=end endpoint=$endpoint")
    }
}

private val DIAC = Regex("[\\u064B-\\u065F\\u0670\\u06D6-\\u06ED\\u0640]")

fun norm(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKD)
    .replace(DIAC, "").replace(Regex("[أإآٱ]"), "ا").replace('ى', 'ي').replace('ة', 'ه')
    .filter { it.isLetterOrDigit() }

private fun bare(w: String) =
    w.replaceFirst(Regex("^[وفبل]?ال"), "").let { if (it.length < 2) w else it }

private fun similarity(a: String, b: String): Double {
    var row = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        val next = IntArray(b.length + 1)
        next[0] = i
        for (j in 1..b.length) next[j] = minOf(
            next[j - 1] + 1, row[j] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
        )
        row = next
    }
    return 1.0 - row[b.length].toDouble() / max(1, max(a.length, b.length))
}

class Transcript private constructor(
    private val words: List<String>,
    anchorsInput: List<Pair<Double, Int>>
) {
    private val anchors = anchorsInput
        .filter { it.second in words.indices }
        .sortedBy { it.first }
    private val skipped = BooleanArray(words.size)

    constructor(text: String, json: String) : this(
        words = tokenizeWords(text),
        anchorsInput = JSONArray(json).let { a ->
            List(a.length()) { a.getJSONObject(it).run { getDouble("t") to getInt("i") } }
        }
    )

    companion object {
        private val SRT_TIMESTAMP_LINE = Regex(
            """^\s*(\d{1,2}:\d{2}:\d{2}[,.]\d{1,3}|\d{1,2}:\d{2}[,.]\d{1,3})\s*-->\s*(?:\d{1,2}:\d{2}:\d{2}[,.]\d{1,3}|\d{1,2}:\d{2}[,.]\d{1,3}).*$"""
        )
        private val HTML_TAGS = Regex("<[^>]+>")

        private fun tokenizeWords(text: String): List<String> =
            text.replace('\uFEFF', ' ')
                .split(Regex("[\\s\\u00A0\\u2000-\\u200A\\u202F\\u3000]+"))
                .filter { it.isNotEmpty() }

        private fun parseSrtTimestampSeconds(raw: String): Double {
            val normalized = raw.trim().replace(',', '.')
            val parts = normalized.split(':')
            return when (parts.size) {
                3 -> parts[0].toDouble() * 3600.0 + parts[1].toDouble() * 60.0 + parts[2].toDouble()
                2 -> parts[0].toDouble() * 60.0 + parts[1].toDouble()
                else -> error("Ungültiger SRT-Zeitstempel: $raw")
            }
        }

        /** Erzeugt ein [Transcript] direkt aus dem Inhalt einer .srt-Untertiteldatei. */
        fun fromSrt(srt: String): Transcript {
            val allWords = mutableListOf<String>()
            val srtAnchors = mutableListOf<Pair<Double, Int>>()
            val blocks = srt.replace("\uFEFF", "").split(Regex("\\r?\\n\\s*\\r?\\n"))
            for (block in blocks) {
                val lines = block.lines()
                val tsIndex = lines.indexOfFirst { SRT_TIMESTAMP_LINE.matches(it) }
                if (tsIndex < 0) continue
                val match = SRT_TIMESTAMP_LINE.matchEntire(lines[tsIndex]) ?: continue
                val startSeconds = parseSrtTimestampSeconds(match.groupValues[1])
                val cueText = lines.drop(tsIndex + 1)
                    .joinToString(" ")
                    .replace(HTML_TAGS, " ")
                val cueWords = tokenizeWords(cueText)
                if (cueWords.isNotEmpty()) {
                    srtAnchors.add(startSeconds to allWords.size)
                    allWords.addAll(cueWords)
                }
            }
            require(allWords.isNotEmpty() && srtAnchors.isNotEmpty()) {
                "SRT-Datei enthält keinen gültigen Text oder keine Zeitstempel"
            }
            return Transcript(allWords, srtAnchors)
        }
    }

    init {
        require(words.isNotEmpty() && anchors.isNotEmpty()) { "Text oder Anker leer" }
        // Zwei Anker mit gleicher Zeit = Text, der im Audio fehlt
        for ((a, b) in anchors.zipWithNext()) {
            if (a.first == b.first) for (k in a.second until b.second) skipped[k] = true
        }
    }

    val wordList: List<String>
        get() = words

    fun isSkipped(index: Int): Boolean = skipped.getOrElse(index) { false }

    fun indexAt(seconds: Double): Int {
        val k = anchors.indexOfLast { it.first <= seconds }
        if (k < 0) return anchors.first().second
        if (k == anchors.lastIndex) return anchors[k].second
        val (t0, i0) = anchors[k]
        val (t1, i1) = anchors[k + 1]
        if (t1 <= t0) return i0
        return i0 + ((i1 - i0) * (seconds - t0) / (t1 - t0)).toInt()
    }

    fun timeAt(wordIndex: Int): Double? {
        if (anchors.isEmpty()) return null
        val k = anchors.indexOfLast { it.second <= wordIndex }
        if (k < 0) return anchors.first().first
        if (k == anchors.lastIndex) return anchors[k].first
        val (t0, i0) = anchors[k]
        val (t1, i1) = anchors[k + 1]
        if (i1 <= i0) return t0
        return t0 + (t1 - t0) * (wordIndex - i0).toDouble() / (i1 - i0)
    }

    private fun range(from: Int, to: Int) =
        (max(0, from)..min(words.lastIndex, to)).filter { !skipped[it] }

    fun window(c: Int) = range(c - 40, c + 8).map { words[it] }

    /** Anfangswort-Index des aktuellen Satzes um die Stelle c. */
    fun sentenceStartIndex(c: Int): Int {
        if (words.isEmpty()) return 0
        fun ends(k: Int) = words[k].last() in ".؟!؛"
        var s = c.coerceIn(0, words.lastIndex)
        var n = 0
        while (s > 0 && n++ < 50 && !ends(s - 1)) s--
        return s
    }

    /** [sentenceCount] Sätze bis einschließlich des aktuellen Satzes um die Stelle c. */
    fun section(c: Int, sentenceCount: Int = 2): String {
        if (words.isEmpty()) return ""
        val targetSentences = sentenceCount.coerceAtLeast(1)
        fun ends(k: Int) = words[k].last() in ".؟!؛"
        val clamped = c.coerceIn(0, words.lastIndex)

        var e = clamped
        var forward = 0
        while (e < words.lastIndex && forward++ < 60 && !ends(e)) e++

        var s = clamped
        var remaining = targetSentences
        var backward = 0
        val maxBackward = targetSentences * 50
        while (s > 0 && backward < maxBackward) {
            if (ends(s - 1)) {
                remaining--
                if (remaining <= 0) break
            }
            s--
            backward++
        }
        return range(s, e).joinToString(" ") { words[it] }
    }

    fun matches(c: Int, heard: List<String>): List<String> {
        val h = heard.flatMap { it.split(" ") }.map(::norm).filter { it.isNotEmpty() }
        if (h.isEmpty()) return emptyList()
        return range(c - 40, c + 8).filter { norm(words[it]).isNotEmpty() }.map { k ->
            val w = norm(words[k])
            val score = h.maxOf { max(similarity(it, w), similarity(bare(it), bare(w))) }
            k to score - 0.002 * abs(c - k)
        }.filter { it.second > 0.4 }.sortedByDescending { it.second }
            .map { words[it.first].trim { ch -> !ch.isLetterOrDigit() && ch !in '\u064B'..'\u0652' } }
            .distinctBy(::norm).take(5)
    }
}