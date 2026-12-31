package com.simlink.app

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.*
import android.text.InputType
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.*

object Config {
    private const val PREF = "simlink_prefs"

    fun save(ctx: Context, url: String, key: String, pin: String, ntfy: String, web: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("url", url.trim().removeSuffix("/"))
            .putString("key", key.trim())
            .putString("pin", pin.trim())
            .putString("ntfy", ntfy.trim())
            .putString("webapp", web.trim())
            .apply()
    }

    fun getUrl(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("url", "") ?: ""
    fun getKey(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("key", "") ?: ""
    fun getPin(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("pin", "") ?: ""
    fun getNtfy(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("ntfy", "") ?: ""
    fun getWebApp(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("webapp", "") ?: ""
    fun isConfigured(ctx: Context) = getUrl(ctx).isNotEmpty() && getKey(ctx).isNotEmpty() && getPin(ctx).length >= 4
}

object SupabaseClient {
    private fun postRpc(ctx: Context, fn: String, payload: JSONObject): String? {
        if (!Config.isConfigured(ctx)) return null
        val conn = (URL("${Config.getUrl(ctx)}/rest/v1/rpc/$fn").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10000
            readTimeout = 10000
            doOutput = true
            setRequestProperty("apikey", Config.getKey(ctx))
            setRequestProperty("Authorization", "Bearer ${Config.getKey(ctx)}")
            setRequestProperty("Content-Type", "application/json")
        }
        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload.toString()) }
            if (conn.responseCode in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else null
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    fun addEvent(ctx: Context, type: String, sim: Int, phone: String, body: String) {
        postRpc(ctx, "add_event", JSONObject().apply {
            put("p_pin", Config.getPin(ctx))
            put("p_type", type)
            put("p_sim_slot", sim)
            put("p_phone", phone)
            put("p_body", body)
        })
    }

    fun getPendingCommands(ctx: Context): JSONArray {
        val res = postRpc(ctx, "get_pending_commands", JSONObject().put("p_pin", Config.getPin(ctx))) ?: return JSONArray()
        return try { JSONArray(res) } catch (e: Exception) { JSONArray() }
    }

    fun completeCommand(ctx: Context, id: Long, status: String, result: String) {
        postRpc(ctx, "complete_command", JSONObject().apply {
            put("p_pin", Config.getPin(ctx))
            put("p_id", id)
            put("p_status", status)
            put("p_result", result)
        })
    }

    fun sendNtfy(ctx: Context, title: String, msg: String, urgent: Boolean) {
        val topic = Config.getNtfy(ctx)
        if (topic.isEmpty()) return
        try {
            val conn = (URL("https://ntfy.sh/$topic").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Title", title)
                setRequestProperty("Priority", if (urgent) "urgent" else "high")
                setRequestProperty("Tags", if (urgent) "telephone_receiver" else "envelope")
                val web = Config.getWebApp(ctx)
                if (web.startsWith("http")) setRequestProperty("Click", web)
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(msg) }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {}
    }
}

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (msgs.isNullOrEmpty()) return
        val sender = msgs[0].displayOriginatingAddress ?: "Unknown"
        val body = msgs.joinToString("") { it.messageBody ?: "" }
        val simSlot = detectSim(context, intent)
        val pending = goAsync()
        Executors.newSingleThreadExecutor().execute {
            try {
                SupabaseClient.addEvent(context, "sms_in", simSlot, sender, body)
                SupabaseClient.sendNtfy(context, "SimLink SMS - SIM $simSlot", "از: $sender\n$body", false)
            } finally {
                pending.finish()
            }
        }
    }

    private fun detectSim(ctx: Context, intent: Intent): Int {
        val extras = intent.extras ?: return 1
        val subId = extras.getInt("subscription", -1)
        if (subId != -1 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            val info = ctx.getSystemService(SubscriptionManager::class.java)?.getActiveSubscriptionInfo(subId)
            if (info != null) return info.simSlotIndex + 1
        }
        val slot = extras.getInt("slot", -1)
        return if (slot >= 0) slot + 1 else 1
    }
}

class CallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER) ?: "شماره ناشناس"
        val type = when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> "call_ringing"
            TelephonyManager.EXTRA_STATE_OFFHOOK -> "call_answered"
            TelephonyManager.EXTRA_STATE_IDLE -> "call_ended"
            else -> return
        }
        val pending = goAsync()
        Executors.newSingleThreadExecutor().execute {
            try {
                val msg = when (type) {
                    "call_ringing" -> "تماس ورودی از $number"
                    "call_answered" -> "تماس پاسخ داده شد ($number)"
                    else -> "تماس پایان یافت ($number)"
                }
                SupabaseClient.addEvent(context, type, 1, number, msg)
                if (type == "call_ringing") {
                    SupabaseClient.sendNtfy(context, "SimLink Call", "تماس ورودی از: $number", true)
                }
            } finally {
                pending.finish()
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Config.isConfigured(context)) {
            ContextCompat.startForegroundService(context, Intent(context, BridgeService::class.java))
        }
    }
}

class BridgeService : Service() {
    private var scheduler: ScheduledExecutorService? = null

    override fun onCreate() {
        super.onCreate()
        val chId = "simlink_gateway"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(chId, "SimLink Gateway", NotificationManager.IMPORTANCE_LOW)
        )
        val notif = NotificationCompat.Builder(this, chId)
            .setContentTitle("SimLink فعال است")
            .setContentText("در حال همگام‌سازی پیامک، تماس و USSD")
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, notif)
        }
        scheduler = Executors.newSingleThreadScheduledExecutor()
        scheduler?.scheduleWithFixedDelay({
            if (Config.isConfigured(this)) {
                val cmds = SupabaseClient.getPendingCommands(this)
                for (i in 0 until cmds.length()) handleCommand(cmds.getJSONObject(i))
            }
        }, 1, 3, TimeUnit.SECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY
    override fun onDestroy() { scheduler?.shutdownNow(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null

    private fun handleCommand(cmd: JSONObject) {
        val id = cmd.getLong("id")
        val action = cmd.optString("action")
        val sim = cmd.optInt("sim_slot", 1)
        val target = cmd.optString("target")
        val body = cmd.optString("body")
        try {
            when (action) {
                "send_sms" -> {
                    sendSms(sim, target, body)
                    SupabaseClient.addEvent(this, "sms_out", sim, target, body)
                    SupabaseClient.completeCommand(this, id, "done", "ارسال شد")
                }
                "ussd" -> runUssd(id, sim, target)
                "answer_call" -> {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) {
                        @Suppress("DEPRECATION")
                        getSystemService(TelecomManager::class.java).acceptRingingCall()
                        SupabaseClient.completeCommand(this, id, "done", "پاسخ داده شد")
                    }
                }
                "reject_call" -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) {
                        @Suppress("DEPRECATION")
                        getSystemService(TelecomManager::class.java).endCall()
                        SupabaseClient.completeCommand(this, id, "done", "رد شد")
                    }
                }
                "dial" -> {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) {
                        getSystemService(TelecomManager::class.java).placeCall(Uri.fromParts("tel", target, null), Bundle())
                        SupabaseClient.completeCommand(this, id, "done", "شماره‌گیری شد")
                    }
                }
            }
        } catch (e: Exception) {
            SupabaseClient.completeCommand(this, id, "error", e.message ?: "خطا")
        }
    }

    private fun getSubId(simSlot: Int): Int? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return null
        return getSystemService(SubscriptionManager::class.java)?.getActiveSubscriptionInfoForSimSlotIndex(simSlot - 1)?.subscriptionId
    }

    private fun sendSms(simSlot: Int, target: String, msg: String) {
        val subId = getSubId(simSlot)
        val mgr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val def = getSystemService(SmsManager::class.java)
            if (subId != null) def.createForSubscriptionId(subId) else def
        } else {
            @Suppress("DEPRECATION")
            if (subId != null) SmsManager.getSmsManagerForSubscriptionId(subId) else SmsManager.getDefault()
        }
        mgr.sendMultipartTextMessage(target, null, mgr.divideMessage(msg), null, null)
    }

    private fun runUssd(cmdId: Long, simSlot: Int, code: String) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) return
        val base = getSystemService(TelephonyManager::class.java)
        val subId = getSubId(simSlot)
        val tm = if (subId != null) base.createForSubscriptionId(subId) else base
        tm.sendUssdRequest(code, object : TelephonyManager.UssdResponseCallback() {
            override fun onReceiveUssdResponse(t: TelephonyManager, req: String, res: CharSequence) {
                Executors.newSingleThreadExecutor().execute {
                    SupabaseClient.completeCommand(this@BridgeService, cmdId, "done", res.toString())
                    SupabaseClient.addEvent(this@BridgeService, "ussd_result", simSlot, req, res.toString())
                }
            }
            override fun onReceiveUssdResponseFailed(t: TelephonyManager, req: String, err: Int) {
                Executors.newSingleThreadExecutor().execute {
                    SupabaseClient.completeCommand(this@BridgeService, cmdId, "error", "خطای $err")
                }
            }
        }, Handler(Looper.getMainLooper()))
    }
}

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        fun field(hint: String, text: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
            this.hint = hint
            setText(text)
            inputType = type
            layout.addView(this)
        }

        layout.addView(TextView(this).apply {
            text = "SimLink Gateway"
            textSize = 22f
            setPadding(0, 0, 0, 24)
        })

        val etUrl = field("Supabase Project URL", Config.getUrl(this), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val etKey = field("Supabase Anon Public Key", Config.getKey(this))
        val etPin = field("SimLink PIN (حداقل ۴ رقم)", Config.getPin(this), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val etNtfy = field("ntfy Topic (اعلان قفل آیفون)", Config.getNtfy(this))
        val etWeb = field("لینک وب‌اپ گیت‌هاب (اختیاری)", Config.getWebApp(this), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)

        val btnPerms = Button(this).apply { text = "۱. دادن دسترسی‌ها و حذف محدودیت باتری" }
        val btnStart = Button(this).apply { text = "۲. ذخیره و شروع سرویس SimLink" }
        val tvStatus = TextView(this).apply {
            text = if (Config.isConfigured(this@MainActivity)) "وضعیت: درگاه SimLink فعال است ✅" else "وضعیت: آماده تنظیم"
            textSize = 15f
            setPadding(0, 24, 0, 0)
        }

        layout.addView(btnPerms)
        layout.addView(btnStart)
        layout.addView(tvStatus)
        setContentView(ScrollView(this).apply { addView(layout) })

        btnPerms.setOnClickListener {
            val perms = mutableListOf(
                Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS,
                Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.READ_CALL_LOG, Manifest.permission.CALL_PHONE,
                Manifest.permission.ANSWER_PHONE_CALLS
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms.add(Manifest.permission.POST_NOTIFICATIONS)
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), 101)
            if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }
        }

        btnStart.setOnClickListener {
            if (etUrl.text.isBlank() || etKey.text.isBlank() || etPin.text.toString().trim().length < 4) {
                Toast.makeText(this, "لطفاً URL، کلید و PIN (حداقل ۴ رقم) را وارد کنید", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            Config.save(this, etUrl.text.toString(), etKey.text.toString(), etPin.text.toString(), etNtfy.text.toString(), etWeb.text.toString())
            ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
            tvStatus.text = "وضعیت: درگاه SimLink فعال و در حال اجرا است ✅"
        }

        if (Config.isConfigured(this)) {
            ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
        }
    }
}
