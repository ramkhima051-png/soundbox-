package com.khimaram.soundbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.annotation.RequiresApi
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.regex.Pattern
import kotlin.math.roundToLong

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

enum class PaymentType { CREDIT, DEBIT, NONE }

internal data class MessagingLine(
    val text: String,
    val time: Long
)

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

// channelMask: 1 = UPI App, 2 = Bank SMS, 4 = Bank App
private data class DedupeRecord(
    val amount: String,
    val isCredit: Boolean,
    val providerFamilies: MutableSet<String>,
    val timestamp: Long,
    var channelMask: Int,
    var utr: String? = null,
    var payerKey: String? = null
)

@RequiresApi(Build.VERSION_CODES.P)
private object Api28PersonHelper {
    fun extractSenderName(bundle: Bundle): String {
        return try {
            @Suppress("DEPRECATION")
            val person = bundle.getParcelable<Person>("sender_person")
            person?.name?.toString()?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }
}

object SoundboxSpeaker {
    private val mainHandler = Handler(Looper.getMainLooper())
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
    private var watchdog: Runnable? = null
    private var initWatchdog: Runnable? = null
    private var callDeferRunnable: Runnable? = null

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

            val desiredEngine = appCtx.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
                .getString("tts_engine", null)
            if (tts == null || (!isSpeaking && desiredEngine != loadedEngine)) {
                ensureTts(appCtx, forceDefault = false)
            } else {
                processNext(appCtx)
            }
        }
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
        mainHandler.postDelayed(iw, 6000L)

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
        while (queue.isNotEmpty()) {
            val task = queue.removeFirst()
            try { task.onFailed?.invoke() } catch (_: Exception) {}
            try { task.onComplete?.invoke() } catch (_: Exception) {}
        }
    }

    private fun processNext(appCtx: Context) {
        if (isSpeaking || queue.isEmpty()) return

        val peek = queue.first()
        if (!peek.isTest && PaymentHelper.isInPhoneCall(appCtx)) {
            if (System.currentTimeMillis() - peek.enqueuedAt < 30_000L) {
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
            ensureTts(appCtx, forceDefault = false)
            return
        }

        cancelCallDefer()
        val task = queue.removeFirst()
        isSpeaking = true
        currentTask = task
        val id = "sb_${++utteranceSeq}"
        currentId = id
        currentWakeLock = PaymentHelper.acquireShortWakeLock(appCtx)
        PaymentHelper.acquireAudioAndBoost(appCtx)

        val wd = Runnable { finishCurrent(appCtx, id, timedOut = true, failed = true) }
        watchdog = wd
        mainHandler.postDelayed(wd, 13_000L)

        val speakBlock = {
            if (currentId == id) {
                val (ok, usedEnglishFallback) = PaymentHelper.applyTtsProfile(appCtx, tts)
                val finalSpeech = if (usedEnglishFallback) task.englishFallbackText else task.primaryText
                val res = if (ok && tts != null) {
                    tts?.speak(finalSpeech, TextToSpeech.QUEUE_FLUSH, PaymentHelper.ttsMusicBundle(), id)
                } else {
                    TextToSpeech.ERROR
                }
                if (res != TextToSpeech.SUCCESS) {
                    finishCurrentOnMain(appCtx, id, timedOut = false, failed = true)
                }
            }
        }

        if (task.playJingle) PaymentHelper.playJingleAndThen(appCtx) { speakBlock() } else speakBlock()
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
        isSpeaking = false
        currentId = null
        watchdog?.let { mainHandler.removeCallbacks(it) }
        watchdog = null

        val finishedTask = currentTask
        currentTask = null

        var willRetry = false
        if (failed || timedOut) {
            if (finishedTask != null && !finishedTask.retried) {
                willRetry = true
                queue.addFirst(finishedTask.copy(retried = true, playJingle = false))
            }
            if (!loadedEngine.isNullOrBlank()) {
                clearBrokenCustomEngine(appCtx)
            }
            resetTtsInstance()
        }

        PaymentHelper.releaseAudioAndRestore(appCtx)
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

object PaymentHelper {
    const val PREFS = "soundbox_prefs"
    private const val RUNTIME_PREFS = "soundbox_runtime_state"
    private const val CSV_HEADER = "date_time,type,amount,source,payer"
    const val ACTION_PAYMENT_UPDATE = "com.khimaram.soundbox.PAYMENT_UPDATE"
    const val CHANNEL_UPI = 1
    const val CHANNEL_SMS = 2
    const val CHANNEL_BANK_APP = 4

    private const val CHANNEL_ID = "soundbox_fg_channel"
    private const val FG_NOTIF_ID = 101

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val ledgerLock = Any()
    private val stateLock = Any()
    private val audioLock = Any()

    private var ledgerLoaded = false
    private var ledgerGen = 0L
    private var cachedTodayDate = ""
    private var cachedCreditPaise = 0L
    private var cachedDebitPaise = 0L
    private var cachedCreditCount = 0
    private var cachedYesterdayDate = ""
    private var cachedYesterdayPaise = 0L
    private var cachedHistory = ""
    private var cachedCsv = CSV_HEADER

    private var activeAnnouncements = 0
    private var savedVolume: Int? = null
    private var focusRequest: AudioFocusRequest? = null
    private var legacyFocusHeld = false
    private var pendingRestoreRunnable: Runnable? = null

    private var activeTone: ToneGenerator? = null
    private var jingleToken = 0L

    private var dedupeLoaded = false
    private var notifEventsLoaded = false
    private var inboxSnapshotsLoaded = false
    private val recentDedupeList = mutableListOf<DedupeRecord>()
    private val recentNotifEvents = LinkedHashSet<String>()
    private val lastInboxLinesByKey = LinkedHashMap<String, List<String>>()

    private val otpDisclaimerStripPattern = Pattern.compile(
        "\\b(?:never|do\\s+not|don'?t|pls\\s+do\\s+not|please\\s+do\\s+not)\\s+share\\b[^.\\n]{0,60}\\botp\\b(?!\\s*(?:is|:|-)?\\s*[0-9]{4,8}\\b)[^.\\n]*",
        Pattern.CASE_INSENSITIVE
    )
    private val hindiOtpDisclaimerStripPattern = Pattern.compile(
        "(?:कृपया\\s+)?(?:अपना\\s+)?(?:किसी\\s*(?:के\\s*साथ|को\\s*भी|को)\\s*)?(?:अपना\\s*)?(?:otp|ओटीपी|pin|पिन|cvv)(?:[/,\\s]*(?:otp|ओटीपी|pin|पिन|cvv))*(?!\\s*[:\\-]?\\s*[0-9]{4,8}\\b)[^.\\n।]{0,45}?(?:साझा\\s*न\\s*करें|शेयर\\s*न\\s*करें|न\\s*बताएं|न\\s*बताएँ|मत\\s*बताएं|मत\\s*बताएँ)[^.\\n।]*",
        Pattern.CASE_INSENSITIVE
    )

    private val balanceStripPattern = Pattern.compile(
        "(?:(?:avl\\.?|avlbl\\.?|avail(?:able)?|closing|clear|curr(?:ent)?|new|updated|remaining|total|net|a/c|\\bac)\\s*bal(?:ance)?\\.?|(?:avl\\.?|avlbl\\.?|avail(?:able)?|remaining|closing)\\s*(?:amt\\.?|amount)|\\bbal(?:ance)?\\.?|(?:avl\\.?|avlbl\\.?|avail(?:able)?|credit|total)\\s*(?:lmt|limit)|बैलेंस|शेष)(?:\\s+after\\s+(?:this\\s+)?(?:txn\\.?|transaction|debit|credit))?(?:\\s+(?:in|of|for)\\s+(?:your\\s+)?(?:[A-Za-z]+\\s+){0,3}(?:a/c|acct\\.?|account|\\bac\\b)(?:\\s*(?:no\\.?|ending(?:\\s+(?:with|in))?|bearing|linked))?\\s*[xX*0-9.\\-]{0,18})?(?:\\s+(?:as\\s+)?(?:on|of|at)\\s+[0-9A-Za-z/\\-:.,() ]{3,36}?)?\\s*(?:is(?:\\s+now)?|now|of|:|-)?\\s*\\(?\\s*(?:(?<![\\p{L}\\p{M}])(?:cr|dr)\\.?(?![\\p{L}\\p{M}])\\s*\\)?\\s*[:\\-]?\\s*)?-?\\s*(?:(?:₹|(?<![\\p{L}\\p{M}])(?:Rs\\.?|Re\\.?|INR\\.?|रुपये|रुपए|रु\\.?)(?![\\p{L}\\p{M}]))\\s*\\)?\\s*[:\\-+ ]?\\s*-?\\s*)?[0-9,]+(?:\\.[0-9]{1,2})?(?:/-)?(?:\\s*(?:₹|(?:Rs\\.?|Re\\.?|INR\\.?|रुपये|रुपए|रु\\.?)(?![\\p{L}\\p{M}])))?(?:\\s*\\(?\\s*(?<![\\p{L}\\p{M}])(?:cr|dr)\\.?(?![\\p{L}\\p{M}])\\s*\\)?)?\\s*\\)?",
        Pattern.CASE_INSENSITIVE
    )
    private val balanceBeforeStripPattern = Pattern.compile(
        "(?:₹|(?<![\\p{L}\\p{M}])(?:Rs\\.?|Re\\.?|INR\\.?|रुपये|रुपए|रु\\.?)(?![\\p{L}\\p{M}]))\\s*[:\\-+]?\\s*-?\\s*[0-9,]+(?:\\.[0-9]{1,2})?(?:/-)?(?:\\s*\\(?\\s*(?<![\\p{L}\\p{M}])(?:cr|dr)\\.?(?![\\p{L}\\p{M}])\\s*\\)?)?\\s+(?:is\\s+(?:now\\s+)?)?(?:the\\s+|your\\s+)?(?:(?:avl\\.?|avlbl\\.?|avail(?:able)?|closing|clear|curr(?:ent)?|updated|total|net|a/c)\\s*)?bal(?:ance)?\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val promoClausePattern = Pattern.compile(
        "(?:(?:get|win|won|earn|unlock|avail|collect|claim|receive|received|credited)?\\s*(?:up\\s*to\\s*)?(?:a\\s*|your\\s*)?(?:cashback|reward|rewards|bonus|voucher|coupon|discount|gift\\s*card|scratch\\s*card|supercoins?|coins|points)\\s*(?:of\\s*)?(?:₹|(?<![\\p{L}\\p{M}])(?:rs\\.?|re\\.?|inr\\.?)(?![\\p{L}\\p{M}]))\\s*[:\\-+]?\\s*[0-9,]+(?:\\.[0-9]{1,2})?(?:\\s*(?:has\\s+been\\s+|is\\s+)?(?:credited|received)(?:\\s+(?:to|in)\\s+(?:your\\s+)?(?:wallet|account|a/c|bank|upi)[^.\\n]{0,18})?)?|(?:get|win|won|earn|unlock|avail|collect|claim|receive|received|credited)?\\s*(?:up\\s*to\\s*)?(?:your\\s*)?(?:₹|(?<![\\p{L}\\p{M}])(?:rs\\.?|re\\.?|inr\\.?)(?![\\p{L}\\p{M}]))\\s*[:\\-+]?\\s*[0-9,]+(?:\\.[0-9]{1,2})?\\s*(?:(?:credited|received)\\s+as\\s+|as\\s+)?(?:cashback|reward|rewards|bonus|voucher|coupon|discount|off|gift\\s*card|scratch\\s*card|supercoins?|coins|points)\\b(?:\\s*(?:has\\s+been\\s+|is\\s+)?(?:credited|received)(?:\\s+(?:to|in)\\s+(?:your\\s+)?(?:wallet|account|a/c|bank|upi)[^.\\n]{0,18})?)?|(?:₹|(?<![\\p{L}\\p{M}])(?:rs\\.?|re\\.?|inr\\.?|रुपये|रुपए|रु\\.?)(?![\\p{L}\\p{M}]))\\s*[:\\-+]?\\s*[0-9,]+(?:\\.[0-9]{1,2})?\\s*(?:का\\s+|की\\s+|के\\s+)?(?:कैशबैक|रिवॉर्ड|बोनस|वाउचर|कूपन|डिस्काउंट|छूट|इनाम|पॉइंट्स|कॉइन्स|स्क्रैच\\s*कार्ड)|(?:कैशबैक|रिवॉर्ड|बोनस|वाउचर|कूपन|डिस्काउंट|छूट|इनाम|स्क्रैच\\s*कार्ड)\\s*(?:के\\s*रूप\\s*में\\s*)?(?:₹|(?<![\\p{L}\\p{M}])(?:rs\\.?|re\\.?|inr\\.?|रुपये|रुपए|रु\\.?)(?![\\p{L}\\p{M}]))\\s*[:\\-+]?\\s*[0-9,]+(?:\\.[0-9]{1,2})?)",
        Pattern.CASE_INSENSITIVE
    )
    private val loanOfferClausePattern = Pattern.compile(
        "(?:(?:get|avail|apply(?:\\s+now)?\\s+for|eligible\\s+for|unlock|upgrade(?:\\s+to)?|increase(?:\\s+to)?)\\s*(?:a\\s+|an\\s+|your\\s+)?)?(?:(?:pre[\\-\\s]?approved|instant|personal|home|business|top[\\-\\s]?up)?\\s*(?:loan|credit\\s+limit(?:\\s+(?:increase|upgrade|offer))?)\\s+(?:of|up\\s*to|upto|to|for)\\s*(?:₹|(?<![\\p{L}\\p{M}])(?:rs\\.?|inr\\.?)(?![\\p{L}\\p{M}]))\\s*[:\\-]?\\s*[0-9,]+(?:\\.[0-9]{1,2})?(?:\\s*(?:lakh|lakhs|lac|cr|crore))?|(?:up\\s*to|upto)?\\s*(?:₹|(?<![\\p{L}\\p{M}])(?:rs\\.?|inr\\.?)(?![\\p{L}\\p{M}]))\\s*[:\\-]?\\s*[0-9,]+(?:\\.[0-9]{1,2})?(?:\\s*(?:lakh|lakhs|lac|cr|crore))?\\s*(?:pre[\\-\\s]?approved|instant|personal|home|business|top[\\-\\s]?up)?\\s*(?:loan|credit\\s+limit)\\b)",
        Pattern.CASE_INSENSITIVE
    )

    private val prefixAmountPattern = Pattern.compile(
        "(?:₹|(?<![\\p{L}\\p{M}])(?:Rs\\.?|INR\\.?|रुपये|रुपए|रु\\.?)(?![\\p{L}\\p{M}]))\\s*[:\\-+]?\\s*([0-9,]+(?:\\.[0-9]{1,2})?)",
        Pattern.CASE_INSENSITIVE
    )
    private val singularReAmountPattern = Pattern.compile(
        "(?<![\\p{L}\\p{M}])Re\\.?\\s*\\+?\\s*([01](?:\\.[0-9]{1,2})?)(?:/-|(?![0-9\\-:]|\\.[0-9]))",
        Pattern.CASE_INSENSITIVE
    )
    private val suffixAmountPattern = Pattern.compile(
        "(?<![0-9./\\-:])([0-9,]+(?:\\.[0-9]{1,2})?)\\s*(?:/-)?\\s*(?:₹|(?:Rs\\.?|INR\\.?|रुपये|रुपए|रु\\.?)(?![\\p{L}\\p{M}]))",
        Pattern.CASE_INSENSITIVE
    )
    private val fallbackVerbAmountPattern = Pattern.compile(
        "\\b(?:credited|debited|deducted|received|paid|sent)\\s+(?:by|with|of)\\s+\\+?\\s*([0-9,]+(?:\\.[0-9]{1,2})?)(?:/-|(?![\\-/:0-9\\p{L}]))",
        Pattern.CASE_INSENSITIVE
    )
    private val fallbackBeforeVerbAmountPattern = Pattern.compile(
        "(?<![0-9./\\-:\\p{L}*])([0-9,]+(?:\\.[0-9]{1,2})?)(?:/-)?\\s+(?:(?:has\\s+been|is|was)\\s+)?(?:credited|debited|deducted|received)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val accountLabelBeforeNumRegex = Regex(
        "(?:a/c|acct\\.?|account|\\bac|card|wallet|cheque|chq\\.?|txn\\.?|upi|imps|neft|rtgs|order|invoice|bill|no\\.?|number|ending(?:\\s+(?:with|in))?|x{1,6}|\\*+|id|ref|utr|on|dated|jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\\s*[:\\-#/]?\\s*$",
        RegexOption.IGNORE_CASE
    )

    private val utrPattern = Pattern.compile(
        "(?:utr(?:\\s*(?:no\\.?|number|id))?|ref(?:erence)?\\.?\\s*(?:no\\.?|number|id)?\\s*(?:is)?|rrn|(?:upi|imps)(?:/(?:cr|dr|p2p|p2m|p2a))?|(?:txn\\.?|transaction)\\s*(?:id|no\\.?|number))\\s*[:#/\\-]?\\s*([0-9]{12})\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val utrHdfcDashPattern = Pattern.compile(
        "\\bupi-[^\\n]{2,60}?-([0-9]{12})\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val incomingToYouPattern = Pattern.compile(
        "\\b(?:paid|sent|transferred|payment\\s+of)\\b.{0,35}?\\bto\\s+(?:you|your\\s+(?:a/c|acct\\.?|account|bank|upi|\\bac\\b|wallet|paytm|phonepe|gpay|bharatpe|merchant|shop|store|counter|qr))\\b",
        Pattern.CASE_INSENSITIVE or Pattern.DOTALL
    )
    private val directReceivedAmountPattern = Pattern.compile(
        "\\b(?:you\\s+(?:have\\s+)?)?received\\s+(?:₹|rs\\.?|re\\.?|inr\\.?|[0-9])",
        Pattern.CASE_INSENSITIVE
    )
    private val youOutgoingPattern = Pattern.compile(
        "\\byou\\s+(?:have\\s+)?(?:paid|sent|transferred)\\b|\\bpaid\\s+by\\s+(?:you|upi|card|wallet|netbanking|neft|imps|rtgs)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val receivedByOtherPattern = Pattern.compile(
        "\\breceived\\s+by\\s+(?!you\\b|your\\b)[\\p{L}\\p{M}]",
        Pattern.CASE_INSENSITIVE
    )
    private val entityReceivedAmountPattern = Pattern.compile(
        "^([\\p{L}\\p{M}][\\p{L}\\p{M} .&'/]{1,32}?)\\s+(?:has\\s+)?received\\s+(?:₹|rs\\.?|re\\.?|inr\\.?)\\s*\\+?\\s*[0-9]",
        Pattern.CASE_INSENSITIVE or Pattern.MULTILINE
    )
    private val selfAccountSubjectTokens = setOf(
        "you", "your", "my", "our", "payment", "money", "amount", "cash", "upi",
        "imps", "neft", "rtgs", "account", "a/c", "acct", "ac", "wallet", "bank",
        "savings", "saving", "current", "salary", "primary", "linked", "alert",
        "credit", "dear", "customer", "user", "hi", "hello", "store", "shop",
        "counter", "merchant", "business", "phonepe", "gpay", "google", "paytm",
        "bharatpe", "postpe", "bhim", "supermoney", "cred", "mobikwik", "freecharge",
        "fampay", "slice", "airtel", "jio", "sbi", "yono", "hdfc", "icici", "axis",
        "kotak", "pnb", "bob", "canara", "union", "idfc", "indusind", "federal",
        "amazon", "navi"
    )
    private val spentDebitPattern = Pattern.compile("\\bspent\\b", Pattern.CASE_INSENSITIVE)
    private val fromYourAccountPattern = Pattern.compile(
        "\\bfrom\\s+your\\s+(?:a/c|acct\\.?|account|\\bac\\b|bank|card|wallet)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val outgoingBeneficiaryCreditPattern = Pattern.compile(
        "\\b(?:credited|transferred|sent)\\s+to\\s+(?:beneficiary|receiver|recipient|payee|merchant)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val explicitAccountCreditPattern = Pattern.compile(
        "\\bcredited\\s+(?:to|in|into)\\s+(?:your\\s+)?(?:[A-Za-z]+\\s+){0,3}(?:a/c|acct\\.?|account|\\bac\\b|bank)|\\bcredited\\s+(?:by|with|for)\\s+(?:₹|rs\\.?|re\\.?|inr\\.?|[0-9])",
        Pattern.CASE_INSENSITIVE
    )
    private val merchantPaidToPattern = Pattern.compile(
        "\\bpaid\\b.{0,55}?\\bto\\b",
        Pattern.CASE_INSENSITIVE or Pattern.DOTALL
    )
    private val outgoingToBankPattern = Pattern.compile(
        "\\bto\\s+(?:[a-z]+\\s+){0,2}(?:bank|a/c|acct\\.?|account)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val paidSentToPattern = Pattern.compile(
        "\\b(?:paid|sent|transferred|payment\\s+of)\\b.{0,75}?\\bto\\b",
        Pattern.CASE_INSENSITIVE or Pattern.DOTALL
    )
    private val billPaymentReceivedPattern = Pattern.compile(
        "\\bwe(?:'ve|\\s+have)?\\s+received\\b|received\\s+your\\s+payment|payment\\s+(?:of\\s+.{1,30}?\\s+)?received\\s+(?:.{0,30}?\\s+)?(?:towards|against|for\\s+your\\s+(?:credit\\s+card|bill|loan|emi|policy))|received\\s+(?:.{0,25}?\\s+)?towards\\s+your|(?:credited|deposited|paid|sent|transferred)\\s+(?:.{0,30}?\\s+)?(?:to|in|into)\\s+(?:your\\s+)?(?:[a-z]+\\s+){0,3}credit\\s+card",
        Pattern.CASE_INSENSITIVE or Pattern.DOTALL
    )
    private val utilityBillPaymentPattern = Pattern.compile(
        "\\b(?:electricity|water|gas|mobile|prepaid|postpaid|broadband|dth|fastag|insurance|loan|emi)\\s+(?:bill\\s+)?(?:payment|recharge)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val nounCreditPattern = Pattern.compile(
        "\\b(?:has\\s+a\\s+credit|credit\\s+(?:by|of))\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val nounDebitPattern = Pattern.compile(
        "\\b(?:has\\s+a\\s+debit|debit\\s+(?:by|of))\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val hindiCreditWordPattern = Pattern.compile(
        "(?<![\\p{L}\\p{M}])(?:प्राप्त|आए|जमा|क्रेडिट|मिले|मिला)(?![\\p{L}\\p{M}])"
    )
    private val hindiDebitWordPattern = Pattern.compile(
        "(?<![\\p{L}\\p{M}])(?:कटे|काटे|डेबिट|निकाले|निकासी)(?![\\p{L}\\p{M}])"
    )
    private val hindiCreditPattern = Pattern.compile(
        "आपको.{0,30}(?:भेजे|दिए|भुगतान\\s*किया|पे\\s*किए|पेमेंट\\s*किया)"
    )
    private val hindiMerchantCreditPattern = Pattern.compile(
        "ने.{0,30}(?:भुगतान\\s*किया|पेमेंट\\s*किया|पे\\s*किए)"
    )
    private val hindiDebitPattern = Pattern.compile(
        "आपने.{0,30}(?:भेजे|दिए|भुगतान\\s*किया|पे\\s*किए|पेमेंट\\s*किया)"
    )
    private val hindiOutgoingDebitPattern = Pattern.compile(
        "(?:खाते|अकाउंट)\\s*से.{0,35}(?:ट्रांसफर|भुगतान\\s*किया|पेमेंट\\s*किया|भेजे\\s*गए)|(?<!आप)को\\s*(?:₹|rs\\.?|re\\.?|inr\\.?|रुपये|रुपए|रु\\.?)?\\s*[0-9,]+(?:\\.[0-9]{1,2})?.{0,15}भेजे\\s*गए",
        Pattern.CASE_INSENSITIVE
    )

    private val upiRefStripPattern = Pattern.compile(
        "(?:upi|imps)[/\\-](?:cr|dr|p2p|p2m|p2a)[/\\-]\\S*",
        Pattern.CASE_INSENSITIVE
    )
    private val doctorTitleStripPattern = Pattern.compile("\\bdr\\.\\s+[a-z]", Pattern.CASE_INSENSITIVE)
    private val creditShortPattern = Pattern.compile("\\bcr\\.?\\b", Pattern.CASE_INSENSITIVE)
    private val debitShortPattern = Pattern.compile("\\bdr\\.?\\b", Pattern.CASE_INSENSITIVE)

    private val strongConfirmedPaymentPattern = Pattern.compile(
        "\\b(paid\\s+you|sent\\s+you|paid\\s+by|received\\s+from|payment\\s+received|money\\s+received|received\\s+(?:a\\s+)?payment|has\\s+a\\s+credit|credit\\s+(?:by|of)|has\\s+a\\s+debit|debit\\s+(?:by|of)|credited\\s+(?:to|by|with|in|on|for)|debited\\s+(?:from|by|with|in|on|for)|deducted\\s+from)\\b|(?:credited|debited|deducted|received)\\s*(?:₹|rs\\.?|re\\.?|inr\\.?)|प्राप्त\\s*हुए|प्राप्त\\s*हुआ|खाते\\s*में\\s*आए|खाते\\s*में\\s*जमा|क्रेडिट\\s*हुए|क्रेडिट\\s*हुआ|(?<![\\p{L}\\p{M}])(?:मिले|मिला)(?![\\p{L}\\p{M}])|आपको.{0,30}(?:भेजे|दिए|भुगतान\\s*किया|पे\\s*किए|पेमेंट\\s*किया)|आपने.{0,30}(?:भेजे|दिए|भुगतान\\s*किया|पे\\s*किए|पेमेंट\\s*किया)|ने.{0,30}(?:भुगतान\\s*किया|पेमेंट\\s*किया)",
        Pattern.CASE_INSENSITIVE
    )
    private val hardBlockedEnglishPattern = Pattern.compile(
        "\\b(otp|one\\s+time\\s+password|mandate|auto[\\-\\s]?pay|failed|declined|unsuccessful|cancelled|canceled|rejected|expired|reversed|not\\s+credited|not\\s+received|not\\s+processed|could\\s+not|unable\\s+to|will\\s+be\\s+credited|will\\s+be\\s+debited|scheduled\\s+to\\s+be|for\\s+clearing|under\\s+clearing|auto[\\-\\s]?debit\\s+(?:scheduled|set|alert)|bill\\s+due|payment\\s+due|emi\\s+due|statement\\s+generated|order\\s+delivered|package\\s+delivered|shipment|out\\s+for\\s+delivery|recharge\\s+successful|collect\\s+request|payment\\s+request|money\\s+request|approve\\s+request|accept\\s+request|settlement|payout)\\b|\\b(?:as|towards|for)\\s+(?:a\\s+|your\\s+)?(?:cashback|reward|rewards|bonus|coupon|discount|gift\\s*card|scratch\\s*card|supercoins?|coins|points|referral\\s+bonus|joining\\s+bonus|welcome\\s+bonus|promotional\\s+credit)\\b|\\bsettled\\s+(?:to|in|into)\\b|\\bcredited\\s+(?:instantly|in\\s+[0-9]+\\s*(?:mins?|minutes?|secs?|seconds?))|\\b(?:sent\\s+(?:you\\s+)?a\\s+request|has\\s+requested|request(?:ed|ing)?\\s+(?:you\\s+)?(?:(?:for|of)\\s+)?(?:₹|rs\\.?|re\\.?|inr\\.?|money|payment|[0-9])|request\\s+from\\b|collect\\s+(?:₹|rs\\.?|re\\.?|inr\\.?|money|payment))|(?:₹|rs\\.?|re\\.?|inr\\.?)\\s*[0-9,]+(?:\\.[0-9]{1,2})?\\s+(?:has\\s+been\\s+|is\\s+)?requested\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val softPromoEnglishPattern = Pattern.compile(
        "\\b(cashback|voucher|coupon|offer|offers|discount|win|won|bonus|reward|rewards|loan|pending|congratulations|pre[\\-\\s]?approved|eligible\\s+for|apply\\s+now|claim\\s+now|supercoins?|gift\\s*card|scratch\\s*card)\\b|\\b(?:increase|upgrade|enhance|higher)\\s+(?:your\\s+)?credit\\s+limit\\b|\\bcredit\\s+limit\\s+(?:increase|increased|enhanced|upgraded|offer)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val softPromoHindiWords = listOf("कैशबैक", "रिवॉर्ड", "बोनस", "वाउचर", "कूपन", "डिस्काउंट", "ऑफर", "इनाम", "बधाई", "लोन", "स्क्रैच कार्ड")
    private val multiPurposeStrongUpiPattern = Pattern.compile(
        "\\b(paid\\s+you|sent\\s+you|received\\s+from|amazon\\s+pay\\s+upi|upi\\s+payment\\s+received|credited\\s+to\\s+your)\\b|प्राप्त\\s*हुए|आपको.{0,25}(?:भेजे|दिए)",
        Pattern.CASE_INSENSITIVE
    )
    private val multiPurposeNonPaymentPattern = Pattern.compile(
        "\\b(order|delivered|delivery|package|shipment|arriving|dispatch|recharge|plan|pack|data|validity|bill\\s+due|broadband|dth|fiber)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val multiPurposePaymentContextPattern = Pattern.compile(
        "\\b(upi|paid\\s+you|sent\\s+you|paid\\s+by|credited|debited|deducted|received\\s+from|payment\\s+received|money\\s+received|amazon\\s+pay\\s+upi)\\b|प्राप्त\\s*हुए|(?<![\\p{L}\\p{M}])मिले(?![\\p{L}\\p{M}])|आपको.{0,25}(?:भेजे|दिए)",
        Pattern.CASE_INSENSITIVE
    )
    private val hardBlockedHindiWords = listOf(
        "असफल", "अनुरोध", "रिक्वेस्ट", "मांगे", "माँगे", "मांग रहा", "माँग रहा",
        "ओटीपी", "रद्द", "अस्वीकृत", "नहीं हुए", "बकाया", "देय", "प्री-अप्रूव्ड",
        "सेटलमेंट", "सेटल हो गए", "आएगा", "आएंगे", "मिलेगा", "मिलेंगे", "कटेगा", "कटेंगे",
        "जमा होंगे", "जमा किए जाएंगे", "काटे जाएंगे", "क्लियरिंग"
    )

    private val hindiLeadingBoilerplateRegex = Regex(
        "^(?:(?:आपके|हमारे)\\s*(?:बैंक\\s*)?(?:खाते|अकाउंट)\\s*में\\s+|आपको\\s+)"
    )
    private val payerBeforePattern = Pattern.compile(
        "^([\\p{L}\\p{M}][\\p{L}\\p{M} .&']{1,28}?)\\s*(?::\\s*(?:(?:has\\s+)?(?:paid|sent)\\s+(?:you|(?:₹|Rs\\.?|Re\\.?|INR\\.?)\\s*[0-9,]+(?:\\.[0-9]{1,2})?(?:\\s+to\\s+you)?)|received\\s+(?:₹|Rs\\.?|Re\\.?|INR\\.?)\\s*[0-9,]+|(?:₹|Rs\\.?|Re\\.?|INR\\.?)\\s*[0-9,]+|आपको\\s+(?:₹|Rs\\.?|Re\\.?|INR\\.?)?\\s*[0-9,]+|ने\\s+(?:आपको|(?:₹|Rs\\.?|Re\\.?|INR\\.?)?\\s*[0-9,]+))|\\s+(?:(?:has\\s+)?(?:paid|sent)\\s+(?:you|(?:₹|Rs\\.?|Re\\.?|INR\\.?)\\s*[0-9,]+(?:\\.[0-9]{1,2})?(?:\\s+to\\s+you)?)|ने\\s+(?:आपको|(?:₹|Rs\\.?|Re\\.?|INR\\.?)?\\s*[0-9,]+)|से(?:\\s|$)))",
        Pattern.CASE_INSENSITIVE
    )
    private val payerAfterPattern = Pattern.compile(
        "(?:received\\s+from|paid\\s+by|(?:(?:from|by|to|via)\\s+)?(?:(?:linked\\s+)?vpa|upi\\s+id)|from)(?:\\s*[:\\-]\\s*|\\s+)(?:m/s\\.?\\s+)?([\\p{L}\\p{M}][\\p{L}\\p{M}0-9 ._&']{1,32}?)(?:\\s+(?:to|on|via|for|in|at|by|with|into|ref|refno|utr|rrn|txn|txnid|upi|a/c|acct|account|using|thru|through|if|call|bal|avl)\\b|(?<=[\\p{L}]{2})\\.(?=\\s|$)|[,()\\[\\]\\-/@|\\u2022\\n]|$)",
        Pattern.CASE_INSENSITIVE
    )
    private val payerUpiPathPattern = Pattern.compile(
        "(?:upi|imps)/(?:(?:p2p|p2m|p2a|cr)/)?[0-9]{12}/(?:m/s\\.?\\s+)?([\\p{L}\\p{M}][\\p{L}\\p{M} ._&']{1,28}?)(?:(?<=[\\p{L}]{2})\\.(?=\\s|$)|[,/\\-|\\u2022\\n]|$)",
        Pattern.CASE_INSENSITIVE
    )
    private val payerHdfcDashPattern = Pattern.compile(
        "\\bupi-([\\p{L}\\p{M}][\\p{L}\\p{M}0-9 .&']{1,26}?)-",
        Pattern.CASE_INSENSITIVE
    )
    private val payerIciciPattern = Pattern.compile(
        ";\\s*(?:m/s\\.?\\s+)?([\\p{L}\\p{M}][\\p{L}\\p{M} .&']{1,26}?)\\s+credited\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val payerSbiCreditTrfPattern = Pattern.compile(
        "\\btrf\\s+(?:from|to)\\s+(?:m/s\\.?\\s+)?([\\p{L}\\p{M}][\\p{L}\\p{M} .&']{1,26}?)\\s+(?:refno|ref|utr|rrn)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val payerPrefixStripRegex = Regex(
        "^(?:linked\\s+vpa|linked|upi\\s+id|vpa|upi|id|imps|neft|rtgs|mmt|a/c|acct|account|mr|mrs|ms|shri)\\s*[:/\\-.]?\\s*",
        RegexOption.IGNORE_CASE
    )
    private val cleanNamePattern = Pattern.compile("^[\\p{L}\\p{M}][\\p{L}\\p{M} .&']{1,28}$")
    private val nonNameTokenSet = setOf(
        "payment", "received", "money", "credited", "debited", "deducted", "successful",
        "credit", "debit", "transaction", "transfer", "balance", "alert", "upi", "bank",
        "account", "amount", "amt", "total", "rupees", "info", "note", "remark", "remarks",
        "status", "summary", "notification", "business", "merchant", "mobile", "pay",
        "ref", "refno", "reference", "utr", "rrn", "txn", "txnid", "no", "number", "lite",
        "mode", "app", "google", "phonepe", "paytm", "gpay", "bharatpe", "postpe", "bhim",
        "amazon", "cred", "navi", "supermoney", "mobikwik", "freecharge", "fampay", "slice",
        "airtel", "jio", "sbi", "yono", "hdfc", "icici", "imobile", "axis", "kotak",
        "mahindra", "bob", "pnb", "canara", "union", "idfc", "indusind", "federal",
        "baroda", "paid", "sent", "failed", "request",
        "पेमेंट", "सफल", "प्राप्त", "बैलेंस", "खाते", "अकाउंट", "आपके", "राशि", "रकम"
    )
    private val noisePayers = setOf(
        "your", "you", "upi", "vpa", "id", "imps", "neft", "rtgs", "cr", "dr",
        "p2p", "p2m", "p2a", "rev", "reversal", "refund", "txn", "txnid", "ref", "refno",
        "reference", "utr", "rrn", "no", "number", "lite", "mode", "app", "pos", "atm",
        "ecs", "ach", "emi", "fee", "gst", "int", "sbi", "hdfc", "icici", "axis",
        "kotak", "pnb", "bob", "canara", "union", "idfc", "yes", "indusind", "federal",
        "phonepe", "gpay", "paytm", "bharatpe", "bhim", "cred", "navi", "amazon",
        "flipkart", "linked", "branch", "wallet", "merchant", "other", "user", "self",
        "bank", "account", "a/c", "acct", "customer", "money received",
        "payment received", "payment successful", "पेमेंट प्राप्त", "पैसे प्राप्त",
        "भुगतान प्राप्त", "आपके अकाउंट", "खाते", "आपको"
    )

    fun runBackground(block: () -> Unit) = ioExecutor.execute(block)
    fun postMain(block: () -> Unit) { mainHandler.post(block) }

    fun normalizeMessageText(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                in '\u0966'..'\u096F' -> sb.append(('0'.code + (ch.code - '\u0966'.code)).toChar())
                '\u00A0', '\u202F', '\u2007', '\u2009' -> sb.append(' ')
                '\u200B', '\uFEFF' -> {}
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun stripBalanceSection(msg: String): String {
        val norm = normalizeMessageText(msg)
        val pass1 = balanceStripPattern.matcher(norm).replaceAll(" ")
        return balanceBeforeStripPattern.matcher(pass1).replaceAll(" ")
    }

    private fun stripPromoAndLoanClauses(msg: String): String {
        val pass1 = promoClausePattern.matcher(msg).replaceAll(" ")
        return loanOfferClausePattern.matcher(pass1).replaceAll(" ")
    }

    private fun isOtherEntityReceived(cleaned: String): Boolean {
        val m = entityReceivedAmountPattern.matcher(cleaned)
        while (m.find()) {
            val subject = m.group(1)?.trim()?.lowercase(Locale.ROOT) ?: continue
            val tokens = subject.split(Regex("[\\s.,&']+")).filter { it.isNotBlank() }
            if (tokens.isNotEmpty() && tokens.none { it in selfAccountSubjectTokens }) {
                return true
            }
        }
        return false
    }

    fun extractUtr(msg: String): String? {
        val norm = normalizeMessageText(msg)
        for (p in listOf(utrPattern, utrHdfcDashPattern)) {
            val m = p.matcher(norm)
            if (m.find()) return m.group(1)
        }
        return null
    }

    fun isBlockedMessage(msg: String): Boolean {
        val norm = normalizeMessageText(msg)
        val pass1 = otpDisclaimerStripPattern.matcher(norm).replaceAll(" ")
        val withoutOtpDisclaimer = hindiOtpDisclaimerStripPattern.matcher(pass1).replaceAll(" ")

        val hasPromoOrLoan = promoClausePattern.matcher(withoutOtpDisclaimer).find() ||
            loanOfferClausePattern.matcher(withoutOtpDisclaimer).find()
        val cleanForPaymentCheck = if (hasPromoOrLoan) {
            stripPromoAndLoanClauses(withoutOtpDisclaimer)
        } else {
            withoutOtpDisclaimer
        }
        if (hasPromoOrLoan && extractAmount(cleanForPaymentCheck) == null) return true

        if (hardBlockedEnglishPattern.matcher(cleanForPaymentCheck).find()) return true
        if (hardBlockedHindiWords.any { cleanForPaymentCheck.contains(it) }) return true

        val hasSoftPromo = softPromoEnglishPattern.matcher(withoutOtpDisclaimer).find() ||
            softPromoHindiWords.any { withoutOtpDisclaimer.contains(it) }
        if (hasSoftPromo && !strongConfirmedPaymentPattern.matcher(cleanForPaymentCheck).find()) {
            return true
        }
        return false
    }

    fun isValidMultiPurposeAppPayment(msg: String): Boolean {
        val norm = normalizeMessageText(msg)
        if (multiPurposeStrongUpiPattern.matcher(norm).find()) return true
        if (multiPurposeNonPaymentPattern.matcher(norm).find()) return false
        return multiPurposePaymentContextPattern.matcher(norm).find()
    }

    fun isValidBankSender(sender: String?): Boolean {
        if (sender.isNullOrBlank()) return false
        val trimmed = sender.trim()
        val upper = trimmed.uppercase(Locale.ROOT)
        if (upper.endsWith("-P")) return false
        val digitsOnly = trimmed.filter { it.isDigit() }
        if (digitsOnly.length >= 10) return false
        if (trimmed.contains("-")) {
            val parts = upper.split("-").filter { it.isNotBlank() }
            val entityPart = if (parts.size >= 2 && parts[0].length == 2) parts[1] else parts.firstOrNull() ?: ""
            return entityPart.count { it in 'A'..'Z' } >= 2
        }
        val letters = upper.count { it in 'A'..'Z' }
        if (letters >= 2) return true
        return !trimmed.startsWith("+") && digitsOnly.length in 5..6
    }

    fun detectPaymentType(msg: String, isMerchantApp: Boolean = false, shopName: String = ""): PaymentType {
        val noPromo = stripPromoAndLoanClauses(normalizeMessageText(msg))
        val cleaned = stripBalanceSection(noPromo).trim()
        val lower = cleaned.lowercase(Locale.ROOT)

        if (billPaymentReceivedPattern.matcher(cleaned).find()) return PaymentType.DEBIT
        if (outgoingBeneficiaryCreditPattern.matcher(cleaned).find()) return PaymentType.DEBIT

        val shopLower = shopName.trim().lowercase(Locale.ROOT)
        val isOwnShopCredit = shopLower.length >= 3 && !youOutgoingPattern.matcher(cleaned).find() && (
            lower.contains("to $shopLower") ||
                lower.contains("received by $shopLower") ||
                lower.contains("$shopLower received")
            )

        if (lower.contains("paid you") || lower.contains("sent you") ||
            lower.contains("received from") || lower.contains("has paid you") ||
            lower.contains("प्राप्त हुए") || lower.contains("प्राप्त हुआ") ||
            lower.contains("खाते में आए") || lower.contains("खाते में जमा") ||
            hindiCreditPattern.matcher(cleaned).find() ||
            isOwnShopCredit
        ) return PaymentType.CREDIT

        val hasExplicitCreditToSelf = explicitAccountCreditPattern.matcher(cleaned).find()
        val isOtherPartyReceived = receivedByOtherPattern.matcher(cleaned).find() ||
            (!isMerchantApp && isOtherEntityReceived(cleaned))

        if (lower.contains("debited") || lower.contains("deducted") ||
            lower.contains("withdrawn") || lower.contains("purchase of") ||
            spentDebitPattern.matcher(cleaned).find() ||
            isOtherPartyReceived ||
            hindiDebitWordPattern.matcher(cleaned).find() ||
            nounDebitPattern.matcher(cleaned).find() ||
            youOutgoingPattern.matcher(cleaned).find() ||
            hindiDebitPattern.matcher(cleaned).find() ||
            hindiOutgoingDebitPattern.matcher(cleaned).find() ||
            (!hasExplicitCreditToSelf && fromYourAccountPattern.matcher(cleaned).find())
        ) return PaymentType.DEBIT

        if (incomingToYouPattern.matcher(cleaned).find()) return PaymentType.CREDIT

        if (lower.contains("payment received") || lower.contains("money received") ||
            directReceivedAmountPattern.matcher(cleaned).find()
        ) return PaymentType.CREDIT

        if (!hasExplicitCreditToSelf && utilityBillPaymentPattern.matcher(cleaned).find()) {
            return PaymentType.DEBIT
        }

        if (paidSentToPattern.matcher(cleaned).find()) {
            if (isMerchantApp &&
                merchantPaidToPattern.matcher(cleaned).find() &&
                !outgoingToBankPattern.matcher(cleaned).find()
            ) return PaymentType.CREDIT
            if (!hasExplicitCreditToSelf) return PaymentType.DEBIT
        }

        if (lower.contains("credited") || lower.contains("deposited") ||
            lower.contains("paid by") ||
            hindiCreditWordPattern.matcher(cleaned).find() ||
            nounCreditPattern.matcher(cleaned).find() ||
            hindiMerchantCreditPattern.matcher(cleaned).find()
        ) return PaymentType.CREDIT

        if (lower.contains("received")) return PaymentType.CREDIT

        val stripped = doctorTitleStripPattern.matcher(upiRefStripPattern.matcher(cleaned).replaceAll(" ")).replaceAll(" ")
        if (debitShortPattern.matcher(stripped).find()) return PaymentType.DEBIT
        if (creditShortPattern.matcher(stripped).find()) return PaymentType.CREDIT
        return PaymentType.NONE
    }

    fun extractAmount(message: String): String? {
        val noPromo = stripPromoAndLoanClauses(normalizeMessageText(message))
        val cleanedMsg = stripBalanceSection(noPromo)

        var bestStart = Int.MAX_VALUE
        var bestAmount: String? = null
        for (p in listOf(prefixAmountPattern, singularReAmountPattern, suffixAmountPattern)) {
            val m = p.matcher(cleanedMsg)
            while (m.find()) {
                val pos = m.start()
                if (pos >= bestStart) break
                val raw = m.group(1) ?: continue
                val normalized = normalizeAmount(raw)
                val num = normalized.toDoubleOrNull() ?: continue
                if (num > 0.0 && num <= 10_000_000.0) {
                    bestStart = pos
                    bestAmount = normalized
                    break
                }
            }
        }
        if (bestAmount != null) return bestAmount

        val mVerb = fallbackVerbAmountPattern.matcher(cleanedMsg)
        while (mVerb.find()) {
            val raw = mVerb.group(1) ?: continue
            val normalized = normalizeAmount(raw)
            val num = normalized.toDoubleOrNull() ?: continue
            if (num > 0.0 && num <= 10_000_000.0) return normalized
        }

        val mBefore = fallbackBeforeVerbAmountPattern.matcher(cleanedMsg)
        while (mBefore.find()) {
            val startIdx = mBefore.start(1)
            val prefixWindow = cleanedMsg.substring(maxOf(0, startIdx - 22), startIdx)
            if (accountLabelBeforeNumRegex.containsMatchIn(prefixWindow)) continue
            val raw = mBefore.group(1) ?: continue
            val normalized = normalizeAmount(raw)
            val num = normalized.toDoubleOrNull() ?: continue
            if (num > 0.0 && num <= 10_000_000.0) return normalized
        }
        return null
    }

    private fun hasNonNameToken(lowerName: String): Boolean {
        val tokens = lowerName.split(" ").filter { it.isNotBlank() }
        return tokens.any { it in nonNameTokenSet }
    }

    private fun sanitizeCandidateName(rawCandidate: String): String? {
        if (rawCandidate.trim().lowercase(Locale.ROOT) in noisePayers) return null

        var cleaned = rawCandidate
            .replace(".", " ")
            .replace("_", " ")
            .replace(Regex("[0-9]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim('&', '\'', ' ')

        repeat(2) {
            cleaned = cleaned.replace(payerPrefixStripRegex, "").trim('&', '\'', ' ')
        }

        cleaned = cleaned
            .split(" ")
            .filter { it.isNotBlank() }
            .take(3)
            .joinToString(" ")
            .trim('&', '\'', ' ')

        val lower = cleaned.lowercase(Locale.ROOT)
        if (cleaned.length < 2 || lower in noisePayers || hasNonNameToken(lower)) return null
        return cleaned
    }

    private fun extractPayerFromChunk(chunk: String): String? {
        val trimmed = normalizeMessageText(chunk).trim().replace(hindiLeadingBoilerplateRegex, "").trim()
        if (trimmed.isEmpty()) return null
        val patterns = listOf(
            payerBeforePattern,
            payerAfterPattern,
            payerUpiPathPattern,
            payerHdfcDashPattern,
            payerIciciPattern,
            payerSbiCreditTrfPattern
        )
        for (pattern in patterns) {
            val m = pattern.matcher(trimmed)
            while (m.find()) {
                val rawMatch = m.group(1)?.trim() ?: continue
                val valid = sanitizeCandidateName(rawMatch)
                if (valid != null) return valid
            }
        }
        return null
    }

    fun extractStandaloneCleanName(raw: String): String? {
        val candidate = normalizeMessageText(raw)
            .substringBefore("•")
            .substringBefore("|")
            .trim()
            .removeSuffix(" से")
            .removeSuffix(" ने")
            .trim()
        if (candidate.length < 2 || !cleanNamePattern.matcher(candidate).matches()) return null
        return sanitizeCandidateName(candidate)
    }

    fun extractPayerName(title: String, text: String, bigText: String = ""): String? {
        return extractPayerFromChunk(text)
            ?: extractPayerFromChunk(bigText)
            ?: extractPayerFromChunk(title)
            ?: extractStandaloneCleanName(title)
            ?: extractStandaloneCleanName(text)
    }

    fun normalizeAmount(raw: String): String {
        val cleaned = normalizeMessageText(raw).replace(",", "").trim()
        val num = cleaned.toDoubleOrNull() ?: return cleaned
        val paise = (num * 100.0).roundToLong()
        return if (paise % 100L == 0L) (paise / 100L).toString() else String.format(Locale.US, "%.2f", paise / 100.0)
    }

    fun getQuietStart(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("quiet_start", 22)

    fun getQuietEnd(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("quiet_end", 6)

    fun isQuietHours(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("quiet_enabled", false)) return false
        val startHour = getQuietStart(context)
        val endHour = getQuietEnd(context)
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return if (startHour <= endHour) hour in startHour until endHour else hour >= startHour || hour < endHour
    }

    fun isVoiceAlertEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", true)

    fun isCreditOnlyMode(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("credit_only", true)

    fun isAnnouncePayerEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("announce_payer", true)

    private fun hashPin(pin: String): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256").digest("kr_sb_v5:$pin".toByteArray(Charsets.UTF_8))
            digest.joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            pin
        }
    }

    fun isPinSet(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return !prefs.getString("app_pin_hash_v5", "").isNullOrEmpty() ||
            !prefs.getString("app_pin_hash", "").isNullOrEmpty() ||
            !prefs.getString("app_pin", "").isNullOrEmpty()
    }

    fun verifyPin(context: Context, input: String): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val v5Hash = prefs.getString("app_pin_hash_v5", "") ?: ""
        if (v5Hash.isNotEmpty()) return v5Hash == hashPin(input)
        val v4Hash = prefs.getString("app_pin_hash", "") ?: ""
        if (v4Hash.isNotEmpty()) {
            val legacyV4 = try {
                MessageDigest.getInstance("SHA-256").digest("kr_sb_v4:$input".toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
            } catch (_: Exception) { input }
            return v4Hash == legacyV4
        }
        val legacyPlain = prefs.getString("app_pin", "") ?: ""
        return legacyPlain.isNotEmpty() && legacyPlain == input
    }

    fun setPin(context: Context, pin: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("app_pin_hash_v5", hashPin(pin))
            .remove("app_pin_hash")
            .remove("app_pin")
            .apply()
    }

    fun clearPin(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("app_pin_hash_v5")
            .remove("app_pin_hash")
            .remove("app_pin")
            .apply()
    }

    fun getLastAnnouncement(context: Context): Pair<String, String>? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val primary = prefs.getString("last_spoken_primary", "") ?: ""
        if (primary.isBlank()) return null
        val fallback = prefs.getString("last_spoken_en", primary) ?: primary
        return Pair(primary, fallback)
    }

    fun setLastAnnouncement(context: Context, primary: String, englishFallback: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("last_spoken_primary", primary)
            .putString("last_spoken_en", englishFallback)
            .apply()
    }

    private fun csvEscape(raw: String): String {
        val trimmed = raw.replace("\n", " ").replace("\r", " ")
        val neutralized = if (trimmed.isNotEmpty() && trimmed[0] in charArrayOf('=', '+', '-', '@', '\t')) {
            "'$trimmed"
        } else trimmed
        return "\"${neutralized.replace("\"", "\"\"")}\""
    }

    private fun normalizeLegacyCsvRow(row: String): String {
        var commas = 0
        var inQuotes = false
        for (ch in row) {
            if (ch == '"') inQuotes = !inQuotes
            else if (ch == ',' && !inQuotes) commas++
        }
        return if (commas == 3) "$row,\"\"" else row
    }

    private fun runtimePrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(RUNTIME_PREFS, Context.MODE_PRIVATE)

    fun shouldSkipNotificationEvent(context: Context, sbnKey: String?, postTime: Long, contentFingerprint: Int): Boolean = synchronized(stateLock) {
        if (sbnKey.isNullOrBlank() || postTime <= 0L) return false
        val prefs = runtimePrefs(context)
        if (!notifEventsLoaded) {
            notifEventsLoaded = true
            val raw = prefs.getString("recent_notif_events", "") ?: ""
            if (raw.isNotBlank()) {
                raw.split("\n").filter { it.isNotBlank() }.forEach { recentNotifEvents.add(it) }
            }
        }
        val eventKey = "${sbnKey.replace("\n", "")}|$postTime|$contentFingerprint"
        if (recentNotifEvents.contains(eventKey)) return true
        recentNotifEvents.add(eventKey)
        while (recentNotifEvents.size > 30) {
            val first = recentNotifEvents.iterator().next()
            recentNotifEvents.remove(first)
        }
        prefs.edit().putString("recent_notif_events", recentNotifEvents.joinToString("\n")).apply()
        return false
    }

    private fun normalizeSnapshotLine(raw: String): String =
        raw.replace(Regex("[\\t\\r\\n]+"), " ").replace(Regex("\\s+"), " ").trim()

    private fun loadInboxSnapshotsLocked(prefs: SharedPreferences) {
        if (inboxSnapshotsLoaded) return
        inboxSnapshotsLoaded = true
        val raw = prefs.getString("inbox_snapshots_v1", "") ?: ""
        if (raw.isBlank()) return
        raw.split("\n").forEach { row ->
            val parts = row.split("\t")
            if (parts.size >= 2) {
                val key = parts[0]
                val lines = parts.drop(1).map { normalizeSnapshotLine(it) }.filter { it.isNotEmpty() }
                if (key.isNotBlank() && lines.isNotEmpty()) lastInboxLinesByKey[key] = lines
            }
        }
    }

    private fun persistInboxSnapshotsLocked(prefs: SharedPreferences) {
        val entries = lastInboxLinesByKey.entries.toList().takeLast(12)
        val serialized = entries.joinToString("\n") { (k, lines) ->
            val safeKey = normalizeSnapshotLine(k)
            val safeLines = lines.takeLast(8).map { normalizeSnapshotLine(it) }
            (listOf(safeKey) + safeLines).joinToString("\t")
        }
        prefs.edit().putString("inbox_snapshots_v1", serialized).apply()
    }

    fun clearInboxSnapshot(context: Context, sbnKey: String?) = synchronized(stateLock) {
        if (sbnKey.isNullOrBlank()) return@synchronized
        val prefs = runtimePrefs(context)
        loadInboxSnapshotsLocked(prefs)
        val key = normalizeSnapshotLine(sbnKey)
        if (lastInboxLinesByKey.remove(key) != null) {
            persistInboxSnapshotsLocked(prefs)
        }
    }

    fun seedInboxSnapshot(context: Context, sbnKey: String?, singleLine: String) = synchronized(stateLock) {
        val cleaned = normalizeSnapshotLine(singleLine)
        if (sbnKey.isNullOrBlank() || cleaned.isEmpty()) return@synchronized
        val prefs = runtimePrefs(context)
        loadInboxSnapshotsLocked(prefs)
        val key = normalizeSnapshotLine(sbnKey)
        lastInboxLinesByKey[key] = listOf(cleaned)
        if (lastInboxLinesByKey.size > 20) {
            val oldest = lastInboxLinesByKey.keys.iterator().next()
            lastInboxLinesByKey.remove(oldest)
        }
        persistInboxSnapshotsLocked(prefs)
    }

    internal fun extractNewMessagingLines(
        context: Context,
        sbnKey: String?,
        entries: List<MessagingLine>
    ): List<String> = synchronized(stateLock) {
        if (sbnKey.isNullOrBlank() || entries.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val prefs = runtimePrefs(context)
        loadInboxSnapshotsLocked(prefs)
        val key = normalizeSnapshotLine(sbnKey)
        val previous = lastInboxLinesByKey[key]

        val normalized = entries.mapNotNull { entry ->
            val cleanText = normalizeSnapshotLine(entry.text)
            if (cleanText.isEmpty()) null else MessagingLine(cleanText, entry.time)
        }
        if (normalized.isEmpty()) return emptyList()

        val currentTokens = normalized.map { e ->
            if (e.time > 0L) "${e.time}|${e.text}" else e.text
        }
        lastInboxLinesByKey[key] = currentTokens
        if (lastInboxLinesByKey.size > 20) {
            val oldest = lastInboxLinesByKey.keys.iterator().next()
            lastInboxLinesByKey.remove(oldest)
        }
        persistInboxSnapshotsLocked(prefs)

        if (previous == null) {
            return normalized
                .filter { it.time == 0L || (now - it.time) <= 120_000L }
                .takeLast(3)
                .map { it.text }
        }

        val prevSet = previous.toMutableList()
        val added = mutableListOf<String>()
        for (i in normalized.indices) {
            val token = currentTokens[i]
            val entry = normalized[i]
            val exactIdx = prevSet.indexOf(token)
            if (exactIdx >= 0) {
                prevSet.removeAt(exactIdx)
                continue
            }
            if (entry.time == 0L) {
                val plainIdx = prevSet.indexOfFirst { it.substringAfter("|") == entry.text }
                if (plainIdx >= 0) {
                    prevSet.removeAt(plainIdx)
                    continue
                }
            }
            if (entry.time == 0L || (now - entry.time) <= 600_000L) {
                added.add(entry.text)
            }
        }
        return added
    }

    fun extractNewInboxLines(
        context: Context,
        sbnKey: String?,
        textLines: Array<CharSequence>?
    ): List<String>? = synchronized(stateLock) {
        if (sbnKey.isNullOrBlank() || textLines.isNullOrEmpty()) return null
        val current = textLines.map { normalizeSnapshotLine(it.toString()) }.filter { it.isNotEmpty() }
        if (current.isEmpty()) return null

        val prefs = runtimePrefs(context)
        loadInboxSnapshotsLocked(prefs)
        val key = normalizeSnapshotLine(sbnKey)
        val previous = lastInboxLinesByKey[key]
        lastInboxLinesByKey[key] = current
        if (lastInboxLinesByKey.size > 20) {
            val oldest = lastInboxLinesByKey.keys.iterator().next()
            lastInboxLinesByKey.remove(oldest)
        }
        persistInboxSnapshotsLocked(prefs)

        if (previous == null) return null
        if (current == previous) return emptyList()

        if (previous.size >= 4 && current.size == previous.size) {
            if (previous.drop(1) == current.dropLast(1)) return listOf(current.last())
            if (previous.dropLast(1) == current.drop(1)) return listOf(current.first())
        }

        val remainingPrev = previous.toMutableList()
        val unmatchedIndices = mutableListOf<Int>()

        fun canonicalWords(s: String): String =
            normalizeMessageText(s).lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{M}0-9]+"), " ").trim()

        for (i in current.indices) {
            val line = current[i]
            val exactIdx = remainingPrev.indexOf(line)
            if (exactIdx >= 0) {
                remainingPrev.removeAt(exactIdx)
                continue
            }
            val canonLine = canonicalWords(line)
            val canonIdx = remainingPrev.indexOfFirst { canonicalWords(it) == canonLine }
            if (canonIdx >= 0) {
                remainingPrev.removeAt(canonIdx)
                continue
            }
            unmatchedIndices.add(i)
        }

        val added = mutableListOf<String>()
        for (i in unmatchedIndices) {
            val line = current[i]
            val lineAmt = extractAmount(line)
            val linePayer = extractPayerName("", line)?.lowercase(Locale.ROOT)
            val fuzzyIdx = remainingPrev.indexOfFirst { prev ->
                val prevPayer = extractPayerName("", prev)?.lowercase(Locale.ROOT)
                val payerConflict = linePayer != null && prevPayer != null && linePayer != prevPayer
                if (payerConflict) return@indexOfFirst false
                val containsMatch = line.contains(prev, ignoreCase = true) || prev.contains(line, ignoreCase = true)
                val sameAmtShortMatch = lineAmt != null && lineAmt == extractAmount(prev) && containsMatch
                (prev.length >= 6 && containsMatch) || sameAmtShortMatch
            }
            if (fuzzyIdx >= 0) {
                remainingPrev.removeAt(fuzzyIdx)
                continue
            }
            added.add(line)
        }
        return added
    }

    private fun persistDedupeLocked(prefs: SharedPreferences) {
        val serialized = recentDedupeList.takeLast(20).joinToString(";") { r ->
            val families = r.providerFamilies.joinToString(",")
            "${r.amount}|${if (r.isCredit) "C" else "D"}|$families|${r.timestamp}|${r.channelMask}|${r.utr ?: ""}|${r.payerKey ?: ""}"
        }
        prefs.edit().putString("recent_dedupe_v6", serialized).apply()
    }

    fun shouldSkipDuplicate(
        context: Context,
        amountStr: String,
        isCredit: Boolean,
        providerFamily: String,
        channelBit: Int,
        utr: String? = null,
        payer: String? = null
    ): Boolean = synchronized(stateLock) {
        val prefs = runtimePrefs(context)
        val now = System.currentTimeMillis()
        if (!dedupeLoaded) {
            dedupeLoaded = true
            val raw = prefs.getString("recent_dedupe_v6", "") ?: ""
            if (raw.isNotBlank()) {
                raw.split(";").forEach { entry ->
                    val p = entry.split("|")
                    if (p.size == 7) {
                        val ts = p[3].toLongOrNull() ?: 0L
                        val mask = p[4].toIntOrNull() ?: 0
                        val savedUtr = p[5].ifBlank { null }
                        val savedPayer = p[6].ifBlank { null }
                        val fams = p[2].split(",").filter { it.isNotBlank() }.toMutableSet()
                        if (now - ts < 120_000L && mask > 0 && fams.isNotEmpty()) {
                            recentDedupeList.add(DedupeRecord(p[0], p[1] == "C", fams, ts, mask, savedUtr, savedPayer))
                        }
                    }
                }
            }
        }

        recentDedupeList.removeAll { now - it.timestamp >= 120_000L }
        val cleanFamily = providerFamily.replace("|", "").replace(";", "").replace(",", "")
        val cleanUtr = utr?.takeIf { it.length == 12 }
        val cleanPayerKey = payer?.trim()?.lowercase(Locale.ROOT)
            ?.replace("|", "")?.replace(";", "")?.replace(",", "")
            ?.takeIf { it.length >= 2 }

        if (cleanUtr != null) {
            val utrMatch = recentDedupeList.firstOrNull { it.utr == cleanUtr && it.isCredit == isCredit }
            if (utrMatch != null) {
                utrMatch.channelMask = utrMatch.channelMask or channelBit
                utrMatch.providerFamilies.add(cleanFamily)
                persistDedupeLocked(prefs)
                return true
            }
        }

        val sameProviderDuplicate = recentDedupeList.any {
            val utrCompatible = it.utr == null || cleanUtr == null || it.utr == cleanUtr
            val payerCompatible = it.payerKey == null || cleanPayerKey == null || it.payerKey == cleanPayerKey
            utrCompatible && payerCompatible &&
                it.amount == amountStr && it.isCredit == isCredit &&
                cleanFamily in it.providerFamilies && (now - it.timestamp) < 6_000L
        }
        if (sameProviderDuplicate) return true

        val crossMatch = recentDedupeList.firstOrNull {
            val utrCompatible = it.utr == null || cleanUtr == null || it.utr == cleanUtr
            utrCompatible &&
                it.amount == amountStr && it.isCredit == isCredit &&
                (it.channelMask and channelBit) == 0 &&
                (now - it.timestamp) < 45_000L
        }
        if (crossMatch != null) {
            crossMatch.channelMask = crossMatch.channelMask or channelBit
            crossMatch.providerFamilies.add(cleanFamily)
            if (crossMatch.utr == null && cleanUtr != null) crossMatch.utr = cleanUtr
            if (crossMatch.payerKey == null && cleanPayerKey != null) crossMatch.payerKey = cleanPayerKey
            persistDedupeLocked(prefs)
            return true
        }

        recentDedupeList.add(
            DedupeRecord(amountStr, isCredit, mutableSetOf(cleanFamily), now, channelBit, cleanUtr, cleanPayerKey)
        )
        if (recentDedupeList.size > 20) recentDedupeList.removeAt(0)
        persistDedupeLocked(prefs)
        return false
    }

    private fun dateStringOffset(daysOffset: Int): String {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, daysOffset)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    }

    private fun ensureLedgerLoadedLocked(prefs: SharedPreferences, today: String) {
        if (ledgerLoaded) return
        ledgerLoaded = true
        cachedTodayDate = prefs.getString("today_date", "") ?: ""
        if (!prefs.contains("today_credit_paise") && cachedTodayDate == today) {
            val oldCredit = (prefs.getString("today_total", "0.00") ?: "0.00").toDoubleOrNull() ?: 0.0
            val oldDebit = (prefs.getString("today_debit", "0.00") ?: "0.00").toDoubleOrNull() ?: 0.0
            cachedCreditPaise = (oldCredit * 100.0).roundToLong()
            cachedDebitPaise = (oldDebit * 100.0).roundToLong()
        } else {
            cachedCreditPaise = prefs.getLong("today_credit_paise", 0L)
            cachedDebitPaise = prefs.getLong("today_debit_paise", 0L)
        }
        cachedCreditCount = prefs.getInt("today_credit_count", 0)
        cachedYesterdayDate = prefs.getString("yesterday_date", "") ?: ""
        cachedYesterdayPaise = prefs.getLong("yesterday_credit_paise", 0L)
        cachedHistory = prefs.getString("history", "") ?: ""
        cachedCsv = prefs.getString("csv_log", CSV_HEADER)?.ifBlank { CSV_HEADER } ?: CSV_HEADER
    }

    private fun rolloverLedgerCacheLocked(today: String, actualYesterday: String): Boolean {
        var changed = false
        if (cachedTodayDate.isNotBlank() && cachedTodayDate != today) {
            cachedYesterdayDate = actualYesterday
            cachedYesterdayPaise = if (cachedTodayDate == actualYesterday) cachedCreditPaise else 0L
            cachedTodayDate = today
            cachedCreditPaise = 0L
            cachedDebitPaise = 0L
            cachedCreditCount = 0
            changed = true
        } else {
            if (cachedTodayDate.isBlank()) {
                cachedTodayDate = today
                changed = true
            }
            if (cachedYesterdayDate.isNotBlank() && cachedYesterdayDate != actualYesterday) {
                cachedYesterdayDate = actualYesterday
                cachedYesterdayPaise = 0L
                changed = true
            }
        }
        return changed
    }

    private fun commitLedgerSnapshotIfCurrent(appCtx: Context, expectedGen: Long) {
        val snapToday: String
        val snapCredit: Long
        val snapDebit: Long
        val snapCount: Int
        val snapYestDate: String
        val snapYestPaise: Long
        val snapHistory: String
        val snapCsv: String

        synchronized(ledgerLock) {
            if (ledgerGen != expectedGen) return
            snapToday = cachedTodayDate
            snapCredit = cachedCreditPaise
            snapDebit = cachedDebitPaise
            snapCount = cachedCreditCount
            snapYestDate = cachedYesterdayDate
            snapYestPaise = cachedYesterdayPaise
            snapHistory = cachedHistory
            snapCsv = cachedCsv
        }

        try {
            appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("today_date", snapToday)
                .putLong("today_credit_paise", snapCredit)
                .putLong("today_debit_paise", snapDebit)
                .putInt("today_credit_count", snapCount)
                .putString("yesterday_date", snapYestDate)
                .putLong("yesterday_credit_paise", snapYestPaise)
                .putString("history", snapHistory)
                .putString("csv_log", snapCsv)
                .commit()
        } catch (_: Exception) {}
    }

    fun recordPaymentAsync(
        context: Context,
        amountStr: String,
        isCredit: Boolean,
        source: String,
        payer: String? = null,
        onSaved: (() -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        ioExecutor.execute {
            var myGen = -1L
            try {
                synchronized(ledgerLock) {
                    val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    val today = dateStringOffset(0)
                    val yesterday = dateStringOffset(-1)
                    ensureLedgerLoadedLocked(prefs, today)
                    rolloverLedgerCacheLocked(today, yesterday)

                    val amountVal = amountStr.toDoubleOrNull() ?: 0.0
                    val amountPaise = (amountVal * 100.0).roundToLong()
                    if (amountPaise <= 0L) return@synchronized

                    if (isCredit) {
                        cachedCreditPaise += amountPaise
                        cachedCreditCount++
                    } else {
                        cachedDebitPaise += amountPaise
                    }

                    val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                    val dateTimeLabel = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()).format(Date())
                    val sign = if (isCredit) "+" else "-"
                    val payerTag = if (!payer.isNullOrBlank()) " • $payer" else ""
                    val entry = "$dateTimeLabel | $sign₹$amountStr ($source)$payerTag"
                    cachedHistory = (entry + "\n" + cachedHistory).lines().filter { it.isNotBlank() }.take(50).joinToString("\n")

                    val csvRow = listOf(
                        csvEscape(nowStr),
                        csvEscape(if (isCredit) "CREDIT" else "DEBIT"),
                        csvEscape(amountStr),
                        csvEscape(source),
                        csvEscape(payer ?: "")
                    ).joinToString(",")

                    val existingRows = cachedCsv
                        .lines()
                        .filter { it.isNotBlank() && !it.startsWith("date_time,") }
                        .map { normalizeLegacyCsvRow(it) }
                    cachedCsv = (listOf(CSV_HEADER) + (existingRows + csvRow).takeLast(499)).joinToString("\n")
                    myGen = ++ledgerGen
                }

                if (myGen >= 0L) {
                    commitLedgerSnapshotIfCurrent(appCtx, myGen)
                    updateForegroundNotificationIfConnected(appCtx)
                    sendDashboardRefresh(appCtx)
                }
            } finally {
                onSaved?.let { cb -> mainHandler.post { try { cb() } catch (_: Exception) {} } }
            }
        }
    }

    fun sendDashboardRefresh(context: Context) {
        try {
            context.applicationContext.sendBroadcast(
                Intent(ACTION_PAYMENT_UPDATE).setPackage(context.packageName)
            )
        } catch (_: Exception) {}
    }

    fun getDashboardStats(context: Context): Array<String> {
        val appCtx = context.applicationContext
        var rolledGen = -1L
        val result = synchronized(ledgerLock) {
            val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val today = dateStringOffset(0)
            val yesterday = dateStringOffset(-1)
            ensureLedgerLoadedLocked(prefs, today)
            if (rolloverLedgerCacheLocked(today, yesterday)) {
                rolledGen = ++ledgerGen
            }
            val credit = String.format(Locale.US, "%.2f", cachedCreditPaise / 100.0)
            val debit = String.format(Locale.US, "%.2f", cachedDebitPaise / 100.0)
            val count = cachedCreditCount.toString()
            val yest = String.format(Locale.US, "%.2f", cachedYesterdayPaise / 100.0)
            arrayOf(credit, debit, count, yest)
        }
        if (rolledGen >= 0L) {
            ioExecutor.execute { commitLedgerSnapshotIfCurrent(appCtx, rolledGen) }
        }
        return result
    }

    fun getHistory(context: Context): String = synchronized(ledgerLock) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        ensureLedgerLoadedLocked(prefs, dateStringOffset(0))
        cachedHistory
    }

    fun getCsvLog(context: Context): String = synchronized(ledgerLock) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        ensureLedgerLoadedLocked(prefs, dateStringOffset(0))
        cachedCsv
    }

    fun buildDailySummaryText(context: Context): String {
        val stats = getDashboardStats(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val shop = prefs.getString("shop_name", "खीमा राम काउंटर") ?: "खीमा राम काउंटर"
        val todayStr = SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(Date())
        val recent = getHistory(context).lines().filter { it.isNotBlank() }.take(10).joinToString("\n")
        return buildString {
            append("📊 $shop - आज का हिसाब ($todayStr)\n")
            append("• आज आया (Credit): ₹${stats[0]} (${stats[2]} पेमेंट)\n")
            append("• आज गया (Debit): ₹${stats[1]}\n")
            append("• कल का कलेक्शन: ₹${stats[3]}\n")
            if (recent.isNotBlank()) {
                append("\nहाल के पेमेंट:\n$recent")
            }
        }
    }

    fun clearHistory(context: Context) {
        val appCtx = context.applicationContext
        val clearGen: Long
        synchronized(ledgerLock) {
            val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val today = dateStringOffset(0)
            ensureLedgerLoadedLocked(prefs, today)
            cachedTodayDate = today
            cachedCreditPaise = 0L
            cachedDebitPaise = 0L
            cachedCreditCount = 0
            cachedHistory = ""
            cachedCsv = CSV_HEADER
            clearGen = ++ledgerGen
        }
        synchronized(stateLock) {
            recentDedupeList.clear()
            recentNotifEvents.clear()
            lastInboxLinesByKey.clear()
            runtimePrefs(appCtx).edit().clear().apply()
        }
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("last_spoken_primary")
            .remove("last_spoken_en")
            .remove("recent_dedupe_v6")
            .remove("recent_dedupe_v5")
            .remove("inbox_snapshots_v1")
            .remove("recent_dedupe_v4")
            .remove("recent_notif_events")
            .remove("recent_dedupe_v3")
            .remove("recent_dedupe_v2")
            .remove("recent_keys")
            .apply()
        ioExecutor.execute { commitLedgerSnapshotIfCurrent(appCtx, clearGen) }
        updateForegroundNotificationIfConnected(appCtx)
    }

    fun getVoiceProfile(context: Context): VoiceProfile =
        VoiceProfile.fromName(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("voice_profile", VoiceProfile.HINDI_NORMAL.name)
        )

    private fun formatAmountForSpeech(amountStr: String, isHindi: Boolean): String {
        val parts = amountStr.split(".")
        val rupeesNum = parts[0].toLongOrNull() ?: 0L
        val paise = parts.getOrNull(1)?.padEnd(2, '0')?.take(2)?.toIntOrNull() ?: 0
        return when {
            rupeesNum == 0L && paise > 0 -> if (isHindi) "$paise पैसे" else "$paise paise"
            paise > 0 -> if (isHindi) "$rupeesNum रुपये $paise पैसे" else "$rupeesNum rupees and $paise paise"
            else -> if (isHindi) "$rupeesNum रुपये" else "$rupeesNum rupees"
        }
    }

    fun buildPaymentSpeechPair(context: Context, amountStr: String, isCredit: Boolean, payer: String? = null): Pair<String, String> {
        val profile = getVoiceProfile(context)
        val cleanPayer = if (isAnnouncePayerEnabled(context)) payer?.takeIf { it.isNotBlank() } else null
        val asciiPayer = cleanPayer?.takeIf { s -> s.all { it.code < 128 } }

        val enAmt = formatAmountForSpeech(amountStr, false)
        val enText = if (isCredit) {
            if (asciiPayer != null) "$enAmt received from $asciiPayer" else "$enAmt received in your account"
        } else {
            "$enAmt debited from your account"
        }

        if (!profile.isHindi) return Pair(enText, enText)

        val hiAmt = formatAmountForSpeech(amountStr, true)
        val hiText = if (isCredit) {
            if (cleanPayer != null) "$cleanPayer से $hiAmt प्राप्त हुए" else "आपके अकाउंट में $hiAmt आए"
        } else {
            "आपके अकाउंट से $hiAmt कटे"
        }
        return Pair(hiText, enText)
    }

    fun ttsMusicBundle(): Bundle = Bundle().apply {
        putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
    }

    fun applyTtsProfile(context: Context, tts: TextToSpeech?): Pair<Boolean, Boolean> {
        if (tts == null) return Pair(false, false)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val profile = getVoiceProfile(context)
        val rateOffset = prefs.getFloat("rate_offset", 0.0f)
        val pitchOffset = prefs.getFloat("pitch_offset", 0.0f)
        return try {
            tts.setSpeechRate((profile.rate + rateOffset).coerceIn(0.6f, 1.8f))
            tts.setPitch((profile.pitch + pitchOffset).coerceIn(0.6f, 1.6f))
            val primaryRes = tts.setLanguage(profile.locale)
            if (primaryRes >= TextToSpeech.LANG_AVAILABLE) {
                Pair(true, false)
            } else {
                for (fallbackLocale in listOf(Locale("en", "IN"), Locale.US, Locale.UK, Locale.ENGLISH, Locale.getDefault())) {
                    val res = tts.setLanguage(fallbackLocale)
                    if (res >= TextToSpeech.LANG_AVAILABLE) {
                        return Pair(true, true)
                    }
                }
                Pair(false, true)
            }
        } catch (_: Exception) {
            Pair(false, false)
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

    fun acquireAudioAndBoost(context: Context) = synchronized(audioLock) {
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
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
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

    fun releaseAudioAndRestore(context: Context) = synchronized(audioLock) {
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

    fun acquireShortWakeLock(context: Context): PowerManager.WakeLock? {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KhimaRamSoundbox::PaymentAlert").apply {
                setReferenceCounted(false)
                acquire(14_000L)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun playJingleAndThen(context: Context, onFinished: () -> Unit) {
        val style = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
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

    private fun buildServiceNotification(context: Context): Notification {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val voiceOn = isVoiceAlertEnabled(context)
        val stats = getDashboardStats(context)
        val title = if (voiceOn) "खीमा राम साउंडबॉक्स चालू है" else "साउंडबॉक्स शांत (Mute) — हिसाब जारी"
        val subtitle = "आज आया: ₹${stats[0]} (${stats[2]} पेमेंट)"
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        return builder
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSmallIcon(R.drawable.ic_stat_soundbox)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    fun startForegroundCompat(service: NotificationListenerService) {
        try {
            val nm = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(CHANNEL_ID, "Soundbox Service", NotificationManager.IMPORTANCE_LOW)
                nm.createNotificationChannel(ch)
            }
            val notif = buildServiceNotification(service)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                service.startForeground(FG_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                service.startForeground(FG_NOTIF_ID, notif)
            }
        } catch (_: Exception) {}
    }

    fun stopForegroundCompat(service: NotificationListenerService) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                service.stopForeground(true)
            }
        } catch (_: Exception) {}
    }

    fun updateForegroundNotificationIfConnected(context: Context) {
        if (!SoundboxNotificationService.isConnected) return
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Soundbox Service", NotificationManager.IMPORTANCE_LOW)
                )
            }
            nm.notify(FG_NOTIF_ID, buildServiceNotification(context))
        } catch (_: Exception) {}
    }
}

class SoundboxNotificationService : NotificationListenerService() {

    companion object {
        @Volatile
        var isConnected: Boolean = false
    }

    private val merchantApps = setOf(
        "com.phonepe.app.business",
        "com.google.android.apps.nbu.paisa.merchant",
        "com.paytm.merchants",
        "com.paytm.business",
        "com.bharatpe.app",
        "com.bharatpe.merchant"
    )

    private val bankApps = setOf(
        "com.sbi.upi", "com.sbi.lotusintouch", "com.enstage.wibmo.hdfc", "com.snapwork.hdfc",
        "com.csam.icici.bank.imobile", "com.axis.mobile", "com.bankofbaroda.mconnect",
        "com.fss.pnbpsp", "com.canarabank.mobility", "com.msf.kbank.mobile",
        "com.unionbank.ecommerce.mobile.android"
    )

    private val multiPurposeApps = setOf(
        "in.amazon.mShop.android.shopping", "com.myairtelapp", "com.jio.myjio"
    )

    private val supportedApps = setOf(
        "com.phonepe.app",
        "com.google.android.apps.nbu.paisa.user",
        "net.one97.paytm",
        "in.org.npci.upiapp", "com.postpe.app",
        "com.dreamplug.androidapp", "com.naviapp", "money.super.payments",
        "com.mobikwik_new", "com.freecharge.android",
        "com.fampay.in", "indwin.c3.shareapp"
    ) + merchantApps + bankApps + multiPurposeApps

    override fun onCreate() {
        super.onCreate()
        SoundboxSpeaker.prewarm(this)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        PaymentHelper.startForegroundCompat(this)
        PaymentHelper.sendDashboardRefresh(this)
    }

    override fun onListenerDisconnected() {
        isConnected = false
        PaymentHelper.stopForegroundCompat(this)
        PaymentHelper.sendDashboardRefresh(this)
        super.onListenerDisconnected()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try { requestRebind(ComponentName(this, SoundboxNotificationService::class.java)) } catch (_: Exception) {}
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        PaymentHelper.clearInboxSnapshot(this, sbn?.key)
    }

    override fun onDestroy() {
        isConnected = false
        PaymentHelper.stopForegroundCompat(this)
        super.onDestroy()
    }

    private fun resolveProviderName(pkg: String): String = when {
        pkg.contains("phonepe") -> "PhonePe"
        pkg.contains("paisa") -> "GPay"
        pkg.contains("paytm") -> "Paytm"
        pkg.contains("bharatpe") -> "BharatPe"
        pkg.contains("postpe") -> "PostPe"
        pkg.contains("npci") -> "BHIM"
        pkg.contains("amazon") -> "AmazonPay"
        pkg.contains("dreamplug") -> "CRED"
        pkg.contains("navi") -> "Navi"
        pkg.contains("super") -> "SuperMoney"
        pkg.contains("mobikwik") -> "MobiKwik"
        pkg.contains("freecharge") -> "Freecharge"
        pkg.contains("fampay") -> "FamPay"
        pkg.contains("shareapp") -> "Slice"
        pkg.contains("sbi") -> "SBI Pay"
        pkg.contains("hdfc") -> "HDFC"
        pkg.contains("icici") -> "ICICI"
        pkg.contains("axis") -> "Axis"
        pkg.contains("bankofbaroda") -> "BOB"
        pkg.contains("pnb") -> "PNB"
        pkg.contains("canara") -> "Canara"
        pkg.contains("kbank") -> "Kotak"
        pkg.contains("unionbank") -> "UnionBank"
        pkg.contains("airtel") -> "AirtelPay"
        pkg.contains("jio") -> "JioPay"
        else -> "UPI"
    }

    private fun extractMessagingLines(extras: Bundle): List<MessagingLine>? {
        return try {
            @Suppress("DEPRECATION")
            val raw = extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return null
            if (raw.isEmpty()) return null
            val now = System.currentTimeMillis()
            val list = mutableListOf<MessagingLine>()
            for (item in raw) {
                val b = item as? Bundle ?: continue
                val msgTime = b.getLong("time", 0L)
                if (msgTime > 0L && (now - msgTime) > 600_000L) continue

                val msgText = b.getCharSequence("text")?.toString()?.trim().orEmpty()
                if (msgText.isEmpty()) continue
                var senderName = b.getCharSequence("sender")?.toString()?.trim().orEmpty()
                if (senderName.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    senderName = Api28PersonHelper.extractSenderName(b)
                }
                val formatted = if (senderName.isNotEmpty() && !msgText.contains(senderName, ignoreCase = true)) {
                    "$senderName: $msgText"
                } else {
                    msgText
                }
                list.add(MessagingLine(formatted, msgTime))
            }
            list
        } catch (_: Exception) {
            null
        }
    }

    private fun processSinglePaymentText(
        pkg: String,
        title: String,
        primaryText: String,
        bigText: String,
        isInboxLine: Boolean = false
    ) {
        val isMerchantApp = pkg in merchantApps
        val shopName = getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
            .getString("shop_name", "") ?: ""

        val bigTextCombined = listOf(title, bigText).filter { it.isNotBlank() }.joinToString("\n")
        val useBigTextAsPrimary = !isInboxLine && bigText.isNotBlank() &&
            PaymentHelper.extractAmount(bigText) != null &&
            PaymentHelper.detectPaymentType(bigTextCombined, isMerchantApp, shopName) != PaymentType.NONE

        val effectiveBody = if (useBigTextAsPrimary) bigText else primaryText
        val extraBody = if (useBigTextAsPrimary) "" else bigText

        val lineSelfContained = isInboxLine &&
            PaymentHelper.extractAmount(effectiveBody) != null &&
            PaymentHelper.detectPaymentType(effectiveBody, isMerchantApp, shopName) != PaymentType.NONE

        val titleIsCleanPayer = PaymentHelper.extractStandaloneCleanName(title) != null
        val effectiveTitle = if (lineSelfContained && !titleIsCleanPayer) "" else title
        val primaryMsg = listOf(effectiveTitle, effectiveBody).filter { it.isNotBlank() }.joinToString("\n")
        val fullMsg = listOf(primaryMsg, extraBody).filter { it.isNotBlank() }.joinToString("\n")

        if (PaymentHelper.isBlockedMessage(fullMsg)) return

        val primaryType = PaymentHelper.detectPaymentType(primaryMsg, isMerchantApp, shopName)
        val primaryHasAmount = PaymentHelper.extractAmount(primaryMsg) != null
        val activeMsg = if (primaryHasAmount && primaryType != PaymentType.NONE) primaryMsg else fullMsg

        if (pkg in multiPurposeApps && !PaymentHelper.isValidMultiPurposeAppPayment(fullMsg)) return

        var type = PaymentHelper.detectPaymentType(activeMsg, isMerchantApp, shopName)
        if (type == PaymentType.CREDIT && extraBody.isNotBlank() && activeMsg == primaryMsg) {
            if (PaymentHelper.detectPaymentType(fullMsg, isMerchantApp, shopName) == PaymentType.DEBIT) {
                type = PaymentType.DEBIT
            }
        }
        if (type == PaymentType.NONE) return
        val isCredit = type == PaymentType.CREDIT

        val amountStr = PaymentHelper.extractAmount(activeMsg) ?: return
        val utr = PaymentHelper.extractUtr(fullMsg)
        val source = resolveProviderName(pkg)
        val payer = if (isCredit) PaymentHelper.extractPayerName(effectiveTitle, effectiveBody, extraBody) else null

        val channelBit = if (pkg in bankApps) PaymentHelper.CHANNEL_BANK_APP else PaymentHelper.CHANNEL_UPI
        if (PaymentHelper.shouldSkipDuplicate(this, amountStr, isCredit, source, channelBit, utr, payer)) return

        PaymentHelper.recordPaymentAsync(this, amountStr, isCredit, source, payer)
        val (primarySpeech, enFallback) = PaymentHelper.buildPaymentSpeechPair(this, amountStr, isCredit, payer)
        if (isCredit) PaymentHelper.setLastAnnouncement(this, primarySpeech, enFallback)

        if (!PaymentHelper.isVoiceAlertEnabled(this)) return
        if (!isCredit && PaymentHelper.isCreditOnlyMode(this)) return
        if (PaymentHelper.isQuietHours(this)) return

        SoundboxSpeaker.enqueue(this, primarySpeech, enFallback, playJingle = true)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg !in supportedApps) return
        val flags = sbn.notification.flags
        if (sbn.isOngoing || (flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (sbn.postTime > 0L && (System.currentTimeMillis() - sbn.postTime) > 120_000L) return

        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val inboxLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.takeIf { it.isNotEmpty() }
        val messagingLines = if (inboxLines == null) extractMessagingLines(extras) else null
        if (messagingLines != null && messagingLines.isEmpty()) return

        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString() ?: ""
        val linesJoined = when {
            inboxLines != null -> inboxLines.joinToString("|") { it.toString() }
            messagingLines != null -> messagingLines.joinToString("|") { "${it.time}:${it.text}" }
            else -> ""
        }
        val fingerprint = "$title|$text|$bigText|$linesJoined".hashCode()
        if (PaymentHelper.shouldSkipNotificationEvent(this, sbn.key, sbn.postTime, fingerprint)) return

        if (messagingLines != null) {
            val newLines = PaymentHelper.extractNewMessagingLines(this, sbn.key, messagingLines)
            val amountLines = newLines.filter { PaymentHelper.extractAmount(it) != null }
            for (line in amountLines) {
                processSinglePaymentText(pkg, title, line, "", isInboxLine = true)
            }
            return
        }

        val newlyAddedLines = PaymentHelper.extractNewInboxLines(this, sbn.key, inboxLines)
        if (newlyAddedLines != null) {
            val amountLines = newlyAddedLines.filter { PaymentHelper.extractAmount(it) != null }
            for (line in amountLines) {
                processSinglePaymentText(pkg, title, line, "", isInboxLine = true)
            }
            return
        }

        if (inboxLines.isNullOrEmpty()) {
            val baseText = if (bigText.isNotBlank() && PaymentHelper.extractAmount(bigText) != null) bigText else text
            val seedLine = if (title.isNotBlank() && !baseText.contains(title, ignoreCase = true)) {
                "$title: $baseText".trim()
            } else {
                baseText.trim()
            }
            if (seedLine.isNotBlank()) PaymentHelper.seedInboxSnapshot(this, sbn.key, seedLine)
        }

        val latestAmountLine = inboxLines?.lastOrNull { PaymentHelper.extractAmount(it.toString()) != null }?.toString() ?: ""
        val directMsg = listOf(title, text).filter { it.isNotBlank() }.joinToString("\n")
        val usingLine = latestAmountLine.isNotBlank() &&
            PaymentHelper.extractAmount(directMsg) == null &&
            PaymentHelper.extractAmount(bigText) == null
        val primaryText = if (usingLine) latestAmountLine else text
        processSinglePaymentText(pkg, title, primaryText, bigText, isInboxLine = usingLine)
    }
}

class SmsPaymentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = try { Telephony.Sms.Intents.getMessagesFromIntent(intent) } catch (_: Exception) { null }
        if (messages.isNullOrEmpty()) return
        val sender = messages.firstOrNull()?.originatingAddress
        if (!PaymentHelper.isValidBankSender(sender)) return

        val fullBody = messages.joinToString("") { it?.messageBody ?: "" }
        if (PaymentHelper.isBlockedMessage(fullBody)) return

        val shopName = context.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
            .getString("shop_name", "") ?: ""
        val type = PaymentHelper.detectPaymentType(fullBody, isMerchantApp = false, shopName = shopName)
        if (type == PaymentType.NONE) return
        val isCredit = type == PaymentType.CREDIT

        val amountStr = PaymentHelper.extractAmount(fullBody) ?: return
        val utr = PaymentHelper.extractUtr(fullBody)
        val payer = if (isCredit) PaymentHelper.extractPayerName("", fullBody) else null
        if (PaymentHelper.shouldSkipDuplicate(context, amountStr, isCredit, "SMS", PaymentHelper.CHANNEL_SMS, utr, payer)) return

        val appCtx = context.applicationContext
        val (primarySpeech, enFallback) = PaymentHelper.buildPaymentSpeechPair(appCtx, amountStr, isCredit, payer)
        if (isCredit) PaymentHelper.setLastAnnouncement(appCtx, primarySpeech, enFallback)

        val shouldSpeak = PaymentHelper.isVoiceAlertEnabled(context) &&
            (isCredit || !PaymentHelper.isCreditOnlyMode(context)) &&
            !PaymentHelper.isQuietHours(context)

        val pendingResult = goAsync()
        val smsWakeLock = PaymentHelper.acquireShortWakeLock(appCtx)
        val handler = Handler(Looper.getMainLooper())
        var finished = false
        var savedDone = false
        var speechDone = !shouldSpeak
        lateinit var timeoutRunnable: Runnable

        fun finishOnce() {
            if (!finished) {
                finished = true
                handler.removeCallbacks(timeoutRunnable)
                try { if (smsWakeLock?.isHeld == true) smsWakeLock.release() } catch (_: Exception) {}
                try { pendingResult.finish() } catch (_: Exception) {}
            }
        }

        fun checkComplete() {
            if (savedDone && speechDone) finishOnce()
        }

        timeoutRunnable = Runnable { finishOnce() }
        handler.postDelayed(timeoutRunnable, if (shouldSpeak) 8500L else 4000L)

        PaymentHelper.recordPaymentAsync(appCtx, amountStr, isCredit, "SMS", payer) {
            savedDone = true
            checkComplete()
        }

        if (shouldSpeak) {
            SoundboxSpeaker.enqueue(appCtx, primarySpeech, enFallback, playJingle = true, onComplete = {
                speechDone = true
                checkComplete()
            })
        }
    }
}

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    NotificationListenerService.requestRebind(
                        ComponentName(context, SoundboxNotificationService::class.java)
                    )
                } catch (_: Exception) {}
            }
        }
    }
}
