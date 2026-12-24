/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.crimera.legacydownloader;

import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Converts a local SDR video track to AVC using the platform codecs. The decoder's
 * output is drawn into the encoder's input surface, one frame at a time, with the
 * original presentation timestamp. Audio is handled separately by MediaDownloader.
 */
final class H264Transcoder {
    private static final String AVC = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final long CODEC_WAIT_US = 10_000;
    private static final long STALL_MS = 30_000;

    private H264Transcoder() {}

    static boolean needsConversion(File input) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(input.getAbsolutePath());
            return !AVC.equals(extractor.getTrackFormat(videoTrack(extractor)).getString(MediaFormat.KEY_MIME));
        } finally {
            extractor.release();
        }
    }

    static void transcode(File input, File output) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        Surface encoderSurface = null;
        FrameBridge bridge = new FrameBridge();
        try {
            extractor.setDataSource(input.getAbsolutePath());
            int track = videoTrack(extractor);
            MediaFormat source = extractor.getTrackFormat(track);
            String mime = source.getString(MediaFormat.KEY_MIME);
            if (mime == null) throw new IOException("Missing video codec");
            if (isHdr(source)) throw new IOException("HDR to SDR conversion is not supported");
            extractor.selectTrack(track);

            int width = source.getInteger(MediaFormat.KEY_WIDTH);
            int height = source.getInteger(MediaFormat.KEY_HEIGHT);
            int rotation = integer(source, MediaFormat.KEY_ROTATION, 0);
            int fps = Math.max(1, Math.min(120, integer(source, MediaFormat.KEY_FRAME_RATE, 30)));
            if (width <= 0 || height <= 0 || (width & 1) != 0 || (height & 1) != 0) {
                throw new IOException("Unsupported AVC frame dimensions");
            }
            // Keep the coded dimensions and write rotation to the MP4 instead of
            // letting the decoder rotate the surface and then rotating it again.
            source.setInteger(MediaFormat.KEY_ROTATION, 0);
            if (Build.VERSION.SDK_INT >= 29) source.setInteger("allow-frame-drop", 0);
            MediaFormat target = MediaFormat.createVideoFormat(AVC, width, height);
            target.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            target.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            target.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            target.setInteger(MediaFormat.KEY_BIT_RATE,
                    (int) Math.max(1_000_000L, Math.min(24_000_000L, (long) width * height * fps / 5)));
            if (Build.VERSION.SDK_INT >= 29) target.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
            copyColor(source, target, MediaFormat.KEY_COLOR_STANDARD);
            copyColor(source, target, MediaFormat.KEY_COLOR_RANGE);
            copyColor(source, target, MediaFormat.KEY_COLOR_TRANSFER);

            encoder = MediaCodec.createEncoderByType(AVC);
            encoder.configure(target, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoderSurface = encoder.createInputSurface();
            bridge.initialize(encoderSurface, width, height);
            encoder.start();

            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(source, bridge.decoderSurface, null, 0);
            decoder.start();

            muxer = new MediaMuxer(output.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotation == 90 || rotation == 180 || rotation == 270) muxer.setOrientationHint(rotation);
            pump(extractor, decoder, encoder, bridge, muxer);
            muxer.stop();
        } finally {
            // Release every resource even when a hardware codec fails during setup.
            releaseCodec(decoder);
            try { bridge.close(); } catch (RuntimeException ignored) {}
            releaseCodec(encoder);
            if (encoderSurface != null) encoderSurface.release();
            if (muxer != null) {
                try { muxer.release(); } catch (RuntimeException ignored) {}
            }
            extractor.release();
        }
    }

    private static int videoTrack(MediaExtractor extractor) throws IOException {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) return i;
        }
        throw new IOException("No video track found");
    }

    private static int integer(MediaFormat format, String key, int fallback) {
        try { return format.getInteger(key); } catch (RuntimeException ignored) { return fallback; }
    }

    private static boolean isHdr(MediaFormat source) {
        int transfer = integer(source, MediaFormat.KEY_COLOR_TRANSFER, -1);
        return transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG;
    }

    private static void copyColor(MediaFormat from, MediaFormat to, String key) {
        int value = integer(from, key, -1);
        if (value > 0) to.setInteger(key, value);
    }

    private static void releaseCodec(MediaCodec codec) {
        if (codec == null) return;
        try { codec.stop(); } catch (RuntimeException ignored) {}
        try { codec.release(); } catch (RuntimeException ignored) {}
    }

    private static void pump(MediaExtractor extractor, MediaCodec decoder, MediaCodec encoder,
                             FrameBridge bridge, MediaMuxer muxer) throws Exception {
        MediaCodec.BufferInfo decoded = new MediaCodec.BufferInfo();
        MediaCodec.BufferInfo encoded = new MediaCodec.BufferInfo();
        boolean inputEnd = false;
        boolean decoderEnd = false;
        boolean encoderEnd = false;
        int outputTrack = -1;
        long rendered = 0;
        long written = 0;
        long lastProgress = SystemClock.elapsedRealtime();
        long lastPts = -1;
        while (!encoderEnd) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Video conversion interrupted");
            boolean progress = false;
            // Drain the encoder before feeding another frame, so its input surface
            // never accumulates frames while the muxer waits for output.
            int out;
            while ((out = encoder.dequeueOutputBuffer(encoded, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (outputTrack != -1) throw new IOException("Encoder format changed twice");
                    MediaFormat format = encoder.getOutputFormat();
                    if (!AVC.equals(format.getString(MediaFormat.KEY_MIME))) throw new IOException("Encoder did not produce AVC");
                    outputTrack = muxer.addTrack(format);
                    muxer.start();
                    progress = true;
                } else if (out >= 0) {
                    try {
                        if (encoded.size > 0 && (encoded.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            if (outputTrack < 0) throw new IOException("Encoder output before format");
                            ByteBuffer bytes = encoder.getOutputBuffer(out);
                            if (bytes == null) throw new IOException("Missing encoder output");
                            bytes.position(encoded.offset);
                            bytes.limit(encoded.offset + encoded.size);
                            muxer.writeSampleData(outputTrack, bytes, encoded);
                            written++;
                        }
                        encoderEnd = (encoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        progress = true;
                    } finally {
                        encoder.releaseOutputBuffer(out, false);
                    }
                    if (encoderEnd) break;
                }
            }
            if (encoderEnd) break;

            if (!inputEnd) {
                int in = decoder.dequeueInputBuffer(0);
                if (in >= 0) {
                    ByteBuffer bytes = decoder.getInputBuffer(in);
                    if (bytes == null) throw new IOException("Missing decoder input");
                    bytes.clear();
                    int size = extractor.readSampleData(bytes, 0);
                    if (size < 0) {
                        decoder.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputEnd = true;
                    } else {
                        long pts = extractor.getSampleTime();
                        if ((extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
                            throw new IOException("Encrypted video is not supported");
                        }
                        decoder.queueInputBuffer(in, 0, size, pts, 0);
                        extractor.advance();
                    }
                    progress = true;
                }
            }

            if (!decoderEnd) {
                int index = decoder.dequeueOutputBuffer(decoded, CODEC_WAIT_US);
                if (index >= 0) {
                    boolean render = decoded.size > 0 && (decoded.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0;
                    decoder.releaseOutputBuffer(index, render);
                    if (render) {
                        long pts = decoded.presentationTimeUs;
                        if (pts < 0 || pts <= lastPts) throw new IOException("Non-increasing decoded timestamps");
                        bridge.drawFrame(pts);
                        lastPts = pts;
                        rendered++;
                    }
                    if ((decoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        decoderEnd = true;
                        encoder.signalEndOfInputStream();
                    }
                    progress = true;
                } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (isHdr(decoder.getOutputFormat())) throw new IOException("HDR decoder output is not supported");
                    progress = true;
                }
            } else if (!progress) {
                Thread.sleep(5);
            }

            if (progress) lastProgress = SystemClock.elapsedRealtime();
            else if (SystemClock.elapsedRealtime() - lastProgress > STALL_MS) throw new IOException("Video codec stalled");
        }
        if (!decoderEnd || rendered == 0 || written != rendered) {
            throw new IOException("Incomplete H.264 conversion");
        }
    }

    /** Owns an EGL context on the downloader worker thread and a frame callback thread. */
    private static final class FrameBridge {
        private static final int EGL_RECORDABLE_ANDROID = 0x3142;
        private static final String VERTEX = "attribute vec4 aPosition; attribute vec4 aTexCoord;"
                + "uniform mat4 uTransform; varying vec2 vTexCoord;"
                + "void main(){gl_Position=aPosition;vTexCoord=(uTransform*aTexCoord).xy;}";
        private static final String FRAGMENT = "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float; varying vec2 vTexCoord; uniform samplerExternalOES uTexture;"
                + "void main(){gl_FragColor=texture2D(uTexture,vTexCoord);}";
        private final FloatBuffer vertices = floatBuffer(new float[]{
                -1, -1, 0, 0, 1, -1, 1, 0, -1, 1, 0, 1, 1, 1, 1, 1
        });
        private final float[] matrix = new float[16];
        private final Semaphore frames = new Semaphore(0);
        private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        private EGLContext context = EGL14.EGL_NO_CONTEXT;
        private EGLSurface surface = EGL14.EGL_NO_SURFACE;
        private HandlerThread callbacks;
        private SurfaceTexture texture;
        private Surface decoderSurface;
        private int program;
        private int textureId;
        private int width;
        private int height;

        void initialize(Surface encoderSurface, int width, int height) throws IOException {
            this.width = width;
            this.height = height;
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            require(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, new int[2], 0, new int[2], 0), "EGL initialization");
            int[] attributes = {
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            require(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0, "EGL config");
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            require(context != EGL14.EGL_NO_CONTEXT, "EGL context");
            surface = EGL14.eglCreateWindowSurface(display, configs[0], encoderSurface,
                    new int[]{EGL14.EGL_NONE}, 0);
            require(surface != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, surface, surface, context), "EGL surface");

            int vertex = shader(GLES20.GL_VERTEX_SHADER, VERTEX);
            int fragment = shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT);
            program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, vertex);
            GLES20.glAttachShader(program, fragment);
            GLES20.glLinkProgram(program);
            int[] status = new int[1];
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
            GLES20.glDeleteShader(vertex);
            GLES20.glDeleteShader(fragment);
            require(status[0] == GLES20.GL_TRUE, "GL program link");
            int[] names = new int[1];
            GLES20.glGenTextures(1, names, 0);
            textureId = names[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            texture = new SurfaceTexture(textureId);
            texture.setDefaultBufferSize(width, height);
            callbacks = new HandlerThread("piko-h264-frames");
            callbacks.start();
            texture.setOnFrameAvailableListener(ignored -> frames.release(), new Handler(callbacks.getLooper()));
            decoderSurface = new Surface(texture);
        }

        void drawFrame(long ptsUs) throws Exception {
            if (!frames.tryAcquire(5, TimeUnit.SECONDS)) throw new IOException("Decoder frame timed out");
            texture.updateTexImage();
            texture.getTransformMatrix(matrix);
            GLES20.glViewport(0, 0, width, height);
            GLES20.glUseProgram(program);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTexture"), 0);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTransform"), 1, false, matrix, 0);
            int position = GLES20.glGetAttribLocation(program, "aPosition");
            int uv = GLES20.glGetAttribLocation(program, "aTexCoord");
            vertices.position(0);
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 16, vertices);
            GLES20.glEnableVertexAttribArray(position);
            vertices.position(2);
            GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 16, vertices);
            GLES20.glEnableVertexAttribArray(uv);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            require(GLES20.glGetError() == GLES20.GL_NO_ERROR, "GL frame draw");
            require(EGLExt.eglPresentationTimeANDROID(display, surface, ptsUs * 1000L), "EGL timestamp");
            require(EGL14.eglSwapBuffers(display, surface), "EGL frame submission");
        }

        void close() {
            if (decoderSurface != null) decoderSurface.release();
            if (texture != null) {
                texture.setOnFrameAvailableListener(null);
                texture.release();
            }
            if (callbacks != null) callbacks.quitSafely();
            if (display != EGL14.EGL_NO_DISPLAY) {
                if (context != EGL14.EGL_NO_CONTEXT && surface != EGL14.EGL_NO_SURFACE) {
                    if (program != 0) GLES20.glDeleteProgram(program);
                    if (textureId != 0) GLES20.glDeleteTextures(1, new int[]{textureId}, 0);
                }
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface);
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
                EGL14.eglReleaseThread();
                EGL14.eglTerminate(display);
            }
        }

        private static int shader(int type, String source) throws IOException {
            int shader = GLES20.glCreateShader(type);
            GLES20.glShaderSource(shader, source);
            GLES20.glCompileShader(shader);
            int[] status = new int[1];
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
            if (status[0] != GLES20.GL_TRUE) {
                String log = GLES20.glGetShaderInfoLog(shader);
                GLES20.glDeleteShader(shader);
                throw new IOException("GL shader: " + log);
            }
            return shader;
        }

        private static FloatBuffer floatBuffer(float[] data) {
            FloatBuffer buffer = ByteBuffer.allocateDirect(data.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
            buffer.put(data).position(0);
            return buffer;
        }

        private static void require(boolean condition, String operation) throws IOException {
            if (!condition) throw new IOException(operation + " failed");
        }
    }
}
