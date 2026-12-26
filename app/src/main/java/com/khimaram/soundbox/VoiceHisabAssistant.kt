package com.khimaram.soundbox

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

enum class HisabPeriod(val hindiLabel: String, val englishLabel: String) {
    TODAY("आज", "today"),
    YESTERDAY("कल", "yesterday"),
    DAY_BEFORE_YESTERDAY("परसों", "day before yesterday"),
    LAST_7_DAYS("पिछले 7 दिनों में", "in the last 7 days"),
    THIS_MONTH("इस महीने", "this month"),
    LAST_MONTH("पिछले महीने", "last month"),
    LAST_30_DAYS("पिछले 30 दिनों में", "in the last 30 days"),
    ALL_TIME("अब तक कुल", "in total")
}

enum class HisabIntent {
    SUMMARY, CREDIT_ONLY, DEBIT_ONLY, COUNT_ONLY, LAST_PAYMENT, BIGGEST_PAYMENT, SOURCE_SUMMARY, PAYER_SUMMARY
}

data class ParsedHisabQuery(
    val intent: HisabIntent,
    val period: HisabPeriod,
    val targetName: String? = null,
    val targetSource: String? = null
)

data class PaymentRecord(
    val timestamp: Long,
    val dateKey: String,
    val isCredit: Boolean,
    val amountPaise: Long,
    val amountStr: String,
    val source: String,
    val payer: String,
    val utr: String
)

data class PeriodSummary(val creditPaise: Long, val creditCount: Int, val debitPaise: Long, val debitCount: Int)

data class VoiceHisabAnswer(
    val displayTitle: String,
    val displayBody: String,
    val hindiSpeech: String,
    val englishSpeech: String
)

object VoiceHisabParser {
    private val sourceAliases = listOf(
        "PhonePe" to listOf("फोनपे", "फ़ोनपे", "फोन पे", "फ़ोन पे", "phonepe", "phone pe"),
        "GPay" to listOf("गूगल पे", "गूगलपे", "जीपे", "जी पे", "gpay", "g pay", "google pay", "googlepay"),
        "Paytm" to listOf("पेटीएम", "पेटीयम", "paytm", "pay tm"),
        "BharatPe" to listOf("भारतपे", "भारत पे", "bharatpe", "bharat pe"),
        "SMS" to listOf("एसएमएस", "मैसेज", "बैंक एसएमएस", "sms"),
        "BHIM" to listOf("भीम", "bhim"),
        "AmazonPay" to listOf("अमेज़न", "अमेजन", "amazon")
    )

    private val queryNoiseWords = setOf(
        "आज", "कल", "परसों", "अभी", "अब", "तक", "इस", "पिछले", "हफ्ते", "सप्ताह", "महीने", "महीना", "माह",
        "दिन", "दिनों", "दिनो", "पूरा", "पूरी", "कुल", "टोटल", "कितना", "कितने", "कितनी", "क्या", "कौन",
        "कब", "कहाँ", "कैसा", "किसने", "किसका", "किससे", "बताओ", "बताइए", "बता", "दिखाओ", "दिखाइए", "बोलो",
        "सुनाओ", "चेक", "करो", "करके", "दो", "दें", "है", "हैं", "था", "थे", "थी", "हुआ", "हुए", "हुई",
        "का", "की", "के", "को", "ने", "से", "में", "पर", "और", "या", "वाला", "वाले", "वाली",
        "मेरा", "मेरी", "मेरे", "हमारा", "हमारी", "हमारे", "दुकान", "शॉप", "काउंटर",
        "सुबह", "शाम", "दोपहर", "रात", "भर", "दिनभर", "भाई", "जी", "प्लीज", "जरा",
        "कृपया", "नकद", "कैश", "सारा", "सारे", "सारी", "जल्दी", "गत", "बीते",
        "एक", "तीन", "चार", "पांच", "पाँच", "छह", "सात", "आठ", "नौ", "दस", "पंद्रह", "बीस", "तीस", "सौ", "हजार", "हज़ार", "लाख",
        "हिसाब", "कलेक्शन", "कमाई", "बिक्री", "पैसा", "पैसे", "रुपया", "रुपये", "रुपए", "रकम", "राशि",
        "पेमेंट", "भुगतान", "आया", "आए", "आई", "आये", "मिले", "मिला", "प्राप्त", "जमा", "क्रेडिट",
        "गया", "गए", "गई", "कटा", "कटे", "काटे", "डेबिट", "भेजा", "भेजे", "दिया", "दिए", "दिये",
        "किए", "किया", "आखिरी", "अंतिम", "लास्ट", "पिछला", "नया", "सबसे", "बड़ा", "बडा", "ज्यादा",
        "ग्राहक", "ग्राहकों", "लोग", "लोगों", "बार", "अकाउंट", "खाते", "खाता", "बैंक", "यूपीआई", "साउंडबॉक्स",
        "today", "todays", "yesterday", "week", "weekly", "month", "monthly", "days", "day", "all", "time",
        "total", "summary", "hisab", "collection", "credit", "credited", "debit", "debited", "received",
        "paid", "sent", "payment", "payments", "money", "rupees", "amount", "last", "latest", "biggest",
        "highest", "max", "how", "much", "many", "from", "by", "of", "in", "for", "to", "me", "my",
        "tell", "show", "check", "kitna", "kitne", "aaya", "aaye", "gaya", "gaye", "kate", "diya", "diye",
        "batao", "bataiye", "aaj", "kal", "parso", "ka", "ki", "ke", "ne", "se", "mein", "hai", "tha",
        "the", "is", "was", "are", "upi", "bank", "account", "please", "bro", "shop", "counter", "cash",
        "morning", "evening", "night", "seven", "thirty"
    )

    private val devanagariConsonants = mapOf(
        'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "n",
        'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "n",
        'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n",
        'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
        'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m",
        'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "v",
        'श' to "sh", 'ष' to "sh", 'स' to "s", 'ह' to "h",
        'क़' to "k", 'ख़' to "kh", 'ग़' to "g", 'ज़' to "z", 'ड़' to "d", 'ढ़' to "dh", 'फ़' to "f", 'ळ' to "l"
    )
    private val devanagariVowels = mapOf(
        'अ' to "a", 'आ' to "a", 'इ' to "i", 'ई' to "i", 'उ' to "u", 'ऊ' to "u",
        'ऋ' to "ri", 'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au"
    )
    private val devanagariMatras = mapOf(
        'ा' to "a", 'ि' to "i", 'ी' to "i", 'ु' to "u", 'ू' to "u",
        'ृ' to "ri", 'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au", 'ॅ' to "e", 'ॉ' to "o"
    )

    fun devanagariToLatin(input: String): String {
        val sb = StringBuilder(input.length * 2)
        var i = 0; val n = input.length
        while (i < n) {
            val ch = input[i]
            when {
                ch in devanagariConsonants -> {
                    sb.append(devanagariConsonants[ch])
                    val next = if (i + 1 < n) input[i + 1] else '\u0000'
                    when {
                        next == '्' -> i++
                        next in devanagariMatras -> { sb.append(devanagariMatras[next]); i++ }
                        next == '़' -> {
                            i++
                            val after = if (i + 1 < n) input[i + 1] else '\u0000'
                            if (after in devanagariMatras) { sb.append(devanagariMatras[after]); i++ }
                            else if (after == '्') i++
                            else if (i + 1 < n && !input[i + 1].isWhitespace()) sb.append('a')
                        }
                        i + 1 < n && !next.isWhitespace() && next != ',' && next != '.' -> sb.append('a')
                    }
                }
                ch in devanagariVowels -> sb.append(devanagariVowels[ch])
                ch == 'ं' || ch == 'ँ' -> sb.append('n')
                ch == 'ः' -> sb.append('h')
                ch == '्' || ch == '़' -> {}
                else -> sb.append(ch)
            }
            i++
        }
        return sb.toString()
    }

    private fun phoneticKey(rawToken: String): String {
        var s = devanagariToLatin(rawToken).lowercase(Locale.ROOT).replace(Regex("[^a-z]"), "")
        if (s.isEmpty()) return ""
        s = s.replace("ee", "i").replace("oo", "u").replace("ph", "f")
            .replace("sh", "s").replace("w", "v").replace("z", "j").replace("q", "k")
            .replace(Regex("c(?!h)"), "k")
        val collapsed = StringBuilder(s.length)
        for (ch in s) if (collapsed.isEmpty() || collapsed[collapsed.length - 1] != ch) collapsed.append(ch)
        return collapsed.toString()
    }

    private fun schwaKey(phonetic: String): String {
        if (phonetic.length <= 2) return phonetic
        val sb = StringBuilder(phonetic.length).append(phonetic[0])
        for (i in 1 until phonetic.length) if (phonetic[i] != 'a') sb.append(phonetic[i])
        return sb.toString()
    }

    fun matchesPayerName(dbPayer: String, spokenName: String): Boolean {
        if (dbPayer.isBlank() || spokenName.isBlank()) return false
        if (dbPayer.trim().lowercase(Locale.ROOT).contains(spokenName.trim().lowercase(Locale.ROOT))) return true
        val dbTokens = dbPayer.split(Regex("[\\s.,&_'-]+")).map { phoneticKey(it) }.filter { it.length >= 2 }
        val qTokens = spokenName.split(Regex("[\\s.,&_'-]+")).map { phoneticKey(it) }.filter { it.length >= 2 }
        if (dbTokens.isEmpty() || qTokens.isEmpty()) return false
        val dbPairs = dbTokens.map { Pair(it, schwaKey(it)) }
        return qTokens.all { qt ->
            val qSchwa = schwaKey(qt)
            dbPairs.any { (dt, dSchwa) -> dt == qt || (qSchwa.length >= 3 && dSchwa == qSchwa) || (qt.length >= 4 && dt.startsWith(qt)) }
        }
    }

    fun parse(rawSpeech: String): ParsedHisabQuery {
        val norm = PaymentParser.normalizeMessageText(rawSpeech)
            .lowercase(Locale.ROOT).replace(Regex("[?।,!\"'()\\[\\]]"), " ").replace(Regex("\\s+"), " ").trim()

        val explicitPeriod: HisabPeriod? = when {
            norm.contains("आज") || norm.contains("aaj") || norm.contains("today") -> HisabPeriod.TODAY
            norm.contains("परसों") || norm.contains("parso") || norm.contains("day before yesterday") -> HisabPeriod.DAY_BEFORE_YESTERDAY
            norm.contains("कल") || norm.contains("kal") || norm.contains("yesterday") -> HisabPeriod.YESTERDAY
            norm.contains("हफ्ते") || norm.contains("सप्ताह") || norm.contains("7 दिन") || norm.contains("सात दिन") || norm.contains("week") -> HisabPeriod.LAST_7_DAYS
            norm.contains("पिछले महीने") || norm.contains("पिछला महीना") || norm.contains("गत माह") || norm.contains("बीते महीने") || norm.contains("last month") -> HisabPeriod.LAST_MONTH
            norm.contains("महीने") || norm.contains("महीना") || norm.contains("माह") || norm.contains("month") -> HisabPeriod.THIS_MONTH
            norm.contains("30 दिन") || norm.contains("तीस दिन") -> HisabPeriod.LAST_30_DAYS
            norm.contains("अब तक") || norm.contains("पूरा रिकॉर्ड") || norm.contains("all time") -> HisabPeriod.ALL_TIME
            else -> null
        }

        if (norm.contains("आखिरी") || norm.contains("अंतिम") || norm.contains("लास्ट") ||
            norm.contains("पिछला") || norm.contains("last") || norm.contains("latest") ||
            norm.contains("अभी कौन") || norm.contains("अभी किसने")
        ) return ParsedHisabQuery(HisabIntent.LAST_PAYMENT, explicitPeriod ?: HisabPeriod.TODAY)

        if (norm.contains("सबसे बड़ा") || norm.contains("सबसे बडा") || norm.contains("सबसे ज्यादा") ||
            norm.contains("biggest") || norm.contains("highest")
        ) return ParsedHisabQuery(HisabIntent.BIGGEST_PAYMENT, explicitPeriod ?: HisabPeriod.TODAY)

        for ((canonicalSource, aliases) in sourceAliases) {
            if (aliases.any { norm.contains(it) }) {
                return ParsedHisabQuery(HisabIntent.SOURCE_SUMMARY, explicitPeriod ?: HisabPeriod.TODAY, targetSource = canonicalSource)
            }
        }

        val remainingTokens = norm.split(" ").map { it.trim() }
            .filter { tok -> tok.length >= 2 && tok !in queryNoiseWords && !tok.all { it.isDigit() } }
        if (remainingTokens.isNotEmpty() && remainingTokens.size <= 3) {
            return ParsedHisabQuery(HisabIntent.PAYER_SUMMARY, explicitPeriod ?: HisabPeriod.ALL_TIME, targetName = remainingTokens.joinToString(" "))
        }

        val resolvedPeriod = explicitPeriod ?: HisabPeriod.TODAY
        if ((norm.contains("कितने पेमेंट") || norm.contains("कितने ग्राहक") || norm.contains("how many")) &&
            !norm.contains("पैसे") && !norm.contains("रुपये")
        ) return ParsedHisabQuery(HisabIntent.COUNT_ONLY, resolvedPeriod)

        val asksDebit = norm.contains("कटे") || norm.contains("कटा") || norm.contains("काटे") ||
            norm.contains("गया") || norm.contains("गए") || norm.contains("डेबिट") || norm.contains("debit")
        val asksCredit = norm.contains("आया") || norm.contains("आए") || norm.contains("आये") ||
            norm.contains("मिले") || norm.contains("प्राप्त") || norm.contains("क्रेडिट") ||
            norm.contains("कलेक्शन") || norm.contains("कमाई") || norm.contains("credit")

        val intent = when {
            asksDebit && !asksCredit -> HisabIntent.DEBIT_ONLY
            asksCredit && !asksDebit && !norm.contains("हिसाब") -> HisabIntent.CREDIT_ONLY
            else -> HisabIntent.SUMMARY
        }
        return ParsedHisabQuery(intent, resolvedPeriod)
    }
}

object VoiceHisabAssistant {
    private fun dateKeyOffset(daysOffset: Int): String {
        val cal = Calendar.getInstance(); cal.add(Calendar.DAY_OF_YEAR, daysOffset)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    }

    private fun dateRangeFor(period: HisabPeriod): Pair<String?, String?> {
        val today = dateKeyOffset(0)
        return when (period) {
            HisabPeriod.TODAY -> Pair(today, today)
            HisabPeriod.YESTERDAY -> { val y = dateKeyOffset(-1); Pair(y, y) }
            HisabPeriod.DAY_BEFORE_YESTERDAY -> { val d = dateKeyOffset(-2); Pair(d, d) }
            HisabPeriod.LAST_7_DAYS -> Pair(dateKeyOffset(-6), today)
            HisabPeriod.LAST_30_DAYS -> Pair(dateKeyOffset(-29), today)
            HisabPeriod.THIS_MONTH -> {
                val cal = Calendar.getInstance(); cal.set(Calendar.DAY_OF_MONTH, 1)
                Pair(SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time), today)
            }
            HisabPeriod.LAST_MONTH -> {
                val cal = Calendar.getInstance(); cal.add(Calendar.MONTH, -1); cal.set(Calendar.DAY_OF_MONTH, 1)
                val first = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
                cal.set(Calendar.DAY_OF_MONTH, cal.getActualMaximum(Calendar.DAY_OF_MONTH))
                Pair(first, SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time))
            }
            HisabPeriod.ALL_TIME -> Pair(null, null)
        }
    }

    private fun formatRupeesSpeech(paise: Long, isHindi: Boolean): String {
        val rupees = paise / 100L; val rem = (paise % 100L).toInt()
        return when {
            rupees == 0L && rem == 0 -> if (isHindi) "0 रुपये" else "zero rupees"
            rupees == 0L -> if (isHindi) "$rem पैसे" else "$rem paise"
            rem > 0 -> if (isHindi) "$rupees रुपये $rem पैसे" else "$rupees rupees and $rem paise"
            else -> if (isHindi) "$rupees रुपये" else "$rupees rupees"
        }
    }

    private fun formatRupeesDisplay(paise: Long): String =
        if (paise % 100L == 0L) "₹${paise / 100L}" else String.format(Locale.US, "₹%.2f", paise / 100.0)

    fun answerQuestion(context: Context, spokenText: String): VoiceHisabAnswer {
        val db = SoundboxDatabase.getInstance(context)
        val q = VoiceHisabParser.parse(spokenText)
        val (startDate, endDate) = dateRangeFor(q.period)
        val timeFmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())

        return when (q.intent) {
            HisabIntent.LAST_PAYMENT -> {
                val last = db.getLastPayment(onlyCredit = true) ?: return VoiceHisabAnswer(
                    "आखिरी पेमेंट", "अभी तक कोई पेमेंट रिकॉर्ड नहीं मिला।",
                    "अभी तक कोई पेमेंट रिकॉर्ड नहीं है", "No payment record found yet"
                )
                val hiAmt = formatRupeesSpeech(last.amountPaise, true)
                val enAmt = formatRupeesSpeech(last.amountPaise, false)
                val payerHi = if (last.payer.isNotBlank()) "${last.payer} से " else ""
                val payerEn = if (last.payer.isNotBlank()) " from ${last.payer}" else ""
                val body = buildString {
                    append("• रकम: +${formatRupeesDisplay(last.amountPaise)}\n• स्रोत: ${last.source}\n")
                    if (last.payer.isNotBlank()) append("• ग्राहक: ${last.payer}\n")
                    append("• समय: ${timeFmt.format(Date(last.timestamp))}")
                }
                VoiceHisabAnswer("आखिरी पेमेंट", body, "आखिरी पेमेंट ${payerHi}$hiAmt का ${last.source} से आया था", "Last payment was $enAmt$payerEn via ${last.source}")
            }

            HisabIntent.BIGGEST_PAYMENT -> {
                val big = db.getBiggestCreditPayment(startDate, endDate) ?: return VoiceHisabAnswer(
                    "सबसे बड़ा पेमेंट", "${q.period.hindiLabel} कोई पेमेंट नहीं आया",
                    "${q.period.hindiLabel} कोई पेमेंट नहीं आया", "No payment found ${q.period.englishLabel}"
                )
                val hiAmt = formatRupeesSpeech(big.amountPaise, true)
                val enAmt = formatRupeesSpeech(big.amountPaise, false)
                val payerHi = if (big.payer.isNotBlank()) "${big.payer} से " else ""
                val body = buildString {
                    append("• अवधि: ${q.period.hindiLabel}\n• रकम: +${formatRupeesDisplay(big.amountPaise)}\n")
                    if (big.payer.isNotBlank()) append("• ग्राहक: ${big.payer}\n")
                    append("• स्रोत: ${big.source} (${timeFmt.format(Date(big.timestamp))})")
                }
                VoiceHisabAnswer("सबसे बड़ा पेमेंट", body, "${q.period.hindiLabel} सबसे बड़ा पेमेंट ${payerHi}$hiAmt का आया है", "Biggest payment ${q.period.englishLabel} is $enAmt")
            }

            HisabIntent.SOURCE_SUMMARY -> {
                val src = q.targetSource ?: "UPI"
                val stats = db.getSourceSummary(src, startDate, endDate)
                val hiAmt = formatRupeesSpeech(stats.creditPaise, true)
                val enAmt = formatRupeesSpeech(stats.creditPaise, false)
                val hi = if (stats.creditCount == 0) "${q.period.hindiLabel} $src से कोई पेमेंट नहीं आया"
                else "${q.period.hindiLabel} $src से ${stats.creditCount} पेमेंट में कुल $hiAmt आए हैं"
                val body = "• अवधि: ${q.period.hindiLabel}\n• स्रोत: $src\n• आया: ${formatRupeesDisplay(stats.creditPaise)} (${stats.creditCount} पेमेंट)\n• गया: ${formatRupeesDisplay(stats.debitPaise)}"
                VoiceHisabAnswer("$src का हिसाब", body, hi, "${q.period.englishLabel}, $enAmt received via $src in ${stats.creditCount} payments")
            }

            HisabIntent.PAYER_SUMMARY -> {
                val name = q.targetName ?: ""
                val matched = db.findPaymentsByPayerPhonetic(name, startDate, endDate)
                val credits = matched.filter { it.isCredit }
                if (credits.isEmpty()) {
                    val hi = "${q.period.hindiLabel} $name से कोई पेमेंट प्राप्त नहीं हुआ"
                    return VoiceHisabAnswer("ग्राहक हिसाब: $name", hi, hi, "No credit received from $name ${q.period.englishLabel}")
                }
                val totalCredit = credits.sumOf { it.amountPaise }
                val latest = credits.first()
                val hiAmt = formatRupeesSpeech(totalCredit, true)
                val enAmt = formatRupeesSpeech(totalCredit, false)
                val hi = if (credits.size == 1) "${q.period.hindiLabel} $name ने 1 बार में $hiAmt दिए हैं"
                else "${q.period.hindiLabel} $name ने ${credits.size} बार में कुल $hiAmt दिए हैं"
                val recentLines = credits.take(5).joinToString("\n") { r ->
                    "${timeFmt.format(Date(r.timestamp))} • +${formatRupeesDisplay(r.amountPaise)} (${r.source}) • ${r.payer}"
                }
                val body = "• खोजा गया नाम: $name (${latest.payer})\n• कुल आया: ${formatRupeesDisplay(totalCredit)} (${credits.size} पेमेंट)\n\nहाल की एंट्री:\n$recentLines"
                VoiceHisabAnswer("ग्राहक हिसाब: ${latest.payer}", body, hi, "$name paid $enAmt across ${credits.size} payments ${q.period.englishLabel}")
            }

            HisabIntent.COUNT_ONLY -> {
                val stats = db.getPeriodSummary(startDate, endDate)
                val hiAmt = formatRupeesSpeech(stats.creditPaise, true)
                val hi = "${q.period.hindiLabel} कुल ${stats.creditCount} पेमेंट आए हैं, जिनकी कुल रकम $hiAmt है"
                val body = "• अवधि: ${q.period.hindiLabel}\n• कुल पेमेंट: ${stats.creditCount}\n• कुल रकम: ${formatRupeesDisplay(stats.creditPaise)}"
                VoiceHisabAnswer("पेमेंट गिनती", body, hi, "${stats.creditCount} payments received ${q.period.englishLabel}, totaling ${formatRupeesSpeech(stats.creditPaise, false)}")
            }

            HisabIntent.DEBIT_ONLY -> {
                val stats = db.getPeriodSummary(startDate, endDate)
                val hiDebit = formatRupeesSpeech(stats.debitPaise, true)
                val hi = if (stats.debitCount == 0) "${q.period.hindiLabel} खाते से कोई पैसा नहीं कटा"
                else "${q.period.hindiLabel} कुल ${stats.debitCount} बार में $hiDebit कटे हैं"
                val body = "• अवधि: ${q.period.hindiLabel}\n• कुल गया (Debit): ${formatRupeesDisplay(stats.debitPaise)} (${stats.debitCount} ट्रांज़ैक्शन)"
                VoiceHisabAnswer("${q.period.hindiLabel} का खर्च", body, hi, "${formatRupeesSpeech(stats.debitPaise, false)} debited ${q.period.englishLabel}")
            }

            HisabIntent.CREDIT_ONLY -> {
                val stats = db.getPeriodSummary(startDate, endDate)
                val hiCredit = formatRupeesSpeech(stats.creditPaise, true)
                val hi = if (stats.creditCount == 0) "${q.period.hindiLabel} अभी कोई पेमेंट नहीं आया है"
                else "${q.period.hindiLabel} कुल ${stats.creditCount} पेमेंट में $hiCredit आए हैं"
                val body = "• अवधि: ${q.period.hindiLabel}\n• कुल आया (Credit): ${formatRupeesDisplay(stats.creditPaise)} (${stats.creditCount} पेमेंट)"
                VoiceHisabAnswer("${q.period.hindiLabel} की कमाई", body, hi, "${formatRupeesSpeech(stats.creditPaise, false)} received ${q.period.englishLabel} in ${stats.creditCount} payments")
            }

            HisabIntent.SUMMARY -> {
                val stats = db.getPeriodSummary(startDate, endDate)
                val hiCredit = formatRupeesSpeech(stats.creditPaise, true)
                val hiDebit = formatRupeesSpeech(stats.debitPaise, true)
                val hi = if (stats.creditCount == 0 && stats.debitCount == 0) "${q.period.hindiLabel} कोई लेन-देन रिकॉर्ड नहीं है"
                else buildString {
                    append("${q.period.hindiLabel} ${stats.creditCount} पेमेंट में कुल $hiCredit आए हैं")
                    if (stats.debitPaise > 0L) append(", और $hiDebit कटे हैं")
                }
                val body = "• अवधि: ${q.period.hindiLabel}\n• कुल आया (Credit): ${formatRupeesDisplay(stats.creditPaise)} (${stats.creditCount} पेमेंट)\n• कुल गया (Debit): ${formatRupeesDisplay(stats.debitPaise)} (${stats.debitCount} ट्रांज़ैक्शन)"
                VoiceHisabAnswer("${q.period.hindiLabel} का हिसाब", body, hi, "${q.period.englishLabel}, ${formatRupeesSpeech(stats.creditPaise, false)} received in ${stats.creditCount} payments")
            }
        }
    }
}
