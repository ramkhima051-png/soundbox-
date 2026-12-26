package com.khimaram.soundbox

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin

enum class VoiceProfile(
    val label: String,
    val rate: Float,
    val pitch: Float,
    val locale: Locale,
    val isHindi: Boolean
) {
    HINDI_NORMAL("हिंदी (सामान्य)", 1.0f, 1.0f, Locale("hi", "IN"), true),
    HINDI_SOUNDBOX("हिंदी (तेज़ साउंडबॉक्स)", 1.18f, 1.12f, Locale("hi", "IN"), true),
    HINDI_SOFT("हिंदी (धीमी/शांत)", 0.85f, 0.88f, Locale("hi", "IN"), true),
    ENGLISH_ALERT("English (Alert)", 1.05f, 1.05f, Locale.US, false);

    companion object {
        fun fromName(name: String?): VoiceProfile =
            entries.firstOrNull { it.name == name } ?: HINDI_NORMAL
    }
}

private data class SpeechTask(
    val primaryText: String,
    val englishFallbackText: String,
    val playJingle: Boolean,
    val isTest: Boolean = false,
    val retried: Boolean = false,
    val enqueuedAt: Long = System.currentTimeMillis(),
    val onComplete: (() -> Unit)? = null,
    val onFailed: (() -> Unit)? = null
)

object SoundboxSpeaker {
    private const val PREF_BT_GUARD = "bt_anticut_guard_enabled"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioLock = Any()
    private val queue = ArrayDeque<SpeechTask>()

    private var tts: TextToSpeech? = null
    private var isReady = false
    private var isInitializing = false
    private var initGen = 0L
    private var utteranceSeq = 0L
    private var loadedEngine: String? = null
    private var isSpeaking = false
    private var currentId: String? = null
    private var currentTask: SpeechTask? = null
    private var currentWakeLock: PowerManager.WakeLock? = null
    private var pendingWakeLock: PowerManager.WakeLock? = null
    private var watchdog: Runnable? = null
    private var initWatchdog: Runnable? = null
    private var callDeferRunnable: Runnable? = null

    private var activeAnnouncements = 0
    private var savedVolume: Int? = null
    private var focusRequest: AudioFocusRequest? = null
    private var legacyFocusHeld = false
    private var pendingRestoreRunnable: Runnable? = null
    private var activeTone: ToneGenerator? = null
    private var jingleToken = 0L

    private var activeWakeTrack: AudioTrack? = null
    private var wakeReadyRunnable: Runnable? = null
    private var wakeToken = 0L
    private var lastAudioActiveAt = 0L

    fun prewarm(context: Context) {
        val appCtx = context.applicationContext
        mainHandler.post { ensureTts(appCtx, forceDefault = false) }
    }

    fun reloadEngine(context: Context) {
        val appCtx = context.applicationContext
        mainHandler.post {
            if (!isSpeaking) {
                resetTtsInstance()
                ensureTts(appCtx, forceDefault = false)
            }
        }
    }

    fun isBtGuardEnabled(context: Context): Boolean =
        context.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
            .getBoolean(PREF_BT_GUARD, true)

    fun setBtGuardEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_BT_GUARD, enabled).apply()
    }

    fun isBluetoothAudioConnected(context: Context): Boolean {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { d ->
                    d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            (d.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                                d.type == AudioDeviceInfo.TYPE_BLE_HEADSET))
                }
            } else {
                @Suppress("DEPRECATION")
                am.isBluetoothA2dpOn || am.isBluetoothScoOn
            }
        } catch (_: Exception) {
            false
        }
    }

    fun isInPhoneCall(context: Context): Boolean {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.mode == AudioManager.MODE_IN_CALL ||
                am.mode == AudioManager.MODE_IN_COMMUNICATION ||
                am.mode == AudioManager.MODE_RINGTONE
        } catch (_: Exception) {
            false
        }
    }

    fun acquireShortWakeLock(context: Context, durationMs: Long = 20_000L): PowerManager.WakeLock? {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KhimaRamSoundbox::PaymentAlert").apply {
                setReferenceCounted(false)
                acquire(durationMs)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun cancelBluetoothWake() {
        wakeToken++
        wakeReadyRunnable?.let { mainHandler.removeCallbacks(it) }
        wakeReadyRunnable = null
        try { activeWakeTrack?.stop(); activeWakeTrack?.release() } catch (_: Exception) {}
        activeWakeTrack = null
    }

    private fun wakeBluetoothIfNeeded(context: Context, onReady: () -> Unit) {
        val now = System.currentTimeMillis()
        val am = try { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager } catch (_: Exception) { null }
        val alreadyPlaying = try { am?.isMusicActive == true } catch (_: Exception) { false }
        val needsWake = isBtGuardEnabled(context) &&
            !isInPhoneCall(context) &&
            !alreadyPlaying &&
            isBluetoothAudioConnected(context) &&
            (now - lastAudioActiveAt) >= 4_000L
        if (!needsWake) {
            onReady()
            return
        }

        try {
            cancelBluetoothWake()
            val token = ++wakeToken
            val sampleRate = 22050
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(0)
            val sampleCount = maxOf((sampleRate * 0.45).toInt(), minBuf / 2)
            val fadeSamples = minOf(220, sampleCount / 4)
            val pcm = ShortArray(sampleCount) { i ->
                val env = when {
                    i < fadeSamples -> i.toDouble() / fadeSamples
                    i >= sampleCount - fadeSamples -> (sampleCount - 1 - i).toDouble() / fadeSamples
                    else -> 1.0
                }
                (sin(2.0 * PI * 240.0 * i / sampleRate) * 320.0 * env).toInt().toShort()
            }
            val bufferBytes = sampleCount * 2

            val track = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferBytes)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                AudioTrack(
                    AudioManager.STREAM_MUSIC, sampleRate, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bufferBytes, AudioTrack.MODE_STATIC
                )
            }

            if (track.state != AudioTrack.STATE_INITIALIZED || track.write(pcm, 0, pcm.size) <= 0) {
                try { track.release() } catch (_: Exception) {}
                onReady()
                return
            }

            activeWakeTrack = track
            track.play()

            val readyTask = Runnable {
                wakeReadyRunnable = null
                if (wakeToken == token) onReady()
            }
            wakeReadyRunnable = readyTask
            mainHandler.postDelayed(readyTask, 420L)

            mainHandler.postDelayed({
                if (wakeToken == token) {
                    try { track.stop(); track.release() } catch (_: Exception) {}
                    if (activeWakeTrack === track) activeWakeTrack = null
                }
            }, 650L)
        } catch (_: Exception) {
            onReady()
        }
    }

    fun playJingleAndThen(context: Context, onFinished: () -> Unit) {
        val style = context.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
            .getString("jingle_style", "DOUBLE_BEEP") ?: "DOUBLE_BEEP"
        if (style == "NONE" || isInPhoneCall(context)) {
            onFinished()
            return
        }
        mainHandler.post {
            try {
                try { activeTone?.release() } catch (_: Exception) {}
                val token = ++jingleToken
                val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
                activeTone = tone
                if (style == "CHIME") {
                    tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 180)
                    mainHandler.postDelayed({
                        if (jingleToken == token) {
                            try { tone.release() } catch (_: Exception) {}
                            if (activeTone === tone) activeTone = null
                        }
                        onFinished()
                    }, 230L)
                } else {
                    tone.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
                    mainHandler.postDelayed({
                        if (jingleToken == token) {
                            try { tone.startTone(ToneGenerator.TONE_PROP_BEEP, 220) } catch (_: Exception) {}
                        }
                    }, 190L)
                    mainHandler.postDelayed({
                        if (jingleToken == token) {
                            try { tone.release() } catch (_: Exception) {}
                            if (activeTone === tone) activeTone = null
                        }
                        onFinished()
                    }, 460L)
                }
            } catch (_: Exception) {
                onFinished()
            }
        }
    }

    fun enqueue(
        context: Context,
        primaryText: String,
        englishFallbackText: String = primaryText,
        playJingle: Boolean = true,
        isTest: Boolean = false,
        onComplete: (() -> Unit)? = null,
        onFailed: (() -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        mainHandler.post {
            if (isTest) {
                val iter = queue.iterator()
                while (iter.hasNext()) {
                    val item = iter.next()
                    if (item.isTest) {
                        iter.remove()
                        try { item.onComplete?.invoke() } catch (_: Exception) {}
                    }
                }
            }
            if (queue.size >= 15) {
                val dropped = queue.removeFirst()
                try { dropped.onComplete?.invoke() } catch (_: Exception) {}
            }
            val newTask = SpeechTask(
                primaryText = primaryText,
                englishFallbackText = englishFallbackText,
                playJingle = playJingle,
                isTest = isTest,
                retried = false,
                enqueuedAt = System.currentTimeMillis(),
                onComplete = onComplete,
                onFailed = onFailed
            )
            if (isTest) queue.addFirst(newTask) else queue.addLast(newTask)

            if (!isSpeaking) ensurePendingWakeLock(appCtx)

            val desiredEngine = appCtx.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
                .getString("tts_engine", null)
            if (tts == null || (!isSpeaking && desiredEngine != loadedEngine)) {
                ensureTts(appCtx, forceDefault = false)
            } else {
                processNext(appCtx)
            }
        }
    }

    private fun ensurePendingWakeLock(appCtx: Context) {
        if (pendingWakeLock == null || pendingWakeLock?.isHeld != true) {
            pendingWakeLock = acquireShortWakeLock(appCtx, 20_000L)
        }
    }

    private fun releasePendingWakeLock() {
        try { if (pendingWakeLock?.isHeld == true) pendingWakeLock?.release() } catch (_: Exception) {}
        pendingWakeLock = null
    }

    private fun cancelInitWatchdog() {
        initWatchdog?.let { mainHandler.removeCallbacks(it) }
        initWatchdog = null
    }

    private fun cancelCallDefer() {
        callDeferRunnable?.let { mainHandler.removeCallbacks(it) }
        callDeferRunnable = null
    }

    private fun resetTtsInstance() {
        cancelBluetoothWake()
        cancelInitWatchdog()
        initGen++
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        tts = null
        isReady = false
        isInitializing = false
    }

    private fun clearBrokenCustomEngine(appCtx: Context) {
        appCtx.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
            .edit().remove("tts_engine").apply()
    }

    private fun ttsMusicBundle(): Bundle = Bundle().apply {
        putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
    }

    private fun applyTtsProfile(context: Context, ttsInst: TextToSpeech?): Pair<Boolean, Boolean> {
        if (ttsInst == null) return Pair(false, false)
        val prefs = context.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
        val profile = PaymentHelper.getVoiceProfile(context)
        val rateOffset = prefs.getFloat("rate_offset", 0.0f)
        val pitchOffset = prefs.getFloat("pitch_offset", 0.0f)
        return try {
            ttsInst.setSpeechRate((profile.rate + rateOffset).coerceIn(0.6f, 1.8f))
            ttsInst.setPitch((profile.pitch + pitchOffset).coerceIn(0.6f, 1.6f))
            val primaryRes = ttsInst.setLanguage(profile.locale)
            if (primaryRes >= TextToSpeech.LANG_AVAILABLE) {
                Pair(true, false)
            } else {
                for (fallbackLocale in listOf(Locale("en", "IN"), Locale.US, Locale.UK, Locale.ENGLISH, Locale.getDefault())) {
                    if (ttsInst.setLanguage(fallbackLocale) >= TextToSpeech.LANG_AVAILABLE) {
                        return Pair(true, true)
                    }
                }
                Pair(false, true)
            }
        } catch (_: Exception) {
            Pair(false, false)
        }
    }

    private fun acquireAudioAndBoost(context: Context) = synchronized(audioLock) {
        pendingRestoreRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRestoreRunnable = null
        val isFirst = (activeAnnouncements == 0)
        activeAnnouncements++
        if (!isFirst) return@synchronized

        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (isInPhoneCall(context)) return@synchronized

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    if (focusRequest == null) {
                        val attrs = AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                            .setAudioAttributes(attrs)
                            .build()
                        focusRequest = req
                        am.requestAudioFocus(req)
                    }
                } else if (!legacyFocusHeld) {
                    @Suppress("DEPRECATION")
                    am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    legacyFocusHeld = true
                }
            } catch (_: Exception) {}

            try {
                val prefs = context.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
                val boostEnabled = prefs.getBoolean("auto_volume_boost", true)
                val boostPercent = prefs.getInt("boost_volume_percent", 90).coerceIn(50, 100)
                if (boostEnabled && !am.isVolumeFixed) {
                    val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val targetVol = (maxVol * (boostPercent / 100f)).toInt().coerceAtLeast(1)
                    if (curVol < targetVol) {
                        if (savedVolume == null) savedVolume = curVol
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                    }
                }
            } catch (_: Exception) {}
        } catch (_: Exception) {}
    }

    private fun releaseAudioAndRestore(context: Context) = synchronized(audioLock) {
        try {
            if (activeAnnouncements > 0) activeAnnouncements--
            if (activeAnnouncements == 0) {
                val appCtx = context.applicationContext
                val restoreTask = Runnable {
                    synchronized(audioLock) {
                        if (activeAnnouncements == 0) {
                            try {
                                val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                                savedVolume?.let { oldVol ->
                                    if (!am.isVolumeFixed) {
                                        try { am.setStreamVolume(AudioManager.STREAM_MUSIC, oldVol, 0) } catch (_: Exception) {}
                                    }
                                    savedVolume = null
                                }
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    focusRequest?.let { am.abandonAudioFocusRequest(it) }
                                    focusRequest = null
                                } else if (legacyFocusHeld) {
                                    @Suppress("DEPRECATION")
                                    am.abandonAudioFocus(null)
                                    legacyFocusHeld = false
                                }
                            } catch (_: Exception) {}
                        }
                    }
                }
                pendingRestoreRunnable = restoreTask
                mainHandler.postDelayed(restoreTask, 450L)
            }
        } catch (_: Exception) {}
    }

    private fun ensureTts(appCtx: Context, forceDefault: Boolean) {
        val desiredEngine = if (forceDefault) null else {
            appCtx.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE).getString("tts_engine", null)
        }
        if (tts != null && isReady && desiredEngine == loadedEngine) {
            processNext(appCtx)
            return
        }
        if (isInitializing && desiredEngine == loadedEngine) return

        resetTtsInstance()
        val myGen = ++initGen
        isInitializing = true
        loadedEngine = desiredEngine

        val iw = Runnable {
            if (myGen == initGen && isInitializing) {
                resetTtsInstance()
                if (!desiredEngine.isNullOrBlank()) {
                    clearBrokenCustomEngine(appCtx)
                    ensureTts(appCtx, forceDefault = true)
                } else {
                    drainOnFailure()
                }
            }
        }
        initWatchdog = iw
        mainHandler.postDelayed(iw, 7000L)

        val listener = TextToSpeech.OnInitListener { status ->
            mainHandler.post {
                if (myGen != initGen || !isInitializing) return@post
                cancelInitWatchdog()
                isInitializing = false
                if (status == TextToSpeech.SUCCESS) {
                    isReady = true
                    try {
                        tts?.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                    } catch (_: Exception) {}
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) = finishCurrent(appCtx, utteranceId, timedOut = false, failed = false)
                        override fun onStop(utteranceId: String?, interrupted: Boolean) = finishCurrent(appCtx, utteranceId, timedOut = false, failed = false)
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) = finishCurrent(appCtx, utteranceId, timedOut = false, failed = true)
                    })
                    processNext(appCtx)
                } else if (!desiredEngine.isNullOrBlank()) {
                    clearBrokenCustomEngine(appCtx)
                    ensureTts(appCtx, forceDefault = true)
                } else {
                    resetTtsInstance()
                    drainOnFailure()
                }
            }
        }

        try {
            tts = if (desiredEngine.isNullOrBlank()) TextToSpeech(appCtx, listener)
            else TextToSpeech(appCtx, listener, desiredEngine)
        } catch (_: Exception) {
            if (myGen != initGen) return
            cancelInitWatchdog()
            if (!desiredEngine.isNullOrBlank()) {
                isInitializing = false
                clearBrokenCustomEngine(appCtx)
                ensureTts(appCtx, forceDefault = true)
            } else {
                resetTtsInstance()
                drainOnFailure()
            }
        }
    }

    private fun drainOnFailure() {
        cancelCallDefer()
        releasePendingWakeLock()
        while (queue.isNotEmpty()) {
            val task = queue.removeFirst()
            try { task.onFailed?.invoke() } catch (_: Exception) {}
            try { task.onComplete?.invoke() } catch (_: Exception) {}
        }
    }

    private fun processNext(appCtx: Context) {
        if (isSpeaking || queue.isEmpty()) {
            if (!isSpeaking && queue.isEmpty()) releasePendingWakeLock()
            return
        }

        val peek = queue.first()
        if (!peek.isTest && isInPhoneCall(appCtx)) {
            if (System.currentTimeMillis() - peek.enqueuedAt < 180_000L) {
                releasePendingWakeLock()
                cancelCallDefer()
                val defer = Runnable {
                    callDeferRunnable = null
                    processNext(appCtx)
                }
                callDeferRunnable = defer
                mainHandler.postDelayed(defer, 3000L)
                return
            } else {
                val skipped = queue.removeFirst()
                try { skipped.onComplete?.invoke() } catch (_: Exception) {}
                processNext(appCtx)
                return
            }
        }

        val desiredEngine = appCtx.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
            .getString("tts_engine", null)
        if (desiredEngine != loadedEngine || !isReady || tts == null) {
            ensurePendingWakeLock(appCtx)
            ensureTts(appCtx, forceDefault = false)
            return
        }

        cancelCallDefer()
        val task = queue.removeFirst()
        isSpeaking = true
        currentTask = task
        val id = "sb_${++utteranceSeq}"
        currentId = id
        currentWakeLock = acquireShortWakeLock(appCtx, 20_000L)
        releasePendingWakeLock()
        acquireAudioAndBoost(appCtx)

        val wd = Runnable { finishCurrent(appCtx, id, timedOut = true, failed = true) }
        watchdog = wd
        mainHandler.postDelayed(wd, 18_000L)

        val speakBlock = {
            if (currentId == id) {
                val (ok, usedEnglishFallback) = applyTtsProfile(appCtx, tts)
                val finalSpeech = if (usedEnglishFallback) task.englishFallbackText else task.primaryText
                val res = if (ok && tts != null) {
                    tts?.speak(finalSpeech, TextToSpeech.QUEUE_FLUSH, ttsMusicBundle(), id)
                } else {
                    TextToSpeech.ERROR
                }
                if (res != TextToSpeech.SUCCESS) {
                    finishCurrentOnMain(appCtx, id, timedOut = false, failed = true)
                }
            }
        }

        val startOutput = {
            if (currentId == id) {
                if (task.playJingle) playJingleAndThen(appCtx) { speakBlock() } else speakBlock()
            }
        }
        wakeBluetoothIfNeeded(appCtx) { startOutput() }
    }

    private fun finishCurrent(appCtx: Context, id: String?, timedOut: Boolean, failed: Boolean) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            finishCurrentOnMain(appCtx, id, timedOut, failed)
        } else {
            mainHandler.post { finishCurrentOnMain(appCtx, id, timedOut, failed) }
        }
    }

    private fun finishCurrentOnMain(appCtx: Context, id: String?, timedOut: Boolean, failed: Boolean) {
        if (id != null && currentId != id) return
        if (!isSpeaking) return
        cancelBluetoothWake()
        isSpeaking = false
        if (!failed && !timedOut) lastAudioActiveAt = System.currentTimeMillis()
        currentId = null
        watchdog?.let { mainHandler.removeCallbacks(it) }
        watchdog = null

        val finishedTask = currentTask
        currentTask = null

        var willRetry = false
        if (failed || timedOut) {
            if (finishedTask != null && !finishedTask.retried) {
                willRetry = true
                ensurePendingWakeLock(appCtx)
                queue.addFirst(finishedTask.copy(retried = true, playJingle = false))
            }
            if (!loadedEngine.isNullOrBlank()) clearBrokenCustomEngine(appCtx)
            resetTtsInstance()
        }

        releaseAudioAndRestore(appCtx)
        try { if (currentWakeLock?.isHeld == true) currentWakeLock?.release() } catch (_: Exception) {}
        currentWakeLock = null

        if (!willRetry) {
            if (failed || timedOut) {
                try { finishedTask?.onFailed?.invoke() } catch (_: Exception) {}
            }
            try { finishedTask?.onComplete?.invoke() } catch (_: Exception) {}
        }
        processNext(appCtx)
    }
}
