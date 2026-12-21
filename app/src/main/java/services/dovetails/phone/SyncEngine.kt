package services.dovetails.phone

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * One pass of everything: read the logs, upload what is queued, report sends,
 * pull new texts to send, send Mark done taps, pull conversation alerts, check in. Safe to call from the service, workers and
 * receivers at once; passes run one at a time.
 */
object SyncEngine {
    private const val TAG = "DovetailsPhone"
    /** Store kinds (TASK-289): an alert id to ack, a conversation id to mark done. */
    const val KIND_ACK = "alert_ack"
    const val KIND_DONE = "conv_done"
    private val mutex = Mutex()

    data class Status(val pendingUploads: Int, val lastError: String)

    suspend fun run(context: Context, checkIn: Boolean = true): Status = mutex.withLock {
        val prefs = Prefs(context)
        val store = Store.get(context)
        if (!prefs.configured) return Status(store.pendingEventCount(), "Not set up")
        val api = Api(prefs)
        var error = ""
        fun step(name: String, block: () -> Unit) {
            try {
                block()
            } catch (e: Exception) {
                Log.w(TAG, "$name failed", e)
                if (error.isEmpty()) error = "$name: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        step("Scan") { Scanner(context, prefs, store).scanAll() }
        step("Texts in") { uploadInbound(api, store) }
        step("Calls") { uploadBatch(api, store, "call", "/api/internal/phone/calls", "calls") }
        step("Texts out") { uploadBatch(api, store, "sms_out", "/api/internal/phone/texts", "texts") }
        step("Location") { uploadLocations(api, store) }
        step("Reports") { flushReports(context, api, store) }
        step("Outbox") { pullOutbox(context, api, prefs) }
        step("Mark done") { flushDone(api, store) }
        step("Alerts") { pullAlerts(context, api, store) }
        step("Reports") { flushReports(context, api, store) }
        if (checkIn) step("Check-in") { checkIn(context, api, prefs, store) }
        prefs.lastError = error
        Status(store.pendingEventCount(), error)
    }

    /**
     * Customer texts go one at a time through the FSM's sorting. The phone
     * already showed the quiet notification (Scanner); alerts come from
     * [pullAlerts], never from this response (TASK-289).
     */
    private fun uploadInbound(api: Api, store: Store) {
        for (event in store.dueEvents("sms_in", 20)) {
            val payload = JSONObject(event.payload)
            val res = try {
                api.post("/api/internal/sms", payload)
            } catch (e: Exception) {
                store.retryLater(event.id, event.attempts); throw e
            }
            when {
                res.ok -> store.deleteEvent(event.id)
                res.code == 401 -> throw IllegalStateException("Server refused the key")
                res.code in 400..499 && event.attempts >= 5 -> store.deleteEvent(event.id)
                else -> store.retryLater(event.id, event.attempts)
            }
        }
    }

    /**
     * Conversation alerts (TASK-289): post or cancel, then ack. An alert the
     * phone handled is remembered as a queued ack until the server takes it,
     * so a lost ack never rings twice.
     */
    private fun pullAlerts(context: Context, api: Api, store: Store) {
        flushAcks(api, store)
        val res = api.get("/api/internal/phone/alerts")
        if (res.code == 401) throw IllegalStateException("Server refused the key")
        if (!res.ok) throw IllegalStateException("alerts answered ${res.code}")
        val alerts = res.json?.optJSONArray("alerts") ?: return
        for (i in 0 until alerts.length()) {
            val o = alerts.optJSONObject(i) ?: continue
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: continue
            val ackId = "ack:$id"
            if (!store.hasEvent(ackId)) {
                try {
                    val alert = Conversations.parseAlert(o)
                    if (alert.kind == "clear") Conversations.onServerClear(context, alert.phone, alert.conversationId)
                    else Conversations.onServerAlert(context, alert)
                } catch (e: Exception) {
                    // A row the app cannot show is acked anyway, so it does not block the rest.
                    Log.w(TAG, "alert $id not shown", e)
                }
                store.addEvent(ackId, KIND_ACK, id)
            }
        }
        flushAcks(api, store)
    }

    private fun flushAcks(api: Api, store: Store) {
        val events = store.dueEvents(KIND_ACK, 100)
        if (events.isEmpty()) return
        val ids = JSONArray()
        events.forEach { ids.put(it.payload) }
        val res = try {
            api.post("/api/internal/phone/alerts/ack", JSONObject().put("ids", ids))
        } catch (e: Exception) {
            events.forEach { store.retryLater(it.id, it.attempts) }; throw e
        }
        when {
            res.ok -> events.forEach { store.deleteEvent(it.id) }
            res.code == 401 -> throw IllegalStateException("Server refused the key")
            else -> {
                events.forEach {
                    if (res.code in 400..499 && it.attempts >= 5) store.deleteEvent(it.id) else store.retryLater(it.id, it.attempts)
                }
                throw IllegalStateException("ack answered ${res.code}")
            }
        }
    }

    /** Mark done taps, queued by [DoneReceiver]. A conversation that is gone (404) is dropped. */
    private fun flushDone(api: Api, store: Store) {
        for (event in store.dueEvents(KIND_DONE, 20)) {
            val res = try {
                api.post("/api/internal/phone/conversations/${event.payload}/done", JSONObject())
            } catch (e: Exception) {
                store.retryLater(event.id, event.attempts); throw e
            }
            when {
                res.ok || res.code == 404 -> store.deleteEvent(event.id)
                res.code == 401 -> throw IllegalStateException("Server refused the key")
                res.code in 400..499 && event.attempts >= 5 -> store.deleteEvent(event.id)
                else -> store.retryLater(event.id, event.attempts)
            }
        }
    }

    /** One location event per request. Any 2xx, including off and shadow, drops the row. */
    private fun uploadLocations(api: Api, store: Store) {
        while (true) {
            val events = store.dueEvents("location", 20)
            if (events.isEmpty()) return
            for (event in events) {
                val res = try {
                    api.post("/api/internal/phone/location", JSONObject(event.payload))
                } catch (e: Exception) {
                    store.retryLater(event.id, event.attempts); throw e
                }
                when {
                    res.ok -> store.deleteEvent(event.id)
                    res.code == 401 -> throw IllegalStateException("Server refused the key")
                    res.code in 400..499 && event.attempts >= 5 -> store.deleteEvent(event.id)
                    else -> {
                        store.retryLater(event.id, event.attempts)
                        throw IllegalStateException("/api/internal/phone/location answered ${res.code}")
                    }
                }
            }
        }
    }

    private fun uploadBatch(api: Api, store: Store, kind: String, path: String, field: String) {
        while (true) {
            val events = store.dueEvents(kind, 50)
            if (events.isEmpty()) return
            val arr = JSONArray()
            events.forEach { arr.put(JSONObject(it.payload)) }
            val res = try {
                api.post(path, JSONObject().put(field, arr))
            } catch (e: Exception) {
                events.forEach { store.retryLater(it.id, it.attempts) }; throw e
            }
            when {
                res.ok -> events.forEach { store.deleteEvent(it.id) }
                res.code == 401 -> throw IllegalStateException("Server refused the key")
                else -> {
                    events.forEach {
                        if (res.code in 400..499 && it.attempts >= 5) store.deleteEvent(it.id) else store.retryLater(it.id, it.attempts)
                    }
                    throw IllegalStateException("$path answered ${res.code}")
                }
            }
        }
    }

    private fun flushReports(context: Context, api: Api, store: Store) {
        store.failStaleSends(olderThanMs = 10 * 60 * 1000L)
        val reports = store.pendingReports()
        if (reports.isEmpty()) return
        val arr = JSONArray()
        reports.forEach { r ->
            arr.put(JSONObject().put("id", r.outboxId).put("status", r.status).apply { r.error?.let { put("error", it.take(500)) } })
        }
        val res = api.post("/api/internal/phone/outbox/report", JSONObject().put("reports", arr))
        if (!res.ok) throw IllegalStateException("report answered ${res.code}")
        reports.forEach { store.reportAccepted(it.outboxId, it.status) }
    }

    private fun pullOutbox(context: Context, api: Api, prefs: Prefs) {
        val store = Store.get(context)
        val res = api.post("/api/internal/phone/outbox", JSONObject().put("device_id", prefs.deviceId))
        if (!res.ok) throw IllegalStateException("outbox answered ${res.code}")
        val messages = res.json?.optJSONArray("messages") ?: return
        for (i in 0 until messages.length()) {
            val m = messages.getJSONObject(i)
            val id = m.getString("id")
            // Offered again (our report was lost): never send twice, the report goes up next pass.
            if (store.knownSend(id)) { store.requeueReport(id); continue }
            try {
                SmsSender.sendOutbox(context, id, m.getString("phone"), m.getString("body"))
            } catch (e: Exception) {
                store.startSend(id, m.getString("phone"), 1)
                store.markReport(id, "failed", e.message ?: "Send refused")
            }
        }
    }

    private fun checkIn(context: Context, api: Api, prefs: Prefs, store: Store) {
        val battery = context.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val power = context.getSystemService(PowerManager::class.java)
        val status = JSONObject()
            .put("battery", battery ?: -1)
            .put("battery_unrestricted", power?.isIgnoringBatteryOptimizations(context.packageName) == true)
            .put("pending_uploads", store.pendingEventCount())
            .put("permissions", Permissions.missing(context).joinToString(","))
        val res = api.post(
            "/api/internal/phone/check-in",
            JSONObject()
                .put("device_id", prefs.deviceId)
                .put("label", android.os.Build.MODEL)
                .put("app_version", BuildConfig.VERSION_NAME)
                .put("status", status),
        )
        if (res.code == 401) throw IllegalStateException("Server refused the key")
        if (!res.ok) throw IllegalStateException("check-in answered ${res.code}")
        prefs.lastCheckInAt = System.currentTimeMillis()
    }
}
