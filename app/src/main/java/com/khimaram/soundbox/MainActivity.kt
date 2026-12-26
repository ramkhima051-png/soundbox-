package com.khimaram.soundbox

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.app.AlertDialog
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.speech.tts.TextToSpeech
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.roundToLong

class MainActivity : AppCompatActivity() {

    private val upiIdRegex = Regex("^[a-zA-Z0-9._-]{2,64}@[a-zA-Z0-9][a-zA-Z0-9.-]{0,38}[a-zA-Z0-9]$")
    private var lastRenderedQrUri: String? = null
    private var activeQrDialog: Dialog? = null
    private var pulseAnimator: ObjectAnimator? = null
    private var hasCrashed = false

    private lateinit var tvPermStatus: TextView
    private lateinit var tvTotal: TextView
    private lateinit var tvYesterday: TextView
    private lateinit var tvHistory: TextView
    private lateinit var tvQrInfo: TextView
    private lateinit var switchQuiet: SwitchCompat
    private lateinit var btnVoice: Button
    private lateinit var btnJingle: Button
    private lateinit var btnNotif: Button
    private lateinit var btnBattery: Button
    private lateinit var btnSms: Button
    private lateinit var qrImage: ImageView
    private lateinit var etShop: EditText
    private lateinit var etUpi: EditText
    private lateinit var etAmount: EditText

    private val paymentUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!hasCrashed) refreshDashboard(rebindListener = false)
        }
    }

    private fun showCrashScreen(where: String, e: Throwable) {
        hasCrashed = true
        try {
            val scroll = ScrollView(this).apply {
                setBackgroundColor(Color.WHITE)
                setPadding(dp(16), dp(36), dp(16), dp(24))
            }
            val tv = TextView(this).apply {
                text = "CRASH IN $where:\n\n${e.javaClass.name}: ${e.message}\n\n${e.stackTraceToString()}"
                setTextColor(Color.parseColor("#B71C1C"))
                textSize = 13f
                setTextIsSelectable(true)
            }
            scroll.addView(tv)
            setContentView(scroll)
        } catch (_: Exception) {
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun styleRounded(view: View, fillColor: Int, strokeColor: Int = Color.TRANSPARENT, radiusDp: Int = 14) {
        val gd = GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != Color.TRANSPARENT) setStroke(dp(1), strokeColor)
        }
        view.background = gd
    }

    private fun styleHeaderSwitch(sw: SwitchCompat) {
        val thumbColors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(Color.WHITE, Color.parseColor("#CFD8DC"))
        )
        val trackColors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(Color.parseColor("#66BB6A"), Color.parseColor("#386A3C"))
        )
        sw.thumbTintList = thumbColors
        sw.trackTintList = trackColors
    }

    private fun startSoundboxPulse(target: View?) {
        if (target == null) return
        stopSoundboxPulse()
        val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 1.0f, 1.025f, 1.0f)
        val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 1.0f, 1.025f, 1.0f)
        pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(target, scaleX, scaleY).apply {
            duration = 1600L
            repeatCount = ObjectAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopSoundboxPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppCompatDelegate.getDefaultNightMode() != AppCompatDelegate.MODE_NIGHT_NO) {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        }
        super.onCreate(savedInstanceState)

        try {
            setContentView(R.layout.activity_main)

            try { window.statusBarColor = Color.parseColor("#144918") } catch (_: Exception) {}

            try { SoundboxSpeaker.prewarm(this) } catch (_: Exception) {}
            val prefs = getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)

            val cardHeader = findViewById<LinearLayout>(R.id.cardHeader)
            val cardQr = findViewById<LinearLayout>(R.id.cardQr)
            val cardHistory = findViewById<LinearLayout>(R.id.cardHistory)

            tvPermStatus = findViewById(R.id.tvPermStatus)
            tvTotal = findViewById(R.id.tvTotal)
            tvYesterday = findViewById(R.id.tvYesterday)
            tvHistory = findViewById(R.id.tvHistory)
            tvQrInfo = findViewById(R.id.tvQrInfo)
            switchQuiet = findViewById(R.id.switchQuiet)
            btnVoice = findViewById(R.id.btnVoice)
            btnJingle = findViewById(R.id.btnJingle)
            btnNotif = findViewById(R.id.btnNotif)
            btnBattery = findViewById(R.id.btnBattery)
            btnSms = findViewById(R.id.btnSms)
            qrImage = findViewById(R.id.qrImage)
            etShop = findViewById(R.id.etShop)
            etUpi = findViewById(R.id.etUpi)
            etAmount = findViewById(R.id.etAmount)

            val switchEnable = findViewById<SwitchCompat>(R.id.switchEnable)
            val switchCreditOnly = findViewById<SwitchCompat>(R.id.switchCreditOnly)
            val btnTest = findViewById<Button>(R.id.btnTest)
            val btnReplay = findViewById<Button>(R.id.btnReplay)
            val btnAudioSettings = findViewById<Button>(R.id.btnAudioSettings)
            val btnQr = findViewById<Button>(R.id.btnQr)
            val btnFullQr = findViewById<Button>(R.id.btnFullQr)
            val btnShareQr = findViewById<Button>(R.id.btnShareQr)
            val btnShareCsv = findViewById<Button>(R.id.btnShareCsv)
            val btnClearHistory = findViewById<Button>(R.id.btnClearHistory)

            styleRounded(cardHeader, Color.parseColor("#1B5E20"), Color.parseColor("#2E7D32"), 18)
            styleRounded(cardQr, Color.WHITE, Color.parseColor("#DCE6DE"), 16)
            styleRounded(cardHistory, Color.WHITE, Color.parseColor("#DCE6DE"), 16)
            listOf(switchEnable, switchCreditOnly, switchQuiet).forEach { styleHeaderSwitch(it) }
            listOf(
                btnVoice, btnJingle, btnNotif, btnBattery, btnSms, btnTest,
                btnReplay, btnAudioSettings, btnFullQr, btnShareQr, btnShareCsv, btnClearHistory
            ).forEach {
                styleRounded(it, Color.WHITE, Color.parseColor("#C8D6CB"), 12)
                it.setTextColor(Color.parseColor("#1B3B20"))
            }
            styleRounded(btnQr, Color.parseColor("#1B5E20"), Color.TRANSPARENT, 12)
            btnQr.setTextColor(Color.WHITE)

            tvHistory.setTextIsSelectable(true)
            tvHistory.setLineSpacing(6f, 1.15f)

            switchEnable.isChecked = prefs.getBoolean("enabled", true)
            switchEnable.setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("enabled", checked).apply()
                PaymentHelper.updateForegroundNotificationIfConnected(this)
                if (checked) startSoundboxPulse(tvTotal) else stopSoundboxPulse()
            }

            switchCreditOnly.isChecked = prefs.getBoolean("credit_only", true)
            switchCreditOnly.setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("credit_only", checked).apply()
            }

            switchQuiet.isChecked = prefs.getBoolean("quiet_enabled", false)
            switchQuiet.setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("quiet_enabled", checked).apply()
                refreshDashboard(rebindListener = false)
            }

            btnVoice.text = "आवाज़: ${PaymentHelper.getVoiceProfile(this).label}"
            btnVoice.setOnClickListener { showVoiceDialog() }

            btnJingle.text = "जिंगल: ${prefs.getString("jingle_style", "DOUBLE_BEEP")}"
            btnJingle.setOnClickListener {
                val next = when (prefs.getString("jingle_style", "DOUBLE_BEEP")) {
                    "DOUBLE_BEEP" -> "CHIME"
                    "CHIME" -> "NONE"
                    else -> "DOUBLE_BEEP"
                }
                prefs.edit().putString("jingle_style", next).apply()
                btnJingle.text = "जिंगल: $next"
                PaymentHelper.playJingleAndThen(this) {}
            }

            btnNotif.setOnClickListener { handleNotificationPermissionClick() }

            btnBattery.setOnClickListener {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (pm.isIgnoringBatteryOptimizations(packageName)) {
                    Toast.makeText(this, "बैटरी छूट पहले से चालू है ✓", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    })
                } catch (_: Exception) {
                    try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    catch (_: Exception) { Toast.makeText(this, "बैटरी सेटिंग्स नहीं खुल सकी", Toast.LENGTH_SHORT).show() }
                }
            }

            btnSms.setOnClickListener { handleSmsPermissionClick() }

            btnTest.setOnClickListener {
                if (!prefs.getBoolean("enabled", true)) {
                    Toast.makeText(this, "पहले वॉइस अलर्ट ON करें", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (PaymentHelper.isQuietHours(this)) {
                    Toast.makeText(this, "Quiet Hours चालू है (असली पेमेंट अभी शांत रहेगा)", Toast.LENGTH_SHORT).show()
                }
                val (primary, fallback) = PaymentHelper.buildPaymentSpeechPair(this, "500.50", true, "रमेश")
                SoundboxSpeaker.enqueue(
                    this,
                    primary,
                    fallback,
                    playJingle = true,
                    isTest = true,
                    onFailed = {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(this, "आवाज़ इंजन तैयार नहीं हो सका — TTS सेटिंग जांचें", Toast.LENGTH_LONG).show()
                        }
                    }
                )
            }

            btnReplay.setOnClickListener {
                val last = PaymentHelper.getLastAnnouncement(this)
                if (last == null) {
                    Toast.makeText(this, "दोहराने के लिए अभी कोई पेमेंट नहीं है", Toast.LENGTH_SHORT).show()
                } else {
                    SoundboxSpeaker.enqueue(
                        this,
                        last.first,
                        last.second,
                        playJingle = false,
                        isTest = true,
                        onFailed = {
                            if (!isFinishing && !isDestroyed) {
                                Toast.makeText(this, "आवाज़ इंजन तैयार नहीं हो सका — TTS सेटिंग जांचें", Toast.LENGTH_LONG).show()
                            }
                        }
                    )
                }
            }

            btnAudioSettings.setOnClickListener { showAudioAndPinDialog() }

            etShop.setText(prefs.getString("shop_name", "खीमा राम काउंटर"))
            etUpi.setText(prefs.getString("upi_id", ""))
            etAmount.setText(prefs.getString("last_qr_amt", ""))

            btnQr.setOnClickListener { ensureCurrentQrSaved(showSuccessToast = true) }

            btnFullQr.setOnClickListener {
                if (!ensureCurrentQrSaved(showSuccessToast = false)) return@setOnClickListener
                val uri = prefs.getString("last_qr_uri", "") ?: ""
                val shopName = prefs.getString("shop_name", "खीमा राम काउंटर") ?: ""
                val upiId = prefs.getString("upi_id", "") ?: ""
                val amt = prefs.getString("last_qr_amt", "") ?: ""
                PaymentHelper.runBackground {
                    try {
                        val bmp = generateRealQr(uri, 720)
                        PaymentHelper.postMain {
                            if (!isFinishing && !isDestroyed) {
                                openFullScreenQr(bmp, shopName, upiId, amt)
                            } else {
                                try { bmp.recycle() } catch (_: Exception) {}
                            }
                        }
                    } catch (_: Exception) {
                        PaymentHelper.postMain {
                            if (!isFinishing && !isDestroyed) {
                                Toast.makeText(this, "फ़ुल-स्क्रीन QR नहीं खुल सका", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }

            btnShareQr.setOnClickListener {
                if (!ensureCurrentQrSaved(showSuccessToast = false)) return@setOnClickListener
                val uri = prefs.getString("last_qr_uri", "") ?: ""
                shareQrCardPng(
                    uri,
                    prefs.getString("shop_name", "खीमा राम काउंटर") ?: "",
                    prefs.getString("upi_id", "") ?: "",
                    prefs.getString("last_qr_amt", "") ?: ""
                )
            }

            btnShareCsv.setOnClickListener { showShareHisabDialog() }

            btnClearHistory.setOnClickListener {
                val confirmAction = {
                    AlertDialog.Builder(this)
                        .setTitle("हिस्ट्री साफ़ करें?")
                        .setMessage("क्या आप आज का हिसाब और पेमेंट लिस्ट साफ़ करना चाहते हैं?")
                        .setPositiveButton("हाँ") { _, _ ->
                            PaymentHelper.clearHistory(this)
                            refreshDashboard(rebindListener = false)
                            Toast.makeText(this, "हिस्ट्री साफ़ हो गई", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("नहीं", null)
                        .show()
                }
                if (PaymentHelper.isPinSet(this)) {
                    promptPinVerification("हिस्ट्री साफ़ करने के लिए 4-अंकों का PIN डालें") { confirmAction() }
                } else {
                    confirmAction()
                }
            }
        } catch (e: Throwable) {
            showCrashScreen("onCreate", e)
        }
    }

    private fun handleNotificationPermissionClick() {
        val prefs = getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
        val hasNotifAccess = NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
        val needsPostNotif = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

        if (needsPostNotif) {
            val askedBefore = prefs.getBoolean("post_notif_asked", false)
            val canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.POST_NOTIFICATIONS)
            if (askedBefore && !canAskAgain) {
                AlertDialog.Builder(this)
                    .setTitle("नोटिफिकेशन अलर्ट चालू करें")
                    .setMessage("Android में नोटिफिकेशन अनुमति बंद है। 'App Info खोलें' दबाकर Notifications चालू करें।")
                    .setPositiveButton("App Info खोलें") { _, _ -> openAppDetailsSettings() }
                    .setNeutralButton("लिसनर सेटिंग") { _, _ -> openNotificationListenerSettingsWithHint() }
                    .show()
                return
            }
            prefs.edit().putBoolean("post_notif_asked", true).apply()
            val reqCode = if (hasNotifAccess) 102 else 101
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), reqCode)
        } else {
            openNotificationListenerSettingsWithHint()
        }
    }

    private fun buildAsciiPayeeName(shop: String, upi: String): String {
        val asciiFromShop = shop.replace(Regex("[^A-Za-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(40)
        if (asciiFromShop.count { it in 'A'..'Z' || it in 'a'..'z' } >= 2) return asciiFromShop
        val fromUpi = upi.substringBefore("@")
            .replace(Regex("[^A-Za-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(30)
        return if (fromUpi.count { it in 'A'..'Z' || it in 'a'..'z' } >= 2) fromUpi else "KhimaRam"
    }

    private fun buildUpiQrUri(upi: String, shop: String, normalizedAmt: String): String {
        val safePa = Uri.encode(upi, "@")
        val safePn = Uri.encode(buildAsciiPayeeName(shop, upi))
        return if (normalizedAmt.isNotEmpty()) {
            "upi://pay?pa=$safePa&pn=$safePn&am=$normalizedAmt&cu=INR"
        } else {
            "upi://pay?pa=$safePa&pn=$safePn&cu=INR"
        }
    }

    private fun ensureCurrentQrSaved(showSuccessToast: Boolean): Boolean {
        val prefs = getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
        val upi = etUpi.text.toString().trim().lowercase(Locale.ROOT)
        if (!upiIdRegex.matches(upi)) {
            Toast.makeText(this, "सही UPI ID डालें (बिना स्पेस, जैसे name@ybl)", Toast.LENGTH_SHORT).show()
            return false
        }
        if (etUpi.text.toString() != upi) etUpi.setText(upi)

        val shop = etShop.text.toString().trim().take(50).ifEmpty { "खीमा राम काउंटर" }
        val amtRaw = etAmount.text.toString().trim()
        val normalizedAmt = if (amtRaw.isNotEmpty()) {
            val amtVal = PaymentHelper.normalizeMessageText(amtRaw).replace(",", "").toDoubleOrNull()
            val amtPaise = amtVal?.let { (it * 100.0).roundToLong() } ?: 0L
            if (amtVal == null || amtPaise <= 0L) {
                Toast.makeText(this, "सही रकम डालें (कम से कम ₹0.01) या बॉक्स खाली छोड़ें", Toast.LENGTH_SHORT).show()
                return false
            }
            if (amtVal > 100_000.0) {
                Toast.makeText(this, "ध्यान दें: सामान्य UPI लिमिट ₹1,00,000 है", Toast.LENGTH_SHORT).show()
            }
            PaymentHelper.normalizeAmount(amtRaw)
        } else {
            ""
        }

        val uri = buildUpiQrUri(upi, shop, normalizedAmt)
        prefs.edit()
            .putString("upi_id", upi)
            .putString("shop_name", shop)
            .putString("last_qr_uri", uri)
            .putString("last_qr_amt", normalizedAmt)
            .apply()
        updateQrInfoBadge(upi, normalizedAmt)
        renderSavedQrAsync(uri)
        if (showSuccessToast) {
            Toast.makeText(this, "नया UPI QR कोड तैयार हो गया", Toast.LENGTH_SHORT).show()
        }
        return true
    }

    private fun openAppDetailsSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (_: Exception) {
            Toast.makeText(this, "ऐप सेटिंग्स नहीं खुल सकी", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openNotificationListenerSettingsWithHint() {
        val hasNotifAccess = NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
        if (!hasNotifAccess && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            AlertDialog.Builder(this)
                .setTitle("नोटिफिकेशन एक्सेस चालू करें")
                .setMessage("अगली स्क्रीन पर 'खीमा राम साउंडबॉक्स' चालू करें।\n\nअगर स्विच बंद (ग्रे / Restricted setting) दिखे, तो पहले 'App Info खोलें' दबाकर ऊपर 3 डॉट्स से 'Allow restricted settings' चालू करें।")
                .setPositiveButton("नोटिफिकेशन सेटिंग खोलें") { _, _ ->
                    try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                    catch (_: Exception) { Toast.makeText(this, "सेटिंग्स नहीं खुल सकी", Toast.LENGTH_SHORT).show() }
                }
                .setNeutralButton("App Info खोलें") { _, _ -> openAppDetailsSettings() }
                .show()
        } else {
            try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            catch (_: Exception) { Toast.makeText(this, "सेटिंग्स नहीं खुल सकी", Toast.LENGTH_SHORT).show() }
        }
    }

    private fun showSmsRestrictedSettingsDialog() {
        AlertDialog.Builder(this)
            .setTitle("SMS परमिशन सेटिंग से चालू करें")
            .setMessage("SMS परमिशन ब्लॉक या Restricted है। 'App Info खोलें' दबाएं -> ऊपर 3 डॉट्स से 'Allow restricted settings' चालू करें -> फिर Permissions में जाकर SMS की अनुमति दें।")
            .setPositiveButton("App Info खोलें") { _, _ -> openAppDetailsSettings() }
            .setNegativeButton("बंद करें", null)
            .show()
    }

    private fun handleSmsPermissionClick() {
        val hasSms = ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        if (hasSms) {
            Toast.makeText(this, "SMS परमिशन पहले से चालू है ✓", Toast.LENGTH_SHORT).show()
            return
        }
        val prefs = getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
        val askedBefore = prefs.getBoolean("sms_perm_asked", false)
        val canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.RECEIVE_SMS)

        if (askedBefore && !canAskAgain) {
            showSmsRestrictedSettingsDialog()
            return
        }

        prefs.edit().putBoolean("sms_perm_asked", true).apply()
        val perms = mutableListOf(Manifest.permission.RECEIVE_SMS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), 100)
    }

    private fun updateQrInfoBadge(upi: String, amt: String) {
        tvQrInfo.text = when {
            upi.isBlank() -> "अभी कोई QR नहीं बना है"
            amt.isNotEmpty() -> "सक्रिय QR: $upi  •  तय रकम: ₹$amt"
            else -> "सक्रिय QR: $upi  •  खुली रकम"
        }
    }

    private fun showShareHisabDialog() {
        val options = arrayOf(
            "आज की समरी शेयर करें (WhatsApp टेक्स्ट)",
            "पूरा हिसाब CSV फ़ाइल शेयर करें (Excel)"
        )
        AlertDialog.Builder(this)
            .setTitle("हिसाब कैसे शेयर करें?")
            .setItems(options) { d, which ->
                if (which == 0) {
                    val summary = PaymentHelper.buildDailySummaryText(this)
                    try {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "आज का हिसाब - खीमा राम साउंडबॉक्स")
                            putExtra(Intent.EXTRA_TEXT, summary)
                        }
                        startActivity(Intent.createChooser(share, "आज की समरी शेयर करें"))
                    } catch (_: Exception) {
                        Toast.makeText(this, "शेयर करने में दिक्कत आई", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    shareCsvReportAsync(PaymentHelper.getCsvLog(this))
                }
                d.dismiss()
            }
            .show()
    }

    private fun shareQrCardPng(upiUri: String, shopName: String, upiId: String, amt: String) {
        PaymentHelper.runBackground {
            var qr: Bitmap? = null
            var card: Bitmap? = null
            try {
                qr = generateRealQr(upiUri, 680)
                val cardW = 840
                val cardH = 1040
                card = Bitmap.createBitmap(cardW, cardH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(card)
                canvas.drawColor(Color.WHITE)

                val headerPaint = Paint().apply { color = Color.parseColor("#1B5E20") }
                canvas.drawRect(0f, 0f, cardW.toFloat(), 150f, headerPaint)

                val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = 44f
                    typeface = Typeface.DEFAULT_BOLD
                    textAlign = Paint.Align.CENTER
                }
                while (titlePaint.textSize > 22f && titlePaint.measureText(shopName) > cardW - 80f) {
                    titlePaint.textSize -= 2f
                }
                canvas.drawText(shopName, cardW / 2f, 92f, titlePaint)
                canvas.drawBitmap(qr, (cardW - qr.width) / 2f, 185f, null)

                val infoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#1B3B20")
                    textSize = 32f
                    textAlign = Paint.Align.CENTER
                }
                while (infoPaint.textSize > 20f && infoPaint.measureText(upiId) > cardW - 80f) {
                    infoPaint.textSize -= 2f
                }
                canvas.drawText(upiId, cardW / 2f, 930f, infoPaint)
                if (amt.isNotEmpty()) {
                    infoPaint.textSize = 34f
                    infoPaint.typeface = Typeface.DEFAULT_BOLD
                    canvas.drawText("रकम: ₹$amt", cardW / 2f, 985f, infoPaint)
                }

                val file = File(cacheDir, "khimaram_upi_qr.png")
                FileOutputStream(file).use { out ->
                    card.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                val fileUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                PaymentHelper.postMain {
                    if (isFinishing || isDestroyed) return@postMain
                    try {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "image/png"
                            putExtra(Intent.EXTRA_STREAM, fileUri)
                            putExtra(Intent.EXTRA_TEXT, "$shopName - UPI ID: $upiId")
                            clipData = ClipData.newRawUri("UPI QR", fileUri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(share, "QR फ़ोटो शेयर करें"))
                    } catch (_: Exception) {
                        Toast.makeText(this, "QR शेयर करने में दिक्कत आई", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (_: Exception) {
                PaymentHelper.postMain {
                    if (isFinishing || isDestroyed) return@postMain
                    Toast.makeText(this, "QR फ़ोटो नहीं बन सकी", Toast.LENGTH_SHORT).show()
                }
            } finally {
                try { qr?.recycle() } catch (_: Exception) {}
                try { card?.recycle() } catch (_: Exception) {}
            }
        }
    }

    private fun shareCsvReportAsync(csv: String) {
        if (csv.lines().count { it.isNotBlank() } <= 1) {
            Toast.makeText(this, "अभी शेयर करने के लिए कोई हिसाब नहीं है", Toast.LENGTH_SHORT).show()
            return
        }
        PaymentHelper.runBackground {
            try {
                val file = File(cacheDir, "khimaram_soundbox_hisab.csv")
                file.writeText("\uFEFF$csv", Charsets.UTF_8)
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                PaymentHelper.postMain {
                    if (isFinishing || isDestroyed) return@postMain
                    try {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "text/csv"
                            putExtra(Intent.EXTRA_SUBJECT, "खीमा राम साउंडबॉक्स हिसाब")
                            putExtra(Intent.EXTRA_STREAM, uri)
                            clipData = ClipData.newRawUri("CSV Report", uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(share, "CSV फ़ाइल शेयर करें"))
                    } catch (_: Exception) {
                        Toast.makeText(this, "शेयर करने में दिक्कत आई", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (_: Exception) {
                PaymentHelper.postMain {
                    if (isFinishing || isDestroyed) return@postMain
                    try {
                        val fallback = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "खीमा राम साउंडबॉक्स हिसाब")
                            putExtra(Intent.EXTRA_TEXT, csv)
                        }
                        startActivity(Intent.createChooser(fallback, "हिसाब शेयर करें"))
                    } catch (_: Exception) {
                        Toast.makeText(this, "शेयर करने में दिक्कत आई", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun showAudioAndPinDialog() {
        val prefs = getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
        val boostOn = prefs.getBoolean("auto_volume_boost", true)
        val boostPct = prefs.getInt("boost_volume_percent", 90)
        val payerOn = PaymentHelper.isAnnouncePayerEnabled(this)
        val rateOff = prefs.getFloat("rate_offset", 0.0f)
        val speedLabel = when {
            rateOff < -0.05f -> "धीमी"
            rateOff > 0.05f -> "तेज़"
            else -> "सामान्य"
        }
        val pitchOff = prefs.getFloat("pitch_offset", 0.0f)
        val pitchLabel = when {
            pitchOff < -0.05f -> "गहरी"
            pitchOff > 0.05f -> "पतली"
            else -> "सामान्य"
        }
        val qStart = PaymentHelper.getQuietStart(this)
        val qEnd = PaymentHelper.getQuietEnd(this)
        val qFormatted = String.format(Locale.US, "%02d:00 - %02d:00", qStart, qEnd)
        val pinLabel = if (PaymentHelper.isPinSet(this)) "लगा हुआ है (हटाएं)" else "नहीं लगा (सेट करें)"

        val items = arrayOf(
            "ऑटो वॉल्यूम बूस्ट: ${if (boostOn) "चालू" else "बंद"} ($boostPct%)",
            "वॉइस स्पीड बदलें: $speedLabel",
            "वॉइस पिच बदलें: $pitchLabel",
            "ग्राहक का नाम बोलें: ${if (payerOn) "चालू (ON)" else "बंद (OFF)"}",
            "Quiet Hours समय बदलें ($qFormatted)",
            "हिस्ट्री सुरक्षा PIN: $pinLabel",
            "TTS इंजन चुनें (इन-ऐप)",
            "फ़ोन की TTS सिस्टम सेटिंग खोलें"
        )

        AlertDialog.Builder(this)
            .setTitle("साउंड व PIN सेटिंग्स")
            .setItems(items) { d, which ->
                when (which) {
                    0 -> {
                        val nextPct = when {
                            !boostOn -> 70
                            boostPct < 85 -> 85
                            boostPct < 100 -> 100
                            else -> 0
                        }
                        if (nextPct == 0) {
                            prefs.edit().putBoolean("auto_volume_boost", false).apply()
                            Toast.makeText(this, "ऑटो वॉल्यूम बूस्ट बंद किया गया", Toast.LENGTH_SHORT).show()
                        } else {
                            prefs.edit().putBoolean("auto_volume_boost", true).putInt("boost_volume_percent", nextPct).apply()
                            Toast.makeText(this, "ऑटो वॉल्यूम बूस्ट: $nextPct%", Toast.LENGTH_SHORT).show()
                        }
                    }
                    1 -> {
                        val nextRate = when {
                            rateOff < -0.05f -> 0.0f
                            rateOff > 0.05f -> -0.15f
                            else -> 0.15f
                        }
                        prefs.edit().putFloat("rate_offset", nextRate).apply()
                        val (p, f) = PaymentHelper.buildPaymentSpeechPair(this, "500", true)
                        SoundboxSpeaker.enqueue(this, p, f, playJingle = false, isTest = true)
                    }
                    2 -> {
                        val nextPitch = when {
                            pitchOff < -0.05f -> 0.0f
                            pitchOff > 0.05f -> -0.15f
                            else -> 0.15f
                        }
                        prefs.edit().putFloat("pitch_offset", nextPitch).apply()
                        val (p, f) = PaymentHelper.buildPaymentSpeechPair(this, "500", true)
                        SoundboxSpeaker.enqueue(this, p, f, playJingle = false, isTest = true)
                    }
                    3 -> {
                        val next = !payerOn
                        prefs.edit().putBoolean("announce_payer", next).apply()
                        Toast.makeText(this, "ग्राहक का नाम बोलना: ${if (next) "चालू" else "बंद"}", Toast.LENGTH_SHORT).show()
                    }
                    4 -> showQuietHoursPresetDialog()
                    5 -> {
                        if (PaymentHelper.isPinSet(this)) {
                            promptPinVerification("PIN हटाने के लिए पुराना PIN डालें") {
                                PaymentHelper.clearPin(this)
                                Toast.makeText(this, "PIN हटा दिया गया", Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            promptSetNewPin()
                        }
                    }
                    6 -> showTtsEnginePickerDialog()
                    7 -> {
                        try { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
                        catch (_: Exception) { Toast.makeText(this, "TTS सेटिंग्स नहीं खुल सकी", Toast.LENGTH_SHORT).show() }
                    }
                }
                d.dismiss()
            }
            .show()
    }

    private fun showTtsEnginePickerDialog() {
        try {
            val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
            val services = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentServices(intent, 0)
            }
            if (services.isEmpty()) {
                Toast.makeText(this, "कोई अलग TTS इंजन नहीं मिला", Toast.LENGTH_SHORT).show()
                return
            }
            val labels = mutableListOf("सिस्टम डिफ़ॉल्ट")
            val pkgs = mutableListOf("")
            services.forEach { ri ->
                val pkg = ri.serviceInfo?.packageName ?: return@forEach
                if (pkg !in pkgs) {
                    labels.add(ri.loadLabel(packageManager)?.toString() ?: pkg)
                    pkgs.add(pkg)
                }
            }
            val prefs = getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
            val saved = prefs.getString("tts_engine", "") ?: ""
            val curIdx = pkgs.indexOf(saved).coerceAtLeast(0)

            AlertDialog.Builder(this)
                .setTitle("TTS इंजन चुनें")
                .setSingleChoiceItems(labels.toTypedArray(), curIdx) { d, i ->
                    val chosen = pkgs[i]
                    if (chosen.isBlank()) prefs.edit().remove("tts_engine").apply()
                    else prefs.edit().putString("tts_engine", chosen).apply()
                    SoundboxSpeaker.reloadEngine(this)
                    Toast.makeText(this, "इंजन सेट हुआ: ${labels[i]}", Toast.LENGTH_SHORT).show()
                    d.dismiss()
                }
                .show()
        } catch (_: Exception) {
            try { startActivity(Intent("com.android.settings.TTS_SETTINGS")) } catch (_: Exception) {}
        }
    }

    private fun showQuietHoursPresetDialog() {
        val presets = arrayOf("रात 10 से सुबह 6 (22:00 - 06:00)", "रात 9 से सुबह 7 (21:00 - 07:00)", "रात 11 से सुबह 6 (23:00 - 06:00)", "रात 8 से सुबह 8 (20:00 - 08:00)")
        val hours = arrayOf(Pair(22, 6), Pair(21, 7), Pair(23, 6), Pair(20, 8))
        AlertDialog.Builder(this)
            .setTitle("Quiet Hours समय चुनें")
            .setItems(presets) { d, i ->
                getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE).edit()
                    .putInt("quiet_start", hours[i].first)
                    .putInt("quiet_end", hours[i].second)
                    .apply()
                refreshDashboard(rebindListener = false)
                d.dismiss()
            }
            .show()
    }

    private fun wrapDialogInput(editText: EditText): FrameLayout {
        return FrameLayout(this).apply {
            setPadding(dp(22), dp(10), dp(22), dp(4))
            addView(editText)
        }
    }

    private fun promptSetNewPin() {
        val input = EditText(this).apply {
            hint = "4 अंकों का नया PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(4))
        }
        AlertDialog.Builder(this)
            .setTitle("नया 4-अंकों का PIN सेट करें")
            .setView(wrapDialogInput(input))
            .setPositiveButton("सेव करें") { _, _ ->
                val pin = input.text.toString().trim()
                if (pin.length == 4) {
                    PaymentHelper.setPin(this, pin)
                    Toast.makeText(this, "PIN सुरक्षित रूप से सेव हो गया", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "कृपया पूरे 4 अंक डालें", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("रद्द करें", null)
            .show()
    }

    private fun promptPinVerification(title: String, onSuccess: () -> Unit) {
        val input = EditText(this).apply {
            hint = "4 अंकों का PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(4))
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(wrapDialogInput(input))
            .setPositiveButton("जांचें") { _, _ ->
                if (PaymentHelper.verifyPin(this, input.text.toString().trim())) {
                    onSuccess()
                } else {
                    Toast.makeText(this, "गलत PIN!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("रद्द करें", null)
            .show()
    }

    override fun onStart() {
        super.onStart()
        if (hasCrashed) return
        try {
            val filter = IntentFilter(PaymentHelper.ACTION_PAYMENT_UPDATE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(paymentUpdateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(paymentUpdateReceiver, filter)
            }
            if (getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE).getBoolean("enabled", true)) {
                startSoundboxPulse(tvTotal)
            }
        } catch (e: Throwable) {
            showCrashScreen("onStart", e)
        }
    }

    override fun onStop() {
        stopSoundboxPulse()
        try { unregisterReceiver(paymentUpdateReceiver) } catch (_: Exception) {}
        super.onStop()
    }

    override fun onDestroy() {
        stopSoundboxPulse()
        try { activeQrDialog?.dismiss() } catch (_: Exception) {}
        activeQrDialog = null
        super.onDestroy()
    }

    private fun renderSavedQrAsync(uri: String) {
        if (uri.isBlank() || uri == lastRenderedQrUri) return
        lastRenderedQrUri = uri
        PaymentHelper.runBackground {
            try {
                val bmp = generateRealQr(uri, 520)
                PaymentHelper.postMain {
                    if (!isFinishing && !isDestroyed && lastRenderedQrUri == uri) {
                        qrImage.setImageBitmap(bmp)
                    } else {
                        try { bmp.recycle() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
                PaymentHelper.postMain {
                    lastRenderedQrUri = null
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this, "QR बनाने में दिक्कत आई", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun refreshDashboard(rebindListener: Boolean) {
        if (hasCrashed) return
        try {
            val prefs = getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
            val hasNotifAccess = NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
            val isServiceBound = SoundboxNotificationService.isConnected
            val hasPostNotif = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            val inQuietNow = PaymentHelper.isQuietHours(this)

            tvPermStatus.text = when {
                !hasNotifAccess -> "नोटिफिकेशन सेवा: बंद है (बटन 1 दबाएं)"
                !isServiceBound -> "नोटिफिकेशन सेवा: कनेक्ट नहीं है (बटन 1 से बंद-चालू करें / बैटरी छूट दें)"
                !hasPostNotif -> "नोटिफिकेशन सेवा चालू है (बटन 1 से अलर्ट अनुमति दें)"
                inQuietNow -> "नोटिफिकेशन सेवा: चालू है ✓  •  🌙 Quiet Hours सक्रिय"
                else -> "नोटिफिकेशन सेवा: चालू है ✓"
            }
            btnNotif.text = if (hasNotifAccess && isServiceBound && hasPostNotif) "1. नोटिफिकेशन ✓" else "1. नोटिफिकेशन"
            if (rebindListener && hasNotifAccess && !isServiceBound && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try { NotificationListenerService.requestRebind(ComponentName(this, SoundboxNotificationService::class.java)) } catch (_: Exception) {}
            }

            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val isIgnoringBattery = pm.isIgnoringBatteryOptimizations(packageName)
            btnBattery.text = if (isIgnoringBattery) "2. बैटरी ✓" else "2. बैटरी"

            val hasSms = ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
            btnSms.text = if (hasSms) "3. SMS चालू ✓" else "3. SMS परमिशन"

            val qFormatted = String.format(Locale.US, "%02d:00 - %02d:00", PaymentHelper.getQuietStart(this), PaymentHelper.getQuietEnd(this))
            switchQuiet.text = "Quiet Hours ($qFormatted)"

            val stats = PaymentHelper.getDashboardStats(this)
            tvTotal.text = "आज आया: ₹${stats[0]} (${stats[2]} पेमेंट)\nआज गया: ₹${stats[1]}"
            tvYesterday.text = "कल का कलेक्शन: ₹${stats[3]}"

            PaymentHelper.updateForegroundNotificationIfConnected(this)

            val hist = PaymentHelper.getHistory(this)
            tvHistory.text = if (hist.isBlank()) "अभी कोई पेमेंट रिकॉर्ड नहीं है।" else hist

            val savedUpi = prefs.getString("upi_id", "") ?: ""
            val savedShop = prefs.getString("shop_name", "खीमा राम काउंटर") ?: "खीमा राम काउंटर"
            val savedAmt = prefs.getString("last_qr_amt", "") ?: ""
            var savedUri = prefs.getString("last_qr_uri", "") ?: ""
            if (savedUpi.isNotBlank() && savedUri.isNotBlank()) {
                val expectedUri = buildUpiQrUri(savedUpi, savedShop, savedAmt)
                if (savedUri != expectedUri) {
                    savedUri = expectedUri
                    prefs.edit().putString("last_qr_uri", savedUri).apply()
                }
            }
            updateQrInfoBadge(if (savedUri.isNotBlank()) savedUpi else "", savedAmt)
            renderSavedQrAsync(savedUri)
        } catch (e: Throwable) {
            showCrashScreen("refreshDashboard", e)
        }
    }

    private fun showVoiceDialog() {
        val profiles = VoiceProfile.entries
        val labels = profiles.map { it.label }.toTypedArray()
        val prefs = getSharedPreferences(PaymentHelper.PREFS, Context.MODE_PRIVATE)
        val currentIdx = profiles.indexOf(PaymentHelper.getVoiceProfile(this)).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("आवाज़ चुनें")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                val chosen = profiles[which]
                prefs.edit().putString("voice_profile", chosen.name).apply()
                btnVoice.text = "आवाज़: ${chosen.label}"
                val (p, f) = PaymentHelper.buildPaymentSpeechPair(this, "500", true)
                SoundboxSpeaker.enqueue(this, p, f, playJingle = false, isTest = true)
                dialog.dismiss()
            }
            .show()
    }

    private fun openFullScreenQr(bitmap: Bitmap, shopName: String, upiId: String, amt: String) {
        try { activeQrDialog?.dismiss() } catch (_: Exception) {}
        val dialog = Dialog(this, androidx.appcompat.R.style.Theme_AppCompat_Light_NoActionBar)
        activeQrDialog = dialog
        dialog.setCanceledOnTouchOutside(false)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.WHITE))
        dialog.window?.attributes = dialog.window?.attributes?.apply { screenBrightness = 1.0f }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            fitsSystemWindows = true
            setBackgroundColor(Color.WHITE)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.WHITE)
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }
        val tv = TextView(this).apply {
            text = shopName
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#1B5E20"))
            setPadding(0, 0, 0, dp(6))
        }
        val tvSub = TextView(this).apply {
            text = if (amt.isNotEmpty()) "$upiId  •  रकम: ₹$amt" else upiId
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.DKGRAY)
            setPadding(0, 0, 0, dp(16))
        }
        val minDim = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        val qrSizePx = (minDim * 0.68f).toInt().coerceIn(dp(180), dp(300))
        val iv = ImageView(this).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(qrSizePx, qrSizePx)
        }
        val btnClose = Button(this).apply {
            text = "बंद करें"
            setTextColor(Color.WHITE)
            styleRounded(this, Color.parseColor("#1B5E20"), Color.TRANSPARENT, 12)
            layoutParams = LinearLayout.LayoutParams(dp(180), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(20)
            }
            setOnClickListener { dialog.dismiss() }
        }

        dialog.setOnDismissListener {
            if (activeQrDialog === dialog) activeQrDialog = null
            iv.setImageDrawable(null)
            try { if (!bitmap.isRecycled) bitmap.recycle() } catch (_: Exception) {}
        }

        box.addView(tv)
        box.addView(tvSub)
        box.addView(iv)
        box.addView(btnClose)
        scroll.addView(box)
        dialog.setContentView(scroll)
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasCrashed) return
        when (requestCode) {
            101 -> {
                openNotificationListenerSettingsWithHint()
                refreshDashboard(rebindListener = false)
            }
            100 -> {
                val hasSms = ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
                if (!hasSms && !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.RECEIVE_SMS)) {
                    showSmsRestrictedSettingsDialog()
                }
                refreshDashboard(rebindListener = false)
            }
            102 -> refreshDashboard(rebindListener = false)
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasCrashed) return
        try {
            refreshDashboard(rebindListener = true)
        } catch (e: Throwable) {
            showCrashScreen("onResume", e)
        }
    }

    private fun generateRealQr(content: String, size: Int): Bitmap {
        val hints = mapOf(
            EncodeHintType.MARGIN to 1,
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M
        )
        val bitMatrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            val offset = y * size
            for (x in 0 until size) {
                pixels[offset + x] = if (bitMatrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        bmp.setPixels(pixels, 0, size, 0, 0, size, size)
        return bmp
    }
}
