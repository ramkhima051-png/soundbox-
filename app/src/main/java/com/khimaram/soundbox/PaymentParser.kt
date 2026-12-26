package com.khimaram.soundbox

import java.util.Locale
import java.util.regex.Pattern
import kotlin.math.roundToLong

enum class PaymentType { CREDIT, DEBIT, NONE }

enum class SourceKind { PHONEPE, GPAY, PAYTM, BHARATPE, BANK_SMS, OTHER_UPI }

data class ParseDiagnosis(
    val type: PaymentType,
    val amount: String?,
    val utr: String?,
    val payer: String?,
    val reason: String
)

object PaymentParser {

    private val otpDisclaimerStripPattern = Pattern.compile(
        "\\b(?:never|do\\s+not|don'?t|pls\\s+do\\s+not|please\\s+do\\s+not|beware\\s+of|keep(?:\\s+your)?|bank\\s+never\\s+asks?(?:\\s+for)?)\\b[^.\\n]{0,65}\\b(?:otp|pin|cvv)\\b(?!\\s*(?:is|:|-)?\\s*[0-9]{4,8}\\b)[^.\\n]*|\\b(?:otp|pin|cvv)(?:[/,\\s]*(?:otp|pin|cvv))*(?!\\s*(?:is|:|-)?\\s*[0-9]{4,8}\\b)[^.\\n]{0,40}?\\b(?:should\\s+not|must\\s+not|not\\s+to|never)\\s+be\\s+shared\\b[^.\\n]*",
        Pattern.CASE_INSENSITIVE
    )
    private val hindiOtpDisclaimerStripPattern = Pattern.compile(
        "(?:कृपया\\s+)?(?:अपना\\s+)?(?:किसी\\s*(?:के\\s*साथ|को\\s*भी|को)\\s*)?(?:अपना\\s*)?(?:otp|ओटीपी|pin|पिन|cvv)(?:[/,\\s]*(?:otp|ओटीपी|pin|पिन|cvv))*(?!\\s*[:\\-]?\\s*[0-9]{4,8}\\b)[^.\\n।]{0,45}?(?:साझा\\s*न\\s*करें|शेयर\\s*न\\s*करें|न\\s*बताएं|न\\s*बताएँ|मत\\s*बताएं|मत\\s*बताएँ|गोपनीय\\s*रखें)[^.\\n।]*",
        Pattern.CASE_INSENSITIVE
    )
    private val helplineFooterStripPattern = Pattern.compile(
        "(?:for|in\\s+case\\s+of|if\\s+any|report)\\s+[^.\\n]{0,45}\\b(?:failed|refund|reversal|dispute|unauthorized|unauthorised|fraud)\\b[^.\\n]{0,45}\\b(?:call|sms|visit|contact|report|dial|helpline|support|toll[\\-\\s]?free|1800|1930)\\b[^.\\n]*",
        Pattern.CASE_INSENSITIVE
    )
    private val explicitCustomerFromPattern = Pattern.compile(
        "\\breceived\\s+from\\s+(?!you\\b|your\\b)[\\p{L}\\p{M}]{2}",
        Pattern.CASE_INSENSITIVE
    )
    private val strictBillOwnConfirmationPattern = Pattern.compile(
        "\\b(?:we(?:'ve|\\s+have)?\\s+received|received\\s+your\\s+payment|(?:towards|against|for)\\s+your\\b|credit\\s+card\\b)",
        Pattern.CASE_INSENSITIVE
    )
    private val userNoteClausePattern = Pattern.compile(
        "(?:\\n|\\s*[•|]\\s*|\\s+)(?:note|message|msg|comment|memo|नोट|मैसेज)\\s*[:\\-]\\s*[^\\n]+",
        Pattern.CASE_INSENSITIVE
    )

    private val notifSummaryTailStripRegex = Regex(
        "\\s*(?:\\(\\s*sim\\s*[12]?\\s*\\)|\\[\\s*sim\\s*[12]?\\s*\\]|[•|\\-]\\s*sim\\s*[12]?|[•|]\\s*(?:₹|rs\\.?|inr\\.?|credited|debited|paid|received|transaction|alert|sms|verified|[0-9]).*)$",
        RegexOption.IGNORE_CASE
    )
    private val strictDltSenderRegex = Regex("^[A-Z]{2}-[A-Z0-9]{3,9}(?:-[STG])?$")
    private val strictDltWithCategoryRegex = Regex("^[A-Z]{2}-[A-Z0-9]{3,9}-[STG]$")
    private val commonContactTitlePrefixes = setOf(
        "MR", "MS", "DR", "OM", "MY", "SH", "SK", "PK", "RK", "AK", "VK", "MK",
        "DK", "NK", "BK", "GK", "HK", "JK", "LK", "TK", "UK", "KR", "SR", "JR"
    )
    private val genericSmsSummaryTitleRegex = Regex(
        "^(?:messages?|messaging|sms|truecaller|संदेश|[0-9]+\\s+(?:new|unread)?\\s*(?:messages?|sms|संदेश|नए\\s*संदेश))$",
        RegexOption.IGNORE_CASE
    )
    private val knownBankDltCodes = setOf(
        "hdfcbk", "sbiinb", "sbipsg", "sbiums", "cbssbi", "sbiupi", "sbisec",
        "icicib", "axisbk", "kotakb", "pnbsms", "pnbupi", "bobsms", "bobtxn", "bobupi",
        "canbnk", "unionb", "ubisms", "idfcfb", "indusb", "yesbnk", "fedbnk",
        "boiind", "iobchn", "ippbmb", "aubank", "rblbnk", "mahabk", "ucobnk",
        "centbk", "indbnk", "paytmb", "pytmbk", "airbnk", "jiobnk", "jiopay", "finobk",
        "rmgbbk", "brkgbb", "idbibk", "sibsms", "kvbsms", "cubsms", "dcbbnk",
        "dbsbnk", "bandhn", "psbsms", "eqtasb", "ujjvn", "csbbnk", "tmbsms"
    )
    private val nonBankDltEntityCodes = setOf(
        "jioinf", "jiofbr", "jiomsg", "airinf", "vicare", "bsnlin",
        "zomato", "swiggy", "flpkrt", "flipkt", "myntra", "meesho", "ajio", "nykaa",
        "zepto", "blinkt", "bigbsk", "olacab", "olaind", "uberin", "rapido",
        "dream1", "drmevn", "my11cr", "rummyc", "rummyg", "junglr", "zupee", "winzog",
        "mplgam", "tatapl", "dishtv", "sundth", "lazypa", "simplp", "irctc", "bookmy"
    )
    private val verifiedSenderSuffixStripRegex = Regex(
        "\\s*(?:\\([^)]{1,18}\\)|[•|\\-:]\\s*(?:sms|verified|bank|alerts?|upi|notifications?|services?|info)|\\b(?:alerts?|upi|sms|notifications?|services?|info)\\b).*$",
        RegexOption.IGNORE_CASE
    )
    private val knownVerifiedBankSenders = setOf(
        "sbi", "state bank", "state bank of india", "hdfc", "hdfc bank",
        "icici", "icici bank", "axis", "axis bank", "kotak", "kotak bank",
        "kotak mahindra bank", "pnb", "punjab national bank", "bob", "bank of baroda",
        "canara", "canara bank", "union bank", "union bank of india", "boi", "bank of india",
        "idfc", "idfc first", "idfc first bank", "indusind", "indusind bank",
        "yes bank", "federal bank", "ippb", "india post payments bank",
        "rbl", "rbl bank", "au bank", "au small finance bank", "bandhan bank",
        "iob", "indian overseas bank", "indian bank", "central bank", "central bank of india",
        "uco", "uco bank", "punjab & sind bank", "paytm payments bank", "airtel payments bank",
        "jio payments bank", "fino payments bank", "dbs bank", "idbi", "idbi bank",
        "south indian bank", "sib", "karnataka bank", "karur vysya bank", "kvb",
        "city union bank", "maharashtra bank", "bank of maharashtra",
        "rmgb", "brkgb", "equitas", "ujjivan", "dcb", "dcb bank", "tmb", "csb",
        "esaf", "jana bank", "suryoday", "nsdl payments bank", "saraswat bank", "cosmos bank"
    )

    private val balanceStripPattern = Pattern.compile(
        "(?:(?:avl\\.?|avlbl\\.?|avail(?:able)?|closing|clear|curr(?:ent)?|new|updated|remaining|total|net|a/c|\\bac)\\s*bal(?:ance)?\\.?|(?:avl\\.?|avlbl\\.?|avail(?:able)?|remaining|closing)\\s*(?:amt\\.?|amount)|\\bbal(?:ance)?\\.?|(?:avl\\.?|avlbl\\.?|avail(?:able)?|credit|total)\\s*(?:lmt|limit)|(?:कुल\\s+|उपलब्ध\\s+)?(?:बैलेंस|शेष(?:\\s*राशि)?|बकाया\\s*(?:राशि|बैलेंस)))(?:\\s+after\\s+(?:this\\s+)?(?:txn\\.?|transaction|debit|credit))?(?:\\s+(?:in|of|for)\\s+(?:your\\s+)?(?:[A-Za-z]+\\s+){0,3}(?:a/c|acct\\.?|account|\\bac\\b)(?:\\s*(?:no\\.?|ending(?:\\s+(?:with|in))?|bearing|linked))?\\s*[xX*0-9.\\-]{0,18})?(?:\\s+(?:as\\s+)?(?:on|of|at)\\s+[0-9A-Za-z/\\-:.,() ]{3,36}?)?\\s*(?:is(?:\\s+now)?|now|of|:|-)?\\s*\\(?\\s*(?:(?<![\\p{L}\\p{M}])(?:cr|dr)\\.?(?![\\p{L}\\p{M}])\\s*\\)?\\s*[:\\-]?\\s*)?-?\\s*(?:(?:₹|(?<![\\p{L}\\p{M}])(?:Rs\\.?|Re\\.?|INR\\.?|रुपये|रुपए|रु\\.?)(?![\\p{L}\\p{M}]))\\s*\\)?\\s*[:\\-+ ]?\\s*-?\\s*)?[0-9,]+(?:\\.[0-9]{1,2})?(?:/-)?(?:\\s*(?:₹|(?:Rs\\.?|Re\\.?|INR\\.?|रुपये|रुपए|रु\\.?)(?![\\p{L}\\p{M}])))?(?:\\s*\\(?\\s*(?<![\\p{L}\\p{M}])(?:cr|dr)\\.?(?![\\p{L}\\p{M}])\\s*\\)?)?\\s*\\)?(?!\\s*(?:has\\s+been\\s+|is\\s+|was\\s+)?(?:credited|debited|deducted|received)\\b)",
        Pattern.CASE_INSENSITIVE
    )
    private val balanceBeforeStripPattern = Pattern.compile(
        "(?:₹|(?<![\\p{L}\\p{M}])(?:Rs\\.?|Re\\.?|INR\\.?|रुपये|रुपए|रु\\.?)(?![\\p{L}\\p{M}]))\\s*[:\\-+]?\\s*-?\\s*[0-9,]+(?:\\.[0-9]{1,2})?(?:/-)?(?:\\s*\\(?\\s*(?<![\\p{L}\\p{M}])(?:cr|dr)\\.?(?![\\p{L}\\p{M}])\\s*\\)?)?\\s+(?:is\\s+(?:now\\s+)?)?(?:the\\s+|your\\s+)?(?:(?:avl\\.?|avlbl\\.?|avail(?:able)?|closing|clear|curr(?:ent)?|updated|total|net|a/c)\\s*)?bal(?:ance)?\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val summaryAmountStripPattern = Pattern.compile(
        "(?:(?:today'?s?|daily)\\s+(?:total\\s+)?(?:collection|sales|earnings|total)|\\btotal\\s+(?:today|collection)|आज\\s*का\\s*(?:कुल|टोटल|कलेक्शन))\\s*(?:is|of|:|-)?\\s*(?:₹|(?<![\\p{L}\\p{M}])(?:Rs\\.?|Re\\.?|INR\\.?|रुपये|रुपए|रु\\.?)(?![\\p{L}\\p{M}]))?\\s*[:\\-+]?\\s*[0-9,]+(?:\\.[0-9]{1,2})?(?:/-)?",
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
        "\\b(?:credited|debited|deducted|credit|debit)\\s+(?:by|with|of|for)\\s+\\+?\\s*([0-9,]+(?:\\.[0-9]{1,2})?)(?:/-|(?![\\-/:0-9\\p{L}%]))(?!\\s*(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec|am|pm|hrs?|mins?|secs?|days?|months?|years?|new|messages?|payments?|txns?|transactions?|points?|coins?|vouchers?|coupons?|alerts?|attachments?|files?|photos?|updates?)\\b)",
        Pattern.CASE_INSENSITIVE
    )
    private val fallbackBeforeVerbAmountPattern = Pattern.compile(
        "(?<![0-9./\\-:\\p{L}*])([0-9,]+(?:\\.[0-9]{1,2})?)(?:/-)?\\s+(?:(?:has\\s+been|is|was)\\s+)?(?:credited|debited|deducted)\\b",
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
        "\\b(?:you\\s+(?:have\\s+)?)?received\\s+(?:₹|rs\\.?|re\\.?|inr\\.?|रुपये|रुपए|रु\\.?)",
        Pattern.CASE_INSENSITIVE
    )
    private val amountBeforeReceivedPattern = Pattern.compile(
        "(?:₹|(?<![\\p{L}\\p{M}])(?:rs\\.?|re\\.?|inr\\.?|रुपये|रुपए|रु\\.?)(?![\\p{L}\\p{M}]))\\s*[:\\-+]?\\s*[0-9,]+(?:\\.[0-9]{1,2})?(?:/-)?\\s+(?:has\\s+been\\s+|is\\s+)?received\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val receivedInSelfAccountPattern = Pattern.compile(
        "\\breceived\\s+(?:in|into|to)\\s+(?:your\\s+)?(?:[a-z]+\\s+){0,3}(?:a/c|acct\\.?|account|\\bac\\b|bank|upi|wallet)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val nonPaymentReceivedPattern = Pattern.compile(
        "\\b(?:complaint|dispute|grievance|ticket|query|service\\s+request|cheque\\s+book|kyc|document|application|feedback|enquiry|inquiry)\\b",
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
        "^([\\p{L}\\p{M}][\\p{L}\\p{M} .&'/]{1,32}?)[ \\t]+(?:has[ \\t]+)?received[ \\t]+(?:₹|rs\\.?|re\\.?|inr\\.?)[ \\t]*\\+?[ \\t]*[0-9]",
        Pattern.CASE_INSENSITIVE or Pattern.MULTILINE
    )
    private val namedPersonPaidSentPattern = Pattern.compile(
        "^([\\p{L}\\p{M}][\\p{L}\\p{M} .&']{1,28}?)[ \\t]+(?:has[ \\t]+)?(?:paid|sent)[ \\t]+(?:₹|rs\\.?|re\\.?|inr\\.?)[ \\t]*\\+?[ \\t]*[0-9]",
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
    private val nonPersonPaidSubjectTokens = selfAccountSubjectTokens + setOf(
        "successfully", "just", "instantly", "recently", "already", "auto", "total",
        "transaction", "transfer", "we", "i", "net", "full", "partial", "final",
        "bill", "emi", "order", "rent", "fee", "fees", "recharge", "tax",
        "premium", "subscription", "invoice", "loan", "card", "electricity",
        "water", "gas", "mobile", "broadband", "dth", "fastag", "insurance"
    )
    private val spentDebitPattern = Pattern.compile("\\bspent\\b", Pattern.CASE_INSENSITIVE)
    private val fromYourAccountPattern = Pattern.compile(
        "\\bfrom\\s+your\\s+(?:a/c|acct\\.?|account|\\bac\\b|bank|card|wallet)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val outgoingFromAccountPattern = Pattern.compile(
        "\\b(?:sent|transferred|paid|withdrawn)\\s+from\\s+(?:your\\s+)?(?:[A-Za-z]+\\s+){0,2}(?:a/c\\.?|acct\\.?|account|\\bac\\b|bank|card|wallet)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val outgoingTransferToOtherPattern = Pattern.compile(
        "\\b(?:transferred|sent|paid)\\s+(?:(?:of|rs\\.?|inr\\.?|₹|[0-9,.\\s]){0,22})?to\\s+(?!you\\b|your\\b|self\\b)[\\p{L}\\p{M}]",
        Pattern.CASE_INSENSITIVE
    )
    private val explicitAccountDebitPattern = Pattern.compile(
        "\\b(?:(?:your\\s+)?(?:[A-Za-z]+\\s+){0,3}(?:a/c\\.?|acct\\.?|account|\\bac\\b|card|wallet)(?![A-Za-z])(?:[^.;\\n]|\\.(?=\\s*[0-9xX*]|\\s*(?:ending|bearing|linked|with|in|is|has|was)\\b)){0,55}?\\b(?:debited|deducted)|(?:debited|deducted)\\s+(?:from|in)\\s+(?:your\\s+)?(?:[A-Za-z]+\\s+){0,3}(?:a/c\\.?|acct\\.?|account|\\bac\\b|card|wallet|bank))",
        Pattern.CASE_INSENSITIVE
    )
    private val outgoingBeneficiaryCreditPattern = Pattern.compile(
        "\\b(?:credited|transferred|sent)\\s+to\\s+(?:beneficiary|receiver|recipient|payee|merchant)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val explicitAccountCreditPattern = Pattern.compile(
        "\\b(?:credited\\s+(?:to|in|into)\\s+(?:your\\s+)?(?:[A-Za-z]+\\s+){0,3}(?:a/c\\.?|acct\\.?|account|\\bac\\b|bank)|(?:(?:your\\s+)?(?:[A-Za-z]+\\s+){0,3}(?:a/c\\.?|acct\\.?|account|\\bac\\b)(?![A-Za-z])(?!(?:[^.;\\n]|\\.(?=\\s*[0-9xX*]|\\s*(?:ending|bearing|linked|with|in|is|has|was)\\b)){0,55}?\\b(?:debit|debited|deducted|withdrawn|spent|paid|sent|transferred)\\b)(?:[^.;\\n]|\\.(?=\\s*[0-9xX*]|\\s*(?:ending|bearing|linked|with|in|is|has|was)\\b)){0,55}?\\bcredited)|credited\\s+(?:by|with|for)\\s+(?:₹|rs\\.?|re\\.?|inr\\.?|[0-9]))",
        Pattern.CASE_INSENSITIVE
    )
    private val explicitCreditToYourAccountPattern = Pattern.compile(
        "\\b(?:credited\\s+(?:to|in|into)\\s+your\\s+(?:[A-Za-z]+\\s+){0,3}(?:a/c\\.?|acct\\.?|account|\\bac\\b|bank)|your\\s+(?:[A-Za-z]+\\s+){0,3}(?:a/c\\.?|acct\\.?|account|\\bac\\b)(?![A-Za-z])(?!(?:[^.;\\n]|\\.(?=\\s*[0-9xX*]|\\s*(?:ending|bearing|linked|with|in|is|has|was)\\b)){0,55}?\\b(?:debit|debited|deducted|withdrawn|spent|paid|sent|transferred)\\b)(?:[^.;\\n]|\\.(?=\\s*[0-9xX*]|\\s*(?:ending|bearing|linked|with|in|is|has|was)\\b)){0,55}?\\bcredited)",
        Pattern.CASE_INSENSITIVE
    )
    private val merchantPaidToPattern = Pattern.compile("\\bpaid\\b.{0,55}?\\bto\\b", Pattern.CASE_INSENSITIVE or Pattern.DOTALL)
    private val merchantPlainPaidPattern = Pattern.compile("\\bpaid\\b", Pattern.CASE_INSENSITIVE)
    private val outgoingToBankPattern = Pattern.compile("\\bto\\s+(?:[a-z]+\\s+){0,2}(?:bank|a/c|acct\\.?|account)\\b", Pattern.CASE_INSENSITIVE)
    private val paidSentToPattern = Pattern.compile("\\b(?:paid|sent|transferred|payment\\s+of)\\b.{0,75}?\\bto\\b", Pattern.CASE_INSENSITIVE or Pattern.DOTALL)
    private val nonBankWalletCreditPattern = Pattern.compile(
        "\\b(?:credited|added)\\s+(?:to|in|into)\\s+(?:your\\s+)?(?:[a-z0-9]+\\s+){0,2}(?:zepto|blinkit|swiggy|zomato|myntra|meesho|flipkart|ajio|nykaa|bigbasket|ola|uber|rapido|dream11|my11circle|rummy|rummycircle|junglee|zupee|mpl|winzo|poker|ludo|lazypay|simpl|games?|gaming|shopping|gift\\s*card|gift|promo|promotional|loyalty|postpaid|pay\\s+later)\\s*(?:wallet|cash|balance|money|credits?|account)?\\b|\\b(?:credited|added)\\s+(?:to|in|into)\\s+(?:your\\s+)?(?:zepto|blinkit|swiggy|zomato|myntra|meesho|flipkart|ajio|nykaa|bigbasket|dream11|my11circle|rummy|rummycircle|zupee|mpl|winzo|lazypay|simpl|paytm\\s+postpaid|flipkart\\s+pay\\s+later|amazon\\s+pay\\s+later)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val billPaymentReceivedPattern = Pattern.compile(
        "\\bwe(?:'ve|\\s+have)?\\s+received\\b|received\\s+your\\s+payment|payment\\s+(?:of\\s+.{1,30}?\\s+)?received\\s+(?:.{0,30}?\\s+)?(?:(?:towards|against)\\s+your\\b|for\\s+your\\s+(?:credit\\s+card|bill|loan|emi|policy|jio|airtel|vi|bsnl|prepaid|postpaid|mobile|number|dth|broadband|fiber|plan|recharge|fastag|electricity|water|gas|tata\\s+play|dish\\s+tv|sun\\s+direct|d2h|subscription|order|booking)\\b|for\\s+(?:jio|airtel|vi|bsnl|prepaid|postpaid|dth|broadband|fiber|recharge|fastag|credit\\s+card|tata\\s+play|dish\\s+tv|sun\\s+direct|d2h)\\b)|received\\s+(?:.{0,25}?\\s+)?(?:towards|against)\\s+your\\b|(?:₹|rs\\.?|re\\.?|inr\\.?)\\s*[0-9,]+(?:\\.[0-9]{1,2})?(?:/-)?\\s+(?:has\\s+been\\s+|is\\s+)?received\\s+(?:(?:towards|against)\\s+your\\b|for\\s+your\\s+(?:jio|airtel|vi|bsnl|prepaid|postpaid|mobile|number|dth|broadband|fiber|plan|recharge|fastag|electricity|water|gas|bill|loan|emi|credit\\s+card|policy|tata\\s+play|dish\\s+tv|sun\\s+direct|d2h|subscription|order|booking)\\b|for\\s+(?:jio|airtel|vi|bsnl|prepaid|postpaid|dth|broadband|fiber|recharge|fastag|credit\\s+card|tata\\s+play|dish\\s+tv|sun\\s+direct|d2h)\\b)|\\byour\\s+(?:order|booking|request|application)\\s+(?:of|for)\\s+.{0,25}?\\breceived\\b|(?:credited|deposited|paid|sent|transferred)\\s+(?:.{0,30}?\\s+)?(?:to|in|into)\\s+(?:your\\s+)?(?:[a-z]+\\s+){0,3}credit\\s+card\\b",
        Pattern.CASE_INSENSITIVE or Pattern.DOTALL
    )
    private val hindiBillConfirmationPattern = Pattern.compile(
        "(?:जियो|एयरटेल|बीएसएनएल|रिचार्ज|बिजली\\s*बिल|गैस\\s*बिल|पानी\\s*बिल|डीटीएच|क्रेडिट\\s*कार्ड\\s*बिल|मोबाइल\\s*बिल|प्रीपेड|पोस्टपेड|ब्रॉडबैंड|फास्टैग).{0,45}?(?:भुगतान\\s*प्राप्त|प्राप्त\\s*हुए|प्राप्त\\s*हुआ|सफल)|(?:₹|rs\\.?|inr\\.?|रुपये|रुपए|रु\\.?)\\s*[0-9,]+(?:\\.[0-9]{1,2})?.{0,25}?(?:रिचार्ज|बिजली\\s*बिल|डीटीएच|क्रेडिट\\s*कार्ड\\s*बिल|मोबाइल\\s*बिल).{0,25}?प्राप्त",
        Pattern.CASE_INSENSITIVE
    )
    private val utilityBillPaymentPattern = Pattern.compile(
        "\\b(?:electricity|water|gas|mobile|prepaid|postpaid|broadband|dth|fastag|insurance|loan|emi)\\s+(?:bill\\s+)?(?:payment|recharge)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val nounCreditPattern = Pattern.compile("\\b(?:has\\s+a\\s+credit|credit\\s+(?:by|of))\\b", Pattern.CASE_INSENSITIVE)
    private val nounDebitPattern = Pattern.compile("\\b(?:has\\s+a\\s+debit|debit\\s+(?:by|of))\\b", Pattern.CASE_INSENSITIVE)

    private val hindiCreditWordPattern = Pattern.compile("(?<![\\p{L}\\p{M}])(?:प्राप्त|आए|जमा|क्रेडिट|मिले|मिला)(?![\\p{L}\\p{M}])")
    private val hindiDebitWordPattern = Pattern.compile("(?<![\\p{L}\\p{M}])(?:कटे|काटे|डेबिट|निकाले|निकासी)(?![\\p{L}\\p{M}])")
    private val hindiCreditPattern = Pattern.compile("आपको.{0,30}(?:भेजे|दिए|भुगतान\\s*किया|पे\\s*किए|पेमेंट\\s*किया)")
    private val hindiMerchantCreditPattern = Pattern.compile("ने.{0,30}(?:भुगतान\\s*किया|पेमेंट\\s*किया|पे\\s*किए)")
    private val hindiDebitPattern = Pattern.compile("आपने.{0,30}(?:भेजे|दिए|भुगतान\\s*किया|पे\\s*किए|पेमेंट\\s*किया)")
    private val hindiOutgoingDebitPattern = Pattern.compile(
        "(?:खाते|अकाउंट)\\s*से.{0,35}(?:ट्रांसफर|भुगतान\\s*किया|पेमेंट\\s*किया|भेजे\\s*गए)|(?<!आप)को\\s*(?:₹|rs\\.?|re\\.?|inr\\.?|रुपये|रुपए|रु\\.?)?\\s*[0-9,]+(?:\\.[0-9]{1,2})?.{0,15}भेजे\\s*गए",
        Pattern.CASE_INSENSITIVE
    )

    private val upiRefStripPattern = Pattern.compile("(?:upi|imps)[/\\-](?:cr|dr|p2p|p2m|p2a)[/\\-]\\S*", Pattern.CASE_INSENSITIVE)
    private val doctorTitleStripPattern = Pattern.compile("\\bdr\\.\\s+[a-z]", Pattern.CASE_INSENSITIVE)
    private val creditShortPattern = Pattern.compile("\\bcr\\.?\\b", Pattern.CASE_INSENSITIVE)
    private val debitShortPattern = Pattern.compile("\\bdr\\.?\\b", Pattern.CASE_INSENSITIVE)

    private val strongConfirmedPaymentPattern = Pattern.compile(
        "\\b(paid\\s+you|sent\\s+you|paid\\s+by|received\\s+from|payment\\s+received|money\\s+received|received\\s+(?:a\\s+)?payment|has\\s+a\\s+credit|credit\\s+(?:by|of)|has\\s+a\\s+debit|debit\\s+(?:by|of)|credited\\s+(?:to|by|with|in|on|for)|debited\\s+(?:from|by|with|in|on|for)|deducted\\s+from)\\b|(?:credited|debited|deducted|received)\\s*(?:₹|rs\\.?|re\\.?|inr\\.?)|प्राप्त\\s*हुए|प्राप्त\\s*हुआ|खाते\\s*में\\s*आए|खाते\\s*में\\s*जमा|क्रेडिट\\s*हुए|क्रेडिट\\s*हुआ|(?<![\\p{L}\\p{M}])(?:मिले|मिला)(?![\\p{L}\\p{M}])|आपको.{0,30}(?:भेजे|दिए|भुगतान\\s*किया|पे\\s*किए|पेमेंट\\s*किया)|आपने.{0,30}(?:भेजे|दिए|भुगतान\\s*किया|पे\\s*किए|पेमेंट\\s*किया)|ने.{0,30}(?:भुगतान\\s*किया|पेमेंट\\s*किया)",
        Pattern.CASE_INSENSITIVE
    )
    private val customerPaymentIndicatorPattern = Pattern.compile(
        "\\b(paid\\s+you|sent\\s+you|paid\\s+by|received\\s+from\\s+(?!(?:[0-9]+\\s*(?:customers?|payments?|txns?|transactions?|people|users?)|paytm|phonepe|gpay|google\\s*pay|bharatpe|bank|wallet|settlement|payout)\\b)[\\p{L}\\p{M}]{2})\\b|आपको.{0,25}(?:भेजे|दिए)|(?<!पेटीएम\\s)(?<!फोनपे\\s)से\\s*(?:₹|rs\\.?|inr\\.?|रुपये)?\\s*[0-9,.]+.{0,15}प्राप्त",
        Pattern.CASE_INSENSITIVE
    )
    private val hardSummaryPattern = Pattern.compile(
        "\\b(?:across|from)\\s+[0-9]+\\s+(?:payments?|transactions?|txns?|customers?|orders?)\\b|\\b(?:daily|weekly|monthly)\\s+(?:summary|report)\\b|\\b(?:collection|payment|business)\\s+summary\\b|दैनिक\\s*(?:सारांश|रिपोर्ट)",
        Pattern.CASE_INSENSITIVE
    )
    private val softSummaryPattern = Pattern.compile(
        "\\b(?:today'?s?|daily)\\s+(?:total|collection|sales|earnings)\\b|\\btotal\\s+(?:today|collection)\\b|आज\\s*का\\s*(?:कुल|टोटल|कलेक्शन)",
        Pattern.CASE_INSENSITIVE
    )
    private val settlementOnlyPattern = Pattern.compile(
        "\\b(?:daily|auto|bank|merchant)?\\s*(?:settlement|payout)\\b|\\bsettled\\s+(?:to|in|into)\\s+(?:your\\s+)?(?:bank|a/c|acct|account)\\b|सेटलमेंट|सेटल\\s*हो\\s*गए",
        Pattern.CASE_INSENSITIVE
    )
    private val hardBlockedEnglishPattern = Pattern.compile(
        "\\b(otp|one\\s+time\\s+password|mandate|auto[\\-\\s]?pay|failed|declined|unsuccessful|cancelled|canceled|rejected|expired|reversed|reversal|refund|refunded|not\\s+credited|not\\s+received|not\\s+processed|could\\s+not|unable\\s+to|will\\s+be\\s+credited|will\\s+be\\s+debited|scheduled\\s+to\\s+be|for\\s+clearing|under\\s+clearing|auto[\\-\\s]?debit\\s+(?:scheduled|set|alert)|bill\\s+due|payment\\s+due|emi\\s+due|statement\\s+generated|order\\s+delivered|package\\s+delivered|shipment|out\\s+for\\s+delivery|recharge\\s+successful|collect\\s+request|payment\\s+request|money\\s+request|approve\\s+request|accept\\s+request)\\b|\\b(?:as|towards|for)\\s+(?:a\\s+|your\\s+)?(?:cashback|reward|rewards|bonus|coupon|discount|gift\\s*card|scratch\\s*card|supercoins?|coins|points|referral\\s+bonus|joining\\s+bonus|welcome\\s+bonus|promotional\\s+credit)\\b|\\b(?:sent\\s+(?:you\\s+)?a\\s+request|has\\s+requested|request(?:ed|ing)?\\s+(?:you\\s+)?(?:(?:for|of)\\s+)?(?:₹|rs\\.?|re\\.?|inr\\.?|money|payment|[0-9])|request\\s+from\\b|collect\\s+(?:₹|rs\\.?|re\\.?|inr\\.?|money|payment))|(?:₹|rs\\.?|re\\.?|inr\\.?)\\s*[0-9,]+(?:\\.[0-9]{1,2})?\\s+(?:has\\s+been\\s+|is\\s+)?requested\\b",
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
        "ओटीपी", "रद्द", "अस्वीकृत", "नहीं हुए",
        "बिल बकाया", "बकाया बिल", "बकाया भुगतान", "पेमेंट बकाया", "ईएमआई बकाया", "बकाया ईएमआई",
        "बिल देय", "देय तिथि", "प्री-अप्रूव्ड", "रिवर्सल", "रिफंड", "रिफ़ंड",
        "आएगा", "आएंगे", "मिलेगा", "मिलेंगे", "कटेगा", "कटेंगे",
        "जमा होंगे", "जमा किए जाएंगे", "काटे जाएंगे", "क्लियरिंग"
    )

    private val leadingAlertPrefixRegex = Regex(
        "^(?:(?:(?:upi|bank|payment|money|credit|transaction)\\s+)?(?:received|alert|successful|credited|update)\\s*[:!\\-|•]+\\s*)+",
        RegexOption.IGNORE_CASE
    )
    private val hindiLeadingBoilerplateRegex = Regex(
        "^(?:(?:आपके|हमारे)\\s*(?:बैंक\\s*)?(?:खाते|अकाउंट)\\s*में\\s+|आपको\\s+|(?:पेमेंट|भुगतान)\\s*(?:प्राप्त|अलर्ट|सफल)\\s*[:!\\-|•]+\\s*)"
    )
    private val payerBeforePattern = Pattern.compile(
        "^([\\p{L}\\p{M}][\\p{L}\\p{M} .&']{1,28}?)\\s*(?::\\s*(?:(?:has\\s+)?(?:paid|sent)\\s+(?:you|(?:₹|Rs\\.?|Re\\.?|INR\\.?)\\s*[0-9,]+(?:\\.[0-9]{1,2})?(?:\\s+to\\s+you)?)|received\\s+(?:₹|Rs\\.?|Re\\.?|INR\\.?)\\s*[0-9,]+|(?:₹|Rs\\.?|Re\\.?|INR\\.?)\\s*[0-9,]+|आपको\\s+(?:₹|Rs\\.?|Re\\.?|INR\\.?)?\\s*[0-9,]+|ने\\s+(?:आपको|(?:₹|Rs\\.?|Re\\.?|INR\\.?)?\\s*[0-9,]+))|\\s+(?:(?:has\\s+)?(?:paid|sent)\\s+(?:you|(?:₹|Rs\\.?|Re\\.?|INR\\.?)\\s*[0-9,]+(?:\\.[0-9]{1,2})?(?:\\s+to\\s+you)?)|ने\\s+(?:आपको|(?:₹|Rs\\.?|Re\\.?|INR\\.?)?\\s*[0-9,]+)|से(?:\\s|$)))",
        Pattern.CASE_INSENSITIVE
    )
    private val payerHindiAfterAmountPattern = Pattern.compile(
        "(?:(?:₹|Rs\\.?|INR\\.?|रुपये|रुपए|रु\\.?)\\s*)?[0-9,]+(?:\\.[0-9]{1,2})?(?:/-)?\\s*(?:रुपये|रुपए|रु\\.?)?\\s+([\\p{L}\\p{M}][\\p{L}\\p{M} .&']{1,26}?)\\s+से\\s+(?:प्राप्त|आए|मिले|मिला|क्रेडिट|जमा)",
        Pattern.CASE_INSENSITIVE
    )
    private val payerAfterPattern = Pattern.compile(
        "(?:received\\s+from|paid\\s+by|(?:(?:from|by|to|via)\\s+)?(?:(?:linked\\s+)?vpa|upi\\s+id)|from)(?:\\s*[:\\-]\\s*|\\s+)(?:m/s\\.?\\s+)?([\\p{L}\\p{M}][\\p{L}\\p{M}0-9 ._&']{1,32}?)(?:\\s+(?:to|on|via|for|in|at|by|with|into|ref|refno|utr|rrn|txn|txnid|upi|a/c|acct|account|using|thru|through|if|call|bal|avl|note|message|msg|comment|memo|remark|remarks)\\b|(?<=[\\p{L}]{2})\\.(?=\\s|$)|[,()\\[\\]\\-/@|\\u2022\\n]|$)",
        Pattern.CASE_INSENSITIVE
    )
    private val payerUpiPathPattern = Pattern.compile(
        "(?:upi|imps)/(?:(?:p2p|p2m|p2a|cr)/)?[0-9]{12}/(?:(?:p2p|p2m|p2a|cr|dr)/)?(?:m/s\\.?\\s+)?([\\p{L}\\p{M}][\\p{L}\\p{M} ._&']{1,28}?)(?:(?<=[\\p{L}]{2})\\.(?=\\s|$)|[,/\\-|\\u2022\\n]|$)",
        Pattern.CASE_INSENSITIVE
    )
    private val payerHdfcDashPattern = Pattern.compile("\\bupi-([\\p{L}\\p{M}][\\p{L}\\p{M}0-9 .&']{1,26}?)-", Pattern.CASE_INSENSITIVE)
    private val payerIciciPattern = Pattern.compile(";\\s*(?:m/s\\.?\\s+)?([\\p{L}\\p{M}][\\p{L}\\p{M} .&']{1,26}?)\\s+credited\\b", Pattern.CASE_INSENSITIVE)
    private val payerSbiCreditTrfPattern = Pattern.compile("\\btrf\\s+(?:from|to)\\s+(?:m/s\\.?\\s+)?([\\p{L}\\p{M}][\\p{L}\\p{M} .&']{1,26}?)\\s+(?:refno|ref|utr|rrn)\\b", Pattern.CASE_INSENSITIVE)
    private val payerPrefixStripRegex = Regex(
        "^(?:linked\\s+vpa|linked|upi\\s+id|vpa|upi|id|imps|neft|rtgs|mmt|a/c|acct|account|mr|mrs|ms|shri)\\s*[:/\\-.]?\\s*",
        RegexOption.IGNORE_CASE
    )
    private val cleanNamePattern = Pattern.compile("^[\\p{L}\\p{M}][\\p{L}\\p{M} .&']{1,28}$")
    private val nonNameTokenSet = setOf(
        "payment", "received", "money", "credited", "debited", "deducted", "successful",
        "successfully", "just", "instantly", "recently", "already", "auto",
        "credit", "debit", "transaction", "transfer", "balance", "alert", "upi", "bank",
        "account", "amount", "amt", "total", "rupees", "info", "note", "message", "msg",
        "comment", "memo", "remark", "remarks",
        "status", "summary", "notification", "business", "merchant", "mobile", "pay",
        "ref", "refno", "reference", "utr", "rrn", "txn", "txnid", "no", "number", "lite",
        "mode", "app", "google", "phonepe", "paytm", "gpay", "bharatpe", "postpe", "bhim",
        "amazon", "cred", "navi", "supermoney", "mobikwik", "freecharge", "fampay", "slice",
        "airtel", "jio", "sbi", "yono", "hdfc", "icici", "imobile", "axis", "kotak",
        "mahindra", "bob", "pnb", "canara", "union", "idfc", "indusind", "federal",
        "indusmobile", "fedmobile", "ippb", "payzapp", "world", "thanks", "vyapar",
        "baroda", "paid", "sent", "failed", "request",
        "paytmqr", "phonepeqr", "bharatpeqr", "gpayqr", "merchantqr", "qr", "upiuser",
        "okaxis", "okhdfcbank", "okicici", "oksbi", "ybl", "ibl", "axl",
        "पेमेंट", "सफल", "प्राप्त", "बैलेंस", "खाते", "खाता", "अकाउंट", "बैंक", "आपके", "राशि", "रकम",
        "यूपीआई", "पेटीएम", "फोनपे", "फ़ोनपे", "गूगल", "ग्राहक", "आईएमपीएस", "एनईएफटी", "ऑनलाइन", "पैसे"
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
        "भुगतान प्राप्त", "आपके अकाउंट", "खाते", "खाता", "बैंक", "आपको",
        "यूपीआई", "पेटीएम", "फोनपे", "फ़ोनपे", "गूगल पे", "ग्राहक"
    )

    private val phonePeNoisePattern = Pattern.compile(
        "\\b(?:phonepe\\s+switch|gold\\s+sip|mutual\\s+fund|insurance\\s+policy|loan\\s+emi\\s+reminder)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val gPayPromoPattern = Pattern.compile(
        "\\b(?:scratch\\s+card|earned\\s+a\\s+reward|cibil\\s+score)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val gPayRequestPattern = Pattern.compile(
        "\\b(?:split\\s+expense|you\\s+requested)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val gPayBareOutgoingLinePattern = Pattern.compile(
        "^(?:paid|sent)\\s+(?:₹|rs\\.?|inr\\.?)",
        Pattern.CASE_INSENSITIVE
    )
    private val paytmNoisePattern = Pattern.compile(
        "\\b(?:paytm\\s+postpaid|movie\\s+ticket|train\\s+ticket|flight\\s+booking|fastag\\s+recharge|bus\\s+ticket)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val bharatPeNoisePattern = Pattern.compile(
        "\\b(?:12%\\s*club|bharatpe\\s+loan|easy\\s+loan|swipe\\s+machine|investment)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val bankSmsNoisePattern = Pattern.compile(
        "\\b(?:fixed\\s+deposit|fd\\s+matured|rd\\s+installment|cheque\\s+bounced?|ecs\\s+return|minimum\\s+balance|kyc\\s+update|nominee)\\b",
        Pattern.CASE_INSENSITIVE
    )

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

    fun normalizeAmount(raw: String): String {
        val cleaned = normalizeMessageText(raw).replace(",", "").trim()
        val num = cleaned.toDoubleOrNull() ?: return cleaned
        val paise = (num * 100.0).roundToLong()
        return if (paise % 100L == 0L) (paise / 100L).toString() else String.format(Locale.US, "%.2f", paise / 100.0)
    }

    fun toNaturalTitleCase(name: String): String {
        return name.split(" ").filter { it.isNotBlank() }.joinToString(" ") { word ->
            val hasAsciiUpper = word.any { it in 'A'..'Z' }
            val hasAsciiLower = word.any { it in 'a'..'z' }
            if (hasAsciiUpper && !hasAsciiLower && word.length >= 2) {
                word.lowercase(Locale.ROOT).replaceFirstChar { it.uppercaseChar() }
            } else word
        }
    }

    fun arePayersCompatible(p1: String?, p2: String?): Boolean {
        if (p1.isNullOrBlank() || p2.isNullOrBlank()) return true
        if (p1 == p2) return true
        if (p1.length >= 3 && p2.contains(p1)) return true
        if (p2.length >= 3 && p1.contains(p2)) return true
        val t1 = p1.split(" ").filter { it.length >= 3 }.toSet()
        val t2 = p2.split(" ").filter { it.length >= 3 }.toSet()
        return t1.isNotEmpty() && t2.isNotEmpty() && t1.any { it in t2 }
    }

    private fun stripBalanceSection(msg: String): String {
        val norm = normalizeMessageText(msg)
        val pass1 = balanceStripPattern.matcher(norm).replaceAll(" ")
        val pass2 = balanceBeforeStripPattern.matcher(pass1).replaceAll(" ")
        return summaryAmountStripPattern.matcher(pass2).replaceAll(" ")
    }

    private fun stripPromoAndLoanClauses(msg: String): String {
        val pass1 = promoClausePattern.matcher(msg).replaceAll(" ")
        return loanOfferClausePattern.matcher(pass1).replaceAll(" ")
    }

    private fun stripNotifSummaryTails(raw: String): String {
        var res = raw.trim()
        repeat(2) { res = res.replace(notifSummaryTailStripRegex, "").trim() }
        return res
    }

    private fun extractAmountCore(message: String): String? {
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

    private fun stripSafeUserNote(norm: String): String {
        val stripped = userNoteClausePattern.matcher(norm).replaceAll(" ").trim()
        return if (stripped != norm &&
            stripped.isNotEmpty() &&
            strongConfirmedPaymentPattern.matcher(stripped).find() &&
            extractAmountCore(stripped) != null
        ) stripped else norm
    }

    private fun isOtherEntityReceived(cleaned: String): Boolean {
        val m = entityReceivedAmountPattern.matcher(cleaned)
        while (m.find()) {
            val subject = m.group(1)?.trim()?.lowercase(Locale.ROOT) ?: continue
            val tokens = subject.split(Regex("[\\s.,&']+")).filter { it.isNotBlank() }
            if (tokens.isNotEmpty() && tokens.none { it in selfAccountSubjectTokens }) return true
        }
        return false
    }

    private fun isNamedPersonPaidAmount(cleaned: String): Boolean {
        val m = namedPersonPaidSentPattern.matcher(cleaned)
        while (m.find()) {
            val subject = m.group(1)?.trim()?.lowercase(Locale.ROOT) ?: continue
            val tokens = subject.split(Regex("[\\s.,&']+")).filter { it.isNotBlank() }
            if (tokens.isNotEmpty() && tokens.none { it in nonPersonPaidSubjectTokens }) return true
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

    fun getBlockReason(msg: String): String? {
        val norm = normalizeMessageText(msg)
        val pass1 = otpDisclaimerStripPattern.matcher(norm).replaceAll(" ")
        val withoutOtpDisclaimer = hindiOtpDisclaimerStripPattern.matcher(pass1).replaceAll(" ")
        val withoutFooters = helplineFooterStripPattern.matcher(withoutOtpDisclaimer).replaceAll(" ")
        val effectiveBase = stripSafeUserNote(withoutFooters)

        val hasPromoOrLoan = promoClausePattern.matcher(effectiveBase).find() ||
            loanOfferClausePattern.matcher(effectiveBase).find()
        val cleanForPaymentCheck = if (hasPromoOrLoan) stripPromoAndLoanClauses(effectiveBase) else effectiveBase
        if (hasPromoOrLoan && extractAmountCore(cleanForPaymentCheck) == null) return "प्रोमो/लोन ऑफर"

        if (hardBlockedEnglishPattern.matcher(cleanForPaymentCheck).find()) return "OTP/रिफंड/फेल्ड/रिक्वेस्ट"
        if (hardSummaryPattern.matcher(cleanForPaymentCheck).find()) return "डेली समरी/रिपोर्ट"
        if (hardBlockedHindiWords.any { cleanForPaymentCheck.contains(it) }) return "रिफंड/रिक्वेस्ट/बकाया"

        val hasSingleCustomerPayment = customerPaymentIndicatorPattern.matcher(cleanForPaymentCheck).find()
        if (softSummaryPattern.matcher(cleanForPaymentCheck).find() && !hasSingleCustomerPayment) return "आज का कुल कलेक्शन अलर्ट"
        if (settlementOnlyPattern.matcher(cleanForPaymentCheck).find() && !hasSingleCustomerPayment) return "बैंक सेटलमेंट अलर्ट"

        val hasSoftPromo = softPromoEnglishPattern.matcher(effectiveBase).find() ||
            softPromoHindiWords.any { effectiveBase.contains(it) }
        if (hasSoftPromo && !strongConfirmedPaymentPattern.matcher(cleanForPaymentCheck).find()) return "कैशबैक/ऑफर संदेश"
        return null
    }

    fun isBlockedMessage(msg: String): Boolean = getBlockReason(msg) != null

    fun isValidMultiPurposeAppPayment(msg: String): Boolean {
        val norm = normalizeMessageText(msg)
        if (multiPurposeStrongUpiPattern.matcher(norm).find()) return true
        if (multiPurposeNonPaymentPattern.matcher(norm).find()) return false
        return multiPurposePaymentContextPattern.matcher(norm).find()
    }

    fun isGenericSmsSummaryTitle(title: String?): Boolean {
        if (title.isNullOrBlank()) return true
        return genericSmsSummaryTitleRegex.matches(stripNotifSummaryTails(title))
    }

    fun isVerifiedBankSmsNotificationSender(sender: String?): Boolean {
        if (sender.isNullOrBlank()) return false
        val trimmed = stripNotifSummaryTails(sender)
        if (trimmed.isEmpty() || trimmed.startsWith("+")) return false
        if (trimmed.count { it.isDigit() } >= 6) return false

        val upper = trimmed.uppercase(Locale.ROOT)
        if (upper.endsWith("-P")) return false
        if (strictDltSenderRegex.matches(upper) && upper.count { it in 'A'..'Z' } >= 4) {
            val parts = upper.split("-")
            val prefix = parts.getOrNull(0).orEmpty()
            val entityPart = parts.getOrNull(1)?.lowercase(Locale.ROOT).orEmpty()
            if (entityPart in nonBankDltEntityCodes) return false
            if (entityPart in knownBankDltCodes) return true
            if (strictDltWithCategoryRegex.matches(upper)) return true
            if (trimmed == upper && prefix !in commonContactTitlePrefixes) return true
        }
        val withoutCategory = if (upper.endsWith("-S") || upper.endsWith("-T") || upper.endsWith("-G")) {
            trimmed.dropLast(2)
        } else trimmed
        val compactLower = withoutCategory.lowercase(Locale.ROOT)
        if (trimmed == upper && compactLower.all { it in 'a'..'z' || it in '0'..'9' }) {
            if (compactLower in knownBankDltCodes) return true
            if (compactLower.length in 7..9 && compactLower.drop(2) in knownBankDltCodes) return true
        }
        val cleanedLower = trimmed
            .replace(verifiedSenderSuffixStripRegex, "")
            .trim('-', '•', '|', ':', ' ')
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")
        if (cleanedLower in knownVerifiedBankSenders) return true
        if (cleanedLower.endsWith(" bank") ||
            cleanedLower.endsWith(" bank ltd") ||
            cleanedLower.endsWith(" payments bank") ||
            cleanedLower.endsWith(" gramin bank") ||
            cleanedLower.endsWith(" sahakari bank") ||
            cleanedLower.endsWith(" co-op bank")
        ) {
            return cleanedLower.count { it in 'a'..'z' } >= 6
        }
        return false
    }

    fun isValidBankSender(sender: String?): Boolean {
        if (sender.isNullOrBlank()) return false
        val trimmed = sender.trim()
        if (trimmed.startsWith("+")) return false
        val upper = trimmed.uppercase(Locale.ROOT)
        if (upper.endsWith("-P")) return false
        if (trimmed.count { it.isDigit() } >= 10) return false
        val entityPart = if (trimmed.contains("-")) {
            val parts = upper.split("-").filter { it.isNotBlank() }
            if (parts.size >= 2 && parts[0].length == 2) parts[1] else parts.firstOrNull() ?: ""
        } else upper
        val entityLower = entityPart.lowercase(Locale.ROOT)
        if (entityLower in nonBankDltEntityCodes) return false
        if (entityLower.length in 7..9 && entityLower.drop(2) in nonBankDltEntityCodes) return false
        return entityPart.count { it in 'A'..'Z' } >= 2
    }

    fun detectPaymentType(msg: String, isMerchantApp: Boolean = false, shopName: String = ""): PaymentType {
        val safeMsg = stripSafeUserNote(normalizeMessageText(msg))
        val noPromo = stripPromoAndLoanClauses(safeMsg)
        val cleaned = stripBalanceSection(noPromo).trim()
        val lower = cleaned.lowercase(Locale.ROOT)

        val isCustomerFromPayment = explicitCustomerFromPattern.matcher(cleaned).find() &&
            !strictBillOwnConfirmationPattern.matcher(cleaned).find()
        if ((!isCustomerFromPayment && billPaymentReceivedPattern.matcher(cleaned).find()) ||
            hindiBillConfirmationPattern.matcher(cleaned).find()
        ) return PaymentType.NONE

        if (nonBankWalletCreditPattern.matcher(cleaned).find()) return PaymentType.NONE
        if (outgoingBeneficiaryCreditPattern.matcher(cleaned).find()) return PaymentType.DEBIT

        val isNonPaymentNotice = nonPaymentReceivedPattern.matcher(cleaned).find()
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

        val hasOutgoingFromSelf = fromYourAccountPattern.matcher(cleaned).find() ||
            outgoingFromAccountPattern.matcher(cleaned).find()
        val hasExplicitCreditToSelf = explicitAccountCreditPattern.matcher(cleaned).find()
        val hasExplicitCreditToYourAccount = explicitCreditToYourAccountPattern.matcher(cleaned).find()
        val hasOutgoingToOther = !isMerchantApp && !isOwnShopCredit && !hasExplicitCreditToYourAccount &&
            outgoingTransferToOtherPattern.matcher(cleaned).find()
        val hasExplicitDebitFromSelf = explicitAccountDebitPattern.matcher(cleaned).find() || hasOutgoingFromSelf || hasOutgoingToOther

        if (hasExplicitCreditToSelf && !hasExplicitDebitFromSelf && !youOutgoingPattern.matcher(cleaned).find()) {
            return PaymentType.CREDIT
        }

        val isOtherPartyReceived = !isMerchantApp && (
            receivedByOtherPattern.matcher(cleaned).find() ||
                isOtherEntityReceived(cleaned)
            )

        if (hasExplicitDebitFromSelf ||
            (!hasExplicitCreditToSelf && (lower.contains("debited") || lower.contains("deducted"))) ||
            lower.contains("withdrawn") || lower.contains("purchase of") ||
            spentDebitPattern.matcher(cleaned).find() ||
            isOtherPartyReceived ||
            hindiDebitWordPattern.matcher(cleaned).find() ||
            nounDebitPattern.matcher(cleaned).find() ||
            youOutgoingPattern.matcher(cleaned).find() ||
            hindiDebitPattern.matcher(cleaned).find() ||
            hindiOutgoingDebitPattern.matcher(cleaned).find()
        ) return PaymentType.DEBIT

        if (incomingToYouPattern.matcher(cleaned).find()) return PaymentType.CREDIT

        if (!isNonPaymentNotice && (
                lower.contains("payment received") || lower.contains("money received") ||
                    directReceivedAmountPattern.matcher(cleaned).find() ||
                    amountBeforeReceivedPattern.matcher(cleaned).find() ||
                    receivedInSelfAccountPattern.matcher(cleaned).find()
                )
        ) return PaymentType.CREDIT

        if (!hasExplicitCreditToSelf && utilityBillPaymentPattern.matcher(cleaned).find()) return PaymentType.DEBIT

        if (paidSentToPattern.matcher(cleaned).find()) {
            if (isMerchantApp && merchantPaidToPattern.matcher(cleaned).find() && !outgoingToBankPattern.matcher(cleaned).find()) {
                return PaymentType.CREDIT
            }
            if (!hasExplicitCreditToSelf) return PaymentType.DEBIT
        }

        if (lower.contains("credited") || lower.contains("deposited") ||
            lower.contains("paid by") ||
            hindiCreditWordPattern.matcher(cleaned).find() ||
            nounCreditPattern.matcher(cleaned).find() ||
            hindiMerchantCreditPattern.matcher(cleaned).find()
        ) return PaymentType.CREDIT

        if (!isNonPaymentNotice && !outgoingToBankPattern.matcher(cleaned).find() && isNamedPersonPaidAmount(cleaned)) {
            return PaymentType.CREDIT
        }

        if (isMerchantApp && !isNonPaymentNotice &&
            (merchantPlainPaidPattern.matcher(cleaned).find() || lower.contains("received")) &&
            !outgoingToBankPattern.matcher(cleaned).find()
        ) return PaymentType.CREDIT

        val stripped = doctorTitleStripPattern.matcher(upiRefStripPattern.matcher(cleaned).replaceAll(" ")).replaceAll(" ")
        if (debitShortPattern.matcher(stripped).find()) return PaymentType.DEBIT
        if (creditShortPattern.matcher(stripped).find()) return PaymentType.CREDIT
        return PaymentType.NONE
    }

    fun extractAmount(message: String): String? = extractAmountCore(stripSafeUserNote(normalizeMessageText(message)))

    private fun hasNonNameToken(lowerName: String): Boolean =
        lowerName.split(" ").filter { it.isNotBlank() }.any { it in nonNameTokenSet }

    private fun sanitizeCandidateName(rawCandidate: String): String? {
        if (rawCandidate.trim().lowercase(Locale.ROOT) in noisePayers) return null
        var cleaned = rawCandidate
            .replace(".", " ")
            .replace("_", " ")
            .replace(Regex("[0-9]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim('&', '\'', ' ')
        repeat(2) { cleaned = cleaned.replace(payerPrefixStripRegex, "").trim('&', '\'', ' ') }
        cleaned = cleaned.split(" ").filter { it.isNotBlank() }.take(3).joinToString(" ").trim('&', '\'', ' ')
        val lower = cleaned.lowercase(Locale.ROOT)
        if (cleaned.length < 2 || lower in noisePayers || hasNonNameToken(lower)) return null
        return toNaturalTitleCase(cleaned)
    }

    private fun extractPayerFromChunk(chunk: String): String? {
        val trimmed = normalizeMessageText(chunk)
            .trim()
            .replace(leadingAlertPrefixRegex, "")
            .replace(hindiLeadingBoilerplateRegex, "")
            .trim()
        if (trimmed.isEmpty()) return null
        val patterns = listOf(
            payerBeforePattern, payerHindiAfterAmountPattern, payerAfterPattern,
            payerUpiPathPattern, payerHdfcDashPattern, payerIciciPattern, payerSbiCreditTrfPattern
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
            .substringBefore("•").substringBefore("|").trim()
            .removeSuffix(" से").removeSuffix(" ने").trim()
        if (candidate.length < 2 || !cleanNamePattern.matcher(candidate).matches()) return null
        return sanitizeCandidateName(candidate)
    }

    fun extractPayerName(title: String, text: String, bigText: String = ""): String? =
        extractPayerFromChunk(text)
            ?: extractPayerFromChunk(bigText)
            ?: extractPayerFromChunk(title)
            ?: extractStandaloneCleanName(title)
            ?: extractStandaloneCleanName(text)

    fun parseForSource(
        kind: SourceKind,
        title: String,
        body: String,
        extraBody: String = "",
        isMerchantApp: Boolean = false,
        shopName: String = "",
        senderHint: String = "",
        customBlockedTerms: List<String> = emptyList()
    ): ParseDiagnosis {
        val fullCombined = listOf(title, body, extraBody).filter { it.isNotBlank() }.joinToString("\n")
        val checkHaystack = "$senderHint\n$fullCombined".lowercase(Locale.ROOT)
        val matchedCustom = customBlockedTerms.firstOrNull { it.length >= 3 && checkHaystack.contains(it.lowercase(Locale.ROOT)) }
        if (matchedCustom != null) {
            return ParseDiagnosis(PaymentType.NONE, extractAmount(fullCombined), extractUtr(fullCombined), null, "कस्टम ब्लॉक: $matchedCustom")
        }

        when (kind) {
            SourceKind.PHONEPE -> {
                if (phonePeNoisePattern.matcher(fullCombined).find()) {
                    return ParseDiagnosis(PaymentType.NONE, extractAmount(fullCombined), null, null, "ब्लॉक: PhonePe गैर-पेमेंट")
                }
            }
            SourceKind.GPAY -> {
                if (gPayPromoPattern.matcher(fullCombined).find()) {
                    return ParseDiagnosis(PaymentType.NONE, extractAmount(fullCombined), null, null, "ब्लॉक: GPay ऑफ़र/रिवॉर्ड")
                }
                if (gPayRequestPattern.matcher(fullCombined).find()) {
                    return ParseDiagnosis(PaymentType.NONE, extractAmount(fullCombined), null, null, "ब्लॉक: GPay रिक्वेस्ट/स्प्लिट")
                }
                if (!isMerchantApp && title.isNotBlank() &&
                    gPayBareOutgoingLinePattern.matcher(body.trim()).find() &&
                    getBlockReason(fullCombined) == null
                ) {
                    return ParseDiagnosis(PaymentType.DEBIT, extractAmount(fullCombined), extractUtr(fullCombined), null, "स्वीकृत: GPay आउटगोइंग (DEBIT)")
                }
            }
            SourceKind.PAYTM -> {
                if (paytmNoisePattern.matcher(fullCombined).find()) {
                    return ParseDiagnosis(PaymentType.NONE, extractAmount(fullCombined), null, null, "ब्लॉक: Paytm टिकट/पोस्टपेड")
                }
            }
            SourceKind.BHARATPE -> {
                if (bharatPeNoisePattern.matcher(fullCombined).find()) {
                    return ParseDiagnosis(PaymentType.NONE, extractAmount(fullCombined), null, null, "ब्लॉक: BharatPe लोन/ऑफ़र")
                }
            }
            SourceKind.BANK_SMS -> {
                if (bankSmsNoisePattern.matcher(fullCombined).find()) {
                    return ParseDiagnosis(PaymentType.NONE, extractAmount(fullCombined), null, null, "ब्लॉक: बैंक नोटिस (FD/KYC/बैलेंस)")
                }
            }
            SourceKind.OTHER_UPI -> {}
        }

        val block = getBlockReason(fullCombined)
        if (block != null) {
            return ParseDiagnosis(PaymentType.NONE, extractAmount(fullCombined), extractUtr(fullCombined), null, "ब्लॉक: $block")
        }

        val primaryMsg = listOf(title, body).filter { it.isNotBlank() }.joinToString("\n")
        val primaryType = detectPaymentType(primaryMsg, isMerchantApp, shopName)
        val activeMsg = if (extractAmount(primaryMsg) != null && primaryType != PaymentType.NONE) primaryMsg else fullCombined
        var type = detectPaymentType(activeMsg, isMerchantApp, shopName)
        if (type == PaymentType.CREDIT && extraBody.isNotBlank() && activeMsg == primaryMsg &&
            detectPaymentType(fullCombined, isMerchantApp, shopName) == PaymentType.DEBIT
        ) {
            type = PaymentType.DEBIT
        }
        val amt = extractAmount(activeMsg)
        val utr = extractUtr(fullCombined)
        val payer = if (type == PaymentType.CREDIT) extractPayerName(title, body, extraBody) else null
        val reason = when {
            type == PaymentType.NONE -> "इग्नोर (पेमेंट नहीं)"
            amt == null -> "इग्नोर (रकम नहीं मिली)"
            type == PaymentType.CREDIT -> "स्वीकृत: पैसे आए (CREDIT)"
            else -> "स्वीकृत: पैसे कटे (DEBIT)"
        }
        return ParseDiagnosis(type, amt, utr, payer, reason)
    }

    fun diagnose(title: String, body: String, isMerchantApp: Boolean = false, shopName: String = ""): ParseDiagnosis =
        parseForSource(
            kind = if (isMerchantApp) SourceKind.PHONEPE else SourceKind.BANK_SMS,
            title = title,
            body = body,
            isMerchantApp = isMerchantApp,
            shopName = shopName
        )
}
