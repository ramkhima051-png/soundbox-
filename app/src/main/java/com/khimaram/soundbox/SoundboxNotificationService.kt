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
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationManagerCompat
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

enum class SourceMode(val label: String) {
    FULL("फुल बैकअप (UPI + बैंक SMS)"),
    UPI_ONLY("सिर्फ़ UPI ऐप्स (SMS बंद)"),
    BUSINESS_ONLY("दुकान मोड (सिर्फ़ Business ऐप्स)");

    companion object {
        fun fromName(name: String?): SourceMode =
            entries.firstOrNull { it.name == name } ?: FULL
    }
}

internal data class SmsMessagingLine(
    val sender: String,
    val text: String,
    val time: Long
)

private data class DedupeRecord(
    val amount: String,
    val isCredit: Boolean,
    val providerFamilies: MutableSet<String>,
    val timestamp: Long,
    var channelMask: Int,
    var utr: String? = null,
    var payerKey: String? = null
)

private data class LastSbnPayment(
    val amount: String,
    val isCredit: Boolean,
    val payerKey: String?,
    val utr: String?,
    val notifWhen: Long,
    val bodyPreview: String,
    val timestamp: Long
)

@RequiresApi(Build.VERSION_CODES.P)
private object Api28SmsPersonHelper {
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

object PaymentHelper {
    const val PREFS = "soundbox_prefs"
    private const val RUNTIME_PREFS = "soundbox_runtime_state"
    const val ACTION_PAYMENT_UPDATE = "com.khimaram.soundbox.PAYMENT_UPDATE"
    const val CHANNEL_UPI = 1
    const val CHANNEL_SMS = 2
    const val CHANNEL_BANK_APP = 4
    const val CHANNEL_SMS_NOTIF = 8
    const val CHANNEL_MERCHANT_UPI = 16

    private const val CHANNEL_ID = "soundbox_fg_channel"
    private const val FG_NOTIF_ID = 101

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val stateLock = Any()

    private var dedupeLoaded = false
    private var notifEventsLoaded = false
    private var inboxSnapshotsLoaded = false
    private var diagLoaded = false
    private val recentDedupeList = mutableListOf<DedupeRecord>()
    private val recentNotifEvents = LinkedHashSet<String>()
    private val lastInboxLinesByKey = LinkedHashMap<String, List<String>>()
    private val lastInboxWhenByKey = LinkedHashMap<String, Long>()
    private val lastPaymentBySbnKey = LinkedHashMap<String, LastSbnPayment>()
    private val diagnosticEntries = ArrayDeque<DiagnosticEntry>()

    fun runBackground(block: () -> Unit) {
        ioExecutor.execute(block)
    }

    fun postMain(block: () -> Unit) {
        mainHandler.post(block)
    }

    fun normalizeMessageText(input: String): String {
        return PaymentParser.normalizeMessageText(input)
    }

    fun normalizeAmount(raw: String): String {
        return PaymentParser.normalizeAmount(raw)
    }

    fun playJingleAndThen(context: Context, onFinished: () -> Unit) {
        SoundboxSpeaker.playJingleAndThen(context, onFinished)
    }

    fun getSourceMode(context: Context): SourceMode {
        return SourceMode.fromName(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("source_mode", SourceMode.FULL.name)
        )
    }

    fun setSourceMode(context: Context, mode: SourceMode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("source_mode", mode.name).apply()
        SourceFilterPrefs.applyModePreset(context, mode)
        updateForegroundNotificationIfConnected(context)
    }

    private fun runtimePrefs(context: Context): SharedPreferences {
        return context.applicationContext.getSharedPreferences(RUNTIME_PREFS, Context.MODE_PRIVATE)
    }

    private fun loadDiagLocked(prefs: SharedPreferences) {
        if (diagLoaded) return
        diagLoaded = true
        val raw = prefs.getString("diag_entries_v2", "") ?: ""
        if (raw.isBlank()) return
        raw.split("\n").filter { it.isNotBlank() }.forEach { row ->
            val p = row.split("\t")
            if (p.size >= 5) diagnosticEntries.addLast(DiagnosticEntry(p[0], p[1], p[2], p[3], p[4]))
        }
    }

    fun logDiagnostic(
        context: Context,
        source: String,
        status: String,
        detail: String,
        sender: String = ""
    ) {
        synchronized(stateLock) {
            val prefs = runtimePrefs(context)
            loadDiagLocked(prefs)
            val ts = SimpleDateFormat("hh:mm:ss a", Locale.getDefault()).format(Date())
            val safeDetail = detail.replace(Regex("[\\t\\r\\n]+"), " ").trim().take(140)
            val safeSender = sender.replace(Regex("[\\t\\r\\n]+"), " ").trim().take(30)
            diagnosticEntries.addFirst(DiagnosticEntry(ts, source, safeSender, status, safeDetail))
            while (diagnosticEntries.size > 20) diagnosticEntries.removeLast()
            val serialized = diagnosticEntries.joinToString("\n") { e ->
                "${e.time}\t${e.source}\t${e.sender}\t${e.status}\t${e.preview}"
            }
            prefs.edit().putString("diag_entries_v2", serialized).apply()
        }
    }

    fun getDiagnosticEntries(context: Context): List<DiagnosticEntry> {
        synchronized(stateLock) {
            loadDiagLocked(runtimePrefs(context))
            return diagnosticEntries.toList()
        }
    }

    fun getDiagnosticLog(context: Context): String {
        val list = getDiagnosticEntries(context)
        if (list.isEmpty()) return "अभी कोई डायग्नोस्टिक रिकॉर्ड नहीं है।"
        return list.joinToString("\n\n") { e ->
            val sTag = if (e.sender.isNotBlank()) " [${e.sender}]" else ""
            "${e.time} | ${e.source}$sTag → ${e.status}\n${e.preview}"
        }
    }

    fun clearDiagnosticLog(context: Context) {
        synchronized(stateLock) {
            diagnosticEntries.clear()
            diagLoaded = true
            runtimePrefs(context).edit().remove("diag_entries_v2").apply()
        }
    }

    fun getQuietStart(context: Context): Int {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("quiet_start", 22)
    }

    fun getQuietEnd(context: Context): Int {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("quiet_end", 6)
    }

    fun isQuietHours(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("quiet_enabled", false)) return false
        val startHour = getQuietStart(context)
        val endHour = getQuietEnd(context)
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return if (startHour <= endHour) hour in startHour until endHour else hour >= startHour || hour < endHour
    }

    fun isVoiceAlertEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", true)
    }

    fun isCreditOnlyMode(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("credit_only", true)
    }

    fun isAnnouncePayerEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("announce_payer", true)
    }

    private fun hashPin(pin: String): String {
        return try {
            MessageDigest.getInstance("SHA-256").digest("kr_sb_v5:$pin".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            pin
        }
    }

    private fun hashRecoveryCode(code: String): String {
        val norm = code.trim().lowercase(Locale.ROOT)
        return try {
            MessageDigest.getInstance("SHA-256").digest("kr_rec_v1:$norm".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            norm
        }
    }

    fun isPinSet(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return !prefs.getString("app_pin_hash_v5", "").isNullOrEmpty() ||
            !prefs.getString("app_pin_hash", "").isNullOrEmpty() ||
            !prefs.getString("app_pin", "").isNullOrEmpty()
    }

    fun hasRecoveryCode(context: Context): Boolean {
        return !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("app_pin_recovery_hash", "").isNullOrEmpty()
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
            } catch (_: Exception) {
                input
            }
            return v4Hash == legacyV4
        }
        val legacyPlain = prefs.getString("app_pin", "") ?: ""
        return legacyPlain.isNotEmpty() && legacyPlain == input
    }

    fun verifyRecoveryCode(context: Context, input: String): Boolean {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("app_pin_recovery_hash", "") ?: ""
        return saved.isNotEmpty() && saved == hashRecoveryCode(input)
    }

    fun setPin(context: Context, pin: String, recoveryCode: String = "") {
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("app_pin_hash_v5", hashPin(pin))
            .remove("app_pin_hash").remove("app_pin")
        if (recoveryCode.trim().length >= 3) {
            editor.putString("app_pin_recovery_hash", hashRecoveryCode(recoveryCode))
        } else {
            editor.remove("app_pin_recovery_hash")
        }
        editor.apply()
    }

    fun clearPin(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("app_pin_hash_v5").remove("app_pin_recovery_hash")
            .remove("app_pin_hash").remove("app_pin").apply()
    }

    fun getLastAnnouncement(context: Context): Pair<String, String>? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val primary = prefs.getString("last_spoken_primary", "") ?: ""
        if (primary.isBlank()) return null
        return Pair(primary, prefs.getString("last_spoken_en", primary) ?: primary)
    }

    fun setLastAnnouncement(context: Context, primary: String, englishFallback: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("last_spoken_primary", primary)
            .putString("last_spoken_en", englishFallback).apply()
    }

    fun shouldSkipNotificationEvent(
        context: Context,
        sbnKey: String?,
        postTime: Long,
        contentFingerprint: Int
    ): Boolean {
        synchronized(stateLock) {
            if (sbnKey.isNullOrBlank() || postTime <= 0L) return false
            val prefs = runtimePrefs(context)
            if (!notifEventsLoaded) {
                notifEventsLoaded = true
                val raw = prefs.getString("recent_notif_events", "") ?: ""
                if (raw.isNotBlank()) raw.split("\n").filter { it.isNotBlank() }.forEach { recentNotifEvents.add(it) }
            }
            val eventKey = "${sbnKey.replace("\n", "")}|$postTime|$contentFingerprint"
            if (recentNotifEvents.contains(eventKey)) return true
            recentNotifEvents.add(eventKey)
            while (recentNotifEvents.size > 30) recentNotifEvents.remove(recentNotifEvents.iterator().next())
            prefs.edit().putString("recent_notif_events", recentNotifEvents.joinToString("\n")).apply()
            return false
        }
    }

    private fun normalizeSnapshotLine(raw: String): String {
        return raw.replace(Regex("[\\t\\r\\n]+"), " ").replace(Regex("\\s+"), " ").trim()
    }

    fun shouldSkipUpdatedSameNotification(
        sbnKey: String?, notifWhen: Long, amountStr: String,
        isCredit: Boolean, utr: String?, payer: String?, bodyPreview: String
    ): Boolean {
        synchronized(stateLock) {
            if (sbnKey.isNullOrBlank()) return false
            val now = System.currentTimeMillis()
            val key = normalizeSnapshotLine(sbnKey)
            val cleanUtr = utr?.takeIf { it.length == 12 }
            val cleanPayer = payer?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.length >= 2 }
            val cleanBody = normalizeSnapshotLine(bodyPreview).take(120)

            val prev = lastPaymentBySbnKey[key]
            if (prev != null && (now - prev.timestamp) < 30_000L && prev.amount == amountStr && prev.isCredit == isCredit) {
                val sameUtr = cleanUtr != null && prev.utr == cleanUtr
                val sameWhen = notifWhen > 0L && prev.notifWhen > 0L && abs(notifWhen - prev.notifWhen) <= 2_000L
                val enrichedText = prev.bodyPreview.length >= 8 && cleanBody.length > prev.bodyPreview.length &&
                    cleanBody.contains(prev.bodyPreview, ignoreCase = true) && (now - prev.timestamp) < 15_000L
                val enrichedPayer = prev.payerKey == null && cleanPayer != null &&
                    (sameWhen || enrichedText || (now - prev.timestamp) < 4_000L)
                val utrCompatible = prev.utr == null || cleanUtr == null || prev.utr == cleanUtr
                val payerCompatible = PaymentParser.arePayersCompatible(prev.payerKey, cleanPayer)
                if (utrCompatible && payerCompatible && (sameUtr || sameWhen || enrichedPayer || enrichedText)) {
                    lastPaymentBySbnKey[key] = prev.copy(
                        payerKey = prev.payerKey ?: cleanPayer,
                        utr = prev.utr ?: cleanUtr,
                        bodyPreview = if (cleanBody.length > prev.bodyPreview.length) cleanBody else prev.bodyPreview
                    )
                    return true
                }
            }
            lastPaymentBySbnKey[key] = LastSbnPayment(amountStr, isCredit, cleanPayer, cleanUtr, notifWhen, cleanBody, now)
            if (lastPaymentBySbnKey.size > 25) lastPaymentBySbnKey.remove(lastPaymentBySbnKey.keys.iterator().next())
            return false
        }
    }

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
        val serialized = lastInboxLinesByKey.entries.toList().takeLast(12).joinToString("\n") { (k, lines) ->
            (listOf(normalizeSnapshotLine(k)) + lines.takeLast(8).map { normalizeSnapshotLine(it) }).joinToString("\t")
        }
        prefs.edit().putString("inbox_snapshots_v1", serialized).apply()
    }

    fun clearInboxSnapshot(context: Context, sbnKey: String?) {
        synchronized(stateLock) {
            if (sbnKey.isNullOrBlank()) return
            val prefs = runtimePrefs(context)
            loadInboxSnapshotsLocked(prefs)
            val key = normalizeSnapshotLine(sbnKey)
            lastPaymentBySbnKey.remove(key)
            lastInboxWhenByKey.remove(key)
            if (lastInboxLinesByKey.remove(key) != null) persistInboxSnapshotsLocked(prefs)
        }
    }

    fun seedInboxSnapshot(context: Context, sbnKey: String?, singleLine: String) {
        synchronized(stateLock) {
            val cleaned = normalizeSnapshotLine(singleLine)
            if (sbnKey.isNullOrBlank() || cleaned.isEmpty()) return
            val prefs = runtimePrefs(context)
            loadInboxSnapshotsLocked(prefs)
            lastInboxLinesByKey[normalizeSnapshotLine(sbnKey)] = listOf(cleaned)
            if (lastInboxLinesByKey.size > 20) lastInboxLinesByKey.remove(lastInboxLinesByKey.keys.iterator().next())
            persistInboxSnapshotsLocked(prefs)
        }
    }

    internal fun extractNewSmsMessagingLines(
        context: Context, sbnKey: String?, entries: List<SmsMessagingLine>
    ): List<SmsMessagingLine> {
        synchronized(stateLock) {
            if (sbnKey.isNullOrBlank() || entries.isEmpty()) return emptyList()
            val now = System.currentTimeMillis()
            val prefs = runtimePrefs(context)
            loadInboxSnapshotsLocked(prefs)
            val key = normalizeSnapshotLine(sbnKey)
            val previous = lastInboxLinesByKey[key]
            val normalized = entries.mapNotNull { entry ->
                val cleanText = normalizeSnapshotLine(entry.text)
                if (cleanText.isEmpty()) null else SmsMessagingLine(normalizeSnapshotLine(entry.sender), cleanText, entry.time)
            }
            if (normalized.isEmpty()) return emptyList()
            val currentTokens = normalized.map { e -> if (e.time > 0L) "${e.time}|${e.text}" else e.text }
            lastInboxLinesByKey[key] = currentTokens
            if (lastInboxLinesByKey.size > 20) lastInboxLinesByKey.remove(lastInboxLinesByKey.keys.iterator().next())
            persistInboxSnapshotsLocked(prefs)

            if (previous == null) {
                val recent = normalized.filter { it.time > 0L && (now - it.time) <= 120_000L }
                return when {
                    recent.isNotEmpty() -> recent.takeLast(3)
                    normalized.last().time == 0L -> listOf(normalized.last())
                    else -> emptyList()
                }
            }
            val prevSet = previous.toMutableList()
            val added = mutableListOf<SmsMessagingLine>()
            for (i in normalized.indices) {
                val exactIdx = prevSet.indexOf(currentTokens[i])
                if (exactIdx >= 0) {
                    prevSet.removeAt(exactIdx)
                    continue
                }
                val entry = normalized[i]
                if (entry.time == 0L) {
                    val plainIdx = prevSet.indexOfFirst { it.substringAfter("|") == entry.text }
                    if (plainIdx >= 0) {
                        prevSet.removeAt(plainIdx)
                        continue
                    }
                }
                if (entry.time == 0L || (now - entry.time) <= 600_000L) added.add(entry)
            }
            return added
        }
    }

    fun extractNewInboxLines(
        context: Context,
        sbnKey: String?,
        textLines: Array<CharSequence>?,
        notifWhen: Long = 0L,
        isSmsNotif: Boolean = false
    ): List<String>? {
        synchronized(stateLock) {
            if (sbnKey.isNullOrBlank() || textLines.isNullOrEmpty()) return null
            val current = textLines.map { normalizeSnapshotLine(it.toString()) }.filter { it.isNotEmpty() }
            if (current.isEmpty()) return null
            val prefs = runtimePrefs(context)
            loadInboxSnapshotsLocked(prefs)
            val key = normalizeSnapshotLine(sbnKey)
            val previous = lastInboxLinesByKey[key]
            val prevWhen = lastInboxWhenByKey[key] ?: 0L
            lastInboxLinesByKey[key] = current
            if (notifWhen > 0L) lastInboxWhenByKey[key] = notifWhen
            if (lastInboxLinesByKey.size > 20) {
                val oldest = lastInboxLinesByKey.keys.iterator().next()
                lastInboxLinesByKey.remove(oldest)
                lastInboxWhenByKey.remove(oldest)
            }
            persistInboxSnapshotsLocked(prefs)

            if (previous == null) return null
            if (current == previous) {
                return if (notifWhen > 0L && prevWhen > 0L && (notifWhen - prevWhen) >= 4_000L) {
                    listOf(if (isSmsNotif) current.last() else current.first())
                } else {
                    emptyList()
                }
            }
            if (previous.size >= 2 && current.size == previous.size) {
                if (previous.drop(1) == current.dropLast(1)) return listOf(current.last())
                if (previous.dropLast(1) == current.drop(1)) return listOf(current.first())
            }
            val remainingPrev = previous.toMutableList()
            val unmatched = mutableListOf<Int>()
            fun canonicalWords(s: String): String {
                return PaymentParser.normalizeMessageText(s).lowercase(Locale.ROOT)
                    .replace(Regex("[^\\p{L}\\p{M}0-9]+"), " ").trim()
            }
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
                unmatched.add(i)
            }
            val added = mutableListOf<String>()
            for (i in unmatched) {
                val line = current[i]
                val lineAmt = PaymentParser.extractAmount(line)
                val linePayer = PaymentParser.extractPayerName("", line)?.lowercase(Locale.ROOT)
                val fuzzyIdx = remainingPrev.indexOfFirst { prev ->
                    val prevPayer = PaymentParser.extractPayerName("", prev)?.lowercase(Locale.ROOT)
                    if (!PaymentParser.arePayersCompatible(linePayer, prevPayer)) return@indexOfFirst false
                    val prevAmt = PaymentParser.extractAmount(prev)
                    val sameAmtAndPayer = lineAmt != null && lineAmt == prevAmt && linePayer != null && prevPayer != null
                    val containsMatch = line.contains(prev, ignoreCase = true) || prev.contains(line, ignoreCase = true)
                    sameAmtAndPayer || (prev.length >= 6 && containsMatch) || (lineAmt != null && lineAmt == prevAmt && containsMatch)
                }
                if (fuzzyIdx >= 0) {
                    remainingPrev.removeAt(fuzzyIdx)
                    continue
                }
                added.add(line)
            }
            return added
        }
    }

    private fun persistDedupeLocked(prefs: SharedPreferences) {
        val serialized = recentDedupeList.takeLast(20).joinToString(";") { r ->
            "${r.amount}|${if (r.isCredit) "C" else "D"}|${r.providerFamilies.joinToString(",")}|${r.timestamp}|${r.channelMask}|${r.utr ?: ""}|${r.payerKey ?: ""}"
        }
        prefs.edit().putString("recent_dedupe_v6", serialized).apply()
    }

    fun shouldSkipDuplicate(
        context: Context, amountStr: String, isCredit: Boolean,
        providerFamily: String, channelBit: Int, utr: String? = null, payer: String? = null
    ): Boolean {
        synchronized(stateLock) {
            val cleanUtr = utr?.takeIf { it.length == 12 }
            val db = SoundboxDatabase.getInstance(context)
            if (cleanUtr != null && db.hasRecentUtr(cleanUtr, isCredit)) return true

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
                            val fams = p[2].split(",").filter { it.isNotBlank() }.toMutableSet()
                            if (now - ts < 120_000L && mask > 0 && fams.isNotEmpty()) {
                                recentDedupeList.add(DedupeRecord(p[0], p[1] == "C", fams, ts, mask, p[5].ifBlank { null }, p[6].ifBlank { null }))
                            }
                        }
                    }
                }
            }
            recentDedupeList.removeAll { now - it.timestamp >= 120_000L }
            val cleanFamily = providerFamily.replace("|", "").replace(";", "").replace(",", "")
            val cleanPayerKey = payer?.trim()?.lowercase(Locale.ROOT)?.replace("|", "")?.replace(";", "")?.replace(",", "")?.takeIf { it.length >= 2 }

            if (cleanUtr != null) {
                val utrMatch = recentDedupeList.firstOrNull { it.utr == cleanUtr && it.isCredit == isCredit }
                if (utrMatch != null) {
                    utrMatch.channelMask = utrMatch.channelMask or channelBit
                    utrMatch.providerFamilies.add(cleanFamily)
                    db.recordSeenUtr(cleanUtr, isCredit)
                    persistDedupeLocked(prefs)
                    return true
                }
            }

            val sameProviderMatch = recentDedupeList.firstOrNull {
                val utrOk = it.utr == null || cleanUtr == null || it.utr == cleanUtr
                val payerOk = PaymentParser.arePayersCompatible(it.payerKey, cleanPayerKey)
                utrOk && payerOk && it.amount == amountStr && it.isCredit == isCredit &&
                    cleanFamily in it.providerFamilies && (now - it.timestamp) < 6_000L
            }
            if (sameProviderMatch != null) {
                sameProviderMatch.channelMask = sameProviderMatch.channelMask or channelBit
                if (sameProviderMatch.utr == null && cleanUtr != null) sameProviderMatch.utr = cleanUtr
                if (sameProviderMatch.payerKey == null && cleanPayerKey != null) sameProviderMatch.payerKey = cleanPayerKey
                if (cleanUtr != null) {
                    db.recordSeenUtr(cleanUtr, isCredit)
                    db.attachUtrToRecentPayment(amountStr, isCredit, cleanUtr)
                }
                persistDedupeLocked(prefs)
                return true
            }

            val crossMatch = recentDedupeList.firstOrNull {
                val utrOk = it.utr == null || cleanUtr == null || it.utr == cleanUtr
                val payerOk = PaymentParser.arePayersCompatible(it.payerKey, cleanPayerKey)
                val sameUtr = cleanUtr != null && it.utr == cleanUtr
                val isDifferentUpiApps = ((channelBit == CHANNEL_UPI && (it.channelMask and CHANNEL_MERCHANT_UPI) != 0) ||
                    (channelBit == CHANNEL_MERCHANT_UPI && (it.channelMask and CHANNEL_UPI) != 0)) &&
                    cleanFamily !in it.providerFamilies
                if (isDifferentUpiApps && !sameUtr) return@firstOrNull false
                val windowMs = if (sameUtr || (it.payerKey != null && cleanPayerKey != null && payerOk)) 45_000L else 15_000L
                utrOk && payerOk && it.amount == amountStr && it.isCredit == isCredit &&
                    (it.channelMask and channelBit) == 0 && (now - it.timestamp) < windowMs
            }
            if (crossMatch != null) {
                crossMatch.channelMask = crossMatch.channelMask or channelBit
                crossMatch.providerFamilies.add(cleanFamily)
                if (crossMatch.utr == null && cleanUtr != null) crossMatch.utr = cleanUtr
                if (crossMatch.payerKey == null && cleanPayerKey != null) crossMatch.payerKey = cleanPayerKey
                if (cleanUtr != null) {
                    db.recordSeenUtr(cleanUtr, isCredit)
                    db.attachUtrToRecentPayment(amountStr, isCredit, cleanUtr)
                }
                persistDedupeLocked(prefs)
                return true
            }

            recentDedupeList.add(DedupeRecord(amountStr, isCredit, mutableSetOf(cleanFamily), now, channelBit, cleanUtr, cleanPayerKey))
            if (recentDedupeList.size > 20) recentDedupeList.removeAt(0)
            persistDedupeLocked(prefs)
            return false
        }
    }

    private fun dateStringOffset(daysOffset: Int): String {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, daysOffset)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    }

    fun recordPaymentAsync(
        context: Context,
        amountStr: String,
        isCredit: Boolean,
        source: String,
        payer: String? = null,
        utr: String? = null,
        onSaved: (() -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        ioExecutor.execute {
            try {
                if (SoundboxDatabase.getInstance(appCtx).insertPayment(amountStr, isCredit, source, payer, utr)) {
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
            context.applicationContext.sendBroadcast(Intent(ACTION_PAYMENT_UPDATE).setPackage(context.packageName))
        } catch (_: Exception) {
        }
    }

    fun getDashboardStats(context: Context): Array<String> {
        return SoundboxDatabase.getInstance(context).getDashboardStats(dateStringOffset(0), dateStringOffset(-1))
    }

    fun getHistory(context: Context): String {
        return SoundboxDatabase.getInstance(context).getRecentHistory(50)
    }

    fun searchHistory(context: Context, query: String): String {
        return SoundboxDatabase.getInstance(context).searchPayments(query)
    }

    fun getCsvLog(context: Context): String {
        return SoundboxDatabase.getInstance(context).exportCsv(1000)
    }

    fun buildDailySummaryText(context: Context): String {
        val stats = getDashboardStats(context)
        val shop = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("shop_name", "खीमा राम काउंटर") ?: "खीमा राम काउंटर"
        val todayStr = SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(Date())
        val recent = getHistory(context).lines().filter { it.isNotBlank() }.take(10).joinToString("\n")
        return buildString {
            append("📊 $shop - आज का हिसाब ($todayStr)\n")
            append("• आज आया (Credit): ₹${stats[0]} (${stats[2]} पेमेंट)\n")
            append("• आज गया (Debit): ₹${stats[1]}\n")
            append("• कल का कलेक्शन: ₹${stats[3]}\n")
            if (recent.isNotBlank()) append("\nहाल के पेमेंट:\n$recent")
        }
    }

    fun clearHistory(context: Context) {
        val appCtx = context.applicationContext
        SoundboxDatabase.getInstance(appCtx).clearPayments()
        synchronized(stateLock) {
            recentDedupeList.clear()
            recentNotifEvents.clear()
            lastInboxLinesByKey.clear()
            lastInboxWhenByKey.clear()
            lastPaymentBySbnKey.clear()
            diagnosticEntries.clear()
            diagLoaded = true
            runtimePrefs(appCtx).edit().clear().apply()
        }
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("last_spoken_primary").remove("last_spoken_en").apply()
        updateForegroundNotificationIfConnected(appCtx)
    }

    fun getVoiceProfile(context: Context): VoiceProfile {
        return VoiceProfile.fromName(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("voice_profile", VoiceProfile.HINDI_NORMAL.name)
        )
    }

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

    fun buildPaymentSpeechPair(
        context: Context,
        amountStr: String,
        isCredit: Boolean,
        payer: String? = null
    ): Pair<String, String> {
        val profile = getVoiceProfile(context)
        val cleanPayer = if (isAnnouncePayerEnabled(context)) {
            payer?.takeIf { it.isNotBlank() }?.let { PaymentParser.toNaturalTitleCase(it) }
        } else {
            null
        }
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

    private fun buildServiceNotification(context: Context, reconnecting: Boolean = false): Notification {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getActivity(context, 0, launchIntent, piFlags)
        val stats = getDashboardStats(context)
        val title = when {
            reconnecting -> "खीमा राम साउंडबॉक्स रीकनेक्ट हो रहा है..."
            isVoiceAlertEnabled(context) -> "खीमा राम साउंडबॉक्स चालू है"
            else -> "साउंडबॉक्स शांत (Mute) — हिसाब जारी"
        }
        val filterSummary = SourceFilterPrefs.getActiveFilterSummary(context)
        val filterTag = if (filterSummary.isNotEmpty()) " • $filterSummary" else ""
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        return builder.setContentTitle(title)
            .setContentText("आज आया: ₹${stats[0]} (${stats[2]} पेमेंट)$filterTag")
            .setSmallIcon(R.drawable.ic_stat_soundbox)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    fun startForegroundCompat(service: NotificationListenerService, reconnecting: Boolean = false) {
        try {
            val nm = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Soundbox Service", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val notif = buildServiceNotification(service, reconnecting)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                service.startForeground(FG_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                service.startForeground(FG_NOTIF_ID, notif)
            }
        } catch (_: Exception) {
        }
    }

    fun stopForegroundCompat(service: NotificationListenerService) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                service.stopForeground(true)
            }
        } catch (_: Exception) {
        }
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
            nm.notify(FG_NOTIF_ID, buildServiceNotification(context, reconnecting = false))
        } catch (_: Exception) {
        }
    }
}

class SoundboxNotificationService : NotificationListenerService() {
    companion object {
        @Volatile
        var isConnected: Boolean = false
    }

    private var dateReceiverRegistered = false
    private val dateChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_DATE_CHANGED) {
                PaymentHelper.updateForegroundNotificationIfConnected(this@SoundboxNotificationService)
                PaymentHelper.sendDashboardRefresh(this@SoundboxNotificationService)
            }
        }
    }

    private val merchantApps = setOf(
        "com.phonepe.app.business", "com.google.android.apps.nbu.paisa.merchant",
        "com.paytm.merchants", "com.paytm.business", "com.bharatpe.app", "com.bharatpe.merchant"
    )
    private val bankApps = setOf(
        "com.sbi.upi", "com.sbi.lotusintouch", "com.sbi.SBIFreedomPlus",
        "com.enstage.wibmo.hdfc", "com.snapwork.hdfc", "com.hdfcbank.android.now", "com.hdfcbank.payzapp",
        "com.csam.icici.bank.imobile", "com.axis.mobile", "com.bankofbaroda.mconnect",
        "com.fss.pnbpsp", "com.Version1", "com.canarabank.mobility", "com.msf.kbank.mobile",
        "com.kotak811mobilebankingapp.instantsavingsupiscanandpayrecharge",
        "com.unionbank.ecommerce.mobile.android", "com.idfcfirstbank.optimus", "com.fss.indus",
        "com.iexceed.appzillon.ippbMB", "com.fedmobile"
    )
    private val multiPurposeApps = setOf("in.amazon.mShop.android.shopping", "com.myairtelapp", "com.jio.myjio")
    private val smsNotifApps = setOf(
        "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms",
        "com.oneplus.mms", "com.vivo.message", "com.coloros.mms", "com.oplus.mms", "com.miui.mms", "com.truecaller"
    )
    private val supportedApps = setOf(
        "com.phonepe.app", "com.google.android.apps.nbu.paisa.user", "net.one97.paytm",
        "in.org.npci.upiapp", "com.postpe.app", "com.dreamplug.androidapp", "com.naviapp",
        "money.super.payments", "com.mobikwik_new", "com.freecharge.android", "com.fampay.in", "indwin.c3.shareapp"
    ) + merchantApps + bankApps + multiPurposeApps + smsNotifApps

    override fun onCreate() {
        super.onCreate()
        SoundboxSpeaker.prewarm(this)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        SoundboxWatchdog.markConnected(this)
        SoundboxWatchdog.schedule(this)
        if (!dateReceiverRegistered) {
            try {
                val filter = IntentFilter(Intent.ACTION_DATE_CHANGED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(dateChangedReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(dateChangedReceiver, filter)
                }
                dateReceiverRegistered = true
            } catch (_: Exception) {
            }
        }
        PaymentHelper.startForegroundCompat(this, reconnecting = false)
        PaymentHelper.sendDashboardRefresh(this)
    }

    override fun onListenerDisconnected() {
        isConnected = false
        if (dateReceiverRegistered) {
            try {
                unregisterReceiver(dateChangedReceiver)
            } catch (_: Exception) {
            }
            dateReceiverRegistered = false
        }
        val stillEnabled = try {
            NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
        } catch (_: Exception) {
            false
        }
        if (stillEnabled) {
            PaymentHelper.startForegroundCompat(this, reconnecting = true)
            SoundboxWatchdog.schedule(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    requestRebind(ComponentName(this, SoundboxNotificationService::class.java))
                } catch (_: Exception) {
                }
            }
        } else {
            PaymentHelper.stopForegroundCompat(this)
        }
        PaymentHelper.sendDashboardRefresh(this)
        super.onListenerDisconnected()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        PaymentHelper.clearInboxSnapshot(this, sbn?.key)
    }

    override fun onDestroy() {
        isConnected = false
        if (dateReceiverRegistered) {
            try {
                unregisterReceiver(dateChangedReceiver)
            } catch (_: Exception) {
            }
            dateReceiverRegistered = false
        }
        PaymentHelper.stopForegroundCompat(this)
        super.onDestroy()
    }

    private fun hasDirectReplyAction(notification: Notification): Boolean {
        return notification.actions?.any { it?.remoteInputs?.isNotEmpty() == true } == true
    }

    private fun extractSmsMessagingLines(extras: Bundle, fallbackTitle: String): List<SmsMessagingLine>? {
        return try {
            @Suppress("DEPRECATION")
            val raw = extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return null
            if (raw.isEmpty()) return null
            val now = System.currentTimeMillis()
            val list = mutableListOf<SmsMessagingLine>()
            val fallbackVerified = PaymentParser.isVerifiedBankSmsNotificationSender(fallbackTitle)
            for (item in raw) {
                val b = item as? Bundle ?: continue
                val msgTime = b.getLong("time", 0L)
                if (msgTime > 0L && (now - msgTime) > 600_000L) continue
                val msgText = b.getCharSequence("text")?.toString()?.trim().orEmpty()
                if (msgText.isEmpty()) continue
                var senderName = b.getCharSequence("sender")?.toString()?.trim().orEmpty()
                if (senderName.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    senderName = Api28SmsPersonHelper.extractSenderName(b)
                }
                val senderLower = senderName.lowercase(Locale.ROOT)
                val isSelf = senderLower == "you" || senderLower == "me" || senderLower == "आप"
                val resolvedSender = when {
                    isSelf -> senderName
                    PaymentParser.isVerifiedBankSmsNotificationSender(senderName) -> senderName
                    fallbackVerified -> fallbackTitle
                    else -> senderName.ifBlank { fallbackTitle }
                }
                list.add(SmsMessagingLine(resolvedSender, msgText, msgTime))
            }
            list
        } catch (_: Exception) {
            null
        }
    }

    private fun stripVerifiedBankPrefix(raw: String): Pair<String, String>? {
        val colonIdx = raw.indexOf(':')
        if (colonIdx !in 3..35) return null
        val candidateSender = raw.substring(0, colonIdx).trim()
        val candidateBody = raw.substring(colonIdx + 1).trim()
        return if (candidateBody.isNotEmpty() && PaymentParser.isVerifiedBankSmsNotificationSender(candidateSender)) {
            Pair(candidateSender, candidateBody)
        } else {
            null
        }
    }

    private fun resolveProviderName(pkg: String): String {
        return when {
            pkg in smsNotifApps -> "SMS"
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
            pkg.contains("hdfc") || pkg.contains("payzapp") -> "HDFC"
            pkg.contains("icici") -> "ICICI"
            pkg.contains("axis") -> "Axis"
            pkg.contains("bankofbaroda") -> "BOB"
            pkg.contains("pnb") || pkg == "com.Version1" -> "PNB"
            pkg.contains("canara") -> "Canara"
            pkg.contains("kbank") || pkg.contains("kotak") -> "Kotak"
            pkg.contains("unionbank") -> "UnionBank"
            pkg.contains("idfc") -> "IDFC"
            pkg.contains("indus") -> "IndusInd"
            pkg.contains("ippb") -> "IPPB"
            pkg.contains("fedmobile") -> "Federal"
            pkg.contains("airtel") -> "AirtelPay"
            pkg.contains("jio") -> "JioPay"
            else -> "UPI"
        }
    }

    private fun resolveSourceKind(pkg: String): SourceKind {
        return when {
            pkg in smsNotifApps || pkg in bankApps -> SourceKind.BANK_SMS
            pkg.contains("phonepe") -> SourceKind.PHONEPE
            pkg.contains("paisa") -> SourceKind.GPAY
            pkg.contains("paytm") -> SourceKind.PAYTM
            pkg.contains("bharatpe") -> SourceKind.BHARATPE
            else -> SourceKind.OTHER_UPI
        }
    }

    private fun processSinglePaymentText(
        pkg: String, sbnKey: String?, notifWhen: Long,
        title: String, primaryText: String, bigText: String, isInboxLine: Boolean = false
    ) {
        val isSmsNotif = pkg in smsNotifApps
        val isMerchantApp = pkg in merchantApps
        val isBankApp = pkg in bankApps
        val source = resolveProviderName(pkg)

        val mode = PaymentHelper.getSourceMode(this)
        if (mode == SourceMode.BUSINESS_ONLY && !isMerchantApp) return
        if (mode == SourceMode.UPI_ONLY && (isSmsNotif || isBankApp)) return
        if (!SourceFilterPrefs.isPackageAllowed(this, pkg, isMerchantApp, isBankApp, isSmsNotif)) return

        val shopName = getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE).getString("shop_name", "") ?: ""

        var resolvedPrimaryText = primaryText
        var resolvedBigText = bigText
        var resolvedSmsSender = title
        if (isSmsNotif && !PaymentParser.isVerifiedBankSmsNotificationSender(title)) {
            if (!PaymentParser.isGenericSmsSummaryTitle(title)) return
            val pStripped = stripVerifiedBankPrefix(primaryText)
            val bStripped = stripVerifiedBankPrefix(bigText)
            if (pStripped == null && bStripped == null) return
            resolvedSmsSender = pStripped?.first ?: bStripped?.first ?: title
            resolvedPrimaryText = pStripped?.second ?: ""
            resolvedBigText = bStripped?.second ?: ""
        }

        val bigTextCombined = listOf(if (isSmsNotif) "" else title, resolvedBigText).filter { it.isNotBlank() }.joinToString("\n")
        val useBigTextAsPrimary = !isInboxLine && resolvedBigText.isNotBlank() &&
            PaymentParser.extractAmount(resolvedBigText) != null &&
            PaymentParser.detectPaymentType(bigTextCombined, isMerchantApp, shopName) != PaymentType.NONE

        val effectiveBody = if (useBigTextAsPrimary) resolvedBigText else resolvedPrimaryText
        val extraBody = if (useBigTextAsPrimary) "" else resolvedBigText
        val lineSelfContained = isInboxLine && PaymentParser.extractAmount(effectiveBody) != null &&
            PaymentParser.detectPaymentType(effectiveBody, isMerchantApp, shopName) != PaymentType.NONE
        val titleIsCleanPayer = !isSmsNotif && PaymentParser.extractStandaloneCleanName(title) != null
        val effectiveTitle = if (isSmsNotif || (lineSelfContained && !titleIsCleanPayer)) "" else title
        val fullMsg = listOf(effectiveTitle, effectiveBody, extraBody).filter { it.isNotBlank() }.joinToString("\n")
        val senderHint = if (isSmsNotif) resolvedSmsSender else source

        if ((isSmsNotif || isBankApp) && !SourceFilterPrefs.isBankAllowed(this, resolvedSmsSender, fullMsg)) {
            if (PaymentParser.extractAmount(fullMsg) != null) {
                PaymentHelper.logDiagnostic(this, source, "फ़िल्टर (चयनित बैंक नहीं)", fullMsg, senderHint)
            }
            return
        }

        if (pkg in multiPurposeApps && !PaymentParser.isValidMultiPurposeAppPayment(fullMsg)) return

        val customBlocks = SoundboxDatabase.getInstance(this).getCustomBlocks()
        val parsed = PaymentParser.parseForSource(
            kind = resolveSourceKind(pkg),
            title = effectiveTitle,
            body = effectiveBody,
            extraBody = extraBody,
            isMerchantApp = isMerchantApp,
            shopName = shopName,
            senderHint = senderHint,
            customBlockedTerms = customBlocks
        )

        if (parsed.type == PaymentType.NONE || parsed.amount == null) {
            OfflineSpamLearner.autoLearnSpam(this, senderHint, fullMsg, parsed.reason)
            if (parsed.amount != null || PaymentParser.extractAmount(fullMsg) != null) {
                PaymentHelper.logDiagnostic(this, source, parsed.reason, fullMsg, senderHint)
            }
            return
        }

        val isCredit = parsed.type == PaymentType.CREDIT
        val amountStr = parsed.amount
        val utr = parsed.utr
        val payer = parsed.payer

        val aiCheck = OfflineSpamLearner.evaluate(this, senderHint, fullMsg, isMerchantApp, hasUtr = utr != null)
        if (aiCheck.isSpam) {
            val pct = (aiCheck.spamScore * 100.0).toInt()
            val hint = aiCheck.matchedHints.joinToString(", ")
            PaymentHelper.logDiagnostic(this, source, "AI स्पैम ब्लॉक ($pct%: $hint)", fullMsg, senderHint)
            return
        }

        if (!isInboxLine && PaymentHelper.shouldSkipUpdatedSameNotification(sbnKey, notifWhen, amountStr, isCredit, utr, payer, fullMsg)) {
            PaymentHelper.logDiagnostic(this, source, "रोका गया (अपडेट Duplicate)", "₹$amountStr", senderHint)
            return
        }

        val channelBit = when {
            isSmsNotif -> PaymentHelper.CHANNEL_SMS_NOTIF
            isBankApp -> PaymentHelper.CHANNEL_BANK_APP
            isMerchantApp -> PaymentHelper.CHANNEL_MERCHANT_UPI
            else -> PaymentHelper.CHANNEL_UPI
        }
        if (PaymentHelper.shouldSkipDuplicate(this, amountStr, isCredit, source, channelBit, utr, payer)) {
            PaymentHelper.logDiagnostic(this, source, "रोका गया (Duplicate)", "₹$amountStr", senderHint)
            return
        }

        PaymentHelper.recordPaymentAsync(this, amountStr, isCredit, source, payer, utr)
        OfflineSpamLearner.autoLearnReal(this, senderHint, fullMsg, hasUtr = utr != null, isMerchantApp = isMerchantApp)
        val (primarySpeech, enFallback) = PaymentHelper.buildPaymentSpeechPair(this, amountStr, isCredit, payer)
        if (isCredit) PaymentHelper.setLastAnnouncement(this, primarySpeech, enFallback)

        val typeTag = if (isCredit) "+₹$amountStr" else "-₹$amountStr"
        when {
            !PaymentHelper.isVoiceAlertEnabled(this) -> PaymentHelper.logDiagnostic(this, source, "सेव (Mute है)", typeTag, senderHint)
            !isCredit && PaymentHelper.isCreditOnlyMode(this) -> PaymentHelper.logDiagnostic(this, source, "सेव (सिर्फ़ Credit मोड)", typeTag, senderHint)
            PaymentHelper.isQuietHours(this) -> PaymentHelper.logDiagnostic(this, source, "सेव (Quiet Hours)", typeTag, senderHint)
            else -> {
                PaymentHelper.logDiagnostic(this, source, "बोला गया ✓", "$typeTag ${payer ?: ""}".trim(), senderHint)
                SoundboxSpeaker.enqueue(this, primarySpeech, enFallback, playJingle = true)
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg !in supportedApps) return
        val notif = sbn.notification
        if (sbn.isOngoing || (notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (sbn.postTime > 0L && (System.currentTimeMillis() - sbn.postTime) > 120_000L) return

        val isSmsNotif = pkg in smsNotifApps
        if (!isSmsNotif && hasDirectReplyAction(notif)) return

        val extras = notif.extras
        val notifWhen = notif.`when`
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val inboxLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.takeIf { it.isNotEmpty() }
        val smsMsgLines = if (isSmsNotif && inboxLines == null) extractSmsMessagingLines(extras, title) else null
        if (smsMsgLines != null && smsMsgLines.isEmpty()) return

        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString() ?: ""
        val linesJoined = when {
            inboxLines != null -> inboxLines.joinToString("|") { it.toString() }
            smsMsgLines != null -> smsMsgLines.joinToString("|") { "${it.time}:${it.sender}:${it.text}" }
            else -> ""
        }
        val fingerprint = "$title|$text|$bigText|$linesJoined".hashCode()
        if (PaymentHelper.shouldSkipNotificationEvent(this, sbn.key, sbn.postTime, fingerprint)) return

        if (smsMsgLines != null) {
            for (entry in PaymentHelper.extractNewSmsMessagingLines(this, sbn.key, smsMsgLines)) {
                if (PaymentParser.extractAmount(entry.text) != null) {
                    processSinglePaymentText(pkg, sbn.key, entry.time, entry.sender, entry.text, "", isInboxLine = true)
                }
            }
            return
        }

        val newlyAddedLines = PaymentHelper.extractNewInboxLines(this, sbn.key, inboxLines, notifWhen, isSmsNotif)
        if (newlyAddedLines != null) {
            for (line in newlyAddedLines.filter { PaymentParser.extractAmount(it) != null }) {
                processSinglePaymentText(pkg, sbn.key, notifWhen, title, line, "", isInboxLine = true)
            }
            return
        }

        if (inboxLines.isNullOrEmpty()) {
            val baseText = if (bigText.isNotBlank() && PaymentParser.extractAmount(bigText) != null) bigText else text
            val seedLine = if (title.isNotBlank() && !baseText.contains(title, ignoreCase = true)) "$title: $baseText".trim() else baseText.trim()
            if (seedLine.isNotBlank()) PaymentHelper.seedInboxSnapshot(this, sbn.key, seedLine)
        }

        val latestAmountLine = if (isSmsNotif) {
            inboxLines?.lastOrNull { PaymentParser.extractAmount(it.toString()) != null }?.toString() ?: ""
        } else {
            inboxLines?.firstOrNull { PaymentParser.extractAmount(it.toString()) != null }?.toString() ?: ""
        }
        val directMsg = listOf(title, text).filter { it.isNotBlank() }.joinToString("\n")
        val directUsable = PaymentParser.extractAmount(directMsg) != null &&
            !PaymentParser.isBlockedMessage(directMsg) &&
            (!isSmsNotif || !PaymentParser.isGenericSmsSummaryTitle(title))
        val bigUsable = PaymentParser.extractAmount(bigText) != null && !PaymentParser.isBlockedMessage(bigText)
        val usingLine = latestAmountLine.isNotBlank() && !directUsable && !bigUsable
        processSinglePaymentText(pkg, sbn.key, notifWhen, title, if (usingLine) latestAmountLine else text, bigText, isInboxLine = usingLine)
    }
}

class SmsPaymentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (PaymentHelper.getSourceMode(context) != SourceMode.FULL) return
        if (!SourceFilterPrefs.isSmsAllowed(context)) return

        val messages = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        } catch (_: Exception) {
            null
        }
        if (messages.isNullOrEmpty()) return
        val sender = messages.firstOrNull()?.originatingAddress
        if (!PaymentParser.isValidBankSender(sender)) return

        val fullBody = messages.joinToString("") { it?.messageBody ?: "" }
        if (!SourceFilterPrefs.isBankAllowed(context, sender, fullBody)) {
            if (PaymentParser.extractAmount(fullBody) != null) {
                PaymentHelper.logDiagnostic(context, "SMS", "फ़िल्टर (चयनित बैंक नहीं)", fullBody, sender.orEmpty())
            }
            return
        }

        val shopName = context.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE).getString("shop_name", "") ?: ""
        val customBlocks = SoundboxDatabase.getInstance(context).getCustomBlocks()
        val parsed = PaymentParser.parseForSource(
            kind = SourceKind.BANK_SMS,
            title = "",
            body = fullBody,
            isMerchantApp = false,
            shopName = shopName,
            senderHint = sender.orEmpty(),
            customBlockedTerms = customBlocks
        )
        if (parsed.type == PaymentType.NONE || parsed.amount == null) {
            OfflineSpamLearner.autoLearnSpam(context, sender, fullBody, parsed.reason)
            if (parsed.amount != null || PaymentParser.extractAmount(fullBody) != null) {
                PaymentHelper.logDiagnostic(context, "SMS", parsed.reason, fullBody, sender.orEmpty())
            }
            return
        }

        val isCredit = parsed.type == PaymentType.CREDIT
        val amountStr = parsed.amount
        val utr = parsed.utr
        val payer = parsed.payer

        val aiCheck = OfflineSpamLearner.evaluate(context, sender, fullBody, isMerchantApp = false, hasUtr = utr != null)
        if (aiCheck.isSpam) {
            val pct = (aiCheck.spamScore * 100.0).toInt()
            val hint = aiCheck.matchedHints.joinToString(", ")
            PaymentHelper.logDiagnostic(context, "SMS", "AI स्पैम ब्लॉक ($pct%: $hint)", fullBody, sender.orEmpty())
            return
        }

        if (PaymentHelper.shouldSkipDuplicate(context, amountStr, isCredit, "SMS", PaymentHelper.CHANNEL_SMS, utr, payer)) {
            PaymentHelper.logDiagnostic(context, "SMS", "रोका गया (Duplicate)", "₹$amountStr", sender.orEmpty())
            return
        }

        val appCtx = context.applicationContext
        val (primarySpeech, enFallback) = PaymentHelper.buildPaymentSpeechPair(appCtx, amountStr, isCredit, payer)
        if (isCredit) PaymentHelper.setLastAnnouncement(appCtx, primarySpeech, enFallback)

        val shouldSpeak = PaymentHelper.isVoiceAlertEnabled(context) &&
            (isCredit || !PaymentHelper.isCreditOnlyMode(context)) &&
            !PaymentHelper.isQuietHours(context)
        val deferForCall = shouldSpeak && SoundboxSpeaker.isInPhoneCall(appCtx)
        PaymentHelper.logDiagnostic(
            appCtx,
            "SMS",
            if (shouldSpeak) "बोला गया ✓" else "सेव (शांत)",
            "${if (isCredit) "+" else "-"}₹$amountStr",
            sender.orEmpty()
        )

        val pendingResult = goAsync()
        val smsWakeLock = SoundboxSpeaker.acquireShortWakeLock(appCtx, 10_000L)
        val handler = Handler(Looper.getMainLooper())
        var finished = false
        var savedDone = false
        var speechDone = !shouldSpeak || (deferForCall && SoundboxNotificationService.isConnected)
        lateinit var timeoutRunnable: Runnable

        fun finishOnce() {
            if (!finished) {
                finished = true
                handler.removeCallbacks(timeoutRunnable)
                try {
                    if (smsWakeLock?.isHeld == true) smsWakeLock.release()
                } catch (_: Exception) {
                }
                try {
                    pendingResult.finish()
                } catch (_: Exception) {
                }
            }
        }

        fun checkComplete() {
            if (savedDone && speechDone) finishOnce()
        }

        timeoutRunnable = Runnable { finishOnce() }
        handler.postDelayed(timeoutRunnable, if (!speechDone) 8500L else 4000L)
        PaymentHelper.recordPaymentAsync(appCtx, amountStr, isCredit, "SMS", payer, utr) {
            savedDone = true
            checkComplete()
        }
        OfflineSpamLearner.autoLearnReal(appCtx, sender, fullBody, hasUtr = utr != null, isMerchantApp = false)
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
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            intent.action == "android.intent.action.QUICKBOOT_POWERON" ||
            intent.action == "com.htc.intent.action.QUICKBOOT_POWERON"
        ) {
            SoundboxWatchdog.schedule(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    NotificationListenerService.requestRebind(
                        ComponentName(context, SoundboxNotificationService::class.java)
                    )
                } catch (_: Exception) {
                }
            }
        }
    }
}
