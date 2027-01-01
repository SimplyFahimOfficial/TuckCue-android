package dev.tuckcue.app

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.analysis.HttpReply
import dev.tuckcue.app.analysis.MediaQueue
import dev.tuckcue.app.analysis.Part
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.analysis.Selection
import dev.tuckcue.app.extract.MediaProblem
import dev.tuckcue.app.policy.Budget
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.transcript
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import kotlin.random.Random

/** [seconds] of 16 kHz mono AAC frames in MP4. Nothing decodes them, so their bytes are made up. */
private fun longAac(seconds: Int): ByteArray {
    val out = File.createTempFile("synthetic", ".m4a", targetContext.cacheDir)
    val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 16_000, 1).apply {
        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0x14, 0x08)))
    }
    val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    val track = muxer.addTrack(format)
    muxer.start()
    val info = MediaCodec.BufferInfo()
    val random = Random(1)
    var time = 0L
    while (time < seconds * 1_000_000L) {
        info.set(0, 256, time, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        muxer.writeSampleData(track, ByteBuffer.wrap(random.nextBytes(256)), info)
        time += 64_000
    }
    muxer.stop()
    muxer.release()
    return out.readBytes().also { out.delete() }
}

/** One reply whose lines are at the given seconds of the part that was sent. */
private fun part(vararg lines: Pair<Int, String>): HttpReply {
    val segments = JSONArray()
    lines.forEach { (at, text) -> segments.put(JSONObject().put("start", at).put("end", at + 4).put("text", text)) }
    val body = JSONObject().put("text", lines.joinToString(" ") { it.second }).put("duration", 602).put("segments", segments)
    return HttpReply(200, body.toString())
}

@RunWith(AndroidJUnit4::class)
class LongAudioTest {
    private fun test(block: suspend OnlineFixture.() -> Unit): Unit = runBlocking {
        OnlineFixture().use {
            it.cloud()
            it.block()
        }
    }

    @Test
    fun aLongRecordingIsSentInApprovedPartsAndSurvivesPauseAndRestart() = test {
        val item = repository.media(longAac(21 * 60), Kind.AUDIO, "audio/mp4")
        val preview = online.media.preview(item.id, Selection(0, Part.AUDIO))
        assertEquals(3, preview.parts)
        // 600, then 602 and about 62 with their overlaps.
        assertTrue("${preview.billedSeconds}", preview.billedSeconds in 1264L..1266L)
        assertNull(online.media.approve(item.id, Selection(0, Part.AUDIO), preview.payload.hash, false))
        assertTrue(transport.uploads.isEmpty())
        suspend fun job() = repository.knowledge.mediaJob(item.id)
        suspend fun done() = Selection.parse(job()!!.selection)!!.done

        transport.mediaReplies += part(0 to "opening words", 598 to "we will meet on tuesday")
        online.media.run()
        assertEquals(1, transport.uploads.size)
        assertEquals(1, done())

        // A new process goes on from the next part. The owner pauses while it is in flight.
        restart()
        transport.mediaReplies += part(0 to "on tuesday at noon", 100 to "middle words")
        transport.during = { online.media.pause(item.id, job()!!.requestId) }
        online.media.run()
        transport.during = {}
        online.media.run()
        assertEquals(2, transport.uploads.size)
        assertEquals(2, done())
        assertEquals(MediaQueue.PAUSED, job()!!.note)
        assertEquals("opening words\nwe will meet on tuesday\nat noon\nmiddle words", repository.transcript(item.id, 0))

        assertTrue(online.media.retry(item.id, job()!!.requestId))
        transport.mediaReplies += part(5 to "closing words")
        online.media.run()
        assertEquals(3, transport.uploads.size)
        assertNull(job())
        val lines = repository.knowledge.segments(item.id)
        assertEquals(listOf(0L, 598_000L, 600_000L, 698_000L, 1_203_000L), lines.map { it.startMs })
        assertTrue(lines.none { it.source.endsWith(MediaQueue.UNFINISHED_SOURCE) })
        val used = repository.online.usage(Budget.day(time), ProviderId.GROQ.name)!!
        assertEquals(3, used.requests)
        assertEquals(preview.billedSeconds, used.audioSeconds)
    }

    @Test
    fun aRecordingThatCannotBeCutIsRefused() = test {
        settings.provider = ProviderId.CLOUDFLARE
        val item = repository.media(wav(320), Kind.AUDIO, "audio/wav")
        val refused = runCatching { online.media.preview(item.id, Selection(0, Part.AUDIO)) }.exceptionOrNull()
        assertTrue(refused is MediaProblem && "sent in parts" in refused.message!!)
    }
}
