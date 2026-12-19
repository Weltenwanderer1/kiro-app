package app.kiro.crash

import android.app.ApplicationExitInfo
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import app.kiro.CrashLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder
import java.io.ByteArrayInputStream
import java.util.TimeZone

/** 0.9.2: the crash report screen (own process, classic views) and what it is built from. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CrashReportTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val utc = TimeZone.getTimeZone("UTC")
    private val handlerBefore = Thread.getDefaultUncaughtExceptionHandler()

    @Before fun clean() { CrashReport.file(ctx).delete() }
    @After fun restore() { Thread.setDefaultUncaughtExceptionHandler(handlerBefore); CrashReport.file(ctx).delete() }

    private fun exit(reason: Int, time: Long, description: String?, process: String = "app.kiro", trace: ByteArray? = null) =
        ApplicationExitInfoBuilder.newBuilder().setReason(reason).setTimestamp(time).setDescription(description).setProcessName(process)
            .apply { if (trace != null) setTraceInputStream(ByteArrayInputStream(trace)) }.build()

    /** A protobuf-like blob: binary framing around a few strings, one of which is heap memory that must not get into the report. */
    private fun fakeTombstone(): ByteArray {
        val parts = listOf(
            "Build fingerprint: 'samsung/e3q/e3q:17/CP1A/1:user/release-keys'",
            "signal 11 (SIGSEGV), code 1 (SEGV_MAPERR)",
            "/data/app/~~x==/app.kiro-y==/lib/arm64/libsherpa-onnx-jni.so",
            "Java_com_k2fsa_sherpa_onnx_Vad_newFromAsset",
            "hello this is a chat message about my doctor appointment",
        )
        val out = java.io.ByteArrayOutputStream()
        for (p in parts) { out.write(byteArrayOf(0x0a, 0x00, 0x01, 0x12, 0x7f.toByte(), 0x80.toByte())); out.write(p.toByteArray()) }
        return out.toByteArray()
    }

    @Test fun `report from file and exit infos names the reason, time and description`() {
        val exits = listOf(
            CrashReport.Exit(ApplicationExitInfo.REASON_CRASH_NATIVE, 1_800_000_000_000, "app.kiro", "Native crash: SIGSEGV", "signal 11 (SIGSEGV)"),
            CrashReport.Exit(ApplicationExitInfo.REASON_CRASH, 1_799_999_990_000, "app.kiro", "crash", null),
            CrashReport.Exit(ApplicationExitInfo.REASON_USER_REQUESTED, 1_799_990_000_000, "app.kiro:crash", null, null),
        )
        val text = CrashReport.build("Kiro 0.9.1 (901)", "Kiro 0.9.1\n\njava.lang.IllegalStateException: boom\n\tat app.kiro.Foo.bar(Foo.kt:1)", 1_799_999_999_000, exits, utc)
        assertTrue(text, text.startsWith("Kiro-Absturzbericht\nKiro 0.9.1 (901)"))
        assertTrue(text, "== Gespeicherter Absturz (last-crash.txt) ==" in text)
        assertTrue(text, "java.lang.IllegalStateException: boom" in text)
        assertTrue(text, "Gespeichert: 2027-01-15 07:59:59" in text)
        assertTrue(text, "#1 2027-01-15 08:00:00 · Grund: nativer Absturz  <<< NATIVER ABSTURZ >>>" in text)
        assertTrue(text, "Beschreibung: Native crash: SIGSEGV" in text)
        assertTrue(text, "signal 11 (SIGSEGV)" in text)
        assertTrue(text, "Grund: Java-Absturz" in text)
        assertTrue(text, "Prozess: app.kiro:crash" in text)
        assertTrue(text, "Beschreibung: (keine)" in text)
        assertEquals("nur der native Eintrag ist als nativ markiert", 1, Regex("NATIVER ABSTURZ").findAll(text).count())
    }

    @Test fun `no file and no exits still gives a readable report`() {
        val text = CrashReport.build("h", null, null, emptyList(), utc)
        assertTrue(text, "Keiner." in text)
        assertTrue(text, "keine (oder der Zugriff ist nicht möglich)" in text)
    }

    @Test fun `tokens and cookies never get into the report`() {
        val text = CrashReport.build(
            "h",
            "boom\nAuthorization: Bearer abcdefghijklmnop1234\ncookie=hermes_session_at=abc123def456\nhttp://x/?token=supersecret99",
            null,
            listOf(CrashReport.Exit(ApplicationExitInfo.REASON_CRASH, 1L, "app.kiro", "key ${"a1".repeat(30)} end", null)),
            utc,
        )
        assertFalse(text, "abcdefghijklmnop1234" in text)
        assertFalse(text, "abc123def456" in text)
        assertFalse(text, "supersecret99" in text)
        assertFalse(text, "a1".repeat(30) in text)
        assertTrue("der Stacktrace selbst bleibt lesbar: $text", "boom" in text)
    }

    @Test fun `a native trace gives location lines and leaves memory content out`() {
        val excerpt = CrashReport.traceExcerpt(ByteArrayInputStream(fakeTombstone()))
        assertNotNull(excerpt)
        assertTrue(excerpt!!, "SIGSEGV" in excerpt)
        assertTrue(excerpt, "libsherpa-onnx-jni.so" in excerpt)
        assertTrue(excerpt, "Java_com_k2fsa_sherpa_onnx_Vad_newFromAsset" in excerpt)
        assertFalse("Speicherinhalt (Chattext) darf nicht mit", "doctor" in excerpt)
    }

    @Test fun `a text trace is cut to its first lines and an empty or unreadable one gives null`() {
        val long = (1..200).joinToString("\n") { "line $it" }
        val excerpt = CrashReport.traceExcerpt(ByteArrayInputStream(long.toByteArray()))!!
        assertEquals(40, excerpt.lines().size)
        assertNull(CrashReport.traceExcerpt(ByteArrayInputStream(ByteArray(0))))
        assertNull(CrashReport.traceExcerpt(ByteArrayInputStream(ByteArray(300) { (it % 7).toByte() })))
    }

    @Test fun `a trace is read up to its byte limit only, even from an endless stream`() {
        var read = 0L
        val endless = object : java.io.InputStream() {
            override fun read(): Int { read++; return 'a'.code }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                java.util.Arrays.fill(b, off, off + len, 'a'.code.toByte()); read += len; return len
            }
        }
        val excerpt = CrashReport.traceExcerpt(endless)
        assertEquals(CrashReport.MAX_TRACE_BYTES.toLong(), read)
        assertEquals(200, excerpt!!.length) // one line, cut to MAX_LINE
        // A short stream that delivers in small pieces is read to its end.
        val pieces = object : java.io.InputStream() {
            private val data = "first line\nsecond line".toByteArray()
            private var pos = 0
            override fun read(): Int = if (pos < data.size) data[pos++].toInt() else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int = if (pos >= data.size) -1 else { b[off] = data[pos++]; 1 }
        }
        assertEquals("first line\nsecond line", CrashReport.traceExcerpt(pieces))
    }

    @Test fun `collect reads last-crash and Androids exit history, newest five, native with trace`() {
        CrashReport.file(ctx).writeText("Kiro 0.9.1\n\njava.lang.RuntimeException: von der Datei")
        val am = ctx.getSystemService(ActivityManager::class.java)
        val shadow = shadowOf(am)
        // The shadow puts every new entry first: the old ones go in first, the native crash last = newest.
        repeat(6) { shadow.addApplicationExitInfo(exit(ApplicationExitInfo.REASON_EXIT_SELF, 1_700_000_000_000 + it, "alt $it")) }
        shadow.addApplicationExitInfo(exit(ApplicationExitInfo.REASON_CRASH_NATIVE, 1_800_000_000_000, "Native crash", trace = fakeTombstone()))

        val report = CrashReport.collect(ctx, now = 1_800_000_100_000)
        assertTrue(report.hasNativeCrash)
        assertTrue(report.text, "von der Datei" in report.text)
        assertTrue(report.text, "nativer Absturz" in report.text)
        assertTrue(report.text, "libsherpa-onnx-jni.so" in report.text)
        assertEquals("höchstens fünf Einträge", 5, Regex("^#\\d ", RegexOption.MULTILINE).findAll(report.text).count())
        assertTrue(report.text, "Kiro 0.9.1" in report.text.lines()[1] || "Kiro " in report.text.lines()[1])
    }

    @Test fun `window of fifteen seconds`() {
        assertTrue(CrashReport.shouldOpenReport(0))
        assertTrue(CrashReport.shouldOpenReport(15_000))
        assertFalse(CrashReport.shouldOpenReport(15_001))
        assertFalse(CrashReport.shouldOpenReport(-1))
    }

    @Test fun `a start-up crash writes the file, opens the report and only then calls the previous handler`() {
        val order = mutableListOf<String>()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> order += "previous" }
        CrashLog.install(ctx, uptimeMs = { 3_000 }, openReport = { order += "report" })
        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), IllegalStateException("beim Start"))
        assertEquals(listOf("report", "previous"), order)
        val saved = CrashReport.file(ctx).readText()
        assertTrue(saved, "IllegalStateException: beim Start" in saved)
        assertTrue(saved, "3.0 s nach Prozessstart" in saved)
    }

    @Test fun `a crash later than fifteen seconds only writes the file`() {
        val order = mutableListOf<String>()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> order += "previous" }
        CrashLog.install(ctx, uptimeMs = { 60_000 }, openReport = { order += "report" })
        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), IllegalStateException("spät"))
        assertEquals(listOf("previous"), order)
        assertTrue(CrashReport.file(ctx).exists())
    }

    @Test fun `a failing report launch never blocks the previous handler`() {
        val order = mutableListOf<String>()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> order += "previous" }
        CrashLog.install(ctx, uptimeMs = { 1_000 }, openReport = { throw SecurityException("background start") })
        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), IllegalStateException("x"))
        assertEquals(listOf("previous"), order)
    }

    @Test fun `default report launch starts CrashActivity in a new task`() {
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> }
        CrashLog.install(ctx, uptimeMs = { 1_000 })
        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), IllegalStateException("x"))
        val started = shadowOf(ctx as android.app.Application).nextStartedActivity
        assertNotNull(started)
        assertEquals(CrashActivity::class.java.name, started.component!!.className)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test fun `the activity shows the report and its two buttons work`() {
        CrashReport.file(ctx).writeText("Kiro 0.9.1\n\njava.lang.RuntimeException: sichtbar")
        shadowOf(ctx.getSystemService(ActivityManager::class.java))
            .addApplicationExitInfo(exit(ApplicationExitInfo.REASON_CRASH_NATIVE, 1_800_000_000_000, "Native crash"))
        val a = Robolectric.buildActivity(CrashActivity::class.java).setup().get()

        assertTrue(a.reportView.text.toString(), "sichtbar" in a.reportView.text)
        assertEquals("Bericht senden", a.sendButton.text.toString())
        assertEquals("Kiro trotzdem öffnen", a.openButton.text.toString())
        val root = a.window.decorView
        assertTrue(root.findViewWithTag<TextView>("x") == null)

        a.sendButton.performClick()
        val chooser = shadowOf(a).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertTrue(send.getStringExtra(Intent.EXTRA_TEXT)!!, "sichtbar" in send.getStringExtra(Intent.EXTRA_TEXT)!!)

        a.openButton.performClick()
        val open = shadowOf(a).nextStartedActivity
        assertEquals("app.kiro.MainActivity", open.component!!.className)
        assertTrue(a.isFinishing)
    }

    @Test fun `manifest - own process, not exported, static shortcut, no new permissions`() {
        val info = ctx.packageManager.getActivityInfo(android.content.ComponentName(ctx, CrashActivity::class.java), 0)
        assertTrue(info.processName, info.processName.endsWith(":crash"))
        assertFalse(info.exported)
        val main = ctx.packageManager.getActivityInfo(android.content.ComponentName(ctx, "app.kiro.MainActivity"), 0)
        assertFalse("Hauptprozess bleibt der Standardprozess", main.processName.endsWith(":crash"))

        val xml = ctx.resources.getXml(app.kiro.R.xml.shortcuts)
        var id: String? = null
        var cls: String? = null
        while (xml.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (xml.eventType == org.xmlpull.v1.XmlPullParser.START_TAG) {
                if (xml.name == "shortcut") id = xml.getAttributeValue("http://schemas.android.com/apk/res/android", "shortcutId")
                if (xml.name == "intent") cls = xml.getAttributeValue("http://schemas.android.com/apk/res/android", "targetClass")
            }
        }
        assertEquals("crash_report", id)
        assertEquals("app.kiro.crash.CrashActivity", cls)
    }
}
