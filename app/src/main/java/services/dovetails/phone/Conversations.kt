package services.dovetails.phone

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import org.json.JSONArray
import org.json.JSONObject

/**
 * One notification per customer conversation (TASK-289).
 *
 * - A customer text posts or updates that person's quiet notification at once,
 *   from the phone's own SMS data ([onCustomerText], called by the Scanner).
 * - An `alert` or `reminder` from the FSM (`GET /api/internal/phone/alerts`)
 *   re-posts it on the alerts channel with the FSM's summary, thread and
 *   suggested reply ([onServerAlert]); a `clear` cancels it.
 * - Nick's own text to the number cancels it ([cancel]).
 *
 * What a notification shows is kept in [Notes] so an update can add to it.
 * The decisions (channel, ringing, buttons, merging) are in [Logic].
 */
object Conversations {
    const val KEY_REPLY = "reply_text"

    /** One server alert, already parsed. */
    data class ServerAlert(
        val id: String,
        val conversationId: String,
        val kind: String,
        val title: String,
        val body: String,
        val thread: List<Logic.Msg>,
        val suggestions: List<String>,
        val phone: String?,
        val url: String?,
    )

    fun parseAlert(o: JSONObject): ServerAlert {
        val thread = mutableListOf<Logic.Msg>()
        val arr = o.optJSONArray("thread") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val text = m.optString("text", "")
            val at = Logic.parseIsoMs(m.optString("at", "")) ?: continue
            thread += Logic.Msg(m.optString("from") == "customer", text, at)
        }
        val suggestions = mutableListOf<String>()
        val sarr = o.optJSONArray("suggested_replies") ?: JSONArray()
        for (i in 0 until sarr.length()) sarr.optString(i, "").takeIf { it.isNotBlank() }?.let { suggestions += it }
        return ServerAlert(
            id = o.getString("id"),
            conversationId = o.optString("conversation_id", ""),
            kind = o.optString("kind", ""),
            title = o.optString("title", ""),
            body = o.optString("body", ""),
            thread = thread,
            suggestions = suggestions,
            phone = o.optString("phone", "").takeIf { it.isNotBlank() && it != "null" },
            url = o.optString("url", "").takeIf { it.isNotBlank() && it != "null" },
        )
    }

    /** A customer text just arrived on the business SIM. */
    fun onCustomerText(context: Context, phone: String, body: String, dateMs: Long) {
        val key = Logic.conversationKey(phone) ?: return
        val notes = Notes(context)
        val note = notes.get(key)
        // Already answered (a newer own text was seen first, e.g. SMS scanned before MMS).
        if (!Logic.applyCustomerText(dateMs, note.lastOwnTextAt)) return
        val showing = showingChannel(context, key)
        val wasShowing = showing != null
        val merged = Logic.mergeThread(
            if (wasShowing) note.messages else emptyList(),
            listOf(Logic.Msg(true, body, dateMs)),
        )
        val kind = Logic.Kind.QUIET
        // A new text makes the old suggestion stale; the FSM sends a fresh one if it alerts.
        val next = note.copy(
            phone = phone,
            lastCustomerTextAt = maxOf(note.lastCustomerTextAt, dateMs),
            messages = merged,
            suggestion = null,
            title = if (showing == Logic.CHANNEL_ALERTS) note.title else null,
            body = if (showing == Logic.CHANNEL_ALERTS) note.body else null,
            alertId = if (showing == Logic.CHANNEL_ALERTS) note.alertId else null,
        )
        notes.put(key, next)
        post(context, key, next, kind, Logic.channelFor(kind, showing), onlyAlertOnce = true)
    }

    /** An alert or reminder from the FSM. Returns false when there is no number to key it on. */
    fun onServerAlert(context: Context, alert: ServerAlert): Boolean {
        val kind = Logic.serverKind(alert.kind) ?: return false
        val notes = Notes(context)
        val key = Logic.conversationKey(alert.phone)
            ?: notes.keyForConversation(alert.conversationId)
            ?: return false
        val note = notes.get(key)
        val showing = showingChannel(context, key) != null
        val next = note.copy(
            phone = alert.phone ?: note.phone,
            name = Logic.nameFromTitle(alert.title) ?: note.name,
            conversationId = alert.conversationId.ifBlank { note.conversationId ?: "" }.ifBlank { null },
            url = alert.url ?: note.url,
            title = alert.title,
            body = alert.body,
            suggestion = alert.suggestions.firstOrNull(),
            // The server's thread is the record; keep phone-side texts it has not seen yet.
            messages = Logic.mergeThread(if (showing) note.messages else emptyList(), alert.thread),
            alertId = alert.id,
        )
        notes.put(key, next)
        val once = Logic.onlyAlertOnce(kind, alert.id, if (showing) note.alertId else null)
        post(context, key, next, kind, Logic.channelFor(kind, null), onlyAlertOnce = once)
        return true
    }

    /** `clear` from the FSM. */
    fun onServerClear(context: Context, phone: String?, conversationId: String) {
        val notes = Notes(context)
        val key = Logic.conversationKey(phone) ?: notes.keyForConversation(conversationId) ?: return
        cancel(context, key)
    }

    /** Nick texted the number: cancel, unless a customer text came after his. */
    fun onOwnText(context: Context, key: String, dateMs: Long) {
        val notes = Notes(context)
        val note = notes.get(key)
        notes.put(key, note.copy(lastOwnTextAt = maxOf(note.lastOwnTextAt, dateMs)))
        if (Logic.applyOwnText(dateMs, note.lastCustomerTextAt)) cancel(context, key)
    }

    /** Take the conversation's notification away; keep the name and FSM id for next time. */
    fun cancel(context: Context, key: String) {
        context.getSystemService(NotificationManager::class.java).cancel(Logic.notificationId(key))
        val notes = Notes(context)
        val note = notes.get(key)
        notes.put(key, note.copy(messages = emptyList(), title = null, body = null, suggestion = null, alertId = null))
    }

    /** The channel of this conversation's notification if it is on screen, else null. */
    private fun showingChannel(context: Context, key: String): String? {
        val id = Logic.notificationId(key)
        return try {
            context.getSystemService(NotificationManager::class.java).activeNotifications
                .firstOrNull { it.id == id && it.packageName == context.packageName }
                ?.notification?.channelId
        } catch (_: Exception) {
            null
        }
    }

    private fun post(
        context: Context,
        key: String,
        note: Note,
        kind: Logic.Kind,
        channel: String,
        onlyAlertOnce: Boolean,
    ) {
        val prefs = Prefs(context)
        val notifId = Logic.notificationId(key)
        val name = note.name ?: Logic.formatPhone(note.phone)
        val me = Person.Builder().setName("You").setKey("me").build()
        val customer = Person.Builder().setName(name).setKey("conv:$key").build()
        val style = NotificationCompat.MessagingStyle(me)
        val alertish = kind != Logic.Kind.QUIET || channel == Logic.CHANNEL_ALERTS
        if (alertish && !note.title.isNullOrBlank()) style.setConversationTitle(note.title)
        val messages = note.messages.ifEmpty { listOf(Logic.Msg(true, note.body ?: "New text", System.currentTimeMillis())) }
        for (m in messages) style.addMessage(m.text, m.atMs, if (m.fromCustomer) customer else null)
        if (alertish && !note.body.isNullOrBlank()) {
            // The FSM's read of the conversation, as the last line.
            val fsm = Person.Builder().setName("Dovetails").setKey("dovetails").setBot(true).build()
            style.addMessage(note.body, (messages.maxOfOrNull { it.atMs } ?: 0L) + 1, fsm)
            style.setGroupConversation(true)
        } else {
            style.setGroupConversation(false)
        }

        val open = PendingIntent.getActivity(
            context, notifId,
            Intent(Intent.ACTION_VIEW, Uri.parse(Logic.openUrl(prefs.serverUrl, note.url))),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_phone)
            .setStyle(style)
            .setContentTitle(if (alertish) note.title ?: name else name)
            .setContentText(if (alertish) note.body ?: messages.last().text else messages.last().text)
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setOnlyAlertOnce(onlyAlertOnce)
            .setShowWhen(true)
            .setWhen(messages.maxOfOrNull { it.atMs } ?: System.currentTimeMillis())
            .setPriority(if (channel == Logic.CHANNEL_ALERTS) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW)

        for (action in Logic.actionsFor(note.phone, note.suggestion, note.conversationId)) {
            when (action) {
                Logic.Action.REPLY -> b.addAction(replyAction(context, key, note.phone!!))
                Logic.Action.SEND_SUGGESTION -> b.addAction(
                    NotificationCompat.Action.Builder(
                        0, "Send suggested reply",
                        broadcast(
                            context, "suggest:$key",
                            Intent(context, ReplyReceiver::class.java)
                                .setAction(ReplyReceiver.ACTION_SUGGESTED)
                                .putExtra(ReplyReceiver.EXTRA_PHONE, note.phone)
                                .putExtra(ReplyReceiver.EXTRA_TEXT, note.suggestion)
                                .putExtra(ReplyReceiver.EXTRA_KEY, key),
                            mutable = false,
                        ),
                    ).setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                        .setShowsUserInterface(false)
                        .build(),
                )
                Logic.Action.MARK_DONE -> b.addAction(
                    NotificationCompat.Action.Builder(
                        0, "Mark done",
                        broadcast(
                            context, "done:$key",
                            Intent(context, DoneReceiver::class.java)
                                .putExtra(DoneReceiver.EXTRA_CONVERSATION_ID, note.conversationId)
                                .putExtra(DoneReceiver.EXTRA_KEY, key),
                            mutable = false,
                        ),
                    ).setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
                        .setShowsUserInterface(false)
                        .build(),
                )
                Logic.Action.CALL -> b.addAction(
                    NotificationCompat.Action.Builder(
                        0, "Call",
                        PendingIntent.getActivity(
                            context, "call:$key".hashCode(),
                            Intent(Intent.ACTION_DIAL, Uri.parse("tel:${note.phone}")),
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                        ),
                    ).setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_CALL).build(),
                )
            }
        }
        context.getSystemService(NotificationManager::class.java).notify(notifId, b.build())
    }

    private fun replyAction(context: Context, key: String, phone: String): NotificationCompat.Action {
        val input = RemoteInput.Builder(KEY_REPLY).setLabel("Reply").build()
        val intent = Intent(context, ReplyReceiver::class.java)
            .setAction(ReplyReceiver.ACTION_TYPED)
            .putExtra(ReplyReceiver.EXTRA_PHONE, phone)
            .putExtra(ReplyReceiver.EXTRA_KEY, key)
        return NotificationCompat.Action.Builder(0, "Reply", broadcast(context, "reply:$key", intent, mutable = true))
            .addRemoteInput(input)
            .setAllowGeneratedReplies(false)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()
    }

    /** Explicit broadcast. Mutable only for the typed reply, which Android fills in. */
    private fun broadcast(context: Context, requestKey: String, intent: Intent, mutable: Boolean): PendingIntent {
        val mutability = if (mutable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else if (mutable) {
            0
        } else {
            PendingIntent.FLAG_IMMUTABLE
        }
        return PendingIntent.getBroadcast(context, requestKey.hashCode(), intent, mutability or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** What one conversation's notification shows. */
    data class Note(
        val phone: String? = null,
        val name: String? = null,
        val conversationId: String? = null,
        val url: String? = null,
        val title: String? = null,
        val body: String? = null,
        val suggestion: String? = null,
        val alertId: String? = null,
        val messages: List<Logic.Msg> = emptyList(),
        /** Newest customer text and own text seen for this number (ms), kept across cancels. */
        val lastCustomerTextAt: Long = 0L,
        val lastOwnTextAt: Long = 0L,
    )

    /** Notes per conversation key, in their own small prefs file. */
    class Notes(context: Context) {
        private val p: SharedPreferences =
            context.applicationContext.getSharedPreferences("conversation_notes", Context.MODE_PRIVATE)

        fun get(key: String): Note {
            val raw = p.getString(key, null) ?: return Note()
            return try {
                val o = JSONObject(raw)
                val msgs = mutableListOf<Logic.Msg>()
                val arr = o.optJSONArray("messages") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val m = arr.getJSONObject(i)
                    msgs += Logic.Msg(m.optBoolean("c"), m.optString("t"), m.optLong("a"))
                }
                Note(
                    phone = o.str("phone"), name = o.str("name"), conversationId = o.str("conversation_id"),
                    url = o.str("url"), title = o.str("title"), body = o.str("body"),
                    suggestion = o.str("suggestion"), alertId = o.str("alert_id"), messages = msgs,
                    lastCustomerTextAt = o.optLong("last_in", 0L), lastOwnTextAt = o.optLong("last_own", 0L),
                )
            } catch (_: Exception) {
                Note()
            }
        }

        fun put(key: String, note: Note) {
            val arr = JSONArray()
            note.messages.forEach { arr.put(JSONObject().put("c", it.fromCustomer).put("t", it.text.take(1000)).put("a", it.atMs)) }
            val o = JSONObject().put("messages", arr)
                .put("last_in", note.lastCustomerTextAt)
                .put("last_own", note.lastOwnTextAt)
            note.phone?.let { o.put("phone", it) }
            note.name?.let { o.put("name", it) }
            note.conversationId?.let { o.put("conversation_id", it) }
            note.url?.let { o.put("url", it) }
            note.title?.let { o.put("title", it) }
            note.body?.let { o.put("body", it) }
            note.suggestion?.let { o.put("suggestion", it) }
            note.alertId?.let { o.put("alert_id", it) }
            p.edit().putString(key, o.toString()).apply()
        }

        /** The key of the conversation the FSM knows by this id, if one was seen. */
        fun keyForConversation(conversationId: String): String? {
            if (conversationId.isBlank()) return null
            return p.all.entries.firstOrNull { (_, v) ->
                (v as? String)?.let { runCatching { JSONObject(it).optString("conversation_id") }.getOrNull() } == conversationId
            }?.key
        }

        private fun JSONObject.str(name: String): String? =
            if (has(name) && !isNull(name)) optString(name).takeIf { it.isNotBlank() } else null
    }
}
