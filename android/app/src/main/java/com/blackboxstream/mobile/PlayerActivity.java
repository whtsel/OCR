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
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public final class PlayerActivity extends Activity implements PlaybackService.Listener {
    private final Handler main = new Handler(Looper.getMainLooper());
    private LibraryStore store;
    private String mediaId;
    private MediaEntry entry;
    private PlaybackService engine;
    private boolean bound, dragging, landscape, resumeOnShow = true, waitingTorrent;
    private volatile boolean browserMode;
    private boolean browserLoaded, browserError, browserCompleted;
    private long browserStartedAt, browserLastPersist;
    private String browserFailure = "";
    private FrameLayout stage;
    private SurfaceView video;
    private SurfaceHolder surface;
    private WebView browserPlayer;
    private View art;
    private LinearLayout times, controls;
    private TextView title, meta, stageLabel, hint, left, right, play, back, next, save, offline, nativeFallback;
    private SeekBar seek;

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (entry != null) {
                if (entry.transfer >= 0) Downloads.failIfMissing(PlayerActivity.this, entry);
                updateLibrary();
                if (browserMode) { updateMovieBrowser(); pollMovieBrowser(); }
                else if (waitingTorrent && engine != null) tryOpen();
            }
            main.postDelayed(this, 1200);
        }
    };
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            engine = ((PlaybackService.LocalBinder) service).get();
            engine.show(PlayerActivity.this);
            engine.observe(PlayerActivity.this);
            if (surface != null) engine.display(PlayerActivity.this, surface);
            if (browserMode) {
                if (engine.entry() != null) engine.close();
                updateMovieBrowser();
            } else if (entry != null) tryOpen();
            playerChanged();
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
        browserMode = entry.torrent() && !entry.music();
        if (browserMode && !store.isOffline(entry) && entry.transfer < 0) {
            try { Downloads.enqueue(this, entry); entry = store.get(mediaId); }
            catch (IOException | RuntimeException failed) {
                browserFailure = failed.getMessage() == null ? "Could not start the torrent transfer." : failed.getMessage();
            }
        }
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        if (state != null) resumeOnShow = state.getBoolean("resumeOnShow", true);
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
        if (entry == null) return;
        bound = bindService(new Intent(this, PlaybackService.class), connection, Context.BIND_AUTO_CREATE);
        if (browserMode && browserPlayer != null) {
            browserPlayer.onResume();
            if (browserLoaded) browserPlayer.evaluateJavascript("window.bbxPlayerResume && window.bbxPlayerResume()", null);
            updateMovieBrowser();
        }
        main.post(poll);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("resumeOnShow", engine != null ? engine.playing() || engine.preparing() : resumeOnShow);
    }

    @Override protected void onStop() {
        main.removeCallbacks(poll);
        if (browserMode && browserPlayer != null) {
            browserPlayer.evaluateJavascript("window.bbxPlayerPause && window.bbxPlayerPause()", null);
            browserPlayer.onPause();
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
        root.setBackgroundColor(Ui.BG);
        Ui.fitWindow(this, root);
        setContentView(root);
        LinearLayout top = Ui.row(this);
        Ui.pad(top, 16, 5);
        top.addView(Ui.action(this, "‹  Back", false, v -> finish()));
        Ui.space(top, 12);
        TextView on = Ui.kicker(this, "NOW PLAYING");
        top.addView(on);
        Ui.flex(top);
        TextView mode = Ui.action(this, landscape ? "Portrait" : "Landscape", false, v -> setRequestedOrientation(landscape
                ? ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT : ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE));
        top.addView(mode);
        root.addView(top);

        LinearLayout content = Ui.column(this);
        Ui.pad(content, landscape ? 16 : 20, landscape ? 0 : 12);
        if (landscape) root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        else {
            ScrollView scroll = new ScrollView(this);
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
        video = new SurfaceView(this);
        video.setVisibility(View.INVISIBLE);
        video.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        stage.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        if (browserMode) {
            browserPlayer = new WebView(this);
            browserPlayer.setBackgroundColor(Color.BLACK);
            WebSettings settings = browserPlayer.getSettings();
            settings.setJavaScriptEnabled(true); // Inline player controls only; no bridge or remote script.
            settings.setDomStorageEnabled(false);
            settings.setAllowFileAccess(false); settings.setAllowContentAccess(false);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            settings.setSupportMultipleWindows(false); settings.setJavaScriptCanOpenWindowsAutomatically(false);
            settings.setMediaPlaybackRequiresUserGesture(false);
            browserPlayer.setWebViewClient(new WebViewClient() {
                @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    return !isPlayerOrigin(request.getUrl());
                }
                @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                    return movieResponse(request);
                }
                @Override public void onPageFinished(WebView view, String url) {
                    if (browserMode && browserLoaded) view.evaluateJavascript("window.bbxPlayerResume && window.bbxPlayerResume()", null);
                }
                @Override public void onReceivedError(WebView view, WebResourceRequest request, android.webkit.WebResourceError error) {
                    String path = request.getUrl() == null ? null : request.getUrl().getEncodedPath();
                    if (!request.isForMainFrame() && browserMode && mediaId != null
                            && ("/player-stream/" + mediaId).equals(path)
                            && error.getErrorCode() != WebViewClient.ERROR_ABORTED) {
                        browserFailure = "The sandboxed browser could not read the verified movie stream.";
                        browserError = true;
                        showBrowserFallback();
                    }
                }
            });
            browserPlayer.setVisibility(View.GONE);
            stage.addView(browserPlayer, new FrameLayout.LayoutParams(-1, -1));
        }
        stageLabel = Ui.kicker(this, "OPENING MEDIA");
        Ui.pad(stageLabel, 10, 7);
        Ui.card(stageLabel, 0xdd0c1015, 8, Ui.BORDER);
        FrameLayout.LayoutParams label = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
        label.setMargins(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 12));
        stage.addView(stageLabel, label);
        stage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) sizeVideo();
        });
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

        if (!landscape) {
            Ui.gap(content, 23);
            title = Ui.text(this, entry.title, 32, Ui.INK, Ui.DISPLAY);
            content.addView(title);
            OpenAnime archive = OpenAnime.fromSource(entry.source);
            String credit = archive != null ? archive.credits : entry.source.startsWith("https://incompetech.com/music/royalty-free/mp3-royaltyfree/")
                    ? "Kevin MacLeod (incompetech.com) · Creative Commons Attribution 4.0" : null;
            if (credit != null) content.addView(Ui.text(this, credit, 12, Ui.MUTED, null));
            Ui.gap(content, 7);
            meta = Ui.kicker(this, ""); content.addView(meta);
            Ui.gap(content, 22);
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
                if (!fromUser || engine == null) return;
                long point = engine.duration() * position / s.getMax();
                left.setText(Ui.clock(point));
                if (!dragging) engine.seek(point); // keyboard / accessibility action
            }
            @Override public void onStartTrackingTouch(SeekBar s) { dragging = true; }
            @Override public void onStopTrackingTouch(SeekBar s) {
                dragging = false;
                if (engine != null) engine.seek(engine.duration() * s.getProgress() / s.getMax());
            }
        });
        times = Ui.row(this);
        left = Ui.text(this, "0:00", 12, Ui.MUTED, Ui.MONO);
        right = Ui.text(this, "—:—", 12, Ui.MUTED, Ui.MONO);
        times.addView(left); Ui.flex(times); times.addView(right);
        content.addView(times);
        Ui.gap(content, landscape ? 4 : 12);
        controls = Ui.row(this);
        back = Ui.action(this, "−10 s", false, v -> { if (engine != null) engine.seek(engine.position() - 10000); });
        back.setContentDescription("Back ten seconds");
        next = Ui.action(this, "+10 s", false, v -> { if (engine != null) engine.seek(engine.position() + 10000); });
        next.setContentDescription("Forward ten seconds");
        play = Ui.action(this, "Play", true, v -> {
            if (engine == null) return;
            if (entry.torrent() && !store.isOffline(entry) && entry.transfer < 0 && !engine.ready()) {
                download(entry); tryOpen();
            } else if (engine.failure() != null || engine.entry() == null) engine.open(entry, true, true);
            else engine.toggle();
        });
        controls.addView(back, new LinearLayout.LayoutParams(0, -2, 1));
        Ui.space(controls, 8); controls.addView(play, new LinearLayout.LayoutParams(0, -2, 1.65f));
        Ui.space(controls, 8); controls.addView(next, new LinearLayout.LayoutParams(0, -2, 1));
        content.addView(controls);
        Ui.gap(content, 8);
        hint = Ui.text(this, "", 13, Ui.MUTED, null);
        content.addView(hint);
        nativeFallback = Ui.action(this, "Try Android player", false, v -> tryNativeFallback());
        nativeFallback.setVisibility(browserMode ? View.VISIBLE : View.GONE);
        content.addView(nativeFallback);
        if (browserMode) {
            seek.setVisibility(View.GONE); times.setVisibility(View.GONE); controls.setVisibility(View.GONE);
            hint.setText("Sandboxed browser player · verified torrent pieces stream here and save to Offline.");
            hint.setVisibility(View.VISIBLE);
        }
        if (!landscape) {
            Ui.gap(content, 24);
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
            content.addView(actions);
            if (film != null) {
                Ui.gap(content, 9);
                content.addView(Ui.action(this, "Other sources for " + film.title, false, v -> FilmActivity.show(this, film)));
            }
            Ui.gap(content, 8);
        }
    }

    private void updateMovieBrowser() {
        if (!browserMode || browserPlayer == null || browserLoaded || stageLabel == null) return;
        MediaEntry current = store.get(mediaId);
        if (current == null) { showBrowserFailure("This movie is no longer in the Library."); return; }
        entry = current;
        if (!browserFailure.isEmpty()) { showBrowserFailure(browserFailure); return; }
        if (store.isOffline(entry)) { loadMovieBrowser(); return; }
        if (entry.transfer >= 0) {
            long bytes = Downloads.received(store, entry);
            if (bytes > 0 && TorrentJobs.streaming(entry)) { loadMovieBrowser(); return; }
            stageLabel.setText(bytes > 0 ? "WAITING FOR VERIFIED VIDEO PIECES" : "WAITING FOR TORRENT DATA");
            hint.setText(bytes > 0 ? "Preparing the browser stream · " + Ui.bytes(bytes) + " verified" : "Waiting for a seeder. The exact selected movie will stream as verified pieces arrive.");
            hint.setTextColor(Ui.MUTED); hint.setVisibility(View.VISIBLE);
            return;
        }
        if (entry.transferError != null) { showBrowserFailure(entry.transferError); return; }
        stageLabel.setText("QUEUING TORRENT");
        hint.setText("Starting the exact selected movie transfer…"); hint.setTextColor(Ui.MUTED); hint.setVisibility(View.VISIBLE);
    }

    private void loadMovieBrowser() {
        if (!browserMode || browserPlayer == null || browserLoaded) return;
        try {
            TorrentMeta.Item item = TorrentJobs.selectedFile(this, entry);
            String html;
            try (java.io.InputStream input = getAssets().open("v90-mobile/movie-player.html")) {
                html = new String(TorrentMeta.slurp(input, 24 * 1024), StandardCharsets.UTF_8);
            }
            String source = "/player-stream/" + mediaId;
            String resume = String.format(Locale.ROOT, "%.3f", Math.max(0, entry.positionMs) / 1000.0);
            html = html.replace("__BBX_MEDIA_PATH__", source).replace("__BBX_START_SECONDS__", resume);
            browserLoaded = true;
            browserStartedAt = android.os.SystemClock.elapsedRealtime();
            browserPlayer.setVisibility(View.VISIBLE);
            video.setVisibility(View.GONE);
            art.setVisibility(View.GONE);
            stageLabel.setVisibility(View.GONE);
            stage.setKeepScreenOn(true);
            hint.setText("Browser player · " + mimeType(item.name) + " · only verified torrent bytes are served.");
            hint.setTextColor(Ui.MUTED); hint.setVisibility(View.VISIBLE);
            browserPlayer.loadDataWithBaseURL("https://blackbox.invalid/player/", html, "text/html", "UTF-8", null);
        } catch (IOException | RuntimeException failed) {
            showBrowserFailure(failed.getMessage() == null ? "Couldn't open the verified movie stream." : failed.getMessage());
        }
    }

    private void showBrowserFailure(String reason) {
        browserFailure = reason;
        browserError = true;
        if (stageLabel != null) {
            stageLabel.setText("STREAM NOT READY"); stageLabel.setVisibility(View.VISIBLE);
        }
        if (hint != null) {
            hint.setText(reason); hint.setTextColor(Ui.RED); hint.setVisibility(View.VISIBLE);
        }
        if (nativeFallback != null) nativeFallback.setVisibility(View.VISIBLE);
    }

    private void showBrowserFallback() {
        if (nativeFallback != null) nativeFallback.setVisibility(View.VISIBLE);
        if (hint != null) {
            hint.setText(browserFailure.isEmpty() ? "The browser could not render this video. Try the Android player." : browserFailure);
            hint.setTextColor(Ui.RED); hint.setVisibility(View.VISIBLE);
        }
    }

    private void tryNativeFallback() {
        if (!browserMode) return;
        browserMode = false;
        browserLoaded = false;
        browserError = false;
        stage.setKeepScreenOn(false);
        if (browserPlayer != null) {
            browserPlayer.evaluateJavascript("window.bbxPlayerPause && window.bbxPlayerPause()", null);
            browserPlayer.stopLoading();
            browserPlayer.onPause();
            browserPlayer.setVisibility(View.GONE);
        }
        video.setVisibility(View.INVISIBLE); art.setVisibility(View.VISIBLE);
        stageLabel.setText("OPENING MEDIA"); stageLabel.setVisibility(View.VISIBLE);
        seek.setVisibility(View.VISIBLE); times.setVisibility(View.VISIBLE); controls.setVisibility(View.VISIBLE);
        nativeFallback.setVisibility(View.GONE);
        hint.setText("Trying the Android player for this verified file…"); hint.setTextColor(Ui.MUTED); hint.setVisibility(View.VISIBLE);
        if (engine != null) tryOpen();
    }

    private void pollMovieBrowser() {
        if (!browserMode || !browserLoaded || browserPlayer == null) return;
        browserPlayer.evaluateJavascript("window.bbxPlayerState ? window.bbxPlayerState() : null", value -> {
            if (!browserMode || isFinishing() || value == null || "null".equals(value)) return;
            try {
                org.json.JSONObject state = new org.json.JSONObject(value);
                int error = state.optInt("error");
                double seconds = state.optDouble("currentTime");
                boolean paused = state.optBoolean("paused", true);
                if (error > 0) {
                    browserError = true;
                    browserFailure = error == 3 || error == 4
                            ? "The sandbox browser could not decode this video format. Try the Android player or choose another file."
                            : "The browser stream stopped. Check torrent progress and retry.";
                    showBrowserFallback();
                }
                stage.setKeepScreenOn(!paused && error == 0);
                if (!browserCompleted && seconds > 0) {
                    if (browserLastPersist == 0 || android.os.SystemClock.elapsedRealtime() - browserLastPersist >= 5000) {
                        MediaEntry current = store.get(mediaId);
                        if (current != null) store.played(current, Math.round(seconds * 1000));
                        browserLastPersist = android.os.SystemClock.elapsedRealtime();
                    }
                }
                if (!browserError && seconds < 0.05 && android.os.SystemClock.elapsedRealtime() - browserStartedAt > 18000) {
                    browserError = true;
                    browserFailure = "The browser hasn't rendered a frame yet. Check torrent progress or try the Android player.";
                    showBrowserFallback();
                }
                double duration = state.optDouble("duration");
                if (duration > 0 && seconds >= duration - 0.5 && !browserCompleted) {
                    MediaEntry current = store.get(mediaId);
                    if (current != null) store.played(current, 0);
                    browserCompleted = true;
                }
            } catch (org.json.JSONException ignored) { }
        });
    }

    private boolean isPlayerOrigin(Uri uri) {
        return uri != null && "https".equals(uri.getScheme()) && "blackbox.invalid".equals(uri.getHost())
                && uri.getPort() == -1 && uri.getUserInfo() == null;
    }

    private WebResourceResponse movieResponse(WebResourceRequest request) {
        Uri uri = request.getUrl();
        if (!"GET".equals(request.getMethod()) || !isPlayerOrigin(uri)) return response(403, "Forbidden", "text/plain", "Blocked");
        java.util.regex.Matcher route = java.util.regex.Pattern.compile("/player-stream/([a-f0-9]{64})").matcher(uri.getEncodedPath());
        if (request.isForMainFrame() || !browserMode || !route.matches() || mediaId == null
                || !mediaId.equals(route.group(1))) return response(404, "Not Found", "text/plain", "No movie stream");
        MediaBytes bytes = null;
        try {
            MediaEntry current = store.get(mediaId);
            if (current == null || !current.torrent()) return response(404, "Not Found", "text/plain", "Movie removed");
            TorrentMeta.Item item = TorrentJobs.selectedFile(this, current);
            if (store.isOffline(current)) bytes = new FileMediaBytes(store.offline(current));
            else if (current.transfer >= 0) {
                try { bytes = TorrentJobs.open(current); }
                catch (IOException notReady) {
                    current = store.get(mediaId);
                    if (current != null && store.isOffline(current)) bytes = new FileMediaBytes(store.offline(current));
                    else throw notReady;
                }
            }
            if (bytes == null || bytes.size() != item.length) throw new IOException("The verified movie bytes are not ready yet.");
            String rangeHeader = null;
            for (Map.Entry<String, String> header : request.getRequestHeaders().entrySet())
                if ("Range".equalsIgnoreCase(header.getKey())) { rangeHeader = header.getValue(); break; }
            MediaRange range = MediaRange.parse(rangeHeader, bytes.size());
            if (range == null) {
                long total = bytes.size(); bytes.close(); bytes = null;
                Map<String, String> invalid = mediaHeaders(); invalid.put("Content-Range", "bytes */" + total);
                return new WebResourceResponse(mimeType(item.name), null, 416, "Range Not Satisfiable", invalid, new ByteArrayInputStream(new byte[0]));
            }
            Map<String, String> headers = mediaHeaders();
            headers.put("Content-Length", Long.toString(range.length));
            if (range.partial) headers.put("Content-Range", range.contentRange());
            WebResourceResponse result = new WebResourceResponse(mimeType(item.name), null, range.partial ? 206 : 200,
                    range.partial ? "Partial Content" : "OK", headers, range.open(bytes));
            bytes = null; // The response stream owns the reader from this point.
            return result;
        } catch (IOException | RuntimeException failed) {
            return response(503, "Service Unavailable", "text/plain", failed.getMessage() == null ? "Movie stream unavailable" : failed.getMessage());
        } finally {
            if (bytes != null) try { bytes.close(); } catch (IOException ignored) { }
        }
    }

    private static Map<String, String> mediaHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Accept-Ranges", "bytes"); headers.put("Cache-Control", "no-store");
        headers.put("X-Content-Type-Options", "nosniff"); headers.put("Cross-Origin-Resource-Policy", "same-origin");
        return headers;
    }

    private static WebResourceResponse response(int status, String reason, String mime, String message) {
        byte[] data = message.getBytes(StandardCharsets.UTF_8);
        Map<String, String> headers = new HashMap<>(); headers.put("Content-Length", Integer.toString(data.length));
        headers.put("Cache-Control", "no-store"); headers.put("X-Content-Type-Options", "nosniff");
        return new WebResourceResponse(mime, "UTF-8", status, reason, headers, new ByteArrayInputStream(data));
    }

    private static String mimeType(String filename) {
        String lower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        String extension = dot < 0 ? "" : lower.substring(dot + 1);
        switch (extension) {
            case "m4v": case "mov": return "video/mp4";
            case "mp4": return "video/mp4";
            case "webm": return "video/webm";
            case "mkv": return "video/x-matroska";
            case "3gp": return "video/3gpp";
            case "avi": return "video/x-msvideo";
            case "mpeg": case "mpg": return "video/mpeg";
            case "ts": return "video/mp2t";
            default: return "application/octet-stream";
        }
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
        if (engine == null || !engine.video()) return;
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
        if (browserMode) {
            if (video != null) video.setVisibility(View.GONE);
            if (browserPlayer != null) browserPlayer.setVisibility(browserLoaded ? View.VISIBLE : View.GONE);
            art.setVisibility(browserLoaded ? View.GONE : View.VISIBLE);
            stageLabel.setVisibility(browserLoaded && !browserError ? View.GONE : View.VISIBLE);
            if (browserError) stageLabel.setText("BROWSER PLAYER NEEDS HELP");
            else if (!browserLoaded && entry != null && entry.transfer >= 0 && TorrentJobs.received(entry) > 0)
                stageLabel.setText("WAITING FOR VERIFIED VIDEO PIECES");
            else if (!browserLoaded) stageLabel.setText("OPENING VERIFIED STREAM");
            if (seek != null) seek.setVisibility(View.GONE);
            if (times != null) times.setVisibility(View.GONE);
            if (controls != null) controls.setVisibility(View.GONE);
            return;
        }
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
        play.setText(error != null ? "Retry" : busy ? "Opening…" : playing ? "Pause" : ready && engine.ended() ? "Replay" : "Play");
        stageLabel.setVisibility(picture && !engine.buffering() ? View.GONE : View.VISIBLE);
        stageLabel.setText(error != null ? "CAN'T PLAY" : busy ? "OPENING MEDIA" : ready && engine.buffering() ? "BUFFERING"
                : ready && !picture ? "AUDIO" : "PLAYER");
        String text = error != null ? error : waitingTorrent ? "Waiting for verified torrent pieces…" : busy ? "Opening in the Android player…" : ready && engine.buffering() ? "Buffering…"
                : ready && duration <= 0 ? "This stream has no seekable timeline." : ready && !picture
                ? engine.inBackgroundSession() ? "Audio can continue while you use other apps."
                : "Audio will pause when you leave the player." : "";
        hint.setText(text);
        hint.setTextColor(error == null ? Ui.MUTED : Ui.RED);
        hint.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private static void setEnabled(View view, boolean enabled) { view.setEnabled(enabled); view.setAlpha(enabled ? 1f : .48f); }

    private void updateLibrary() {
        MediaEntry fresh = store.get(mediaId);
        if (fresh == null) return;
        entry = fresh;
        if (title == null) return;
        title.setText(entry.title);
        boolean downloaded = store.isOffline(entry);
        meta.setText(entry.kind.badge + "  /  " + (entry.bundled() ? "ON-DEVICE SAMPLE" : downloaded ? "OFFLINE COPY"
                : MediaSources.hls(entry.source) ? "HLS STREAM" : entry.sourceLabel()));
        save.setText(entry.saved ? "✓ In Library" : "Save to Library");
        if (entry.bundled()) { offline.setText("Built in"); setEnabled(offline, false); }
        else if (downloaded) { offline.setText("✓ Offline copy"); setEnabled(offline, true); }
        else if (entry.transfer >= 0) {
            long size = Downloads.received(store, entry);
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
        if (browserPlayer != null) {
            browserPlayer.stopLoading();
            browserPlayer.loadUrl("about:blank");
            browserPlayer.destroy();
            browserPlayer = null;
        }
        super.onDestroy();
    }
}
