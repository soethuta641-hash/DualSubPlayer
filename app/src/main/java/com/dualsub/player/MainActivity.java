package com.dualsub.player;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.PendingIntent;
import android.app.RecoverableSecurityException;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;
import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.util.VLCVideoLayout;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final String ASSET_HOST = "appassets.androidplatform.net";
    private static final String APP_URL = "https://" + ASSET_HOST + "/assets/index.html";
    private static final String PREFS_NAME = "dualsub_prefs";
    private static final String KEY_SUB_TREE = "linked_sub_tree_uri";

    private FrameLayout rootContainer;
    private VLCVideoLayout vlcLayout;
    private WebView webView;
    private WebView printWebView;
    private WebViewAssetLoader assetLoader;
    private LocalMediaServer mediaServer;
    private final ExecutorService bgExec = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    // Native LibVLC Engine (universal format, audio track & subtitle track support)
    private LibVLC libVLC;
    private MediaPlayer vlcPlayer;
    private ParcelFileDescriptor currentPfd;
    private boolean vlcViewsAttached = false;
    private long currentMediaId = -1L;
    private Uri currentVideoUri = null;
    private long pendingSeekMs = 0L;
    private long resumePositionMs = 0L;
    private int resumeAudioTrack = Integer.MIN_VALUE;
    private int resumeSpuTrack = Integer.MIN_VALUE;
    private int pendingRestoreAudioTrack = Integer.MIN_VALUE;
    private int pendingRestoreSpuTrack = Integer.MIN_VALUE;
    private boolean needsSurfaceReload = false;
    private boolean isReloadingSurface = false;
    private boolean pendingPauseAfterReload = false;
    private String savedFitMode = "contain";
    private String savedAspect = "auto";
    private String savedCrop = "none";
    private float savedZoom = 1.0f;
    private int currentVolumePct = 100;
    private float currentRate = 1.0f;
    private long lastTimePushMs = 0L;
    private final Runnable pushTracksRunnable = this::pushVlcTracksNow;
    private final Runnable reloadVlcRunnable = this::reloadVlcAfterSurfaceRestore;
    private final Runnable pauseAfterReloadRunnable = () -> {
        if (pendingPauseAfterReload && vlcPlayer != null) {
            pendingPauseAfterReload = false;
            if (vlcPlayer.isPlaying()) vlcPlayer.pause();
            vlcPlayer.setVolume(currentVolumePct);
        }
    };
    private final Runnable clearReloadFlagRunnable = () -> {
        isReloadingSurface = false;
        if (pendingPauseAfterReload && vlcPlayer != null) {
            pendingPauseAfterReload = false;
            if (vlcPlayer.isPlaying()) vlcPlayer.pause();
            vlcPlayer.setVolume(currentVolumePct);
        }
    };

    private View customFullscreenView;
    private WebChromeClient.CustomViewCallback customViewCallback;
    private ValueCallback<Uri[]> filePathCallback;
    private boolean isPlayerMode = false;
    private String pendingCsvContent;

    // Pending Scoped Storage rename/delete state
    private long pendingRenameId = -1L;
    private String pendingRenameName = null;
    private long pendingDeleteId = -1L;
    private final ArrayList<Long> pendingDeleteQueue = new ArrayList<>();
    private int pendingDeleteDoneCount = 0;
    private int pendingDeleteRequestedCount = 0;
    private Runnable pendingStorageAction = null;

    private ActivityResultLauncher<Intent> fileChooserLauncher;
    private ActivityResultLauncher<Intent> manualVlcVideoLauncher;
    private ActivityResultLauncher<Intent> createCsvLauncher;
    private ActivityResultLauncher<String> permissionLauncher;
    private ActivityResultLauncher<String> writePermLauncher;
    private ActivityResultLauncher<Intent> folderPickerLauncher;
    private ActivityResultLauncher<IntentSenderRequest> writeRequestLauncher;
    private ActivityResultLauncher<IntentSenderRequest> deleteRequestLauncher;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        setTheme(R.style.Theme_DualSubPlayer);
        super.onCreate(savedInstanceState);

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        mediaServer = new LocalMediaServer(this);
        try {
            mediaServer.start();
        } catch (IOException e) {
            Toast.makeText(this, "Local media server error", Toast.LENGTH_LONG).show();
        }

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.parseColor("#0e0e11"));
        getWindow().setNavigationBarColor(Color.parseColor("#0e0e11"));
        applySystemBrightness();
        WindowInsetsControllerCompat insetsCtrl =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (insetsCtrl != null) {
            insetsCtrl.setAppearanceLightStatusBars(false);
            insetsCtrl.setAppearanceLightNavigationBars(false);
        }

        rootContainer = new FrameLayout(this);
        rootContainer.setBackgroundColor(Color.parseColor("#000000"));
        rootContainer.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        // Bottom layer: Native LibVLC video + native subtitle surface (ALL formats)
        vlcLayout = new VLCVideoLayout(this);
        vlcLayout.setBackgroundColor(Color.BLACK);
        vlcLayout.setVisibility(View.GONE);
        vlcLayout.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        rootContainer.addView(vlcLayout);

        // Top layer: Transparent WebView hosting Library UI + Player floating overlay + DualSub
        webView = new WebView(this);
        webView.setBackgroundColor(Color.TRANSPARENT);
        webView.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        rootContainer.addView(webView);
        setContentView(rootContainer);

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer, (v, windowInsets) -> {
            if (isPlayerMode || customFullscreenView != null) {
                v.setPadding(0, 0, 0, 0);
            } else {
                Insets bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            }
            return windowInsets;
        });

        initLibVlc();
        registerLaunchers();
        configureWebView();
        setupBackNavigation();

        if (savedInstanceState == null) {
            webView.loadUrl(APP_URL);
        } else {
            webView.restoreState(savedInstanceState);
        }
    }

    private String copyAssetFont(String assetRelPath, String outName) {
        File outFile = new File(getFilesDir(), outName);
        if (outFile.exists() && outFile.length() > 0) {
            return outFile.getAbsolutePath();
        }
        try (InputStream is = getAssets().open(assetRelPath);
             FileOutputStream fos = new FileOutputStream(outFile)) {
            byte[] buf = new byte[16384];
            int r;
            while ((r = is.read(buf)) != -1) fos.write(buf, 0, r);
            return outFile.getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }

    private void initLibVlc() {
        try {
            ArrayList<String> opts = new ArrayList<>();
            opts.add("--subsdec-encoding=UTF-8");
            opts.add("--freetype-rel-fontsize=18");
            opts.add("--no-drop-late-frames");
            opts.add("--no-skip-frames");
            String padaukPath = copyAssetFont("fonts/Padauk-Regular.ttf", "Padauk-Regular.ttf");
            if (padaukPath != null) {
                opts.add("--freetype-font=" + padaukPath);
            }
            libVLC = new LibVLC(this, opts);
            vlcPlayer = new MediaPlayer(libVLC);
            vlcPlayer.setEventListener(event -> {
                switch (event.type) {
                    case MediaPlayer.Event.Playing:
                        mainHandler.post(() -> {
                            if (pendingSeekMs > 0) {
                                vlcPlayer.setTime(pendingSeekMs);
                                resumePositionMs = pendingSeekMs;
                                pendingSeekMs = 0L;
                            }
                            vlcPlayer.setRate(currentRate);
                            applySavedVlcVideoStyle();
                            vlcPlayer.updateVideoSurfaces();
                            if (pendingPauseAfterReload) {
                                vlcPlayer.setVolume(0);
                                isReloadingSurface = false;
                                mainHandler.removeCallbacks(clearReloadFlagRunnable);
                                mainHandler.removeCallbacks(pauseAfterReloadRunnable);
                                mainHandler.postDelayed(pauseAfterReloadRunnable, 280);
                                pushVlcState(false, false, false);
                            } else {
                                isReloadingSurface = false;
                                mainHandler.removeCallbacks(clearReloadFlagRunnable);
                                vlcPlayer.setVolume(currentVolumePct);
                                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                                pushVlcState(true, false, false);
                            }
                            schedulePushTracks();
                        });
                        break;
                    case MediaPlayer.Event.Paused:
                        mainHandler.post(() -> {
                            if (!pendingPauseAfterReload) {
                                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                                pushVlcState(false, false, false);
                            }
                        });
                        break;
                    case MediaPlayer.Event.Stopped:
                        mainHandler.post(() -> {
                            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                            if (!isReloadingSurface) {
                                pushVlcState(false, false, false);
                            }
                        });
                        break;
                    case MediaPlayer.Event.EndReached:
                        mainHandler.post(() -> {
                            cancelPendingAutoPause();
                            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                            pushVlcState(false, true, false);
                        });
                        break;
                    case MediaPlayer.Event.EncounteredError:
                        mainHandler.post(() -> {
                            cancelPendingAutoPause();
                            isReloadingSurface = false;
                            mainHandler.removeCallbacks(clearReloadFlagRunnable);
                            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                            pushVlcState(false, false, true);
                        });
                        break;
                    case MediaPlayer.Event.TimeChanged:
                    case MediaPlayer.Event.LengthChanged:
                        long now = System.currentTimeMillis();
                        if (!isReloadingSurface && (now - lastTimePushMs >= 120 || event.type == MediaPlayer.Event.LengthChanged)) {
                            lastTimePushMs = now;
                            mainHandler.post(() -> {
                                if (!isReloadingSurface) {
                                    boolean uiPlaying = !pendingPauseAfterReload && vlcPlayer.isPlaying();
                                    pushVlcState(uiPlaying, false, false);
                                }
                            });
                        }
                        break;
                    case MediaPlayer.Event.Vout:
                    case MediaPlayer.Event.ESAdded:
                    case MediaPlayer.Event.ESDeleted:
                    case MediaPlayer.Event.ESSelected:
                        schedulePushTracks();
                        break;
                }
            });
        } catch (Exception e) {
            Toast.makeText(this, "VLC engine failed to initialize", Toast.LENGTH_LONG).show();
        }
    }

    private void schedulePushTracks() {
        mainHandler.removeCallbacks(pushTracksRunnable);
        mainHandler.postDelayed(pushTracksRunnable, 160);
    }

    private void resetVlcResumeState(long startMs) {
        mainHandler.removeCallbacks(reloadVlcRunnable);
        cancelPendingAutoPause();
        isReloadingSurface = false;
        needsSurfaceReload = false;
        resumePositionMs = Math.max(0L, startMs);
        resumeAudioTrack = Integer.MIN_VALUE;
        resumeSpuTrack = Integer.MIN_VALUE;
        pendingRestoreAudioTrack = Integer.MIN_VALUE;
        pendingRestoreSpuTrack = Integer.MIN_VALUE;
    }

    private void cancelPendingAutoPause() {
        mainHandler.removeCallbacks(pauseAfterReloadRunnable);
        mainHandler.removeCallbacks(clearReloadFlagRunnable);
        if (pendingPauseAfterReload) {
            pendingPauseAfterReload = false;
            if (vlcPlayer != null) vlcPlayer.setVolume(currentVolumePct);
        }
        isReloadingSurface = false;
    }

    private void applySavedVlcVideoStyle() {
        if (vlcPlayer == null) return;
        try {
            boolean hasCrop = (savedCrop != null && !savedCrop.isEmpty() && !"none".equals(savedCrop));
            if ("cover".equals(savedFitMode) || hasCrop) {
                vlcPlayer.setVideoScale(MediaPlayer.ScaleType.SURFACE_FIT_SCREEN);
            } else if ("fill".equals(savedFitMode)) {
                vlcPlayer.setVideoScale(MediaPlayer.ScaleType.SURFACE_FILL);
            } else {
                vlcPlayer.setVideoScale(MediaPlayer.ScaleType.SURFACE_BEST_FIT);
            }
            vlcPlayer.setAspectRatio((savedAspect == null || savedAspect.isEmpty() || "auto".equals(savedAspect)) ? null : savedAspect);
            vlcPlayer.setScale(Math.abs(savedZoom - 1.0f) < 0.02f ? 0f : savedZoom);
        } catch (Exception ignored) {
        }
    }

    private void reloadVlcAfterSurfaceRestore() {
        if (!isPlayerMode || vlcPlayer == null || libVLC == null || currentVideoUri == null) return;
        isReloadingSurface = true;
        pendingPauseAfterReload = true;
        mainHandler.removeCallbacks(clearReloadFlagRunnable);
        mainHandler.postDelayed(clearReloadFlagRunnable, 1800);
        pendingRestoreAudioTrack = resumeAudioTrack;
        pendingRestoreSpuTrack = resumeSpuTrack;
        vlcLayout.setVisibility(View.VISIBLE);
        openUriInVlc(currentVideoUri, currentMediaId, resumePositionMs, true);
        webView.setBackgroundColor(Color.TRANSPARENT);
        webView.bringToFront();
        webView.invalidate();
    }

    private void pushVlcState(boolean playing, boolean ended, boolean error) {
        if (webView == null || vlcPlayer == null || !isPlayerMode) return;
        try {
            long timeMs = Math.max(0L, vlcPlayer.getTime());
            if (pendingSeekMs > 0 && timeMs < 500) {
                timeMs = pendingSeekMs;
            }
            JSONObject o = new JSONObject();
            o.put("timeMs", timeMs);
            o.put("lengthMs", Math.max(0L, vlcPlayer.getLength()));
            o.put("playing", playing);
            o.put("ended", ended);
            o.put("error", error);
            webView.evaluateJavascript(
                    "window.__onVlcState && window.__onVlcState(" + JSONObject.quote(o.toString()) + ");",
                    null
            );
        } catch (Exception ignored) {
        }
    }

    private void pushVlcTracksNow() {
        if (webView == null || vlcPlayer == null || !isPlayerMode) return;
        try {
            JSONArray audio = new JSONArray();
            MediaPlayer.TrackDescription[] aTracks = vlcPlayer.getAudioTracks();
            int curA = vlcPlayer.getAudioTrack();
            if (pendingRestoreAudioTrack != Integer.MIN_VALUE && aTracks != null && aTracks.length > 0) {
                for (MediaPlayer.TrackDescription td : aTracks) {
                    if (td.id == pendingRestoreAudioTrack) {
                        if (curA != pendingRestoreAudioTrack) {
                            vlcPlayer.setAudioTrack(pendingRestoreAudioTrack);
                            curA = pendingRestoreAudioTrack;
                        }
                        pendingRestoreAudioTrack = Integer.MIN_VALUE;
                        break;
                    }
                }
            }
            if (aTracks != null) {
                for (MediaPlayer.TrackDescription td : aTracks) {
                    JSONObject o = new JSONObject();
                    o.put("id", td.id);
                    o.put("name", td.name != null ? td.name : ("Track " + td.id));
                    o.put("active", td.id == curA);
                    audio.put(o);
                }
            }

            JSONArray subs = new JSONArray();
            MediaPlayer.TrackDescription[] sTracks = vlcPlayer.getSpuTracks();
            int curS = vlcPlayer.getSpuTrack();
            if (pendingRestoreSpuTrack != Integer.MIN_VALUE && sTracks != null && sTracks.length > 0) {
                for (MediaPlayer.TrackDescription td : sTracks) {
                    if (td.id == pendingRestoreSpuTrack) {
                        if (curS != pendingRestoreSpuTrack) {
                            vlcPlayer.setSpuTrack(pendingRestoreSpuTrack);
                            curS = pendingRestoreSpuTrack;
                        }
                        pendingRestoreSpuTrack = Integer.MIN_VALUE;
                        break;
                    }
                }
            }
            if (sTracks != null) {
                for (MediaPlayer.TrackDescription td : sTracks) {
                    JSONObject o = new JSONObject();
                    o.put("id", td.id);
                    o.put("name", td.name != null ? td.name : ("Track " + td.id));
                    o.put("active", td.id == curS);
                    subs.put(o);
                }
            }

            JSONObject root = new JSONObject();
            root.put("audio", audio);
            root.put("subtitles", subs);
            root.put("activeAudio", curA);
            root.put("activeSpu", curS);
            webView.evaluateJavascript(
                    "window.__onVlcTracksChanged && window.__onVlcTracksChanged("
                            + JSONObject.quote(root.toString()) + ");",
                    null
            );
        } catch (Exception ignored) {
        }
    }

    private void openUriInVlc(Uri uri, long mediaId, long startMs, boolean silentReloadFrame) {
        if (vlcPlayer == null || libVLC == null) {
            Toast.makeText(this, "VLC engine not ready", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            vlcPlayer.stop();
            closeCurrentPfd();
            currentMediaId = mediaId;
            currentVideoUri = uri;
            pendingSeekMs = Math.max(0L, startMs);
            resumePositionMs = pendingSeekMs;

            vlcLayout.setVisibility(View.VISIBLE);
            if (!vlcViewsAttached) {
                vlcPlayer.attachViews(vlcLayout, null, true, false);
                vlcViewsAttached = true;
            }
            applySavedVlcVideoStyle();

            currentPfd = getContentResolver().openFileDescriptor(uri, "r");
            if (currentPfd == null) {
                isReloadingSurface = false;
                pendingPauseAfterReload = false;
                Toast.makeText(this, "Cannot open video file", Toast.LENGTH_SHORT).show();
                return;
            }
            Media media = new Media(libVLC, currentPfd.getFileDescriptor());
            media.setHWDecoderEnabled(true, false);
            vlcPlayer.setMedia(media);
            media.release();
            vlcPlayer.setVolume(silentReloadFrame ? 0 : currentVolumePct);
            vlcPlayer.setRate(currentRate);
            vlcPlayer.play();
            schedulePushTracks();
        } catch (Exception e) {
            isReloadingSurface = false;
            pendingPauseAfterReload = false;
            Toast.makeText(this, "Failed to play video: " + e.getMessage(), Toast.LENGTH_LONG).show();
            pushVlcState(false, false, true);
        }
    }

    private void closeCurrentPfd() {
        if (currentPfd != null) {
            try {
                currentPfd.close();
            } catch (IOException ignored) {
            }
            currentPfd = null;
        }
    }

    private void stopVlcPlayback() {
        mainHandler.removeCallbacks(pushTracksRunnable);
        mainHandler.removeCallbacks(reloadVlcRunnable);
        cancelPendingAutoPause();
        if (vlcPlayer != null) {
            try {
                vlcPlayer.setVolume(currentVolumePct);
                vlcPlayer.stop();
                if (vlcViewsAttached) {
                    vlcPlayer.detachViews();
                    vlcViewsAttached = false;
                }
            } catch (Exception ignored) {
            }
        }
        closeCurrentPfd();
        currentMediaId = -1L;
        currentVideoUri = null;
        pendingSeekMs = 0L;
        resumePositionMs = 0L;
        resumeAudioTrack = Integer.MIN_VALUE;
        resumeSpuTrack = Integer.MIN_VALUE;
        pendingRestoreAudioTrack = Integer.MIN_VALUE;
        pendingRestoreSpuTrack = Integer.MIN_VALUE;
        needsSurfaceReload = false;
        isReloadingSurface = false;
        pendingPauseAfterReload = false;
        vlcLayout.setVisibility(View.GONE);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // Reset screen brightness to system default when returning to library
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
    }

    private String requiredVideoPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return Manifest.permission.READ_MEDIA_VIDEO;
        }
        return Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private boolean hasVideoPermissionInternal() {
        return ContextCompat.checkSelfPermission(this, requiredVideoPermission())
                == PackageManager.PERMISSION_GRANTED;
    }

    private void registerLaunchers() {
        permissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(),
                granted -> {
                    webView.evaluateJavascript(
                            "window.__onPermissionResult && window.__onPermissionResult(" + granted + ");",
                            null
                    );
                    if (granted) scanVideosInBackground();
                }
        );

        writePermLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(),
                granted -> {
                    Runnable action = pendingStorageAction;
                    pendingStorageAction = null;
                    if (granted && action != null) action.run();
                    else if (!granted) Toast.makeText(this, "Storage write permission required", Toast.LENGTH_SHORT).show();
                }
        );

        writeRequestLauncher = registerForActivityResult(
                new ActivityResultContracts.StartIntentSenderForResult(),
                result -> {
                    if (result.getResultCode() == Activity.RESULT_OK && pendingRenameId > 0 && pendingRenameName != null) {
                        performMediaStoreRename(pendingRenameId, pendingRenameName, false);
                    }
                    pendingRenameId = -1L;
                    pendingRenameName = null;
                }
        );

        deleteRequestLauncher = registerForActivityResult(
                new ActivityResultContracts.StartIntentSenderForResult(),
                result -> {
                    if (result.getResultCode() == Activity.RESULT_OK) {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && pendingDeleteId > 0) {
                            performMediaStoreDeleteSingleApproved(pendingDeleteId);
                        } else {
                            int count = Math.max(1, pendingDeleteRequestedCount);
                            pendingDeleteRequestedCount = 0;
                            pendingDeleteQueue.clear();
                            pendingDeleteId = -1L;
                            notifyVideosDeleted(count);
                        }
                    } else {
                        int done = pendingDeleteDoneCount;
                        pendingDeleteQueue.clear();
                        pendingDeleteId = -1L;
                        pendingDeleteDoneCount = 0;
                        pendingDeleteRequestedCount = 0;
                        if (done > 0) notifyVideosDeleted(done);
                    }
                }
        );

        folderPickerLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                        Uri treeUri = result.getData().getData();
                        if (treeUri != null) {
                            try {
                                int flags = result.getData().getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION;
                                getContentResolver().takePersistableUriPermission(treeUri,
                                        flags != 0 ? flags : Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            } catch (Exception ignored) {
                            }
                            prefs.edit().putString(KEY_SUB_TREE, treeUri.toString()).apply();
                            Toast.makeText(this, "Subtitle folder linked", Toast.LENGTH_SHORT).show();
                            webView.evaluateJavascript(
                                    "window.__onSubFolderChanged && window.__onSubFolderChanged("
                                            + JSONObject.quote(getLinkedFolderLabel()) + ");",
                                    null
                            );
                            scanVideosInBackground();
                        }
                    }
                }
        );

        manualVlcVideoLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                        Uri uri = result.getData().getData();
                        if (uri != null) {
                            String name = queryDisplayName(uri);
                            long size = queryFileSize(uri);
                            String title = stripExtension(name);
                            String key = name + "::" + size;
                            isPlayerMode = true;
                            resetVlcResumeState(0L);
                            applySystemBarsForPlayer(true);
                            webView.evaluateJavascript(
                                    "window.__onManualVlcOpen && window.__onManualVlcOpen("
                                            + JSONObject.quote(title) + ","
                                            + JSONObject.quote(key) + ");",
                                    null
                            );
                            openUriInVlc(uri, -1L, 0L, false);
                        }
                    }
                }
        );

        fileChooserLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (filePathCallback == null) return;
                    Uri[] results = null;
                    if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                        Intent data = result.getData();
                        if (data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                            int count = data.getClipData().getItemCount();
                            results = new Uri[count];
                            for (int i = 0; i < count; i++) results[i] = data.getClipData().getItemAt(i).getUri();
                        } else if (data.getData() != null) {
                            results = new Uri[]{data.getData()};
                        }
                    }
                    filePathCallback.onReceiveValue(results);
                    filePathCallback = null;
                }
        );

        createCsvLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    String content = pendingCsvContent;
                    pendingCsvContent = null;
                    if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null && content != null) {
                        Uri uri = result.getData().getData();
                        if (uri != null) {
                            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                                if (os != null) {
                                    os.write(content.getBytes(StandardCharsets.UTF_8));
                                    Toast.makeText(this, "Saved successfully", Toast.LENGTH_SHORT).show();
                                }
                            } catch (Exception e) {
                                Toast.makeText(this, "Failed to save file", Toast.LENGTH_SHORT).show();
                            }
                        }
                    }
                }
        );
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last != null ? last : "Video";
    }

    private long queryFileSize(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getLong(0);
        } catch (Exception ignored) {
        }
        return 0L;
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private String getLinkedFolderLabel() {
        String raw = prefs.getString(KEY_SUB_TREE, "");
        if (raw == null || raw.isEmpty()) return "";
        try {
            String docId = DocumentsContract.getTreeDocumentId(Uri.parse(raw));
            int colon = docId.indexOf(':');
            String rel = colon >= 0 ? docId.substring(colon + 1) : docId;
            return rel.isEmpty() ? "Storage Root" : rel;
        } catch (Exception e) {
            return "Linked Folder";
        }
    }

    private void scanVideosInBackground() {
        if (!hasVideoPermissionInternal()) return;
        String treeUri = prefs.getString(KEY_SUB_TREE, "");
        bgExec.execute(() -> {
            String json = MediaScanner.scanVideosAsJson(getApplicationContext(), treeUri);
            runOnUiThread(() -> {
                if (webView != null) {
                    webView.evaluateJavascript(
                            "window.__onVideosLoaded && window.__onVideosLoaded(" + JSONObject.quote(json) + ");",
                            null
                    );
                }
            });
        });
    }

    // ========== Rename & Delete (Android 7–15 Scoped Storage Compliant) ==========
    private void performMediaStoreRename(long mediaId, String newDisplayName, boolean allowPrompt) {
        Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId);
        ContentResolver resolver = getContentResolver();
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Video.Media.DISPLAY_NAME, newDisplayName);
            cv.put(MediaStore.Video.Media.TITLE, stripExtension(newDisplayName));
            int updated = resolver.update(uri, cv, null, null);
            if (updated > 0) {
                Toast.makeText(this, "Renamed to " + newDisplayName, Toast.LENGTH_SHORT).show();
                webView.evaluateJavascript(
                        "window.__onVideoRenamed && window.__onVideoRenamed("
                                + mediaId + "," + JSONObject.quote(newDisplayName) + ");",
                        null
                );
                scanVideosInBackground();
            } else {
                Toast.makeText(this, "Could not rename video", Toast.LENGTH_SHORT).show();
            }
        } catch (SecurityException se) {
            if (!allowPrompt) {
                Toast.makeText(this, "Permission denied to rename", Toast.LENGTH_SHORT).show();
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    pendingRenameId = mediaId;
                    pendingRenameName = newDisplayName;
                    PendingIntent pi = MediaStore.createWriteRequest(resolver, Collections.singletonList(uri));
                    writeRequestLauncher.launch(new IntentSenderRequest.Builder(pi.getIntentSender()).build());
                } catch (Exception e) {
                    Toast.makeText(this, "Cannot request rename permission", Toast.LENGTH_SHORT).show();
                }
            } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && se instanceof RecoverableSecurityException) {
                pendingRenameId = mediaId;
                pendingRenameName = newDisplayName;
                PendingIntent pi = ((RecoverableSecurityException) se).getUserAction().getActionIntent();
                writeRequestLauncher.launch(new IntentSenderRequest.Builder(pi.getIntentSender()).build());
            } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                pendingStorageAction = () -> performMediaStoreRename(mediaId, newDisplayName, false);
                writePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            } else {
                Toast.makeText(this, "Permission denied to rename", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void applySystemBrightness() {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        if (lp.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            getWindow().setAttributes(lp);
        }
    }

    private static ArrayList<Long> parseIdCsv(String idsCsv) {
        ArrayList<Long> ids = new ArrayList<>();
        if (idsCsv == null || idsCsv.trim().isEmpty()) return ids;
        for (String part : idsCsv.split(",")) {
            try {
                long id = Long.parseLong(part.trim());
                if (id > 0 && !ids.contains(id)) ids.add(id);
            } catch (NumberFormatException ignored) {
            }
        }
        return ids;
    }

    private void performMediaStoreDeleteBatch(ArrayList<Long> ids) {
        if (ids == null || ids.isEmpty()) return;
        ContentResolver resolver = getContentResolver();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ArrayList<Uri> uris = new ArrayList<>();
            for (Long id : ids) {
                uris.add(ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id));
            }
            try {
                pendingDeleteQueue.clear();
                pendingDeleteId = -1L;
                pendingDeleteRequestedCount = uris.size();
                PendingIntent pi = MediaStore.createDeleteRequest(resolver, uris);
                deleteRequestLauncher.launch(new IntentSenderRequest.Builder(pi.getIntentSender()).build());
                return;
            } catch (Exception ignored) {
            }
        }
        pendingDeleteQueue.clear();
        pendingDeleteQueue.addAll(ids);
        pendingDeleteDoneCount = 0;
        pendingDeleteRequestedCount = ids.size();
        processNextQueuedDelete(true);
    }

    private void performMediaStoreDeleteBatch(java.util.List<Long> ids) {
        performMediaStoreDeleteBatch(new ArrayList<>(ids));
    }

    private void processNextQueuedDelete(boolean allowPrompt) {
        ContentResolver resolver = getContentResolver();
        while (!pendingDeleteQueue.isEmpty()) {
            long mediaId = pendingDeleteQueue.get(0);
            Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId);
            try {
                int deleted = resolver.delete(uri, null, null);
                pendingDeleteQueue.remove(0);
                if (deleted > 0) pendingDeleteDoneCount++;
            } catch (SecurityException se) {
                if (!allowPrompt) {
                    pendingDeleteQueue.remove(0);
                    continue;
                }
                if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && se instanceof RecoverableSecurityException) {
                    pendingDeleteId = mediaId;
                    PendingIntent pi = ((RecoverableSecurityException) se).getUserAction().getActionIntent();
                    deleteRequestLauncher.launch(new IntentSenderRequest.Builder(pi.getIntentSender()).build());
                    return;
                } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                    pendingStorageAction = () -> processNextQueuedDelete(false);
                    writePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE);
                    return;
                } else {
                    pendingDeleteQueue.remove(0);
                }
            }
        }
        int done = pendingDeleteDoneCount;
        pendingDeleteDoneCount = 0;
        pendingDeleteId = -1L;
        if (done > 0) notifyVideosDeleted(done);
        else Toast.makeText(this, "Could not delete selected video(s)", Toast.LENGTH_SHORT).show();
    }

    private void performMediaStoreDeleteSingleApproved(long mediaId) {
        Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId);
        try {
            int deleted = getContentResolver().delete(uri, null, null);
            if (deleted > 0) pendingDeleteDoneCount++;
        } catch (SecurityException ignored) {
        }
        pendingDeleteQueue.remove(Long.valueOf(mediaId));
        pendingDeleteId = -1L;
        processNextQueuedDelete(true);
    }

    private void notifyVideosDeleted(int count) {
        String msg = count <= 1 ? "Video deleted" : (count + " videos deleted");
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        scanVideosInBackground();
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureWebView() {
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);

        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");

        this.assetLoader = new WebViewAssetLoader.Builder()
                .setDomain(ASSET_HOST)
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        webView.setWebViewClient(new WebViewClient() {
            @Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (url != null && ASSET_HOST.equals(url.getHost())) return false;
                if (url != null && ("https".equals(url.getScheme()) || "http".equals(url.getScheme()))) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, url));
                    } catch (Exception ignored) {
                    }
                    return true;
                }
                return false;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(
                    WebView view,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams params
            ) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = callback;

                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                intent.setType("*/*");

                try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, "Select Subtitle (.srt / .vtt)"));
                } catch (Exception e) {
                    filePathCallback.onReceiveValue(null);
                    filePathCallback = null;
                    Toast.makeText(MainActivity.this, "Cannot open file picker", Toast.LENGTH_SHORT).show();
                    return false;
                }
                return true;
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customFullscreenView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                customFullscreenView = view;
                customViewCallback = callback;
                rootContainer.addView(view, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                ));
                webView.setVisibility(View.GONE);
                applySystemBarsForPlayer(true);
            }

            @Override
            public void onHideCustomView() {
                hideCustomFullscreen();
            }
        });
    }

    private void hideCustomFullscreen() {
        if (customFullscreenView == null) return;
        rootContainer.removeView(customFullscreenView);
        customFullscreenView = null;
        webView.setVisibility(View.VISIBLE);
        if (customViewCallback != null) {
            customViewCallback.onCustomViewHidden();
            customViewCallback = null;
        }
        applySystemBarsForPlayer(isPlayerMode);
    }

    private void applySystemBarsForPlayer(boolean inPlayer) {
        WindowInsetsControllerCompat ctrl =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (inPlayer) {
            if (ctrl != null) {
                ctrl.setSystemBarsBehavior(
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                );
                ctrl.hide(WindowInsetsCompat.Type.systemBars());
            }
        } else {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            if (ctrl != null) ctrl.show(WindowInsetsCompat.Type.systemBars());
        }
        ViewCompat.requestApplyInsets(rootContainer);
    }

    private void setupBackNavigation() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (customFullscreenView != null) {
                    hideCustomFullscreen();
                    return;
                }
                webView.evaluateJavascript(
                        "(function(){return typeof window.__androidHandleBack==='function'?window.__androidHandleBack():'exit';})()",
                        result -> {
                            if (result == null || !result.contains("handled")) {
                                setEnabled(false);
                                getOnBackPressedDispatcher().onBackPressed();
                                setEnabled(true);
                            }
                        }
                );
            }
        });
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @Override
    protected void onPause() {
        super.onPause();
        cancelPendingAutoPause();
        if (vlcPlayer != null && isPlayerMode && !isReloadingSurface) {
            long t = vlcPlayer.getTime();
            if (t > 0) resumePositionMs = t;
            if (vlcPlayer.getAudioTracksCount() > 0) resumeAudioTrack = vlcPlayer.getAudioTrack();
            if (vlcPlayer.getSpuTracksCount() > 0) resumeSpuTrack = vlcPlayer.getSpuTrack();
        }
        if (vlcPlayer != null && vlcPlayer.isPlaying()) {
            vlcPlayer.pause();
        }
        webView.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        mainHandler.removeCallbacks(reloadVlcRunnable);
        cancelPendingAutoPause();
        if (vlcPlayer != null && isPlayerMode && vlcViewsAttached) {
            long t = vlcPlayer.getTime();
            if (t > 0) resumePositionMs = t;
            if (vlcPlayer.getAudioTracksCount() > 0) resumeAudioTrack = vlcPlayer.getAudioTrack();
            if (vlcPlayer.getSpuTracksCount() > 0) resumeSpuTrack = vlcPlayer.getSpuTrack();
            try {
                if (vlcPlayer.isPlaying()) vlcPlayer.pause();
                vlcPlayer.detachViews();
            } catch (Exception ignored) {
            }
            vlcViewsAttached = false;
            if (currentVideoUri != null) {
                needsSurfaceReload = true;
            }
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (isPlayerMode && vlcPlayer != null && needsSurfaceReload && currentVideoUri != null) {
            needsSurfaceReload = false;
            vlcLayout.setVisibility(View.VISIBLE);
            webView.setBackgroundColor(Color.TRANSPARENT);
            mainHandler.removeCallbacks(reloadVlcRunnable);
            mainHandler.postDelayed(reloadVlcRunnable, 120);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        webView.onResume();
        if (isPlayerMode) {
            webView.setBackgroundColor(Color.TRANSPARENT);
            webView.invalidate();
            applySystemBarsForPlayer(true);
            if (vlcPlayer != null && !vlcViewsAttached && currentVideoUri != null && !isReloadingSurface) {
                mainHandler.removeCallbacks(reloadVlcRunnable);
                mainHandler.postDelayed(reloadVlcRunnable, 120);
            }
        } else {
            applySystemBrightness();
        }
    }

    @Override
    protected void onDestroy() {
        bgExec.shutdownNow();
        stopVlcPlayback();
        if (vlcPlayer != null) {
            vlcPlayer.release();
            vlcPlayer = null;
        }
        if (libVLC != null) {
            libVLC.release();
            libVLC = null;
        }
        if (mediaServer != null) mediaServer.stop();
        if (printWebView != null) {
            printWebView.destroy();
            printWebView = null;
        }
        if (webView != null) webView.destroy();
        super.onDestroy();
    }

    public class AndroidBridge {

        @JavascriptInterface
        public boolean hasLibVlc() {
            return vlcPlayer != null;
        }

        @JavascriptInterface
        public boolean hasMediaPermission() {
            return hasVideoPermissionInternal();
        }

        @JavascriptInterface
        public void requestMediaPermission() {
            runOnUiThread(() -> permissionLauncher.launch(requiredVideoPermission()));
        }

        @JavascriptInterface
        public String getMediaBaseUrl() {
            return mediaServer != null ? mediaServer.getBaseUrl() : "";
        }

        @JavascriptInterface
        public void scanVideos() {
            scanVideosInBackground();
        }

        @JavascriptInterface
        public void openVlcLibraryVideo(long mediaId, long startMs) {
            runOnUiThread(() -> {
                isPlayerMode = true;
                resetVlcResumeState(startMs);
                applySystemBarsForPlayer(true);
                Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId);
                openUriInVlc(uri, mediaId, startMs, false);
            });
        }

        @JavascriptInterface
        public void openVlcManualVideo() {
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                        "video/*",
                        "video/x-matroska",
                        "application/x-matroska",
                        "application/octet-stream"
                });
                try {
                    manualVlcVideoLauncher.launch(Intent.createChooser(intent, "Open Video"));
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Cannot open video picker", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void vlcPlay() {
            runOnUiThread(() -> {
                if (vlcPlayer == null) return;
                cancelPendingAutoPause();
                if (!vlcViewsAttached && currentVideoUri != null) {
                    mainHandler.removeCallbacks(reloadVlcRunnable);
                    needsSurfaceReload = false;
                    pendingRestoreAudioTrack = resumeAudioTrack;
                    pendingRestoreSpuTrack = resumeSpuTrack;
                    openUriInVlc(currentVideoUri, currentMediaId, resumePositionMs, false);
                    return;
                }
                vlcPlayer.setVolume(currentVolumePct);
                if (!vlcPlayer.isPlaying()) vlcPlayer.play();
            });
        }

        @JavascriptInterface
        public void vlcPause() {
            runOnUiThread(() -> {
                cancelPendingAutoPause();
                if (vlcPlayer != null && vlcPlayer.isPlaying()) vlcPlayer.pause();
            });
        }

        @JavascriptInterface
        public void vlcTogglePlay() {
            runOnUiThread(() -> {
                if (vlcPlayer == null) return;
                boolean wasWaitingPause = pendingPauseAfterReload;
                cancelPendingAutoPause();
                if (!vlcViewsAttached && currentVideoUri != null) {
                    mainHandler.removeCallbacks(reloadVlcRunnable);
                    needsSurfaceReload = false;
                    pendingRestoreAudioTrack = resumeAudioTrack;
                    pendingRestoreSpuTrack = resumeSpuTrack;
                    openUriInVlc(currentVideoUri, currentMediaId, resumePositionMs, false);
                    return;
                }
                vlcPlayer.setVolume(currentVolumePct);
                if (wasWaitingPause) return;
                if (vlcPlayer.isPlaying()) vlcPlayer.pause();
                else vlcPlayer.play();
            });
        }

        @JavascriptInterface
        public void vlcSeekMs(long ms) {
            runOnUiThread(() -> {
                long target = Math.max(0L, ms);
                resumePositionMs = target;
                if (vlcPlayer != null) {
                    vlcPlayer.setTime(target);
                    pushVlcState(vlcPlayer.isPlaying(), false, false);
                }
            });
        }

        @JavascriptInterface
        public void vlcSetRate(float rate) {
            runOnUiThread(() -> {
                currentRate = Math.max(0.25f, Math.min(4.0f, rate));
                if (vlcPlayer != null) vlcPlayer.setRate(currentRate);
            });
        }

        @JavascriptInterface
        public void vlcSetVolume(int pct) {
            runOnUiThread(() -> {
                currentVolumePct = Math.max(0, Math.min(200, pct));
                if (vlcPlayer != null && !pendingPauseAfterReload) vlcPlayer.setVolume(currentVolumePct);
            });
        }

        @JavascriptInterface
        public void vlcSetAudioTrack(int trackId) {
            runOnUiThread(() -> {
                resumeAudioTrack = trackId;
                pendingRestoreAudioTrack = Integer.MIN_VALUE;
                if (vlcPlayer != null) {
                    vlcPlayer.setAudioTrack(trackId);
                    schedulePushTracks();
                }
            });
        }

        @JavascriptInterface
        public void vlcSetSpuTrack(int trackId) {
            runOnUiThread(() -> {
                resumeSpuTrack = trackId;
                pendingRestoreSpuTrack = Integer.MIN_VALUE;
                if (vlcPlayer != null) {
                    vlcPlayer.setSpuTrack(trackId);
                    schedulePushTracks();
                }
            });
        }

        @JavascriptInterface
        public void vlcRefreshTracks() {
            runOnUiThread(() -> pushVlcTracksNow());
        }

        @JavascriptInterface
        public void vlcSetVideoStyle(String fitMode, String aspect, String crop, float zoom) {
            runOnUiThread(() -> {
                savedFitMode = fitMode != null ? fitMode : "contain";
                savedAspect = aspect != null ? aspect : "auto";
                savedCrop = crop != null ? crop : "none";
                savedZoom = zoom;
                applySavedVlcVideoStyle();
            });
        }

        @JavascriptInterface
        public void setScreenBrightness(int pct) {
            runOnUiThread(() -> {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                if (!isPlayerMode || pct <= 0 || pct > 100) {
                    lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
                } else {
                    float val = Math.max(0.05f, Math.min(1.0f, pct / 100f));
                    lp.screenBrightness = val;
                }
                getWindow().setAttributes(lp);
            });
        }

        @JavascriptInterface
        public void resetScreenBrightness() {
            runOnUiThread(MainActivity.this::applySystemBrightness);
        }

        @JavascriptInterface
        public void renameVideo(long mediaId, String newBaseName) {
            if (mediaId <= 0 || newBaseName == null || newBaseName.trim().isEmpty()) return;
            runOnUiThread(() -> {
                Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId);
                String oldName = queryDisplayName(uri);
                int dot = oldName.lastIndexOf('.');
                String ext = dot > 0 ? oldName.substring(dot) : "";
                String cleaned = newBaseName.trim().replaceAll("[\\\\/:*?\"<>|]", "_");
                if (cleaned.isEmpty()) {
                    Toast.makeText(MainActivity.this, "Invalid filename", Toast.LENGTH_SHORT).show();
                    return;
                }
                String finalName = (!ext.isEmpty() && cleaned.toLowerCase(java.util.Locale.ROOT).endsWith(ext.toLowerCase(java.util.Locale.ROOT)))
                        ? cleaned : (cleaned + ext);
                performMediaStoreRename(mediaId, finalName, true);
            });
        }

        @JavascriptInterface
        public void deleteVideo(long mediaId) {
            if (mediaId <= 0) return;
            runOnUiThread(() -> performMediaStoreDeleteBatch(Collections.singletonList(mediaId)));
        }

        @JavascriptInterface
        public void deleteVideos(String idsCsv) {
            ArrayList<Long> ids = parseIdCsv(idsCsv);
            if (ids.isEmpty()) return;
            runOnUiThread(() -> performMediaStoreDeleteBatch(ids));
        }

        @JavascriptInterface
        public void shareVideos(String idsCsv) {
            ArrayList<Long> ids = parseIdCsv(idsCsv);
            if (ids.isEmpty()) return;
            runOnUiThread(() -> {
                ArrayList<Uri> uris = new ArrayList<>();
                for (Long id : ids) {
                    uris.add(ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id));
                }
                Intent intent;
                if (uris.size() == 1) {
                    intent = new Intent(Intent.ACTION_SEND);
                    intent.putExtra(Intent.EXTRA_STREAM, uris.get(0));
                } else {
                    intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
                    intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                }
                intent.setType("video/*");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    startActivity(Intent.createChooser(intent, uris.size() == 1 ? "Share Video" : "Share Videos"));
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "No app available to share videos", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public String readSubtitleText(String uriStr) {
            if (uriStr == null || uriStr.trim().isEmpty()) return "";
            try (InputStream is = getContentResolver().openInputStream(Uri.parse(uriStr))) {
                if (is == null) return "";
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int r, total = 0;
                while ((r = is.read(buf)) != -1 && total < 5 * 1024 * 1024) {
                    baos.write(buf, 0, r);
                    total += r;
                }
                return baos.toString("UTF-8");
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public String getLinkedFolderName() {
            return getLinkedFolderLabel();
        }

        @JavascriptInterface
        public void pickSubtitleFolder() {
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try {
                    folderPickerLauncher.launch(intent);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Cannot open folder picker", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void clearSubtitleFolder() {
            prefs.edit().remove(KEY_SUB_TREE).apply();
            runOnUiThread(() -> {
                webView.evaluateJavascript(
                        "window.__onSubFolderChanged && window.__onSubFolderChanged('');",
                        null
                );
                scanVideosInBackground();
            });
        }

        @JavascriptInterface
        public void setPlayerMode(boolean active) {
            runOnUiThread(() -> {
                isPlayerMode = active;
                if (!active) {
                    stopVlcPlayback();
                }
                applySystemBrightness();
                applySystemBarsForPlayer(active);
            });
        }

        @JavascriptInterface
        public void setOrientation(String mode) {
            runOnUiThread(() -> {
                if ("landscape".equals(mode)) {
                    setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                } else if ("portrait".equals(mode)) {
                    setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
                } else {
                    setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                }
            });
        }

        @JavascriptInterface
        public void setFullscreen(boolean enabled) {
            runOnUiThread(() -> {
                if (enabled) {
                    isPlayerMode = true;
                    applySystemBarsForPlayer(true);
                    setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                } else {
                    setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                }
            });
        }

        @JavascriptInterface
        public void setKeepScreenOn(boolean keepOn) {
            runOnUiThread(() -> {
                if (keepOn) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        @JavascriptInterface
        public void saveCsv(String filename, String csvContent) {
            // Kept for backwards compatibility if ever invoked
            runOnUiThread(() -> {
                String safeName = (filename == null || filename.trim().isEmpty())
                        ? "dualsub-vocab.csv" : filename.trim();
                pendingCsvContent = csvContent;
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("text/csv");
                intent.putExtra(Intent.EXTRA_TITLE, safeName);
                try {
                    createCsvLauncher.launch(intent);
                } catch (Exception e) {
                    pendingCsvContent = null;
                }
            });
        }

        @JavascriptInterface
        public void inspectMkvTracks(long mediaId) {
            if (mediaId <= 0) return;
            bgExec.execute(() -> {
                String json = MkvTrackHelper.inspectTracksJson(getApplicationContext(), mediaId);
                runOnUiThread(() -> {
                    if (webView != null) {
                        webView.evaluateJavascript(
                                "window.__onMkvTracksLoaded && window.__onMkvTracksLoaded("
                                        + mediaId + "," + JSONObject.quote(json) + ");",
                                null
                        );
                    }
                });
            });
        }

        @JavascriptInterface
        public void extractMkvSubtitle(long mediaId, int trackNumber, String targetLang, String label) {
            if (mediaId <= 0 || trackNumber <= 0) return;
            bgExec.execute(() -> {
                String srt = MkvTrackHelper.extractSubtitleAsSrt(getApplicationContext(), mediaId, trackNumber);
                runOnUiThread(() -> {
                    if (webView != null) {
                        webView.evaluateJavascript(
                                "window.__onMkvSubtitleExtracted && window.__onMkvSubtitleExtracted("
                                        + JSONObject.quote(targetLang != null ? targetLang : "en") + ","
                                        + JSONObject.quote(label != null ? label : "Embedded") + ","
                                        + JSONObject.quote(srt) + ");",
                                null
                        );
                    }
                });
            });
        }

        @JavascriptInterface
        public void exportVocabPdf(String filename, String htmlContent) {
            runOnUiThread(() -> {
                String safeJob = (filename == null || filename.trim().isEmpty())
                        ? "DualSub-Vocabulary" : filename.replaceAll("\\.pdf$", "").trim();
                try {
                    if (printWebView != null) {
                        printWebView.destroy();
                        printWebView = null;
                    }
                    WebView pw = new WebView(MainActivity.this);
                    pw.getSettings().setJavaScriptEnabled(false);
                    pw.getSettings().setAllowFileAccess(false);
                    pw.setWebViewClient(new WebViewClient() {
                        @Nullable
                        @Override
                        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                            return assetLoader != null
                                    ? assetLoader.shouldInterceptRequest(request.getUrl()) : null;
                        }

                        @Override
                        public void onPageFinished(WebView view, String url) {
                            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                                try {
                                    PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                                    if (pm == null) {
                                        Toast.makeText(MainActivity.this, "PDF print service unavailable", Toast.LENGTH_SHORT).show();
                                        return;
                                    }
                                    PrintDocumentAdapter adapter = view.createPrintDocumentAdapter(safeJob);
                                    PrintAttributes attrs = new PrintAttributes.Builder()
                                            .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                                            .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
                                            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                                            .build();
                                    pm.print(safeJob, adapter, attrs);
                                } catch (Exception e) {
                                    Toast.makeText(MainActivity.this, "Could not create PDF", Toast.LENGTH_SHORT).show();
                                }
                            }, 350);
                        }
                    });
                    printWebView = pw;
                    pw.loadDataWithBaseURL(
                            "https://" + ASSET_HOST + "/assets/",
                            htmlContent != null ? htmlContent : "",
                            "text/html",
                            "UTF-8",
                            null
                    );
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "PDF export failed", Toast.LENGTH_SHORT).show();
                }
            });
        }
    }
}
