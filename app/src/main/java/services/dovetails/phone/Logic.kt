package services.dovetails.phone

import java.time.Instant

/**
 * Pure rules, kept apart from Android so they run in plain JVM tests.
 */
object Logic {
    /** Android Telephony.Sms.MESSAGE_TYPE_* values. */
    const val SMS_INBOX = 1
    const val SMS_SENT = 2
    const val SMS_OUTBOX = 4
    const val SMS_QUEUED = 6

    /** A text still sending this long is given up on, so the scan moves past it. */
    const val IN_FLIGHT_GRACE_MS = 10 * 60 * 1000L

    data class SmsRow(val id: Long, val type: Int, val dateMs: Long)

    /** What a call log row (CallLog.Calls.TYPE) means for the server. */
    data class CallKind(val direction: String, val result: String)

    fun callKind(type: Int): CallKind? = when (type) {
        1 -> CallKind("inbound", "answered") // INCOMING
        2 -> CallKind("outbound", "answered") // OUTGOING; the server reads duration 0 as no answer
        3 -> CallKind("inbound", "missed") // MISSED
        4 -> CallKind("inbound", "voicemail") // VOICEMAIL
        5 -> CallKind("inbound", "rejected") // REJECTED
        6 -> CallKind("inbound", "blocked") // BLOCKED
        7 -> CallKind("inbound", "answered") // ANSWERED_EXTERNALLY
        else -> null
    }

    /** "in" for a received text, "out" for a sent one, null for drafts, failures, in-flight. */
    fun smsDirection(type: Int): String? = when (type) {
        SMS_INBOX -> "in"
        SMS_SENT -> "out"
        else -> null
    }

    /**
     * How far the SMS scan may move its checkpoint. Rows come oldest id first.
     * A text still in the outbox keeps its id even after it becomes "sent", so
     * the checkpoint stops in front of it, unless it has been stuck so long it
     * will never send.
     */
    fun nextSmsCheckpoint(rows: List<SmsRow>, current: Long, nowMs: Long): Long {
        var checkpoint = current
        for (row in rows.sortedBy { it.id }) {
            val inFlight = row.type == SMS_OUTBOX || row.type == SMS_QUEUED
            if (inFlight && nowMs - row.dateMs < IN_FLIGHT_GRACE_MS) break
            checkpoint = maxOf(checkpoint, row.id)
        }
        return checkpoint
    }

    /** Telephony.Mms.MESSAGE_BOX_* values. */
    const val MMS_INBOX = 1
    const val MMS_SENT = 2
    const val MMS_DRAFTS = 3
    const val MMS_OUTBOX = 4

    /** PDU m_type: a received picture text not downloaded yet (only its notice is stored). */
    const val MMS_NOTIFICATION_IND = 130

    /** Telephony.Mms.Addr TYPE values: the sender, and the people it went to. */
    const val MMS_ADDR_FROM = 137
    const val MMS_ADDR_TO = 151
    const val MMS_ADDR_CC = 130

    /**
     * A draft, a picture text still sending, or one not downloaded yet can
     * become a sent or received text later under the same id. It is looked at
     * again on each scan for this long, then given up on.
     */
    const val MMS_REVISIT_MS = 24 * 60 * 60 * 1000L

    data class MmsRow(val id: Long, val box: Int, val mType: Int, val dateMs: Long) {
        /** Not final yet: may still turn into a sent or received text under this id. */
        val unsettled: Boolean
            get() = box == MMS_DRAFTS || box == MMS_OUTBOX || (box == MMS_INBOX && mType == MMS_NOTIFICATION_IND)
    }

    data class MmsAddr(val address: String, val type: Int)

    /** "in" for a received picture or group text, "out" for a sent one, null otherwise. */
    fun mmsDirection(row: MmsRow): String? = when {
        row.unsettled -> null
        row.box == MMS_INBOX -> "in"
        row.box == MMS_SENT -> "out"
        else -> null
    }

    /** MMS dates are seconds; SMS and call dates are milliseconds. */
    fun mmsDateMs(seconds: Long): Long = seconds * 1000L

    /**
     * One MMS scan's decisions. [rows] are the rows after the checkpoint plus
     * the rows still on the revisit list; [revisit] maps a row id to when it was
     * first seen unsettled. The checkpoint moves past every new row, so a draft
     * or a slow download never holds back the texts after it; unsettled rows
     * go on the revisit list instead and are uploaded once they settle.
     */
    data class MmsPlan(val upload: List<MmsRow>, val revisit: Map<Long, Long>, val checkpoint: Long)

    fun planMms(rows: List<MmsRow>, revisit: Map<Long, Long>, checkpoint: Long, nowMs: Long): MmsPlan {
        val upload = mutableListOf<MmsRow>()
        val keep = mutableMapOf<Long, Long>()
        var next = checkpoint
        for (row in rows.distinctBy { it.id }.sortedBy { it.id }) {
            if (row.id > checkpoint) next = maxOf(next, row.id)
            when {
                mmsDirection(row) != null -> upload += row
                row.unsettled -> {
                    val firstSeen = revisit[row.id] ?: nowMs
                    if (nowMs - firstSeen < MMS_REVISIT_MS) keep[row.id] = firstSeen
                }
                // Failed and other boxes: nothing to keep.
            }
        }
        // A revisit row that no longer exists (a deleted draft) simply drops off.
        return MmsPlan(upload, keep, next)
    }

    /** Who sent a received picture or group text. */
    fun mmsSender(addrs: List<MmsAddr>): String? =
        addrs.firstOrNull { it.type == MMS_ADDR_FROM && isPhoneNumber(it.address) }?.address

    /** Everyone a sent picture or group text went to, each number once. */
    fun mmsRecipients(addrs: List<MmsAddr>): List<String> =
        addrs.filter { (it.type == MMS_ADDR_TO || it.type == MMS_ADDR_CC) && isPhoneNumber(it.address) }
            .map { it.address }
            .distinctBy { a -> a.filter { it.isDigit() }.takeLast(10) }

    /**
     * The words of a picture or group text, with its photos noted, e.g.
     * "[Group text] Here it is [2 photos]". Null when there is nothing to keep.
     */
    fun mmsBody(texts: List<String>, imageCount: Int, otherMediaCount: Int, group: Boolean): String? {
        val words = texts.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
        val notes = buildList {
            if (imageCount == 1) add("[photo]") else if (imageCount > 1) add("[$imageCount photos]")
            if (otherMediaCount == 1) add("[attachment]") else if (otherMediaCount > 1) add("[$otherMediaCount attachments]")
        }
        if (words.isEmpty() && notes.isEmpty()) return null
        val prefix = if (group) "[Group text] " else ""
        return (prefix + listOf(words, notes.joinToString(" ")).filter { it.isNotEmpty() }.joinToString(" ")).trim()
    }

    /** Stable across rescans and app reinstalls on the same phone. */
    fun eventId(deviceId: String, kind: String, rowId: Long, dateMs: Long): String =
        "$deviceId:$kind:$rowId:$dateMs"

    /** Short codes, emails and "Unknown" never match a customer. */
    fun isPhoneNumber(address: String?): Boolean =
        address != null && address.count { it.isDigit() } >= 7 && address.none { it == '@' }

    /** 30 s, 1 min, 2 min ... capped at 30 min. */
    fun backoffMs(attempts: Int): Long {
        val step = 30_000L shl minOf(maxOf(attempts, 0), 6)
        return minOf(step, 30 * 60 * 1000L)
    }

    /**
     * The server address the owner typed. HTTPS anywhere; plain HTTP only on
     * the home network, never over the internet. Null when unusable.
     */
    fun normalizeServerUrl(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        val scheme = withScheme.substringBefore("://").lowercase()
        val host = withScheme.substringAfter("://").substringBefore('/').substringBefore(':').lowercase()
        if (host.isEmpty() || host.contains(' ')) return null
        return when (scheme) {
            "https" -> withScheme
            "http" -> if (isLocalHost(host)) withScheme else null
            else -> null
        }
    }

    private fun isLocalHost(host: String): Boolean =
        host.endsWith(".local") || host == "localhost" ||
            host.startsWith("192.168.") || host.startsWith("10.") ||
            Regex("^172\\.(1[6-9]|2[0-9]|3[01])\\.").containsMatchIn(host)

    fun iso(ms: Long): String = Instant.ofEpochMilli(ms).toString()

    /** Result of sending one outbox text in one or more parts. */
    data class SendState(val partsTotal: Int, val partsOk: Int = 0, val partsFailed: Int = 0) {
        val done: Boolean get() = partsOk + partsFailed >= partsTotal
        /** "sent" when every part went, "failed" when any part failed, null while waiting. */
        val outcome: String? get() = when {
            !done -> null
            partsFailed > 0 -> "failed"
            else -> "sent"
        }

        fun withPart(ok: Boolean): SendState =
            if (ok) copy(partsOk = partsOk + 1) else copy(partsFailed = partsFailed + 1)
    }

    val TRUCK_RADIOS = setOf("00:22:A0:A6:49:0D", "30:C3:D9:19:1E:C3")

    fun vehicleEventKind(mac: String?, connected: Boolean): String? {
        val key = truckMac(mac) ?: return null
        if (key !in TRUCK_RADIOS) return null
        return if (connected) "vehicle_connect" else "vehicle_disconnect"
    }

    /**
     * Truck to mark as left when the phone's Bluetooth radio turns off.
     * Android does not send a per-device disconnect for that switch.
     * Null when nothing linked was a truck.
     */
    fun truckToLeaveWhenRadioOff(linkedMac: String?): String? = truckMac(linkedMac)

    private fun truckMac(mac: String?): String? {
        val key = mac?.trim()?.uppercase() ?: return null
        return if (key in TRUCK_RADIOS) key else null
    }

    data class Fix(val lat: Double, val lng: Double, val timeMs: Long, val accuracyM: Float)

    /** 40 m matches the server stop anchor. A coarse fix is dropped. */
    fun shouldSendFix(previous: Fix?, next: Fix, movedMeters: Double): Boolean {
        if (next.accuracyM > 50f) return false
        if (previous == null) return true
        val elapsed = next.timeMs - previous.timeMs
        if (elapsed < 15_000L) return false
        if (movedMeters >= 40.0) return true
        return elapsed >= 60_000L && movedMeters >= 15.0
    }

    /** One location row for the local queue. The caller decides whether to enqueue it. */
    data class QueuedLocation(val id: String, val payload: String)

    /**
     * JSON for one location event. A missing or coarse fix is left out of the
     * payload; the event is still returned. The server fills in person and device.
     */
    fun queuedLocation(
        deviceId: String,
        kind: String,
        timeMs: Long,
        mac: String?,
        fix: Fix?,
    ): QueuedLocation {
        val id = eventId(deviceId, kind, 0, timeMs)
        val sendFix = fix?.takeIf { it.accuracyM <= 50f }
        val payload = buildList {
            add("\"id\":${jsonString(id)}")
            add("\"kind\":${jsonString(kind)}")
            add("\"occurred_at\":${jsonString(iso(timeMs))}")
            if (mac != null) add("\"vehicle_bluetooth\":${jsonString(mac)}")
            if (sendFix != null) {
                add("\"latitude\":${jsonNumber(sendFix.lat)}")
                add("\"longitude\":${jsonNumber(sendFix.lng)}")
            }
        }.joinToString(",", "{", "}")
        return QueuedLocation(id, payload)
    }

    private fun jsonString(value: String): String = buildString {
        append('"')
        for (c in value) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }

    private fun jsonNumber(value: Double): String = value.toString()

    // ── Conversation notifications (TASK-289) ──────────────────────────────

    /** High importance: the FSM says this conversation needs you. */
    const val CHANNEL_ALERTS = "customer_alerts"
    /** Low importance: every customer text, silent. */
    const val CHANNEL_QUIET = "customer_texts_quiet"
    /** 1.2.x: one loud notification per text. Deleted on upgrade. */
    const val CHANNEL_OLD_CUSTOMER = "customer_texts"

    /** Texts kept in one notification. */
    const val THREAD_MAX = 6
    /**
     * Only texts this recent post or cancel a notification. The first scan
     * after install reads 7 days back; those must not light up the phone.
     */
    const val FRESH_TEXT_MS = 30 * 60 * 1000L
    /** Phone clocks and the provider's date can be a little ahead. */
    private const val CLOCK_SKEW_MS = 5 * 60 * 1000L
    /** The same text seen from the phone and from the server is one message. */
    private const val SAME_MESSAGE_MS = 15 * 60 * 1000L
    /** A Sent-folder text this close after an outbox send to the number is that send. */
    const val OUTBOX_MATCH_MS = 2 * 60 * 1000L
    /** Android shows at most three buttons on a notification. */
    const val MAX_ACTIONS = 3

    /**
     * One notification per conversation, keyed by the other person's number:
     * the last 10 digits, so +1 (603) 555-0148 and 6035550148 are the same
     * conversation. Null for short codes, emails and "Unknown".
     */
    fun conversationKey(phone: String?): String? {
        if (!isPhoneNumber(phone)) return null
        val digits = phone!!.filter { it.isDigit() }
        return digits.takeLast(10)
    }

    /** Stable notification id for a conversation, clear of the service ids (1 and 2). */
    fun notificationId(key: String): Int {
        val h = "conversation:$key".hashCode()
        return if (h in 0..99) h + 100 else h
    }

    enum class Kind { QUIET, ALERT, REMINDER }

    /** The server's `kind`. Null for `clear` and anything unknown. */
    fun serverKind(kind: String?): Kind? = when (kind) {
        "alert" -> Kind.ALERT
        "reminder" -> Kind.REMINDER
        else -> null
    }

    /**
     * Which channel a post goes on. An alert or reminder rings on the alerts
     * channel. A new text in a conversation whose alert is still showing stays
     * on the alerts channel (and does not ring again, see [onlyAlertOnce]);
     * otherwise it is quiet.
     */
    fun channelFor(kind: Kind, showingChannel: String?): String = when (kind) {
        Kind.ALERT, Kind.REMINDER -> CHANNEL_ALERTS
        Kind.QUIET -> if (showingChannel == CHANNEL_ALERTS) CHANNEL_ALERTS else CHANNEL_QUIET
    }

    /**
     * True when the post must not ring: every quiet post, and a server alert
     * the phone already showed (same alert id, e.g. offered again after a lost ack).
     * A new alert or reminder for the conversation rings.
     */
    fun onlyAlertOnce(kind: Kind, newAlertId: String?, shownAlertId: String?): Boolean = when (kind) {
        Kind.QUIET -> true
        Kind.ALERT, Kind.REMINDER -> newAlertId != null && newAlertId == shownAlertId
    }

    enum class Action { REPLY, SEND_SUGGESTION, MARK_DONE, CALL }

    /**
     * Buttons, most useful first, at most three (Android's limit): Reply,
     * Send suggested reply (only with a suggestion), Mark done (only when the
     * FSM conversation is known), Call. Call drops off when all four apply;
     * tapping the notification opens the conversation, which has Call.
     */
    fun actionsFor(phone: String?, suggestion: String?, conversationId: String?): List<Action> = buildList {
        val canText = conversationKey(phone) != null
        if (canText) add(Action.REPLY)
        if (canText && !suggestion.isNullOrBlank()) add(Action.SEND_SUGGESTION)
        if (!conversationId.isNullOrBlank()) add(Action.MARK_DONE)
        if (canText) add(Action.CALL)
    }.take(MAX_ACTIONS)

    /** Recent enough to post or cancel a notification (not backfill). */
    fun freshText(dateMs: Long, nowMs: Long): Boolean =
        dateMs <= nowMs + CLOCK_SKEW_MS && nowMs - dateMs <= FRESH_TEXT_MS

    /** -1 means unknown (or no SIM chosen): treat it as the business SIM. */
    fun onBusinessSim(rowSubscriptionId: Int, chosenSubscriptionId: Int): Boolean =
        chosenSubscriptionId < 0 || rowSubscriptionId < 0 || rowSubscriptionId == chosenSubscriptionId

    /** A received text posts (or updates) that person's quiet notification. */
    fun quietOnCustomerText(dateMs: Long, nowMs: Long, rowSub: Int, chosenSub: Int, phone: String?): Boolean =
        conversationKey(phone) != null && freshText(dateMs, nowMs) && onBusinessSim(rowSub, chosenSub)

    /**
     * Nick's own text to a number takes its notification away at once. Texts
     * the FSM sent through the outbox (on-the-way, reminders) are not a reply.
     */
    fun cancelOnOwnText(dateMs: Long, nowMs: Long, rowSub: Int, chosenSub: Int, fromOutbox: Boolean): Boolean =
        !fromOutbox && freshText(dateMs, nowMs) && onBusinessSim(rowSub, chosenSub)

    /**
     * SMS rows are re-read while the upload checkpoint waits behind a text
     * still sending. A row's notification effect runs once: only rows past
     * the last one handled (or past the checkpoint the scan started from).
     */
    fun notifyNewRow(rowId: Long, notifiedThrough: Long, scanStart: Long): Boolean =
        rowId > maxOf(notifiedThrough, scanStart)

    /**
     * SMS and MMS are scanned one after the other, so effects can arrive out
     * of order. A customer text older than Nick's last text to them is
     * already answered: no notification.
     */
    fun applyCustomerText(dateMs: Long, lastOwnTextAt: Long): Boolean = dateMs > lastOwnTextAt

    /** Nick's text cancels only if no customer text came after it. */
    fun applyOwnText(dateMs: Long, lastCustomerTextAt: Long): Boolean = dateMs >= lastCustomerTextAt

    /** One message in a conversation notification. */
    data class Msg(val fromCustomer: Boolean, val text: String, val atMs: Long)

    /**
     * Old and new messages, oldest first, the last [max]. The same text from
     * the same side within 15 minutes is one message (the phone's copy and
     * the server's copy of one text).
     */
    fun mergeThread(old: List<Msg>, new: List<Msg>, max: Int = THREAD_MAX): List<Msg> {
        val out = mutableListOf<Msg>()
        for (m in (old + new).filter { it.text.isNotBlank() }.sortedBy { it.atMs }) {
            val dup = out.any {
                it.fromCustomer == m.fromCustomer && it.text.trim() == m.text.trim() &&
                    kotlin.math.abs(it.atMs - m.atMs) <= SAME_MESSAGE_MS
            }
            if (!dup) out += m
        }
        return out.takeLast(max)
    }

    /**
     * The customer's name from the FSM title: "Job request: Karen Smith" or
     * "Karen Smith is waiting on a reply (4h)". Null when it is not there.
     */
    fun nameFromTitle(title: String?): String? {
        val t = title?.trim().orEmpty()
        if (t.isEmpty()) return null
        Regex("^(.+?) is waiting on a reply \\(\\d+h\\)$").find(t)?.let { return it.groupValues[1].trim().ifEmpty { null } }
        val colon = t.indexOf(": ")
        if (colon > 0) return t.substring(colon + 2).trim().ifEmpty { null }
        return null
    }

    /** "(603) 555-0148" for a 10-digit number, else the number as given. */
    fun formatPhone(phone: String?): String {
        val d = phone?.filter { it.isDigit() }.orEmpty()
        val ten = if (d.length == 11 && d.startsWith("1")) d.drop(1) else d
        return if (ten.length == 10) "(${ten.substring(0, 3)}) ${ten.substring(3, 6)}-${ten.substring(6)}" else phone.orEmpty()
    }

    /** Where tapping the notification goes: the conversation, or the inbox. */
    fun openUrl(serverUrl: String, url: String?): String {
        val base = serverUrl.trimEnd('/')
        val path = url?.takeIf { it.startsWith("/") } ?: "/app/conversations"
        return base + path
    }

    /** Server times are ISO-8601; null when unreadable. */
    fun parseIsoMs(value: String?): Long? = try {
        if (value.isNullOrBlank()) null else Instant.parse(value).toEpochMilli()
    } catch (_: Exception) {
        null
    }
}
