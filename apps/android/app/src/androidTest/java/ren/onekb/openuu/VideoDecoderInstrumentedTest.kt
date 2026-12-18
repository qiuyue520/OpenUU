package ren.onekb.openuu

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Exercises a real MediaCodec and an EGL consumer with one IDR followed by P-frames. */
@RunWith(AndroidJUnit4::class)
class VideoDecoderInstrumentedTest {
    @Test
    fun decodesAndPresentsTheWholePFrameSequence() {
        val encoded = encodeAnnexB(640, 360, 55)
        val keyframes = encoded.count { (it.flags and KEY_FRAME) != 0 }
        assumeTrue("Encoder did not emit a keyframe", keyframes > 0)
        assertTrue("Expected a single initial keyframe, got $keyframes", keyframes == 1)

        val consumer = EglConsumer()
        val firstFrame = CountDownLatch(1)
        val telemetry = CopyOnWriteArrayList<VideoTelemetry>()
        val keyRequests = AtomicInteger()
        val decoder = VideoDecoderSurface(
            isPopover = false,
            onTelemetry = { telemetry.add(it) },
            onRequestKeyframe = { keyRequests.incrementAndGet() },
            onFirstFrameRendered = { firstFrame.countDown() }
        )
        try {
            decoder.attachSurface(consumer.surface)
            for ((index, packet) in encoded.withIndex()) {
                decoder.submitFrame(
                    codecType = 1,
                    flags = packet.flags,
                    timestampUs = index * 33_333L,
                    width = 640,
                    height = 360,
                    data = packet.data
                )
                Thread.sleep(30)
            }
            assertTrue("No frame reached the decoder surface", firstFrame.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < deadline &&
                ((telemetry.lastOrNull()?.decodedFrames ?: 0L) < 20L ||
                    (telemetry.lastOrNull()?.bitrateMbps ?: 0.0) <= 0.0)) {
                Thread.sleep(40)
            }
            val last = telemetry.lastOrNull()
            assertTrue(
                "Decoder stalled after the first keyframe: $last, requests=${keyRequests.get()}",
                (last?.decodedFrames ?: 0L) >= 20L
            )
            assertTrue("Decoder reported no bitrate: $last", (last?.bitrateMbps ?: 0.0) > 0.0)
            assertTrue("Surface consumer received ${consumer.presented.get()} frames",
                consumer.presented.get() >= 20)
            assertTrue("Unexpected decoder reset requests: ${keyRequests.get()}", keyRequests.get() <= 1)
        } finally {
            decoder.release()
            consumer.close()
        }
    }

    private data class Packet(val data: ByteArray, val flags: Int)

    private fun encodeAnnexB(width: Int, height: Int, count: Int): List<Packet> {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
            it.isEncoder && !it.isAlias && it.supportedTypes.any { type -> type.equals(mime, true) } &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || it.isSoftwareOnly)
        }
        assumeTrue("No software H.264 encoder available", info != null)
        val codec = MediaCodec.createByCodecName(info!!.name)
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 900_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val result = mutableListOf<Packet>()
        val bufferInfo = MediaCodec.BufferInfo()
        try {
            var frame = 0
            var eosSent = false
            var idleSpins = 0
            while (true) {
                var progressed = false
                val inputIndex = codec.dequeueInputBuffer(20_000)
                if (inputIndex >= 0) {
                    progressed = true
                    if (frame < count) {
                        paintFrame(codec.getInputImage(inputIndex), frame)
                        codec.queueInputBuffer(inputIndex, 0, width * height * 3 / 2,
                            frame * 33_333L, 0)
                        frame++
                    } else if (!eosSent) {
                        codec.queueInputBuffer(inputIndex, 0, 0, frame * 33_333L,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosSent = true
                    }
                }
                val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 20_000)
                if (outputIndex >= 0) {
                    progressed = true
                    val source = codec.getOutputBuffer(outputIndex)
                    val bytes = ByteArray(bufferInfo.size)
                    if (source != null && bufferInfo.size > 0) {
                        source.position(bufferInfo.offset)
                        source.limit(bufferInfo.offset + bufferInfo.size)
                        source.get(bytes)
                    }
                    val flags = bufferInfo.flags
                    codec.releaseOutputBuffer(outputIndex, false)
                    if (bytes.isNotEmpty()) result.add(Packet(annexB(bytes), flags))
                    if ((flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
                idleSpins = if (progressed) 0 else idleSpins + 1
                assertTrue("Encoder made no progress", idleSpins < 500)
            }
        } finally {
            codec.stop()
            codec.release()
        }
        return result.filter { it.data.isNotEmpty() }
    }

    private fun paintFrame(image: android.media.Image?, frame: Int) {
        checkNotNull(image) { "Software encoder did not expose an input image" }
        val planes = image.planes
        val luma = planes[0]
        val buffer = luma.buffer
        for (y in 0 until image.height) {
            for (x in 0 until image.width) {
                val checker = (x / 32 + y / 32 + frame / 2) and 1
                buffer.put(y * luma.rowStride + x * luma.pixelStride,
                    (if (checker == 0) 36 else 218).toByte())
            }
        }
        for (index in 1 until planes.size) {
            val chroma = planes[index].buffer
            for (position in 0 until chroma.limit()) chroma.put(position, 128.toByte())
        }
    }

    private fun annexB(data: ByteArray): ByteArray {
        fun startAt(offset: Int): Int = when {
            offset + 4 <= data.size && data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() &&
                data[offset + 2] == 0.toByte() && data[offset + 3] == 1.toByte() -> 4
            offset + 3 <= data.size && data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() &&
                data[offset + 2] == 1.toByte() -> 3
            else -> 0
        }
        if (startAt(0) > 0) return data
        val out = ByteArrayOutputStream()
        var offset = 0
        while (offset + 4 <= data.size) {
            val length = ((data[offset].toInt() and 0xFF) shl 24) or
                ((data[offset + 1].toInt() and 0xFF) shl 16) or
                ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)
            if (length <= 0 || offset + 4 + length > data.size) return data
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(data, offset + 4, length)
            offset += 4 + length
        }
        return out.toByteArray()
    }

    /** Keeps a SurfaceTexture attached to a real EGL context and releases every decoded buffer. */
    private class EglConsumer : AutoCloseable {
        val presented = AtomicInteger()
        private val failure = AtomicReference<Throwable?>()
        private val thread = HandlerThread("OpenUUDecoderTestGl").apply { start() }
        private val handler = Handler(thread.looper)
        private val closed = CountDownLatch(1)
        private val ready = CountDownLatch(1)
        private lateinit var display: android.opengl.EGLDisplay
        private lateinit var context: android.opengl.EGLContext
        private lateinit var eglSurface: android.opengl.EGLSurface
        private lateinit var texture: SurfaceTexture
        lateinit var surface: Surface
        init {
            handler.post {
                try {
                    display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                    check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 1)) {
                        "eglInitialize failed"
                    }
                    val attributes = intArrayOf(
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_NONE
                    )
                    val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
                    val configCount = IntArray(1)
                    check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, configCount, 0) &&
                        configCount[0] > 0) { "No EGL config" }
                    val config = configs[0]
                    context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                        intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
                    eglSurface = EGL14.eglCreatePbufferSurface(display, config,
                        intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
                    check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context))
                    val textures = IntArray(1)
                    GLES20.glGenTextures(1, textures, 0)
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0])
                    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                    texture = SurfaceTexture(textures[0])
                    texture.setOnFrameAvailableListener({ source ->
                        try {
                            source.updateTexImage()
                            presented.incrementAndGet()
                        } catch (error: Throwable) {
                            failure.compareAndSet(null, error)
                        }
                    }, handler)
                    surface = Surface(texture)
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    ready.countDown()
                }
            }
            ready.await(10, TimeUnit.SECONDS)
            failure.get()?.let { throw AssertionError("EGL setup failed", it) }
        }

        override fun close() {
            handler.post {
                try {
                    surface.release()
                    texture.release()
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT)
                    EGL14.eglDestroySurface(display, eglSurface)
                    EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                } finally {
                    thread.quitSafely()
                    closed.countDown()
                }
            }
            if (!closed.await(5, TimeUnit.SECONDS)) thread.quit()
            failure.get()?.let { throw AssertionError("EGL consumer failed", it) }
        }
    }

    private companion object {
        const val KEY_FRAME = MediaCodec.BUFFER_FLAG_KEY_FRAME
    }
}
