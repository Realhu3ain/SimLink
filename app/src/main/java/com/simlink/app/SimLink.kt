package com.simlink.app

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.*
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.*
import android.text.InputType
import android.view.Gravity
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import kotlin.concurrent.thread

object Config {
    private const val PREF = "simlink_prefs"
    fun get(ctx: Context, key: String, def: String = ""): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(key, def) ?: def

    fun set(ctx: Context, key: String, value: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(key, value.trim()).apply()
    }

    fun isReady(ctx: Context): Boolean =
        get(ctx, "sb_url").startsWith("http") &&
        get(ctx, "sb_key").length > 20 &&
        get(ctx, "pin").length >= 4
}

object RootShell {
    fun isRooted(): Boolean {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out.contains("uid=0")
        } catch (_: Exception) {
            false
        }
    }

    fun run(cmd: String): Pair<Boolean, String> {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val out = p.inputStream.bufferedReader().readText().trim()
            val err = p.errorStream.bufferedReader().readText().trim()
            val code = p.waitFor()
            val combined = listOf(out, err).filter { it.isNotEmpty() }.joinToString("\n")
            Pair(code == 0, if (combined.isNotEmpty()) combined else if (code == 0) "OK" else "Exit $code")
        } catch (e: Exception) {
            Pair(false, e.message ?: "Root error")
        }
    }
}

object SupabaseClient {
    fun rpc(ctx: Context, fn: String, params: JSONObject): Pair<Boolean, String> {
        val url = Config.get(ctx, "sb_url").trimEnd('/')
        val key = Config.get(ctx, "sb_key")
        if (url.isEmpty() || key.isEmpty()) return Pair(false, "Missing Supabase config")
        return try {
            val conn = (URL("$url/rest/v1/rpc/$fn").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10000
                readTimeout = 12000
                doOutput = true
                setRequestProperty("apikey", key)
                setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(params.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let { BufferedReader(InputStreamReader(it)).readText() } ?: ""
            Pair(code in 200..299, text)
        } catch (e: Exception) {
            Pair(false, e.message ?: "Network error")
        }
    }

    fun sendEvent(ctx: Context, type: String, simSlot: Int, phone: String, body: String) {
        if (!Config.isReady(ctx)) return
        val pin = Config.get(ctx, "pin")
        thread {
            val p = JSONObject()
                .put("p_pin", pin)
                .put("p_type", type)
                .put("p_sim", simSlot)
                .put("p_phone", phone)
                .put("p_body", body)
            rpc(ctx, "add_event", p)
            if (type == "sms_in" || type == "call_ringing") {
                val isSpam = type == "sms_in" && (
                    body.contains("لغو11") ||
                    body.contains("لغو 11") ||
                    body.contains("لغو۱۱") ||
                    body.contains("لغو ۱۱")
                )
                if (!isSpam) {
                    val title = if (type == "sms_in") "پیامک جدید (SIM $simSlot) از $phone"
                                else "تماس ورودی (SIM $simSlot) از $phone"
                    notifyNtfy(ctx, title, body)
                }
            }
        }
    }

    fun notifyNtfy(ctx: Context, title: String, msg: String) {
        val topic = Config.get(ctx, "ntfy_topic")
        if (topic.isEmpty()) return
        try {
            val conn = (URL("https://ntfy.sh/$topic").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 6000
                readTimeout = 6000
                doOutput = true
                setRequestProperty("Title", title)
                setRequestProperty("Priority", "high")
                setRequestProperty("Tags", "telephone_receiver")
            }
            conn.outputStream.use {
                it.write((if (msg.isNotEmpty()) msg else title).toByteArray(Charsets.UTF_8))
            }
            conn.responseCode
        } catch (_: Exception) {}
    }
}

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (msgs.isEmpty()) return
        val sender = msgs[0].displayOriginatingAddress ?: "Unknown"
        val body = msgs.joinToString("") { it.displayMessageBody ?: "" }
        val extras = intent.extras
        var simSlot = 1
        try {
            val subId = extras?.getInt("subscription", -1)
                ?: extras?.getInt("android.telephony.extra.SUBSCRIPTION_INDEX", -1)
                ?: -1
            if (subId > 0) {
                val sm = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
                val list = sm.activeSubscriptionInfoList
                val found = list?.firstOrNull { it.subscriptionId == subId }
                if (found != null) simSlot = found.simSlotIndex + 1
            } else {
                val slot = extras?.getInt("slot", -1) ?: -1
                if (slot >= 0) simSlot = slot + 1
            }
        } catch (_: Exception) {}
        SupabaseClient.sendEvent(ctx, "sms_in", simSlot, sender, body)
    }
}

class CallReceiver : BroadcastReceiver() {
    companion object {
        private var lastState = TelephonyManager.CALL_STATE_IDLE
        private var lastNumber = ""
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER) ?: lastNumber
        if (number.isNotEmpty()) lastNumber = number
        val state = when (stateStr) {
            TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
            TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
            else -> TelephonyManager.CALL_STATE_IDLE
        }
        if (state == lastState) return
        when (state) {
            TelephonyManager.CALL_STATE_RINGING ->
                SupabaseClient.sendEvent(ctx, "call_ringing", 1, number, "در حال زنگ خوردن")
            TelephonyManager.CALL_STATE_OFFHOOK ->
                SupabaseClient.sendEvent(ctx, "call_answered", 1, number, "تماس برقرار شد")
            TelephonyManager.CALL_STATE_IDLE ->
                if (lastState != TelephonyManager.CALL_STATE_IDLE) {
                    SupabaseClient.sendEvent(ctx, "call_ended", 1, number, "تماس پایان یافت")
                }
        }
        lastState = state
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Config.isReady(ctx)) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, BridgeService::class.java))
        }
    }
}

class BridgeService : Service() {
    @Volatile private var running = false
    private var tickCount = 0
    private var lastLowBatAlert = 0L
    private var cachedRooted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, "simlink_ch")
            .setContentTitle("SimLink فعال است")
            .setContentText("در حال همگام‌سازی سیم‌کارت‌ها با آیفون")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, notif)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running) {
            running = true
            thread {
                cachedRooted = RootShell.isRooted()
                pushDeviceStatus()
                while (running) {
                    try {
                        if (Config.isReady(this)) {
                            pollCommands()
                            tickCount++
                            if (tickCount % 40 == 0) pushDeviceStatus()
                        }
                    } catch (_: Exception) {}
                    Thread.sleep(3000)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    private fun createChannel() {
        val ch = NotificationChannel("simlink_ch", "SimLink Service", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun pushDeviceStatus() {
        if (!Config.isReady(this)) return
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val bat = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val status = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                       status == BatteryManager.BATTERY_STATUS_FULL

        var sim1 = ""
        var sim2 = ""
        try {
            val sm = getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            sm.activeSubscriptionInfoList?.forEach {
                val name = it.carrierName?.toString() ?: "SIM ${it.simSlotIndex + 1}"
                if (it.simSlotIndex == 0) sim1 = name
                if (it.simSlotIndex == 1) sim2 = name
            }
        } catch (_: Exception) {}

        val wifiOn = try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.isWifiEnabled == true
        } catch (_: Exception) { false }

        val airplaneOn = try {
            Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        } catch (_: Exception) { false }

        val dataOn = try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            tm.isDataEnabled
        } catch (_: Exception) { false }

        val androidVer = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

        val p = JSONObject()
            .put("p_pin", Config.get(this, "pin"))
            .put("p_battery", bat)
            .put("p_charging", charging)
            .put("p_sim1", sim1)
            .put("p_sim2", sim2)
            .put("p_rooted", cachedRooted)
            .put("p_android", androidVer)
            .put("p_wifi", wifiOn)
            .put("p_data", dataOn)
            .put("p_airplane", airplaneOn)
        SupabaseClient.rpc(this, "upsert_device_status", p)

        val now = System.currentTimeMillis()
        if (bat in 1..15 && !charging && now - lastLowBatAlert > 3600_000L) {
            lastLowBatAlert = now
            SupabaseClient.notifyNtfy(this, "هشدار باتری گوشی سیم‌کارت!", "شارژ گوشی اندروید به $bat% رسید. لطفاً به شارژ وصل کنید.")
        }
    }

    private fun pollCommands() {
        val pin = Config.get(this, "pin")
        val (ok, resp) = SupabaseClient.rpc(this, "get_pending_commands", JSONObject().put("p_pin", pin))
        if (!ok || resp.isEmpty() || resp == "[]") return
        val arr = JSONArray(resp)
        for (i in 0 until arr.length()) {
            val cmd = arr.getJSONObject(i)
            executeCommand(cmd)
        }
    }

    private fun getSmsManagerForSlot(simSlot: Int): SmsManager {
        val sub = try {
            val sm = getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            sm.activeSubscriptionInfoList?.firstOrNull { it.simSlotIndex == simSlot - 1 }
        } catch (_: Exception) { null }

        return if (Build.VERSION.SDK_INT >= 31) {
            val base = getSystemService(SmsManager::class.java)
            if (sub != null) base.createForSubscriptionId(sub.subscriptionId) else base
        } else {
            @Suppress("DEPRECATION")
            if (sub != null) SmsManager.getSmsManagerForSubscriptionId(sub.subscriptionId)
            else @Suppress("DEPRECATION") SmsManager.getDefault()
        }
    }

    private fun executeCommand(cmd: JSONObject) {
        val id = cmd.getString("id")
        val action = cmd.getString("action")
        val simSlot = cmd.optInt("sim_slot", 1)
        val target = cmd.optString("target", "")
        val body = cmd.optString("body", "")

        try {
            when (action) {
                "ping" -> {
                    cachedRooted = RootShell.isRooted()
                    pushDeviceStatus()
                    updateCmd(id, "done", "Pong (Root: $cachedRooted)")
                }
                "sync_contacts" -> syncContacts(id)
                "sync_history" -> syncHistory(id)
                "send_sms" -> {
                    val mgr = getSmsManagerForSlot(simSlot)
                    val parts = mgr.divideMessage(body)
                    if (parts.size > 1) mgr.sendMultipartTextMessage(target, null, parts, null, null)
                    else mgr.sendTextMessage(target, null, body, null, null)
                    SupabaseClient.sendEvent(this, "sms_out", simSlot, target, body)
                    updateCmd(id, "done", "Sent via SIM $simSlot")
                }
                "ussd" -> {
                    val baseTm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                    val sm = getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
                    val sub = try {
                        sm.activeSubscriptionInfoList?.firstOrNull { it.simSlotIndex == simSlot - 1 }
                    } catch (_: Exception) { null }
                    val tm = if (sub != null) baseTm.createForSubscriptionId(sub.subscriptionId) else baseTm
                    tm.sendUssdRequest(target, object : TelephonyManager.UssdResponseCallback() {
                        override fun onReceiveUssdResponse(t: TelephonyManager, req: String, resp: CharSequence) {
                            SupabaseClient.sendEvent(this@BridgeService, "ussd_result", simSlot, req, resp.toString())
                            thread { updateCmd(id, "done", resp.toString()) }
                        }
                        override fun onReceiveUssdResponseFailed(t: TelephonyManager, req: String, code: Int) {
                            val errMsg = "خطای اجرای USSD (کد $code). ممکن است کد منویی باشد یا اپراتور پشتیبانی نکند."
                            SupabaseClient.sendEvent(this@BridgeService, "ussd_result", simSlot, req, errMsg)
                            thread { updateCmd(id, "error", "USSD failed: $code") }
                        }
                    }, Handler(Looper.getMainLooper()))
                }
                "answer_call" -> {
                    val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                    var answered = false
                    try {
                        @Suppress("DEPRECATION")
                        tm.acceptRingingCall()
                        answered = true
                    } catch (_: Exception) {}
                    if (!answered && cachedRooted) {
                        val (ok, _) = RootShell.run("input keyevent KEYCODE_HEADSETHOOK")
                        answered = ok
                    }
                    updateCmd(id, if (answered) "done" else "error", if (answered) "Answered" else "Failed to answer")
                }
                "reject_call" -> {
                    val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                    var ended = false
                    try {
                        @Suppress("DEPRECATION")
                        ended = tm.endCall()
                    } catch (_: Exception) {}
                    if (!ended && cachedRooted) {
                        val (ok, _) = RootShell.run("input keyevent KEYCODE_ENDCALL")
                        ended = ok
                    }
                    updateCmd(id, if (ended) "done" else "error", if (ended) "Rejected/Ended" else "Failed to end")
                }
                "dial" -> {
                    val uri = Uri.parse("tel:${Uri.encode(target)}")
                    var dialed = false
                    var errDetail = ""
                    try {
                        val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                        val extras = Bundle()
                        try {
                            val accounts = tm.callCapablePhoneAccounts
                            if (accounts.size >= simSlot && simSlot >= 1) {
                                extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, accounts[simSlot - 1])
                            }
                        } catch (_: Exception) {}
                        tm.placeCall(uri, extras)
                        dialed = true
                    } catch (e: Exception) {
                        errDetail = e.message ?: ""
                    }
                    if (!dialed) {
                        try {
                            val callIntent = Intent(Intent.ACTION_CALL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(callIntent)
                            dialed = true
                        } catch (e: Exception) {
                            errDetail = "$errDetail | ${e.message}"
                        }
                    }
                    if (!dialed && cachedRooted) {
                        val (ok, out) = RootShell.run("am start -a android.intent.action.CALL -d \"tel:$target\"")
                        dialed = ok
                        errDetail = out
                    }
                    updateCmd(id, if (dialed) "done" else "error", if (dialed) "Dialing $target (SIM $simSlot)" else "Dial failed: $errDetail")
                }
                "audio_speaker" -> {
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    @Suppress("DEPRECATION")
                    am.isSpeakerphoneOn = (target == "on")
                    updateCmd(id, "done", "Speaker $target")
                }
                "audio_mute" -> {
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    am.isMicrophoneMute = (target == "on")
                    updateCmd(id, "done", "Mute $target")
                }
                "root_data" -> {
                    val (ok, out) = RootShell.run("svc data ${if (target == "on") "enable" else "disable"}")
                    pushDeviceStatus()
                    updateCmd(id, if (ok) "done" else "error", out)
                }
                "root_wifi" -> {
                    val (ok, out) = RootShell.run("svc wifi ${if (target == "on") "enable" else "disable"}")
                    pushDeviceStatus()
                    updateCmd(id, if (ok) "done" else "error", out)
                }
                "root_airplane" -> {
                    val stateWord = if (target == "on") "enable" else "disable"
                    val stateBit = if (target == "on") 1 else 0
                    val cmdStr = "cmd connectivity airplane-mode $stateWord 2>/dev/null || " +
                        "(settings put global airplane_mode_on $stateBit && am broadcast -a android.intent.action.AIRPLANE_MODE --ez state ${target == "on"})"
                    val (ok, out) = RootShell.run(cmdStr)
                    pushDeviceStatus()
                    updateCmd(id, if (ok) "done" else "error", out)
                }
                "root_hotspot" -> {
                    val cmdStr = if (target == "on") {
                        "cmd wifi start-softap SimLink wpa2 12345678"
                    } else {
                        "cmd wifi stop-softap"
                    }
                    val (ok, out) = RootShell.run(cmdStr)
                    updateCmd(id, if (ok) "done" else "error", out)
                }
                "root_netmode" -> {
                    val (modeInt, typeMask) = when (target) {
                        "2g" -> Pair(1, "GSM")
                        "3g" -> Pair(2, "WCDMA|GSM")
                        "4g_only" -> Pair(11, "LTE")
                        "5g" -> Pair(26, "NR|LTE|WCDMA|GSM")
                        else -> Pair(9, "LTE|WCDMA|GSM")
                    }
                    val cmdStr = "settings put global preferred_network_mode $modeInt; " +
                        "settings put global preferred_network_mode1 $modeInt; " +
                        "cmd phone set-allowed-network-types-for-users '$typeMask' 2>/dev/null || true"
                    val (ok, out) = RootShell.run(cmdStr)
                    updateCmd(id, if (ok) "done" else "error", "NetMode $target ($out)")
                }
                "root_datasim" -> {
                    val sm = getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
                    val sub = try {
                        sm.activeSubscriptionInfoList?.firstOrNull { it.simSlotIndex == simSlot - 1 }
                    } catch (_: Exception) { null }
                    if (sub != null) {
                        val (ok, out) = RootShell.run("settings put global multi_sim_data_call ${sub.subscriptionId}")
                        updateCmd(id, if (ok) "done" else "error", "Data SIM $simSlot: $out")
                    } else {
                        updateCmd(id, "error", "SIM $simSlot not found")
                    }
                }
                "root_volte" -> {
                    val bit = if (target == "on") 1 else 0
                    val (ok, out) = RootShell.run("settings put global volte_vt_enabled $bit")
                    updateCmd(id, if (ok) "done" else "error", "VoLTE $target: $out")
                }
                "root_apn" -> {
                    val (ok, out) = RootShell.run("content query --uri content://telephony/carriers --where \"current=1\"")
                    updateCmd(id, if (ok) "done" else "error", out.take(1500))
                }
                "root_shell" -> {
                    val (ok, out) = RootShell.run(body)
                    updateCmd(id, if (ok) "done" else "error", out.take(1500))
                }
                "root_reboot" -> {
                    updateCmd(id, "done", "Rebooting...")
                    RootShell.run("svc power reboot || reboot")
                }
                else -> updateCmd(id, "error", "Unknown action: $action")
            }
        } catch (e: Exception) {
            updateCmd(id, "error", e.message ?: "Command failed")
        }
    }

    private fun toLatinDigits(s: String): String {
        val fa = "۰۱۲۳۴۵۶۷۸۹"
        val ar = "٠١٢٣٤٥٦٧٨٩"
        val sb = StringBuilder(s.length)
        for (ch in s) {
            val fi = fa.indexOf(ch)
            val ai = ar.indexOf(ch)
            when {
                fi >= 0 -> sb.append(('0' + fi))
                ai >= 0 -> sb.append(('0' + ai))
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun syncContacts(cmdId: String) {
        val arr = JSONArray()
        val seen = HashSet<String>()
        val cursor = contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            ),
            null, null, null
        )
        cursor?.use {
            val nameIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (it.moveToNext() && arr.length() < 2500) {
                val name = it.getString(nameIdx)?.trim() ?: continue
                val rawNum = it.getString(numIdx) ?: continue
                val num = toLatinDigits(rawNum).replace(Regex("[^\\d+]"), "")
                if (num.length >= 4 && seen.add("$name|$num")) {
                    arr.put(JSONObject().put("n", name).put("p", num))
                }
            }
        }
        val p = JSONObject()
            .put("p_pin", Config.get(this, "pin"))
            .put("p_contacts", arr)
        val (ok, resp) = SupabaseClient.rpc(this, "upsert_contacts", p)
        updateCmd(cmdId, if (ok) "done" else "error", if (ok) "Synced ${arr.length()} contacts" else resp)
    }

    private fun syncHistory(cmdId: String) {
        val pin = Config.get(this, "pin")
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        var count = 0

        try {
            val smsCursor = contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf("address", "body", "date", "type"),
                null, null, "date DESC"
            )
            smsCursor?.use {
                val aIdx = it.getColumnIndex("address")
                val bIdx = it.getColumnIndex("body")
                val dIdx = it.getColumnIndex("date")
                val tIdx = it.getColumnIndex("type")
                var smsCount = 0
                while (it.moveToNext() && smsCount < 40) {
                    val addr = it.getString(aIdx) ?: ""
                    val body = it.getString(bIdx) ?: ""
                    val dateMs = it.getLong(dIdx)
                    val sType = it.getInt(tIdx)
                    val evType = if (sType == 2) "sms_out" else "sms_in"
                    SupabaseClient.rpc(this, "add_history_event", JSONObject()
                        .put("p_pin", pin).put("p_type", evType).put("p_sim", 1)
                        .put("p_phone", addr).put("p_body", body)
                        .put("p_time", iso.format(Date(dateMs))))
                    count++
                    smsCount++
                }
            }
        } catch (_: Exception) {}

        try {
            val callCursor = contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
                null, null, CallLog.Calls.DATE + " DESC"
            )
            callCursor?.use {
                val nIdx = it.getColumnIndex(CallLog.Calls.NUMBER)
                val tIdx = it.getColumnIndex(CallLog.Calls.TYPE)
                val dIdx = it.getColumnIndex(CallLog.Calls.DATE)
                val durIdx = it.getColumnIndex(CallLog.Calls.DURATION)
                var callCount = 0
                while (it.moveToNext() && callCount < 30) {
                    val num = it.getString(nIdx) ?: "ناشناس"
                    val cType = it.getInt(tIdx)
                    val dateMs = it.getLong(dIdx)
                    val dur = it.getLong(durIdx)
                    val label = when (cType) {
                        CallLog.Calls.INCOMING_TYPE -> "تماس ورودی ($dur ثانیه)"
                        CallLog.Calls.OUTGOING_TYPE -> "تماس خروجی ($dur ثانیه)"
                        CallLog.Calls.MISSED_TYPE -> "تماس از دست رفته"
                        CallLog.Calls.REJECTED_TYPE -> "تماس رد شده"
                        else -> "تماس ($dur ثانیه)"
                    }
                    SupabaseClient.rpc(this, "add_history_event", JSONObject()
                        .put("p_pin", pin).put("p_type", "call_history").put("p_sim", 1)
                        .put("p_phone", num).put("p_body", label)
                        .put("p_time", iso.format(Date(dateMs))))
                    count++
                    callCount++
                }
            }
        } catch (_: Exception) {}

        updateCmd(cmdId, "done", "Synced $count history items")
    }

    private fun updateCmd(id: String, status: String, result: String) {
        SupabaseClient.rpc(
            this, "update_command_status",
            JSONObject().put("p_id", id).put("p_status", status).put("p_result", result)
        )
    }
}

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0F172A")) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
        }
        scroll.addView(root)

        val title = TextView(this).apply {
            text = "SimLink v3.1 — دروازه سیم‌کارت"
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 32)
        }
        root.addView(title)

        fun field(hint: String, prefKey: String, isPass: Boolean = false): EditText {
            val lbl = TextView(this).apply {
                text = hint
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 13f
                setPadding(0, 16, 0, 6)
            }
            val et = EditText(this).apply {
                setText(Config.get(this@MainActivity, prefKey))
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#64748B"))
                setBackgroundColor(Color.parseColor("#1E293B"))
                setPadding(28, 24, 28, 24)
                if (isPass) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            root.addView(lbl)
            root.addView(et)
            return et
        }

        val etUrl = field("Supabase Project URL (مثلاً https://xyz.supabase.co)", "sb_url")
        val etKey = field("Supabase Anon Key (شروع با eyJ...)", "sb_key", true)
        val etPin = field("پین اتصال (حداقل ۴ کاراکتر مشترک با آیفون)", "pin")
        val etNtfy = field("نام کانال ntfy.sh برای زنگ آیفون (اختیاری)", "ntfy_topic")

        val statusTv = TextView(this).apply {
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 14f
            setPadding(0, 28, 0, 16)
        }
        root.addView(statusTv)

        fun btn(label: String, color: String, onClick: () -> Unit) {
            val b = Button(this).apply {
                text = label
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor(color))
                setPadding(24, 28, 24, 28)
                setOnClickListener { onClick() }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 20 }
            root.addView(b, lp)
        }

        btn("۱. اعطای دسترسی‌ها (SMS / تماس / مخاطبین / نوتیف)", "#3B82F6") {
            val perms = mutableListOf(
                Manifest.permission.RECEIVE_SMS,
                Manifest.permission.READ_SMS,
                Manifest.permission.SEND_SMS,
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.CALL_PHONE,
                Manifest.permission.ANSWER_PHONE_CALLS,
                Manifest.permission.MODIFY_AUDIO_SETTINGS
            )
            if (Build.VERSION.SDK_INT >= 31) perms.add(Manifest.permission.READ_PHONE_NUMBERS)
            if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), 100)
        }

        btn("۲. ذخیره تنظیمات و فعال‌سازی سرویس", "#10B981") {
            Config.set(this, "sb_url", etUrl.text.toString())
            Config.set(this, "sb_key", etKey.text.toString())
            Config.set(this, "pin", etPin.text.toString())
            Config.set(this, "ntfy_topic", etNtfy.text.toString())
            if (!Config.isReady(this)) {
                statusTv.text = "خطا: URL، کلید eyJ و پین حداقل ۴ کاراکتری را کامل وارد کنید."
                return@btn
            }
            ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
            statusTv.text = "سرویس SimLink v3.1 با موفقیت فعال شد! ✅"
        }

        btn("۳. غیرفعال کردن محدودیت باتری (پیشنهادی)", "#64748B") {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (_: Exception) {}
        }

        btn("۴. تست وضعیت روت (Magisk Root Check)", "#7C3AED") {
            statusTv.text = "در حال بررسی دسترسی روت..."
            thread {
                val ok = RootShell.isRooted()
                runOnUiThread {
                    statusTv.text = if (ok) "روت فعال است! 🔓 تمام امکانات پیشرفته باز شد."
                                    else "روت فعال نیست 🔒 (حالت عادی بدون روت فعال است)"
                }
            }
        }

        setContentView(scroll)
    }
}
