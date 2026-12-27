package com.example.photoframe;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.content.Context;
import android.graphics.Color;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewPropertyAnimator;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.VideoView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Simple full-screen photo frame. Slideshow rules: portrait photos shown whole over soft blurred bars (pre-rendered by the
 * photo server), landscape photos zoomed to fill, 2.5 s crossfade, a fresh shuffle every pass, new album items slotted into the next 8, videos play
 * muted over their poster (180 s cap, 20 s stall watchdog). Small 12-hour clock top-left (tap to toggle, remembered),
 * dimmed 22:00-06:00, screen always on, acts as the home screen.
 */
public class MainActivity extends Activity {
    static final String DEFAULT_SERVER = "";   // set once with: ./push.sh <frame-ip> <server-host>  (saved in SharedPreferences)
    static final long SHOW_MS = 45000, FADE_MS = 2500, POLL_MS = 60000, RETRY_MS = 15000;
    static final long MAX_CACHE_BYTES = 300L * 1024 * 1024;
    static final int MAX_DECODE_PIXELS = 6000000, MAX_DECODE_DIM = 4096;
    static final int NEW_ITEM_WINDOW = 8, VIDEO_MAX_S = 180, VIDEO_STALL_S = 20, MAX_CACHE_FILES = 120, RECENT_GAP = 5;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(2);
    private final Random rnd = new Random();
    private SharedPreferences prefs;
    private String server;
    private File cacheDir;

    private FrameLayout root;
    private final Layer[] layers = new Layer[2];
    private int front = 1;
    private VideoView video;
    private View dim;
    private TextView clock;
    private boolean clockOn;
    private SoundButton soundBtn;
    private MediaPlayer curMp;
    private boolean soundOn = false;   // every video starts muted
    private int screenW, screenH;

    // playlist state (main thread only)
    private final ArrayList<String> order = new ArrayList<String>();
    private final Map<String, Boolean> isVideo = new HashMap<String, Boolean>();
    private final ArrayList<String> recent = new ArrayList<String>();
    private int pos = -1;
    private double manifestStamp = -1;
    private int serverW = 0, serverH = 0;
    private long token = 0;            // bumps on every advance so stale callbacks are ignored
    private long shownAt = 0;
    private boolean started = false, pollChain = false;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        prefs = getSharedPreferences("frame", MODE_PRIVATE);
        String s = getIntent() != null ? getIntent().getStringExtra("server") : null;
        if (s != null && s.startsWith("http")) prefs.edit().putString("server", s).apply();
        server = prefs.getString("server", DEFAULT_SERVER);
        cacheDir = new File(getCacheDir(), "img"); cacheDir.mkdirs();
        DisplayMetrics dm = new DisplayMetrics(); getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        screenW = dm.widthPixels; screenH = dm.heightPixels;

        root = new FrameLayout(this); root.setBackgroundColor(Color.BLACK);
        for (int i = 0; i < 2; i++) {
            Layer v = new Layer(this); v.setAlpha(0f);
            root.addView(v, new FrameLayout.LayoutParams(-1, -1)); layers[i] = v;
        }
        video = new VideoView(this); video.setVisibility(View.GONE);
        root.addView(video, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        dim = new View(this); dim.setBackgroundColor(Color.BLACK); dim.setAlpha(0f);
        root.addView(dim, new FrameLayout.LayoutParams(-1, -1));
        clock = new TextView(this); clock.setTextColor(Color.WHITE); clock.setTextSize(TypedValue.COMPLEX_UNIT_SP, 52);
        clock.setTypeface(Typeface.create("sans-serif", Typeface.BOLD)); clock.setShadowLayer(10, 0, 3, 0xC0000000);
        clock.setAlpha(0.95f);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT);
        cp.setMargins(dp(28), dp(20), 0, 0); root.addView(clock, cp);
        clockOn = prefs.getBoolean("clockOn", true); applyClock();
        soundBtn = new SoundButton(this); soundBtn.setVisibility(View.GONE);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(dp(60), dp(60), Gravity.BOTTOM | Gravity.LEFT);
        sp.setMargins(dp(28), 0, 0, dp(44)); root.addView(soundBtn, sp);
        soundBtn.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            soundOn = !soundOn; applyVolume(); soundBtn.invalidate(); } });
        final GestureDetector gd = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onSingleTapUp(MotionEvent e) {
                clockOn = !clockOn; prefs.edit().putBoolean("clockOn", clockOn).apply(); applyClock(); return true; }
            @Override public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                if (a == null || b == null) return false;
                float dx = b.getX() - a.getX(), dy = b.getY() - a.getY();
                if (Math.abs(dx) < dp(80) || Math.abs(dx) < Math.abs(dy) * 1.5f) return false;
                if (dx < 0) advance(); else goBack(); return true; }
        });
        root.setOnTouchListener(new View.OnTouchListener() { public boolean onTouch(View v, MotionEvent e) { return gd.onTouchEvent(e); } });
        if (server.length() == 0) {
            TextView hint = new TextView(this); hint.setTextColor(Color.WHITE); hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22); hint.setGravity(Gravity.CENTER);
            hint.setText("Photo frame installed.\nNo photo server set yet. Run ./push.sh <frame-ip> <server-host> from the project folder.");
            root.addView(hint, new FrameLayout.LayoutParams(-1, -1));
        }
        setContentView(root);
        hideBars();
        loadSavedOrder();
        tickClock();
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); hideBars(); }
    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (f) hideBars(); }
    @Override protected void onResume() { super.onResume(); hideBars(); if (!pollChain) { pollChain = true; pollManifest(); } if (!started) { started = true; } }
    @Override protected void onDestroy() { ui.removeCallbacksAndMessages(null); io.shutdownNow(); super.onDestroy(); }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }
    private void hideBars() {
        root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    // ---------------- clock + night dimming ----------------
    private void applyClock() { clock.setVisibility(clockOn ? View.VISIBLE : View.GONE); }
    private void tickClock() {
        Calendar c = Calendar.getInstance();
        clock.setText(new SimpleDateFormat("h:mm", Locale.US).format(new Date()) + (c.get(Calendar.AM_PM) == Calendar.AM ? " AM" : " PM"));
        int h = c.get(Calendar.HOUR_OF_DAY); boolean night = h >= 22 || h < 6;
        dim.setAlpha(night ? 0.25f : 0f); // ~25% darker at night
        long next = 60000 - (c.get(Calendar.SECOND) * 1000L + c.get(Calendar.MILLISECOND)) + 200;
        ui.postDelayed(new Runnable() { public void run() { tickClock(); } }, next);
    }

    // ---------------- playlist (shuffle passes, new items slotted into the next few) ----------------
    private void loadSavedOrder() {
        try {
            File f = new File(getFilesDir(), "order.txt");
            if (f.exists()) {
                BufferedReader r = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
                String line; while ((line = r.readLine()) != null) { if (line.length() > 0) { String[] p = line.split(" "); order.add(p[0]); isVideo.put(p[0], p.length > 1 && p[1].equals("1")); } }
                r.close(); pos = Math.min(prefs.getInt("pos", -1), order.size() - 1);
            }
        } catch (Exception e) { order.clear(); pos = -1; }
        if (!order.isEmpty() && !started) { /* resume from the saved order even before the Mac answers */ ui.post(new Runnable() { public void run() { advance(); } }); }
    }
    private void saveOrder() {
        final StringBuilder sb = new StringBuilder(); for (String id : order) sb.append(id).append(' ').append(Boolean.TRUE.equals(isVideo.get(id)) ? 1 : 0).append('\n');
        final int p = pos; prefs.edit().putInt("pos", p).apply();
        io.execute(new Runnable() { public void run() { try { File t = new File(getFilesDir(), "order.tmp"); FileOutputStream o = new FileOutputStream(t); o.write(sb.toString().getBytes("UTF-8")); o.close(); t.renameTo(new File(getFilesDir(), "order.txt")); } catch (Exception e) { } } });
    }
    private ArrayList<String> newPass(List<String> ids, List<String> avoid) {
        ArrayList<String> a = new ArrayList<String>(ids); Collections.shuffle(a, rnd);
        for (int i = 0; i < Math.min(RECENT_GAP, a.size()); i++) {
            if (!avoid.contains(a.get(i))) continue;
            for (int tries = 0; tries < 20 && a.size() > RECENT_GAP; tries++) {
                int j = RECENT_GAP + rnd.nextInt(a.size() - RECENT_GAP);
                if (!avoid.contains(a.get(j))) { Collections.swap(a, i, j); break; }
            }
        }
        return a;
    }
    private void pollManifest() {
        io.execute(new Runnable() { public void run() {
            try {
                String txt = httpString(server + "/frame/manifest");
                JSONObject m = new JSONObject(txt); final double stamp = m.getDouble("stamp");
                final int w = m.optInt("w"), h = m.optInt("h"); final int rv = m.optInt("v");
                JSONArray items = m.getJSONArray("items");
                final ArrayList<String> ids = new ArrayList<String>(); final HashSet<String> vids = new HashSet<String>();
                for (int i = 0; i < items.length(); i++) { JSONArray it = items.getJSONArray(i); ids.add(it.getString(0)); if (it.getInt(1) == 1) vids.add(it.getString(0)); }
                ui.post(new Runnable() { public void run() { onManifest(stamp, w, h, rv, ids, vids); } });
            } catch (Exception e) { /* offline: keep what is on screen / cached; try again below */ }
            ui.postDelayed(new Runnable() { public void run() { pollManifest(); } }, POLL_MS);
        } });
    }
    private void onManifest(double stamp, int w, int h, int rv, ArrayList<String> ids, HashSet<String> vids) {
        if (stamp == manifestStamp) return;
        manifestStamp = stamp;
        if (w != serverW || h != serverH) { serverW = w; serverH = h; if (prefs.getInt("sw", 0) != w || prefs.getInt("sh", 0) != h) { prefs.edit().putInt("sw", w).putInt("sh", h).apply(); clearCache(); } }
        if (prefs.getInt("rv", 0) != rv) { prefs.edit().putInt("rv", rv).apply(); clearCache(); } // server changed how pictures are rendered
        for (String id : ids) isVideo.put(id, vids.contains(id));
        boolean wasEmpty = order.isEmpty();
        if (wasEmpty) { order.addAll(newPass(ids, recent)); pos = -1; }
        else {
            HashSet<String> have = new HashSet<String>(ids); HashSet<String> seen = new HashSet<String>();
            ArrayList<String> kept = new ArrayList<String>(); int removedBefore = 0;
            for (int i = 0; i < order.size(); i++) { String id = order.get(i); if (have.contains(id) && seen.add(id)) kept.add(id); else if (i <= pos) removedBefore++; }
            ArrayList<String> fresh = new ArrayList<String>(); for (String id : ids) if (!seen.contains(id)) fresh.add(id);
            Collections.shuffle(fresh, rnd);
            int npos = Math.max(-1, Math.min(pos - removedBefore, kept.size() - 1));
            for (String id : fresh) { int start = npos + 1; int span = Math.min(NEW_ITEM_WINDOW, kept.size() - start); int at = start + (span > 0 ? rnd.nextInt(span + 1) : 0); kept.add(Math.min(at, kept.size()), id); }
            order.clear(); order.addAll(kept); pos = npos;
        }
        saveOrder();
        if (wasEmpty || shownAt == 0) advance();
    }

    // ---------------- showing ----------------
    private void advance() {
        token++; final long my = token;
        stopVideo();
        if (order.isEmpty()) { ui.postDelayed(new Runnable() { public void run() { if (my == token) advance(); } }, RETRY_MS); return; }
        pos++;
        if (pos >= order.size()) { ArrayList<String> avoid = new ArrayList<String>(recent); ArrayList<String> ids = new ArrayList<String>(order); order.clear(); order.addAll(newPass(ids, avoid)); pos = 0; }
        final String id = order.get(pos); recent.add(id); while (recent.size() > RECENT_GAP) recent.remove(0);
        saveOrder();
        io.execute(new Runnable() { public void run() {
            final Bitmap[] bmp = loadBitmap(id);
            ui.post(new Runnable() { public void run() {
                if (my != token) { return; }
                if (bmp == null || bmp[1] == null) { ui.postDelayed(new Runnable() { public void run() { if (my == token) advance(); } }, 3000); return; } // skip an unreadable item quickly
                show(id, bmp, my);
            } });
        } });
    }
    private void goBack() {
        if (order.isEmpty()) return;
        int target = pos - 1; if (target < 0) target = order.size() - 1;
        pos = target - 1; advance();   // advance() steps forward one, landing on target; its timer restarts
    }
    private void applyVolume() { try { if (curMp != null) curMp.setVolume(soundOn ? 1f : 0f, soundOn ? 1f : 0f); } catch (Exception e) { } }
    private void show(final String id, Bitmap[] bmp, final long my) {
        final Layer in = layers[1 - front], out = layers[front]; front = 1 - front;
        in.set(bmp[0], bmp[1], !Boolean.TRUE.equals(isVideo.get(id)) && bmp[1].getWidth() > bmp[1].getHeight()); in.setAlpha(0f);
        in.setLayerType(View.LAYER_TYPE_HARDWARE, null); out.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        in.animate().alpha(1f).setDuration(FADE_MS).setInterpolator(new AccelerateDecelerateInterpolator()).start();
        out.animate().alpha(0f).setDuration(FADE_MS).setInterpolator(new AccelerateDecelerateInterpolator()).withEndAction(new Runnable() { public void run() {
            out.clear(); out.setLayerType(View.LAYER_TYPE_NONE, null); in.setLayerType(View.LAYER_TYPE_NONE, null); } }).start();
        shownAt = System.currentTimeMillis();
        final boolean vid = Boolean.TRUE.equals(isVideo.get(id));
        if (vid) ui.postDelayed(new Runnable() { public void run() { if (my == token) startVideo(id, my); } }, FADE_MS + 200);
        else ui.postDelayed(new Runnable() { public void run() { if (my == token) advance(); } }, SHOW_MS);
        prefetchNext();
    }
    private void prefetchNext() {
        if (order.isEmpty()) return; final String nid = order.get((pos + 1) % order.size());
        io.execute(new Runnable() { public void run() { try { ensureFile(nid + ".jpg", "/frame/photo/" + nid + ".jpg"); ensureFile(nid + ".bg.jpg", "/frame/bg/" + nid + ".jpg"); } catch (Exception e) { } } });
    }

    // ---------------- video (muted, over its poster) ----------------
    private long videoToken = 0;
    private void startVideo(final String id, final long my) {
        final long vt = ++videoToken; final long started = System.currentTimeMillis();
        soundOn = false; soundBtn.setVisibility(View.GONE);
        video.setOnPreparedListener(new MediaPlayer.OnPreparedListener() { public void onPrepared(MediaPlayer mp) {
            if (vt != videoToken) return;
            curMp = mp; soundOn = false; applyVolume();
            int vw = mp.getVideoWidth(), vh = mp.getVideoHeight();
            if (vw > 0 && vh > 0) { float f = Math.min((float) screenW / vw, (float) screenH / vh);
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Math.round(vw * f), Math.round(vh * f), Gravity.CENTER); video.setLayoutParams(lp); }
            video.setVisibility(View.VISIBLE); soundBtn.setVisibility(View.VISIBLE); soundBtn.invalidate(); video.start(); watchVideo(vt, my);
        } });
        video.setOnCompletionListener(new MediaPlayer.OnCompletionListener() { public void onCompletion(MediaPlayer mp) { if (vt == videoToken && my == token) advance(); } });
        video.setOnErrorListener(new MediaPlayer.OnErrorListener() { public boolean onError(MediaPlayer mp, int w, int e) {
            if (vt == videoToken && my == token) { stopVideo(); long rest = Math.max(1000, SHOW_MS - (System.currentTimeMillis() - shownAt));
                ui.postDelayed(new Runnable() { public void run() { if (my == token) advance(); } }, rest); } return true; } });
        video.setVideoPath(server + "/frame/video/" + id + ".mp4");
        ui.postDelayed(new Runnable() { public void run() { if (vt == videoToken && my == token) advance(); } }, VIDEO_MAX_S * 1000L); // hard cap
        // never prepared within the stall window -> treat as unplayable, show the poster for the normal time
        ui.postDelayed(new Runnable() { public void run() { if (vt == videoToken && my == token && video.getVisibility() != View.VISIBLE) {
            stopVideo(); long rest = Math.max(1000, SHOW_MS - (System.currentTimeMillis() - shownAt));
            ui.postDelayed(new Runnable() { public void run() { if (my == token) advance(); } }, rest); } } }, VIDEO_STALL_S * 1000L);
    }
    private void watchVideo(final long vt, final long my) {
        final int[] last = { -1 }; final long[] lastMove = { System.currentTimeMillis() };
        ui.postDelayed(new Runnable() { public void run() {
            if (vt != videoToken || my != token) return;
            int p = 0; try { p = video.getCurrentPosition(); } catch (Exception e) { }
            if (p != last[0]) { last[0] = p; lastMove[0] = System.currentTimeMillis(); }
            else if (System.currentTimeMillis() - lastMove[0] > VIDEO_STALL_S * 1000L) { advance(); return; }
            ui.postDelayed(this, 2000);
        } }, 2000);
    }
    private void stopVideo() { videoToken++; curMp = null; soundOn = false; soundBtn.setVisibility(View.GONE); try { video.stopPlayback(); } catch (Exception e) { } video.setVisibility(View.GONE); }

    // ---------------- network + disk cache ----------------
    private String httpString(String u) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection(); c.setConnectTimeout(8000); c.setReadTimeout(15000);
        try { if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8")); StringBuilder sb = new StringBuilder(); char[] buf = new char[8192]; int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n); return sb.toString(); } finally { c.disconnect(); }
    }
    private File ensureFile(String name, String path) throws Exception {
        File f = new File(cacheDir, name); if (f.exists() && f.length() > 0) { f.setLastModified(System.currentTimeMillis()); return f; }
        HttpURLConnection c = (HttpURLConnection) new URL(server + path).openConnection(); c.setConnectTimeout(8000); c.setReadTimeout(60000);
        File t = new File(cacheDir, name + ".part");
        try { if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            InputStream in = c.getInputStream(); FileOutputStream o = new FileOutputStream(t); byte[] b = new byte[16384]; int n; while ((n = in.read(b)) > 0) o.write(b, 0, n); o.close(); in.close();
            if (!t.renameTo(f)) throw new Exception("rename"); trimCache(); return f;
        } finally { c.disconnect(); if (t.exists()) t.delete(); }
    }
    private void trimCache() {
        File[] fs = cacheDir.listFiles(); if (fs == null) return; long total = 0; for (File f : fs) total += f.length(); if (total <= MAX_CACHE_BYTES) return;
        Arrays.sort(fs, new java.util.Comparator<File>() { public int compare(File a, File b) { return Long.compare(a.lastModified(), b.lastModified()); } });
        for (File f : fs) { if (total <= MAX_CACHE_BYTES) break; total -= f.length(); f.delete(); }
    }
    private void clearCache() { File[] fs = cacheDir.listFiles(); if (fs != null) for (File f : fs) f.delete(); }
    // Returns { blurred bars (or null), the original photo }. The original file is shown whole (FIT_CENTER, same proportions);
    // it is only decoded at a lower pixel count when it is too big for this device's memory/GPU (cap ~6 MP, 4096 px).
    private Bitmap[] loadBitmap(String id) {
        File f = null, bgf = null;
        try { f = ensureFile(id + ".jpg", "/frame/photo/" + id + ".jpg"); } catch (Exception e) { /* Mac unreachable: fall back to anything cached so the frame never goes blank */
            File[] fs = cacheDir.listFiles(); ArrayList<File> ok = new ArrayList<File>();
            if (fs != null) for (File x : fs) if (x.getName().endsWith(".jpg") && !x.getName().endsWith(".bg.jpg")) ok.add(x);
            if (!ok.isEmpty()) f = ok.get(rnd.nextInt(ok.size())); }
        if (f == null) return null;
        String base = f.getName().substring(0, f.getName().length() - 4);
        try { bgf = ensureFile(base + ".bg.jpg", "/frame/bg/" + base + ".jpg"); } catch (Exception e) { File c = new File(cacheDir, base + ".bg.jpg"); if (c.exists()) bgf = c; }
        try {
            BitmapFactory.Options o = new BitmapFactory.Options(); o.inJustDecodeBounds = true; BitmapFactory.decodeFile(f.getPath(), o);
            int s = 1; while ((long) (o.outWidth / s) * (o.outHeight / s) > MAX_DECODE_PIXELS || o.outWidth / s > MAX_DECODE_DIM || o.outHeight / s > MAX_DECODE_DIM) s *= 2;
            o.inJustDecodeBounds = false; o.inSampleSize = s; o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap photo = BitmapFactory.decodeFile(f.getPath(), o);
            if (photo == null) return null;
            int rot = 0; try { int ori = new android.media.ExifInterface(f.getPath()).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1);
                rot = ori == 6 ? 90 : ori == 3 ? 180 : ori == 8 ? 270 : 0; } catch (Exception e) { }
            if (rot != 0) { android.graphics.Matrix m = new android.graphics.Matrix(); m.postRotate(rot);
                Bitmap r = Bitmap.createBitmap(photo, 0, 0, photo.getWidth(), photo.getHeight(), m, true); if (r != photo) photo.recycle(); photo = r; }
            Bitmap bg = null; if (bgf != null) { try { bg = BitmapFactory.decodeFile(bgf.getPath()); } catch (Throwable t) { } }
            return new Bitmap[] { bg, photo };
        } catch (Throwable t) { return null; }
    }

    // One crossfade layer: the blurred bars behind, the untouched photo (contain-fit) in front.
    private static class Layer extends FrameLayout {
        final ImageView bg, ph;
        Layer(Context c) { super(c);
            bg = new ImageView(c); bg.setScaleType(ImageView.ScaleType.FIT_XY); addView(bg, new FrameLayout.LayoutParams(-1, -1));
            ph = new ImageView(c); ph.setScaleType(ImageView.ScaleType.FIT_CENTER); addView(ph, new FrameLayout.LayoutParams(-1, -1)); }
        // fill = landscape photo: zoom to fill the screen (proportions kept, overflow trimmed, centred). Portrait photos and video posters stay whole.
        void set(Bitmap b, Bitmap p, boolean fill) { ph.setScaleType(fill ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER); bg.setImageBitmap(b); ph.setImageBitmap(p); }
        void clear() { bg.setImageDrawable(null); ph.setImageDrawable(null); }
    }

    // ---------------- round glass sound toggle (speaker / speaker-with-waves icons) ----------------
    private class SoundButton extends View {
        private final android.graphics.Paint bg = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint fill = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint line = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        SoundButton(Context c) { super(c); setClickable(true);
            bg.setColor(0x66000000); fill.setColor(Color.WHITE);
            line.setColor(Color.WHITE); line.setStyle(android.graphics.Paint.Style.STROKE); line.setStrokeCap(android.graphics.Paint.Cap.ROUND); }
        @Override protected void onDraw(android.graphics.Canvas c) {
            float w = getWidth(), k = w / 32f; // draw the 24-unit icon centred, scaled 1.0*k*... (icon spans 24 units over 32)
            c.drawCircle(w / 2, w / 2, w / 2, bg);
            c.save(); c.translate(w / 2 - 12 * k, w / 2 - 12 * k); c.scale(k, k);
            android.graphics.Path sp = new android.graphics.Path();
            sp.moveTo(4, 9); sp.lineTo(8, 9); sp.lineTo(13, 5); sp.lineTo(13, 19); sp.lineTo(8, 15); sp.lineTo(4, 15); sp.close();
            c.drawPath(sp, fill); line.setStrokeWidth(2.2f);
            if (soundOn) {
                c.drawArc(new android.graphics.RectF(7, 7, 17, 17), -40, 80, false, line);
                c.drawArc(new android.graphics.RectF(3.4f, 3.4f, 20.6f, 20.6f), -40, 80, false, line);
            } else { c.drawLine(16.5f, 9.5f, 21.5f, 14.5f, line); c.drawLine(21.5f, 9.5f, 16.5f, 14.5f, line); }
            c.restore();
        }
    }
}
