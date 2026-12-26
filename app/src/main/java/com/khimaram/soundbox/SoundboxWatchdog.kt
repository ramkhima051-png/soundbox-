package com.khimaram.soundbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import androidx.core.app.NotificationManagerCompat
import java.util.Locale

data class FilterOption(val key: String, val label: String)

object SourceFilterPrefs {
    private const val KEY_APP_WHITELIST = "whitelist_apps_v1"
    private const val KEY_BANK_WHITELIST = "whitelist_banks_v1"
    private val vpaHandleRegex = Regex("[a-z0-9._-]+@[a-z0-9]+", RegexOption.IGNORE_CASE)

    val appOptions = listOf(
        FilterOption("phonepe_biz", "PhonePe Business"),
        FilterOption("phonepe_personal", "PhonePe (Personal)"),
        FilterOption("gpay_biz", "Google Pay Business"),
        FilterOption("gpay_personal", "Google Pay (Personal)"),
        FilterOption("paytm_biz", "Paytm Business"),
        FilterOption("paytm_personal", "Paytm (Personal)"),
        FilterOption("bharatpe", "BharatPe"),
        FilterOption("other_upi", "BHIM / AmazonPay / अन्य UPI"),
        FilterOption("bank_apps", "बैंक ऐप्स (YONO, HDFC, iMobile...)"),
        FilterOption("bank_sms", "बैंक SMS (Direct + Notification)")
    )

    val bankOptions = listOf(
        FilterOption("sbi", "SBI (State Bank)"),
        FilterOption("hdfc", "HDFC Bank"),
        FilterOption("icici", "ICICI Bank"),
        FilterOption("axis", "Axis Bank"),
        FilterOption("pnb", "PNB (Punjab National)"),
        FilterOption("bob", "Bank of Baroda (BOB)"),
        FilterOption("kotak", "Kotak Bank"),
        FilterOption("canara", "Canara / Union Bank"),
        FilterOption("boi", "Bank of India (BOI)"),
        FilterOption("idfc", "IDFC First / IndusInd"),
        FilterOption("yesfed", "Yes / Federal / AU Bank"),
        FilterOption("govt", "Central / Indian / IOB / UCO Bank"),
        FilterOption("rmgb", "RMGB / BRKGB (ग्रामीण बैंक)"),
        FilterOption("paybank", "IPPB / Airtel / Jio / Paytm Bank")
    )

    private val bankKeywordMap = mapOf(
        "sbi" to listOf("sbi", "state bank", "yono"),
        "hdfc" to listOf("hdfc", "payzapp"),
        "icici" to listOf("icici", "imobile"),
        "axis" to listOf("axis"),
        "pnb" to listOf("pnb", "punjab national"),
        "bob" to listOf("bob", "baroda"),
        "kotak" to listOf("kotak", "kbank"),
        "canara" to listOf("canara", "canbnk", "union bank", "unionb", "ubisms"),
        "boi" to listOf("boiind", "bank of india", "boi "),
        "idfc" to listOf("idfc", "idfcfb", "indusind", "indusb"),
        "yesfed" to listOf("yes bank", "yesbnk", "federal", "fedbnk", "aubank", "au bank", "au small"),
        "govt" to listOf("central bank", "centbk", "indian bank", "indbnk", "iobchn", "indian overseas", "ucobnk", "uco bank", "mahabk", "bank of maharashtra"),
        "rmgb" to listOf("rmgb", "brkgb", "gramin"),
        "paybank" to listOf("ippb", "india post", "airbnk", "airtel payments", "jiobnk", "jiopay", "jio payments", "paytmb", "pytmbk", "paytm payments", "finobk")
    )

    fun applyModePreset(context: Context, mode: SourceMode) {
        val keys = when (mode) {
            SourceMode.BUSINESS_ONLY -> setOf("phonepe_biz", "gpay_biz", "paytm_biz", "bharatpe")
            SourceMode.UPI_ONLY -> setOf("phonepe_biz", "phonepe_personal", "gpay_biz", "gpay_personal", "paytm_biz", "paytm_personal", "bharatpe", "other_upi")
            SourceMode.FULL -> appOptions.map { it.key }.toSet()
        }
        setEnabledAppKeys(context, keys)
    }

    fun getEnabledAppKeys(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_APP_WHITELIST)) return appOptions.map { it.key }.toSet()
        return prefs.getStringSet(KEY_APP_WHITELIST, emptySet())?.toSet() ?: emptySet()
    }

    fun setEnabledAppKeys(context: Context, keys: Set<String>) {
        context.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_APP_WHITELIST, keys.toSet()).apply()
    }

    fun getSelectedBankKeys(context: Context): Set<String> =
        context.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_BANK_WHITELIST, emptySet())?.toSet() ?: emptySet()

    fun setSelectedBankKeys(context: Context, keys: Set<String>) {
        context.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_BANK_WHITELIST, keys.toSet()).apply()
    }

    private fun appGroupForPackage(pkg: String, isMerchantApp: Boolean, isBankApp: Boolean, isSmsNotif: Boolean): String = when {
        isSmsNotif -> "bank_sms"
        isBankApp -> "bank_apps"
        pkg == "com.phonepe.app.business" -> "phonepe_biz"
        pkg == "com.phonepe.app" -> "phonepe_personal"
        pkg == "com.google.android.apps.nbu.paisa.merchant" -> "gpay_biz"
        pkg == "com.google.android.apps.nbu.paisa.user" -> "gpay_personal"
        pkg == "com.paytm.merchants" || pkg == "com.paytm.business" -> "paytm_biz"
        pkg == "net.one97.paytm" -> "paytm_personal"
        pkg.contains("bharatpe") -> "bharatpe"
        isMerchantApp -> "bharatpe"
        else -> "other_upi"
    }

    fun isPackageAllowed(context: Context, pkg: String, isMerchantApp: Boolean, isBankApp: Boolean, isSmsNotif: Boolean): Boolean =
        appGroupForPackage(pkg, isMerchantApp, isBankApp, isSmsNotif) in getEnabledAppKeys(context)

    fun isSmsAllowed(context: Context): Boolean = "bank_sms" in getEnabledAppKeys(context)

    fun isBankAllowed(context: Context, sender: String?, body: String): Boolean {
        val selected = getSelectedBankKeys(context)
        if (selected.isEmpty()) return true
        val senderLower = sender.orEmpty().lowercase(Locale.ROOT)
        val senderBanks = bankKeywordMap.filterValues { kws -> kws.any { senderLower.contains(it) } }.keys
        if (senderBanks.isNotEmpty()) return senderBanks.any { it in selected }
        val cleanBody = body.replace(vpaHandleRegex, " ").lowercase(Locale.ROOT)
        return selected.any { bankKey -> bankKeywordMap[bankKey]?.any { kw -> cleanBody.contains(kw) } == true }
    }

    fun getActiveFilterSummary(context: Context): String {
        val apps = getEnabledAppKeys(context)
        val banks = getSelectedBankKeys(context)
        val parts = mutableListOf<String>()
        if (apps.size < appOptions.size) parts.add("${apps.size}/${appOptions.size} ऐप्स")
        if (banks.isNotEmpty()) parts.add("${banks.size} बैंक")
        return parts.joinToString(" • ")
    }
}

object SoundboxWatchdog {
    private const val JOB_ID = 701
    private const val ALERT_CHANNEL_ID = "soundbox_watchdog_alert"
    private const val ALERT_NOTIF_ID = 102
    private const val PREF_MISSED = "watchdog_missed_count"

    fun schedule(context: Context, forceReschedule: Boolean = false) {
        try {
            val appCtx = context.applicationContext
            val js = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (!forceReschedule && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && js.getPendingJob(JOB_ID) != null) return
            val comp = ComponentName(appCtx, SoundboxWatchdogJobService::class.java)
            val builder = JobInfo.Builder(JOB_ID, comp).setPeriodic(15L * 60L * 1000L)
            try {
                js.schedule(builder.setPersisted(true).build())
            } catch (_: Exception) {
                js.schedule(JobInfo.Builder(JOB_ID, comp).setPeriodic(15L * 60L * 1000L).build())
            }
        } catch (_: Exception) {}
    }

    fun markConnected(context: Context) {
        try {
            context.applicationContext.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
                .edit().putInt(PREF_MISSED, 0).apply()
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(ALERT_NOTIF_ID)
        } catch (_: Exception) {}
    }

    fun checkAndRecover(context: Context, onVoiceComplete: (() -> Unit)? = null): Boolean {
        val appCtx = context.applicationContext
        val hasPerm = try {
            NotificationManagerCompat.getEnabledListenerPackages(appCtx).contains(appCtx.packageName)
        } catch (_: Exception) { false }
        if (!hasPerm || SoundboxNotificationService.isConnected) {
            markConnected(appCtx)
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                NotificationListenerService.requestRebind(
                    ComponentName(appCtx, SoundboxNotificationService::class.java)
                )
            } catch (_: Exception) {}
        }

        val prefs = appCtx.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
        val missed = prefs.getInt(PREF_MISSED, 0) + 1
        prefs.edit().putInt(PREF_MISSED, missed).apply()
        if (missed >= 2) {
            showDisconnectedAlert(appCtx)
            if (missed == 2 && PaymentHelper.isVoiceAlertEnabled(appCtx) &&
                !PaymentHelper.isQuietHours(appCtx) && !SoundboxSpeaker.isInPhoneCall(appCtx)
            ) {
                SoundboxSpeaker.enqueue(
                    context = appCtx,
                    primaryText = "ध्यान दें, साउंडबॉक्स सर्विस बंद हो गई है, कृपया ऐप खोलें",
                    englishFallbackText = "Attention, Soundbox service disconnected, please open the app",
                    playJingle = true,
                    onComplete = { onVoiceComplete?.invoke() },
                    onFailed = { onVoiceComplete?.invoke() }
                )
                return true
            }
        }
        return false
    }

    private fun showDisconnectedAlert(context: Context) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(ALERT_CHANNEL_ID, "Soundbox Health Alert", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else PendingIntent.FLAG_UPDATE_CURRENT
            val pi = PendingIntent.getActivity(context, 102, openIntent, piFlags)

            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, ALERT_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION") Notification.Builder(context)
            }
            val notif = builder
                .setContentTitle("साउंडबॉक्स सर्विस बंद हो गई है!")
                .setContentText("पेमेंट आवाज़ के लिए टैप करके ऐप खोलें और बैटरी छूट जाँचें।")
                .setSmallIcon(R.drawable.ic_stat_soundbox)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(ALERT_NOTIF_ID, notif)
        } catch (_: Exception) {}
    }
}

class SoundboxWatchdogJobService : JobService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var safetyFinishRunnable: Runnable? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        var finished = false
        fun finishOnce() {
            if (!finished) {
                finished = true
                safetyFinishRunnable?.let { mainHandler.removeCallbacks(it) }
                safetyFinishRunnable = null
                try { jobFinished(params, false) } catch (_: Exception) {}
            }
        }
        val speaking = SoundboxWatchdog.checkAndRecover(this) { finishOnce() }
        if (speaking) {
            val timeout = Runnable { finishOnce() }
            safetyFinishRunnable = timeout
            mainHandler.postDelayed(timeout, 15_000L)
            return true
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        safetyFinishRunnable?.let { mainHandler.removeCallbacks(it) }
        safetyFinishRunnable = null
        return false
    }
}
