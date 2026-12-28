package com.home.blacklauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Shader;
import android.net.Uri;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextClock;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class MainActivity extends Activity {

    private static final int COLS = 6;
    private static final long WEATHER_PERIOD_MS = 30 * 60 * 1000L;
    private static final long LONG_PRESS_MS = 600;
    private static final long KEY_SERVICE_CHECK_MS = 5000;
    private static final String YOUTUBE = "com.google.android.youtube.tv";
    private static final String LIVE_TV = "com.tcl.tv";
    private static final String FILE_MANAGER = "com.alphainventor.filemanager";
    private static final int REQ_AVATAR = 1;
    private static final int AVATAR_PX = 256;
    private static final Set<String> DEFAULT_HIDDEN = new HashSet<>(Arrays.asList(
            "com.cybercat.adbappcontrol.tv", "com.sugarapps.autostartmanager", "flar2.homebutton"));

    static final String PREFS = "launcher";
    private static final String P_LABELS = "labels";
    private static final String P_ORDER = "order";
    private static final String P_HIDDEN = "hidden";
    private static final String P_CITY_MODE = "city_mode"; // "auto" | "manual"
    private static final String P_CITY_NAME = "city_name";
    private static final String P_CITY_LAT = "city_lat";
    private static final String P_CITY_LON = "city_lon";

    static final class App {
        final String pkg;
        final ComponentName component;
        final boolean leanback;
        final String label;
        final Drawable image;
        final boolean isBanner;

        App(String pkg, ComponentName component, boolean leanback, String label, Drawable image, boolean isBanner) {
            this.pkg = pkg;
            this.component = component;
            this.leanback = leanback;
            this.label = label;
            this.image = image;
            this.isBanner = isBanner;
        }
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    private GridView grid;
    private TextView weatherView;
    private TextView hintView;
    private ImageView accountImage;
    private View inputsButton;
    private final AppsAdapter adapter = new AppsAdapter();
    private final ByeDpiUpdater updater = new ByeDpiUpdater(this);
    private final LauncherUpdater launcherUpdater = new LauncherUpdater(this);
    private final SetupFlow setup = new SetupFlow(this);
    /** Предлагали настройку в этом запуске — не повторяем на каждом возврате. */
    private static boolean setupOffered;
    private Drawable frameFocused;
    private Drawable frameMoving;

    private List<App> allApps = new ArrayList<>();
    private List<App> apps = new ArrayList<>();
    private boolean appsDirty = true;
    private boolean firstLoad = true;

    // Перемещение иконки
    private int movingPos = -1;
    private List<App> beforeMove;
    private boolean ignoreCenterUp;
    // Долгое нажатие ОК в сетке
    private long centerDownAt;
    private boolean centerLongFired;

    private long weatherFetchedAt;
    private final Runnable weatherTick = new Runnable() {
        @Override
        public void run() {
            refreshWeather();
            ui.postDelayed(this, WEATHER_PERIOD_MS);
        }
    };

    /**
     * TCL при загрузке (и после обновления лаунчера) иногда не даёт системе подключить KeyService.
     * Тогда перевключаем его в настройках специальных возможностей — система подключает заново.
     * Нужно разрешение WRITE_SECURE_SETTINGS, выдаётся через adb.
     */
    private final Runnable ensureKeyService = () -> {
        if (KeyService.connected) return;
        if (checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != PackageManager.PERMISSION_GRANTED) return;
        String me = new ComponentName(this, KeyService.class).flattenToString();
        android.content.ContentResolver cr = getContentResolver();
        String current = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        List<String> others = new ArrayList<>();
        if (current != null) {
            for (String s : current.split(":")) {
                if (!s.isEmpty() && !s.equals(me) && !s.equals(getPackageName() + "/.KeyService")) others.add(s);
            }
        }
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, TextUtils.join(":", others));
        Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0);
        ui.postDelayed(() -> {
            others.add(me);
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, TextUtils.join(":", others));
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
        }, 1500);
    };

    private final BroadcastReceiver packagesChanged = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            appsDirty = true;
            loadApps();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!prefs.contains(P_HIDDEN)) prefs.edit().putStringSet(P_HIDDEN, DEFAULT_HIDDEN).apply();
        getWindow().getDecorView().setBackgroundColor(Color.BLACK);
        frameFocused = rounded(0x00000000, 0xFFFFFFFF, 3);
        GradientDrawable dashed = rounded(0x00000000, 0xFFFFFFFF, 3);
        dashed.setStroke(dp(3), 0xFFFFFFFF, dp(10), dp(6));
        frameMoving = dashed;
        setContentView(buildLayout());

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_PACKAGE_ADDED);
        f.addAction(Intent.ACTION_PACKAGE_REMOVED);
        f.addAction(Intent.ACTION_PACKAGE_CHANGED);
        f.addDataScheme("package");
        registerReceiver(packagesChanged, f);

        ui.post(weatherTick);
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(packagesChanged);
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (appsDirty) loadApps();
        updateInputsButton();
        ui.removeCallbacks(ensureKeyService);
        ui.postDelayed(ensureKeyService, KEY_SERVICE_CHECK_MS);
        if (!isDefaultHome()) {
            // Поставили с флешки и открыли как приложение — предлагаем настроить телевизор
            if (!setupOffered) {
                setupOffered = true;
                new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Настроить этот телевизор?")
                        .setMessage("Сейчас главный экран — стандартный. Чтобы «Домашний экран» открывался "
                                + "по кнопке «Домой», нужна короткая настройка. Компьютер не нужен.")
                        .setPositiveButton("Настроить", (d, w) -> setup.start())
                        .setNegativeButton("Позже", null)
                        .show();
            }
            return;
        }
        launcherUpdater.checkIfDue();
        updater.checkIfDue(!ByeDpiController.MODE_OFF.equals(ByeDpiController.mode(prefs)));
        if (SystemClock.elapsedRealtime() - weatherFetchedAt > WEATHER_PERIOD_MS) refreshWeather();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // Повторное нажатие «Домой» на главном экране — в начало списка
        if (movingPos >= 0) cancelMove();
        if (!apps.isEmpty()) {
            grid.requestFocus();
            grid.setSelection(0);
        }
    }

    @Override
    public void onBackPressed() {
        // На главном экране «Назад» ничего не делает
    }

    // ---------- Разметка ----------

    private View buildLayout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setPadding(dp(48), dp(28), dp(48), dp(20));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextClock clock = new TextClock(this);
        clock.setFormat24Hour("HH:mm");
        clock.setFormat12Hour("HH:mm");
        clock.setTextColor(0xFFD0D0D0);
        clock.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        top.addView(clock);

        weatherView = new TextView(this);
        weatherView.setTextColor(0xFFB0B0B0);
        weatherView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        weatherView.setPadding(dp(20), 0, 0, 0);
        top.addView(weatherView);

        View spacer = new View(this);
        top.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        inputsButton = iconButton("ic_input", "Входы", v -> showInputs(), null);
        top.addView(inputsButton);
        top.addView(iconButton("ic_settings", "Настройки", v -> openSystemSettings(), v -> {
            showLauncherSettings();
            return true;
        }));
        LinearLayout account = iconButton("ic_person", "Аккаунт", v -> openAccounts(), null);
        accountImage = (ImageView) account.getChildAt(0);
        top.addView(account);
        loadAvatar();
        root.addView(top);

        TextView menuHint = new TextView(this);
        menuHint.setText("Долгое нажатие ОК на ⚙\uFE0E — настройки лаунчера");
        menuHint.setTextColor(0xFF8A8A8A);
        menuHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        menuHint.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        menuHint.setMinimumHeight(dp(18));
        mlp.topMargin = dp(4);
        root.addView(menuHint, mlp);

        grid = new GridView(this);
        grid.setNumColumns(COLS);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setHorizontalSpacing(dp(18));
        grid.setVerticalSpacing(dp(18));
        grid.setSelector(new GradientDrawable()); // прозрачный, рамку рисуем сами
        grid.setClipToPadding(false);
        grid.setPadding(dp(4), dp(8), dp(4), dp(8));
        grid.setVerticalScrollBarEnabled(false);
        grid.setAdapter(adapter);
        grid.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateHighlight();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
                updateHighlight();
            }
        });
        grid.setOnFocusChangeListener((v, hasFocus) -> updateHighlight());
        grid.setOnScrollListener(new android.widget.AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(android.widget.AbsListView view, int scrollState) {
            }

            @Override
            public void onScroll(android.widget.AbsListView view, int first, int visible, int total) {
                updateHighlight();
            }
        });
        grid.setOnItemClickListener((parent, view, position, id) -> launch(apps.get(position)));
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        glp.topMargin = dp(2); // вместе с подсказкой над сеткой — 24
        root.addView(grid, glp);

        hintView = new TextView(this);
        hintView.setText("Стрелки — переместить  ·  ОК — поставить сюда  ·  Назад — отмена");
        hintView.setTextColor(0xFF8A8A8A);
        hintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        hintView.setGravity(Gravity.CENTER);
        hintView.setVisibility(View.GONE);
        root.addView(hintView);

        return root;
    }

    /** Круглая кнопка-значок; подпись появляется, только когда кнопка в фокусе. */
    private LinearLayout iconButton(String icon, String text, View.OnClickListener click,
                                    View.OnLongClickListener longClick) {
        final int h = dp(42);
        final LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.HORIZONTAL);
        b.setGravity(Gravity.CENTER_VERTICAL);
        b.setMinimumWidth(h);
        b.setFocusable(true);
        b.setClickable(true);

        ImageView img = new ImageView(this);
        img.setImageResource(getResources().getIdentifier(icon, "drawable", getPackageName()));
        img.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int s = dp(24);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(s, s);
        ilp.leftMargin = (h - s) / 2 - dp(1);
        ilp.rightMargin = (h - s) / 2 - dp(1);
        b.addView(img, ilp);

        final TextView label = new TextView(this);
        label.setText(text);
        label.setTextColor(0xFFE0E0E0);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        label.setPadding(0, 0, dp(14), 0);
        label.setVisibility(View.GONE);
        b.addView(label);

        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused}, pill(0xFF262626, 0xFFFFFFFF, 2, h));
        bg.addState(new int[]{}, pill(0xFF000000, 0xFF444444, 1, h));
        b.setBackground(bg);
        b.setOnFocusChangeListener((v, hasFocus) -> label.setVisibility(hasFocus ? View.VISIBLE : View.GONE));
        b.setOnClickListener(click);
        if (longClick != null) b.setOnLongClickListener(longClick);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, h);
        lp.leftMargin = dp(12);
        b.setLayoutParams(lp);
        return b;
    }

    private GradientDrawable pill(int fill, int stroke, int strokeDp, int height) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(height / 2f);
        d.setStroke(dp(strokeDp), stroke);
        return d;
    }

    // ---------- Фото профиля ----------

    private File avatarFile() {
        return new File(getFilesDir(), "avatar.png");
    }

    private void loadAvatar() {
        File f = avatarFile();
        Bitmap bmp = f.exists() ? BitmapFactory.decodeFile(f.getPath()) : null;
        ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) accountImage.getLayoutParams();
        if (bmp != null) {
            // Фото занимает весь кружок кнопки
            int s = dp(38);
            lp.width = s;
            lp.height = s;
            lp.leftMargin = dp(1);
            lp.rightMargin = dp(1);
            accountImage.setImageBitmap(bmp);
        } else {
            int s = dp(24);
            lp.width = s;
            lp.height = s;
            lp.leftMargin = dp(8);
            lp.rightMargin = dp(8);
            accountImage.setImageResource(getResources().getIdentifier("ic_person", "drawable", getPackageName()));
        }
        accountImage.setLayoutParams(lp);
    }

    private void showAvatarDialog() {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Фото профиля")
                .setItems(new String[]{"Выбрать фото", "Убрать фото"}, (d, which) -> {
                    if (which == 0) {
                        pickAvatar();
                    } else {
                        avatarFile().delete();
                        loadAvatar();
                    }
                })
                .show();
    }

    private void pickAvatar() {
        Intent i = new Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE);
        // Системный выбор файлов на ТВ — заглушка, поэтому сначала пробуем файловый менеджер
        Intent viaFileManager = new Intent(i).setPackage(FILE_MANAGER);
        try {
            if (getPackageManager().resolveActivity(viaFileManager, 0) != null) {
                startActivityForResult(viaFileManager, REQ_AVATAR);
            } else {
                startActivityForResult(i, REQ_AVATAR);
            }
        } catch (Exception e) {
            Toast.makeText(this, "Нет приложения для выбора файлов", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_AVATAR || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        new Thread(() -> {
            boolean ok = saveCircleAvatar(uri);
            ui.post(() -> {
                if (ok) loadAvatar();
                else Toast.makeText(this, "Не удалось открыть фото", Toast.LENGTH_LONG).show();
            });
        }).start();
    }

    /** Уменьшает фото, обрезает по центру в квадрат и сохраняет кружком. */
    private boolean saveCircleAvatar(Uri uri) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                BitmapFactory.decodeStream(in, null, o);
            }
            int side = Math.min(o.outWidth, o.outHeight);
            if (side <= 0) return false;
            o.inJustDecodeBounds = false;
            o.inSampleSize = 1;
            while (side / (o.inSampleSize * 2) >= AVATAR_PX) o.inSampleSize *= 2;
            Bitmap src;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                src = BitmapFactory.decodeStream(in, null, o);
            }
            if (src == null) return false;

            int sq = Math.min(src.getWidth(), src.getHeight());
            Bitmap square = Bitmap.createBitmap(src, (src.getWidth() - sq) / 2, (src.getHeight() - sq) / 2, sq, sq);
            Bitmap scaled = Bitmap.createScaledBitmap(square, AVATAR_PX, AVATAR_PX, true);
            Bitmap out = Bitmap.createBitmap(AVATAR_PX, AVATAR_PX, Bitmap.Config.ARGB_8888);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setShader(new BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
            new Canvas(out).drawCircle(AVATAR_PX / 2f, AVATAR_PX / 2f, AVATAR_PX / 2f, p);
            try (FileOutputStream fos = new FileOutputStream(avatarFile())) {
                out.compress(Bitmap.CompressFormat.PNG, 100, fos);
            }
            return true;
        } catch (Exception e) {
            android.util.Log.w("BlackLauncher", "avatar", e);
            return false;
        }
    }

    // ---------- Приложения ----------

    private void loadApps() {
        appsDirty = false;
        final PackageManager pm = getPackageManager();
        new Thread(() -> {
            Map<String, App> byPkg = new LinkedHashMap<>();
            collect(pm, Intent.CATEGORY_LEANBACK_LAUNCHER, true, byPkg);
            collect(pm, Intent.CATEGORY_LAUNCHER, false, byPkg);
            List<App> list = new ArrayList<>(byPkg.values());
            ui.post(() -> {
                allApps = list;
                applyOrderAndFilter();
            });
        }).start();
    }

    private void collect(PackageManager pm, String category, boolean leanback, Map<String, App> out) {
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(category);
        for (ResolveInfo ri : pm.queryIntentActivities(i, 0)) {
            ActivityInfo ai = ri.activityInfo;
            String pkg = ai.packageName;
            if (pkg.equals(getPackageName()) || out.containsKey(pkg)) continue;
            Drawable banner = ai.loadBanner(pm);
            if (banner == null) banner = ai.applicationInfo.loadBanner(pm);
            boolean isBanner = banner != null;
            Drawable image = isBanner ? banner : ri.loadIcon(pm);
            String label = String.valueOf(ri.loadLabel(pm));
            out.put(pkg, new App(pkg, new ComponentName(pkg, ai.name), leanback, label, image, isBanner));
        }
    }

    private void applyOrderAndFilter() {
        Set<String> hidden = prefs.getStringSet(P_HIDDEN, Collections.emptySet());
        List<String> order = savedOrder();
        final Map<String, Integer> pos = new HashMap<>();
        for (int i = 0; i < order.size(); i++) pos.put(order.get(i), i);
        final Collator collator = Collator.getInstance(new Locale("ru"));

        List<App> list = new ArrayList<>();
        for (App a : allApps) if (!hidden.contains(a.pkg)) list.add(a);
        Collections.sort(list, (a, b) -> {
            Integer pa = pos.get(a.pkg), pb = pos.get(b.pkg);
            if (pa != null && pb != null) return pa - pb;
            if (pa != null) return -1;
            if (pb != null) return 1;
            if (a.pkg.equals(YOUTUBE)) return -1;
            if (b.pkg.equals(YOUTUBE)) return 1;
            return collator.compare(a.label, b.label);
        });
        apps = list;
        adapter.notifyDataSetChanged();
        grid.post(this::updateHighlight);
        // При первом показе фокус сам встаёт на кнопку «Входы» — переносим его на первую иконку
        if (firstLoad && !apps.isEmpty()) {
            firstLoad = false;
            grid.requestFocus();
            grid.setSelection(0);
        }
    }

    private List<String> savedOrder() {
        String s = prefs.getString(P_ORDER, "");
        if (s.isEmpty()) return new ArrayList<>();
        return new ArrayList<>(Arrays.asList(s.split("\n")));
    }

    private void saveOrder() {
        // Сохраняем порядок видимых; скрытые, у которых было место, остаются в конце
        List<String> order = new ArrayList<>();
        for (App a : apps) order.add(a.pkg);
        for (String p : savedOrder()) if (!order.contains(p)) order.add(p);
        prefs.edit().putString(P_ORDER, TextUtils.join("\n", order)).apply();
    }

    private void launch(App a) {
        Intent i = new Intent(Intent.ACTION_MAIN)
                .addCategory(a.leanback ? Intent.CATEGORY_LEANBACK_LAUNCHER : Intent.CATEGORY_LAUNCHER)
                .setComponent(a.component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        KeyService ks = KeyService.instance;
        if (a.pkg.equals(ByeDpiController.YOUTUBE) && ks != null && ks.launchWithVpn(i)) return;
        startSafely(i);
    }

    private boolean isDefaultHome() {
        ResolveInfo ri = getPackageManager().resolveActivity(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY);
        return ri != null && ri.activityInfo != null && getPackageName().equals(ri.activityInfo.packageName);
    }

    private boolean startSafely(Intent i) {
        try {
            startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------- Рамка выделения и перемещение ----------

    private void updateHighlight() {
        int sel = grid.getSelectedItemPosition();
        boolean focused = grid.hasFocus();
        int first = grid.getFirstVisiblePosition();
        for (int i = 0; i < grid.getChildCount(); i++) {
            View child = grid.getChildAt(i);
            FrameLayout card = (FrameLayout) child.getTag();
            int p = first + i;
            Drawable fg;
            float scale;
            if (p == movingPos) {
                fg = frameMoving;
                scale = 1.08f;
            } else if (focused && p == sel && movingPos < 0) {
                fg = frameFocused;
                scale = 1.05f;
            } else {
                fg = null;
                scale = 1f;
            }
            if (card.getForeground() != fg) card.setForeground(fg);
            if (child.getScaleX() != scale) {
                child.setScaleX(scale);
                child.setScaleY(scale);
            }
        }
    }

    private void startMove(int pos) {
        if (pos < 0 || pos >= apps.size()) return;
        beforeMove = new ArrayList<>(apps);
        movingPos = pos;
        ignoreCenterUp = true;
        hintView.setVisibility(View.VISIBLE);
        updateHighlight();
    }

    private void moveTo(int target) {
        if (target < 0 || target >= apps.size() || target == movingPos) return;
        App a = apps.remove(movingPos);
        apps.add(target, a);
        movingPos = target;
        adapter.notifyDataSetChanged();
        grid.setSelection(target);
        grid.post(this::updateHighlight);
    }

    private void commitMove() {
        movingPos = -1;
        beforeMove = null;
        hintView.setVisibility(View.GONE);
        saveOrder();
        grid.post(this::updateHighlight);
    }

    private void cancelMove() {
        int sel = grid.getSelectedItemPosition();
        if (beforeMove != null) apps = beforeMove;
        beforeMove = null;
        movingPos = -1;
        hintView.setVisibility(View.GONE);
        adapter.notifyDataSetChanged();
        grid.setSelection(Math.max(0, Math.min(sel, apps.size() - 1)));
        grid.post(this::updateHighlight);
    }

    private static boolean isCenter(int code) {
        return code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;

        if (movingPos >= 0) {
            if (code == KeyEvent.KEYCODE_HOME) return super.dispatchKeyEvent(e);
            if (down) {
                switch (code) {
                    case KeyEvent.KEYCODE_DPAD_LEFT: moveTo(movingPos - 1); break;
                    case KeyEvent.KEYCODE_DPAD_RIGHT: moveTo(movingPos + 1); break;
                    case KeyEvent.KEYCODE_DPAD_UP: moveTo(movingPos - COLS); break;
                    case KeyEvent.KEYCODE_DPAD_DOWN: moveTo(Math.min(movingPos + COLS, apps.size() - 1)); break;
                    default: break;
                }
            } else if (e.getAction() == KeyEvent.ACTION_UP) {
                if (isCenter(code)) {
                    if (ignoreCenterUp) ignoreCenterUp = false;
                    else commitMove();
                } else if (code == KeyEvent.KEYCODE_BACK) {
                    cancelMove();
                }
            }
            return true;
        }

        // Долгое нажатие ОК на иконке — режим перемещения; короткое — запуск
        if (isCenter(code) && grid.hasFocus()) {
            if (down) {
                if (e.getRepeatCount() == 0) {
                    centerDownAt = e.getEventTime();
                    centerLongFired = false;
                } else if (!centerLongFired
                        && (e.isLongPress() || e.getEventTime() - centerDownAt >= LONG_PRESS_MS)) {
                    centerLongFired = true;
                    startMove(grid.getSelectedItemPosition());
                }
            } else if (e.getAction() == KeyEvent.ACTION_UP && !centerLongFired) {
                int sel = grid.getSelectedItemPosition();
                if (sel >= 0 && sel < apps.size()) launch(apps.get(sel));
            }
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    // ---------- Кнопки сверху ----------

    private void showInputs() {
        final List<String> labels = new ArrayList<>();
        final List<Intent> intents = new ArrayList<>();
        collectInputs(labels, intents);
        if (labels.isEmpty()) {
            Toast.makeText(this, "Входы не найдены", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Входы")
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    Intent i = intents.get(which);
                    if (i == null || !startSafely(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) {
                        Intent tv = getPackageManager().getLeanbackLaunchIntentForPackage(LIVE_TV);
                        if (tv == null || !startSafely(tv.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
                            Toast.makeText(this, "Не удалось переключить вход", Toast.LENGTH_SHORT).show();
                    }
                })
                .show();
    }

    /** У приставок HDMI-входов нет — тогда кнопку «Входы» прячем. */
    private void updateInputsButton() {
        List<String> labels = new ArrayList<>();
        collectInputs(labels, new ArrayList<>());
        inputsButton.setVisibility(labels.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void collectInputs(List<String> labels, List<Intent> intents) {
        TvInputManager tim = (TvInputManager) getSystemService(Context.TV_INPUT_SERVICE);
        if (tim != null) {
            List<TvInputInfo> list = new ArrayList<>(tim.getTvInputList());
            Collections.sort(list, (a, b) -> a.getId().compareTo(b.getId()));
            for (TvInputInfo info : list) {
                if (info.isHidden(this)) continue;
                int type = info.getType();
                // Только HDMI: у приставки есть служебные аудиовходы (SPDIF, ARC, AUX)
                if (info.isPassthroughInput() && type == TvInputInfo.TYPE_HDMI) {
                    labels.add(inputLabel(info));
                    // Явно в приложение ТВ: по одному URI система выбирает браузер TCL
                    intents.add(new Intent(Intent.ACTION_VIEW)
                            .setDataAndType(TvContract.buildChannelUriForPassthroughInput(info.getId()),
                                    TvContract.Channels.CONTENT_ITEM_TYPE)
                            .setPackage(LIVE_TV));
                } else if (type == TvInputInfo.TYPE_TUNER && info.getParentId() == null
                        && info.getServiceInfo().packageName.startsWith("com.tcl")) {
                    labels.add("Эфирное ТВ");
                    intents.add(getPackageManager().getLeanbackLaunchIntentForPackage(LIVE_TV));
                }
            }
        }
    }

    private String inputLabel(TvInputInfo info) {
        CharSequence custom = info.loadCustomLabel(this);
        if (!TextUtils.isEmpty(custom)) return custom.toString();
        CharSequence l = info.loadLabel(this);
        return TextUtils.isEmpty(l) ? info.getId() : l.toString();
    }

    private void openAccounts() {
        Intent i = new Intent("android.settings.USER_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!startSafely(i)) openSystemSettings();
    }

    private void openSystemSettings() {
        startSafely(new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    // ---------- Настройки лаунчера ----------

    private void showLauncherSettings() {
        boolean labelsOn = prefs.getBoolean(P_LABELS, true);
        String byeDpiMode = ByeDpiController.mode(prefs);
        String byeDpiText = ByeDpiController.MODE_ALWAYS.equals(byeDpiMode) ? "постоянно"
                : ByeDpiController.MODE_YOUTUBE.equals(byeDpiMode) ? "вместе с YouTube" : "выкл";
        boolean manual = "manual".equals(prefs.getString(P_CITY_MODE, "auto"));
        String city = prefs.getString(P_CITY_NAME, "");
        int hiddenCount = prefs.getStringSet(P_HIDDEN, Collections.emptySet()).size();
        String cityText = manual ? "вручную: " + city : "автоматически" + (city.isEmpty() ? "" : " (" + city + ")");
        String[] items = {
                "Подписи под иконками: " + (labelsOn ? "вкл" : "выкл"),
                "Город для погоды: " + cityText,
                "Скрытые приложения: " + hiddenCount,
                "Сбросить порядок иконок",
                "Фото профиля: " + (avatarFile().exists() ? "выбрано" : "не выбрано"),
                "ByeDPI: " + byeDpiText,
                "Настройка этого телевизора",
                "Вернуть как было",
                "Вернуть стандартный экран (без настройки)",
                goveeText(),
                "Обновить лаунчер (версия " + LauncherUpdater.version(this) + ")",
        };
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Настройки главного экрана")
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0:
                            prefs.edit().putBoolean(P_LABELS, !labelsOn).apply();
                            adapter.notifyDataSetChanged();
                            grid.post(this::updateHighlight);
                            break;
                        case 1: showCityModeDialog(); break;
                        case 2: showHiddenDialog(); break;
                        case 3:
                            prefs.edit().remove(P_ORDER).apply();
                            applyOrderAndFilter();
                            break;
                        case 4: showAvatarDialog(); break;
                        case 5: showByeDpiModeDialog(byeDpiMode); break;
                        case 6: setup.start(); break;
                        case 7: setup.revert(); break;
                        case 8: setup.openStockHomeSettings(); break;
                        case 9:
                            if (prefs.getString(GoveeSwitch.P_KEY, "").isEmpty()) {
                                new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                        .setTitle("Govee")
                                        .setMessage("Ключ Govee API на этом устройстве не задан — его передают с компьютера.")
                                        .setPositiveButton("ОК", null)
                                        .show();
                            } else {
                                prefs.edit().putBoolean(GoveeSwitch.P_ON, !prefs.getBoolean(GoveeSwitch.P_ON, false)).apply();
                            }
                            break;
                        case 10: launcherUpdater.checkNow(); break;
                        default: break;
                    }
                })
                .show();
    }

    private String goveeText() {
        if (prefs.getString(GoveeSwitch.P_KEY, "").isEmpty()) return "Govee: не настроено";
        return "Govee: переключать на это устройство (HDMI " + prefs.getInt(GoveeSwitch.P_PORT, 0) + "): "
                + (prefs.getBoolean(GoveeSwitch.P_ON, false) ? "вкл" : "выкл");
    }

    private void showByeDpiModeDialog(String current) {
        final String[] modes = {ByeDpiController.MODE_OFF, ByeDpiController.MODE_YOUTUBE, ByeDpiController.MODE_ALWAYS};
        String[] names = {
                "Выкл — лаунчер ByeDPI не трогает",
                "Вместе с YouTube — включать при открытии YouTube, выключать после",
                "Постоянно — держать включённым всегда",
        };
        int checked = Arrays.asList(modes).indexOf(current);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("ByeDPI")
                .setSingleChoiceItems(names, checked, (d, which) -> {
                    setAlwaysOnVpn(ByeDpiController.MODE_ALWAYS.equals(modes[which]));
                    // Служба лаунчера следит за этим ключом и сама включит или выключит ByeDPI
                    prefs.edit().putString(ByeDpiController.PREF_MODE, modes[which]).apply();
                    d.dismiss();
                })
                .setNeutralButton("Журнал", (d, which) ->
                        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                .setTitle("Журнал ByeDPI")
                                .setMessage(ByeDpiLog.text(this))
                                .setPositiveButton("ОК", null)
                                .show())
                .show();
    }

    /**
     * Системный «Постоянный VPN» для ByeDPI: ставим в режиме «постоянно», снимаем в остальных.
     * С фильтром рекламы VK не ставим никогда: система не дала бы фильтру включиться.
     */
    private void setAlwaysOnVpn(boolean always) {
        boolean on = always && getPackageManager().getLaunchIntentForPackage(ByeDpiController.VK_FILTER) == null
                && getPackageManager().getLeanbackLaunchIntentForPackage(ByeDpiController.VK_FILTER) == null;
        try {
            android.content.ContentResolver cr = getContentResolver();
            Settings.Secure.putString(cr, "always_on_vpn_app", on ? ByeDpiUpdater.BYEDPI : null);
            Settings.Secure.putInt(cr, "always_on_vpn_lockdown", 0);
        } catch (SecurityException noPermission) {
            Toast.makeText(this, "Нет разрешения менять «Постоянный VPN» — режим ByeDPI применится не полностью",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void showCityModeDialog() {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Город для погоды")
                .setItems(new String[]{"Определять автоматически", "Ввести город вручную"}, (d, which) -> {
                    if (which == 0) {
                        prefs.edit().putString(P_CITY_MODE, "auto").apply();
                        refreshWeather();
                    } else {
                        showCityInput();
                    }
                })
                .show();
    }

    private void showCityInput() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        input.setHint("Например, Казань");
        input.setSingleLine(true);
        String current = prefs.getString(P_CITY_NAME, "");
        if (!current.isEmpty()) input.setText(current);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(input);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Введите город")
                .setView(box)
                .setPositiveButton("Сохранить", (d, w) -> {
                    final String q = input.getText().toString();
                    if (q.trim().isEmpty()) return;
                    new Thread(() -> {
                        Weather.Place p = null;
                        try {
                            p = Weather.geocode(q);
                        } catch (Exception ignored) {
                        }
                        final Weather.Place found = p;
                        ui.post(() -> {
                            if (found == null) {
                                Toast.makeText(this, "Город не найден", Toast.LENGTH_SHORT).show();
                                return;
                            }
                            prefs.edit()
                                    .putString(P_CITY_MODE, "manual")
                                    .putString(P_CITY_NAME, found.name)
                                    .putString(P_CITY_LAT, String.valueOf(found.lat))
                                    .putString(P_CITY_LON, String.valueOf(found.lon))
                                    .apply();
                            refreshWeather();
                        });
                    }).start();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void showHiddenDialog() {
        final List<App> sorted = new ArrayList<>(allApps);
        final Collator collator = Collator.getInstance(new Locale("ru"));
        Collections.sort(sorted, (a, b) -> collator.compare(a.label, b.label));
        final Set<String> hidden = new HashSet<>(prefs.getStringSet(P_HIDDEN, Collections.emptySet()));
        String[] names = new String[sorted.size()];
        boolean[] checked = new boolean[sorted.size()];
        for (int i = 0; i < sorted.size(); i++) {
            names[i] = sorted.get(i).label;
            checked[i] = hidden.contains(sorted.get(i).pkg);
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Скрыть с главного экрана")
                .setMultiChoiceItems(names, checked, (d, which, isChecked) -> {
                    if (isChecked) hidden.add(sorted.get(which).pkg);
                    else hidden.remove(sorted.get(which).pkg);
                })
                .setPositiveButton("Готово", (d, w) -> {
                    prefs.edit().putStringSet(P_HIDDEN, hidden).apply();
                    applyOrderAndFilter();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    // ---------- Погода ----------

    private void refreshWeather() {
        weatherFetchedAt = SystemClock.elapsedRealtime();
        final boolean manual = "manual".equals(prefs.getString(P_CITY_MODE, "auto"));
        final String mName = prefs.getString(P_CITY_NAME, "");
        final String mLat = prefs.getString(P_CITY_LAT, null);
        final String mLon = prefs.getString(P_CITY_LON, null);
        new Thread(() -> {
            try {
                Weather.Place place;
                if (manual && mLat != null && mLon != null) {
                    place = new Weather.Place(mName, Double.parseDouble(mLat), Double.parseDouble(mLon));
                } else {
                    place = Weather.locateByIp();
                    prefs.edit().putString(P_CITY_NAME, place.name).apply();
                }
                final String text = Weather.current(place.lat, place.lon) + "  " + place.name;
                ui.post(() -> weatherView.setText(text));
            } catch (Exception e) {
                // Нет сети — повторим раньше обычного
                android.util.Log.w("BlackLauncher", "weather", e);
                weatherFetchedAt = 0;
            }
        }).start();
    }

    // ---------- Адаптер ----------

    private final class AppsAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return apps.size();
        }

        @Override
        public Object getItem(int position) {
            return apps.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout cell;
            FrameLayout card;
            ImageView image;
            TextView label;
            if (convertView == null) {
                cell = new LinearLayout(MainActivity.this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER_HORIZONTAL);

                card = new FrameLayout(MainActivity.this);
                card.setBackground(rounded(0xFF1C1C1C, 0, 0));
                card.setClipToOutline(true);
                image = new ImageView(MainActivity.this);
                card.addView(image, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                cell.addView(card);

                label = new TextView(MainActivity.this);
                label.setTextColor(0xFFBDBDBD);
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                label.setSingleLine(true);
                label.setEllipsize(TextUtils.TruncateAt.END);
                label.setGravity(Gravity.CENTER_HORIZONTAL);
                label.setPadding(0, dp(6), 0, 0);
                cell.addView(label, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                cell.setTag(card);
            } else {
                cell = (LinearLayout) convertView;
                card = (FrameLayout) cell.getTag();
                image = (ImageView) card.getChildAt(0);
                label = (TextView) cell.getChildAt(1);
            }

            // Размер меняем только при изменении: новый LayoutParams на каждый вызов зацикливает перерисовку
            int w = grid.getColumnWidth();
            ViewGroup.LayoutParams lp = card.getLayoutParams();
            if (w > 0 && (lp == null || lp.width != w)) {
                card.setLayoutParams(new LinearLayout.LayoutParams(w, w * 9 / 16));
            }

            App a = apps.get(position);
            image.setImageDrawable(a.image);
            if (a.isBanner) {
                image.setScaleType(ImageView.ScaleType.FIT_XY);
                image.setPadding(0, 0, 0, 0);
            } else {
                image.setScaleType(ImageView.ScaleType.FIT_CENTER);
                image.setPadding(dp(14), dp(14), dp(14), dp(14));
            }
            label.setText(a.label);
            label.setVisibility(prefs.getBoolean(P_LABELS, true) ? View.VISIBLE : View.GONE);
            return cell;
        }
    }

    // ---------- Утилиты ----------

    private GradientDrawable rounded(int fill, int stroke, int strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(8));
        if (strokeDp > 0) d.setStroke(dp(strokeDp), stroke);
        return d;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
