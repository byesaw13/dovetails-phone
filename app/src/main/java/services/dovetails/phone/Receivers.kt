package services.dovetails.phone

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager
import android.util.Log
import androidx.core.app.RemoteInput

/** Radio results for texts the app sent from the outbox. */
class SmsResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(EXTRA_OUTBOX_ID) ?: return
        val store = Store.get(context)
        when (intent.action) {
            ACTION_SENT -> {
                val ok = resultCode == Activity.RESULT_OK
                val error = if (ok) null else describe(resultCode)
                if (store.partResult(id, ok, error) != null) PhoneService.kick(context)
            }
            ACTION_DELIVERED -> {
                // Delivery status lives in the PDU; a delivered report with RESULT_OK is enough here.
                if (resultCode == Activity.RESULT_OK) {
                    store.markReport(id, "delivered")
                    PhoneService.kick(context)
                }
            }
        }
    }

    private fun describe(code: Int): String = when (code) {
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "Carrier refused the text"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "No service"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "Radio off (airplane mode?)"
        SmsManager.RESULT_ERROR_NULL_PDU -> "Bad message"
        else -> "Send failed (code $code)"
    }

    companion object {
        const val ACTION_SENT = "services.dovetails.phone.SMS_SENT"
        const val ACTION_DELIVERED = "services.dovetails.phone.SMS_DELIVERED"
        const val EXTRA_OUTBOX_ID = "outbox_id"
    }
}

/**
 * Reply (typed in the notification) and Send suggested reply (TASK-289). The
 * text goes out on the business SIM, lands in the Sent folder and is logged
 * from there, which moves the conversation to Done on the FSM.
 */
class ReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val phone = intent.getStringExtra(EXTRA_PHONE) ?: return
        val key = intent.getStringExtra(EXTRA_KEY) ?: Logic.conversationKey(phone) ?: return
        val text = when (intent.action) {
            ACTION_TYPED -> RemoteInput.getResultsFromIntent(intent)?.getCharSequence(Conversations.KEY_REPLY)?.toString()
            else -> intent.getStringExtra(EXTRA_TEXT)
        }?.trim()
        if (text.isNullOrEmpty()) {
            // Nothing to send. Cancel so the reply spinner does not hang.
            Conversations.cancel(context, key)
            return
        }
        try {
            SmsSender.sendReply(context, phone, text)
        } catch (e: Exception) {
            Log.w("DovetailsPhone", "reply failed", e)
        }
        Conversations.cancel(context, key)
        PhoneService.kick(context)
    }

    companion object {
        const val ACTION_TYPED = "services.dovetails.phone.REPLY_TYPED"
        const val ACTION_SUGGESTED = "services.dovetails.phone.REPLY_SUGGESTED"
        const val EXTRA_PHONE = "phone"
        const val EXTRA_TEXT = "text"
        const val EXTRA_KEY = "conversation_key"
    }
}

/**
 * Mark done on a conversation notification (TASK-289). The notification goes
 * at once; the FSM call is queued in the Store and sent on the next pass, so a
 * dropped network only delays it.
 */
class DoneReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(EXTRA_CONVERSATION_ID)?.takeIf { it.isNotBlank() } ?: return
        intent.getStringExtra(EXTRA_KEY)?.let { Conversations.cancel(context, it) }
        Store.get(context).addEvent("done:$id:${System.currentTimeMillis()}", SyncEngine.KIND_DONE, id)
        PhoneService.kick(context)
    }

    companion object {
        const val EXTRA_CONVERSATION_ID = "conversation_id"
        const val EXTRA_KEY = "conversation_key"
    }
}

/**
 * Wake-ups: phone started, app updated, a text arrived, or the alarm fired.
 * A text arriving wakes the app even when Android stopped it.
 */
open class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in WAKE_ACTIONS || !Prefs(context).configured) return
        PhoneService.start(context)
        SyncWorker.runSoon(context)
    }

    companion object {
        val WAKE_ACTIONS = setOf(
            "android.provider.Telephony.SMS_RECEIVED",
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            PhoneService.ACTION_ALARM,
        )
    }
}

/** Phone started or app updated. */
class BootReceiver : WakeReceiver()

/** PhoneService's idle-allowed alarm. */
class AlarmReceiver : WakeReceiver()
