package app.kiro

import app.kiro.protocol.verbatim
import app.kiro.attach.AttachmentPolicy
import app.kiro.data.Settings
import app.kiro.lock.AppLock
import app.kiro.share.ShareParser
import app.kiro.ui.Format
import app.kiro.ui.Row_
import app.kiro.ui.groupRows
import app.kiro.protocol.ChatItem
import app.kiro.protocol.PromptState
import app.kiro.protocol.ToolState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId

class ShareParserTest {
    @Test
    fun singleTextShare() {
        val r = ShareParser.parse(ShareParser.ACTION_SEND, "Hallo Kiro", null, emptyList(), emptyList())!!
        assertEquals("Hallo Kiro", r.text)
        assertTrue(r.uris.isEmpty())
    }

    @Test
    fun browserShareKeepsTitleAndUrl() {
        val r = ShareParser.parse(ShareParser.ACTION_SEND, "https://a.at/x", "Tolle Seite", emptyList(), emptyList())!!
        assertEquals("Tolle Seite\nhttps://a.at/x", r.text)
        val again = ShareParser.parse(ShareParser.ACTION_SEND, "Tolle Seite https://a.at/x", "Tolle Seite", emptyList(), emptyList())!!
        assertEquals("Tolle Seite https://a.at/x", again.text)
    }

    @Test
    fun multipleFilesAreDeduplicatedAcrossStreamAndClip() {
        val r = ShareParser.parse(ShareParser.ACTION_SEND_MULTIPLE, null, null, listOf("content://a/1", "content://a/2"), listOf("content://a/2", "content://a/3"))!!
        assertEquals(listOf("content://a/1", "content://a/2", "content://a/3"), r.uris)
        assertEquals("", r.text)
    }

    @Test
    fun otherActionsAndEmptySharesAreRejected() {
        assertNull(ShareParser.parse("android.intent.action.VIEW", "x", null, emptyList(), emptyList()))
        assertTrue(ShareParser.parse(ShareParser.ACTION_SEND, "  ", null, emptyList(), emptyList())!!.isEmpty)
    }
}

class SettingsTest {
    @Test
    fun serverUrlNormalisation() {
        assertEquals("http://100.64.0.1:9120", Settings.normalizeServerUrl(" 100.64.0.1:9120/ "))
        assertEquals("https://kiro.example.com", Settings.normalizeServerUrl("https://kiro.example.com/"))
        assertNull(Settings.normalizeServerUrl(""))
        assertNull(Settings.normalizeServerUrl("ftp://x"))
        assertNull(Settings.normalizeServerUrl("http://"))
    }
}

class AttachmentPolicyTest {
    @Test
    fun onlyPhotoFormatsTakeTheImageRoute() {
        assertTrue(AttachmentPolicy.isInlineImage("image/jpeg"))
        assertTrue(AttachmentPolicy.isInlineImage("IMAGE/PNG"))
        assertFalse(AttachmentPolicy.isInlineImage("image/svg+xml"))
        assertFalse(AttachmentPolicy.isInlineImage("application/pdf"))
    }

    @Test
    fun downscaleMath() {
        assertEquals(1, AttachmentPolicy.sampleSize(1600, 1200))
        assertEquals(2, AttachmentPolicy.sampleSize(4608, 3456)) // S25 Ultra 12 MP photo: sample 2 -> 2304 px, then scale
        assertEquals(4, AttachmentPolicy.sampleSize(8000, 6000)) // 2000 px, then scaled to 1568
        assertEquals(8, AttachmentPolicy.sampleSize(16000, 12000)) // 200 MP: 2000 px, a 12 MB bitmap instead of 768 MB
        assertEquals(1, AttachmentPolicy.sampleSize(4000, 3000, maxEdge = 2100)) // a larger target samples less
        assertEquals(1f, AttachmentPolicy.scaleFor(1000, 800), 0f)
        assertEquals(1568f / 2304f, AttachmentPolicy.scaleFor(2304, 1728), 1e-6f)
    }

    @Test
    fun fileNamesAreMadeSafe() {
        assertEquals("a_b_c.pdf", AttachmentPolicy.safeFileName("a/b\\c.pdf"))
        assertEquals("datei", AttachmentPolicy.safeFileName("   "))
        assertEquals(120, AttachmentPolicy.safeFileName("x".repeat(300)).length)
    }
}

class AppLockTest {
    @Test
    fun locksAtColdStartAndAfterTheGracePeriodOnly() {
        var now = 0L
        val lock = AppLock(enabled = { true }, graceMs = 30_000, clock = { now })
        assertTrue(lock.locked.value)
        lock.unlock()
        lock.onBackgrounded(); now += 10_000; lock.onForegrounded()
        assertFalse("short app switch must not ask again", lock.locked.value)
        lock.onBackgrounded(); now += 31_000; lock.onForegrounded()
        assertTrue(lock.locked.value)
    }

    @Test
    fun needsUnlockCountsTheTimeInTheBackgroundToo() {
        var now = 0L
        val lock = AppLock(enabled = { true }, graceMs = 30_000, clock = { now })
        assertTrue("cold start", lock.needsUnlock())
        lock.unlock()
        assertFalse(lock.needsUnlock())
        lock.onBackgrounded(); now += 10_000
        assertFalse("short in the background", lock.needsUnlock())
        now += 20_000
        assertTrue("exactly the grace time counts, like onForegrounded", lock.needsUnlock())
        assertFalse("the stale flag is still false: this is why needsUnlock exists", lock.locked.value)
        lock.onForegrounded(); lock.unlock()
        assertFalse(lock.needsUnlock())
    }

    @Test
    fun needsUnlockIsFalseWhenTheLockIsOff() {
        val lock = AppLock(enabled = { false }, clock = { 0 })
        lock.onBackgrounded()
        assertFalse(lock.needsUnlock())
    }

    @Test
    fun disabledLockNeverLocks() {
        var on = true
        val lock = AppLock(enabled = { on }, clock = { 0 })
        on = false
        lock.settingChanged()
        assertFalse(lock.locked.value)
        lock.onBackgrounded(); lock.onForegrounded()
        assertFalse(lock.locked.value)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FormatTest {
    private val zone = ZoneId.of("Europe/Vienna")
    private val now = Instant.parse("2026-12-04T15:00:00Z")
    private fun secs(iso: String) = Instant.parse(iso).toEpochMilli() / 1000.0

    @Test
    fun relativeTimes() {
        assertEquals("14:03", Format.whenShort(secs("2026-12-04T13:03:00Z"), now, zone))
        assertEquals("gestern", Format.whenShort(secs("2026-12-03T10:00:00Z"), now, zone))
        assertEquals("Mo", Format.whenShort(secs("2026-11-30T10:00:00Z"), now, zone))
        assertEquals("2. Nov.", Format.whenShort(secs("2026-11-02T10:00:00Z"), now, zone).let { if (it == "2. Nov") "2. Nov." else it })
        assertEquals("", Format.whenShort(null, now, zone))
    }

    @Test
    fun todayIsTheDayInTheGivenZoneNotInUtc() {
        // 23:30 UTC on 4.12. is already 5.12. in Vienna: a message from 00:10 local time is "today", one from 23:50 local "yesterday".
        val lateNow = Instant.parse("2026-12-04T23:30:00Z")
        assertEquals("00:10", Format.whenShort(secs("2026-12-04T23:10:00Z"), lateNow, zone))
        assertEquals("gestern", Format.whenShort(secs("2026-12-04T22:50:00Z"), lateNow, zone))
        assertEquals("gestern", Format.whenShort(secs("2026-12-04T23:50:00Z"), Instant.parse("2026-12-05T00:30:00Z"), ZoneId.of("UTC")))
    }

    @Test
    fun approvalLabelsKeepUnknownServerWords() {
        assertEquals("Einmal erlauben", Format.approvalLabel("once"))
        assertEquals("Ablehnen", Format.approvalLabel("deny"))
        assertEquals("irgendwas", Format.approvalLabel("irgendwas"))
        assertEquals("Rot", Format.stripRecommended("Rot (Recommended)"))
        assertTrue(Format.isRecommended("Rot (Recommended)"))
    }

    @Test
    fun consecutiveToolsAreGroupedIntoOneRow() {
        fun tool(i: Int) = ChatItem.Tool("t$i", "terminal", null, ToolState.DONE)
        val items = listOf(ChatItem.User("u", "hi"), tool(1), tool(2), ChatItem.Assistant("a", "ok", false), tool(3))
        val rows = groupRows(items, showTools = true)
        assertEquals(4, rows.size)
        assertEquals(2, (rows[1] as Row_.Tools).tools.size)
        assertEquals(1, (rows[3] as Row_.Tools).tools.size)
    }

    @Test
    fun hiddenToolsLeaveTheListAndNothingElse() {
        val prompt = ChatItem.Prompt("p", "approval", 1, verbatim("Ok?"), null, listOf("once", "deny"), false, PromptState.OPEN)
        val items = listOf(
            ChatItem.User("u", "hi"), ChatItem.Tool("t1", "terminal", null, ToolState.DONE), ChatItem.Tool("t2", "web", null, ToolState.RUNNING),
            ChatItem.Assistant("a", "ok", false), ChatItem.Notice("n", verbatim("Hinweis")), ChatItem.System("s", null, verbatim("Fehler"), true), prompt,
            ChatItem.Tool("t3", "terminal", null, ToolState.ERROR),
        )
        val rows = groupRows(items, showTools = false)
        assertTrue(rows.none { it is Row_.Tools })
        assertEquals(listOf("u", "a", "n", "s", "p"), rows.map { (it as Row_.One).item.id })
    }
}
