package dev.freefall.mobile.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.freefall.mobile.FreefallApp
import dev.freefall.mobile.agent.StartResult
import dev.freefall.mobile.android.Perms
import dev.freefall.mobile.ui.Ui.margins

/**
 * Push-to-talk. A small translucent card that can be opened from the app, the floating button or the
 * notification, listens once with the system SpeechRecognizer (on-device when available and enabled),
 * shows partial text live, then hands the final text to the agent.
 */
class VoiceActivity : Activity() {
    private var recognizer: SpeechRecognizer? = null
    private lateinit var heading: TextView
    private lateinit var transcript: TextView
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setGravity(Gravity.BOTTOM)
        window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(this@VoiceActivity, 0xF5141B2E.toInt(), 24, 0xFF33406A.toInt())
            setPadding(Ui.dp(this@VoiceActivity, 20), Ui.dp(this@VoiceActivity, 18), Ui.dp(this@VoiceActivity, 20), Ui.dp(this@VoiceActivity, 18))
        }
        heading = Ui.text(this, "Starting microphone...", 13f, Ui.ACCENT, true)
        transcript = Ui.text(this, "Say what you want Freefall to do", 20f, Ui.TEXT, true)
        box.addView(heading)
        box.addView(transcript, Ui.lp().margins(this, t = 8, b = 14))
        box.addView(Ui.button(this, "Cancel", Ui.SURFACE2) { finish() })
        val outer = LinearLayout(this).apply { setPadding(Ui.dp(this@VoiceActivity, 12), 0, Ui.dp(this@VoiceActivity, 12), Ui.dp(this@VoiceActivity, 16)) }
        outer.addView(box, Ui.lp())
        setContentView(outer)

        if (!Perms.micGranted(this)) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), Perms.REQ_MIC)
        } else {
            startListening()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == Perms.REQ_MIC && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startListening()
        } else {
            Toast.makeText(this, "Microphone permission is needed for voice. You can still type commands.", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun startListening() {
        val settings = FreefallApp.instance.settings
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "This phone has no speech recognition service. Install/enable the Google app, or type instead.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val onDevice = settings.preferOnDeviceStt && Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        val sr = if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(this) else SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                heading.text = if (onDevice) "Listening (on-device)" else "Listening"
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                heading.text = "Processing..."
            }

            override fun onError(error: Int) {
                if (handled) return
                val msg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I did not hear anything. Tap the mic and try again."
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition needs a network connection (no on-device pack for this language)."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is missing."
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The speech recognizer is busy. Try again in a moment."
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "That voice language is not available. Change it in Settings."
                    else -> "Speech recognition failed (code $error)."
                }
                Toast.makeText(this@VoiceActivity, msg, Toast.LENGTH_LONG).show()
                finish()
            }

            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                submit(text)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { transcript.text = it }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, settings.preferOnDeviceStt)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            if (settings.voiceLanguage.isNotBlank()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, settings.voiceLanguage)
        }
        sr.startListening(intent)
    }

    private fun submit(text: String) {
        if (handled) return
        handled = true
        if (text.isBlank()) {
            Toast.makeText(this, "I did not catch that.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val app = FreefallApp.instance
        when (val r = app.submitTask(text, "voice")) {
            is StartResult.Refused -> Toast.makeText(this, r.reason, Toast.LENGTH_LONG).show()
            StartResult.Started -> Toast.makeText(this, "Heard: $text", Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    override fun onDestroy() {
        recognizer?.destroy()
        recognizer = null
        super.onDestroy()
    }
}
