package com.khimaram.soundbox

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToLong

data class DiagnosticEntry(
    val time: String,
    val source: String,
    val sender: String,
    val status: String,
    val preview: String
)

class SoundboxDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "khimaram_soundbox.db", null, 3) {

    companion object {
        private const val CSV_HEADER = "date_time,type,amount,source,payer,utr"

        @Volatile
        private var instance: SoundboxDatabase? = null

        fun getInstance(context: Context): SoundboxDatabase {
            return instance ?: synchronized(this) {
                instance ?: SoundboxDatabase(context.applicationContext).also {
                    instance = it
                    it.migrateLegacyTotalsOnce(context.applicationContext)
                }
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS payments (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp INTEGER NOT NULL,
                date_key TEXT NOT NULL,
                type TEXT NOT NULL,
                amount_paise INTEGER NOT NULL,
                amount_str TEXT NOT NULL,
                source TEXT NOT NULL,
                payer TEXT NOT NULL,
                utr TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_payments_date ON payments(date_key)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_payments_utr ON payments(utr)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS seen_utrs (
                utr TEXT NOT NULL,
                type TEXT NOT NULL,
                timestamp INTEGER NOT NULL,
                PRIMARY KEY (utr, type)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS custom_blocks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                term TEXT NOT NULL UNIQUE,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS ai_tokens (
                token TEXT PRIMARY KEY,
                spam_count INTEGER NOT NULL DEFAULT 0,
                real_count INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS ai_stats (
                id INTEGER PRIMARY KEY,
                spam_docs INTEGER NOT NULL DEFAULT 0,
                real_docs INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    private fun migrateLegacyTotalsOnce(appCtx: Context) {
        try {
            val prefs = appCtx.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
            if (prefs.getBoolean("sqlite_migrated_v1", false)) return
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val oldDate = prefs.getString("today_date", "") ?: ""
            val oldCredit = prefs.getLong("today_credit_paise", 0L)
            val oldDebit = prefs.getLong("today_debit_paise", 0L)
            if (oldDate == today && (oldCredit > 0L || oldDebit > 0L)) {
                val now = System.currentTimeMillis()
                if (oldCredit > 0L) {
                    val amt = String.format(Locale.US, "%.2f", oldCredit / 100.0)
                    insertPaymentInternal(now, today, true, oldCredit, amt, "पुराना हिसाब", "", "")
                }
                if (oldDebit > 0L) {
                    val amt = String.format(Locale.US, "%.2f", oldDebit / 100.0)
                    insertPaymentInternal(now, today, false, oldDebit, amt, "पुराना हिसाब", "", "")
                }
            }
            prefs.edit().putBoolean("sqlite_migrated_v1", true).apply()
        } catch (_: Exception) {}
    }

    @Synchronized
    private fun insertPaymentInternal(
        timestamp: Long,
        dateKey: String,
        isCredit: Boolean,
        amountPaise: Long,
        amountStr: String,
        source: String,
        payer: String,
        utr: String
    ) {
        val cv = ContentValues().apply {
            put("timestamp", timestamp)
            put("date_key", dateKey)
            put("type", if (isCredit) "CREDIT" else "DEBIT")
            put("amount_paise", amountPaise)
            put("amount_str", amountStr)
            put("source", source)
            put("payer", payer)
            put("utr", utr)
        }
        writableDatabase.insert("payments", null, cv)
    }

    @Synchronized
    fun recordSeenUtr(utr: String?, isCredit: Boolean) {
        val clean = utr?.trim() ?: return
        if (clean.length != 12) return
        val now = System.currentTimeMillis()
        try {
            val cv = ContentValues().apply {
                put("utr", clean)
                put("type", if (isCredit) "CREDIT" else "DEBIT")
                put("timestamp", now)
            }
            writableDatabase.insertWithOnConflict("seen_utrs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            val cutoff = now - 10L * 24L * 60L * 60L * 1000L
            writableDatabase.delete("seen_utrs", "timestamp < ?", arrayOf(cutoff.toString()))
        } catch (_: Exception) {}
    }

    @Synchronized
    fun attachUtrToRecentPayment(amountStr: String, isCredit: Boolean, utr: String?) {
        val clean = utr?.trim() ?: return
        if (clean.length != 12) return
        val type = if (isCredit) "CREDIT" else "DEBIT"
        val cutoff = System.currentTimeMillis() - 120_000L
        try {
            readableDatabase.rawQuery(
                "SELECT id FROM payments WHERE amount_str = ? AND type = ? AND utr = '' AND timestamp >= ? ORDER BY id DESC LIMIT 1",
                arrayOf(amountStr, type, cutoff.toString())
            ).use { c ->
                if (c.moveToFirst()) {
                    val rowId = c.getLong(0)
                    val cv = ContentValues().apply { put("utr", clean) }
                    writableDatabase.update("payments", cv, "id = ?", arrayOf(rowId.toString()))
                }
            }
        } catch (_: Exception) {}
    }

    @Synchronized
    fun insertPayment(
        amountStr: String,
        isCredit: Boolean,
        source: String,
        payer: String?,
        utr: String?
    ): Boolean {
        val amountPaise = ((amountStr.toDoubleOrNull() ?: 0.0) * 100.0).roundToLong()
        if (amountPaise <= 0L) return false
        val cleanUtr = utr?.trim()?.takeIf { it.length == 12 } ?: ""
        if (cleanUtr.isNotEmpty() && hasRecentUtr(cleanUtr, isCredit)) return false
        val now = System.currentTimeMillis()
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))
        insertPaymentInternal(now, today, isCredit, amountPaise, amountStr, source, payer?.trim() ?: "", cleanUtr)
        if (cleanUtr.isNotEmpty()) recordSeenUtr(cleanUtr, isCredit)
        return true
    }

    @Synchronized
    fun hasRecentUtr(utr: String?, isCredit: Boolean): Boolean {
        val clean = utr?.trim() ?: return false
        if (clean.length != 12) return false
        val cutoff = System.currentTimeMillis() - 7L * 24L * 60L * 60L * 1000L
        val type = if (isCredit) "CREDIT" else "DEBIT"
        return try {
            val inSeen = readableDatabase.rawQuery(
                "SELECT 1 FROM seen_utrs WHERE utr = ? AND type = ? AND timestamp >= ? LIMIT 1",
                arrayOf(clean, type, cutoff.toString())
            ).use { it.moveToFirst() }
            if (inSeen) return true
            readableDatabase.rawQuery(
                "SELECT 1 FROM payments WHERE utr = ? AND type = ? AND timestamp >= ? LIMIT 1",
                arrayOf(clean, type, cutoff.toString())
            ).use { it.moveToFirst() }
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun getDashboardStats(today: String, yesterday: String): Array<String> {
        var todayCredit = 0L
        var todayCount = 0
        var todayDebit = 0L
        var yestCredit = 0L
        try {
            readableDatabase.rawQuery(
                "SELECT COALESCE(SUM(amount_paise), 0), COUNT(*) FROM payments WHERE date_key = ? AND type = 'CREDIT'",
                arrayOf(today)
            ).use { if (it.moveToFirst()) { todayCredit = it.getLong(0); todayCount = it.getInt(1) } }

            readableDatabase.rawQuery(
                "SELECT COALESCE(SUM(amount_paise), 0) FROM payments WHERE date_key = ? AND type = 'DEBIT'",
                arrayOf(today)
            ).use { if (it.moveToFirst()) todayDebit = it.getLong(0) }

            readableDatabase.rawQuery(
                "SELECT COALESCE(SUM(amount_paise), 0) FROM payments WHERE date_key = ? AND type = 'CREDIT'",
                arrayOf(yesterday)
            ).use { if (it.moveToFirst()) yestCredit = it.getLong(0) }
        } catch (_: Exception) {}
        return arrayOf(
            String.format(Locale.US, "%.2f", todayCredit / 100.0),
            String.format(Locale.US, "%.2f", todayDebit / 100.0),
            todayCount.toString(),
            String.format(Locale.US, "%.2f", yestCredit / 100.0)
        )
    }

    @Synchronized
    fun getRecentHistory(limit: Int = 50): String {
        val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())
        val lines = mutableListOf<String>()
        try {
            readableDatabase.rawQuery(
                "SELECT timestamp, type, amount_str, source, payer FROM payments ORDER BY id DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val ts = fmt.format(Date(c.getLong(0)))
                    val sign = if (c.getString(1) == "CREDIT") "+" else "-"
                    val amt = c.getString(2)
                    val src = c.getString(3)
                    val payer = c.getString(4)
                    val payerTag = if (payer.isNotBlank()) " • $payer" else ""
                    lines.add("$ts | $sign₹$amt ($src)$payerTag")
                }
            }
        } catch (_: Exception) {}
        return lines.joinToString("\n")
    }

    @Synchronized
    fun searchPayments(query: String, limit: Int = 60): String {
        val q = query.trim()
        if (q.isEmpty()) return getRecentHistory(limit)
        val qLower = q.lowercase(Locale.ROOT)
        val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())
        val lines = mutableListOf<String>()
        var matchedCreditPaise = 0L
        try {
            readableDatabase.rawQuery(
                "SELECT timestamp, type, amount_str, amount_paise, source, payer, utr, date_key FROM payments ORDER BY id DESC LIMIT 2000",
                null
            ).use { c ->
                while (c.moveToNext() && lines.size < limit) {
                    val isCredit = c.getString(1) == "CREDIT"
                    val amt = c.getString(2)
                    val src = c.getString(4)
                    val payer = c.getString(5)
                    val utr = c.getString(6)
                    val dateKey = c.getString(7)

                    val directMatch = payer.lowercase(Locale.ROOT).contains(qLower) ||
                        src.lowercase(Locale.ROOT).contains(qLower) ||
                        amt.contains(q) ||
                        dateKey.contains(q) ||
                        utr.contains(q)
                    val phoneticMatch = !directMatch && payer.isNotBlank() && VoiceHisabParser.matchesPayerName(payer, q)

                    if (directMatch || phoneticMatch) {
                        val ts = fmt.format(Date(c.getLong(0)))
                        if (isCredit) matchedCreditPaise += c.getLong(3)
                        val payerTag = if (payer.isNotBlank()) " • $payer" else ""
                        val utrTag = if (utr.isNotBlank()) " [UTR:$utr]" else ""
                        lines.add("$ts | ${if (isCredit) "+" else "-"}₹$amt ($src)$payerTag$utrTag")
                    }
                }
            }
        } catch (_: Exception) {}
        if (lines.isEmpty()) return "\"$q\" के लिए कोई पेमेंट नहीं मिला।"
        val totalStr = String.format(Locale.US, "%.2f", matchedCreditPaise / 100.0)
        return "मिले रिकॉर्ड: ${lines.size}  •  कुल आया: ₹$totalStr\n\n" + lines.joinToString("\n")
    }

    private fun csvEscape(raw: String): String {
        val trimmed = raw.replace("\n", " ").replace("\r", " ")
        val neutralized = if (trimmed.isNotEmpty() && trimmed[0] in charArrayOf('=', '+', '-', '@', '\t')) "'$trimmed" else trimmed
        return "\"${neutralized.replace("\"", "\"\"")}\""
    }

    @Synchronized
    fun exportCsv(limit: Int = 1000): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val rows = mutableListOf(CSV_HEADER)
        try {
            readableDatabase.rawQuery(
                "SELECT timestamp, type, amount_str, source, payer, utr FROM payments ORDER BY id DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c ->
                val temp = mutableListOf<String>()
                while (c.moveToNext()) {
                    temp.add(
                        listOf(
                            csvEscape(fmt.format(Date(c.getLong(0)))),
                            csvEscape(c.getString(1)),
                            csvEscape(c.getString(2)),
                            csvEscape(c.getString(3)),
                            csvEscape(c.getString(4)),
                            csvEscape(c.getString(5))
                        ).joinToString(",")
                    )
                }
                rows.addAll(temp.reversed())
            }
        } catch (_: Exception) {}
        return rows.joinToString("\n")
    }

    @Synchronized
    fun clearPayments() {
        try { writableDatabase.delete("payments", null, null) } catch (_: Exception) {}
        try { writableDatabase.delete("seen_utrs", null, null) } catch (_: Exception) {}
    }

    @Synchronized
    fun addCustomBlock(term: String): Boolean {
        val clean = term.trim().lowercase(Locale.ROOT).take(40)
        val protectedTerms = setOf(
            "phonepe", "gpay", "google pay", "paytm", "bharatpe", "bhim", "upi", "sms",
            "bank", "credit", "credited", "debit", "debited", "received", "paid",
            "rupees", "amount", "account", "payment", "inr", "रुपये", "प्राप्त", "पेमेंट"
        )
        if (clean.length < 3 || clean in protectedTerms) return false
        return try {
            val cv = ContentValues().apply {
                put("term", clean)
                put("created_at", System.currentTimeMillis())
            }
            writableDatabase.insertWithOnConflict("custom_blocks", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun removeCustomBlock(term: String) {
        try { writableDatabase.delete("custom_blocks", "term = ?", arrayOf(term.trim().lowercase(Locale.ROOT))) } catch (_: Exception) {}
    }

    @Synchronized
    fun getCustomBlocks(): List<String> {
        val list = mutableListOf<String>()
        try {
            readableDatabase.rawQuery("SELECT term FROM custom_blocks ORDER BY id DESC", null).use { c ->
                while (c.moveToNext()) list.add(c.getString(0))
            }
        } catch (_: Exception) {}
        return list
    }

    @Synchronized
    fun trainAiTokens(features: List<String>, isSpam: Boolean, weight: Int = 1) {
        if (features.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("INSERT OR IGNORE INTO ai_stats(id, spam_docs, real_docs) VALUES (1, 0, 0)")
            if (isSpam) {
                db.execSQL("UPDATE ai_stats SET spam_docs = spam_docs + 1 WHERE id = 1")
            } else {
                db.execSQL("UPDATE ai_stats SET real_docs = real_docs + 1 WHERE id = 1")
            }

            for (token in features) {
                var curSpam = 0
                var curReal = 0
                db.rawQuery("SELECT spam_count, real_count FROM ai_tokens WHERE token = ?", arrayOf(token)).use { c ->
                    if (c.moveToFirst()) {
                        curSpam = c.getInt(0)
                        curReal = c.getInt(1)
                    }
                }
                val cv = ContentValues().apply {
                    put("token", token)
                    put("spam_count", if (isSpam) curSpam + weight else curSpam)
                    put("real_count", if (!isSpam) curReal + weight else curReal)
                }
                db.insertWithOnConflict("ai_tokens", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.execSQL(
                """
                DELETE FROM ai_tokens WHERE token NOT IN (
                    SELECT token FROM ai_tokens ORDER BY (spam_count + real_count) DESC LIMIT 300
                )
                """.trimIndent()
            )
            db.setTransactionSuccessful()
        } catch (_: Exception) {
        } finally {
            try { db.endTransaction() } catch (_: Exception) {}
        }
    }

    @Synchronized
    fun loadAiSnapshot(): AiModelSnapshot {
        var spamDocs = 0
        var realDocs = 0
        val map = HashMap<String, AiTokenStat>()
        try {
            readableDatabase.rawQuery("SELECT spam_docs, real_docs FROM ai_stats WHERE id = 1", null).use { c ->
                if (c.moveToFirst()) {
                    spamDocs = c.getInt(0)
                    realDocs = c.getInt(1)
                }
            }
            readableDatabase.rawQuery("SELECT token, spam_count, real_count FROM ai_tokens", null).use { c ->
                while (c.moveToNext()) {
                    map[c.getString(0)] = AiTokenStat(c.getInt(1), c.getInt(2))
                }
            }
        } catch (_: Exception) {}
        return AiModelSnapshot(spamDocs, realDocs, map)
    }

    @Synchronized
    fun getTopSpamTokens(limit: Int = 12): List<Pair<String, Int>> {
        val list = mutableListOf<Pair<String, Int>>()
        try {
            readableDatabase.rawQuery(
                "SELECT token, spam_count FROM ai_tokens WHERE spam_count > real_count ORDER BY (spam_count - real_count) DESC, spam_count DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c ->
                while (c.moveToNext()) list.add(Pair(c.getString(0), c.getInt(1)))
            }
        } catch (_: Exception) {}
        return list
    }

    @Synchronized
    fun resetAiLearning() {
        val db = writableDatabase
        try {
            db.delete("ai_tokens", null, null)
            db.delete("ai_stats", null, null)
        } catch (_: Exception) {}
    }

    @Synchronized
    fun getPeriodSummary(startDate: String?, endDate: String?): PeriodSummary {
        var cPaise = 0L; var cCount = 0; var dPaise = 0L; var dCount = 0
        val where = if (startDate != null && endDate != null) "WHERE date_key >= ? AND date_key <= ?" else ""
        val args = if (startDate != null && endDate != null) arrayOf(startDate, endDate) else emptyArray()
        try {
            readableDatabase.rawQuery(
                "SELECT type, COALESCE(SUM(amount_paise), 0), COUNT(*) FROM payments $where GROUP BY type",
                args
            ).use { c ->
                while (c.moveToNext()) {
                    if (c.getString(0) == "CREDIT") {
                        cPaise = c.getLong(1); cCount = c.getInt(2)
                    } else {
                        dPaise = c.getLong(1); dCount = c.getInt(2)
                    }
                }
            }
        } catch (_: Exception) {}
        return PeriodSummary(cPaise, cCount, dPaise, dCount)
    }

    @Synchronized
    fun getLastPayment(onlyCredit: Boolean = true): PaymentRecord? {
        val where = if (onlyCredit) "WHERE type = 'CREDIT'" else ""
        return try {
            readableDatabase.rawQuery(
                "SELECT timestamp, date_key, type, amount_paise, amount_str, source, payer, utr FROM payments $where ORDER BY id DESC LIMIT 1",
                null
            ).use { c ->
                if (c.moveToFirst()) {
                    PaymentRecord(
                        c.getLong(0), c.getString(1), c.getString(2) == "CREDIT",
                        c.getLong(3), c.getString(4), c.getString(5), c.getString(6), c.getString(7)
                    )
                } else null
            }
        } catch (_: Exception) { null }
    }

    @Synchronized
    fun getBiggestCreditPayment(startDate: String?, endDate: String?): PaymentRecord? {
        val where = if (startDate != null && endDate != null) {
            "WHERE type = 'CREDIT' AND date_key >= ? AND date_key <= ?"
        } else "WHERE type = 'CREDIT'"
        val args = if (startDate != null && endDate != null) arrayOf(startDate, endDate) else emptyArray()
        return try {
            readableDatabase.rawQuery(
                "SELECT timestamp, date_key, type, amount_paise, amount_str, source, payer, utr FROM payments $where ORDER BY amount_paise DESC, id DESC LIMIT 1",
                args
            ).use { c ->
                if (c.moveToFirst()) {
                    PaymentRecord(
                        c.getLong(0), c.getString(1), true,
                        c.getLong(3), c.getString(4), c.getString(5), c.getString(6), c.getString(7)
                    )
                } else null
            }
        } catch (_: Exception) { null }
    }

    @Synchronized
    fun getSourceSummary(sourceName: String, startDate: String?, endDate: String?): PeriodSummary {
        var cPaise = 0L; var cCount = 0; var dPaise = 0L; var dCount = 0
        val hasRange = startDate != null && endDate != null
        val where = if (hasRange) "WHERE LOWER(source) LIKE ? AND date_key >= ? AND date_key <= ?" else "WHERE LOWER(source) LIKE ?"
        val args = if (hasRange) arrayOf("%${sourceName.lowercase(Locale.ROOT)}%", startDate!!, endDate!!) else arrayOf("%${sourceName.lowercase(Locale.ROOT)}%")
        try {
            readableDatabase.rawQuery(
                "SELECT type, COALESCE(SUM(amount_paise), 0), COUNT(*) FROM payments $where GROUP BY type",
                args
            ).use { c ->
                while (c.moveToNext()) {
                    if (c.getString(0) == "CREDIT") {
                        cPaise = c.getLong(1); cCount = c.getInt(2)
                    } else {
                        dPaise = c.getLong(1); dCount = c.getInt(2)
                    }
                }
            }
        } catch (_: Exception) {}
        return PeriodSummary(cPaise, cCount, dPaise, dCount)
    }

    @Synchronized
    fun findPaymentsByPayerPhonetic(spokenName: String, startDate: String?, endDate: String?): List<PaymentRecord> {
        val result = mutableListOf<PaymentRecord>()
        val hasRange = startDate != null && endDate != null
        val where = if (hasRange) {
            "WHERE payer != '' AND date_key >= ? AND date_key <= ?"
        } else "WHERE payer != ''"
        val args = if (hasRange) arrayOf(startDate!!, endDate!!) else emptyArray()
        try {
            readableDatabase.rawQuery(
                "SELECT timestamp, date_key, type, amount_paise, amount_str, source, payer, utr FROM payments $where ORDER BY id DESC LIMIT 2000",
                args
            ).use { c ->
                while (c.moveToNext()) {
                    val payer = c.getString(6)
                    if (VoiceHisabParser.matchesPayerName(payer, spokenName)) {
                        result.add(
                            PaymentRecord(
                                c.getLong(0), c.getString(1), c.getString(2) == "CREDIT",
                                c.getLong(3), c.getString(4), c.getString(5), payer, c.getString(7)
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {}
        return result
    }
}
