/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.net.Uri;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;

import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The moving background of a chat: a muted video or a shader, over the still picture of the theme. The
 * picture is what Telegram itself draws as the wallpaper, so when this view cannot play (power saving, an
 * old phone, an error) or has not started yet, the chat just stands still.
 */
@SuppressLint("ViewConstructor")
@OptIn(markerClass = UnstableApi.class)
final class SpiderThemeBackground extends FrameLayout implements TextureView.SurfaceTextureListener, NotificationCenter.NotificationCenterDelegate {

    /** After a pause the player and the shader are closed for good; what they drew last stays visible. */
    private static final long RELEASE_AFTER = 8000;
    /** A view that cannot be seen at all never gets its surface. */
    private static final float INVISIBLE = .015f;

    private final int account;
    private final long dialogId;
    private final SpiderTheme theme;
    private final SpiderThemeFormat.Background spec;
    private final Runnable onClip;
    private final TextureView texture;

    /** The chat is on the screen. */
    private boolean wanted;
    private boolean playing;
    private boolean failed;
    private float dim;
    private float dimTarget;
    private long dimTime;
    private final Runnable release = this::release;

    // shader
    private SurfaceTexture window;
    private SpiderShader.Loop loop;
    private float played;
    private float scroll;
    private long lastIn;
    private long lastOut;

    // video
    private ExoPlayer player;
    private final ArrayList<Integer> queue = new ArrayList<>();
    private int clip = -1;
    private int lastClip = -1;
    private long position;

    /** @param onClip called when the next piece of the video begins */
    SpiderThemeBackground(Context context, int account, long dialogId, SpiderTheme theme, Runnable onClip) {
        super(context);
        this.account = account;
        this.dialogId = dialogId;
        this.theme = theme;
        this.spec = theme.manifest.background;
        this.onClip = onClip;
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        setWillNotDraw(false);
        texture = new TextureView(context);
        texture.setOpaque(false);
        texture.setAlpha(INVISIBLE);
        if (isShader()) {
            texture.setSurfaceTextureListener(this);
        }
        addView(texture, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
    }

    private boolean isShader() {
        return "shader".equals(spec.type);
    }

    void play() {
        wanted = true;
        if (getVisibility() == VISIBLE) {
            start();
        }
    }

    void pause() {
        wanted = false;
        stop();
    }

    /** Also while something in the chat (the list of found messages) covers the background, nothing is drawn. */
    @Override
    public void setVisibility(int visibility) {
        super.setVisibility(visibility);
        if (visibility != VISIBLE) {
            stop();
        } else if (wanted) {
            start();
        }
    }

    private void start() {
        removeCallbacks(release);
        if (playing || failed) {
            return;
        }
        playing = true;
        if (isShader()) {
            startShader();
        } else {
            startVideo();
        }
    }

    private void stop() {
        if (!playing) {
            return;
        }
        playing = false;
        if (loop != null) {
            loop.setPlaying(false);
        }
        if (player != null) {
            player.pause();
        }
        removeCallbacks(release);
        postDelayed(release, RELEASE_AFTER);
    }

    /** Closes the player and the drawing thread. {@link #play()} opens them again at the same place. */
    void release() {
        removeCallbacks(release);
        playing = false;
        if (loop != null) {
            played = loop.played();
            loop.finish();
            loop = null;
        }
        if (player != null) {
            position = clip < 0 ? 0 : Math.max(0, player.getCurrentPosition());
            player.release();
            player = null;
        }
    }

    boolean hasFailed() {
        return failed;
    }

    private void fail(String reason) {
        failed = true;
        SpiderThemes.backgroundProblem = reason + "\n\n" + theme.manifest.name + ", " + spec.file
                + "\n" + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL + ", Android " + android.os.Build.VERSION.RELEASE;
        release();
        animate().alpha(0).setDuration(150).start();
    }

    private void showFrames() {
        if (texture.getAlpha() < 1) {
            texture.animate().alpha(1).setDuration(220).setUpdateListener(a -> invalidate())
                    .withEndAction(() -> texture.setOpaque(true)).start(); // nothing shines through any more: no blending
        }
    }

    // ---- shader -----------------------------------------------------------------------------------

    private void startShader() {
        if (loop != null) {
            loop.setPlaying(true);
            return;
        }
        if (window == null) {
            return; // onSurfaceTextureAvailable comes back here
        }
        loop = new SpiderShader.Loop(window, texture.getWidth(), texture.getHeight(), theme, played, new SpiderShader.Listener() {
            @Override
            public void onFirstFrame() {
                post(SpiderThemeBackground.this::showFrames);
            }

            @Override
            public void onFailed(String reason) {
                post(() -> fail("Шейдер остановлен: " + reason));
            }
        });
        loop.scroll = scroll;
        loop.lastIn = lastIn;
        loop.lastOut = lastOut;
        loop.start();
    }

    /** The messages moved by dy pixels. */
    void scrolled(int dy) {
        scroll += dy;
        if (loop != null) {
            loop.scroll = scroll;
        }
    }

    @Override
    public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surface, int width, int height) {
        window = surface;
        if (playing) {
            startShader();
        }
    }

    @Override
    public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture surface, int width, int height) {
        if (loop != null) {
            loop.resize(width, height);
        }
    }

    @Override
    public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surface) {
        if (loop != null) {
            played = loop.played();
            loop.finish();
            loop = null;
        }
        window = null;
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surface) {
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (isShader()) {
            NotificationCenter.getInstance(account).addObserver(this, NotificationCenter.didReceiveNewMessages);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (isShader()) {
            NotificationCenter.getInstance(account).removeObserver(this, NotificationCenter.didReceiveNewMessages);
        }
    }

    /** The shader may answer to a new message; it only learns when one came, not what it says. */
    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id != NotificationCenter.didReceiveNewMessages || args.length < 2 || !(args[0] instanceof Long) || (Long) args[0] != dialogId || !(args[1] instanceof List)) {
            return;
        }
        final long now = android.os.SystemClock.elapsedRealtime();
        for (Object o : (List<?>) args[1]) {
            if (o instanceof MessageObject) {
                if (((MessageObject) o).isOut()) {
                    lastOut = now;
                } else {
                    lastIn = now;
                }
            }
        }
        if (loop != null) {
            loop.lastIn = lastIn;
            loop.lastOut = lastOut;
        }
    }

    // ---- video ------------------------------------------------------------------------------------

    private void startVideo() {
        if (player != null) {
            player.play();
            return;
        }
        try {
            final ExoPlayer p = new ExoPlayer.Builder(getContext().getApplicationContext()).build();
            player = p;
            // No sound is ever played, so the music the person listens to goes on.
            p.setTrackSelectionParameters(p.getTrackSelectionParameters().buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build());
            p.setVolume(0);
            if (spec.speed != 1f) {
                p.setPlaybackSpeed(spec.speed);
            }
            p.addListener(new Player.Listener() {
                @Override
                public void onVideoSizeChanged(@NonNull VideoSize size) {
                    crop(size.width * size.pixelWidthHeightRatio, size.height);
                }

                @Override
                public void onRenderedFirstFrame() {
                    showFrames();
                }

                @Override
                public void onMediaItemTransition(MediaItem item, int reason) {
                    if (item != null && player == p) {
                        onItem(p, item, reason);
                    }
                }

                @Override
                public void onPlayerError(@NonNull PlaybackException error) {
                    FileLog.e(error);
                    final Throwable cause = error.getCause();
                    fail("Видео не воспроизводится: " + error.getErrorCodeName() + (cause == null ? "" : "\n" + cause));
                }
            });
            p.setVideoTextureView(texture);
            final boolean again = clip >= 0;
            if (spec.clips.isEmpty()) {
                p.setMediaItem(item(0));
                p.setRepeatMode(Player.REPEAT_MODE_ONE);
            } else {
                // The piece that was on the screen, then the next ones.
                queue.clear();
                p.addMediaItem(item(again ? clip : next()));
                p.addMediaItem(item(next()));
                if (spec.clips.size() == 1) {
                    p.setRepeatMode(Player.REPEAT_MODE_ONE);
                }
            }
            if (again && position > 0) {
                p.seekTo(0, position);
            }
            p.prepare();
            p.play();
        } catch (Throwable e) {
            FileLog.e(e);
            fail("Видео не запустилось: " + e);
        }
    }

    private MediaItem item(int index) {
        MediaItem.Builder builder = new MediaItem.Builder().setUri(Uri.fromFile(theme.file(spec.file))).setMediaId(String.valueOf(index));
        if (!spec.clips.isEmpty()) {
            SpiderThemeFormat.Clip c = spec.clips.get(index);
            MediaItem.ClippingConfiguration.Builder cut = new MediaItem.ClippingConfiguration.Builder().setStartPositionMs(c.start);
            if (c.end >= 0) {
                cut.setEndPositionMs(c.end);
            }
            builder.setClippingConfiguration(cut.build());
        }
        return builder.build();
    }

    /** Every piece comes once in a round; a new round does not begin with the piece that has just ended. */
    private int next() {
        if (queue.isEmpty()) {
            for (int i = 0; i < spec.clips.size(); i++) {
                queue.add(i);
            }
            if (spec.shuffle) {
                Collections.shuffle(queue);
                if (queue.size() > 1 && queue.get(0) == lastClip) {
                    Collections.swap(queue, 0, queue.size() - 1);
                }
            }
        }
        lastClip = queue.remove(0);
        return lastClip;
    }

    private void onItem(ExoPlayer p, MediaItem item, int reason) {
        final int index = Integer.parseInt(item.mediaId);
        final boolean changed = clip >= 0 && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO;
        clip = index;
        if (spec.clips.isEmpty()) {
            dimTo(spec.dim);
            return;
        }
        SpiderThemeFormat.Clip c = spec.clips.get(index);
        dimTo(c.dim >= 0 ? c.dim : spec.dim);
        if (changed && spec.clips.size() > 1) {
            // Keep one piece ahead: it is decoded in advance and the change is not seen as a stop.
            post(() -> {
                if (player != p) {
                    return;
                }
                while (p.getCurrentMediaItemIndex() > 0) {
                    p.removeMediaItem(0);
                }
                if (p.getMediaItemCount() < 2) {
                    p.addMediaItem(item(next()));
                }
            });
            onClip.run();
        }
    }

    private void crop(float videoWidth, float videoHeight) {
        final float width = texture.getWidth(), height = texture.getHeight();
        if (videoWidth <= 0 || videoHeight <= 0 || width <= 0 || height <= 0) {
            return;
        }
        final float scale = Math.max(width / videoWidth, height / videoHeight);
        final Matrix matrix = new Matrix();
        matrix.setScale(videoWidth * scale / width, videoHeight * scale / height, width / 2, height / 2);
        texture.setTransform(matrix);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (player != null) {
            post(() -> {
                if (player != null) {
                    VideoSize size = player.getVideoSize();
                    crop(size.width * size.pixelWidthHeightRatio, size.height);
                }
            });
        }
    }

    private void dimTo(float value) {
        if (texture.getAlpha() < 1) {
            dim = value;
        }
        dimTarget = value;
        dimTime = android.os.SystemClock.elapsedRealtime();
        invalidate();
    }

    @Override
    protected void dispatchDraw(@NonNull Canvas canvas) {
        super.dispatchDraw(canvas);
        if (isShader()) {
            return; // the shader is darkened while it is drawn
        }
        if (dim != dimTarget) {
            long now = android.os.SystemClock.elapsedRealtime();
            float step = Math.max(.01f, (now - dimTime) / 400f);
            dimTime = now;
            dim = dim < dimTarget ? Math.min(dimTarget, dim + step) : Math.max(dimTarget, dim - step);
            invalidate();
        }
        // The still picture below is already dark: only what the video shows needs it.
        final float alpha = dim * texture.getAlpha();
        if (alpha > 0) {
            canvas.drawColor(Color.argb(Math.round(alpha * 255), 0, 0, 0));
        }
    }
}
