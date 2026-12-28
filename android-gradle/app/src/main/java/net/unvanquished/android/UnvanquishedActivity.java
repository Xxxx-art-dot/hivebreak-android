package net.unvanquished.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Build;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.RelativeLayout;
import android.widget.Toast;

import com.hivebreak.game.AdBridge;

import org.libsdl.app.SDLActivity;
import org.libsdl.app.SDLSurface;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

public class UnvanquishedActivity extends SDLActivity {
    private static final String TAG = "HivebreakAndroid";
    private static final String PREFS_NAME = "unv_android_hud";
    private static final String KEY_GFX_PRESET = "gfx_preset";
    private static final String KEY_HUD_ALPHA = "hud_alpha";
    private static final String KEY_SENSITIVITY = "touch_sensitivity";

    // Graphics presets: 0 = ULTRA FPS (540p, fast lighting), 1 = BALANCED (576p, normal maps), 2 = HIGH (648p, PBR)
    private static final String[] GFX_LABELS = { "GFX: ULTRA", "GFX: MED", "GFX: HIGH" };
    private static final int[] GFX_TARGET_HEIGHTS = { 540, 576, 648 };

    private static volatile TouchGuideOverlay sTouchOverlay;
    private static volatile boolean sLayoutSyncedOnce = false;
    private static final AtomicBoolean sDownloadCancel = new AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicLong sDownloadSeq =
        new java.util.concurrent.atomic.AtomicLong(0);
    private static volatile Thread sDownloadThread = null;

    public static native void nativeSetTouchLayout(float[] layout);
    public static native void nativeSetHudEditMode(boolean editing);
    public static native void nativeSetSensitivity(float sensitivity);
    public static native void nativeOnDownloadProgress(long bytes);
    public static native void nativeOnDownloadSize(long totalBytes);
    public static native void nativeOnDownloadFinished(boolean ok);

    private static final long MAX_DOWNLOAD_BYTES = 512L * 1024L * 1024L; // 512 MB safety cap

    private static URL parseSafeHttpUrl(String raw) throws Exception {
        if (raw == null) throw new IllegalArgumentException("Empty URL");
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) throw new IllegalArgumentException("Empty URL");
        // Reject explicit non-http(s) schemes (file:, ftp:, jar:, etc.)
        int schemeIdx = trimmed.indexOf("://");
        if (schemeIdx > 0) {
            String scheme = trimmed.substring(0, schemeIdx).toLowerCase(Locale.US);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                throw new SecurityException("Blocked unsupported URL scheme: " + scheme);
            }
        } else if (trimmed.contains(":")) {
            // Could be host:port/path (valid) vs file:/etc/passwd (block non-numeric after ':')
            int colon = trimmed.indexOf(':');
            int slash = trimmed.indexOf('/');
            if (slash < 0 || colon < slash) {
                String after = trimmed.substring(colon + 1, slash > 0 ? slash : trimmed.length());
                if (!after.matches("\\d{1,5}")) {
                    throw new SecurityException("Blocked non-HTTP URL: " + trimmed);
                }
            }
            trimmed = "http://" + trimmed;
        } else {
            trimmed = "http://" + trimmed;
        }
        URL parsed = new URL(trimmed);
        String proto = parsed.getProtocol().toLowerCase(Locale.US);
        if (!"http".equals(proto) && !"https".equals(proto)) {
            throw new SecurityException("Blocked protocol: " + proto);
        }
        return parsed;
    }

    public static void cancelHttpDownload() {
        sDownloadSeq.incrementAndGet();
        sDownloadCancel.set(true);
        Thread t = sDownloadThread;
        if (t != null) {
            t.interrupt();
        }
    }

    public static void startHttpDownload(
            final String pakserverUrlRaw,
            final String fileUrlRaw,
            final String destPath,
            final String referer) {
        cancelHttpDownload();
        sDownloadCancel.set(false);
        final long reqId = sDownloadSeq.incrementAndGet();

        Thread t = new Thread(() -> {
            boolean ok = false;
            File outFile = (destPath != null) ? new File(destPath) : null;
            HttpURLConnection conn = null;
            try {
                if (outFile == null || destPath.contains("..")) {
                    Log.w(TAG, "Rejected unsafe download path: " + destPath);
                    return;
                }
                final URL pakserverUrl = parseSafeHttpUrl(pakserverUrlRaw);
                final URL fileUrl = parseSafeHttpUrl(fileUrlRaw);

                // Step 1: Verify PAKSERVER permission file (matching desktop Daemon libcurl behavior:
                // HTTP 200 with either empty 0-byte file OR "ALLOW_UNRESTRICTED_DOWNLOAD" prefix).
                conn = (HttpURLConnection) pakserverUrl.openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(15000);
                conn.setRequestProperty("User-Agent", "Unvanquished/0.56.2 (Android)");
                if (referer != null && !referer.isEmpty()) {
                    conn.setRequestProperty("Referer", referer);
                }
                int code = conn.getResponseCode();
                if (code != 200) {
                    Log.w(TAG, "PAKSERVER check failed: HTTP " + code + " for " + pakserverUrl);
                    return;
                }
                byte[] magicBuf = new byte[64];
                int magicRead = 0;
                try (InputStream in = conn.getInputStream()) {
                    while (magicRead < magicBuf.length) {
                        int n = in.read(magicBuf, magicRead, magicBuf.length - magicRead);
                        if (n <= 0) break;
                        magicRead += n;
                    }
                }
                conn.disconnect();
                conn = null;
                if (magicRead > 0) {
                    String magic = new String(magicBuf, 0, magicRead, StandardCharsets.US_ASCII).trim();
                    if (!magic.isEmpty() && !magic.startsWith("ALLOW_UNRESTRICTED_DOWNLOAD")) {
                        Log.w(TAG, "PAKSERVER content mismatch: " + magic);
                        return;
                    }
                }
                if (sDownloadCancel.get() || sDownloadSeq.get() != reqId) return;

                // Step 2: Download actual .dpk package with streaming progress & 512 MB safety cap
                File parent = outFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                conn = (HttpURLConnection) fileUrl.openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setRequestProperty("User-Agent", "Unvanquished/0.56.2 (Android)");
                if (referer != null && !referer.isEmpty()) {
                    conn.setRequestProperty("Referer", referer);
                }
                code = conn.getResponseCode();
                if (code != 200) {
                    Log.w(TAG, "File download failed: HTTP " + code + " for " + fileUrl);
                    return;
                }
                long contentLen = conn.getContentLengthLong();
                if (contentLen > MAX_DOWNLOAD_BYTES) {
                    Log.w(TAG, "Rejected oversized server download: " + contentLen + " bytes");
                    return;
                }
                if (contentLen > 0 && sDownloadSeq.get() == reqId) {
                    nativeOnDownloadSize(contentLen);
                }
                long totalWritten = 0;
                byte[] buf = new byte[32768];
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 32768);
                     FileOutputStream fos = new FileOutputStream(outFile)) {
                    int n;
                    while (!sDownloadCancel.get() && sDownloadSeq.get() == reqId && (n = in.read(buf)) != -1) {
                        totalWritten += n;
                        if (totalWritten > MAX_DOWNLOAD_BYTES) {
                            Log.w(TAG, "Aborted download exceeding 512 MB cap");
                            return;
                        }
                        fos.write(buf, 0, n);
                        nativeOnDownloadProgress(totalWritten);
                    }
                    fos.flush();
                }
                if (!sDownloadCancel.get() && sDownloadSeq.get() == reqId) {
                    ok = true;
                    Log.i(TAG, "Downloaded " + totalWritten + " bytes -> " + destPath);
                }
            } catch (Exception e) {
                Log.w(TAG, "HTTP download error for " + fileUrlRaw + ": " + e.getMessage());
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
                if (!ok && outFile != null && outFile.exists()) {
                    outFile.delete();
                }
                if (sDownloadSeq.get() == reqId) {
                    try {
                        nativeOnDownloadFinished(ok);
                    } catch (UnsatisfiedLinkError ignored) {
                    }
                }
            }
        }, "HivebreakHttpDownload");
        t.setDaemon(true);
        sDownloadThread = t;
        t.start();
    }

    public static void setGameplayHudVisible(final boolean visible) {
        final TouchGuideOverlay overlay = sTouchOverlay;
        if (overlay != null) {
            if (!sLayoutSyncedOnce) {
                sLayoutSyncedOnce = true;
                overlay.pushLayoutToNative();
            }
            overlay.post(() -> overlay.setGameplayVisible(visible));
        }
    }

    private static int getGfxPreset(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        int p = sp.getInt(KEY_GFX_PRESET, 0);
        return Math.max(0, Math.min(2, p));
    }

    @Override
    protected SDLSurface createSDLSurface(Context context) {
        return new ScaledSDLSurface(context, GFX_TARGET_HEIGHTS[getGfxPreset(context)]);
    }

    @Override
    protected String[] getLibraries() {
        return new String[] {
            "c++_shared",
            "openal",
            "SDL3",
            "main"
        };
    }

    @Override
    protected String[] getArguments() {
        int preset = getGfxPreset(this);
        List<String> args = new ArrayList<>(Arrays.asList(
            "-set", "vm.cgame.type", "3",
            "-set", "vm.sgame.type", "3",
            "-set", "r_materialSystem", "0",
            "-set", "r_fullscreen", "1",
            "-set", "r_ext_multisample", "0",
            "-set", "r_glslCache", "0",
            "-set", "r_lazyShaders", "2",
            "-set", "r_realtimeLighting", "0",
            "-set", "r_highPrecisionRendering", "0",
            "-set", "r_bloom", "0",
            "-set", "r_SSAO", "0",
            "-set", "r_FXAA", "0",
            "-set", "r_toneMapping", "0",
            "-set", "r_reliefMapping", "0",
            "-set", "r_rimLighting", "0",
            "-set", "r_halfLambertLighting", "0",
            "-set", "r_reflectionMapping", "0",
            "-set", "cg_shadows", "0",
            "-set", "cg_drawGun", "2",
            "-set", "cg_drawFPS", "1",
            "-set", "cg_drawCrosshairFriendFoe", "2",
            "-set", "cg_drawCrosshairHit", "1",
            "-set", "cg_crosshairSize", "1.25",
            "-set", "r_swapInterval", "0",
            "-set", "audio.muteWhenMinimized", "1",
            "-set", "audio.muteWhenUnfocused", "1",
            "-set", "sensitivity", "2.5"
        ));

        if (preset == 0) {
            args.addAll(Arrays.asList(
                "-set", "r_normalMapping", "0",
                "-set", "r_physicalMapping", "0",
                "-set", "r_specularMapping", "0",
                "-set", "r_deluxeMapping", "0",
                "-set", "r_colorGrading", "0",
                "-set", "r_picMip", "1",
                "-set", "r_imageMaxDimension", "1024",
                "-set", "r_ext_texture_filter_anisotropic", "0",
                "-set", "r_textureMode", "GL_LINEAR_MIPMAP_NEAREST",
                "-set", "r_subdivisions", "12",
                "-set", "r_lodBias", "1"
            ));
        } else if (preset == 1) {
            args.addAll(Arrays.asList(
                "-set", "r_normalMapping", "1",
                "-set", "r_physicalMapping", "0",
                "-set", "r_specularMapping", "1",
                "-set", "r_deluxeMapping", "1",
                "-set", "r_colorGrading", "0",
                "-set", "r_picMip", "1",
                "-set", "r_imageMaxDimension", "1024",
                "-set", "r_ext_texture_filter_anisotropic", "2",
                "-set", "r_textureMode", "GL_LINEAR_MIPMAP_NEAREST",
                "-set", "r_subdivisions", "8",
                "-set", "r_lodBias", "1"
            ));
        } else {
            args.addAll(Arrays.asList(
                "-set", "r_normalMapping", "1",
                "-set", "r_physicalMapping", "1",
                "-set", "r_specularMapping", "1",
                "-set", "r_deluxeMapping", "1",
                "-set", "r_colorGrading", "1",
                "-set", "r_picMip", "0",
                "-set", "r_imageMaxDimension", "2048",
                "-set", "r_ext_texture_filter_anisotropic", "4",
                "-set", "r_textureMode", "GL_LINEAR_MIPMAP_LINEAR",
                "-set", "r_subdivisions", "4",
                "-set", "r_lodBias", "0"
            ));
        }
        return args.toArray(new String[0]);
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        f.delete();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        sLayoutSyncedOnce = false;
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (getWindow() != null && getWindow().getDecorView() != null) {
            getWindow().getDecorView().post(this::applyImmersiveFullscreen);
        }

        // Initialize Start.io AdBridge and bind native JNI callbacks strictly AFTER
        // SDLActivity.onCreate() has loaded libmain.so via loadLibraries().
        if (!mBrokenLibraries) {
            AdBridge.init(this, BuildConfig.DEBUG);
            AdBridge.bindNative();
        }

        // Clear any stale Adreno GLSL program binary caches
        File extDir = getExternalFilesDir(null);
        if (extDir != null) {
            deleteRecursive(new File(extDir, "glsl"));
            File pkgDir = new File(extDir, "pkg");
            if (!pkgDir.exists()) {
                pkgDir.mkdirs();
            }
        }
        deleteRecursive(new File(getCacheDir(), "glsl"));

        // Force mSurface to fill the full physical screen so SurfaceFlinger
        // hardware-upscales the fixed EGL buffer edge-to-edge.
        if (mSurface != null) {
            mSurface.setLayoutParams(
                new RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            );
        }

        // Add customizable touch HUD overlay (11 controls + live sensitivity + GFX presets)
        if (mLayout != null) {
            TouchGuideOverlay overlay = new TouchGuideOverlay(this);
            sTouchOverlay = overlay;
            mLayout.addView(
                overlay,
                new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            );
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
        AdBridge.destroy(this);
        sTouchOverlay = null;
        sLayoutSyncedOnce = false;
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

    private static final class ScaledSDLSurface extends SDLSurface {
        private final Matrix scaleMatrix = new Matrix();

        ScaledSDLSurface(Context ctx, int targetH) {
            super(ctx);
            try {
                DisplayMetrics dm = new DisplayMetrics();
                mDisplay.getRealMetrics(dm);
                int longSide = Math.max(dm.widthPixels, dm.heightPixels);
                int shortSide = Math.min(dm.widthPixels, dm.heightPixels);
                if (shortSide > targetH && longSide > 0) {
                    int targetW = Math.round((float) longSide * targetH / (float) shortSide);
                    targetW = (targetW + 7) & ~7;
                    Log.i(TAG, "Hardware-scaling EGL surface: " + longSide + "x" + shortSide
                        + " -> " + targetW + "x" + targetH);
                    getHolder().setFixedSize(targetW, targetH);
                }
            } catch (Exception e) {
                Log.w(TAG, "Could not apply fixed surface size", e);
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int w = MeasureSpec.getSize(widthMeasureSpec);
            int h = MeasureSpec.getSize(heightMeasureSpec);
            if (w > 0 && h > 0) {
                setMeasuredDimension(w, h);
            } else {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }
        }

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            int vw = v.getWidth();
            int vh = v.getHeight();
            if (vw > 1 && vh > 1 && mWidth > 1 && mHeight > 1
                    && (Math.abs(vw - mWidth) > 2f || Math.abs(vh - mHeight) > 2f)) {
                MotionEvent scaled = MotionEvent.obtain(event);
                scaleMatrix.setScale((mWidth - 1f) / (vw - 1f), (mHeight - 1f) / (vh - 1f));
                scaled.transform(scaleMatrix);
                boolean handled = super.onTouch(v, scaled);
                scaled.recycle();
                return handled;
            }
            return super.onTouch(v, event);
        }
    }

    private static final class TouchGuideOverlay extends View {
        // 0:ESC, 1:FIRE, 2:ALT, 3:JUMP, 4:REL, 5:USE, 6:FIRE2, 7:DUCK, 8:WPN, 9:BUY, 10:MOVE
        private static final int NUM_CONTROLS = 11;
        private static final String[] LABELS = {
            "ESC", "FIRE", "ALT", "JUMP", "REL", "USE", "FIRE", "DUCK", "WPN", "BUY", "MOVE"
        };
        private static final float[][] DEFAULTS = {
            { 0.06f, 0.11f, 0.055f }, // 0: ESC
            { 0.86f, 0.74f, 0.088f }, // 1: FIRE (shoot + drag aim!)
            { 0.74f, 0.82f, 0.068f }, // 2: ALT
            { 0.90f, 0.48f, 0.072f }, // 3: JUMP
            { 0.76f, 0.60f, 0.062f }, // 4: REL
            { 0.88f, 0.26f, 0.062f }, // 5: USE
            { 0.13f, 0.42f, 0.068f }, // 6: FIRE2 (left-side shoot)
            { 0.77f, 0.39f, 0.060f }, // 7: DUCK
            { 0.63f, 0.83f, 0.056f }, // 8: WPN (cycle weapon)
            { 0.23f, 0.11f, 0.055f }, // 9: BUY (armory / evolve)
            { 0.14f, 0.74f, 0.145f }, // 10: MOVE stick (with auto-sprint!)
        };

        private final float[] cx = new float[NUM_CONTROLS];
        private final float[] cy = new float[NUM_CONTROLS];
        private final float[] rad = new float[NUM_CONTROLS];

        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fireFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fireRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint selectedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barBtnPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        private final RectF hudToggleRect = new RectF();
        // Toolbar buttons: 0:SIZE-, 1:SIZE+, 2:SENS-, 3:SENS+, 4:ALPHA, 5:GFX, 6:RESET, 7:SAVE
        private final RectF[] toolRects = new RectF[8];

        private boolean gameplayVisible = false;
        private boolean editMode = false;
        private int selectedIdx = 1;
        private int dragIdx = -1;
        private float opacityScale = 0.65f;
        private float sensitivity = 2.5f;
        private int gfxPreset = 0;

        TouchGuideOverlay(Context ctx) {
            super(ctx);
            for (int i = 0; i < toolRects.length; i++) {
                toolRects[i] = new RectF();
            }

            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(3.5f);

            fillPaint.setStyle(Paint.Style.FILL);
            fireFillPaint.setStyle(Paint.Style.FILL);
            fireRingPaint.setStyle(Paint.Style.STROKE);
            fireRingPaint.setStrokeWidth(4.5f);

            selectedPaint.setStyle(Paint.Style.STROKE);
            selectedPaint.setStrokeWidth(6f);
            selectedPaint.setColor(0xFFFFD54F);

            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setFakeBoldText(true);

            barBgPaint.setStyle(Paint.Style.FILL);
            barBgPaint.setColor(0xD8101822);

            barBtnPaint.setStyle(Paint.Style.FILL);
            barBtnPaint.setColor(0xFF1F364D);

            barTextPaint.setColor(0xFFFFFFFF);
            barTextPaint.setTextAlign(Paint.Align.CENTER);
            barTextPaint.setFakeBoldText(true);

            loadFromPrefs();
        }

        private void loadDefaults() {
            for (int i = 0; i < NUM_CONTROLS; i++) {
                cx[i] = DEFAULTS[i][0];
                cy[i] = DEFAULTS[i][1];
                rad[i] = DEFAULTS[i][2];
            }
            opacityScale = 0.65f;
            sensitivity = 2.5f;
        }

        private void loadFromPrefs() {
            loadDefaults();
            SharedPreferences sp = getContext().getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            // Bump layout version key prefix to v2 so 11-control defaults load cleanly
            boolean hasV2 = sp.getBoolean("layout_v2", false);
            if (hasV2) {
                for (int i = 0; i < NUM_CONTROLS; i++) {
                    cx[i] = sp.getFloat("v2_c" + i + "_x", DEFAULTS[i][0]);
                    cy[i] = sp.getFloat("v2_c" + i + "_y", DEFAULTS[i][1]);
                    rad[i] = sp.getFloat("v2_c" + i + "_r", DEFAULTS[i][2]);
                }
            }
            opacityScale = sp.getFloat(KEY_HUD_ALPHA, 0.65f);
            sensitivity = sp.getFloat(KEY_SENSITIVITY, 2.5f);
            gfxPreset = getGfxPreset(getContext());
        }

        private void saveToPrefs() {
            SharedPreferences.Editor ed = getContext().getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit();
            ed.putBoolean("layout_v2", true);
            for (int i = 0; i < NUM_CONTROLS; i++) {
                ed.putFloat("v2_c" + i + "_x", cx[i]);
                ed.putFloat("v2_c" + i + "_y", cy[i]);
                ed.putFloat("v2_c" + i + "_r", rad[i]);
            }
            ed.putFloat(KEY_HUD_ALPHA, opacityScale);
            ed.putFloat(KEY_SENSITIVITY, sensitivity);
            ed.putInt(KEY_GFX_PRESET, gfxPreset);
            ed.apply();
        }

        void pushLayoutToNative() {
            float[] data = new float[NUM_CONTROLS * 3];
            for (int i = 0; i < NUM_CONTROLS; i++) {
                data[i * 3 + 0] = cx[i];
                data[i * 3 + 1] = cy[i];
                data[i * 3 + 2] = rad[i];
            }
            try {
                nativeSetTouchLayout(data);
                nativeSetSensitivity(sensitivity);
            } catch (UnsatisfiedLinkError ignored) {
            }
        }

        private void setEditMode(boolean enabled) {
            editMode = enabled;
            dragIdx = -1;
            try {
                nativeSetHudEditMode(enabled);
            } catch (UnsatisfiedLinkError ignored) {
            }
            invalidate();
        }

        void setGameplayVisible(boolean visible) {
            if (gameplayVisible != visible) {
                gameplayVisible = visible;
                invalidate();
            }
        }

        private void updateToolRects(float w, float h) {
            float btnW = w * 0.055f;
            float btnH = h * 0.072f;
            hudToggleRect.set(w * 0.125f, h * 0.072f, w * 0.125f + btnW, h * 0.072f + btnH);

            // Top edit toolbar: 8 buttons cleanly spaced across the top bar
            float barTop = h * 0.022f;
            float barH = h * 0.095f;
            float gap = w * 0.008f;
            float[] widths = {
                w * 0.068f, // 0: SZ-
                w * 0.068f, // 1: SZ+
                w * 0.095f, // 2: SENS-
                w * 0.095f, // 3: SENS+
                w * 0.095f, // 4: ALPHA
                w * 0.125f, // 5: GFX
                w * 0.092f, // 6: RESET
                w * 0.098f  // 7: SAVE
            };
            float totalW = gap * (widths.length - 1);
            for (float bw : widths) totalW += bw;
            float curX = (w - totalW) * 0.5f;
            for (int i = 0; i < widths.length; i++) {
                toolRects[i].set(curX, barTop, curX + widths[i], barTop + barH);
                curX += widths[i] + gap;
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 1 || h <= 1) return false;
            updateToolRects(w, h);

            float x = event.getX();
            float y = event.getY();
            int action = event.getActionMasked();

            if (!editMode) {
                if (gameplayVisible && action == MotionEvent.ACTION_DOWN && hudToggleRect.contains(x, y)) {
                    setEditMode(true);
                    return true;
                }
                return false;
            }

            if (action == MotionEvent.ACTION_DOWN) {
                for (int i = 0; i < toolRects.length; i++) {
                    if (toolRects[i].contains(x, y)) {
                        handleToolbarTap(i);
                        return true;
                    }
                }
                float minSide = Math.min(w, h);
                int best = -1;
                float bestDist = Float.MAX_VALUE;
                for (int i = 0; i < NUM_CONTROLS; i++) {
                    float dx = x - cx[i] * w;
                    float dy = y - cy[i] * h;
                    float rPx = rad[i] * minSide * 1.15f;
                    float d2 = dx * dx + dy * dy;
                    if (d2 <= rPx * rPx && d2 < bestDist) {
                        bestDist = d2;
                        best = i;
                    }
                }
                if (best >= 0) {
                    selectedIdx = best;
                    dragIdx = best;
                    invalidate();
                }
                return true;
            } else if (action == MotionEvent.ACTION_MOVE) {
                if (dragIdx >= 0) {
                    cx[dragIdx] = Math.max(0.03f, Math.min(0.97f, x / w));
                    cy[dragIdx] = Math.max(0.15f, Math.min(0.95f, y / h));
                    invalidate();
                }
                return true;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                dragIdx = -1;
                return true;
            }
            return true;
        }

        private void handleToolbarTap(int idx) {
            if (idx == 0) { // Size -
                float minR = (selectedIdx == 10) ? 0.085f : 0.038f;
                rad[selectedIdx] = Math.max(minR, rad[selectedIdx] - 0.008f);
            } else if (idx == 1) { // Size +
                float maxR = (selectedIdx == 10) ? 0.24f : 0.15f;
                rad[selectedIdx] = Math.min(maxR, rad[selectedIdx] + 0.008f);
            } else if (idx == 2) { // Sensitivity -
                sensitivity = Math.max(0.5f, Math.round((sensitivity - 0.25f) * 100f) / 100f);
                try { nativeSetSensitivity(sensitivity); } catch (UnsatisfiedLinkError ignored) {}
            } else if (idx == 3) { // Sensitivity +
                sensitivity = Math.min(8.0f, Math.round((sensitivity + 0.25f) * 100f) / 100f);
                try { nativeSetSensitivity(sensitivity); } catch (UnsatisfiedLinkError ignored) {}
            } else if (idx == 4) { // Opacity
                if (opacityScale < 0.5f) opacityScale = 0.65f;
                else if (opacityScale < 0.8f) opacityScale = 0.90f;
                else opacityScale = 0.35f;
            } else if (idx == 5) { // Graphics preset
                gfxPreset = (gfxPreset + 1) % 3;
                saveToPrefs();
                Toast.makeText(
                    getContext(),
                    GFX_LABELS[gfxPreset] + " saved — restart app to apply!",
                    Toast.LENGTH_SHORT
                ).show();
            } else if (idx == 6) { // Reset
                loadDefaults();
                try { nativeSetSensitivity(sensitivity); } catch (UnsatisfiedLinkError ignored) {}
                Toast.makeText(getContext(), "HUD & Sensitivity reset", Toast.LENGTH_SHORT).show();
            } else if (idx == 7) { // Save
                saveToPrefs();
                pushLayoutToNative();
                setEditMode(false);
                Toast.makeText(
                    getContext(),
                    String.format(Locale.US, "Saved! (Sens: %.2f)", sensitivity),
                    Toast.LENGTH_SHORT
                ).show();
                return;
            }
            invalidate();
        }

        private void drawControl(Canvas c, int idx, float w, float h, float minSide) {
            float x = cx[idx] * w;
            float y = cy[idx] * h;
            float r = rad[idx] * minSide;
            boolean isFire = (idx == 1 || idx == 6);

            int fillAlpha = Math.round((isFire ? 65 : 42) * opacityScale);
            int ringAlpha = Math.round((isFire ? 200 : 145) * opacityScale);
            int textAlpha = Math.round(220 * opacityScale);
            if (editMode) {
                fillAlpha = Math.max(fillAlpha, 85);
                ringAlpha = 235;
                textAlpha = 255;
            }

            if (isFire) {
                fireFillPaint.setColor((fillAlpha << 24) | 0x00FF5252);
                fireRingPaint.setColor((ringAlpha << 24) | 0x00FF8A80);
                c.drawCircle(x, y, r, fireFillPaint);
                c.drawCircle(x, y, r, fireRingPaint);
            } else {
                fillPaint.setColor((fillAlpha << 24) | 0x0000D4FF);
                ringPaint.setColor((ringAlpha << 24) | 0x00FFFFFF);
                c.drawCircle(x, y, r, fillPaint);
                c.drawCircle(x, y, r, ringPaint);
            }

            if (editMode && idx == selectedIdx) {
                c.drawCircle(x, y, r + 5f, selectedPaint);
            }

            textPaint.setColor((textAlpha << 24) | 0x00FFFFFF);
            textPaint.setTextSize(Math.max(18f, r * 0.36f));
            c.drawText(LABELS[idx], x, y + textPaint.getTextSize() * 0.34f, textPaint);

            if (editMode && idx == 1) {
                textPaint.setTextSize(Math.max(13f, r * 0.21f));
                c.drawText("+AIM", x, y + r * 0.58f, textPaint);
            } else if (editMode && idx == 10) {
                textPaint.setTextSize(Math.max(13f, r * 0.16f));
                c.drawText("AUTO-SPRINT", x, y + r * 0.52f, textPaint);
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) return;
            float minSide = Math.min(w, h);
            updateToolRects(w, h);

            // Always show ESC button
            drawControl(c, 0, w, h, minSide);

            if (!gameplayVisible && !editMode) {
                return;
            }

            // Draw gameplay buttons + MOVE stick
            for (int i = 1; i < NUM_CONTROLS; i++) {
                drawControl(c, i, w, h, minSide);
            }

            if (!editMode) {
                int a = Math.round(135 * opacityScale);
                barBtnPaint.setColor((a << 24) | 0x00152A3D);
                c.drawRoundRect(hudToggleRect, 14f, 14f, barBtnPaint);
                ringPaint.setColor(((Math.min(255, a + 40)) << 24) | 0x0000E5FF);
                c.drawRoundRect(hudToggleRect, 14f, 14f, ringPaint);
                barTextPaint.setTextSize(h * 0.025f);
                barTextPaint.setColor(0xDDFFFFFF);
                c.drawText("HUD", hudToggleRect.centerX(), hudToggleRect.centerY() + barTextPaint.getTextSize() * 0.35f, barTextPaint);
                return;
            }

            // Edit Mode top bar + sensitivity indicator
            c.drawRect(0, 0, w, h * 0.155f, barBgPaint);
            String sensStr = String.format(Locale.US, "%.2f", sensitivity);
            String[] toolLabels = {
                "SZ -", "SZ +",
                "S- " + sensStr, "S+ " + sensStr,
                "A:" + Math.round(opacityScale * 100) + "%",
                GFX_LABELS[gfxPreset],
                "RESET", "SAVE"
            };
            barTextPaint.setTextSize(h * 0.024f);
            for (int i = 0; i < toolRects.length; i++) {
                if (i == 7) {
                    barBtnPaint.setColor(0xFF00897B); // Teal SAVE
                } else if (i == 6) {
                    barBtnPaint.setColor(0xFF8E2424); // Red RESET
                } else if (i == 2 || i == 3) {
                    barBtnPaint.setColor(0xFF284B6E); // Blue SENS
                } else {
                    barBtnPaint.setColor(0xFF1E3A54);
                }
                c.drawRoundRect(toolRects[i], 12f, 12f, barBtnPaint);
                barTextPaint.setColor(0xFFFFFFFF);
                c.drawText(toolLabels[i], toolRects[i].centerX(),
                    toolRects[i].centerY() + barTextPaint.getTextSize() * 0.35f, barTextPaint);
            }
            // Bottom status line in top bar showing currently selected button & live sensitivity
            barTextPaint.setTextSize(h * 0.020f);
            barTextPaint.setColor(0xFFFFD54F);
            c.drawText(
                "Selected: " + LABELS[selectedIdx] + "  |  Sensitivity: " + sensStr + "  |  Drag any button to move",
                w * 0.5f, h * 0.143f, barTextPaint
            );
        }
    }
}
