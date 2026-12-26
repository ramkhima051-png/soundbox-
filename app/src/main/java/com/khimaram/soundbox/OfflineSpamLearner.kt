package com.khimaram.soundbox

import android.content.Context
import java.util.Locale
import java.util.regex.Pattern
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

data class AiTokenStat(val spamCount: Int, val realCount: Int)
data class AiModelSnapshot(val spamDocs: Int, val realDocs: Int, val tokens: Map<String, AiTokenStat>)
data class SpamPrediction(val isSpam: Boolean, val spamScore: Double, val matchedHints: List<String>)

object OfflineSpamModel {
    private val urlPattern = Pattern.compile("https?://\\S+|www\\.\\S+", Pattern.CASE_INSENSITIVE)
    private val wordPattern = Pattern.compile("[\\p{L}\\p{M}]{3,24}")
    private val senderTailStripRegex = Regex("\\s*(?:\\(\\s*sim\\s*[12]?\\s*\\)|\\[\\s*sim\\s*[12]?\\s*\\]|[•|].*)$", RegexOption.IGNORE_CASE)

    private val neutralStopwords = setOf(
        "the", "and", "for", "your", "you", "from", "with", "has", "been", "was", "are",
        "this", "that", "have", "not", "into", "via", "ref", "refno", "utr", "rrn", "txn",
        "transaction", "date", "time", "avl", "bal", "balance", "available", "dear", "customer",
        "user", "account", "acct", "bank", "upi", "imps", "neft", "rtgs", "inr", "rupees",
        "credited", "debited", "deducted", "received", "paid", "sent", "transferred", "payment",
        "money", "amount", "total", "alert", "sms", "msg", "info", "call", "help", "dispute",
        "आपके", "खाते", "खाता", "अकाउंट", "बैंक", "रुपये", "रुपए", "प्राप्त", "हुए", "हुआ",
        "आए", "कटे", "जमा", "क्रेडिट", "डेबिट", "पेमेंट", "भुगतान", "द्वारा", "बैलेंस", "शेष",
        "यूपीआई", "मैसेज", "नोट", "ग्राहक", "राशि", "रकम", "आपको", "आपने", "किया", "गया"
    )

    private val ignoredSenderKeys = setOf(
        "sms", "upi", "messages", "truecaller", "phonepe", "gpay", "paytm", "bharatpe",
        "postpe", "bhim", "amazonpay", "cred", "navi", "supermoney", "mobikwik",
        "freecharge", "fampay", "slice", "sbipay", "hdfc", "icici", "axis", "bob",
        "pnb", "canara", "kotak", "unionbank", "idfc", "indusind", "ippb", "federal",
        "airtelpay", "jiopay"
    )

    private val preloadedSpamTokens: Map<String, AiTokenStat> = buildMap {
        val seedWords = listOf(
            "rummy", "rummycircle", "fantasy", "jackpot", "ludo", "poker", "betting", "casino",
            "winzo", "zupee", "junglee", "mpl", "teenpatti", "winnings", "contest", "tournament",
            "spin", "dream", "my11circle", "play_rummy", "fantasy_cricket", "win_cash",
            "preapproved", "disbursal", "sanctioned", "eligibility", "cibil", "demat", "intraday",
            "trading", "crypto", "mutual", "policy", "loan", "instant_loan", "personal_loan",
            "credit_limit", "apply_now",
            "voucher", "coupon", "scratch", "cashback", "supercoins", "loyalty", "promo",
            "promotional", "discount", "congratulations", "unlocked", "claim", "redeem",
            "expires", "expiring", "bonus", "reward", "rewards", "lottery", "lucky",
            "zepto", "blinkit", "swiggy", "zomato", "myntra", "meesho", "flipkart", "nykaa",
            "ajio", "bigbasket", "postpaid", "paylater", "lazypay", "simpl", "claim_now",
            "scratch_card", "gift_card", "limited_offer",
            "लॉटरी", "इनाम", "बोनस", "कैशबैक", "वाउचर", "कूपन", "डिस्काउंट", "स्क्रैच",
            "ऑफर", "लोन", "बधाई", "रमी", "जीते", "जीता", "क्लेम", "मुफ्त"
        )
        for (word in seedWords) put(word, AiTokenStat(spamCount = 4, realCount = 0))
    }

    fun isPreloadedToken(token: String): Boolean = token in preloadedSpamTokens

    fun isSafeAutoLearnSpamReason(reason: String): Boolean {
        val r = reason.lowercase(Locale.ROOT)
        return r.contains("प्रोमो") || r.contains("लोन") || r.contains("कैशबैक") ||
            r.contains("ऑफर") || r.contains("ऑफ़र") || r.contains("टिकट") ||
            r.contains("पोस्टपेड") || r.contains("कस्टम ब्लॉक")
    }

    fun extractFeatures(sender: String?, text: String, includeSender: Boolean = true): List<String> {
        val features = LinkedHashSet<String>()
        if (includeSender) {
            val cleanSender = sender?.trim()?.replace(senderTailStripRegex, "")
                ?.lowercase(Locale.ROOT)?.replace(Regex("[^a-z0-9-]"), "")?.trim('-').orEmpty()
            val compactSender = cleanSender.replace("-", "")
            if (cleanSender.length >= 3 && cleanSender !in ignoredSenderKeys && compactSender !in ignoredSenderKeys) {
                features.add("snd:$cleanSender")
            }
        }
        val noUrls = urlPattern.matcher(PaymentParser.normalizeMessageText(text)).replaceAll(" ")
        val words = mutableListOf<String>()
        val matcher = wordPattern.matcher(noUrls)
        while (matcher.find()) {
            val w = matcher.group().lowercase(Locale.ROOT)
            if (w !in neutralStopwords) { words.add(w); features.add(w) }
        }
        for (i in 0 until minOf(words.size - 1, 20)) {
            if (words[i] != words[i + 1]) features.add("${words[i]}_${words[i + 1]}")
        }
        return features.take(40)
    }

    fun predict(
        snapshot: AiModelSnapshot,
        sender: String?,
        text: String,
        isMerchantApp: Boolean = false,
        hasUtr: Boolean = false
    ): SpamPrediction {
        val features = extractFeatures(sender, text, includeSender = true)
        if (features.isEmpty()) return SpamPrediction(false, 0.0, emptyList())

        val scored = mutableListOf<Triple<String, Double, Boolean>>()
        var senderSpamMatched = false
        var positiveSpamFeatures = 0

        for (feat in features) {
            val seed = preloadedSpamTokens[feat]
            val learned = snapshot.tokens[feat]
            if (seed == null && learned == null) continue
            val spamCount = (seed?.spamCount ?: 0) + (learned?.spamCount ?: 0)
            val realCount = (seed?.realCount ?: 0) + (learned?.realCount ?: 0)
            val isSender = feat.startsWith("snd:")
            val p = ((spamCount + 0.5) / (spamCount + realCount + 1.0)).coerceIn(0.03, 0.97)
            val weight = when { isSender -> 2.0; feat.contains("_") -> 1.15; else -> 1.0 }
            val contribution = ln(p / (1.0 - p)) * weight
            if (contribution > 0.45) {
                positiveSpamFeatures++
                if (isSender && spamCount >= 2 && realCount == 0) senderSpamMatched = true
            }
            scored.add(Triple(feat, contribution, isSender))
        }
        if (scored.isEmpty()) return SpamPrediction(false, 0.0, emptyList())

        val top = scored.sortedByDescending { abs(it.second) }.take(8)
        val totalLogOdds = -1.2 + top.sumOf { it.second }
        val prob = 1.0 / (1.0 + exp(-totalLogOdds.coerceIn(-20.0, 20.0)))
        val hints = top.filter { it.second > 0.45 }.take(3).map { it.first.removePrefix("snd:") }

        val minFeatures = if (hasUtr || isMerchantApp) 3 else 2
        val threshold = when { hasUtr -> 0.96; isMerchantApp -> 0.94; else -> 0.85 }
        val enoughEvidence = positiveSpamFeatures >= minFeatures || (senderSpamMatched && !hasUtr && !isMerchantApp)
        return SpamPrediction(enoughEvidence && prob >= threshold, prob, hints)
    }
}

object OfflineSpamLearner {
    private const val PREF_AI_ENABLED = "ai_spam_filter_enabled"
    private val cacheLock = Any()
    @Volatile private var cachedSnapshot: AiModelSnapshot? = null

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE).getBoolean(PREF_AI_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE).edit().putBoolean(PREF_AI_ENABLED, enabled).apply()
    }

    private fun getSnapshot(context: Context): AiModelSnapshot {
        cachedSnapshot?.let { return it }
        return synchronized(cacheLock) {
            cachedSnapshot ?: SoundboxDatabase.getInstance(context).loadAiSnapshot().also { cachedSnapshot = it }
        }
    }

    private fun invalidateCache() = synchronized(cacheLock) { cachedSnapshot = null }

    fun evaluate(context: Context, sender: String?, text: String, isMerchantApp: Boolean = false, hasUtr: Boolean = false): SpamPrediction {
        if (!isEnabled(context)) return SpamPrediction(false, 0.0, emptyList())
        return OfflineSpamModel.predict(getSnapshot(context), sender, text, isMerchantApp, hasUtr)
    }

    fun autoLearnReal(context: Context, sender: String?, text: String, hasUtr: Boolean, isMerchantApp: Boolean) {
        if (!isEnabled(context) || (!hasUtr && !isMerchantApp)) return
        val appCtx = context.applicationContext
        PaymentHelper.runBackground {
            val snap = getSnapshot(appCtx)
            val relevant = OfflineSpamModel.extractFeatures(sender, text, includeSender = true).filter { feat ->
                feat.startsWith("snd:") || OfflineSpamModel.isPreloadedToken(feat) || snap.tokens.containsKey(feat)
            }
            if (relevant.isNotEmpty()) {
                SoundboxDatabase.getInstance(appCtx).trainAiTokens(relevant, isSpam = false, weight = 1)
                invalidateCache()
            }
        }
    }

    fun autoLearnSpam(context: Context, sender: String?, text: String, blockReason: String) {
        if (!isEnabled(context) || !OfflineSpamModel.isSafeAutoLearnSpamReason(blockReason)) return
        val appCtx = context.applicationContext
        PaymentHelper.runBackground {
            val allowSender = !PaymentParser.isVerifiedBankSmsNotificationSender(sender)
            val features = OfflineSpamModel.extractFeatures(sender, text, includeSender = allowSender)
            if (features.isNotEmpty()) {
                SoundboxDatabase.getInstance(appCtx).trainAiTokens(features, isSpam = true, weight = 1)
                invalidateCache()
            }
        }
    }
}
