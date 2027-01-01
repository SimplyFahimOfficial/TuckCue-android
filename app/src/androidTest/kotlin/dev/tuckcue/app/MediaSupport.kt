package dev.tuckcue.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.defaultPrivacy
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A silent 16 kHz mono recording of [seconds], as a WAV file. */
fun wav(seconds: Int): ByteArray {
    val data = seconds * 32_000
    return ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()).putInt(36 + data).put("WAVEfmt ".toByteArray())
        putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
        put("data".toByteArray()).putInt(data)
    }.array()
}

fun words(vararg lines: String, width: Int = 1080, height: Int = 600): Bitmap {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 56f; color = Color.BLACK }
    Canvas(bitmap).apply {
        drawColor(Color.WHITE)
        lines.forEachIndexed { i, line -> drawText(line, 40f, 120f + i * 300f, paint) }
    }
    return bitmap
}

fun Bitmap.png(): ByteArray = ByteArrayOutputStream().also { compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

/** [picture] held still for [seconds] as H.264 in MP4. Its sides must be multiples of 16. */
fun video(picture: Bitmap, seconds: Int): ByteArray {
    val width = picture.width
    val height = picture.height
    val pixels = IntArray(width * height).also { picture.getPixels(it, 0, width, 0, 0, width, height) }
    val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        setInteger(MediaFormat.KEY_BIT_RATE, 2_000_000)
        setInteger(MediaFormat.KEY_FRAME_RATE, 10)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
    }
    val out = File.createTempFile("synthetic", ".mp4", targetContext.cacheDir)
    val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    codec.start()
    val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    var track = -1
    var frame = 0
    var ended = false
    val info = MediaCodec.BufferInfo()
    while (true) {
        if (!ended) {
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val time = frame * 100_000L
                if (frame == seconds * 10) {
                    codec.queueInputBuffer(index, 0, 0, time, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    ended = true
                } else {
                    val (luma, u, v) = codec.getInputImage(index)!!.planes
                    for (y in 0 until height) for (x in 0 until width) {
                        val green = pixels[y * width + x] shr 8 and 0xff
                        luma.buffer.put(y * luma.rowStride + x * luma.pixelStride, (16 + green * 219 / 255).toByte())
                    }
                    for (plane in listOf(u, v)) for (y in 0 until height / 2) for (x in 0 until width / 2) {
                        plane.buffer.put(y * plane.rowStride + x * plane.pixelStride, 128.toByte())
                    }
                    codec.queueInputBuffer(index, 0, width * height * 3 / 2, time, 0)
                    frame++
                }
            }
        }
        val index = codec.dequeueOutputBuffer(info, 10_000)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            track = muxer.addTrack(codec.outputFormat)
            muxer.start()
        } else if (index >= 0) {
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                muxer.writeSampleData(track, codec.getOutputBuffer(index)!!, info)
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
    }
    codec.stop()
    codec.release()
    muxer.stop()
    muxer.release()
    return out.readBytes().also { out.delete() }
}

/** Saves [bytes] as an item the way a finished capture leaves it. */
suspend fun Repository.media(
    bytes: ByteArray, kind: Kind, mime: String, title: String = "Synthetic $kind", privacy: Privacy = defaultPrivacy(kind),
): Item {
    val file = attachments.write(bytes.inputStream())
    return insert(
        Item(
            kind = kind, title = title, attachment = file.name, sizeBytes = file.size, sha256 = file.sha256, mime = mime,
            privacy = privacy, analyzedRevision = 1, extractorVersion = 1, createdAt = 1,
        ),
    )
}
