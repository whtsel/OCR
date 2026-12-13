package com.blackboxstream.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.util.VLCVideoLayout;

public final class PlayerActivity extends Activity implements PlaybackService.Listener {
    private static final String TORRENT_INTEGRITY_WARNING =
            "Experimental: torrent bytes stream as received without piece-hash checks. Corrupt data may glitch or fail.";
    private static final float[] PLAYBACK_RATES = {.5f, .75f, 1f, 1.25f, 1.5f, 2f};
    private static final String[] PLAYBACK_RATE_LABELS = {"0.5×", "0.75×", "1× Normal", "1.25×", "1.5×", "2×"};
    private static final String[] ASPECT_LABELS = {"Auto / original", "16:9", "4:3", "1:1"};
    private final Handler main = new Handler(Looper.getMainLooper());
    private LibraryStore store;
    private String mediaId;
    private MediaEntry entry;
    private PlaybackService engine;
    private boolean bound, dragging, landscape, fullScreen, resumeOnShow = true, waitingTorrent;
    private volatile boolean vlcMode;
    private float vlcRate = 1f;
    private int aspectMode;
    private long rateSampleAt, rateSampleBytes;
    private int rateTransferId = -1;
    private double downloadBytesPerSecond;
    private boolean vlcStarted, vlcCompleted, vlcResumeApplied;
    private long vlcLastPersist, vlcResumeMs;
    private String vlcFailure = "";
    private volatile String vlcTrace = "created", vlcLastRelease = "none";
    private volatile int vlcOpenCount, vlcStopCount, vlcStartCount, vlcFailureCount, vlcReleaseCount;
    private LinearLayout rootLayout, topBar, contentLayout, infoSection, extrasSection;
    private ScrollView scrollContainer;
    private FrameLayout stage;
    private SurfaceView video;
    private SurfaceHolder surface;
    private VLCVideoLayout vlcLayout;
    private LibVLC vlc;
    private org.videolan.libvlc.MediaPlayer vlcPlayer;
    private TorrentStreamServer streamServer;
    private View art;
    private LinearLayout times, controls;
    private TextView title, meta, stageLabel, hint, left, right, play, back, next, options, save, offline, nativeFallback;
    private TextView fullScreenAction, fullScreenOverlay;
    private SeekBar seek;

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (entry != null) {
                if (entry.transfer >= 0) Downloads.failIfMissing(PlayerActivity.this, entry);
                updateLibrary();
                if (vlcMode) updateVlc();
                else if (waitingTorrent && engine != null) tryOpen();
            }
            main.postDelayed(this, 1200);
        }
    };
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            engine = ((PlaybackService.LocalBinder) service).get();
            if (vlcMode) {
                if (engine.entry() != null) engine.close();
            } else {
                engine.show(PlayerActivity.this);
                engine.observe(PlayerActivity.this);
                if (surface != null) engine.display(PlayerActivity.this, surface);
                if (entry != null) tryOpen();
                playerChanged();
            }
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            engine = null;
            playerChanged();
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        store = LibraryStore.get(this);
        mediaId = getIntent().getStringExtra(PlaybackService.EXTRA_ID);
        entry = store.get(mediaId);
        if (entry == null) { finish(); return; }
        vlcMode = entry.torrent() && !entry.music();
        if (vlcMode && !store.isOffline(entry) && entry.transfer < 0) {
            try { Downloads.enqueue(this, entry); entry = store.get(mediaId); }
            catch (IOException | RuntimeException failed) {
                vlcFailure = failed.getMessage() == null ? "Could not start the torrent transfer." : failed.getMessage();
            }
        }
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        if (state != null) {
            resumeOnShow = state.getBoolean("resumeOnShow", true);
            fullScreen = state.getBoolean("fullScreen", false);
            vlcRate = state.getFloat("vlcRate", 1f);
            aspectMode = state.getInt("aspectMode", 0);
        }
        landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        build();
        updateLibrary();
        playerChanged();
    }

    @Override public void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String id = intent.getStringExtra(PlaybackService.EXTRA_ID);
        if (!java.util.Objects.equals(mediaId, id)) recreate();
    }

    @Override protected void onStart() {
        super.onStart();
        vlcTrace = "onStart";
        if (entry == null) return;
        bound = bindService(new Intent(this, PlaybackService.class), connection, Context.BIND_AUTO_CREATE);
        if (vlcMode) updateVlc();
        main.post(poll);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("resumeOnShow", vlcMode ? vlcPlayer != null && vlcPlayer.isPlaying()
                : engine != null ? engine.playing() || engine.preparing() : resumeOnShow);
        state.putBoolean("fullScreen", fullScreen);
        state.putFloat("vlcRate", vlcRate);
        state.putInt("aspectMode", aspectMode);
    }

    @Override protected void onStop() {
        main.removeCallbacks(poll);
        if (vlcMode) {
            persistVlcPosition(false);
            vlcStopCount++;
            vlcTrace = "onStop";
            releaseVlc();
            stage.setKeepScreenOn(false);
        }
        if (engine != null) {
            engine.unobserve(this);
            resumeOnShow = engine.playing() || engine.preparing();
            engine.hide(this);
            engine = null;
        }
        if (bound) { unbindService(connection); bound = false; }
        super.onStop();
    }

    private void build() {
        LinearLayout root = Ui.column(this);
        rootLayout = root;
        root.setBackgroundColor(Ui.BG);
        Ui.fitWindow(this, root);
        setContentView(root);
        LinearLayout top = Ui.row(this);
        topBar = top;
        Ui.pad(top, 16, 5);
        top.addView(Ui.action(this, "‹  Back", false, v -> finish()));
        Ui.space(top, 12);
        TextView on = Ui.kicker(this, "NOW PLAYING");
        top.addView(on);
        Ui.flex(top);
        TextView mode = Ui.action(this, landscape ? "Portrait" : "Landscape", false, v -> setRequestedOrientation(landscape
                ? ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT : ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE));
        top.addView(mode);
        Ui.space(top, 5);
        fullScreenAction = Ui.action(this, "Full", false, v -> setFullScreen(true));
        fullScreenAction.setContentDescription("Enter immersive fullscreen");
        top.addView(fullScreenAction);
        root.addView(top);

        LinearLayout content = Ui.column(this);
        contentLayout = content;
        Ui.pad(content, landscape ? 16 : 20, landscape ? 0 : 12);
        if (landscape) root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        else {
            ScrollView scroll = new ScrollView(this);
            scrollContainer = scroll;
            scroll.setFillViewport(false);
            scroll.setClipToPadding(false);
            scroll.addView(content);
            root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        }

        stage = new FrameLayout(this);
        Ui.card(stage, Color.BLACK, 16, Ui.BORDER);
        stage.setClipToOutline(true);
        content.addView(stage, landscape ? new LinearLayout.LayoutParams(-1, 0, 1)
                : new LinearLayout.LayoutParams(-1, Ui.dp(this, 228)));
        Cinema.Film film = Cinema.fromTorrent(entry.source);
        art = film == null ? new Ui.OrbitArt(this, entry.music()) : CinemaViews.art(this, film);
        stage.addView(art, new FrameLayout.LayoutParams(-1, -1));
        if (vlcMode) {
            vlcLayout = new VLCVideoLayout(this);
            vlcLayout.setBackgroundColor(Color.BLACK);
            vlcLayout.setVisibility(View.GONE);
            vlcLayout.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            stage.addView(vlcLayout, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        } else {
            addAndroidVideoView();
        }
        stageLabel = Ui.kicker(this, "OPENING MEDIA");
        Ui.pad(stageLabel, 10, 7);
        Ui.card(stageLabel, 0xdd0c1015, 8, Ui.BORDER);
        FrameLayout.LayoutParams label = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
        label.setMargins(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 12));
        stage.addView(stageLabel, label);
        fullScreenOverlay = Ui.action(this, "Exit fullscreen", false, v -> setFullScreen(false));
        fullScreenOverlay.setContentDescription("Exit immersive fullscreen");
        fullScreenOverlay.setVisibility(View.GONE);
        FrameLayout.LayoutParams exitFull = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        exitFull.setMargins(0, Ui.dp(this, 12), Ui.dp(this, 12), 0);
        stage.addView(fullScreenOverlay, exitFull);
        stage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) sizeVideo();
        });
        if (!landscape) {
            infoSection = Ui.column(this);
            Ui.gap(infoSection, 23);
            title = Ui.text(this, entry.title, 32, Ui.INK, Ui.DISPLAY);
            infoSection.addView(title);
            OpenAnime archive = OpenAnime.fromSource(entry.source);
            String credit = archive != null ? archive.credits : entry.source.startsWith("https://incompetech.com/music/royalty-free/mp3-royaltyfree/")
                    ? "Kevin MacLeod (incompetech.com) · Creative Commons Attribution 4.0" : null;
            if (credit != null) infoSection.addView(Ui.text(this, credit, 12, Ui.MUTED, null));
            Ui.gap(infoSection, 7);
            meta = Ui.kicker(this, ""); infoSection.addView(meta);
            Ui.gap(infoSection, 22);
            content.addView(infoSection);
        }
        seek = new SeekBar(this);
        seek.setMax(1000);
        seek.setContentDescription("Playback position");
        seek.setProgressTintList(ColorStateList.valueOf(Ui.MINT));
        seek.setThumbTintList(ColorStateList.valueOf(Ui.MINT));
        if (landscape) seek.setMinimumHeight(Ui.dp(this, 30));
        content.addView(seek, new LinearLayout.LayoutParams(-1, Ui.dp(this, landscape ? 36 : 46)));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int position, boolean fromUser) {
                if (!fromUser) return;
                long duration = vlcMode ? vlcDuration() : engine == null ? 0 : engine.duration();
                long point = duration * position / s.getMax();
                left.setText(Ui.clock(point));
                if (!dragging) {
                    if (vlcMode) seekVlc(point);
                    else if (engine != null) engine.seek(point);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar s) { dragging = true; }
            @Override public void onStopTrackingTouch(SeekBar s) {
                dragging = false;
                long duration = vlcMode ? vlcDuration() : engine == null ? 0 : engine.duration();
                if (vlcMode) seekVlc(duration * s.getProgress() / s.getMax());
                else if (engine != null) engine.seek(duration * s.getProgress() / s.getMax());
            }
        });
        times = Ui.row(this);
        left = Ui.text(this, "0:00", 12, Ui.MUTED, Ui.MONO);
        right = Ui.text(this, "—:—", 12, Ui.MUTED, Ui.MONO);
        times.addView(left); Ui.flex(times); times.addView(right);
        content.addView(times);
        Ui.gap(content, landscape ? 4 : 12);
        controls = Ui.row(this);
        back = Ui.action(this, "−10 s", false, v -> {
            if (vlcMode) seekVlc(vlcPosition() - 10000);
            else if (engine != null) engine.seek(engine.position() - 10000);
        });
        back.setContentDescription("Back ten seconds");
        next = Ui.action(this, "+10 s", false, v -> {
            if (vlcMode) seekVlc(vlcPosition() + 10000);
            else if (engine != null) engine.seek(engine.position() + 10000);
        });
        next.setContentDescription("Forward ten seconds");
        play = Ui.action(this, "Play", true, v -> {
            if (vlcMode) {
                if (vlcPlayer == null || !vlcFailure.isEmpty()) {
                    vlcFailure = "";
                    updateVlc();
                } else if (vlcPlayer.isPlaying()) vlcPlayer.pause();
                else {
                    if (vlcCompleted) { vlcPlayer.setTime(0); vlcCompleted = false; }
                    vlcPlayer.play();
                }
                updateVlc();
                return;
            }
            if (engine == null) return;
            if (entry.torrent() && !store.isOffline(entry) && entry.transfer < 0 && !engine.ready()) {
                download(entry); tryOpen();
            } else if (engine.failure() != null || engine.entry() == null) engine.open(entry, true, true);
            else engine.toggle();
        });
        options = Ui.action(this, "More", false, v -> playbackOptions());
        options.setContentDescription("Playback speed, audio, subtitles, and video aspect ratio");
        options.setVisibility(vlcMode ? View.VISIBLE : View.GONE);
        controls.addView(back, new LinearLayout.LayoutParams(0, -2, 1));
        Ui.space(controls, 6); controls.addView(play, new LinearLayout.LayoutParams(0, -2, 1.5f));
        Ui.space(controls, 6); controls.addView(next, new LinearLayout.LayoutParams(0, -2, 1));
        if (vlcMode) { Ui.space(controls, 6); controls.addView(options, new LinearLayout.LayoutParams(0, -2, 1)); }
        content.addView(controls);
        Ui.gap(content, 8);
        hint = Ui.text(this, vlcMode ? TORRENT_INTEGRITY_WARNING : "", 13, Ui.MUTED, null);
        content.addView(hint);
        nativeFallback = Ui.action(this, "Try Android fallback", false, v -> tryAndroidFallback());
        nativeFallback.setVisibility(View.GONE);
        content.addView(nativeFallback);
        if (!landscape) {
            extrasSection = Ui.column(this);
            Ui.gap(extrasSection, 24);
            LinearLayout actions = Ui.row(this);
            save = Ui.action(this, "Save to Library", false, v -> {
                MediaEntry item = store.get(mediaId);
                if (item == null) return;
                if (item.saved && (store.isOffline(item) || item.transfer >= 0)) {
                    toast("Remove its offline copy or cancel the download first."); return;
                }
                store.save(item, !item.saved);
                updateLibrary();
            });
            offline = Ui.action(this, "Keep offline", false, v -> offlineActions());
            actions.addView(save, new LinearLayout.LayoutParams(0, -2, 1));
            Ui.space(actions, 8); actions.addView(offline, new LinearLayout.LayoutParams(0, -2, 1));
            extrasSection.addView(actions);
            if (film != null) {
                Ui.gap(extrasSection, 9);
                extrasSection.addView(Ui.action(this, "Other sources for " + film.title, false, v -> FilmActivity.show(this, film)));
            }
            Ui.gap(extrasSection, 8);
            content.addView(extrasSection);
        }
        applyFullScreenLayout();
    }

    private void setFullScreen(boolean enabled) {
        if (fullScreen == enabled) return;
        fullScreen = enabled;
        applyFullScreenLayout();
        if (vlcMode) refreshVlcUi();
        else playerChanged();
    }

    private void applyFullScreenLayout() {
        if (rootLayout == null) return;
        if (!landscape && scrollContainer != null) {
            if (fullScreen && scrollContainer.getParent() == rootLayout) {
                scrollContainer.removeView(contentLayout);
                rootLayout.removeView(scrollContainer);
                rootLayout.addView(contentLayout, new LinearLayout.LayoutParams(-1, 0, 1));
            } else if (!fullScreen && contentLayout.getParent() == rootLayout) {
                rootLayout.removeView(contentLayout);
                scrollContainer.addView(contentLayout, new FrameLayout.LayoutParams(-1, -2));
                rootLayout.addView(scrollContainer, new LinearLayout.LayoutParams(-1, 0, 1));
            }
        }
        topBar.setVisibility(fullScreen ? View.GONE : View.VISIBLE);
        if (infoSection != null) infoSection.setVisibility(fullScreen ? View.GONE : View.VISIBLE);
        if (extrasSection != null) extrasSection.setVisibility(fullScreen ? View.GONE : View.VISIBLE);
        if (hint != null && fullScreen) hint.setVisibility(View.GONE);
        if (fullScreenOverlay != null) fullScreenOverlay.setVisibility(fullScreen ? View.VISIBLE : View.GONE);
        if (fullScreenAction != null) fullScreenAction.setContentDescription(fullScreen ? "Fullscreen active" : "Enter immersive fullscreen");
        if (contentLayout != null) Ui.pad(contentLayout, fullScreen ? 0 : landscape ? 16 : 20,
                fullScreen || landscape ? 0 : 12);
        if (stage != null) stage.setLayoutParams(fullScreen || landscape
                ? new LinearLayout.LayoutParams(-1, 0, 1)
                : new LinearLayout.LayoutParams(-1, Ui.dp(this, 228)));
        applySystemBarMode(fullScreen);
        rootLayout.requestApplyInsets();
    }

    private void applySystemBarMode(boolean immersive) {
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController bars = getWindow().getInsetsController();
            if (bars != null) {
                bars.setSystemBarsBehavior(immersive
                        ? android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        : android.view.WindowInsetsController.BEHAVIOR_DEFAULT);
                if (immersive) bars.hide(android.view.WindowInsets.Type.systemBars());
                else bars.show(android.view.WindowInsets.Type.systemBars());
            }
        } else {
            int flags = immersive ? View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY : View.SYSTEM_UI_FLAG_VISIBLE;
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && fullScreen) applySystemBarMode(true);
    }

    @Override public void onBackPressed() {
        if (fullScreen) { setFullScreen(false); return; }
        super.onBackPressed();
    }

    private void addAndroidVideoView() {
        if (video != null || stage == null) return;
        video = new SurfaceView(this);
        video.setVisibility(View.INVISIBLE);
        video.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int index = vlcLayout != null && vlcLayout.getParent() == stage ? stage.indexOfChild(vlcLayout) : stage.getChildCount();
        stage.addView(video, index, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        video.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                surface = holder;
                if (engine != null) engine.display(PlayerActivity.this, holder);
            }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                surface = null;
                if (engine != null) engine.display(PlayerActivity.this, null);
            }
        });
    }

    private void updateVlc() {
        if (!vlcMode || stageLabel == null || isFinishing()) return;
        MediaEntry fresh = store.get(mediaId);
        if (fresh == null) {
            showVlcFailure("This movie is no longer in the Library.");
            return;
        }
        entry = fresh;
        if (vlcPlayer == null && vlcFailure.isEmpty()) {
            if (entry.transferError != null && !store.isOffline(entry)) {
                showVlcFailure(entry.transferError);
            } else if (entry.transfer >= 0 || store.isOffline(entry) || TorrentJobs.active(entry)) {
                // Start the LibVLC request as soon as the job is queued. The loopback source waits
                // for the worker's reader, so playback setup doesn't lag behind incoming pieces.
                openVlc();
                return;
            } else {
                stageLabel.setText(entry.transfer >= 0 ? "WAITING FOR TORRENT DATA" : "QUEUING TORRENT");
                stageLabel.setVisibility(View.VISIBLE);
                String transferStatus = entry.transfer >= 0
                        ? "Waiting for the torrent worker to connect. Playback starts as soon as bytes begin arriving."
                        : "Starting the selected torrent transfer…";
                hint.setText(transferStatus + "\n" + TORRENT_INTEGRITY_WARNING);
                hint.setTextColor(Ui.MUTED); hint.setVisibility(View.VISIBLE);
            }
        }
        refreshVlcUi();
    }

    private void openVlc() {
        if (!vlcMode || vlcPlayer != null || !vlcFailure.isEmpty() || isFinishing()) return;
        vlcOpenCount++;
        vlcTrace = "openVlc#" + vlcOpenCount;
        try {
            TorrentMeta.Item item = TorrentJobs.selectedFile(this, entry);
            vlcResumeMs = Math.max(0, entry.positionMs);
            vlcResumeApplied = vlcResumeMs == 0;
            vlcStarted = false;
            vlcCompleted = false;
            streamServer = TorrentStreamServer.start(() -> {
                MediaEntry current = store.get(mediaId);
                if (current == null || !current.torrent()) throw new IOException("This torrent was removed.");
                return TorrentJobs.open(store, current);
            }, item.length, item.name);

            ArrayList<String> options = new ArrayList<>();
            options.add("--no-video-title-show");
            vlc = new LibVLC(getApplicationContext(), options);
            org.videolan.libvlc.MediaPlayer candidate = new org.videolan.libvlc.MediaPlayer(vlc);
            vlcPlayer = candidate;
            candidate.setEventListener(event -> {
                if (candidate != vlcPlayer) return;
                if (event.type == org.videolan.libvlc.MediaPlayer.Event.Playing) {
                    vlcStartCount++;
                    vlcTrace = "Playing";
                    vlcStarted = true;
                    try { candidate.setRate(vlcRate); } catch (RuntimeException ignored) { }
                    try { candidate.setAspectRatio(aspectRatio(aspectMode)); } catch (RuntimeException ignored) { }
                    if (!vlcResumeApplied && vlcResumeMs > 0) {
                        vlcResumeApplied = true;
                        candidate.setTime(vlcResumeMs);
                    }
                } else if (event.type == org.videolan.libvlc.MediaPlayer.Event.EncounteredError) {
                    vlcFailureCount++;
                    vlcTrace = "EncounteredError";
                    main.post(() -> {
                        if (candidate != vlcPlayer) return;
                        releaseVlc();
                        showVlcFailure("LibVLC could not decode this stream. Check the selected file, available space, and seeder.");
                    });
                    return;
                } else if (event.type == org.videolan.libvlc.MediaPlayer.Event.EndReached) {
                    vlcCompleted = true;
                    main.post(() -> { if (vlcMode) persistVlcPosition(true); });
                }
                main.post(() -> { if (vlcMode) refreshVlcUi(); });
            });
            // VLCVideoLayout owns the video SurfaceView; a GONE layout has no active surface,
            // which can leave VLC's asynchronous HTTP open stalled before it requests the stream.
            vlcLayout.setVisibility(View.VISIBLE);
            candidate.attachViews(vlcLayout, null, true, false);
            Media media = new Media(vlc, Uri.parse(streamServer.url()));
            media.setHWDecoderEnabled(true, false);
            media.addOption(":network-caching=1500");
            media.addOption(":avcodec-hw=any");
            media.addOption(":sub-autodetect-file");
            media.addOption(":subsdec-encoding=UTF-8");
            candidate.setMedia(media);
            media.release();
            stageLabel.setText("OPENING IN LIBVLC");
            hint.setText("LibVLC · Matroska, HEVC, AC3/EAC3/DTS and embedded subtitles.\n" + TORRENT_INTEGRITY_WARNING);
            hint.setTextColor(Ui.MUTED); hint.setVisibility(View.VISIBLE);
            candidate.play();
            refreshVlcUi();
        } catch (IOException | RuntimeException | LinkageError failed) {
            vlcTrace = "openFailure";
            String reason = failed.getMessage() == null
                    ? "LibVLC could not start. Try the Android fallback or check this file."
                    : "LibVLC: " + failed.getMessage();
            releaseVlc();
            showVlcFailure(reason);
        }
    }

    private void refreshVlcUi() {
        if (!vlcMode || stageLabel == null) return;
        long duration = vlcDuration();
        long position = vlcPosition();
        boolean playingNow = false;
        try { playingNow = vlcPlayer != null && vlcPlayer.isPlaying(); }
        catch (RuntimeException ignored) { }
        boolean opened = vlcPlayer != null;
        boolean picture = opened && vlcStarted && vlcFailure.isEmpty();
        if (vlcLayout != null) vlcLayout.setVisibility(opened ? View.VISIBLE : View.GONE);
        art.setVisibility(picture ? View.GONE : View.VISIBLE);
        // Keep the display awake while VLC is buffering too; a screen timeout must not
        // tear down the loopback server before the first torrent pieces can be decoded.
        stage.setKeepScreenOn(opened && !vlcCompleted && (playingNow || !vlcStarted));
        if (!dragging) {
            left.setText(Ui.clock(position));
            seek.setProgress(duration <= 0 ? 0 : (int) Math.min(1000, position * 1000 / duration));
        }
        right.setText(duration > 0 ? Ui.clock(duration) : opened ? "NO SEEK" : "—:—");
        boolean canSeek = opened && duration > 0 && vlcFailure.isEmpty();
        setEnabled(seek, canSeek); setEnabled(back, canSeek); setEnabled(next, canSeek);
        setEnabled(play, opened || !vlcFailure.isEmpty() || entry != null && (entry.transfer >= 0 || store.isOffline(entry)));
        if (options != null) {
            options.setVisibility(vlcMode ? View.VISIBLE : View.GONE);
            setEnabled(options, opened && vlcFailure.isEmpty());
        }
        play.setText(!vlcFailure.isEmpty() ? "Retry" : playingNow ? "Pause" : vlcCompleted ? "Replay" : "Play");
        String transferStatus = torrentTransferStatus();
        if (!vlcFailure.isEmpty()) {
            stageLabel.setText("LIBVLC NEEDS HELP"); stageLabel.setVisibility(View.VISIBLE);
            hint.setText(vlcFailure + "\n" + TORRENT_INTEGRITY_WARNING
                    + (transferStatus.isEmpty() ? "" : "\n" + transferStatus));
            hint.setTextColor(Ui.RED); hint.setVisibility(View.VISIBLE);
            nativeFallback.setVisibility(View.VISIBLE);
        } else if (!opened) {
            stageLabel.setText(entry != null && entry.transfer >= 0 ? "WAITING FOR TORRENT DATA" : "OPENING TORRENT");
            stageLabel.setVisibility(View.VISIBLE);
            nativeFallback.setVisibility(View.GONE);
            hint.setText(TORRENT_INTEGRITY_WARNING + (transferStatus.isEmpty() ? "" : "\n" + transferStatus));
            hint.setTextColor(Ui.MUTED); hint.setVisibility(View.VISIBLE);
        } else {
            stageLabel.setText(vlcStarted ? playingNow ? "PLAYING" : "PAUSED" : "OPENING IN LIBVLC");
            stageLabel.setVisibility(vlcStarted ? View.GONE : View.VISIBLE);
            nativeFallback.setVisibility(View.GONE);
            if (position > 0 && android.os.SystemClock.elapsedRealtime() - vlcLastPersist >= 5000) {
                persistVlcPosition(false);
            }
            if ((vlcCompleted || duration > 0 && position >= duration - 750) && !vlcCompleted) {
                vlcCompleted = true;
                persistVlcPosition(true);
            }
            hint.setText(TORRENT_INTEGRITY_WARNING + (transferStatus.isEmpty() ? "" : "\n" + transferStatus));
            hint.setTextColor(Ui.MUTED); hint.setVisibility(View.VISIBLE);
        }
        if (fullScreen) hint.setVisibility(View.GONE);
    }

    private void showVlcFailure(String reason) {
        vlcTrace = "failure";
        vlcFailure = reason == null || reason.trim().isEmpty() ? "LibVLC could not open this torrent stream." : reason;
        refreshVlcUi();
    }

    private void tryAndroidFallback() {
        if (!vlcMode) return;
        vlcTrace = "fallback";
        persistVlcPosition(false);
        releaseVlc();
        vlcMode = false;
        vlcFailure = "";
        if (vlcLayout != null) vlcLayout.setVisibility(View.GONE);
        addAndroidVideoView();
        video.setVisibility(View.INVISIBLE);
        art.setVisibility(View.VISIBLE);
        stageLabel.setText("OPENING ANDROID FALLBACK"); stageLabel.setVisibility(View.VISIBLE);
        seek.setVisibility(View.VISIBLE); times.setVisibility(View.VISIBLE); controls.setVisibility(View.VISIBLE);
        if (options != null) options.setVisibility(View.GONE);
        nativeFallback.setVisibility(View.GONE);
        hint.setText("Trying Android's built-in decoder. This fallback supports fewer codecs than LibVLC.\n"
                + TORRENT_INTEGRITY_WARNING);
        hint.setTextColor(Ui.MUTED); hint.setVisibility(fullScreen ? View.GONE : View.VISIBLE);
        if (engine != null) {
            engine.show(this); engine.observe(this);
            if (surface != null) engine.display(this, surface);
            tryOpen();
        }
    }

    private long vlcDuration() {
        if (vlcPlayer == null) return 0;
        try { return Math.max(0, vlcPlayer.getLength()); }
        catch (RuntimeException ignored) { return 0; }
    }

    private long vlcPosition() {
        if (vlcPlayer == null) return 0;
        try { return Math.max(0, vlcPlayer.getTime()); }
        catch (RuntimeException ignored) { return 0; }
    }

    private void seekVlc(long position) {
        if (vlcPlayer == null) return;
        long duration = vlcDuration();
        long target = Math.max(0, duration > 0 ? Math.min(duration, position) : position);
        try { vlcPlayer.setTime(target); } catch (RuntimeException ignored) { }
    }

    private void playbackOptions() {
        if (vlcPlayer == null || !vlcMode) { toast("Playback options are available after the movie opens."); return; }
        String rate;
        try { rate = vlcPlayer.getRate() + "×"; } catch (RuntimeException ignored) { rate = vlcRate + "×"; }
        String[] choices = {"Playback speed · " + rate, "Audio track", "Subtitles", "Video aspect ratio"};
        new AlertDialog.Builder(this).setTitle("Playback options")
                .setItems(choices, (dialog, which) -> {
                    if (which == 0) choosePlaybackRate();
                    else if (which == 1) chooseTrack(false);
                    else if (which == 2) chooseTrack(true);
                    else chooseAspectRatio();
                }).show();
    }

    private void choosePlaybackRate() {
        org.videolan.libvlc.MediaPlayer player = vlcPlayer;
        if (player == null) return;
        float current = vlcRate;
        try { current = player.getRate(); } catch (RuntimeException ignored) { }
        int selected = 2;
        float difference = Float.MAX_VALUE;
        for (int i = 0; i < PLAYBACK_RATES.length; i++) {
            float candidate = Math.abs(PLAYBACK_RATES[i] - current);
            if (candidate < difference) { difference = candidate; selected = i; }
        }
        new AlertDialog.Builder(this).setTitle("Playback speed")
                .setSingleChoiceItems(PLAYBACK_RATE_LABELS, selected, (dialog, which) -> {
                    org.videolan.libvlc.MediaPlayer active = vlcPlayer;
                    if (active != null) try {
                        active.setRate(PLAYBACK_RATES[which]);
                        vlcRate = PLAYBACK_RATES[which];
                        dialog.dismiss();
                    } catch (RuntimeException failed) { toast("LibVLC could not change playback speed."); }
                }).setNegativeButton("Cancel", null).show();
    }

    private void chooseTrack(boolean subtitles) {
        org.videolan.libvlc.MediaPlayer player = vlcPlayer;
        if (player == null) return;
        org.videolan.libvlc.MediaPlayer.TrackDescription[] tracks;
        try { tracks = subtitles ? player.getSpuTracks() : player.getAudioTracks(); }
        catch (RuntimeException failed) { tracks = null; }
        ArrayList<Integer> ids = new ArrayList<>();
        ArrayList<String> labels = new ArrayList<>();
        boolean hasOff = false;
        if (tracks != null) for (int i = 0; i < tracks.length; i++) {
            org.videolan.libvlc.MediaPlayer.TrackDescription track = tracks[i];
            if (track == null) continue;
            ids.add(track.id);
            String label = track.name == null || track.name.trim().isEmpty() ? "Track " + (i + 1) : track.name;
            if (subtitles && track.id < 0) { label = "Off"; hasOff = true; }
            labels.add(label);
        }
        if (subtitles && !hasOff) { ids.add(0, -1); labels.add(0, "Off"); }
        if (labels.isEmpty()) { toast("No audio tracks are available in this movie."); return; }
        int current;
        try { current = subtitles ? player.getSpuTrack() : player.getAudioTrack(); }
        catch (RuntimeException ignored) { current = Integer.MIN_VALUE; }
        int selected = ids.indexOf(current);
        CharSequence[] options = labels.toArray(new CharSequence[0]);
        new AlertDialog.Builder(this).setTitle(subtitles ? "Subtitles" : "Audio track")
                .setSingleChoiceItems(options, selected, (dialog, which) -> {
                    org.videolan.libvlc.MediaPlayer active = vlcPlayer;
                    if (active == null) { dialog.dismiss(); return; }
                    boolean changed;
                    try { changed = subtitles ? active.setSpuTrack(ids.get(which)) : active.setAudioTrack(ids.get(which)); }
                    catch (RuntimeException failed) { changed = false; }
                    if (!changed) toast(subtitles ? "Could not change subtitles." : "Could not change audio track.");
                    else dialog.dismiss();
                }).setNegativeButton("Cancel", null).show();
    }

    private void chooseAspectRatio() {
        org.videolan.libvlc.MediaPlayer player = vlcPlayer;
        if (player == null) return;
        new AlertDialog.Builder(this).setTitle("Video aspect ratio")
                .setSingleChoiceItems(ASPECT_LABELS, Math.max(0, Math.min(ASPECT_LABELS.length - 1, aspectMode)), (dialog, which) -> {
                    org.videolan.libvlc.MediaPlayer active = vlcPlayer;
                    if (active == null) { dialog.dismiss(); return; }
                    try {
                        active.setAspectRatio(aspectRatio(which));
                        aspectMode = which;
                        dialog.dismiss();
                    } catch (RuntimeException failed) { toast("Could not change the video aspect ratio."); }
                }).setNegativeButton("Cancel", null).show();
    }

    private static String aspectRatio(int mode) {
        switch (mode) {
            case 1: return "16:9";
            case 2: return "4:3";
            case 3: return "1:1";
            default: return null;
        }
    }

    private void persistVlcPosition(boolean completed) {
        MediaEntry current = store == null ? null : store.get(mediaId);
        if (current == null) return;
        long position = completed ? 0 : vlcPosition();
        if (position > 0 || completed) store.played(current, position);
        vlcLastPersist = android.os.SystemClock.elapsedRealtime();
    }

    private void releaseVlc() {
        org.videolan.libvlc.MediaPlayer player = vlcPlayer;
        if (player != null || vlc != null || streamServer != null) {
            vlcReleaseCount++;
            vlcLastRelease = player == null ? "noPlayer" : "player";
            if (player != null) {
                try { vlcLastRelease += ":playing=" + player.isPlaying() + ",time=" + player.getTime(); }
                catch (RuntimeException unavailable) { vlcLastRelease += ":stateUnavailable"; }
            }
            vlcTrace = "release:" + vlcLastRelease;
        }
        vlcPlayer = null;
        if (player != null) {
            try { player.setEventListener(null); } catch (RuntimeException ignored) { }
            try { player.stop(); } catch (RuntimeException ignored) { }
            try { player.getVLCVout().detachViews(); } catch (RuntimeException ignored) { }
            try { player.release(); } catch (RuntimeException ignored) { }
        }
        LibVLC library = vlc;
        vlc = null;
        if (library != null) try { library.release(); } catch (RuntimeException ignored) { }
        TorrentStreamServer server = streamServer;
        streamServer = null;
        if (server != null) server.close();
    }

    private void tryOpen() {
        if (entry.torrent() && entry.transfer >= 0 && !store.isOffline(entry) && !TorrentJobs.streaming(entry)) {
            waitingTorrent = true;
            if (engine.entry() != null && !mediaId.equals(engine.entry().id)) engine.close();
            return;
        }
        waitingTorrent = false;
        engine.open(entry, engine.failure() != null, resumeOnShow);
        playerChanged();
    }

    private void sizeVideo() {
        if (video == null || engine == null || !engine.video()) return;
        int w = stage.getWidth(), h = stage.getHeight();
        int vw = engine.videoWidth(), vh = engine.videoHeight();
        if (w <= 0 || h <= 0 || vw <= 0 || vh <= 0) return;
        if ((long) w * vh > (long) h * vw) w = Math.max(1, h * vw / vh);
        else h = Math.max(1, w * vh / vw);
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) video.getLayoutParams();
        if (p.width != w || p.height != h) { p.width = w; p.height = h; video.setLayoutParams(p); }
    }

    @Override public void playerChanged() {
        if (stage == null) return;
        if (vlcMode) { refreshVlcUi(); return; }
        boolean loaded = engine != null && engine.entry() != null && mediaId.equals(engine.entry().id);
        boolean ready = loaded && engine.ready();
        boolean playing = ready && engine.playing();
        boolean picture = ready && engine.video();
        boolean busy = waitingTorrent || !loaded && engine == null || (loaded && engine.preparing());
        String error = loaded ? engine.failure() : null;
        if (error != null && entry != null && entry.torrent() && entry.transferError != null) error = entry.transferError;
        long duration = ready ? engine.duration() : 0;
        long position = ready ? engine.position() : 0;
        video.setVisibility(picture ? View.VISIBLE : View.INVISIBLE);
        art.setVisibility(picture ? View.INVISIBLE : View.VISIBLE);
        stage.setKeepScreenOn(picture && playing);
        if (picture) sizeVideo();
        if (!dragging) {
            left.setText(Ui.clock(position));
            seek.setProgress(duration == 0 ? 0 : (int) Math.min(1000, position * 1000 / duration));
        }
        right.setText(duration > 0 ? Ui.clock(duration) : ready ? "NO SEEK" : "—:—");
        setEnabled(seek, ready && duration > 0);
        setEnabled(back, ready && duration > 0);
        setEnabled(next, ready && duration > 0);
        setEnabled(play, !busy);
        if (options != null) options.setVisibility(View.GONE);
        play.setText(error != null ? "Retry" : busy ? "Opening…" : playing ? "Pause" : ready && engine.ended() ? "Replay" : "Play");
        stageLabel.setVisibility(picture && !engine.buffering() ? View.GONE : View.VISIBLE);
        stageLabel.setText(error != null ? "CAN'T PLAY" : busy ? "OPENING MEDIA" : ready && engine.buffering() ? "BUFFERING"
                : ready && !picture ? "AUDIO" : "PLAYER");
        String text = error != null ? error : waitingTorrent ? "Waiting for torrent bytes…" : busy ? "Opening in the Android player…" : ready && engine.buffering() ? "Buffering…"
                : ready && duration <= 0 ? "This stream has no seekable timeline." : ready && !picture
                ? engine.inBackgroundSession() ? "Audio can continue while you use other apps."
                : "Audio will pause when you leave the player." : "";
        hint.setText(text);
        hint.setTextColor(error == null ? Ui.MUTED : Ui.RED);
        hint.setVisibility(fullScreen || text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private static void setEnabled(View view, boolean enabled) { view.setEnabled(enabled); view.setAlpha(enabled ? 1f : .48f); }

    private void sampleDownloadRate(long bytes) {
        if (entry == null || !entry.torrent() || entry.transfer < 0) {
            rateTransferId = -1; rateSampleAt = 0; rateSampleBytes = 0; downloadBytesPerSecond = 0;
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (rateTransferId != entry.transfer) {
            rateTransferId = entry.transfer; rateSampleAt = now; rateSampleBytes = bytes; downloadBytesPerSecond = 0;
            return;
        }
        long elapsed = now - rateSampleAt;
        if (elapsed < 900) return;
        long delta = bytes - rateSampleBytes;
        if (delta < 0) downloadBytesPerSecond = 0;
        else if (delta > 0) {
            double measured = delta * 1000.0 / elapsed;
            downloadBytesPerSecond = downloadBytesPerSecond <= 0 ? measured : downloadBytesPerSecond * .55 + measured * .45;
        } else if (elapsed >= 3500) downloadBytesPerSecond *= .7;
        rateSampleAt = now; rateSampleBytes = bytes;
    }

    private String torrentTransferStatus() {
        if (entry == null || !entry.torrent() || entry.transfer < 0) return "";
        long size = Downloads.received(store, entry);
        int peers = TorrentJobs.activePeers(entry);
        String count = peers + (peers == 1 ? " peer" : " peers");
        if (downloadBytesPerSecond > 0) return Ui.bytes((long) downloadBytesPerSecond) + "/s · "
                + Ui.bytes(size) + " received · " + count;
        if (peers > 0) return "Connected to " + count + " · waiting for pieces · " + Ui.bytes(size) + " received";
        return "Searching for seeders · " + Ui.bytes(size) + " received";
    }

    private void updateLibrary() {
        MediaEntry fresh = store.get(mediaId);
        if (fresh == null) return;
        entry = fresh;
        long received = entry.transfer >= 0 ? Downloads.received(store, entry) : 0;
        sampleDownloadRate(received);
        if (title == null) return;
        title.setText(entry.title);
        boolean downloaded = store.isOffline(entry);
        meta.setText(entry.kind.badge + "  /  " + (entry.bundled() ? "ON-DEVICE SAMPLE" : downloaded ? "OFFLINE COPY"
                : MediaSources.hls(entry.source) ? "HLS STREAM" : entry.sourceLabel()));
        save.setText(entry.saved ? "✓ In Library" : "Save to Library");
        if (entry.bundled()) { offline.setText("Built in"); setEnabled(offline, false); }
        else if (downloaded) { offline.setText("✓ Offline copy"); setEnabled(offline, true); }
        else if (entry.transfer >= 0) {
            long size = received;
            offline.setText(entry.totalBytes > 0 ? "Downloading " + Math.min(99, size * 100 / entry.totalBytes) + "%"
                    : size > 0 ? Ui.bytes(size) + " saved…" : "Download queued");
            setEnabled(offline, true);
        } else {
            boolean allowed = Downloads.canKeep(entry);
            offline.setText(allowed ? entry.transferError == null ? "Keep offline" : "Download failed" : "Stream only");
            setEnabled(offline, allowed);
        }
    }

    private void offlineActions() {
        MediaEntry item = store.get(mediaId);
        if (item == null) return;
        if (store.isOffline(item)) {
            new AlertDialog.Builder(this).setTitle("Offline copy").setItems(new CharSequence[] {"Share copy", "Remove offline copy"}, (dialog, which) -> {
                if (which == 0) startActivity(OfflineMediaProvider.share(this, item));
                else new AlertDialog.Builder(this).setTitle("Remove offline copy?").setMessage("The Library entry stays saved.")
                        .setNegativeButton("Keep", null).setPositiveButton("Remove", (d, w) -> {
                            try { Downloads.deleteCopy(this, item); } catch (IOException err) { toast(err.getMessage()); }
                            updateLibrary();
                        }).show();
            }).show();
        } else if (item.transfer >= 0) {
            new AlertDialog.Builder(this).setTitle("Cancel download?").setMessage("This removes the unfinished copy only.")
                    .setNegativeButton("Keep downloading", null).setPositiveButton("Cancel download", (d, w) -> {
                        Downloads.cancel(this, item); updateLibrary();
                    }).show();
        } else if (item.transferError != null) {
            new AlertDialog.Builder(this).setTitle("Download failed").setMessage(item.transferError)
                    .setNegativeButton("Dismiss", null).setPositiveButton("Retry", (d, w) -> download(item)).show();
        } else download(item);
    }

    private void download(MediaEntry item) {
        try { Downloads.enqueue(this, item); toast("Queued in Offline"); }
        catch (IOException | IllegalStateException | IllegalArgumentException error) { toast(error.getMessage()); }
        updateLibrary();
    }

    private void toast(String message) { if (message != null) Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }

    @Override protected void onDestroy() {
        persistVlcPosition(false);
        releaseVlc();
        super.onDestroy();
    }
}
