package dev.shelf.launcher;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.ActivityOptions;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextClock;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A tvOS-style home screen: blurred "top shelf", 16:9 tiles that lift on focus, clock. */
public class MainActivity extends Activity {
    static final int COLS = 5;
    static final String KEY_SETTINGS = "special:settings";
    static final String KEY_FIRETV = "special:firetv";
    static final String AMAZON_HOME = HomeRedirectService.AMAZON_HOME;

    static final Set<String> DEFAULT_HIDDEN = new HashSet<>(Arrays.asList(
            "com.amazon.ftv.profilepicker", "com.amazon.ftv.screensaver", "com.amazon.hedwig",
            "com.amazon.smarthomemapviewapp", "com.amazon.ssm", "com.amazon.tahoe",
            "com.amazon.vizzini.ftvcds", "com.android.documentsui",
            "com.android.providers.downloads.ui", "com.amazon.spiderpork"));
    static final List<String> PREFERRED = Arrays.asList(
            "com.netflix.ninja", "com.disney.disneyplus", "com.amazon.firebat",
            "com.apple.atve.amazon.appletv", "com.amazon.firetv.youtube",
            "org.opentubex.app.nightly", "com.spotify.tv.android", "pl.tvn.player.tv");
    static final Map<String, String> LABELS = new HashMap<>();

    static {
        LABELS.put("com.amazon.firebat", "Prime Video");
        LABELS.put("com.amazon.cloud9", "Silk");
        LABELS.put("com.amazon.venezia", "Appstore");
    }

    static final int CW = 640, CH = 360;

    static class AppEntry {
        String key, pkg, label;
        Intent intent;
        Bitmap card, blur;
        long stamp;
    }

    float dp;
    int tileW, tileH, gap, sidePad, shelfH, rowPitch;
    final Handler ui = new Handler(Looper.getMainLooper());
    final ExecutorService exec = Executors.newSingleThreadExecutor();
    final Map<String, AppEntry> cache = new ConcurrentHashMap<>();
    List<AppEntry> apps = new ArrayList<>();
    SharedPreferences prefs;

    ImageView bgBack, bgFront, heroCard;
    View dim, heroBox;
    TextView heroTitle, hint;
    LinearLayout grid;
    float scroll;
    ValueAnimator scrollAnim;
    Bitmap currentBg;
    AppEntry focused, moving;
    ObjectAnimator wiggle;
    boolean dirty = true;
    int loadGen;
    BroadcastReceiver pkgReceiver;
    TextClock clock;

    int px(float v) {
        return (int) (v * dp + 0.5f);
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        dp = dm.density;
        tileW = px(150);
        tileH = px(84);
        gap = px(30);
        shelfH = px(292);
        rowPitch = px(140);
        sidePad = (dm.widthPixels - (COLS * tileW + (COLS - 1) * gap)) / 2;
        prefs = getSharedPreferences("shelf", MODE_PRIVATE);
        setContentView(buildUi());

        pkgReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                dirty = true;
                if (moving == null) {
                    dirty = false;
                    reload();
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_PACKAGE_ADDED);
        f.addAction(Intent.ACTION_PACKAGE_REMOVED);
        f.addAction(Intent.ACTION_PACKAGE_CHANGED);
        f.addAction(Intent.ACTION_PACKAGE_REPLACED);
        f.addDataScheme("package");
        registerReceiver(pkgReceiver, f);
    }

    @Override
    protected void onResume() {
        super.onResume();
        HomeRedirectService.clearBypass(this);
        HomeRedirectService.shelfResumed(this);
        checkUpdates(false);
        if (dirty) {
            dirty = false;
            reload();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (moving != null) endMove();
    }

    @Override
    protected void onPause() {
        captureSnapshot();
        super.onPause();
    }

    /** Picture of the screen as it is now, shown by HomeRedirectService right after Home. */
    void captureSnapshot() {
        View d = getWindow().getDecorView();
        int w = d.getWidth(), h = d.getHeight();
        if (w == 0 || h == 0 || clock == null) return;
        final Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        int[] loc = new int[2];
        clock.getLocationInWindow(loc);
        final Rect cr = new Rect(loc[0], loc[1], loc[0] + clock.getWidth(), loc[1] + clock.getHeight());
        final float size = clock.getTextSize();
        try {
            PixelCopy.request(getWindow(), bmp, r -> {
                if (r == PixelCopy.SUCCESS) HomeRedirectService.setSnapshot(bmp, cr, size);
            }, ui);
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        unregisterReceiver(pkgReceiver);
        exec.shutdownNow();
    }

    // ---------------------------------------------------------------- UI

    View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF1B2A4A, 0xFF0B0F1E, 0xFF000000}));

        bgBack = bgImage();
        bgFront = bgImage();
        root.addView(bgBack, match());
        root.addView(bgFront, match());

        View scrim = new View(this);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x22000000, 0x11000000, 0x88000000, 0xE0000000}));
        root.addView(scrim, match());
        View side = new View(this);
        side.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0x80000000, 0x00000000}));
        root.addView(side, new FrameLayout.LayoutParams(px(560), ViewGroup.LayoutParams.MATCH_PARENT));

        dim = new View(this);
        dim.setBackgroundColor(0xFF000000);
        dim.setAlpha(0f);
        root.addView(dim, match());

        // Top shelf: big title on the left, large card on the right.
        FrameLayout hero = new FrameLayout(this);
        hero.setClipChildren(false);
        heroBox = hero;
        heroCard = new ImageView(this);
        heroCard.setScaleType(ImageView.ScaleType.CENTER_CROP);
        round(heroCard, px(14));
        heroCard.setElevation(px(18));
        FrameLayout.LayoutParams hc = new FrameLayout.LayoutParams(px(368), px(207));
        hc.gravity = Gravity.TOP | Gravity.END;
        hc.topMargin = px(48);
        hc.rightMargin = sidePad;
        hero.addView(heroCard, hc);

        LinearLayout tx = new LinearLayout(this);
        tx.setOrientation(LinearLayout.VERTICAL);
        heroTitle = new TextView(this);
        heroTitle.setTextColor(Color.WHITE);
        heroTitle.setTextSize(34);
        heroTitle.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        heroTitle.setMaxLines(2);
        heroTitle.setEllipsize(TextUtils.TruncateAt.END);
        heroTitle.setShadowLayer(12, 0, 2, 0x88000000);
        tx.addView(heroTitle);
        hint = new TextView(this);
        hint.setText(R.string.hint);
        hint.setTextColor(0x99FFFFFF);
        hint.setTextSize(12);
        hint.setPadding(0, px(6), 0, 0);
        tx.addView(hint);
        FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(px(440), ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.gravity = Gravity.BOTTOM | Gravity.START;
        tl.leftMargin = sidePad;
        tl.bottomMargin = px(38);
        hero.addView(tx, tl);
        root.addView(hero, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, shelfH));

        Pane pane = new Pane(this);
        grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setClipChildren(false);
        grid.setClipToPadding(false);
        grid.setPadding(0, shelfH, 0, px(400));
        pane.addView(grid);
        root.addView(pane, match());

        clock = new TextClock(this);
        clock.setFormat24Hour("HH:mm");
        clock.setFormat12Hour("h:mm");
        clock.setTextColor(Color.WHITE);
        clock.setTextSize(20);
        clock.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        clock.setShadowLayer(10, 0, 1, 0x99000000);
        FrameLayout.LayoutParams cl = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cl.gravity = Gravity.TOP | Gravity.END;
        cl.topMargin = px(14);
        cl.rightMargin = sidePad;
        root.addView(clock, cl);
        return root;
    }

    ImageView bgImage() {
        ImageView v = new ImageView(this);
        v.setScaleType(ImageView.ScaleType.CENTER_CROP);
        return v;
    }

    static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    static void round(View v, final float r) {
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline o) {
                o.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
            }
        });
        v.setClipToOutline(true);
    }

    /** Hosts the grid at its full height; scrolling is done with translationY. */
    static class Pane extends ViewGroup {
        Pane(Context c) {
            super(c);
            setClipChildren(false);
        }

        @Override
        protected void onMeasure(int w, int h) {
            int W = MeasureSpec.getSize(w), H = MeasureSpec.getSize(h);
            for (int i = 0; i < getChildCount(); i++) {
                getChildAt(i).measure(MeasureSpec.makeMeasureSpec(W, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            }
            setMeasuredDimension(W, H);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                c.layout(0, 0, c.getMeasuredWidth(), c.getMeasuredHeight());
            }
        }
    }

    class Tile extends FrameLayout {
        final AppEntry app;
        final int row;
        final View gloss;
        TextView label;

        Tile(Context c, AppEntry a, int row) {
            super(c);
            this.app = a;
            this.row = row;
            setFocusable(true);
            setClickable(true);
            ImageView img = new ImageView(c);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setImageBitmap(a.card);
            addView(img, match());
            gloss = new View(c);
            gloss.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{0x50FFFFFF, 0x12FFFFFF, 0x00FFFFFF}));
            gloss.setAlpha(0f);
            addView(gloss, match());
            round(this, px(10));
            setElevation(px(2));
            setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (moving != null) endMove();
                    else launch(Tile.this);
                }
            });
            setOnLongClickListener(new OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    startMove(Tile.this);
                    return true;
                }
            });
        }

        @Override
        protected void onFocusChanged(boolean f, int dir, Rect prev) {
            super.onFocusChanged(f, dir, prev);
            float s = f ? 1.14f : 1f;
            animate().scaleX(s).scaleY(s).translationZ(f ? px(22) : 0)
                    .setDuration(f ? 200 : 160).setInterpolator(new DecelerateInterpolator(1.6f)).start();
            gloss.animate().alpha(f ? 1f : 0f).setDuration(200).start();
            if (label != null) {
                label.animate().alpha(f ? 1f : 0f).translationY(f ? px(8) : 0).setDuration(200).start();
            }
            if (f) onTileFocused(this);
        }
    }

    void buildGrid(String focusKey) {
        grid.removeAllViews();
        List<AppEntry> vis = visible();
        Tile toFocus = null, first = null;
        for (int i = 0; i < vis.size(); i += COLS) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setClipChildren(false);
            row.setClipToPadding(false);
            row.setPadding(sidePad, 0, 0, 0);
            grid.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowPitch));
            for (int j = i; j < Math.min(i + COLS, vis.size()); j++) {
                AppEntry a = vis.get(j);
                LinearLayout cell = new LinearLayout(this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setClipChildren(false);
                cell.setClipToPadding(false);
                Tile t = new Tile(this, a, i / COLS);
                TextView label = new TextView(this);
                label.setText(a.label);
                label.setTextColor(Color.WHITE);
                label.setTextSize(13);
                label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                label.setGravity(Gravity.CENTER_HORIZONTAL);
                label.setSingleLine(true);
                label.setEllipsize(TextUtils.TruncateAt.END);
                label.setShadowLayer(8, 0, 1, 0xAA000000);
                label.setAlpha(0f);
                t.label = label;
                cell.addView(t, new LinearLayout.LayoutParams(tileW, tileH));
                LinearLayout.LayoutParams ll = new LinearLayout.LayoutParams(tileW + gap, ViewGroup.LayoutParams.WRAP_CONTENT);
                ll.topMargin = px(12);
                ll.leftMargin = -gap / 2;
                cell.addView(label, ll);
                LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(tileW, ViewGroup.LayoutParams.MATCH_PARENT);
                if (j % COLS != COLS - 1) cp.rightMargin = gap;
                row.addView(cell, cp);
                if (first == null) first = t;
                if (a.key.equals(focusKey)) toFocus = t;
            }
        }
        if (toFocus == null) toFocus = first;
        if (toFocus != null) toFocus.requestFocus();
    }

    void focusFirst() {
        Tile t = findTile(0);
        if (t != null) t.requestFocus();
        scrollTo(0);
    }

    Tile findTile(int index) {
        int r = index / COLS, c = index % COLS;
        if (r >= grid.getChildCount()) return null;
        ViewGroup row = (ViewGroup) grid.getChildAt(r);
        if (c >= row.getChildCount()) return null;
        return (Tile) ((ViewGroup) row.getChildAt(c)).getChildAt(0);
    }

    void onTileFocused(Tile t) {
        focused = t.app;
        scrollTo(t.row == 0 ? 0 : shelfH + (t.row - 1) * rowPitch - px(50));
        heroTitle.setText(t.app.label);
        heroCard.setImageBitmap(t.app.card);
        heroCard.setAlpha(0.4f);
        heroCard.animate().alpha(1f).setDuration(260).start();
        setBg(t.app.blur);
    }

    void setBg(Bitmap b) {
        if (b == currentBg) return;
        bgBack.setImageBitmap(currentBg);
        currentBg = b;
        bgFront.animate().cancel();
        bgFront.setAlpha(0f);
        bgFront.setImageBitmap(b);
        bgFront.animate().alpha(1f).setDuration(450).start();
    }

    void scrollTo(float target) {
        if (scrollAnim != null) scrollAnim.cancel();
        if (Math.abs(target - scroll) < 1) return;
        scrollAnim = ValueAnimator.ofFloat(scroll, target);
        scrollAnim.setDuration(380);
        scrollAnim.setInterpolator(new DecelerateInterpolator(2f));
        scrollAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator an) {
                applyScroll((Float) an.getAnimatedValue());
            }
        });
        scrollAnim.start();
    }

    void applyScroll(float s) {
        scroll = s;
        grid.setTranslationY(-s);
        float k = Math.min(1f, s / shelfH);
        heroBox.setTranslationY(-s * 0.6f);
        heroBox.setAlpha(Math.max(0f, 1f - k * 1.6f));
        dim.setAlpha(0.55f * k);
    }

    // ---------------------------------------------------------------- keys

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (moving != null) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                switch (k) {
                    case KeyEvent.KEYCODE_DPAD_LEFT: moveBy(-1); break;
                    case KeyEvent.KEYCODE_DPAD_RIGHT: moveBy(1); break;
                    case KeyEvent.KEYCODE_DPAD_UP: moveBy(-COLS); break;
                    case KeyEvent.KEYCODE_DPAD_DOWN: moveBy(COLS); break;
                    case KeyEvent.KEYCODE_DPAD_CENTER:
                    case KeyEvent.KEYCODE_ENTER:
                    case KeyEvent.KEYCODE_BACK:
                    case KeyEvent.KEYCODE_MENU:
                        if (e.getRepeatCount() == 0) endMove();
                        break;
                    default:
                        return super.dispatchKeyEvent(e);
                }
            }
            return true;
        }
        if (k == KeyEvent.KEYCODE_MENU) {
            if (e.getAction() == KeyEvent.ACTION_UP) showOptions();
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    /** A key pressed while HomeRedirectService covered the screen; arrows move focus by hand. */
    void replayKey(KeyEvent e) {
        if (dispatchKeyEvent(e) || e.getAction() != KeyEvent.ACTION_DOWN) return;
        int dir;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_LEFT: dir = View.FOCUS_LEFT; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: dir = View.FOCUS_RIGHT; break;
            case KeyEvent.KEYCODE_DPAD_UP: dir = View.FOCUS_UP; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: dir = View.FOCUS_DOWN; break;
            default: return;
        }
        View f = getCurrentFocus();
        View next = f != null ? f.focusSearch(dir) : null;
        if (next != null) next.requestFocus(dir);
    }

    @Override
    public void onBackPressed() {
        // Home screen: Back only returns to the top.
        if (scroll > 1) focusFirst();
    }

    // ---------------------------------------------------------------- actions

    void launch(Tile t) {
        AppEntry a = t.app;
        if (KEY_FIRETV.equals(a.key) || KEY_SETTINGS.equals(a.key)) HomeRedirectService.bypass(this);
        Intent i = new Intent(a.intent);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            startActivity(i, ActivityOptions.makeScaleUpAnimation(t, 0, 0, t.getWidth(), t.getHeight()).toBundle());
        } catch (Exception ex) {
            Toast.makeText(this, getString(R.string.cannot_launch, a.label), Toast.LENGTH_SHORT).show();
        }
    }

    void startMove(Tile t) {
        moving = t.app;
        hint.setText(R.string.move_hint);
        Toast.makeText(this, R.string.move_hint, Toast.LENGTH_SHORT).show();
        startWiggle(t);
    }

    void startWiggle(View t) {
        if (wiggle != null) wiggle.cancel();
        wiggle = ObjectAnimator.ofFloat(t, "rotation", -1.6f, 1.6f);
        wiggle.setDuration(130);
        wiggle.setRepeatMode(ValueAnimator.REVERSE);
        wiggle.setRepeatCount(ValueAnimator.INFINITE);
        wiggle.start();
    }

    void endMove() {
        if (wiggle != null) wiggle.cancel();
        wiggle = null;
        View f = getCurrentFocus();
        if (f != null) f.setRotation(0);
        moving = null;
        hint.setText(R.string.hint);
        saveOrder();
        if (dirty) {
            dirty = false;
            reload();
        }
    }

    void moveBy(int delta) {
        List<AppEntry> vis = visible();
        int i = vis.indexOf(moving);
        if (i < 0) return;
        int j = i + delta;
        if (delta > 0 && j >= vis.size()) j = vis.size() - 1;
        if (j < 0 || j == i) return;
        vis.remove(i);
        vis.add(j, moving);
        List<AppEntry> res = new ArrayList<>(vis);
        for (AppEntry a : apps) if (!res.contains(a)) res.add(a);
        apps = res;
        buildGrid(moving.key);
        View f = getCurrentFocus();
        if (f instanceof Tile) startWiggle(f);
    }

    void showOptions() {
        View f = getCurrentFocus();
        if (!(f instanceof Tile)) return;
        final Tile t = (Tile) f;
        final AppEntry a = t.app;
        final List<String> items = new ArrayList<>();
        final List<Runnable> acts = new ArrayList<>();
        items.add(getString(R.string.move));
        acts.add(new Runnable() {
            public void run() {
                startMove(t);
            }
        });
        items.add(getString(R.string.hide));
        acts.add(new Runnable() {
            public void run() {
                List<AppEntry> vis = visible();
                int i = vis.indexOf(a);
                String next = i + 1 < vis.size() ? vis.get(i + 1).key : (i > 0 ? vis.get(i - 1).key : null);
                Set<String> h = hidden();
                h.add(a.key);
                setHidden(h);
                buildGrid(next);
            }
        });
        final List<AppEntry> hiddenApps = hiddenApps();
        if (!hiddenApps.isEmpty()) {
            items.add(getString(R.string.show_hidden, hiddenApps.size()));
            acts.add(new Runnable() {
                public void run() {
                    showHidden(hiddenApps);
                }
            });
        }
        if (!a.key.startsWith("special:")) {
            final boolean isWake = a.pkg.equals(HomeRedirectService.wakeApp(this));
            items.add(getString(isWake ? R.string.wake_app_off : R.string.wake_app_on));
            acts.add(new Runnable() {
                public void run() {
                    HomeRedirectService.setWakeApp(MainActivity.this, isWake ? "" : a.pkg);
                    Toast.makeText(MainActivity.this, isWake
                            ? getString(R.string.wake_app_none)
                            : getString(R.string.wake_app_set, a.label), Toast.LENGTH_SHORT).show();
                }
            });
            items.add(getString(R.string.app_info));
            acts.add(new Runnable() {
                public void run() {
                    try {
                        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:" + a.pkg)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    } catch (Exception ex) {
                        Toast.makeText(MainActivity.this, R.string.unavailable, Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }
        items.add(getString(R.string.check_updates));
        acts.add(new Runnable() {
            public void run() {
                checkUpdates(true);
            }
        });
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(a.label)
                .setItems(items.toArray(new String[0]), (d, w) -> acts.get(w).run())
                .show();
    }

    // ---------------------------------------------------------------- updates

    static final String[][] UPDATABLE = {
            {"shelf", "dev.shelf.launcher", "Shelf"},
            {"shelf-mirror", "dev.shelf.airplay", "Shelf Mirror"},
    };

    /**
     * Looks for new releases of Shelf and Shelf Mirror on GitHub, at most once a day unless asked.
     * Each version is offered once; "Later" skips it until a newer one comes out.
     */
    void checkUpdates(final boolean asked) {
        final SharedPreferences up = getSharedPreferences("updates", MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (!asked && now - up.getLong("lastCheck", 0) < Updater.CHECK_EVERY_MS) return;
        up.edit().putLong("lastCheck", now).apply();
        final int[] pending = {UPDATABLE.length};
        final boolean[] found = {false};
        for (final String[] u : UPDATABLE) {
            Updater.check(this, u[0], u[1], u[2], update -> {
                pending[0]--;
                if (update != null && !isFinishing()
                        && (asked || !update.version.equals(up.getString("skip:" + update.pkg, "")))) {
                    found[0] = true;
                    Updater.offer(this, update,
                            () -> up.edit().putString("skip:" + update.pkg, update.version).apply());
                }
                if (pending[0] == 0 && asked && !found[0]) {
                    Toast.makeText(this, R.string.up_to_date, Toast.LENGTH_SHORT).show();
                }
            });
        }
    }

    void showHidden(final List<AppEntry> list) {
        String[] labels = new String[list.size()];
        final boolean[] checked = new boolean[list.size()];
        for (int i = 0; i < list.size(); i++) labels[i] = list.get(i).label;
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.show_apps)
                .setMultiChoiceItems(labels, checked, (d, w, c) -> checked[w] = c)
                .setPositiveButton(R.string.show, (d, w) -> {
                    Set<String> h = hidden();
                    String last = null;
                    for (int i = 0; i < list.size(); i++) {
                        if (checked[i]) {
                            h.remove(list.get(i).key);
                            last = list.get(i).key;
                        }
                    }
                    setHidden(h);
                    buildGrid(last != null ? last : (focused != null ? focused.key : null));
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // ---------------------------------------------------------------- data

    Set<String> hidden() {
        return new HashSet<>(prefs.getStringSet("hidden", DEFAULT_HIDDEN));
    }

    void setHidden(Set<String> s) {
        prefs.edit().putStringSet("hidden", new HashSet<>(s)).apply();
    }

    List<AppEntry> visible() {
        Set<String> h = hidden();
        List<AppEntry> out = new ArrayList<>();
        for (AppEntry a : apps) if (!h.contains(a.key)) out.add(a);
        return out;
    }

    List<AppEntry> hiddenApps() {
        Set<String> h = hidden();
        List<AppEntry> out = new ArrayList<>();
        for (AppEntry a : apps) if (h.contains(a.key)) out.add(a);
        return out;
    }

    void saveOrder() {
        StringBuilder sb = new StringBuilder();
        for (AppEntry a : apps) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(a.key);
        }
        prefs.edit().putString("order", sb.toString()).apply();
    }

    static int rank(String k) {
        int i = PREFERRED.indexOf(k);
        if (i >= 0) return i;
        if (KEY_SETTINGS.equals(k)) return 1000;
        if (KEY_FIRETV.equals(k)) return 1001;
        return 500;
    }

    List<AppEntry> applyOrder(List<AppEntry> list) {
        String saved = prefs.getString("order", null);
        Map<String, AppEntry> by = new LinkedHashMap<>();
        for (AppEntry a : list) by.put(a.key, a);
        List<AppEntry> res = new ArrayList<>();
        if (saved != null) {
            for (String k : saved.split("\n")) {
                AppEntry a = by.remove(k);
                if (a != null) res.add(a);
            }
        }
        List<AppEntry> rest = new ArrayList<>(by.values());
        Collections.sort(rest, (x, y) -> {
            int rx = rank(x.key), ry = rank(y.key);
            return rx != ry ? rx - ry : x.label.compareToIgnoreCase(y.label);
        });
        res.addAll(rest);
        return res;
    }

    void reload() {
        final int gen = ++loadGen;
        exec.execute(() -> {
            final List<AppEntry> list = queryApps();
            ui.post(() -> {
                if (gen != loadGen || isDestroyed()) return;
                apps = applyOrder(list);
                buildGrid(focused != null ? focused.key : null);
            });
        });
    }

    List<AppEntry> queryApps() {
        PackageManager pm = getPackageManager();
        LinkedHashMap<String, AppEntry> out = new LinkedHashMap<>();
        addAll(pm, out, Intent.CATEGORY_LEANBACK_LAUNCHER);
        addAll(pm, out, Intent.CATEGORY_LAUNCHER);
        out.remove(getPackageName());
        out.remove(AMAZON_HOME);

        Intent settings = new Intent(Settings.ACTION_SETTINGS);
        ResolveInfo s = pm.resolveActivity(settings, 0);
        if (s != null) out.put(KEY_SETTINGS, entry(pm, KEY_SETTINGS, s.activityInfo, getString(R.string.settings), settings));

        ResolveInfo h = pm.resolveActivity(new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME).setPackage(AMAZON_HOME), 0);
        if (h != null) {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .setClassName(h.activityInfo.packageName, h.activityInfo.name);
            out.put(KEY_FIRETV, entry(pm, KEY_FIRETV, h.activityInfo, "Fire TV", home));
        }
        return new ArrayList<>(out.values());
    }

    void addAll(PackageManager pm, Map<String, AppEntry> out, String cat) {
        for (ResolveInfo ri : pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(cat), 0)) {
            ActivityInfo ai = ri.activityInfo;
            if (out.containsKey(ai.packageName)) continue;
            String label = LABELS.containsKey(ai.packageName) ? LABELS.get(ai.packageName) : String.valueOf(ri.loadLabel(pm));
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(cat).setClassName(ai.packageName, ai.name);
            out.put(ai.packageName, entry(pm, ai.packageName, ai, label, i));
        }
    }

    AppEntry entry(PackageManager pm, String key, ActivityInfo ai, String label, Intent intent) {
        long stamp = 0;
        try {
            stamp = pm.getPackageInfo(ai.packageName, 0).lastUpdateTime;
        } catch (Exception ignored) {
        }
        AppEntry old = cache.get(key);
        AppEntry e = new AppEntry();
        e.key = key;
        e.pkg = ai.packageName;
        e.label = label;
        e.intent = intent;
        e.stamp = stamp;
        if (old != null && old.stamp == stamp && old.card != null) {
            e.card = old.card;
            e.blur = old.blur;
        } else {
            try {
                e.card = KEY_SETTINGS.equals(key) ? settingsCard()
                        : KEY_FIRETV.equals(key) ? textCard("fire tv", 0xFF232F3E, 0xFF131A22)
                        : makeCard(pm, ai);
            } catch (Throwable t) {
                e.card = Bitmap.createBitmap(CW, CH, Bitmap.Config.ARGB_8888);
                e.card.eraseColor(0xFF2C2C2E);
            }
            e.blur = blur(e.card);
        }
        cache.put(key, e);
        return e;
    }

    // ---------------------------------------------------------------- artwork

    static Drawable hiRes(PackageManager pm, ActivityInfo ai, int res) {
        if (res == 0) return null;
        try {
            Resources r = pm.getResourcesForApplication(ai.applicationInfo);
            return r.getDrawableForDensity(res, DisplayMetrics.DENSITY_XXXHIGH, null);
        } catch (Throwable t) {
            return null;
        }
    }

    static Bitmap makeCard(PackageManager pm, ActivityInfo ai) {
        Bitmap bmp = Bitmap.createBitmap(CW, CH, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);

        Drawable banner = hiRes(pm, ai, ai.banner != 0 ? ai.banner : ai.applicationInfo.banner);
        if (banner == null) banner = ai.loadBanner(pm);
        if (banner == null) banner = ai.applicationInfo.loadBanner(pm);
        if (banner != null) {
            c.drawColor(0xFF1C1C1E);
            fillCrop(c, banner);
            return bmp;
        }

        Drawable icon = hiRes(pm, ai, ai.getIconResource());
        if (icon == null) icon = ai.loadIcon(pm);
        if (icon instanceof AdaptiveIconDrawable) {
            AdaptiveIconDrawable ad = (AdaptiveIconDrawable) icon;
            Drawable bg = ad.getBackground(), fg = ad.getForeground();
            c.drawColor(0xFF2C2C2E);
            if (bg != null) fillCrop(c, bg);
            if (fg != null) {
                int s = CH;
                fg.setBounds((CW - s) / 2, (CH - s) / 2, (CW + s) / 2, (CH + s) / 2);
                fg.draw(c);
            }
        } else {
            int col = avgColor(icon);
            Paint p = new Paint();
            p.setShader(new LinearGradient(0, 0, 0, CH, mix(col, Color.WHITE, 0.10f),
                    mix(col, Color.BLACK, 0.25f), Shader.TileMode.CLAMP));
            c.drawRect(0, 0, CW, CH, p);
            int s = (int) (CH * 0.52f);
            icon.setBounds((CW - s) / 2, (CH - s) / 2, (CW + s) / 2, (CH + s) / 2);
            icon.draw(c);
        }
        return bmp;
    }

    static Paint gradient(int top, int bottom) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, 0, CH, top, bottom, Shader.TileMode.CLAMP));
        return p;
    }

    static Bitmap settingsCard() {
        Bitmap bmp = Bitmap.createBitmap(CW, CH, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawRect(0, 0, CW, CH, gradient(0xFF8E8E93, 0xFF48484A));
        Paint w = new Paint(Paint.ANTI_ALIAS_FLAG);
        w.setColor(0xFFF2F2F7);
        float cx = CW / 2f, cy = CH / 2f, r = CH * 0.25f;
        for (int i = 0; i < 8; i++) {
            c.save();
            c.rotate(i * 45, cx, cy);
            c.drawRoundRect(cx - r * 0.2f, cy - r * 1.28f, cx + r * 0.2f, cy, r * 0.08f, r * 0.08f, w);
            c.restore();
        }
        c.drawCircle(cx, cy, r, w);
        Paint hole = new Paint(Paint.ANTI_ALIAS_FLAG);
        hole.setColor(0xFF6C6C70);
        c.drawCircle(cx, cy, r * 0.42f, hole);
        return bmp;
    }

    static Bitmap textCard(String text, int top, int bottom) {
        Bitmap bmp = Bitmap.createBitmap(CW, CH, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawRect(0, 0, CW, CH, gradient(top, bottom));
        Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
        t.setColor(Color.WHITE);
        t.setTextSize(CH * 0.26f);
        t.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        t.setTextAlign(Paint.Align.CENTER);
        c.drawText(text, CW / 2f, CH / 2f - (t.descent() + t.ascent()) / 2, t);
        return bmp;
    }

    static void fillCrop(Canvas c, Drawable d) {
        int iw = d.getIntrinsicWidth(), ih = d.getIntrinsicHeight();
        if (iw <= 0 || ih <= 0) {
            d.setBounds(0, 0, CW, CH);
        } else {
            float sc = Math.max(CW / (float) iw, CH / (float) ih);
            int w = Math.round(iw * sc), h = Math.round(ih * sc);
            d.setBounds((CW - w) / 2, (CH - h) / 2, (CW + w) / 2, (CH + h) / 2);
        }
        d.draw(c);
    }

    static int avgColor(Drawable d) {
        Bitmap b = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        d.setBounds(0, 0, 16, 16);
        d.draw(c);
        long r = 0, g = 0, bl = 0, n = 0;
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                int p = b.getPixel(x, y);
                if (Color.alpha(p) < 128) continue;
                r += Color.red(p);
                g += Color.green(p);
                bl += Color.blue(p);
                n++;
            }
        }
        if (n == 0) return 0xFF2C2C2E;
        return Color.rgb((int) (r / n), (int) (g / n), (int) (bl / n));
    }

    static int mix(int a, int b, float t) {
        return Color.rgb(
                (int) (Color.red(a) + (Color.red(b) - Color.red(a)) * t),
                (int) (Color.green(a) + (Color.green(b) - Color.green(a)) * t),
                (int) (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
    }

    /** Cheap, smooth blur: downscale, box-blur three times, then let the view upscale it. */
    static Bitmap blur(Bitmap src) {
        int w = 48, h = 27;
        Bitmap s = Bitmap.createScaledBitmap(src, w, h, true);
        int[] p = new int[w * h];
        s.getPixels(p, 0, w, 0, 0, w, h);
        for (int pass = 0; pass < 3; pass++) {
            box(p, w, h, 3, true);
            box(p, w, h, 3, false);
        }
        Bitmap out = Bitmap.createBitmap(p, w, h, Bitmap.Config.ARGB_8888);
        return Bitmap.createScaledBitmap(out, 192, 108, true);
    }

    static void box(int[] p, int w, int h, int r, boolean horizontal) {
        int len = horizontal ? w : h, lines = horizontal ? h : w;
        int[] tmp = new int[len];
        for (int l = 0; l < lines; l++) {
            for (int i = 0; i < len; i++) {
                int rs = 0, gs = 0, bs = 0, n = 0;
                for (int k = -r; k <= r; k++) {
                    int q = Math.min(len - 1, Math.max(0, i + k));
                    int px = horizontal ? p[l * w + q] : p[q * w + l];
                    rs += (px >> 16) & 0xFF;
                    gs += (px >> 8) & 0xFF;
                    bs += px & 0xFF;
                    n++;
                }
                tmp[i] = 0xFF000000 | ((rs / n) << 16) | ((gs / n) << 8) | (bs / n);
            }
            for (int i = 0; i < len; i++) {
                if (horizontal) p[l * w + i] = tmp[i];
                else p[i * w + l] = tmp[i];
            }
        }
    }
}
