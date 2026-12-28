package com.example.qari

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

class MainActivity : ComponentActivity() {

    private lateinit var statusView: TextView

    private val pickAudio =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                startForegroundService(
                    Intent(this, PlayerService::class.java)
                        .setData(uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                )
            }
        }

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
            if (granted) pickAudio.launch(arrayOf("audio/*"))
            else statusView.text = "Ohne Mikrofonrecht geht es nicht."
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val start = Button(this).apply {
            text = "Audio wählen und starten"
            setOnClickListener {
                askPermissions.launch(
                    arrayOf(
                        Manifest.permission.RECORD_AUDIO,
                        Manifest.permission.POST_NOTIFICATIONS,
                        Manifest.permission.BLUETOOTH_CONNECT
                    )
                )
            }
        }
        val quit = Button(this).apply {
            text = "Beenden"
            setOnClickListener {
                stopService(Intent(this@MainActivity, PlayerService::class.java))
            }
        }
        statusView = TextView(this).apply { textSize = 18f }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
            addView(start)
            addView(quit)
            addView(statusView)
        }
        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(column)
        })
    }

    override fun onStart() {
        super.onStart()
        statusView.text = PlayerService.status
        PlayerService.listener = { statusView.text = it }
    }

    override fun onStop() {
        PlayerService.listener = null
        super.onStop()
    }
}