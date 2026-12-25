package com.khimaram.soundbox

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 120, 60, 60)
        }

        val title = TextView(this).apply {
            text = "खीमा राम साउंडबॉक्स"
            textSize = 24f
            setPadding(0, 0, 0, 40)
        }

        val btnPermission = Button(this).apply {
            text = "1. नोटिफिकेशन परमिशन चालू करें"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }

        val btnTest = Button(this).apply {
            text = "2. आवाज़ टेस्ट करें (₹500)"
            setOnClickListener {
                tts?.speak("आपके अकाउंट में 500 रुपये आए", TextToSpeech.QUEUE_FLUSH, null, "test")
            }
        }

        layout.addView(title)
        layout.addView(btnPermission)
        layout.addView(btnTest)
        setContentView(layout)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.setLanguage(Locale("hi", "IN"))
        }
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
