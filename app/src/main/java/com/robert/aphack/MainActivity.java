package com.robert.aphack;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class MainActivity extends AppCompatActivity {

    private static final String AMAZON_PHOTOS_URL = "https://www.amazon.de/photos";
    private static final String PREFS_NAME = "aphack_settings";
    private static final String PREF_PNG_SIZE = "png_size_px";
    private static final String PREF_DOWNLOAD_TREE_URI = "download_tree_uri";
    private static final int DEFAULT_PNG_SIZE = 2048;

    private static final long ALBUM_CACHE_TTL_MS = 5 * 60 * 1000L;
    private static final long COOKIE_WAIT_TIMEOUT_MS = 6000L;
    private static final long COOKIE_POLL_INTERVAL_MS = 1000L;

    private final ExecutorService initExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService encodeUploadExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService queryExecutor = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService heartbeatExecutor = Executors.newSingleThreadScheduledExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final StringBuilder logBuffer = new StringBuilder();

    private final AtomicReference<String> activeCommand = new AtomicReference<>("IDLE");
    private final AtomicReference<String> activeDetail = new AtomicReference<>("Bereit");
    private final AtomicBoolean heartbeatPausedByUser = new AtomicBoolean(false);
    private final AtomicBoolean heartbeatJobActive = new AtomicBoolean(false);
    private final AtomicBoolean autoCookieCaptured = new AtomicBoolean(false);
    private final AtomicBoolean initializingClient = new AtomicBoolean(false);
    private final AtomicBoolean manualLoginInProgress = new AtomicBoolean(false);
    private final AtomicBoolean initialAutoCheckDone = new AtomicBoolean(false);
    private final AtomicBoolean transferServiceStarted = new AtomicBoolean(false);

    private AmazonPhotosClient client;
    private SharedPreferences prefs;

    private EditText cookieInput;
    private View cookieInputLayout;
    private TextView authStatusText;
    private TextView uploadStatsStep;
    private TextView uploadStatsDetail;
    private TextView downloadStatusTitle;
    private TextView downloadStatusSub;
    private View uploadStatsCard;
    private TextView outputView;
    private ScrollView logScrollView;
    private LinearProgressIndicator globalProgressBar;
    private LinearProgressIndicator uploadProgressBar;
    private LinearProgressIndicator downloadProgressBar;
    private Button toggleHeartbeatButton;
    private Button webviewLoginButton;
    private LinearLayout uploadContainer;
    private LinearLayout downloadContainer;
    private ScrollView settingsContainer;
    private MaterialCardView webviewContainer;
    private WebView amazonWebView;
    private RecyclerView filesRecyclerView;
    private FileAdapter fileAdapter;

    private EditText settingsPngSizeInput;
    private TextView settingsPngSizeLabel;
    private TextView settingsDownloadDirLabel;
    private TextView settingsPermsStatus;

    private ActivityResultLauncher<String> pickAnyFileLauncher;
    private ActivityResultLauncher<Uri> pickDownloadTreeLauncher;
    private ActivityResultLauncher<String> requestNotificationPermissionLauncher;
    private ScheduledFuture<?> heartbeatFuture;
    private Runnable autoLoginFallbackRunnable;
    private long heartbeatStartMs;
    private long jobStartMs;
    private long lastAlbumsFetchMs = 0L;
    private int totalChunksCount;
    private int completedChunksCount;
    private boolean logExpanded = false;

    private final List<AmazonPhotosClient.AlbumEntry> loadedAlbums = new ArrayList<>();

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int getPngSizePx() {
        return prefs != null ? prefs.getInt(PREF_PNG_SIZE, DEFAULT_PNG_SIZE) : DEFAULT_PNG_SIZE;
    }

    private String getDownloadTreeUri() {
        return prefs != null ? prefs.getString(PREF_DOWNLOAD_TREE_URI, "") : "";
    }

    private void refreshSettingsUi() {
        if (settingsPngSizeLabel == null) return;
        int pngSize = getPngSizePx();
        String treeUri = getDownloadTreeUri();
        boolean batteryIgnored = isBatteryOptimizationIgnored();
        boolean notifGranted = isNotificationPermissionGranted();

        settingsPngSizeLabel.setText("Aktuell: " + pngSize + " px");
        if (settingsPngSizeInput != null && settingsPngSizeInput.getText().toString().isBlank()) {
            settingsPngSizeInput.setText(String.valueOf(pngSize));
        }
        settingsDownloadDirLabel.setText(
                treeUri.isBlank() ? "Standard: Downloads/apHack_decoded" : "Ordner-URI: " + treeUri
        );
        settingsPermsStatus.setText(
                "Akkuoptimierung aus: " + (batteryIgnored ? "Ja" : "Nein")
                        + " · Benachrichtigungen: " + (notifGranted ? "Ja" : "Nein")
        );
    }

    private boolean isBatteryOptimizationIgnored() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm == null || pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private boolean isNotificationPermissionGranted() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true;
        return ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        if (isBatteryOptimizationIgnored()) {
            appendLog("[SETTINGS] Akkuoptimierung ist bereits deaktiviert.");
            refreshSettingsUi();
            return;
        }
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception e) {
            Intent fallback = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            startActivity(fallback);
        }
    }

    private File getAlbumCacheFile() {
        return new File(getCacheDir(), "albums_cache.json");
    }

    private void deleteRecursive(File target) {
        if (target == null || !target.exists()) return;
        File[] children = target.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursive(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        target.delete();
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && requestNotificationPermissionLauncher != null
                && !isNotificationPermissionGranted()) {
            requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
        }
    }

    private boolean isTransferCommand(String cmd) {
        return "PICK_ENCODE_UPLOAD".equals(cmd) || "DOWNLOAD_DECODE".equals(cmd);
    }

    private String computeEtaText(int done, int total) {
        long elapsedSec = Math.max(1L, (System.currentTimeMillis() - jobStartMs) / 1000L);
        if (done > 0 && total > done) {
            long avgPerChunk = elapsedSec / done;
            return (avgPerChunk * (total - done)) + "s";
        } else if (done > 0 && done >= total && total > 0) {
            return "0s";
        }
        return "--";
    }

    private void syncTransferNotification(String detail, int done, int total) {
        String cmd = activeCommand.get();
        if (!isTransferCommand(cmd)) {
            stopTransferNotification();
            return;
        }
        String title = "PICK_ENCODE_UPLOAD".equals(cmd) ? "Upload läuft" : "Download läuft";
        String eta = computeEtaText(done, total);
        String text = (total > 0 ? done + "/" + total + " Bilder" : detail) + " · Restzeit: " + eta;
        boolean firstStart = !transferServiceStarted.getAndSet(true);
        TransferForegroundService.startOrUpdate(
                getApplicationContext(),
                firstStart,
                title,
                text,
                done,
                total,
                total <= 0
        );
    }

    private void stopTransferNotification() {
        if (transferServiceStarted.getAndSet(false)) {
            TransferForegroundService.stop(getApplicationContext());
        }
    }

    private void saveAlbumsToDiskCache(List<AmazonPhotosClient.AlbumEntry> entries) {
        try {
            JSONArray arr = new JSONArray();
            for (AmazonPhotosClient.AlbumEntry e : entries) {
                JSONObject o = new JSONObject();
                o.put("id", e.id);
                o.put("name", e.name);
                o.put("displayFileName", e.displayFileName);
                o.put("createdDate", e.createdDate);
                o.put("chunkCount", e.chunkCount);
                o.put("totalBytes", e.totalBytes);
                arr.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("fetchedAtMs", System.currentTimeMillis());
            root.put("entries", arr);
            Files.write(getAlbumCacheFile().toPath(), root.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private boolean loadAlbumsFromDiskCache() {
        File f = getAlbumCacheFile();
        if (!f.exists()) return false;
        try {
            String raw = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(raw);
            long fetchedAt = root.optLong("fetchedAtMs", 0L);
            JSONArray arr = root.optJSONArray("entries");
            if (arr == null) return false;
            List<AmazonPhotosClient.AlbumEntry> cached = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                cached.add(new AmazonPhotosClient.AlbumEntry(
                        o.optString("id", ""),
                        o.optString("name", ""),
                        o.optString("displayFileName", ""),
                        o.optString("createdDate", ""),
                        o.optInt("chunkCount", 0),
                        o.optLong("totalBytes", 0L)
                ));
            }
            loadedAlbums.clear();
            loadedAlbums.addAll(cached);
            lastAlbumsFetchMs = fetchedAt;
            fileAdapter.notifyDataSetChanged();
            return !cached.isEmpty();
        } catch (Exception ignored) {
            return false;
        }
    }

    private void updateToggleHeartbeatButtonLabel() {
        if (toggleHeartbeatButton == null) return;
        runOnUiThread(() -> toggleHeartbeatButton.setContentDescription(
                heartbeatPausedByUser.get() ? "Log Fortsetzen" : "Log Stoppen"
        ));
    }

    private void setLogExpanded(boolean expanded) {
        logExpanded = expanded;
        runOnUiThread(() -> {
            logScrollView.setVisibility(expanded ? View.VISIBLE : View.GONE);
            uploadStatsCard.setVisibility(expanded ? View.GONE : View.VISIBLE);
        });
    }

    private void setGlobalProgress(boolean visible, boolean indeterminate, int progress, int max) {
        runOnUiThread(() -> {
            globalProgressBar.setVisibility(visible ? View.VISIBLE : View.GONE);
            globalProgressBar.setIndeterminate(indeterminate);
            if (!indeterminate) {
                globalProgressBar.setMax(Math.max(1, max));
                globalProgressBar.setProgress(Math.max(0, progress));
            }
        });
    }

    private void setUploadProgress(boolean indeterminate, int progress, int max) {
        runOnUiThread(() -> {
            uploadProgressBar.setIndeterminate(indeterminate);
            if (!indeterminate) {
                uploadProgressBar.setMax(Math.max(1, max));
                uploadProgressBar.setProgress(Math.max(0, progress));
            }
        });
    }

    private void setDownloadProgress(boolean indeterminate, int progress, int max) {
        runOnUiThread(() -> {
            downloadProgressBar.setIndeterminate(indeterminate);
            if (!indeterminate) {
                downloadProgressBar.setMax(Math.max(1, max));
                downloadProgressBar.setProgress(Math.max(0, progress));
            }
        });
    }

    private void appendLog(String line) {
        String ts = new SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(new Date());
        runOnUiThread(() -> {
            logBuffer.append("[").append(ts).append("] ").append(line).append("\n");
            outputView.setText(logBuffer.toString());
            logScrollView.post(() -> logScrollView.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void updateStatsUi(String step, int done, int total) {
        completedChunksCount = done;
        totalChunksCount = Math.max(total, 0);
        final String finalEta = computeEtaText(done, total);
        String cmd = activeCommand.get();
        runOnUiThread(() -> {
            uploadStatsStep.setText(step);
            uploadStatsDetail.setText(done + "/" + total + " Bilder · Restzeit: " + finalEta);
            if ("DOWNLOAD_DECODE".equals(cmd)) {
                downloadStatusTitle.setText(step);
                downloadStatusSub.setText(done + "/" + total + " · ETA " + finalEta);
                if (total > 0) setDownloadProgress(false, done, total);
            } else if ("DELETE_ALBUM".equals(cmd)) {
                downloadStatusTitle.setText(step);
                downloadStatusSub.setText("Lösche Album & Bilder...");
                setDownloadProgress(true, 0, 1);
            } else if ("LOAD_FILES".equals(cmd)) {
                downloadStatusTitle.setText(step);
                downloadStatusSub.setText("Aktualisiere Liste...");
                setDownloadProgress(true, 0, 1);
            } else if ("PICK_ENCODE_UPLOAD".equals(cmd) && total > 0) {
                setUploadProgress(false, done, total);
            }
        });
        syncTransferNotification(step, done, total);
    }

    private void scheduleHeartbeatTimer() {
        if (heartbeatFuture != null) {
            heartbeatFuture.cancel(false);
            heartbeatFuture = null;
        }
        if (!heartbeatJobActive.get() || heartbeatPausedByUser.get()) return;
        heartbeatFuture = heartbeatExecutor.scheduleAtFixedRate(() -> {
            if (!heartbeatJobActive.get() || heartbeatPausedByUser.get()) return;
            long elapsedSec = (System.currentTimeMillis() - heartbeatStartMs) / 1000L;
            appendLog("[TICK " + elapsedSec + "s] " + activeCommand.get() + " | " + activeDetail.get());
            updateStatsUi(activeDetail.get(), completedChunksCount, totalChunksCount);
        }, 1L, 1L, TimeUnit.SECONDS);
    }

    private void startHeartbeat(String command, String detail) {
        stopHeartbeat();
        activeCommand.set(command);
        activeDetail.set(detail);
        heartbeatStartMs = System.currentTimeMillis();
        jobStartMs = heartbeatStartMs;
        completedChunksCount = 0;
        totalChunksCount = 0;
        heartbeatJobActive.set(true);
        if (isTransferCommand(command)) {
            requestNotificationPermissionIfNeeded();
        }
        updateToggleHeartbeatButtonLabel();
        updateStatsUi(detail, 0, 0);
        scheduleHeartbeatTimer();
    }

    private void setHeartbeatDetail(String detail) {
        activeDetail.set(detail);
        updateStatsUi(detail, completedChunksCount, totalChunksCount);
    }

    private void stopHeartbeat() {
        heartbeatJobActive.set(false);
        if (heartbeatFuture != null) {
            heartbeatFuture.cancel(false);
            heartbeatFuture = null;
        }
        String lastCmd = activeCommand.getAndSet("IDLE");
        if (isTransferCommand(lastCmd)) {
            stopTransferNotification();
        }
        updateToggleHeartbeatButtonLabel();
        runOnUiThread(() -> {
            setGlobalProgress(false, false, 0, 1);
            setUploadProgress(false, 0, 1);
            setDownloadProgress(false, 0, 1);
            if ("DOWNLOAD_DECODE".equals(lastCmd)
                    || "DELETE_ALBUM".equals(lastCmd)
                    || "LOAD_FILES".equals(lastCmd)) {
                downloadStatusTitle.setText("Warte auf Aktion");
                downloadStatusSub.setText(loadedAlbums.size() + " Alben · ETA --s");
            }
            if ("AUTO_INIT".equals(lastCmd)) {
                uploadStatsStep.setText("Bereit");
                uploadStatsDetail.setText("0/0 Bilder · Restzeit: --");
            }
        });
    }

    private void toggleHeartbeatPause() {
        boolean nextPaused = !heartbeatPausedByUser.get();
        heartbeatPausedByUser.set(nextPaused);
        updateToggleHeartbeatButtonLabel();
        appendLog(nextPaused ? "[TICK] Gestoppt." : "[TICK] Fortgesetzt.");
        if (!nextPaused) scheduleHeartbeatTimer();
    }

    private boolean isUnauthorizedError(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            String msg = cur.getMessage();
            if (msg != null && (msg.contains("401") || msg.toLowerCase(Locale.ROOT).contains("unauthorized"))) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private void openWebViewForLogin(String statusMessage, boolean forceReload) {
        if (autoLoginFallbackRunnable != null) {
            mainHandler.removeCallbacks(autoLoginFallbackRunnable);
        }
        manualLoginInProgress.set(true);
        autoCookieCaptured.set(false);
        runOnUiThread(() -> {
            setGlobalProgress(false, false, 0, 1);
            authStatusText.setText(statusMessage);
            webviewLoginButton.setVisibility(View.VISIBLE);
            cookieInputLayout.setVisibility(View.VISIBLE);
            uploadContainer.setVisibility(View.VISIBLE);
            downloadContainer.setVisibility(View.GONE);
            settingsContainer.setVisibility(View.GONE);
            webviewContainer.setVisibility(View.VISIBLE);
            if (amazonWebView != null) {
                String current = amazonWebView.getUrl();
                if (current == null || current.isBlank() || "about:blank".equals(current)) {
                    amazonWebView.loadUrl(AMAZON_PHOTOS_URL);
                } else if (forceReload && !current.startsWith(AMAZON_PHOTOS_URL)) {
                    amazonWebView.loadUrl(AMAZON_PHOTOS_URL);
                }
            }
        });
    }

    private String extractNodeIdFromUploadResponse(String resp) {
        if (resp == null || resp.isBlank()) return null;
        try {
            JSONObject obj = new JSONObject(resp);
            String id = obj.optString("id", "");
            if (!id.isEmpty()) return id;
            JSONObject info = obj.optJSONObject("info");
            if (info != null) {
                String nodeId = info.optString("nodeId", "");
                if (!nodeId.isEmpty()) return nodeId;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String resolveDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String name = cursor.getString(idx);
                    if (name != null && !name.isBlank()) return name;
                }
            }
        } catch (Throwable ignored) {
        }
        return "file_" + System.currentTimeMillis() + ".bin";
    }

    private File copyUriToCache(Uri uri, String fileName) throws IOException {
        File dir = new File(getCacheDir(), "raw_input");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cache-Ordner fehlgeschlagen");
        File out = new File(dir, fileName);
        long total = 0L;
        try (InputStream in = getContentResolver().openInputStream(uri);
             FileOutputStream fos = new FileOutputStream(out)) {
            if (in == null) throw new IOException("InputStream ist null");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                fos.write(buf, 0, n);
                total += n;
            }
        }
        appendLog("[COPY OK] " + out.getName() + " (" + total + " Bytes)");
        return out;
    }

    private String collectCookiesFromManager(String currentUrl) {
        CookieManager cm = CookieManager.getInstance();
        cm.flush();
        Map<String, String> merged = new LinkedHashMap<>();
        String[] domains = {currentUrl, "https://www.amazon.de", "https://www.amazon.com", "https://drive.amazonaws.com"};
        for (String d : domains) {
            if (d == null || d.isBlank()) continue;
            String raw = cm.getCookie(d);
            if (raw != null && !raw.isBlank()) merged.putAll(TreeHelper.buildCookieMap(raw));
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : merged.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append("=").append(e.getValue());
        }
        return sb.toString();
    }

    private boolean hasSessionCookies(String cookieHeader) {
        if (cookieHeader == null || cookieHeader.isBlank()) return false;
        Map<String, String> map = TreeHelper.buildCookieMap(cookieHeader);
        if (map.size() < 2) return false;
        String xMain = map.get("x-main");
        if (xMain != null && !xMain.isBlank() && xMain.length() > 8) return true;
        for (Map.Entry<String, String> entry : map.entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue();
            if (k.startsWith("at-acb") && v != null && !v.isBlank() && v.length() > 8) {
                return true;
            }
        }
        return false;
    }

    private void initializeClientWithCookies(String rawCookies) {
        if (initializingClient.getAndSet(true)) return;
        manualLoginInProgress.set(false);
        setGlobalProgress(true, true, 0, 1);
        startHeartbeat("AUTO_INIT", "Initialisiere Speicher...");
        runOnUiThread(() -> authStatusText.setText("Initialisiere Amazon Photos..."));
        initExecutor.execute(() -> {
            try {
                Map<String, String> cookies = TreeHelper.buildCookieMap(rawCookies);
                if (client != null) client.shutdown();
                client = new AmazonPhotosClient(cookies, null, this::appendLog);
                setHeartbeatDetail("Lade Root & Ordner");
                client.initialize();
                client.getUsage();
                runOnUiThread(() -> {
                    authStatusText.setText("Verbunden mit Amazon Photos");
                    uploadStatsStep.setText("Bereit");
                    uploadStatsDetail.setText("0/0 Bilder · Restzeit: --");
                    webviewLoginButton.setVisibility(View.GONE);
                    cookieInputLayout.setVisibility(View.GONE);
                    webviewContainer.setVisibility(View.GONE);
                });
                appendLog("[AUTO-INIT OK] Speicher bereit.");
            } catch (Exception e) {
                if (client != null) {
                    client.shutdown();
                    client = null;
                }
                if (isUnauthorizedError(e)) {
                    appendLog("[AUTO-INIT 401] Sitzung ungültig -> WebView wird auf gleicher Seite sichtbar.");
                    openWebViewForLogin("401 Unauthorized – bitte im WebView einloggen", false);
                } else {
                    runOnUiThread(() -> {
                        setGlobalProgress(false, false, 0, 1);
                        authStatusText.setText("Login erforderlich");
                        uploadStatsStep.setText("Fehler bei Initialisierung");
                        webviewLoginButton.setVisibility(View.VISIBLE);
                        cookieInputLayout.setVisibility(View.VISIBLE);
                        webviewContainer.setVisibility(View.VISIBLE);
                    });
                    appendLog("[AUTO-INIT FEHLER] " + e.getMessage());
                }
            } finally {
                initializingClient.set(false);
                stopHeartbeat();
            }
        });
    }

    private void scheduleCookieWaitChecks(long deadlineMs) {
        if (autoLoginFallbackRunnable != null) {
            mainHandler.removeCallbacks(autoLoginFallbackRunnable);
        }
        autoLoginFallbackRunnable = new Runnable() {
            @Override
            public void run() {
                if (autoCookieCaptured.get() || initializingClient.get()) return;
                String currentUrl = amazonWebView != null ? amazonWebView.getUrl() : AMAZON_PHOTOS_URL;
                String cookies = collectCookiesFromManager(currentUrl);
                if (hasSessionCookies(cookies)) {
                    autoCookieCaptured.set(true);
                    cookieInput.setText(cookies);
                    webviewContainer.setVisibility(View.GONE);
                    initializeClientWithCookies(cookies);
                    return;
                }
                if (System.currentTimeMillis() < deadlineMs) {
                    appendLog("[AUTH] Warte auf Cookies von " + AMAZON_PHOTOS_URL + "...");
                    mainHandler.postDelayed(this, COOKIE_POLL_INTERVAL_MS);
                } else {
                    appendLog("[AUTH] Keine/ungültige Cookies nach Wartezeit -> WebView sichtbar auf " + currentUrl);
                    openWebViewForLogin("Keine gültigen Cookies – bitte im Login-Feld einloggen", false);
                }
            }
        };
        mainHandler.postDelayed(autoLoginFallbackRunnable, COOKIE_POLL_INTERVAL_MS);
    }

    private void startSilentAutoLogin() {
        if (initialAutoCheckDone.getAndSet(true)) return;
        autoCookieCaptured.set(false);
        manualLoginInProgress.set(false);
        webviewContainer.setVisibility(View.GONE);
        setGlobalProgress(true, true, 0, 1);
        appendLog("[AUTH] Öffne " + AMAZON_PHOTOS_URL + " zum Cookie-Auslesen...");

        String existingCookies = collectCookiesFromManager(AMAZON_PHOTOS_URL);
        if (hasSessionCookies(existingCookies)) {
            autoCookieCaptured.set(true);
            cookieInput.setText(existingCookies);
            initializeClientWithCookies(existingCookies);
            return;
        }

        amazonWebView.loadUrl(AMAZON_PHOTOS_URL);
        scheduleCookieWaitChecks(System.currentTimeMillis() + COOKIE_WAIT_TIMEOUT_MS);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void setupWebView() {
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(amazonWebView, true);
        WebSettings settings = amazonWebView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        amazonWebView.setWebChromeClient(new WebChromeClient());
        amazonWebView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (manualLoginInProgress.get() || autoCookieCaptured.get() || initializingClient.get()) {
                    return;
                }
                String cookies = collectCookiesFromManager(url);
                if (hasSessionCookies(cookies)) {
                    autoCookieCaptured.set(true);
                    if (autoLoginFallbackRunnable != null) {
                        mainHandler.removeCallbacks(autoLoginFallbackRunnable);
                    }
                    cookieInput.setText(cookies);
                    webviewContainer.setVisibility(View.GONE);
                    initializeClientWithCookies(cookies);
                } else {
                    appendLog("[AUTH] Seite geladen (" + url + "), warte kurz auf Session-Cookies...");
                    scheduleCookieWaitChecks(System.currentTimeMillis() + 3000L);
                }
            }
        });
    }

    private void loadAlbumList() {
        loadAlbumList(false);
    }

    private void loadAlbumList(boolean force) {
        if (client == null) {
            appendLog("[LOAD] Client noch nicht bereit.");
            runOnUiThread(() -> {
                downloadStatusTitle.setText("Warte auf Aktion");
                downloadStatusSub.setText("Client noch nicht verbunden");
                setDownloadProgress(false, 0, 1);
            });
            return;
        }
        long ageMs = System.currentTimeMillis() - lastAlbumsFetchMs;
        if (!force && !loadedAlbums.isEmpty() && ageMs < ALBUM_CACHE_TTL_MS) {
            appendLog("[LOAD CACHE] Nutze gespeicherte Alben (" + loadedAlbums.size() + ").");
            runOnUiThread(() -> {
                downloadStatusTitle.setText("Warte auf Aktion");
                downloadStatusSub.setText(loadedAlbums.size() + " Alben (Cache)");
                setDownloadProgress(false, 0, 1);
            });
            return;
        }
        startHeartbeat("LOAD_FILES", "Lade Alben...");
        queryExecutor.execute(() -> {
            try {
                List<AmazonPhotosClient.AlbumEntry> entries = client.findApHackAlbums();
                lastAlbumsFetchMs = System.currentTimeMillis();
                saveAlbumsToDiskCache(entries);
                runOnUiThread(() -> {
                    loadedAlbums.clear();
                    loadedAlbums.addAll(entries);
                    fileAdapter.notifyDataSetChanged();
                    downloadStatusTitle.setText("Warte auf Aktion");
                    downloadStatusSub.setText(entries.size() + " Alben geladen");
                });
                appendLog("[LOAD OK] " + entries.size() + " Einträge.");
            } catch (Exception e) {
                appendLog("[LOAD FEHLER] " + e.getMessage());
                if (isUnauthorizedError(e)) {
                    openWebViewForLogin("401 Unauthorized – bitte im WebView einloggen", false);
                }
            } finally {
                stopHeartbeat();
            }
        });
    }

    private void showInfoDialog(AmazonPhotosClient.AlbumEntry entry) {
        long estSec = Math.max(1L, (entry.totalBytes / (1024L * 1024L)) * 2L + entry.chunkCount);
        String msg = "Name: " + entry.displayFileName + "\n"
                + "Album: " + entry.name + "\n"
                + "Datum: " + (entry.createdDate.isEmpty() ? "2000-01-01" : entry.createdDate) + "\n"
                + "Größe: " + entry.totalBytes + " Bytes\n"
                + "Bilder: " + entry.chunkCount + "\n"
                + "Voraussichtliche Downloadzeit: ~" + estSec + "s";
        new MaterialAlertDialogBuilder(this)
                .setTitle("Datei-Info")
                .setMessage(msg)
                .setPositiveButton("OK", null)
                .show();
    }

    private void downloadAndDecodeAlbum(AmazonPhotosClient.AlbumEntry selected) {
        if (client == null) return;
        startHeartbeat("DOWNLOAD_DECODE", selected.displayFileName + " · Herunterladen");
        setDownloadProgress(true, 0, 1);
        queryExecutor.execute(() -> {
            try {
                List<String> nodeIds = client.listAlbumChildIds(selected.id);
                if (nodeIds.isEmpty()) {
                    appendLog("[DECODE] Album leer.");
                    return;
                }
                totalChunksCount = nodeIds.size();
                setDownloadProgress(false, 0, nodeIds.size());
                updateStatsUi(selected.displayFileName + " · Herunterladen", 0, nodeIds.size());
                File tmpPngDir = new File(getCacheDir(), "rgb_dl_" + selected.id);
                for (int i = 0; i < nodeIds.size(); i++) {
                    completedChunksCount = i + 1;
                    setHeartbeatDetail(selected.displayFileName + " · Herunterladen " + (i + 1) + "/" + nodeIds.size());
                    client.downloadImages(List.of(nodeIds.get(i)), tmpPngDir);
                }

                List<File> pngs = new ArrayList<>();
                File[] files = tmpPngDir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        if (f.isFile()) pngs.add(f);
                    }
                }
                File outDir = new File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "apHack_decoded"
                );
                setDownloadProgress(true, 0, 1);
                setHeartbeatDetail(selected.displayFileName + " · RGB-Decode");
                File restored = RgbCodec.decodeRgbPngsToFile(pngs, outDir);
                appendLog("[DECODE OK] " + restored.getAbsolutePath());
            } catch (Exception e) {
                appendLog("[DECODE FEHLER] " + e.getMessage());
                if (isUnauthorizedError(e)) {
                    openWebViewForLogin("401 Unauthorized – bitte im WebView einloggen", false);
                }
            } finally {
                stopHeartbeat();
            }
        });
    }

    private void deleteAlbumAndFiles(AmazonPhotosClient.AlbumEntry selected) {
        if (client == null) return;
        startHeartbeat("DELETE_ALBUM", selected.displayFileName + " · Löschen");
        setDownloadProgress(true, 0, 1);
        queryExecutor.execute(() -> {
            try {
                List<String> childIds = client.listAlbumPhotoIdsFallback(selected.id);
                if (!childIds.isEmpty()) {
                    client.trash(childIds, "");
                }
                try {
                    client.deleteAlbumAndChildren(selected.id, List.of());
                    appendLog("[DELETE OK] Album & Bilder gelöscht: " + selected.name);
                } catch (IOException albumErr) {
                    if (albumErr.getMessage() != null && albumErr.getMessage().contains("403")) {
                        String archivedName = "apHack_DELETED_" + selected.id;
                        client.renameAlbum(selected.id, archivedName);
                        appendLog("[DELETE WARN] Album 403 gesperrt -> umbenannt zu " + archivedName);
                    } else {
                        throw albumErr;
                    }
                }
                loadedAlbums.remove(selected);
                saveAlbumsToDiskCache(loadedAlbums);
                runOnUiThread(() -> fileAdapter.notifyDataSetChanged());
            } catch (Exception e) {
                appendLog("[DELETE FEHLER] " + e.getMessage());
                if (isUnauthorizedError(e)) {
                    openWebViewForLogin("401 Unauthorized – bitte im WebView einloggen", false);
                } else {
                    setLogExpanded(true);
                }
            } finally {
                stopHeartbeat();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshSettingsUi();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        requestNotificationPermissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(),
                granted -> {
                    appendLog(granted ? "[NOTIF] Berechtigung erteilt." : "[NOTIF] Berechtigung abgelehnt.");
                    refreshSettingsUi();
                }
        );

        pickDownloadTreeLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenDocumentTree(),
                uri -> {
                    if (uri == null) return;
                    final int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                    try {
                        getContentResolver().takePersistableUriPermission(uri, flags);
                    } catch (Exception ignored) {
                    }
                    prefs.edit().putString(PREF_DOWNLOAD_TREE_URI, uri.toString()).apply();
                    appendLog("[SETTINGS] Download-Ordner gespeichert: " + uri);
                    refreshSettingsUi();
                }
        );

        View rootView = findViewById(R.id.root_layout);
        View contentColumn = findViewById(R.id.content_column);
        View bottomNavCard = findViewById(R.id.bottom_nav_card);
        ViewCompat.setOnApplyWindowInsetsListener(rootView, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            contentColumn.setPadding(
                    dp(14) + bars.left,
                    dp(14) + bars.top,
                    dp(14) + bars.right,
                    dp(6)
            );
            ViewGroup.MarginLayoutParams navLp = (ViewGroup.MarginLayoutParams) bottomNavCard.getLayoutParams();
            navLp.leftMargin = dp(14) + bars.left;
            navLp.rightMargin = dp(14) + bars.right;
            navLp.bottomMargin = dp(10) + bars.bottom;
            bottomNavCard.setLayoutParams(navLp);
            return insets;
        });

        cookieInput = findViewById(R.id.cookie_input);
        cookieInputLayout = findViewById(R.id.cookie_input_layout);
        authStatusText = findViewById(R.id.auth_status_text);
        uploadStatsCard = findViewById(R.id.upload_stats_card);
        uploadStatsStep = findViewById(R.id.upload_stats_step);
        uploadStatsDetail = findViewById(R.id.upload_stats_detail);
        downloadStatusTitle = findViewById(R.id.download_status_title);
        downloadStatusSub = findViewById(R.id.download_status_sub);
        globalProgressBar = findViewById(R.id.global_progress_bar);
        uploadProgressBar = findViewById(R.id.upload_progress_bar);
        downloadProgressBar = findViewById(R.id.download_progress_bar);
        outputView = findViewById(R.id.output_view);
        logScrollView = findViewById(R.id.log_scroll_view);
        toggleHeartbeatButton = findViewById(R.id.btn_toggle_heartbeat);
        webviewLoginButton = findViewById(R.id.webview_login_button);
        uploadContainer = findViewById(R.id.upload_container);
        downloadContainer = findViewById(R.id.download_container);
        settingsContainer = findViewById(R.id.settings_container);
        webviewContainer = findViewById(R.id.webview_container);
        amazonWebView = findViewById(R.id.amazon_webview);
        filesRecyclerView = findViewById(R.id.files_recycler_view);

        settingsPngSizeInput = findViewById(R.id.settings_png_size_input);
        settingsPngSizeLabel = findViewById(R.id.settings_png_size_label);
        settingsDownloadDirLabel = findViewById(R.id.settings_download_dir_label);
        settingsPermsStatus = findViewById(R.id.settings_perms_status);

        Button savePngSizeButton = findViewById(R.id.btn_save_png_size);
        Button pickDownloadDirButton = findViewById(R.id.btn_pick_download_dir);
        Button requestBatteryOptButton = findViewById(R.id.btn_request_battery_opt);
        Button requestNotifPermButton = findViewById(R.id.btn_request_notif_perm);

        Button captureCookiesButton = findViewById(R.id.capture_cookies_button);
        Button encodeUploadButton = findViewById(R.id.encode_upload_button);
        Button refreshFilesButton = findViewById(R.id.btn_refresh_files);
        Button toggleTerminalButton = findViewById(R.id.btn_toggle_terminal);
        BottomNavigationView bottomNav = findViewById(R.id.bottom_nav);

        fileAdapter = new FileAdapter();
        filesRecyclerView.setLayoutManager(new LinearLayoutManager(this));
        filesRecyclerView.setAdapter(fileAdapter);
        loadAlbumsFromDiskCache();

        setupWebView();
        updateToggleHeartbeatButtonLabel();
        setLogExpanded(false);
        refreshSettingsUi();

        savePngSizeButton.setOnClickListener(v -> {
            String raw = settingsPngSizeInput.getText() != null
                    ? settingsPngSizeInput.getText().toString().trim()
                    : "";
            try {
                int parsed = Integer.parseInt(raw);
                if (parsed < 256 || parsed > 8192) {
                    appendLog("[SETTINGS] Ungültige PNG-Größe (erlaubt: 256..8192).");
                    return;
                }
                prefs.edit().putInt(PREF_PNG_SIZE, parsed).apply();
                appendLog("[SETTINGS] PNG-Größe gespeichert: " + parsed + " px");
                refreshSettingsUi();
            } catch (NumberFormatException e) {
                appendLog("[SETTINGS] Bitte eine gültige Zahl für PNG-Größe eingeben.");
            }
        });

        pickDownloadDirButton.setOnClickListener(v -> pickDownloadTreeLauncher.launch(null));
        requestBatteryOptButton.setOnClickListener(v -> requestBatteryOptimizationExemption());
        requestNotifPermButton.setOnClickListener(v -> requestNotificationPermissionIfNeeded());

        refreshFilesButton.setOnClickListener(v -> loadAlbumList(true));
        toggleTerminalButton.setOnClickListener(v -> setLogExpanded(!logExpanded));
        toggleHeartbeatButton.setOnClickListener(v -> toggleHeartbeatPause());

        webviewLoginButton.setOnClickListener(v -> openWebViewForLogin("Bitte im WebView einloggen", false));

        captureCookiesButton.setOnClickListener(v -> {
            String cookies = collectCookiesFromManager(amazonWebView.getUrl());
            if (cookies.isBlank()) {
                cookies = cookieInput.getText().toString().trim();
            }
            cookieInput.setText(cookies);
            manualLoginInProgress.set(false);
            autoCookieCaptured.set(true);
            webviewContainer.setVisibility(View.GONE);
            cookieInputLayout.setVisibility(View.GONE);
            webviewLoginButton.setVisibility(View.GONE);
            initializeClientWithCookies(cookies);
        });

        pickAnyFileLauncher = registerForActivityResult(
                new ActivityResultContracts.GetContent(),
                uri -> {
                    if (uri == null) {
                        stopHeartbeat();
                        appendLog("[PICKER] Abgebrochen.");
                        return;
                    }
                    setUploadProgress(true, 0, 1);
                    encodeUploadExecutor.execute(() -> {
                        File src = null;
                        File workDir = new File(getCacheDir(), "rgb_out");
                        try {
                            String originalName = resolveDisplayName(uri);
                            src = copyUriToCache(uri, originalName);
                            long sourceDateMs = src.lastModified();

                            if (client == null) {
                                if (initializingClient.get()) {
                                    setHeartbeatDetail("Warte auf Initialisierung...");
                                    long deadline = System.currentTimeMillis() + 15_000L;
                                    while (client == null && initializingClient.get() && System.currentTimeMillis() < deadline) {
                                        Thread.sleep(200L);
                                    }
                                }
                                if (client == null) {
                                    String rawCookies = cookieInput.getText().toString();
                                    if (hasSessionCookies(rawCookies)) {
                                        setHeartbeatDetail("Initialisiere Client...");
                                        Map<String, String> cookies = TreeHelper.buildCookieMap(rawCookies);
                                        client = new AmazonPhotosClient(cookies, null, this::appendLog);
                                        client.initialize();
                                    } else {
                                        appendLog("[UPLOAD FEHLER] Kein aktiver Client.");
                                        openWebViewForLogin("Anmeldung erforderlich für Upload", false);
                                        return;
                                    }
                                }
                            }

                            setHeartbeatDetail("RGB-Codierung (" + getPngSizePx() + " px)...");
                            List<RgbCodec.EncodedChunk> chunks = RgbCodec.encodeFileToRgbPngs(
                                    src, originalName, sourceDateMs, workDir,
                                    (cur, tot, name) -> {
                                        totalChunksCount = tot;
                                        completedChunksCount = cur;
                                        setUploadProgress(false, cur, tot);
                                        setHeartbeatDetail("Codiert " + cur + "/" + tot);
                                    }
                            );

                            String albumName = RgbCodec.buildAlbumTag(originalName);
                            setHeartbeatDetail("Erstelle Album...");
                            JSONObject album = client.createAlbum(albumName, new ArrayList<>());
                            String albumId = album.optString("id", "");

                            List<String> uploadedIds = new ArrayList<>();
                            totalChunksCount = chunks.size();
                            setUploadProgress(false, 0, chunks.size());
                            updateStatsUi("Upload 0/" + chunks.size(), 0, chunks.size());
                            for (int i = 0; i < chunks.size(); i++) {
                                RgbCodec.EncodedChunk c = chunks.get(i);
                                completedChunksCount = i + 1;
                                setUploadProgress(false, i + 1, chunks.size());
                                setHeartbeatDetail("Upload " + (i + 1) + "/" + chunks.size());
                                String resp = client.uploadImage(c.pngFile, client.getRootId());
                                String nodeId = extractNodeIdFromUploadResponse(resp);
                                if (nodeId != null && !nodeId.isEmpty()) {
                                    uploadedIds.add(nodeId);
                                    client.patchNodeDateTo2000(nodeId);
                                }
                            }
                            if (!albumId.isEmpty() && !uploadedIds.isEmpty()) {
                                setHeartbeatDetail("Verknüpfe Album...");
                                final int batchSize = 25;
                                for (int start = 0; start < uploadedIds.size(); start += batchSize) {
                                    int end = Math.min(start + batchSize, uploadedIds.size());
                                    List<String> batch = uploadedIds.subList(start, end);
                                    client.modifyAlbumChildren(albumId, batch, "add");
                                }
                                client.patchNodeDateTo2000(albumId);
                            }
                            setHeartbeatDetail("Fertig: " + originalName);
                            appendLog("[FERTIG] " + originalName);
                            lastAlbumsFetchMs = 0L;
                        } catch (Throwable t) {
                            setHeartbeatDetail("Fehler: " + t.getMessage());
                            appendLog("[UPLOAD FEHLER] " + t.getMessage());
                            if (isUnauthorizedError(t)) {
                                openWebViewForLogin("401 Unauthorized – bitte im WebView einloggen", false);
                            }
                        } finally {
                            deleteRecursive(src);
                            deleteRecursive(workDir);
                            stopHeartbeat();
                        }
                    });
                }
        );

        encodeUploadButton.setOnClickListener(v -> {
            requestNotificationPermissionIfNeeded();
            startHeartbeat("PICK_ENCODE_UPLOAD", "Warte auf Datei...");
            pickAnyFileLauncher.launch("*/*");
        });

        bottomNav.setOnItemSelectedListener(item -> {
            int id = item.getItemId();
            if (id == R.id.nav_upload) {
                uploadContainer.setVisibility(View.VISIBLE);
                downloadContainer.setVisibility(View.GONE);
                settingsContainer.setVisibility(View.GONE);
                return true;
            } else if (id == R.id.nav_download) {
                uploadContainer.setVisibility(View.GONE);
                downloadContainer.setVisibility(View.VISIBLE);
                settingsContainer.setVisibility(View.GONE);
                loadAlbumList(false);
                return true;
            } else if (id == R.id.nav_settings) {
                uploadContainer.setVisibility(View.GONE);
                downloadContainer.setVisibility(View.GONE);
                settingsContainer.setVisibility(View.VISIBLE);
                refreshSettingsUi();
                return true;
            }
            return false;
        });

        startSilentAutoLogin();
    }

    private class FileAdapter extends RecyclerView.Adapter<FileAdapter.ViewHolder> {

        class ViewHolder extends RecyclerView.ViewHolder {
            final TextView title;
            final ImageButton infoBtn;
            final ImageButton downloadBtn;
            final ImageButton deleteBtn;

            ViewHolder(View itemView) {
                super(itemView);
                title = itemView.findViewById(R.id.file_title);
                infoBtn = itemView.findViewById(R.id.btn_info);
                downloadBtn = itemView.findViewById(R.id.btn_download);
                deleteBtn = itemView.findViewById(R.id.btn_delete);
            }
        }

        @NonNull
        @Override
        public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_file_row, parent, false);
            return new ViewHolder(v);
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            AmazonPhotosClient.AlbumEntry entry = loadedAlbums.get(position);
            holder.title.setText(entry.displayFileName);
            holder.infoBtn.setOnClickListener(v -> showInfoDialog(entry));
            holder.downloadBtn.setOnClickListener(v -> downloadAndDecodeAlbum(entry));
            holder.deleteBtn.setOnClickListener(v -> deleteAlbumAndFiles(entry));
        }

        @Override
        public int getItemCount() {
            return loadedAlbums.size();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (autoLoginFallbackRunnable != null) {
            mainHandler.removeCallbacks(autoLoginFallbackRunnable);
        }
        stopHeartbeat();
        stopTransferNotification();
        if (amazonWebView != null) amazonWebView.destroy();
        if (client != null) client.shutdown();
        heartbeatExecutor.shutdownNow();
        queryExecutor.shutdownNow();
        encodeUploadExecutor.shutdownNow();
        initExecutor.shutdownNow();
    }
}
