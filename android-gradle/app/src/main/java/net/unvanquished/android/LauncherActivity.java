package net.unvanquished.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.hivebreak.game.AdBridge;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hivebreak launcher & first-launch asset installer.
 * - Downloads and MD5-verifies official Unvanquished 0.56.2 .dpk assets on first launch.
 * - Provides quick Play launch, optional "Support Developer (Watch Ad)", "Contact Developer",
 *   EU/EEA Privacy Settings consent helper, and GPLv3 / CC BY-SA 2.5 Credits & License dialog.
 */
public class LauncherActivity extends Activity {
    private static final String TAG = "HivebreakLauncher";
    private static final String VERSION = "0.56.2";
    private static final String DEVELOPER_EMAIL = "Adjouda149@gmail.com";
    private static final String GITHUB_ISSUES_URL = "https://github.com/Xxxx-art-dot/hivebreak-android/issues";
    private static final String PRIVACY_POLICY_URL = "https://xxxx-art-dot.github.io/hivebreak-android/privacy-policy.html";

    private static final String PRIVACY_PREFS = "hivebreak_privacy";
    private static final String KEY_CONSENT_ANSWERED = "gdpr_consent_answered";
    private static final String KEY_PERSONALIZED_ADS = "gdpr_personalized_ads";

    private static final Set<String> EEA_COUNTRIES = new HashSet<>(Arrays.asList(
        "AT", "BE", "BG", "HR", "CY", "CZ", "DK", "EE", "FI", "FR",
        "DE", "GR", "HU", "IS", "IE", "IT", "LV", "LI", "LT", "LU",
        "MT", "NL", "NO", "PL", "PT", "RO", "SK", "SI", "ES", "SE",
        "GB", "CH"
    ));

    private static final String[] CDN_MIRRORS = {
        "https://cdn.unvanquished.net/unvanquished_" + VERSION + "/pkg",
        "http://unvcdn.viech.name/unvanquished_" + VERSION + "/pkg",
        "http://cdn.illwieckz.net/unvanquished/unvanquished_" + VERSION + "/pkg",
        "https://webseed.unv.kangz.net/unvanquished_" + VERSION + "/pkg"
    };

    private TextView statusText;
    private TextView detailText;
    private ProgressBar progressBar;
    private Button playBtn;
    private Button retryBtn;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile boolean downloading = false;

    private static final class PakEntry {
        final String md5;
        final String filename;
        PakEntry(String md5, String filename) {
            this.md5 = md5;
            this.filename = filename;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        applyImmersiveFullscreen();

        // Initialize Start.io SDK idempotently and apply saved consent choice
        AdBridge.init(this, BuildConfig.DEBUG);
        SharedPreferences prefs = getSharedPreferences(PRIVACY_PREFS, MODE_PRIVATE);
        if (prefs.getBoolean(KEY_CONSENT_ANSWERED, false)) {
            AdBridge.setEuropeanConsent(this, prefs.getBoolean(KEY_PERSONALIZED_ADS, false));
        }

        boolean installed = areCoreAssetsInstalled(getPkgDir());
        buildUi(installed);

        // Offer a clean, non-blocking consent prompt once for EEA/EU locales
        if (!prefs.getBoolean(KEY_CONSENT_ANSWERED, false) && isEeaLocale()) {
            showPrivacyDialog(false);
        }

        if (!installed) {
            startAssetDownload();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveFullscreen();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersiveFullscreen();
        }
    }

    @Override
    protected void onDestroy() {
        cancelled.set(true);
        AdBridge.destroy(this);
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void applyImmersiveFullscreen() {
        View decor = getWindow().getDecorView();
        if (decor == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                );
            }
        } else {
            decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            );
        }
    }

    private boolean isEeaLocale() {
        String country = Locale.getDefault().getCountry();
        return country != null && EEA_COUNTRIES.contains(country.toUpperCase(Locale.US));
    }

    private File getPkgDir() {
        File ext = getExternalFilesDir(null);
        File pkg = new File(ext != null ? ext : getFilesDir(), "pkg");
        if (!pkg.exists()) pkg.mkdirs();
        return pkg;
    }

    private boolean areCoreAssetsInstalled(File pkgDir) {
        File core = new File(pkgDir, "unvanquished_" + VERSION + ".dpk");
        if (!core.exists() || core.length() < 100_000) {
            return false;
        }
        String[] files = pkgDir.list((d, name) -> name.endsWith(".dpk"));
        return files != null && files.length >= 25;
    }

    private void launchGame() {
        Intent intent = new Intent(this, UnvanquishedActivity.class);
        startActivity(intent);
        finish();
    }

    private Button createStyledButton(String text, int bgColor, int strokeColor, int textColor, float textSizeSp) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setTextColor(textColor);
        btn.setTextSize(textSizeSp);
        btn.setAllCaps(false);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        int padH = dp(16);
        int padV = dp(9);
        btn.setPadding(padH, padV, padH, padV);

        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadius(dp(8));
        gd.setStroke(dp(1), strokeColor);
        btn.setBackground(gd);
        return btn;
    }

    private void buildUi(boolean assetsInstalled) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.parseColor("#0A1019"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#0A1019"));
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("HIVEBREAK");
        title.setTextColor(Color.parseColor("#00E5FF"));
        title.setTextSize(32f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText(assetsInstalled
            ? "Sci-Fi FPS / RTS • v" + BuildConfig.VERSION_NAME + " (Unvanquished " + VERSION + ")"
            : "First-Time Game Data Setup (Unvanquished v" + VERSION + " • ~500 MB)");
        sub.setTextColor(Color.parseColor("#90A4AE"));
        sub.setTextSize(13f);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, dp(4), 0, dp(14));
        root.addView(sub);

        statusText = new TextView(this);
        statusText.setText(assetsInstalled
            ? "Game data verified and ready"
            : "Connecting to official Unvanquished CDN...");
        statusText.setTextColor(Color.WHITE);
        statusText.setTextSize(15f);
        statusText.setGravity(Gravity.CENTER);
        root.addView(statusText);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(1000);
        progressBar.setProgress(assetsInstalled ? 1000 : 0);
        progressBar.setVisibility(assetsInstalled ? View.GONE : View.VISIBLE);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
            dp(420), LinearLayout.LayoutParams.WRAP_CONTENT);
        pbLp.topMargin = dp(10);
        pbLp.bottomMargin = dp(8);
        root.addView(progressBar, pbLp);

        detailText = new TextView(this);
        detailText.setText(assetsInstalled ? "" : "Preparing...");
        detailText.setVisibility(assetsInstalled ? View.GONE : View.VISIBLE);
        detailText.setTextColor(Color.parseColor("#B0BEC5"));
        detailText.setTextSize(13f);
        detailText.setGravity(Gravity.CENTER);
        root.addView(detailText);

        // Primary action row: PLAY (when ready) or RETRY (if download fails)
        LinearLayout primaryRow = new LinearLayout(this);
        primaryRow.setOrientation(LinearLayout.HORIZONTAL);
        primaryRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams primLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        primLp.topMargin = dp(16);

        playBtn = createStyledButton(
            "PLAY HIVEBREAK",
            Color.parseColor("#00838F"),
            Color.parseColor("#00E5FF"),
            Color.WHITE,
            16f
        );
        playBtn.setMinimumWidth(dp(220));
        playBtn.setVisibility(assetsInstalled ? View.VISIBLE : View.GONE);
        playBtn.setOnClickListener(v -> launchGame());
        primaryRow.addView(playBtn);

        retryBtn = createStyledButton(
            "RETRY DOWNLOAD",
            Color.parseColor("#8E2424"),
            Color.parseColor("#FF8A80"),
            Color.WHITE,
            15f
        );
        retryBtn.setVisibility(View.GONE);
        retryBtn.setOnClickListener(v -> startAssetDownload());
        primaryRow.addView(retryBtn);

        root.addView(primaryRow, primLp);

        // Secondary Row 1: Support Developer (Watch Ad) + Contact Developer
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams r1Lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        r1Lp.topMargin = dp(14);

        Button supportBtn = createStyledButton(
            "Support Developer (Watch Ad)",
            Color.parseColor("#132234"),
            Color.parseColor("#2B4968"),
            Color.parseColor("#CFD8DC"),
            12.5f
        );
        supportBtn.setOnClickListener(v -> AdBridge.showRewardedVideo(new AdBridge.RewardCallback() {
            @Override
            public void onRewarded() {
                Toast.makeText(
                    LauncherActivity.this,
                    "Thank you for supporting Hivebreak!",
                    Toast.LENGTH_LONG
                ).show();
            }

            @Override
            public void onNotReady() {
                String msg = AdBridge.didRewardedFailLast()
                    ? "No ad available right now — please try again later."
                    : "Ad is still loading — please try again in a moment.";
                Toast.makeText(
                    LauncherActivity.this,
                    msg,
                    Toast.LENGTH_SHORT
                ).show();
            }
        }));
        row1.addView(supportBtn);

        Button contactBtn = createStyledButton(
            "Contact Developer",
            Color.parseColor("#132234"),
            Color.parseColor("#00ACC1"),
            Color.parseColor("#E0F7FA"),
            12.5f
        );
        contactBtn.setOnClickListener(v -> showContactDialog());
        LinearLayout.LayoutParams ctLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ctLp.leftMargin = dp(10);
        row1.addView(contactBtn, ctLp);
        root.addView(row1, r1Lp);

        // Secondary Row 2: Privacy Settings + Credits & License
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams r2Lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        r2Lp.topMargin = dp(10);

        Button privacyBtn = createStyledButton(
            "Privacy Settings",
            Color.parseColor("#132234"),
            Color.parseColor("#2B4968"),
            Color.parseColor("#B0BEC5"),
            12f
        );
        privacyBtn.setOnClickListener(v -> showPrivacyDialog(true));
        row2.addView(privacyBtn);

        Button creditsBtn = createStyledButton(
            "Credits & License",
            Color.parseColor("#132234"),
            Color.parseColor("#2B4968"),
            Color.parseColor("#B0BEC5"),
            12f
        );
        creditsBtn.setOnClickListener(v -> showCreditsDialog());
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cLp.leftMargin = dp(10);
        row2.addView(creditsBtn, cLp);
        root.addView(row2, r2Lp);

        scroll.addView(root);
        setContentView(scroll);
    }

    private void showContactDialog() {
        new AlertDialog.Builder(this)
            .setTitle("Contact Developer")
            .setMessage(
                "Need help, found a bug, or have feedback about Hivebreak?\n\n" +
                "Email: " + DEVELOPER_EMAIL + "\n" +
                "GitHub: https://github.com/Xxxx-art-dot/hivebreak-android\n\n" +
                "Note: Modded PC servers that ship custom x86_64 binaries are not supported on ARM64 — " +
                "please use official or vanilla 0.56.2 servers for online play."
            )
            .setPositiveButton("Send Email", (d, w) -> openDeveloperEmail())
            .setNeutralButton("Report on GitHub", (d, w) -> openBrowserUrl(GITHUB_ISSUES_URL))
            .setNegativeButton("Privacy Policy", (d, w) -> openBrowserUrl(PRIVACY_POLICY_URL))
            .show();
    }

    private void openDeveloperEmail() {
        String subject = "Hivebreak v" + BuildConfig.VERSION_NAME + " Support";
        String body = "\n\n---\nApp: Hivebreak " + BuildConfig.VERSION_NAME
            + " (" + BuildConfig.VERSION_CODE + ")\n"
            + "Device: " + Build.MANUFACTURER + " " + Build.MODEL + "\n"
            + "Android: " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")\n";
        try {
            Uri uri = Uri.parse(
                "mailto:" + DEVELOPER_EMAIL
                    + "?subject=" + Uri.encode(subject)
                    + "&body=" + Uri.encode(body)
            );
            Intent emailIntent = new Intent(Intent.ACTION_SENDTO, uri);
            startActivity(Intent.createChooser(emailIntent, "Contact Hivebreak Developer"));
        } catch (Exception e) {
            copyEmailFallback();
        }
    }

    private void copyEmailFallback() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Developer Email", DEVELOPER_EMAIL));
                Toast.makeText(
                    this,
                    "No email app found — copied " + DEVELOPER_EMAIL + " to clipboard",
                    Toast.LENGTH_LONG
                ).show();
                return;
            }
        } catch (Exception ignored) {
        }
        Toast.makeText(this, "Email: " + DEVELOPER_EMAIL, Toast.LENGTH_LONG).show();
    }

    private void openBrowserUrl(String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "Could not open browser: " + url, Toast.LENGTH_LONG).show();
        }
    }

    private void showPrivacyDialog(boolean cancelable) {
        new AlertDialog.Builder(this)
            .setTitle("Privacy & Ad Preferences")
            .setMessage(
                "Hivebreak is free to play and displays occasional non-gameplay ads via Start.io " +
                "(only at match end, disconnect, or when you tap Support Developer).\n\n" +
                "Choose whether Start.io may show personalized ads using your Advertising ID, " +
                "or non-personalized contextual ads. You can change this anytime in Privacy Settings."
            )
            .setCancelable(cancelable)
            .setPositiveButton("Personalized Ads", (d, w) -> saveConsentChoice(true))
            .setNegativeButton("Non-Personalized", (d, w) -> saveConsentChoice(false))
            .show();
    }

    private void saveConsentChoice(boolean personalized) {
        getSharedPreferences(PRIVACY_PREFS, MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CONSENT_ANSWERED, true)
            .putBoolean(KEY_PERSONALIZED_ADS, personalized)
            .apply();
        AdBridge.setEuropeanConsent(this, personalized);
        Toast.makeText(
            this,
            personalized ? "Saved: Personalized ads enabled" : "Saved: Non-personalized ads only",
            Toast.LENGTH_SHORT
        ).show();
    }

    private void showCreditsDialog() {
        new AlertDialog.Builder(this)
            .setTitle("Hivebreak — Credits & Licenses")
            .setMessage(
                "Hivebreak is an Android ARM64 port based on Unvanquished.\n\n" +
                "Engine: Daemon Engine (GPLv3)\n" +
                "Upstream Game Code: Unvanquished (GPLv3)\n" +
                "Upstream Source: https://github.com/Unvanquished/Unvanquished\n" +
                "Android Port Source: https://github.com/Xxxx-art-dot/hivebreak-android\n" +
                "Game Assets: Unvanquished Development Team (CC BY-SA 2.5)\n" +
                "Contact: " + DEVELOPER_EMAIL + "\n\n" +
                "Libraries: SDL3 (zlib), OpenAL Soft (LGPL), Nettle/GMP, libwebp, libpng, libjpeg-turbo, Opus, Vorbis.\n\n" +
                "Game data (.dpk) is downloaded unaltered from official Unvanquished CDN mirrors."
            )
            .setPositiveButton("OK", null)
            .show();
    }

    private void startAssetDownload() {
        if (downloading) return;
        downloading = true;
        cancelled.set(false);
        runOnUiThread(() -> {
            retryBtn.setVisibility(View.GONE);
            playBtn.setVisibility(View.GONE);
            progressBar.setVisibility(View.VISIBLE);
            detailText.setVisibility(View.VISIBLE);
            statusText.setText("Fetching package manifest (v" + VERSION + ")...");
            detailText.setText("Please stay on Wi-Fi (~500 MB total)");
        });

        Thread t = new Thread(() -> {
            File pkgDir = getPkgDir();
            try {
                String workingMirror = null;
                List<PakEntry> entries = null;
                for (String mirror : CDN_MIRRORS) {
                    if (cancelled.get()) return;
                    try {
                        entries = fetchManifest(mirror + "/md5sums");
                        if (!entries.isEmpty()) {
                            workingMirror = mirror;
                            break;
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Mirror failed: " + mirror + " (" + e.getMessage() + ")");
                    }
                }
                if (workingMirror == null || entries == null || entries.isEmpty()) {
                    failUi("Could not reach Unvanquished CDN. Check internet connection.");
                    return;
                }

                int total = entries.size();
                for (int i = 0; i < total; i++) {
                    if (cancelled.get()) return;
                    PakEntry entry = entries.get(i);
                    File target = new File(pkgDir, entry.filename);
                    final int idx = i;

                    if (target.exists() && target.length() > 0 && verifyMd5(target, entry.md5)) {
                        runOnUiThread(() -> {
                            progressBar.setProgress(((idx + 1) * 1000) / total);
                            statusText.setText("Verified " + (idx + 1) + " / " + total);
                            detailText.setText(entry.filename + " (already installed)");
                        });
                        continue;
                    }

                    boolean ok = false;
                    List<String> tryOrder = new ArrayList<>();
                    tryOrder.add(workingMirror);
                    for (String m : CDN_MIRRORS) {
                        if (!m.equals(workingMirror)) tryOrder.add(m);
                    }
                    for (String mirror : tryOrder) {
                        if (cancelled.get()) return;
                        try {
                            downloadFile(mirror + "/" + entry.filename, target, idx, total, entry.filename);
                            if (verifyMd5(target, entry.md5)) {
                                ok = true;
                                workingMirror = mirror;
                                break;
                            } else {
                                target.delete();
                            }
                        } catch (Exception e) {
                            Log.w(TAG, "Download retry for " + entry.filename + ": " + e.getMessage());
                        }
                    }
                    if (!ok) {
                        failUi("Failed to download " + entry.filename + ". Tap Retry to resume.");
                        return;
                    }
                }

                runOnUiThread(() -> {
                    progressBar.setProgress(1000);
                    statusText.setText("All game files ready! Launching...");
                    detailText.setText("Starting Hivebreak...");
                    launchGame();
                });
            } catch (Exception e) {
                failUi("Setup error: " + e.getMessage());
            } finally {
                downloading = false;
            }
        }, "HivebreakAssetInstaller");
        t.start();
    }

    private void failUi(final String msg) {
        downloading = false;
        runOnUiThread(() -> {
            statusText.setText("Download paused");
            detailText.setText(msg);
            retryBtn.setVisibility(View.VISIBLE);
        });
    }

    private List<PakEntry> fetchManifest(String urlStr) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(15000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "Hivebreak-Android/" + VERSION);
        try {
            if (conn.getResponseCode() != 200) {
                throw new RuntimeException("HTTP " + conn.getResponseCode());
            }
            List<PakEntry> list = new ArrayList<>();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    int sp = line.indexOf(' ');
                    if (sp <= 0) continue;
                    String md5 = line.substring(0, sp).trim().toLowerCase(Locale.US);
                    String fn = line.substring(sp).trim();
                    if (fn.startsWith("*")) fn = fn.substring(1);
                    if (fn.endsWith(".dpk") && !fn.contains("/") && !fn.contains("..")) {
                        list.add(new PakEntry(md5, fn));
                    }
                }
            }
            return list;
        } finally {
            conn.disconnect();
        }
    }

    private void downloadFile(String urlStr, File dest, int idx, int total, String name) throws Exception {
        File tmp = new File(dest.getParentFile(), dest.getName() + ".part");
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "Hivebreak-Android/" + VERSION);
        try {
            if (conn.getResponseCode() != 200) {
                throw new RuntimeException("HTTP " + conn.getResponseCode());
            }
            final long fileLen = conn.getContentLengthLong();
            long written = 0;
            long startNs = System.nanoTime();
            long lastUi = 0;
            byte[] buf = new byte[65536];
            try (InputStream in = new BufferedInputStream(conn.getInputStream(), 65536);
                 FileOutputStream fos = new FileOutputStream(tmp)) {
                int n;
                while (!cancelled.get() && (n = in.read(buf)) != -1) {
                    fos.write(buf, 0, n);
                    written += n;
                    long now = System.currentTimeMillis();
                    if (now - lastUi >= 120) {
                        lastUi = now;
                        final long curW = written;
                        double sec = Math.max(0.1, (System.nanoTime() - startNs) / 1e9);
                        final double mbps = (curW / (1024.0 * 1024.0)) / sec;
                        final int fileFrac = fileLen > 0 ? (int) ((curW * 1000L) / fileLen) : 500;
                        final int overall = (idx * 1000 + fileFrac) / total;
                        runOnUiThread(() -> {
                            progressBar.setProgress(overall);
                            statusText.setText("Downloading game assets (" + (idx + 1) + " / " + total + ")");
                            if (fileLen > 0) {
                                detailText.setText(String.format(Locale.US,
                                    "%s — %.1f / %.1f MB (%.1f MB/s)",
                                    name, curW / 1048576.0, fileLen / 1048576.0, mbps));
                            } else {
                                detailText.setText(String.format(Locale.US,
                                    "%s — %.1f MB (%.1f MB/s)",
                                    name, curW / 1048576.0, mbps));
                            }
                        });
                    }
                }
                fos.flush();
            }
            if (cancelled.get()) {
                tmp.delete();
                return;
            }
            if (dest.exists()) dest.delete();
            if (!tmp.renameTo(dest)) {
                throw new RuntimeException("Could not rename downloaded file");
            }
        } finally {
            conn.disconnect();
        }
    }

    private boolean verifyMd5(File f, String expectedHex) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[65536];
            try (InputStream in = new FileInputStream(f)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                }
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(32);
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b & 0xff));
            }
            return sb.toString().equalsIgnoreCase(expectedHex);
        } catch (Exception e) {
            return false;
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
