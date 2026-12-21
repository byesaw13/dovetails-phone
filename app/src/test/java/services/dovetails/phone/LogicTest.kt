package services.dovetails.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import services.dovetails.phone.Logic.SmsRow

class LogicTest {
    private val now = 1_800_000_000_000L

    @Test
    fun callTypesMapToWhatTheServerExpects() {
        assertEquals(Logic.CallKind("inbound", "answered"), Logic.callKind(1))
        assertEquals(Logic.CallKind("outbound", "answered"), Logic.callKind(2))
        assertEquals(Logic.CallKind("inbound", "missed"), Logic.callKind(3))
        assertEquals(Logic.CallKind("inbound", "voicemail"), Logic.callKind(4))
        assertEquals(Logic.CallKind("inbound", "rejected"), Logic.callKind(5))
        assertEquals(Logic.CallKind("inbound", "blocked"), Logic.callKind(6))
        assertNull(Logic.callKind(99))
    }

    @Test
    fun onlyReceivedAndSentTextsAreUploaded() {
        assertEquals("in", Logic.smsDirection(1))
        assertEquals("out", Logic.smsDirection(2))
        assertNull(Logic.smsDirection(3)) // draft
        assertNull(Logic.smsDirection(5)) // failed
    }

    @Test
    fun checkpointAdvancesPastFinishedTexts() {
        val rows = listOf(SmsRow(11, 1, now), SmsRow(12, 2, now), SmsRow(13, 3, now))
        assertEquals(13, Logic.nextSmsCheckpoint(rows, 10, now))
    }

    @Test
    fun checkpointStopsInFrontOfATextStillSending() {
        val rows = listOf(SmsRow(11, 1, now), SmsRow(12, 4, now - 1000), SmsRow(13, 1, now))
        assertEquals(11, Logic.nextSmsCheckpoint(rows, 10, now))
    }

    @Test
    fun checkpointGivesUpOnATextStuckSending() {
        val stuck = now - Logic.IN_FLIGHT_GRACE_MS - 1
        val rows = listOf(SmsRow(12, 6, stuck), SmsRow(13, 1, now))
        assertEquals(13, Logic.nextSmsCheckpoint(rows, 10, now))
    }

    @Test
    fun checkpointNeverMovesBackwards() {
        assertEquals(50, Logic.nextSmsCheckpoint(emptyList(), 50, now))
        assertEquals(50, Logic.nextSmsCheckpoint(listOf(SmsRow(40, 1, now)), 50, now))
    }

    @Test
    fun eventIdsAreStable() {
        assertEquals("dev:call:5:123", Logic.eventId("dev", "call", 5, 123))
    }

    @Test
    fun shortCodesAndEmailsAreNotPhoneNumbers() {
        assertTrue(Logic.isPhoneNumber("+1 (603) 555-0142"))
        assertFalse(Logic.isPhoneNumber("72975"))
        assertFalse(Logic.isPhoneNumber("someone1234567@example.com"))
        assertFalse(Logic.isPhoneNumber(null))
    }

    @Test
    fun backoffGrowsAndCaps() {
        assertEquals(30_000L, Logic.backoffMs(0))
        assertEquals(60_000L, Logic.backoffMs(1))
        assertEquals(30 * 60 * 1000L, Logic.backoffMs(20))
    }

    @Test
    fun serverUrlRequiresHttpsOutsideTheHouse() {
        assertEquals("https://app.example.com", Logic.normalizeServerUrl(" app.example.com/ "))
        assertEquals("https://app.example.com", Logic.normalizeServerUrl("https://app.example.com"))
        assertEquals("http://garonhome.local:3000", Logic.normalizeServerUrl("http://garonhome.local:3000"))
        assertEquals("http://192.168.1.20:3000", Logic.normalizeServerUrl("http://192.168.1.20:3000"))
        assertNull(Logic.normalizeServerUrl("http://app.example.com"))
        assertNull(Logic.normalizeServerUrl("ftp://x"))
        assertNull(Logic.normalizeServerUrl(""))
    }

    @Test
    fun aMultipartTextIsSentOnlyWhenEveryPartWent() {
        var s = Logic.SendState(partsTotal = 2)
        assertNull(s.outcome)
        s = s.withPart(true)
        assertNull(s.outcome)
        s = s.withPart(true)
        assertEquals("sent", s.outcome)
        assertEquals("failed", Logic.SendState(2).withPart(true).withPart(false).outcome)
    }

    // Picture and group texts (MMS)

    @Test
    fun mmsReceivedAndSentAreUploadedButNotPendingOnes() {
        assertEquals("in", Logic.mmsDirection(Logic.MmsRow(1, Logic.MMS_INBOX, 132, now)))
        assertEquals("out", Logic.mmsDirection(Logic.MmsRow(2, Logic.MMS_SENT, 128, now)))
        assertNull(Logic.mmsDirection(Logic.MmsRow(3, Logic.MMS_INBOX, Logic.MMS_NOTIFICATION_IND, now)))
        assertNull(Logic.mmsDirection(Logic.MmsRow(4, Logic.MMS_OUTBOX, 128, now)))
        assertNull(Logic.mmsDirection(Logic.MmsRow(5, Logic.MMS_DRAFTS, 128, now)))
    }

    @Test
    fun mmsDatesAreSeconds() {
        assertEquals(1_800_000_000_000L, Logic.mmsDateMs(1_800_000_000L))
    }

    @Test
    fun mmsDraftsAndDownloadsAreRevisitedNotSkippedAndDoNotHoldBackLaterTexts() {
        val rows = listOf(
            Logic.MmsRow(11, Logic.MMS_INBOX, 132, now),
            Logic.MmsRow(12, Logic.MMS_DRAFTS, 128, now),
            Logic.MmsRow(13, Logic.MMS_INBOX, Logic.MMS_NOTIFICATION_IND, now),
            Logic.MmsRow(14, Logic.MMS_INBOX, 132, now),
        )
        val plan = Logic.planMms(rows, emptyMap(), 10, now)
        assertEquals(listOf(11L, 14L), plan.upload.map { it.id })
        assertEquals(mapOf(12L to now, 13L to now), plan.revisit)
        assertEquals(14, plan.checkpoint)
    }

    @Test
    fun mmsDraftThatIsSentLaterUnderTheSameIdIsUploaded() {
        val later = now + 60_000
        val plan = Logic.planMms(listOf(Logic.MmsRow(12, Logic.MMS_SENT, 128, later)), mapOf(12L to now), 14, later)
        assertEquals(listOf(12L), plan.upload.map { it.id })
        assertTrue(plan.revisit.isEmpty())
        assertEquals(14, plan.checkpoint) // never moves back
    }

    @Test
    fun mmsRevisitGivesUpAfterADayAndDropsDeletedDrafts() {
        val late = now + Logic.MMS_REVISIT_MS + 1
        val stale = Logic.planMms(listOf(Logic.MmsRow(12, Logic.MMS_DRAFTS, 128, now)), mapOf(12L to now), 14, late)
        assertTrue(stale.revisit.isEmpty())
        val deleted = Logic.planMms(emptyList(), mapOf(12L to now), 14, now + 1000)
        assertTrue(deleted.revisit.isEmpty())
        assertEquals(14, deleted.checkpoint)
    }

    @Test
    fun mmsSenderAndRecipientsComeFromTheAddressTypes() {
        val addrs = listOf(
            Logic.MmsAddr("+16035550199", Logic.MMS_ADDR_FROM),
            Logic.MmsAddr("+16035550100", Logic.MMS_ADDR_TO),
            Logic.MmsAddr("insert-address-token", Logic.MMS_ADDR_TO),
            Logic.MmsAddr("(603) 555-0101", Logic.MMS_ADDR_CC),
            Logic.MmsAddr("6035550100", Logic.MMS_ADDR_TO), // same number again, other format
        )
        assertEquals("+16035550199", Logic.mmsSender(addrs))
        assertEquals(listOf("+16035550100", "(603) 555-0101"), Logic.mmsRecipients(addrs))
        assertNull(Logic.mmsSender(listOf(Logic.MmsAddr("insert-address-token", Logic.MMS_ADDR_FROM))))
    }

    @Test
    fun mmsBodyKeepsTheWordsAndNotesPhotos() {
        assertEquals("Here is the leak [photo]", Logic.mmsBody(listOf("Here is the leak"), 1, 0, false))
        assertEquals("[2 photos]", Logic.mmsBody(emptyList(), 2, 0, false))
        assertEquals("[Group text] See you at 3", Logic.mmsBody(listOf(" See you at 3 "), 0, 0, true))
        assertEquals("Line one\nLine two [attachment]", Logic.mmsBody(listOf("Line one", "Line two"), 0, 1, false))
        assertNull(Logic.mmsBody(listOf("  "), 0, 0, false))
    }

    // Truck radios and GPS fixes

    @Test
    fun headphonesAreNotATruck() {
        assertNull(Logic.vehicleEventKind("AA:BB:CC:DD:EE:FF", true))
        assertNull(Logic.vehicleEventKind("AA:BB:CC:DD:EE:FF", false))
    }

    @Test
    fun ramRadioConnectsAndDisconnects() {
        assertEquals("vehicle_connect", Logic.vehicleEventKind("00:22:A0:A6:49:0D", true))
        assertEquals("vehicle_disconnect", Logic.vehicleEventKind("00:22:A0:A6:49:0D", false))
    }

    @Test
    fun lowercaseRamMacStillMatches() {
        assertEquals("vehicle_connect", Logic.vehicleEventKind("00:22:a0:a6:49:0d", true))
    }

    @Test
    fun gmcRadioConnects() {
        assertEquals("vehicle_connect", Logic.vehicleEventKind("30:C3:D9:19:1E:C3", true))
    }

    @Test
    fun aMissingMacIsNotATruck() {
        assertNull(Logic.vehicleEventKind(null, true))
        assertNull(Logic.vehicleEventKind(null, false))
    }

    @Test
    fun turningThePhoneRadioOffLeavesTheLinkedTruck() {
        assertEquals("00:22:A0:A6:49:0D", Logic.truckToLeaveWhenRadioOff("00:22:a0:a6:49:0d"))
        assertEquals("30:C3:D9:19:1E:C3", Logic.truckToLeaveWhenRadioOff("30:C3:D9:19:1E:C3"))
        assertNull(Logic.truckToLeaveWhenRadioOff("AA:BB:CC:DD:EE:FF"))
        assertNull(Logic.truckToLeaveWhenRadioOff(null))
        assertNull(Logic.truckToLeaveWhenRadioOff("  "))
    }

    @Test
    fun aCoarseFixIsNotSent() {
        val coarse = Logic.Fix(43.0, -72.0, now, 80f)
        assertFalse(Logic.shouldSendFix(null, coarse, 0.0))
    }

    @Test
    fun theFirstAccurateFixIsSent() {
        val first = Logic.Fix(43.0, -72.0, now, 10f)
        assertTrue(Logic.shouldSendFix(null, first, 0.0))
    }

    @Test
    fun aFixTenSecondsLaterIsNotSentEvenIfItMovedFar() {
        val previous = Logic.Fix(43.0, -72.0, now, 10f)
        val next = Logic.Fix(43.001, -72.001, now + 10_000L, 10f)
        assertFalse(Logic.shouldSendFix(previous, next, 100.0))
    }

    @Test
    fun aFixTwentySecondsLaterThatMovedFortyMetersIsSent() {
        val previous = Logic.Fix(43.0, -72.0, now, 10f)
        val next = Logic.Fix(43.001, -72.001, now + 20_000L, 10f)
        assertTrue(Logic.shouldSendFix(previous, next, 40.0))
    }

    @Test
    fun aFixSixtySecondsLaterThatMovedFifteenMetersIsSent() {
        val previous = Logic.Fix(43.0, -72.0, now, 10f)
        val next = Logic.Fix(43.0001, -72.0001, now + 60_000L, 10f)
        assertTrue(Logic.shouldSendFix(previous, next, 15.0))
    }

    @Test
    fun aFixSixtySecondsLaterThatBarelyMovedIsNotSent() {
        val previous = Logic.Fix(43.0, -72.0, now, 10f)
        val next = Logic.Fix(43.00005, -72.00005, now + 60_000L, 10f)
        assertFalse(Logic.shouldSendFix(previous, next, 5.0))
    }

    @Test
    fun accuracyOfExactlyFiftyMetersIsSent() {
        val fix = Logic.Fix(43.0, -72.0, now, 50f)
        assertTrue(Logic.shouldSendFix(null, fix, 0.0))
    }

    @Test
    fun accuracyJustOverFiftyMetersIsNotSent() {
        val fix = Logic.Fix(43.0, -72.0, now, 50.1f)
        assertFalse(Logic.shouldSendFix(null, fix, 0.0))
    }

    @Test
    fun aFixAtExactlyFifteenSecondsThatMovedFortyMetersIsSent() {
        val previous = Logic.Fix(43.0, -72.0, now, 10f)
        val next = Logic.Fix(43.001, -72.001, now + 15_000L, 10f)
        assertTrue(Logic.shouldSendFix(previous, next, 40.0))
    }

    @Test
    fun aFixOneMillisecondBeforeFifteenSecondsIsNotSentEvenIfItMovedFar() {
        val previous = Logic.Fix(43.0, -72.0, now, 10f)
        val next = Logic.Fix(43.001, -72.001, now + 14_999L, 10f)
        assertFalse(Logic.shouldSendFix(previous, next, 100.0))
    }

    @Test
    fun aFixThatMovedJustUnderFortyMetersIsNotSent() {
        val previous = Logic.Fix(43.0, -72.0, now, 10f)
        val next = Logic.Fix(43.001, -72.001, now + 20_000L, 10f)
        assertFalse(Logic.shouldSendFix(previous, next, 39.9))
    }

    @Test
    fun aFixOneMillisecondBeforeOneMinuteIsNotSentEvenIfItDrifted() {
        val previous = Logic.Fix(43.0, -72.0, now, 10f)
        val next = Logic.Fix(43.0001, -72.0001, now + 59_999L, 10f)
        assertFalse(Logic.shouldSendFix(previous, next, 15.0))
    }

    @Test
    fun aFixAtOneMinuteThatMovedJustUnderFifteenMetersIsNotSent() {
        val previous = Logic.Fix(43.0, -72.0, now, 10f)
        val next = Logic.Fix(43.0001, -72.0001, now + 60_000L, 10f)
        assertFalse(Logic.shouldSendFix(previous, next, 14.9))
    }

    @Test
    fun connectPayloadHasTheRadioTheFixAndAStableId() {
        val mac = "00:22:A0:A6:49:0D"
        val fix = Logic.Fix(43.0, -72.0, now, 10f)
        val queued = Logic.queuedLocation("dev", "vehicle_connect", now, mac, fix)
        assertEquals(Logic.eventId("dev", "vehicle_connect", 0, now), queued.id)
        assertTrue(queued.payload.contains("\"id\":\"${queued.id}\""))
        assertTrue(queued.payload.contains("\"kind\":\"vehicle_connect\""))
        assertTrue(queued.payload.contains(Logic.iso(now)))
        assertTrue(queued.payload.contains(mac))
        assertTrue(queued.payload.contains("\"latitude\":43.0"))
        assertTrue(queued.payload.contains("\"longitude\":-72.0"))
    }

    @Test
    fun disconnectWithAnAccurateFixContainsCoordinates() {
        val fix = Logic.Fix(43.5, -72.25, now, 50f)
        val queued = Logic.queuedLocation("dev", "vehicle_disconnect", now, "30:C3:D9:19:1E:C3", fix)
        assertTrue(queued.payload.contains("\"latitude\":43.5"))
        assertTrue(queued.payload.contains("\"longitude\":-72.25"))
        assertTrue(queued.payload.contains("30:C3:D9:19:1E:C3"))
    }

    @Test
    fun disconnectWithANullFixHasNoLatitude() {
        val queued = Logic.queuedLocation("dev", "vehicle_disconnect", now, "00:22:A0:A6:49:0D", null)
        assertFalse(queued.payload.contains("latitude"))
        assertFalse(queued.payload.contains("longitude"))
        assertTrue(queued.payload.contains("\"kind\":\"vehicle_disconnect\""))
        assertTrue(queued.payload.contains("00:22:A0:A6:49:0D"))
    }

    @Test
    fun disconnectWithAccuracy80HasNoLatitude() {
        val coarse = Logic.Fix(43.0, -72.0, now, 80f)
        val queued = Logic.queuedLocation("dev", "vehicle_disconnect", now, "00:22:A0:A6:49:0D", coarse)
        assertFalse(queued.payload.contains("latitude"))
        assertFalse(queued.payload.contains("43.0"))
        assertTrue(queued.payload.contains("\"kind\":\"vehicle_disconnect\""))
    }

    @Test
    fun aLocationUpdateWithoutAnAccurateFixStillReturnsAPayload() {
        val coarse = Logic.Fix(43.0, -72.0, now, 80f)
        val queued = Logic.queuedLocation("dev", "location_update", now, null, coarse)
        assertEquals(Logic.eventId("dev", "location_update", 0, now), queued.id)
        assertTrue(queued.payload.contains("\"kind\":\"location_update\""))
        assertFalse(queued.payload.contains("latitude"))
        assertFalse(queued.payload.contains("vehicle_bluetooth"))
    }

    @Test
    fun payloadDoesNotNameThePersonOrTheDevice() {
        val fix = Logic.Fix(43.0, -72.0, now, 10f)
        val queued = Logic.queuedLocation("dev", "vehicle_connect", now, "00:22:A0:A6:49:0D", fix)
        assertFalse(queued.payload.contains("person"))
        assertFalse(queued.payload.contains("device_id"))
        assertFalse(queued.payload.contains("external_id"))
        assertFalse(queued.payload.contains("recordOnly"))
    }

    // ── Conversation notifications (TASK-289) ──────────────────────────────

    @Test
    fun oneConversationPerNumberWhateverTheFormat() {
        assertEquals("6035550148", Logic.conversationKey("+1 (603) 555-0148"))
        assertEquals("6035550148", Logic.conversationKey("6035550148"))
        assertEquals("6035550148", Logic.conversationKey("16035550148"))
        assertNull(Logic.conversationKey("22000")) // short code
        assertNull(Logic.conversationKey("someone@example.com"))
        assertNull(Logic.conversationKey(null))
        assertEquals(Logic.notificationId("6035550148"), Logic.notificationId("6035550148"))
        assertTrue(Logic.notificationId("6035550148") != Logic.notificationId("6035550149"))
    }

    @Test
    fun notificationIdsNeverHitTheServiceIds() {
        for (i in 0 until 5000) {
            val id = Logic.notificationId("603555${i.toString().padStart(4, '0')}")
            assertTrue(id !in 0..99)
        }
    }

    @Test
    fun alertsRingOnTheAlertChannelAndTextsAreQuiet() {
        assertEquals(Logic.CHANNEL_ALERTS, Logic.channelFor(Logic.Kind.ALERT, null))
        assertEquals(Logic.CHANNEL_ALERTS, Logic.channelFor(Logic.Kind.REMINDER, Logic.CHANNEL_QUIET))
        assertEquals(Logic.CHANNEL_QUIET, Logic.channelFor(Logic.Kind.QUIET, null))
        assertEquals(Logic.CHANNEL_QUIET, Logic.channelFor(Logic.Kind.QUIET, Logic.CHANNEL_QUIET))
        // A new text while the alert is showing stays with the alert...
        assertEquals(Logic.CHANNEL_ALERTS, Logic.channelFor(Logic.Kind.QUIET, Logic.CHANNEL_ALERTS))
        // ...and does not ring again.
        assertTrue(Logic.onlyAlertOnce(Logic.Kind.QUIET, null, "a1"))
    }

    @Test
    fun aNewAlertRingsTheSameAlertAgainDoesNot() {
        assertFalse(Logic.onlyAlertOnce(Logic.Kind.ALERT, "a2", "a1"))
        assertFalse(Logic.onlyAlertOnce(Logic.Kind.ALERT, "a1", null))
        assertFalse(Logic.onlyAlertOnce(Logic.Kind.REMINDER, "r1", "a1"))
        assertTrue(Logic.onlyAlertOnce(Logic.Kind.ALERT, "a1", "a1"))
    }

    @Test
    fun serverKinds() {
        assertEquals(Logic.Kind.ALERT, Logic.serverKind("alert"))
        assertEquals(Logic.Kind.REMINDER, Logic.serverKind("reminder"))
        assertNull(Logic.serverKind("clear"))
        assertNull(Logic.serverKind("other"))
    }

    @Test
    fun buttonsReplySuggestionDoneCallAtMostThree() {
        val phone = "+16035550148"
        assertEquals(
            listOf(Logic.Action.REPLY, Logic.Action.SEND_SUGGESTION, Logic.Action.MARK_DONE),
            Logic.actionsFor(phone, "I can look Thursday. — Nick", "conv-1"),
        )
        assertEquals(
            listOf(Logic.Action.REPLY, Logic.Action.MARK_DONE, Logic.Action.CALL),
            Logic.actionsFor(phone, null, "conv-1"),
        )
        assertEquals(
            listOf(Logic.Action.REPLY, Logic.Action.MARK_DONE, Logic.Action.CALL),
            Logic.actionsFor(phone, "  ", "conv-1"),
        )
        // A quiet text from a number the FSM never alerted on: no Mark done.
        assertEquals(listOf(Logic.Action.REPLY, Logic.Action.CALL), Logic.actionsFor(phone, null, null))
        assertEquals(listOf(Logic.Action.MARK_DONE), Logic.actionsFor(null, "x", "conv-1"))
        assertTrue(Logic.actionsFor(phone, "x", "conv-1").size <= Logic.MAX_ACTIONS)
    }

    @Test
    fun onlyFreshTextsOnTheBusinessSimPostAQuietNotification() {
        val phone = "+16035550148"
        assertTrue(Logic.quietOnCustomerText(now - 60_000, now, 2, 2, phone))
        assertTrue(Logic.quietOnCustomerText(now - 60_000, now, -1, 2, phone)) // SIM unknown
        assertTrue(Logic.quietOnCustomerText(now - 60_000, now, 1, -1, phone)) // no SIM chosen
        assertFalse(Logic.quietOnCustomerText(now - 60_000, now, 1, 2, phone)) // personal SIM
        // The first scan after install reads 7 days back: no flood of notifications.
        assertFalse(Logic.quietOnCustomerText(now - 2 * 3600_000L, now, 2, 2, phone))
        assertFalse(Logic.quietOnCustomerText(now - 60_000, now, 2, 2, "22000"))
    }

    @Test
    fun ownTextCancelsButAnOutboxSendDoesNot() {
        assertTrue(Logic.cancelOnOwnText(now - 5_000, now, 2, 2, fromOutbox = false))
        assertFalse(Logic.cancelOnOwnText(now - 5_000, now, 2, 2, fromOutbox = true))
        assertFalse(Logic.cancelOnOwnText(now - 5_000, now, 1, 2, fromOutbox = false))
        assertFalse(Logic.cancelOnOwnText(now - 3 * 3600_000L, now, 2, 2, fromOutbox = false))
    }

    @Test
    fun threadMergesThePhonesAndTheServersCopyOfOneText() {
        val phoneCopy = Logic.Msg(true, "can you fix the gate this week?", now - 120_000)
        val server = listOf(
            Logic.Msg(false, "See you Monday", now - 7200_000),
            Logic.Msg(true, "can you fix the gate this week?", now - 100_000),
        )
        val merged = Logic.mergeThread(listOf(phoneCopy), server)
        assertEquals(listOf("See you Monday", "can you fix the gate this week?"), merged.map { it.text })
        // The same words a day later are a new message.
        val later = Logic.mergeThread(merged, listOf(Logic.Msg(true, "can you fix the gate this week?", now + 86_400_000)))
        assertEquals(3, later.size)
    }

    @Test
    fun threadKeepsTheLastSixOldestFirst() {
        val msgs = (0 until 9).map { Logic.Msg(it % 2 == 0, "t$it", now + it * 1000L) }.reversed()
        val out = Logic.mergeThread(emptyList(), msgs)
        assertEquals(listOf("t3", "t4", "t5", "t6", "t7", "t8"), out.map { it.text })
        assertEquals(emptyList<Logic.Msg>(), Logic.mergeThread(emptyList(), listOf(Logic.Msg(true, "  ", now))))
    }

    @Test
    fun customerNameFromTheServerTitle() {
        assertEquals("Karen Smith", Logic.nameFromTitle("Job request: Karen Smith"))
        assertEquals("(603) 555-0148", Logic.nameFromTitle("New customer: (603) 555-0148"))
        assertEquals("Karen Smith", Logic.nameFromTitle("Karen Smith is waiting on a reply (4h)"))
        assertNull(Logic.nameFromTitle("Hello"))
        assertNull(Logic.nameFromTitle(""))
        assertEquals("(603) 555-0148", Logic.formatPhone("+16035550148"))
        assertEquals("22000", Logic.formatPhone("22000"))
    }

    @Test
    fun tappingOpensTheConversation() {
        assertEquals(
            "https://app.mydovetails.com/app/conversations/abc",
            Logic.openUrl("https://app.mydovetails.com/", "/app/conversations/abc"),
        )
        assertEquals("https://app.mydovetails.com/app/conversations", Logic.openUrl("https://app.mydovetails.com", null))
        assertEquals("https://app.mydovetails.com/app/conversations", Logic.openUrl("https://app.mydovetails.com", "https://evil.example"))
        assertEquals(1_766_329_200_000L, Logic.parseIsoMs("2025-12-21T15:00:00.000Z"))
        assertNull(Logic.parseIsoMs("not a time"))
    }

    @Test
    fun aReReadSmsRowDoesNotNotifyAgain() {
        // The checkpoint waits at 10 behind a sending text; rows 11-12 were handled last pass.
        assertFalse(Logic.notifyNewRow(11, notifiedThrough = 12, scanStart = 10))
        assertFalse(Logic.notifyNewRow(12, notifiedThrough = 12, scanStart = 10))
        assertTrue(Logic.notifyNewRow(13, notifiedThrough = 12, scanStart = 10))
        // First run after the upgrade: nothing handled yet, start from the checkpoint.
        assertFalse(Logic.notifyNewRow(10, notifiedThrough = -1, scanStart = 10))
        assertTrue(Logic.notifyNewRow(11, notifiedThrough = -1, scanStart = 10))
    }

    @Test
    fun effectsApplyInTimeOrderAcrossSmsAndMms() {
        // An MMS from the customer at t=100, then Nick's SMS reply at t=200, scanned SMS first.
        assertTrue(Logic.applyOwnText(200, lastCustomerTextAt = 0))
        assertFalse(Logic.applyCustomerText(100, lastOwnTextAt = 200)) // already answered
        // A customer SMS at t=300 after Nick's MMS at t=250, scanned SMS first.
        assertTrue(Logic.applyCustomerText(300, lastOwnTextAt = 0))
        assertFalse(Logic.applyOwnText(250, lastCustomerTextAt = 300)) // the newer text stays
        assertTrue(Logic.applyOwnText(300, lastCustomerTextAt = 300))
    }
}
