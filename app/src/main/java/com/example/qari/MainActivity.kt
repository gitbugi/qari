package com.example.qari

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

class MainActivity : ComponentActivity() {

    private lateinit var statusView: TextView
    private val fields = mutableMapOf<String, EditText>()
    private val files = mapOf("audio" to "Audio", "text" to "Text (TXT)", "anker" to "Anker (JSON)")
    private val buttons = mutableMapOf<String, Button>()
    private var picking = "audio"

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            prefs().edit().putString(picking, uri.toString()).apply()
            label(picking)
        }
    }

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) startForegroundService(Intent(this, PlayerService::class.java))
            else statusView.text = "Ohne Mikrofonrecht geht es nicht."
        }

    private fun label(key: String) {
        val uri = setting(key)
        val name = if (uri.isEmpty()) "wählen" else Uri.parse(uri).lastPathSegment
        buttons[key]?.text = "${files[key]}: $name"
    }

    private fun button(title: String, action: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        setOnClickListener { action() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        picking = savedInstanceState?.getString("picking") ?: "audio"
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        files.keys.forEach { key ->
            val b = button("") {
                picking = key
                pick.launch(
                    arrayOf(if (key == "audio") "audio/*" else if (key == "text") "text/*" else "*/*")
                )
            }
            buttons[key] = b
            column.addView(b)
            label(key)
        }
        listOf(
            "url" to "Ollama-Adresse", "model" to "Modell",
            "lang" to "Zielsprache (de, tr, en …)",
            "pText" to "Prompt Abschnitt", "pWort" to "Prompt Wort"
        ).forEach { (key, title) ->
            column.addView(TextView(this).apply { text = title })
            val field = EditText(this).apply { setText(setting(key)) }
            fields[key] = field
            column.addView(field)
        }
        column.addView(button("Start") {
            save()
            if (files.keys.any { setting(it).isEmpty() } || setting("model").isBlank()) {
                statusView.text = "Bitte alle Dateien wählen und ein Modell eintragen."
            } else askPermissions.launch(
                buildList {
                    add(Manifest.permission.RECORD_AUDIO)
                    add(Manifest.permission.POST_NOTIFICATIONS)
                    if (android.os.Build.VERSION.SDK_INT >= 37) {
                        add(Manifest.permission.ACCESS_LOCAL_NETWORK)
                    }
                }.toTypedArray()
            )
        })
        column.addView(button("Beenden") { stopService(Intent(this, PlayerService::class.java)) })
        column.addView(button("Ollama-Log teilen") {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Qari Ollama-Diagnose")
                putExtra(Intent.EXTRA_TEXT, ollamaLogText())
            }
            startActivity(Intent.createChooser(share, "Diagnose senden"))
        })
        statusView = TextView(this).apply { textSize = 18f }
        column.addView(statusView)
        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(ScrollView(this@MainActivity).apply { addView(column) })
        })
    }

    private fun save() {
        val editor = prefs().edit()
        fields.forEach { (key, field) -> editor.putString(key, field.text.toString()) }
        editor.apply()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("picking", picking)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        statusView.text = PlayerService.status
        PlayerService.listener = { statusView.text = it }
    }

    override fun onStop() {
        save()
        PlayerService.listener = null
        super.onStop()
    }
}