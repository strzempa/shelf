package dev.shelf.launcher;

import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextClock;

import java.util.ArrayList;
import java.util.List;

/**
 * Fire OS always sends the Home button to Amazon's launcher, and then holds back other
 * apps' activity starts for 5 seconds. This service sees Amazon's home screen come to the
 * front, covers it at once with a picture of Shelf (an accessibility overlay, which is not
 * held back), asks for Shelf, and hands any keys pressed meanwhile to Shelf once it is up.
 */
public class HomeRedirectService extends AccessibilityService {
    static final String TAG = "ShelfRedirect";
    static final String AMAZON_HOME = "com.amazon.tv.launcher";
    static final long BYPASS_MS = 10 * 60 * 1000L;
    static final long BRIDGE_TIMEOUT_MS = 7000;

    static volatile HomeRedirectService instance;
    static Bitmap snapshot;
    static Rect snapshotClock;
    static float snapshotClockSize;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<KeyEvent> queued = new ArrayList<>();
    private final Runnable timeout = new Runnable() {
        public void run() {
            hideBridge(null);
        }
    };
    private View bridge;
    private long lastRedirect;
    private long lastWake, wakeUntil, skipWakeUntil;
    /** Sent by Shelf Mirror when it wakes the TV for AirPlay: show that, not the wake app. */
    static final String ACTION_SKIP_WAKE_APP = "dev.shelf.launcher.SKIP_WAKE_APP";

    /**
     * Fire OS only sends the TV "turn on and switch to me" (CEC One Touch Play) when Home is
     * pressed, not when an app wakes it, and it cannot tell that the TV was switched off with
     * the TV's own remote. So when AirPlay starts and the Fire TV was asleep or its remote has
     * not been used for a while, we press Home for it, then hand the screen back to AirPlay.
     */
    static final String AIRPLAY_TO_FRONT = "dev.shelf.airplay.TO_FRONT";
    static final long REMOTE_IDLE_MS = 3 * 60 * 1000L;
    private long lastKey, lastTvOnPress;

    /** No app by default: pick one with Menu → "Open when the TV turns on". */
    static final String DEFAULT_WAKE_APP = "";
    static final long WAKE_WINDOW_MS = 15000;

    /** Package opened when the TV is switched on; "" means none. */
    static String wakeApp(Context c) {
        return prefs(c).getString("wakeApp", DEFAULT_WAKE_APP);
    }

    static void setWakeApp(Context c, String pkg) {
        prefs(c).edit().putString("wakeApp", pkg).apply();
    }

    private final BroadcastReceiver wakeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (isInitialStickyBroadcast()) return;
            String a = i.getAction();
            if (ACTION_SKIP_WAKE_APP.equals(a)) {
                long now = SystemClock.uptimeMillis();
                skipWakeUntil = now + 30000;
                wakeUntil = now + WAKE_WINDOW_MS;   // and don't put Shelf over the picture either
                Log.i(TAG, "TV woken for AirPlay");
                turnTvOnIfIdle(i.getBooleanExtra("asleep", false));
            } else if (Intent.ACTION_SCREEN_ON.equals(a)) {
                onTvOn("screen on");
            } else if (AudioManager.ACTION_HDMI_AUDIO_PLUG.equals(a)) {
                if (i.getIntExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, 0) == 1) onTvOn("hdmi audio");
            } else if ("android.intent.action.HDMI_PLUGGED".equals(a)) {
                if (i.getBooleanExtra("state", false)) onTvOn("hdmi");
            }
        }
    };

    void turnTvOnIfIdle(boolean asleep) {
        long now = SystemClock.uptimeMillis();
        if (now - lastTvOnPress < WAKE_WINDOW_MS) return;
        if (!asleep && lastKey != 0 && now - lastKey < REMOTE_IDLE_MS) {
            Log.i(TAG, "remote used " + (now - lastKey) / 1000 + " s ago: the TV is on");
            return;
        }
        lastTvOnPress = now;
        Log.i(TAG, "pressing Home to turn the TV on (" + (asleep ? "was asleep" : "remote idle") + ")");
        handler.postDelayed(new Runnable() {
            public void run() {
                wakeUntil = SystemClock.uptimeMillis() + WAKE_WINDOW_MS;
                performGlobalAction(GLOBAL_ACTION_HOME);
                handler.postDelayed(new Runnable() {
                    public void run() {
                        sendBroadcast(new Intent(AIRPLAY_TO_FRONT).setPackage("dev.shelf.airplay"));
                    }
                }, 300);
            }
        }, asleep ? 800 : 0);
    }

    /** Only notes when the remote was last used; every key goes on as usual. */
    @Override
    protected boolean onKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        // After a power key the TV may well be off.
        lastKey = (k == KeyEvent.KEYCODE_POWER || k == KeyEvent.KEYCODE_TV_POWER) ? 0 : SystemClock.uptimeMillis();
        return false;
    }

    /** The TV came on (Fire TV woke, booted or HDMI came back): open the chosen app. */
    void onTvOn(String why) {
        final String pkg = wakeApp(this);
        if (pkg.isEmpty()) return;
        long now = SystemClock.uptimeMillis();
        if (now < skipWakeUntil) return;
        if (now - lastWake < WAKE_WINDOW_MS) return;
        lastWake = now;
        wakeUntil = now + WAKE_WINDOW_MS;
        Log.i(TAG, "tv on (" + why + ")");
        handler.postDelayed(new Runnable() {
            public void run() {
                Intent i = getPackageManager().getLeanbackLaunchIntentForPackage(pkg);
                if (i == null) i = getPackageManager().getLaunchIntentForPackage(pkg);
                if (i == null || SystemClock.uptimeMillis() < skipWakeUntil) return;
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    startActivity(i);
                } catch (Exception ex) {
                    Log.w(TAG, "wake app", ex);
                }
            }
        }, 1500);
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("redirect", Context.MODE_PRIVATE);
    }

    /** Lets the user stay on Amazon's home (the Fire TV and Settings tiles). */
    static void bypass(Context c) {
        prefs(c).edit().putLong("bypassUntil", System.currentTimeMillis() + BYPASS_MS).apply();
    }

    static void clearBypass(Context c) {
        if (prefs(c).getLong("bypassUntil", 0) != 0) prefs(c).edit().putLong("bypassUntil", 0).apply();
    }

    static void setSnapshot(Bitmap b, Rect clock, float clockTextPx) {
        snapshot = b;
        snapshotClock = clock;
        snapshotClockSize = clockTextPx;
    }

    /** Called by Shelf when it is in front: drop the cover and replay the keys. */
    static void shelfResumed(Activity a) {
        HomeRedirectService s = instance;
        if (s != null) s.hideBridge(a);
    }

    @Override
    protected void onServiceConnected() {
        instance = this;
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
        f.addAction(AudioManager.ACTION_HDMI_AUDIO_PLUG);
        f.addAction("android.intent.action.HDMI_PLUGGED");
        f.addAction(ACTION_SKIP_WAKE_APP);
        registerReceiver(wakeReceiver, f);
        // Connected shortly after boot: the TV has just been switched on.
        if (SystemClock.elapsedRealtime() < 3 * 60 * 1000L) onTvOn("boot");
        // Fire OS hands BOOT_COMPLETED to apps a minute late: wake the AirPlay receiver now
        // (foreground queue, which the slow boot broadcasts do not hold up).
        try {
            sendBroadcast(new Intent("dev.shelf.airplay.START")
                    .setComponent(new android.content.ComponentName("dev.shelf.airplay", "dev.shelf.airplay.BootReceiver"))
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND));
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onDestroy() {
        hideBridge(null);
        try {
            unregisterReceiver(wakeReceiver);
        } catch (Exception ignored) {
        }
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e == null || e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence p = e.getPackageName();
        if (p == null) return;
        String pkg = p.toString();
        String cls = e.getClassName() == null ? "" : e.getClassName().toString();

        if (pkg.equals(AMAZON_HOME)) {
            if (!cls.startsWith("com.amazon.tv.launcher.ui.HomeActivity")) return;
            if (System.currentTimeMillis() < prefs(this).getLong("bypassUntil", 0)) return;
            long now = SystemClock.uptimeMillis();
            if (now < wakeUntil) return; // the wake app is on its way
            if (now - lastRedirect < 400) return;
            lastRedirect = now;
            showBridge();
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } else if (!pkg.startsWith("com.amazon.") && !pkg.startsWith("com.android.")
                && !pkg.equals("android") && !pkg.equals(getPackageName())) {
            // The user opened a real app from Amazon's home: Home goes back to Shelf again.
            clearBypass(this);
        }
    }

    @Override
    public void onInterrupt() {
    }

    // ---------------------------------------------------------------- cover

    private WindowManager wm() {
        return (WindowManager) getSystemService(WINDOW_SERVICE);
    }

    private void showBridge() {
        if (bridge != null) return;
        try {
            Bridge b = new Bridge(this);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_FULLSCREEN
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.OPAQUE);
            lp.windowAnimations = 0;
            wm().addView(b, lp);
            b.requestFocus();
            bridge = b;
            queued.clear();
            handler.postDelayed(timeout, BRIDGE_TIMEOUT_MS);
        } catch (Exception ex) {
            Log.w(TAG, "cover failed", ex);
            bridge = null;
        }
    }

    private void hideBridge(final Activity replayTo) {
        handler.removeCallbacks(timeout);
        final List<KeyEvent> keys = new ArrayList<>(queued);
        queued.clear();
        final View b = bridge;
        bridge = null;
        if (b != null) {
            b.animate().alpha(0f).setDuration(120).withEndAction(new Runnable() {
                public void run() {
                    try {
                        wm().removeView(b);
                    } catch (Exception ignored) {
                    }
                }
            }).start();
        }
        if (replayTo != null && !keys.isEmpty()) {
            replayTo.getWindow().getDecorView().postDelayed(new Runnable() {
                public void run() {
                    for (KeyEvent k : keys) {
                        KeyEvent e = KeyEvent.changeTimeRepeat(k, SystemClock.uptimeMillis(), k.getRepeatCount());
                        if (replayTo instanceof MainActivity) ((MainActivity) replayTo).replayKey(e);
                        else replayTo.dispatchKeyEvent(e);
                    }
                }
            }, 60);
        }
    }

    /** Full-screen picture of Shelf with a live clock; keeps the keys pressed on it. */
    private class Bridge extends FrameLayout {
        Bridge(Context c) {
            super(c);
            setFocusable(true);
            setFocusableInTouchMode(true);
            setBackgroundColor(Color.BLACK);
            Bitmap snap = snapshot;
            if (snap == null) return;
            ImageView iv = new ImageView(c);
            iv.setScaleType(ImageView.ScaleType.FIT_XY);
            iv.setImageBitmap(snap);
            addView(iv, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

            Rect r = snapshotClock;
            if (r == null || r.width() <= 0) return;
            // Hide the old time under a strip of the background just left of it.
            Rect patch = new Rect(r.left - 8, Math.max(0, r.top - 4), Math.min(snap.getWidth(), r.right + 8),
                    Math.min(snap.getHeight(), r.bottom + 4));
            if (patch.left - patch.width() < 0) return;
            View cover = new View(c);
            cover.setBackground(new BitmapDrawable(getResources(),
                    Bitmap.createBitmap(snap, patch.left - patch.width(), patch.top, patch.width(), patch.height())));
            LayoutParams cp = new LayoutParams(patch.width(), patch.height());
            cp.leftMargin = patch.left;
            cp.topMargin = patch.top;
            addView(cover, cp);

            TextClock clock = new TextClock(c);
            clock.setFormat24Hour("HH:mm");
            clock.setFormat12Hour("h:mm");
            clock.setTextColor(Color.WHITE);
            clock.setTextSize(TypedValue.COMPLEX_UNIT_PX, snapshotClockSize);
            clock.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            clock.setShadowLayer(10, 0, 1, 0x99000000);
            LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.topMargin = r.top;
            lp.rightMargin = snap.getWidth() - r.right;
            addView(clock, lp);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent e) {
            queued.add(new KeyEvent(e));
            return true;
        }
    }
}
