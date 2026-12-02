/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Process;
import android.os.SystemClock;

import org.telegram.messenger.FileLog;
import org.telegram.messenger.SharedConfig;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Calendar;

/**
 * Draws the fragment shader of a theme, written as on Shadertoy: void mainImage(out vec4, in vec2). The
 * shader gets the size, the time, up to four pictures of the theme and two numbers about the chat (how
 * far it is scrolled, how long ago a message came). It gives back colors and nothing else.
 */
final class SpiderShader {

    private static final String HEAD = "#version 300 es\n"
            + "precision highp float;\nprecision highp int;\nprecision highp sampler2D;\n"
            + "uniform vec3 iResolution;\nuniform float iTime;\nuniform float iTimeDelta;\nuniform float iFrameRate;\nuniform int iFrame;\n"
            + "uniform vec4 iMouse;\nuniform vec4 iDate;\nuniform vec3 iChannelResolution[4];\n"
            + "uniform sampler2D iChannel0;\nuniform sampler2D iChannel1;\nuniform sampler2D iChannel2;\nuniform sampler2D iChannel3;\n"
            + "uniform float iScroll;\nuniform vec2 iMessage;\nuniform float iDim;\n"
            + "out vec4 spider_out;\n"
            + "#line 1\n";
    private static final String TAIL = "\nvoid main() {\n    vec4 c = vec4(0.0);\n    mainImage(c, gl_FragCoord.xy);\n"
            + "    spider_out = vec4(clamp(c.rgb, 0.0, 1.0) * (1.0 - iDim), 1.0);\n}\n";
    private static final String VERTEX = "#version 300 es\nin vec2 p;\nvoid main() { gl_Position = vec4(p, 0.0, 1.0); }\n";

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface surface = EGL14.EGL_NO_SURFACE;
    private EGLConfig config;
    private int program;
    private final int[] textures = new int[4];
    private final float[] channelSizes = new float[12];
    /** The driver reads the corners from here at every frame. */
    private FloatBuffer corners;
    private static final String[] UNIFORMS = {"iResolution", "iTime", "iTimeDelta", "iFrameRate", "iFrame", "iMouse", "iDate", "iChannelResolution", "iScroll", "iMessage", "iDim"};
    private final int[] places = new int[UNIFORMS.length];
    private int frame;
    private float lastTime;

    private SpiderShader() {
    }

    private static boolean isWeakPhone() {
        return SharedConfig.getDevicePerformanceClass() == SharedConfig.PERFORMANCE_CLASS_LOW;
    }

    // ---- EGL --------------------------------------------------------------------------------------

    private void open(SurfaceTexture window, int width, int height) throws Exception {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw new Exception("EGL не запустился");
        }
        int[] attributes = {
                EGL14.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT
                EGL14.EGL_SURFACE_TYPE, window == null ? EGL14.EGL_PBUFFER_BIT : EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] found = new int[1];
        if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, found, 0) || found[0] == 0) {
            throw new Exception("На этом телефоне нет OpenGL ES 3");
        }
        config = configs[0];
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
        if (context == null || context == EGL14.EGL_NO_CONTEXT) {
            context = EGL14.EGL_NO_CONTEXT;
            throw new Exception("На этом телефоне нет OpenGL ES 3");
        }
        surface = window == null
                ? EGL14.eglCreatePbufferSurface(display, config, new int[]{EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE}, 0)
                : EGL14.eglCreateWindowSurface(display, config, window, new int[]{EGL14.EGL_NONE}, 0);
        if (surface == null || surface == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, surface, surface, context)) {
            throw new Exception("EGL: " + EGL14.eglGetError());
        }
    }

    private void close() {
        if (display == EGL14.EGL_NO_DISPLAY) {
            return;
        }
        if (program != 0) {
            GLES20.glDeleteProgram(program);
            GLES20.glDeleteTextures(4, textures, 0);
            program = 0;
        }
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        if (surface != null && surface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(display, surface);
        }
        if (context != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglDestroyContext(display, context);
        }
        // The display is shared with the rest of the app: it is not terminated.
        EGL14.eglReleaseThread();
        display = EGL14.EGL_NO_DISPLAY;
    }

    // ---- the program ------------------------------------------------------------------------------

    /** @return what the compiler says, null when all is well */
    private String build(File dir, SpiderThemeFormat.Background b) throws Exception {
        String code = SpiderTheme.read(new File(dir, b.file));
        if (!code.contains("mainImage")) {
            return "нужна функция void mainImage(out vec4 fragColor, in vec2 fragCoord)";
        }
        int vertex = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER);
        GLES20.glShaderSource(vertex, VERTEX);
        GLES20.glCompileShader(vertex);
        int fragment = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER);
        GLES20.glShaderSource(fragment, HEAD + code + TAIL);
        GLES20.glCompileShader(fragment);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(fragment, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(fragment);
            return log == null || log.trim().isEmpty() ? "неизвестная ошибка" : log.trim();
        }
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertex);
        GLES20.glAttachShader(program, fragment);
        GLES20.glBindAttribLocation(program, 0, "p");
        GLES20.glLinkProgram(program);
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(program);
            return log == null || log.trim().isEmpty() ? "неизвестная ошибка" : log.trim();
        }
        GLES20.glUseProgram(program);

        corners = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
        corners.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
        GLES20.glEnableVertexAttribArray(0);
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, corners);

        GLES20.glGenTextures(4, textures, 0);
        for (int i = 0; i < b.channels.size(); i++) {
            Bitmap bitmap = SpiderTheme.decode(new File(dir, b.channels.get(i)), 1024, 1024);
            if (bitmap == null) {
                return "картинка «" + b.channels.get(i) + "» не открывается";
            }
            channelSizes[i * 3] = bitmap.getWidth();
            channelSizes[i * 3 + 1] = bitmap.getHeight();
            channelSizes[i * 3 + 2] = 1;
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[i]);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_REPEAT);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_REPEAT);
            // On Shadertoy a picture stands with its lower edge at zero.
            android.graphics.Matrix flip = new android.graphics.Matrix();
            flip.setScale(1, -1);
            Bitmap flipped = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), flip, false);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, flipped, 0);
            GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D);
            bitmap.recycle();
            flipped.recycle();
            GLES20.glUniform1i(at("iChannel" + i), i);
        }
        findUniforms();
        return null;
    }

    private int at(String name) {
        return GLES20.glGetUniformLocation(program, name);
    }

    /** Asked for once: in every frame it would cost more than setting the values. */
    private void findUniforms() {
        for (int i = 0; i < UNIFORMS.length; i++) {
            places[i] = at(UNIFORMS[i]);
        }
    }

    private void draw(int width, int height, float time, float fps, float scroll, float sinceIn, float sinceOut, float dim) {
        GLES20.glViewport(0, 0, width, height);
        GLES20.glUniform3f(places[0], width, height, 1);
        GLES20.glUniform1f(places[1], time);
        GLES20.glUniform1f(places[2], Math.max(0, time - lastTime));
        GLES20.glUniform1f(places[3], fps);
        GLES20.glUniform1i(places[4], frame++);
        GLES20.glUniform4f(places[5], 0, 0, 0, 0);
        if (places[6] >= 0) {
            setDate(places[6]);
        }
        GLES20.glUniform3fv(places[7], 4, channelSizes, 0);
        GLES20.glUniform1f(places[8], scroll);
        GLES20.glUniform2f(places[9], sinceIn, sinceOut);
        GLES20.glUniform1f(places[10], dim);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        lastTime = time;
    }

    private static void setDate(int place) {
        final Calendar now = Calendar.getInstance();
        GLES20.glUniform4f(place, now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH),
                now.get(Calendar.HOUR_OF_DAY) * 3600 + now.get(Calendar.MINUTE) * 60 + now.get(Calendar.SECOND) + now.get(Calendar.MILLISECOND) / 1000f);
    }

    // ---- one frame at import ----------------------------------------------------------------------

    static final class Poster {
        Bitmap bitmap;
        String error;
        long millis;
    }

    /** Builds the shader and draws one frame of it: the check at import and the picture for the paused chat. */
    static Poster drawPoster(File dir, SpiderThemeFormat.Background b) {
        final Poster result = new Poster();
        final Thread thread = new Thread(() -> {
            final int width = 540, height = 1170;
            final SpiderShader s = new SpiderShader();
            try {
                s.open(null, width, height);
                result.error = s.build(dir, b);
                if (result.error != null) {
                    return;
                }
                s.draw(width, height, b.posterTime, b.fps, 0, 1000, 1000, 0);
                GLES20.glFinish();
                // the first frame also pays for the compiler
                long start = SystemClock.elapsedRealtime();
                s.draw(width, height, b.posterTime, b.fps, 0, 1000, 1000, 0);
                GLES20.glFinish();
                result.millis = SystemClock.elapsedRealtime() - start;
                ByteBuffer pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder());
                GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels);
                Bitmap upside = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                upside.copyPixelsFromBuffer(pixels);
                android.graphics.Matrix flip = new android.graphics.Matrix();
                flip.setScale(1, -1);
                result.bitmap = Bitmap.createBitmap(upside, 0, 0, width, height, flip, false);
            } catch (Throwable e) {
                FileLog.e(e);
                result.error = String.valueOf(e.getMessage());
            } finally {
                s.close();
            }
        }, "spiderPoster");
        thread.start();
        try {
            thread.join(15000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (thread.isAlive()) {
            Poster late = new Poster();
            late.error = "шейдер рисует один кадр дольше 15 секунд";
            return late;
        }
        return result;
    }

    // ---- the moving background --------------------------------------------------------------------

    interface Listener {
        /** Called once from the drawing thread: there is something to see. */
        void onFirstFrame();

        /** Called from the drawing thread, which then ends: the phone cannot draw this. */
        void onFailed(String reason);
    }

    /** Draws into the surface of a TextureView until it is told to stop. */
    static final class Loop extends Thread {
        private final SurfaceTexture window;
        private final SpiderTheme theme;
        private final Listener listener;
        private final Object lock = new Object();
        private int width;
        private int height;
        private float scale;
        private boolean playing = true;
        private boolean stopped;
        private float played;

        volatile float scroll;
        volatile float dim;
        volatile long lastIn;
        volatile long lastOut;

        Loop(SurfaceTexture window, int width, int height, SpiderTheme theme, float played, Listener listener) {
            super("spiderShader");
            this.window = window;
            this.width = width;
            this.height = height;
            this.theme = theme;
            this.played = played;
            this.listener = listener;
            this.scale = theme.manifest.background.scale * (isWeakPhone() ? .7f : 1f);
            this.dim = theme.manifest.background.dim;
        }

        void resize(int width, int height) {
            synchronized (lock) {
                this.width = width;
                this.height = height;
                lock.notifyAll();
            }
        }

        void setPlaying(boolean value) {
            synchronized (lock) {
                playing = value;
                lock.notifyAll();
            }
        }

        float played() {
            synchronized (lock) {
                return played;
            }
        }

        /** Waits for the thread: after this the surface may go away. */
        void finish() {
            synchronized (lock) {
                stopped = true;
                lock.notifyAll();
            }
            try {
                join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void run() {
            final SpiderThemeFormat.Background b = theme.manifest.background;
            final SpiderShader s = new SpiderShader();
            // Messages come first: scrolling must not wait for the background.
            Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT + Process.THREAD_PRIORITY_LESS_FAVORABLE);
            final int fps = isWeakPhone() ? Math.min(b.fps, 20) : b.fps;
            final long period = 1000 / fps;
            try {
                window.setDefaultBufferSize(Math.max(1, Math.round(width * scale)), Math.max(1, Math.round(height * scale)));
                s.open(window, 0, 0);
                String error = s.build(theme.dir, b);
                if (error != null) {
                    throw new Exception(error);
                }
                final int[] real = new int[2];
                int bufferWidth = 0, bufferHeight = 0;
                boolean shown = false;
                long last = SystemClock.elapsedRealtime();
                long spent = 0;
                int measured = 0;
                while (true) {
                    final int w, h;
                    final float time;
                    synchronized (lock) {
                        while (!playing && !stopped && shown) {
                            lock.wait();
                            last = SystemClock.elapsedRealtime();
                        }
                        if (stopped) {
                            return;
                        }
                        w = Math.max(1, Math.round(width * scale));
                        h = Math.max(1, Math.round(height * scale));
                        long now = SystemClock.elapsedRealtime();
                        played += Math.min(200, now - last) / 1000f;
                        last = now;
                        time = played;
                    }
                    if (w != bufferWidth || h != bufferHeight) {
                        window.setDefaultBufferSize(w, h);
                        bufferWidth = w;
                        bufferHeight = h;
                    }
                    // a new size reaches the buffers a frame or two later
                    EGL14.eglQuerySurface(s.display, s.surface, EGL14.EGL_WIDTH, real, 0);
                    EGL14.eglQuerySurface(s.display, s.surface, EGL14.EGL_HEIGHT, real, 1);
                    final long start = SystemClock.elapsedRealtime();
                    s.draw(real[0], real[1], time, fps, scroll * scale, since(lastIn, start), since(lastOut, start), dim);
                    GLES20.glFinish();
                    final long took = SystemClock.elapsedRealtime() - start;
                    if (!EGL14.eglSwapBuffers(s.display, s.surface)) {
                        return; // the surface is gone
                    }
                    if (!shown) {
                        shown = true;
                        listener.onFirstFrame();
                    } else {
                        spent += took;
                        measured++;
                    }
                    if (measured == 20) {
                        // Too slow: fewer pixels; still too slow with few pixels: the picture will do.
                        float average = spent / 20f;
                        if (average > period * .6f && scale > .12f) {
                            synchronized (lock) {
                                scale = Math.max(.12f, scale * .7f);
                            }
                        } else if (average > 80) {
                            throw new Exception("телефон не успевает, один кадр рисуется " + Math.round(average) + " мс");
                        }
                        measured = 0;
                        spent = 0;
                    }
                    synchronized (lock) {
                        long rest = period - (SystemClock.elapsedRealtime() - start);
                        if (rest > 0 && !stopped) {
                            lock.wait(rest);
                        }
                    }
                }
            } catch (InterruptedException ignore) {
            } catch (Throwable e) {
                FileLog.e(e);
                listener.onFailed(String.valueOf(e.getMessage()));
            } finally {
                s.close();
            }
        }

        private static float since(long moment, long now) {
            return moment == 0 ? 1000 : Math.min(1000, (now - moment) / 1000f);
        }
    }
}
