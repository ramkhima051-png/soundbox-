package com.khimaram.soundbox

import android.app.Notification
import android.media.AudioManager
import android.media.ToneGenerator
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.speech.tts.TextToSpeech
import java.util.Locale
import java.util.regex.Pattern

class SoundboxNotificationService : NotificationListenerService(), TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private var isTtsReady = false

    private val supportedApps = listOf(
        "com.phonepe.app",
        "com.google.android.apps.nbu.paisa.user",
        "net.one97.paytm",
        "in.org.npci.upiapp"
    )

    override fun onCreate() {
        super.onCreate()
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val result = tts?.setLanguage(Locale("hi", "IN"))
            if (result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED) {
                isTtsReady = true
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val packageName = sbn?.packageName ?: return
        if (packageName !in supportedApps) return

        val extras = sbn.notification.extras
        val title = extras.getString(Notification.EXTRA_TITLE) ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val fullMessage = "$title $text"

        if (fullMessage.contains("received", ignoreCase = true) ||
            fullMessage.contains("paid you", ignoreCase = true) ||
            fullMessage.contains("credited", ignoreCase = true) ||
            fullMessage.contains("प्राप्त", ignoreCase = true)) {

            val amount = extractAmount(fullMessage)
            if (amount != null) {
                speakPayment(amount)
            }
        }
    }

    private fun extractAmount(message: String): String? {
        val pattern = Pattern.compile("(?:₹|Rs\\.?|INR)\\s*([0-9,]+(?:\\.[0-9]{1,2})?)", Pattern.CASE_INSENSITIVE)
        val matcher = pattern.matcher(message)
        return if (matcher.find()) {
            matcher.group(1)?.replace(",", "")
        } else {
            null
        }
    }

    private fun speakPayment(amount: String) {
        if (!isTtsReady) return

        try {
            val toneGen = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)
            toneGen.startTone(ToneGenerator.TONE_PROP_BEEP, 200)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        val message = "आपके अकाउंट में $amount रुपये आए"
        tts?.speak(message, TextToSpeech.QUEUE_ADD, null, "payment_alert")
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
