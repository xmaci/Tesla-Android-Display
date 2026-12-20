package com.xmaci.tesladroid.car

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.opengl.EGL14 as E
import android.opengl.EGLExt
import android.opengl.GLES20 as G
import android.opengl.GLUtils
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import java.io.DataOutputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Latest-frame, single viewer. A failed codec, resize or stalled reader ends the response.
 * Browser owns negotiation and MJPEG fallback. No frame queue or audio data here. */
class ModernVideo(private val hub: FrameHub) {
    private val current = AtomicReference<Socket?>()
    private val encoderLock = java.util.concurrent.locks.ReentrantLock()
    private fun now() = SystemClock.elapsedRealtime()
    private fun close(s: Socket) { try { s.close() } catch (_: Exception) {} }

    fun serve(sock: Socket, out: OutputStream, hevc: Boolean, active: () -> Boolean) {
        if (!active()) { close(sock); return }
        val last = AtomicLong(now())
        try {
            current.getAndSet(sock)?.let { close(it) }
            if (!encoderLock.tryLock(1200, java.util.concurrent.TimeUnit.MILLISECONDS)) return
            try {
                fun alive() = current.get() === sock && !sock.isClosed && active()
                if (!alive()) return
                sock.sendBufferSize = 64 * 1024
                last.set(now())
                Thread({
                    while (alive() && now() - last.get() < 4500) SystemClock.sleep(250)
                    close(sock)
                }, "td-video-guard").apply { isDaemon = true; start() }
                while (alive() && (hub.w < 2 || hub.h < 2)) SystemClock.sleep(25)
                if (!alive()) return
                val w = hub.w
                val h = hub.h
                require(w in 2..1600 && h in 2..1600 && w % 2 == 0 && h % 2 == 0)
                val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
                val fmt = MediaFormat.createVideoFormat(mime, w, h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, if (hevc) 4_000_000 else 6_000_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_PROFILE, if (hevc) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                        else MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                    if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
                val codec = MediaCodec.createEncoderByType(mime)
                try {
                    codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    val surface = codec.createInputSurface()
                    try {
                        codec.start()
                        val painter = Painter()
                        try {
                            painter.init(surface)
                            if (!alive()) return
                            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
                            stream(codec, painter, w, h, DataOutputStream(out), last, ::alive)
                        } finally { painter.release() }
                    } finally { surface.release() }
                } finally { codec.release() }
            } finally { encoderLock.unlock() }
        } catch (_: Exception) {
            // Codec unavailable, disconnected or interrupted. Client falls back on EOF.
        } finally {
            current.compareAndSet(sock, null)
            close(sock)
        }
    }

    private fun stream(codec: MediaCodec, painter: Painter, w: Int, h: Int, out: DataOutputStream,
                       last: AtomicLong, alive: () -> Boolean) {
        var seq = -1L
        val start = now()
        var next = start
        var forceAt = start
        var csd = ByteArray(0)
        var started = false
        val info = MediaCodec.BufferInfo()
        while (alive()) {
            val t = now()
            if (t >= next) {
                val fresh = hub.take(seq, t >= forceAt, 8)
                if (fresh != null) {
                    val (bmp, number) = fresh
                    try {
                        if (bmp.width != w || bmp.height != h) return
                        if (t >= forceAt && seq >= 0) codec.setParameters(android.os.Bundle().apply {
                            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                        })
                        painter.draw(bmp, (t - start) * 1_000_000L)
                    } finally { bmp.recycle() }
                    seq = number
                    next = t + 34
                    forceAt = t + 500
                }
            }
            val idx = codec.dequeueOutputBuffer(info, 8000)
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val fmt = codec.outputFormat
                csd = ByteArray(0)
                for (i in 0..2) {
                    val data = fmt.getByteBuffer("csd-$i")?.duplicate() ?: continue
                    require(data.remaining() <= 65536)
                    csd += ByteArray(data.remaining()).also { data.get(it) }
                }
            }
            if (idx < 0) continue
            val bytes = try {
                if (info.size <= 0) continue
                require(info.size <= 4194304)
                val b = codec.getOutputBuffer(idx) ?: return
                b.position(info.offset)
                b.limit(info.offset + info.size)
                ByteArray(info.size).also { b.get(it) }
            } finally { codec.releaseOutputBuffer(idx, false) }
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                if (csd.isEmpty()) csd = bytes
                continue
            }
            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            if (!started && !key) continue
            val length = bytes.size + if (key) csd.size else 0
            require(length <= 4194304 && bytes.size >= 4 && bytes[0].toInt() == 0 && bytes[1].toInt() == 0 &&
                (bytes[2].toInt() == 1 || (bytes[2].toInt() == 0 && bytes[3].toInt() == 1)))
            if (!alive()) return
            out.writeInt(length)
            out.writeInt((info.presentationTimeUs / 1000L).toInt())
            out.writeByte(if (key) 1 else 0)
            if (key) out.write(csd)
            out.write(bytes)
            out.flush()
            last.set(now())
            started = true
        }
    }

    /** EGL is required: MediaCodec input surfaces do not support software lockCanvas. */
    private class Painter {
        private val d = E.eglGetDisplay(E.EGL_DEFAULT_DISPLAY)
        private var ctx = E.EGL_NO_CONTEXT
        private var win = E.EGL_NO_SURFACE
        fun init(s: Surface) {
            val version = IntArray(2)
            check(E.eglInitialize(d, version, 0, version, 1))
            val attrs = intArrayOf(E.EGL_RED_SIZE, 8, E.EGL_GREEN_SIZE, 8, E.EGL_BLUE_SIZE, 8,
                E.EGL_SURFACE_TYPE, E.EGL_WINDOW_BIT, E.EGL_RENDERABLE_TYPE, E.EGL_OPENGL_ES2_BIT,
                0x3142, 1, E.EGL_NONE) // EGL_RECORDABLE_ANDROID
            val cfg = arrayOfNulls<android.opengl.EGLConfig>(1)
            check(E.eglChooseConfig(d, attrs, 0, cfg, 0, 1, IntArray(1), 0))
            val c = requireNotNull(cfg[0])
            ctx = E.eglCreateContext(d, c, E.EGL_NO_CONTEXT, intArrayOf(E.EGL_CONTEXT_CLIENT_VERSION, 2, E.EGL_NONE), 0)
            win = E.eglCreateWindowSurface(d, c, s, intArrayOf(E.EGL_NONE), 0)
            check(E.eglMakeCurrent(d, win, win, ctx))
            val prog = G.glCreateProgram()
            fun attach(kind: Int, src: String) {
                val shader = G.glCreateShader(kind)
                G.glShaderSource(shader, src)
                G.glCompileShader(shader)
                G.glAttachShader(prog, shader)
                G.glDeleteShader(shader)
            }
            attach(G.GL_VERTEX_SHADER, "attribute vec2 p; varying vec2 uv; void main(){gl_Position=vec4(p,0.,1.);uv=vec2(p.x,-p.y)*0.5+0.5;}")
            attach(G.GL_FRAGMENT_SHADER, "precision mediump float; varying vec2 uv; uniform sampler2D tex; void main(){gl_FragColor=texture2D(tex,uv);}")
            G.glBindAttribLocation(prog, 0, "p")
            G.glLinkProgram(prog)
            G.glUseProgram(prog)
            val points = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
            points.put(floatArrayOf(-1f,-1f,1f,-1f,-1f,1f,1f,1f))
            points.position(0)
            val buffer = IntArray(1)
            G.glGenBuffers(1, buffer, 0)
            G.glBindBuffer(G.GL_ARRAY_BUFFER, buffer[0])
            G.glBufferData(G.GL_ARRAY_BUFFER, 32, points, G.GL_STATIC_DRAW)
            G.glEnableVertexAttribArray(0)
            G.glVertexAttribPointer(0, 2, G.GL_FLOAT, false, 0, 0)
            G.glGenTextures(1, buffer, 0)
            G.glBindTexture(G.GL_TEXTURE_2D, buffer[0])
            for (param in listOf(G.GL_TEXTURE_MIN_FILTER, G.GL_TEXTURE_MAG_FILTER))
                G.glTexParameteri(G.GL_TEXTURE_2D, param, G.GL_LINEAR)
            for (param in listOf(G.GL_TEXTURE_WRAP_S, G.GL_TEXTURE_WRAP_T))
                G.glTexParameteri(G.GL_TEXTURE_2D, param, G.GL_CLAMP_TO_EDGE)
            check(G.glGetError() == G.GL_NO_ERROR)
        }
        fun draw(bitmap: Bitmap, ns: Long) {
            G.glViewport(0, 0, bitmap.width, bitmap.height)
            GLUtils.texImage2D(G.GL_TEXTURE_2D, 0, bitmap, 0)
            G.glDrawArrays(G.GL_TRIANGLE_STRIP, 0, 4)
            check(G.glGetError() == G.GL_NO_ERROR)
            check(EGLExt.eglPresentationTimeANDROID(d, win, ns))
            check(E.eglSwapBuffers(d, win))
        }
        fun release() {
            E.eglMakeCurrent(d, E.EGL_NO_SURFACE, E.EGL_NO_SURFACE, E.EGL_NO_CONTEXT)
            if (win != E.EGL_NO_SURFACE) E.eglDestroySurface(d, win)
            if (ctx != E.EGL_NO_CONTEXT) E.eglDestroyContext(d, ctx)
            E.eglReleaseThread()
            E.eglTerminate(d)
        }
    }
}
