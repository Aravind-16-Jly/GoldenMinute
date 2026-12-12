package com.goldenminute.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.PhoneStateListener
import android.telephony.ServiceState
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One durable record per recipient and message. All access stays in the default app process. */
internal object SosSmsQueue {
    private const val JOB_ID = 0x474D53
    private const val MAX_AGE = 24L * 60 * 60 * 1000
    private const val CALLBACK_TIMEOUT = 120_000L
    private const val PREFS = "goldenminute_sms_queue_v1"
    private const val WAIT = "WAIT"
    private const val SENDING = "SENDING"
    private const val SENT = "SENT"
    private const val FAILED = "FAILED"
    private const val UNKNOWN = "UNKNOWN"
    private const val CANCELLED = "CANCELLED"
    private const val EXPIRED = "EXPIRED"
    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun load(c: Context): MutableList<JSONObject> {
        val arr = JSONArray(prefs(c).getString("records", "[]") ?: "[]")
        return MutableList(arr.length()) { arr.getJSONObject(it) }
    }
    private fun save(c: Context, rows: List<JSONObject>): Boolean {
        val arr = JSONArray()
        rows.forEach { arr.put(it) }
        return prefs(c).edit().putString("records", arr.toString()).commit()
    }
    private fun outstanding(row: JSONObject) = row.optString("state") in setOf(WAIT, SENDING)
    private fun permission(c: Context, p: String) = ContextCompat.checkSelfPermission(c,p) == PackageManager.PERMISSION_GRANTED

    @Synchronized fun enqueue(c: Context, numbers: List<String>, message: String, kind: String, retry: Boolean): Boolean {
        val phones = numbers.filter { it.matches(Regex("\\+?[0-9]{7,15}")) }.distinct()
        if (phones.isEmpty()) return false
        val now = System.currentTimeMillis()
        val rows = load(c).filter { outstanding(it) || now - it.optLong("created") < MAX_AGE }.toMutableList()
        for (phone in phones) rows.add(JSONObject().put("id",UUID.randomUUID().toString())
            .put("phone",phone).put("message",message).put("kind",kind).put("created",now)
            .put("retry",retry).put("state",WAIT).put("reason","Saved — waiting to send")
            .put("next",now).put("attempts",0))
        if (!save(c,rows)) return false
        ensureJob(c)
        return true
    }

    // No INTERNET/CONNECTED constraint: SMS can be available without mobile data.
    @Synchronized fun ensureJob(c: Context) {
        if (!load(c).any(::outstanding)) return
        runCatching {
            val scheduler = c.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            if (scheduler.allPendingJobs.none { it.id == JOB_ID }) {
                val job = JobInfo.Builder(JOB_ID,ComponentName(c,SosSmsRetryJob::class.java))
                    .setPersisted(true).setMinimumLatency(5000L)
                    .setBackoffCriteria(10_000L,JobInfo.BACKOFF_POLICY_LINEAR).build()
                scheduler.schedule(job)
            }
        }
    }
    @Synchronized fun hasPending(c: Context) = load(c).any(::outstanding)

    private fun retryable(code: Int) = code in setOf(
        SmsManager.RESULT_ERROR_NO_SERVICE, SmsManager.RESULT_ERROR_RADIO_OFF,
        SmsManager.RESULT_RADIO_NOT_AVAILABLE, SmsManager.RESULT_NETWORK_ERROR,
        SmsManager.RESULT_RIL_RADIO_NOT_AVAILABLE, SmsManager.RESULT_RIL_NETWORK_NOT_READY,
        SmsManager.RESULT_RIL_NETWORK_ERR, SmsManager.RESULT_SMS_BLOCKED_DURING_EMERGENCY,
        SmsManager.RESULT_RIL_BLOCKED_DUE_TO_CALL, SmsManager.RESULT_RIL_SIMULTANEOUS_SMS_AND_CALL_NOT_ALLOWED
    )
    @SuppressLint("MissingPermission")
    private fun knownNoService(c: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26 || !permission(c,Manifest.permission.READ_PHONE_STATE)) return false
        return runCatching {
            val tm=c.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            val sub=SmsManager.getDefaultSmsSubscriptionId()
            val service=(if(sub>=0) tm.createForSubscriptionId(sub) else tm).serviceState
            service?.state in setOf(ServiceState.STATE_OUT_OF_SERVICE,ServiceState.STATE_POWER_OFF,ServiceState.STATE_EMERGENCY_ONLY)
        }.getOrDefault(false)
    }
    private fun reason(code: Int) = when(code) {
        SmsManager.RESULT_ERROR_NO_SERVICE -> "No cellular service"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "Cellular radio off"
        SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> "SMS sending limit exceeded"
        SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE -> "SIM fixed dialling restriction"
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "Carrier/SIM failure — check SMS plan and default SIM"
        else -> "SMS result $code"
    }
    private fun defer(row: JSONObject, text: String, network: Boolean, now: Long) {
        if (!row.optBoolean("retry")) {
            row.put("state",FAILED).put("reason",text)
            return
        }
        val delay = if (network) {
            when (row.optInt("attempts")) { 0,1,2 -> 5000L; 3,4 -> 15_000L; else -> 30_000L }
        } else 30_000L
        row.put("state",WAIT).put("reason",text).put("network",network).put("next",now+delay)
    }
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    @Synchronized fun pump(c: Context, signalRestored: Boolean = false) {
        val now = System.currentTimeMillis()
        val rows = load(c)
        var dirty = false
        for (row in rows) {
            val state = row.optString("state")
            if (state == SENDING && now - row.optLong("submitted") > CALLBACK_TIMEOUT) {
                row.put("state",UNKNOWN).put("reason","Send result missing — not retried automatically to avoid duplicates")
                dirty = true
            }
            if (state == WAIT && now - row.optLong("created") >= MAX_AGE) {
                row.put("state",EXPIRED).put("reason","Expired after 24 hours — create a new SOS if needed")
                dirty = true
            }
        }
        if (dirty && !save(c,rows)) return
        for (row in rows) {
            if (row.optString("state") != WAIT) continue
            if (now < row.optLong("next") && !(signalRestored && row.optBoolean("network"))) continue
            if (!permission(c,Manifest.permission.SEND_SMS)) {
                defer(row,"SMS permission missing — grant permission",false,now)
                if (!save(c,rows)) return
                continue
            }
            val manager = try {
                val base = if (Build.VERSION.SDK_INT >= 31) c.getSystemService(SmsManager::class.java) else SmsManager.getDefault()
                requireNotNull(base)
                val sub = SmsManager.getDefaultSmsSubscriptionId()
                if (sub < 0) {
                    defer(row,"No default SMS SIM — choose a working SIM in Settings",false,now)
                    if (!save(c,rows)) return
                    continue
                }
                if (Build.VERSION.SDK_INT >= 31) base.createForSubscriptionId(sub) else SmsManager.getSmsManagerForSubscriptionId(sub)
            } catch (e: Exception) {
                defer(row,"SMS service unavailable: ${e.localizedMessage ?: "check SIM"}",false,now)
                if (!save(c,rows)) return
                continue
            }
            val parts = try { manager.divideMessage(row.getString("message")) } catch (e: Exception) {
                row.put("state",FAILED).put("reason","Cannot prepare SMS: ${e.localizedMessage ?: "invalid message"}")
                if (!save(c,rows)) return
                continue
            }
            if (parts.isEmpty()) {
                row.put("state",FAILED).put("reason","Empty SMS")
                if (!save(c,rows)) return
                continue
            }
            val token = UUID.randomUUID().toString()
            row.put("state",SENDING).put("reason","Submitted — waiting for carrier result")
                .put("token",token).put("submitted",now).put("total",parts.size)
                .put("parts",JSONObject()).put("attempts",row.optInt("attempts")+1)
            // Persist before submitting, so a crash cannot silently resend an in-flight alert.
            if (!save(c,rows)) return
            try {
                val intents = ArrayList<PendingIntent>()
                for (index in parts.indices) {
                    val id = row.getString("id")
                    val intent = Intent(c,SosSmsResultReceiver::class.java)
                        .setAction("${c.packageName}.SOS_SENT")
                        .setData(Uri.parse("goldenminute-sms://result/$id/$token/$index"))
                        .putExtra("id",id).putExtra("token",token).putExtra("part",index)
                    intents.add(PendingIntent.getBroadcast(c,0,intent,PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE))
                }
                if (parts.size == 1) manager.sendTextMessage(row.getString("phone"),null,parts[0],intents[0],null)
                else manager.sendMultipartTextMessage(row.getString("phone"),null,parts,intents,null)
            } catch (e: SecurityException) {
                defer(row,"SMS permission rejected by Android",false,now)
                if (!save(c,rows)) return
            } catch (e: Exception) {
                // Submission may have partially succeeded; never blindly resend ambiguous failures.
                row.put("state",UNKNOWN).put("reason","Submission uncertain: ${e.localizedMessage ?: "SMS error"}")
                if (!save(c,rows)) return
            }
        }
    }
    @Synchronized fun onResult(c: Context, intent: Intent, code: Int) {
        val id = intent.getStringExtra("id") ?: return
        val token = intent.getStringExtra("token") ?: return
        val rows = load(c)
        val row = rows.firstOrNull { it.optString("id") == id } ?: return
        if (row.optString("token") != token || row.optString("state") !in setOf(SENDING,UNKNOWN)) return
        val total = row.optInt("total")
        val index = intent.getIntExtra("part",-1)
        if (index !in 0 until total) return
        val parts = row.optJSONObject("parts") ?: return
        if (parts.has(index.toString())) return
        parts.put(index.toString(),code)
        if (parts.length() == total) {
            val codes = (0 until total).map { parts.getInt(it.toString()) }
            val failures = codes.filter { it != Activity.RESULT_OK }
            val sent = total - failures.size
            when {
                failures.isEmpty() -> row.put("state",SENT).put("reason","Sent by device; delivery unconfirmed")
                sent == 0 && failures.all { retryable(it) || (it == SmsManager.RESULT_ERROR_GENERIC_FAILURE && knownNoService(c)) } -> defer(row,"${reason(failures.first())} — queued for retry",true,System.currentTimeMillis())
                // A multipart message may have reached the recipient in part; do not send duplicate fragments blindly.
                sent > 0 -> row.put("state",UNKNOWN).put("reason","Partial SMS ($sent/$total parts sent); check recipient before retrying")
                else -> row.put("state",FAILED).put("reason",reason(failures.first()))
            }
        }
        if (save(c,rows)) ensureJob(c)
    }
    @Synchronized fun cancelWaiting(c: Context) {
        val rows = load(c)
        rows.filter { it.optString("state") == WAIT }.forEach { it.put("state",CANCELLED).put("reason","Cancelled by user") }
        save(c,rows)
    }
    data class Snapshot(val pending: Int, val sent: Int, val failed: Int, val rows: Map<String,String>)
    @Synchronized fun snapshot(c: Context): Snapshot {
        val rows = load(c)
        val visible = (rows.filter(::outstanding) + rows.filterNot(::outstanding).takeLast(20)).distinctBy { it.optString("id") }
        return Snapshot(rows.count(::outstanding),rows.count { it.optString("state") == SENT },
            rows.count { it.optString("state") in setOf(FAILED,UNKNOWN,EXPIRED) },
            visible.associate { "${it.optString("phone")} · ${it.optString("kind")} · ${it.optString("id").take(6)}" to it.optString("reason") })
    }
}

/** Explicit, non-exported receiver: receives send results even after the activity has closed. */
class SosSmsResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "${context.packageName}.SOS_SENT") return
        SosSmsQueue.onResult(context.applicationContext,intent,resultCode)
    }
}

/** Persisted fallback, scheduled by Android; scheduling delays are not a real-time guarantee. */
class SosSmsRetryJob : JobService() {
    private val main = Handler(Looper.getMainLooper())
    private var token = 0
    override fun onStartJob(params: JobParameters): Boolean {
        val run = ++token
        val app = applicationContext
        Thread {
            runCatching { SosSmsQueue.pump(app) }
            main.post {
                if (token == run) {
                    val pending = runCatching { SosSmsQueue.hasPending(app) }.getOrDefault(true)
                    jobFinished(params,pending)
                }
            }
        }.start()
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { token++; return true }
}

/** UI facade. Demo alerts never enter the real queue. */
internal class EmergencySms(private val context: Context) {
    var status by mutableStateOf("No SMS requested"); private set
    var results by mutableStateOf<Map<String,String>>(emptyMap()); private set
    var pendingCount by mutableStateOf(0); private set
    private var note = ""
    private var signalManager: TelephonyManager? = null
    private var signalListener: PhoneStateListener? = null
    fun refresh() {
        val s = SosSmsQueue.snapshot(context)
        pendingCount=s.pending; results=s.rows
        val counts="Pending: ${s.pending} • Sent by device: ${s.sent} • Failed/uncertain: ${s.failed}"
        status=if(note.isBlank()) counts else "$note\n$counts"
    }
    fun demo(numbers: List<String>) { note="Training — no new SMS sent (${numbers.size} contacts)"; refresh() }
    fun send(numbers: List<String>, message: String, kind: String = "SOS", retry: Boolean = true) {
        note=if (SosSmsQueue.enqueue(context,numbers,message,kind,retry)) "Alert saved" else "Unable to save SMS — check contacts and storage"
        SosSmsQueue.pump(context)
        refresh()
    }
    fun tick() { SosSmsQueue.pump(context); SosSmsQueue.ensureJob(context) }
    fun cancelWaiting() { SosSmsQueue.cancelWaiting(context); note="Waiting alerts cancelled; in-flight SMS cannot be recalled"; refresh() }
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun observeSignal() {
        close()
        if (ContextCompat.checkSelfPermission(context,Manifest.permission.READ_PHONE_STATE)!=PackageManager.PERMISSION_GRANTED) return
        runCatching {
            val base=context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            val sub=SmsManager.getDefaultSmsSubscriptionId()
            val manager=if (Build.VERSION.SDK_INT>=24 && sub>=0) base.createForSubscriptionId(sub) else base
            var previous=-1
            val listener=object: PhoneStateListener() {
                override fun onServiceStateChanged(serviceState: ServiceState?) {
                    val state=serviceState?.state ?: return
                    val restored=state==ServiceState.STATE_IN_SERVICE && previous!=ServiceState.STATE_IN_SERVICE
                    previous=state
                    if (restored) {
                        Thread { runCatching { SosSmsQueue.pump(context,true); SosSmsQueue.ensureJob(context) } }.start()
                    }
                }
            }
            manager.listen(listener,PhoneStateListener.LISTEN_SERVICE_STATE)
            signalManager=manager; signalListener=listener
        }
    }
    @Suppress("DEPRECATION") fun close() {
        val listener=signalListener
        if(listener!=null) runCatching { signalManager?.listen(listener,PhoneStateListener.LISTEN_NONE) }
        signalManager=null; signalListener=null
    }
}
