package com.example.qari

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.qari.ui.theme.QariTheme

class SettingsActivity : ComponentActivity() {

    private var pickingKey by mutableStateOf("audio")
    private val fileUris = mutableStateMapOf<String, String>()
    private val textFields = mutableStateMapOf<String, String>()
    private var isDarkMode by mutableStateOf(true)
    private var afterTranslationMode by mutableStateOf("seconds")
    private var afterTranslationSecondsText by mutableStateOf("5")
    private var voiceBackSecondsText by mutableStateOf("10")
    private var translateSentencesText by mutableStateOf("2")

    private val fileDefinitions = listOf(
        "audio" to "Audio",
        "text" to "Text (TXT)",
        "anker" to "Anker (JSON)"
    )

    private val textFieldDefinitions = listOf(
        "url" to "Ollama-Adresse",
        "model" to "Modell",
        "lang" to "Zielsprache (de, tr, en …)",
        "pText" to "Prompt Abschnitt",
        "pWort" to "Prompt Wort"
    )

    private val pickDocument =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
                val uriStr = uri.toString()
                prefs().edit().putString(pickingKey, uriStr).apply()
                fileUris[pickingKey] = uriStr
            }
        }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        pickingKey = savedInstanceState?.getString("picking") ?: "audio"
        loadSettings()

        setContent {
            QariTheme(darkTheme = isDarkMode) {
                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text("Einstellungen") },
                            navigationIcon = {
                                TextButton(onClick = { finish() }) {
                                    Text("← Zurück")
                                }
                            }
                        )
                    }
                ) { innerPadding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .imePadding()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        SettingsSection(title = "Darstellung") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Dark Modus",
                                        style = MaterialTheme.typography.bodyLarge
                                    )
                                    Text(
                                        text = if (isDarkMode) "Aktiviert (Standard)" else "Deaktiviert",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = isDarkMode,
                                    onCheckedChange = { enabled ->
                                        isDarkMode = enabled
                                        setDarkMode(enabled)
                                    }
                                )
                            }
                        }

                        SettingsSection(title = "Nach Übersetzung") {
                            val modes = listOf(
                                "sentence" to "Satz wiederholen",
                                "seconds" to "Sekunden zurück",
                                "none" to "Direkt weiterspielen"
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                modes.forEach { (modeKey, modeLabel) ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                afterTranslationMode = modeKey
                                                setAfterTranslationMode(modeKey)
                                            }
                                            .padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        RadioButton(
                                            selected = afterTranslationMode == modeKey,
                                            onClick = {
                                                afterTranslationMode = modeKey
                                                setAfterTranslationMode(modeKey)
                                            }
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = modeLabel,
                                            style = MaterialTheme.typography.bodyLarge
                                        )
                                    }
                                }
                                if (afterTranslationMode == "seconds") {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    OutlinedTextField(
                                        value = afterTranslationSecondsText,
                                        onValueChange = { raw ->
                                            val digits = raw.filter { it.isDigit() }
                                            afterTranslationSecondsText = digits
                                            digits.toIntOrNull()?.let { sec ->
                                                setAfterTranslationSeconds(sec)
                                            }
                                        },
                                        label = { Text("Zurückspulen (Sekunden)") },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }

                        SettingsSection(title = "Sprachbefehle") {
                            OutlinedTextField(
                                value = voiceBackSecondsText,
                                onValueChange = { raw ->
                                    val digits = raw.filter { it.isDigit() }
                                    voiceBackSecondsText = digits
                                    digits.toIntOrNull()?.let { sec ->
                                        setVoiceBackSeconds(sec)
                                    }
                                },
                                label = { Text("Zurückspulen bei „zurück“ (Sekunden)") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        SettingsSection(title = "Dateien") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                fileDefinitions.forEach { (key, label) ->
                                    val uri = fileUris[key].orEmpty()
                                    val displayName =
                                        if (uri.isEmpty()) "wählen"
                                        else Uri.parse(uri).lastPathSegment ?: uri
                                    OutlinedButton(
                                        onClick = {
                                            pickingKey = key
                                            val mime = when (key) {
                                                "audio" -> "audio/*"
                                                "text" -> "text/*"
                                                else -> "*/*"
                                            }
                                            pickDocument.launch(arrayOf(mime))
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = "$label: $displayName",
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }

                        SettingsSection(title = "Ollama & KI") {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                OutlinedTextField(
                                    value = translateSentencesText,
                                    onValueChange = { raw ->
                                        val digits = raw.filter { it.isDigit() }
                                        translateSentencesText = digits
                                        digits.toIntOrNull()?.let { count ->
                                            setTranslateSentences(count)
                                        }
                                    },
                                    label = { Text("Anzahl Sätze bei „übersetzen“") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                textFieldDefinitions.forEach { (key, label) ->
                                    val multiline = key == "pText" || key == "pWort"
                                    OutlinedTextField(
                                        value = textFields[key].orEmpty(),
                                        onValueChange = { value ->
                                            textFields[key] = value
                                            prefs().edit().putString(key, value).apply()
                                        },
                                        label = { Text(label) },
                                        singleLine = !multiline,
                                        minLines = if (multiline) 2 else 1,
                                        maxLines = if (multiline) 5 else 1,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }

                        SettingsSection(title = "Diagnose") {
                            OutlinedButton(
                                onClick = {
                                    val share = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT, "Qari Ollama-Diagnose")
                                        putExtra(Intent.EXTRA_TEXT, ollamaLogText())
                                    }
                                    startActivity(Intent.createChooser(share, "Diagnose senden"))
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Ollama-Log teilen")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun loadSettings() {
        isDarkMode = darkMode()
        afterTranslationMode = afterTranslationMode()
        afterTranslationSecondsText = afterTranslationSeconds().toString()
        voiceBackSecondsText = voiceBackSeconds().toString()
        translateSentencesText = translateSentences().toString()
        fileDefinitions.forEach { (key, _) ->
            fileUris[key] = setting(key)
        }
        textFieldDefinitions.forEach { (key, _) ->
            textFields[key] = setting(key)
        }
    }

    private fun saveTextFields() {
        val editor = prefs().edit()
        textFields.forEach { (key, value) -> editor.putString(key, value) }
        editor.apply()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("picking", pickingKey)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        saveTextFields()
        super.onStop()
    }
}

@Composable
private fun SettingsSection(
    title: String,
    content: @Composable () -> Unit
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
            content()
        }
    }
}
