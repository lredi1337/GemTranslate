package app.aitranslator.launcher;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/** Настройка: ссылка на чат, включение службы, подписи кнопок и что служба видела в последний раз */
public class SetupActivity extends Activity {
    private EditText url;
    private EditText openLabels;
    private EditText expandLabels;
    private EditText allowLabels;
    private Switch autoPerms;
    private TextView serviceStatus;
    private TextView autoToggleStatus;
    private TextView lastRun;
    private TextView seenList;
    private EditText probeUrl;
    private TextView probeLog;
    /** Куда добавляются элементы: текущая карточка */
    private LinearLayout box;

    // Палитра — как у иконки и заставки
    private static final int BG = SplashView.BG;
    private static final int CARD = Color.parseColor("#1F1F24");
    private static final int FIELD = Color.parseColor("#2A2A31");
    private static final int STROKE = Color.parseColor("#34343C");
    private static final int CODE = Color.parseColor("#0F0F12");
    private static final int ACCENT = Color.parseColor("#FF6A13");
    private static final int TEXT = Color.parseColor("#F2F2F5");
    private static final int MUTED = Color.parseColor("#A1A1AB");
    private static final int HINT = Color.parseColor("#6E6E78");
    private static final int OK_BG = Color.parseColor("#17321F");
    private static final int OK_FG = Color.parseColor("#7BE3A0");
    private static final int BAD_BG = Color.parseColor("#3A1B1B");
    private static final int BAD_FG = Color.parseColor("#FF9090");
    private static final int INFO_BG = Color.parseColor("#26262D");

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SharedPreferences p = Prefs.get(this);
        Prefs.publishSetupShortcut(this);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(CARD);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), dp(8), dp(16), dp(24));
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(page);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(bottomBar());
        setContentView(root);

        // Шапка
        TextView title = new TextView(this);
        title.setText("Переводчик");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setPadding(dp(4), dp(20), dp(4), 0);
        page.addView(title);
        TextView subtitle = new TextView(this);
        subtitle.setText("Настройки ярлыка");
        subtitle.setTextColor(MUTED);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        subtitle.setPadding(dp(4), dp(2), dp(4), dp(12));
        page.addView(subtitle);

        // ТЕСТ: может ли служба сама заменить код Canvas в Chrome
        card(page, "Т", "ТЕСТ: вставка кода в Canvas");
        text("Создайте в Chrome на gemini.google.com НОВЫЙ чат с Canvas (не тот, где ваш переводчик: его код будет заменён), "
                + "например запросом: «Сделай Canvas, код — ровно одна строка: <p>GT-ПУСТО</p>». Скопируйте адрес этого чата "
                + "и вставьте сюда. Служба должна быть включена.");
        probeUrl = field(p.getString(PasteProbe.TEST_URL, ""), "https://gemini.google.com/app/…", InputType.TYPE_TEXT_VARIATION_URI);
        secondary("Вставить из буфера", v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            ClipData clip = cm == null ? null : cm.getPrimaryClip();
            if (clip != null && clip.getItemCount() > 0 && clip.getItemAt(0).getText() != null) {
                probeUrl.setText(clip.getItemAt(0).getText().toString().trim());
            } else {
                toast("Буфер пуст");
            }
        });
        secondary("Проверить вставку", v -> {
            String u = probeUrl.getText().toString().trim();
            if (!u.startsWith("https://")) { toast("Вставьте ссылку на тестовый чат"); return; }
            if (!Prefs.serviceEnabled(this)) { toast("Сначала включите службу (раздел 2)"); return; }
            if (u.equals(Prefs.url(this))) { toast("Это ссылка на ваш рабочий переводчик — нужен отдельный тестовый чат"); return; }
            PasteProbe.start(this, u);
        });
        divider();
        text("Или всё целиком: служба сама откроет новый чат Gemini в Chrome, попросит сделать Canvas, вставит загрузчик, "
                + "нажмёт «Установить» и сохранит ссылку на чат в раздел 1. Ничего не трогайте 1–2 минуты.");
        secondary("Установить переводчик (всё сам)", v -> {
            if (!Prefs.serviceEnabled(this)) { toast("Сначала включите службу (раздел 2)"); return; }
            PasteProbe.startFull(this);
        });
        label("Отчёт (можно выделить и скопировать)");
        probeLog = code("");
        probeLog.setTextIsSelectable(true);

        // 1. Ссылка
        card(page, "1", "Ссылка на чат с переводчиком");
        text("Откройте чат с Canvas переводчика на gemini.google.com в браузере и скопируйте адрес страницы "
                + "(вида gemini.google.com/app/…). Подойдёт и ссылка, которой вы открывали переводчик раньше.");
        url = field(p.getString(Prefs.URL, ""), "https://gemini.google.com/app/…", InputType.TYPE_TEXT_VARIATION_URI);
        secondary("Вставить из буфера", v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            ClipData clip = cm == null ? null : cm.getPrimaryClip();
            if (clip != null && clip.getItemCount() > 0 && clip.getItemAt(0).getText() != null) {
                url.setText(clip.getItemAt(0).getText().toString().trim());
            } else {
                toast("Буфер пуст");
            }
        });

        // 2. Служба
        card(page, "2", "Автонажатие «Открыть» и «Развернуть»");
        serviceStatus = pill();
        text("Включите службу «Переводчик: автооткрытие» в разделе «Специальные возможности» → «Установленные приложения». "
                + "Она видит только приложение Gemini и работает 20 секунд после нажатия на иконку.");
        secondary("Открыть «Специальные возможности»", v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        note("Если переключатель серый («Запрещённые настройки»): откройте сведения о приложении, "
                + "нажмите ⋮ вверху справа → «Разрешить запрещённые настройки», затем включите службу снова.");
        secondary("Открыть сведения о приложении", v -> startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()))));

        // Служба на время запуска
        card(page, null, "Служба только на время запуска");
        autoToggleStatus = pill();
        text("Некоторые приложения (банки, платёжные) не работают, пока включена чужая служба «Специальных возможностей». "
                + "Если один раз выдать приложению разрешение через ADB с компьютера, оно будет само включать службу при нажатии "
                + "на иконку и выключать, как только переводчик открылся. Команда для компьютера:");
        code(Prefs.adbCommand(this));
        secondary("Скопировать команду", v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("adb", Prefs.adbCommand(this)));
            toast("Команда скопирована");
        });

        // 3. Подписи
        card(page, "3", "Подписи кнопок в Gemini");
        text("Через запятую. Если Gemini переименует кнопку, впишите новую подпись — её можно взять из списка "
                + "«Что служба видела» в разделе «Последний запуск».");
        label("Кнопка, открывающая Canvas");
        openLabels = field(p.getString(Prefs.OPEN_LABELS, Prefs.DEFAULT_OPEN), "", InputType.TYPE_CLASS_TEXT);
        label("Кнопка, разворачивающая на весь экран");
        expandLabels = field(p.getString(Prefs.EXPAND_LABELS, Prefs.DEFAULT_EXPAND), "", InputType.TYPE_CLASS_TEXT);

        divider();
        autoPerms = new Switch(this);
        autoPerms.setText("Сразу давать доступ к микрофону и камере");
        autoPerms.setTextColor(TEXT);
        autoPerms.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        autoPerms.setChecked(p.getBoolean(Prefs.AUTO_PERMS, true));
        int[][] states = {{android.R.attr.state_checked}, {}};
        autoPerms.setThumbTintList(new ColorStateList(states, new int[]{ACCENT, Color.parseColor("#C8C8D0")}));
        autoPerms.setTrackTintList(new ColorStateList(states, new int[]{Color.argb(110, 255, 106, 19), Color.parseColor("#4A4A54")}));
        autoPerms.setPadding(0, dp(6), 0, dp(2));
        box.addView(autoPerms);
        note("После разворачивания. Нужна свежая версия переводчика в Canvas (со скрытой кнопкой «Подготовить микрофон и камеру»).");
        label("Кнопка в окне «Требуется разрешение»");
        allowLabels = field(p.getString(Prefs.ALLOW_LABELS, Prefs.DEFAULT_ALLOW), "", InputType.TYPE_CLASS_TEXT);

        // 4. Последний запуск
        card(page, "4", "Последний запуск");
        lastRun = text("");
        lastRun.setTextColor(TEXT);
        label("Что служба видела (кнопки и подписи в Gemini)");
        seenList = code("");

        // 5. Обновление
        card(page, "5", "Новая версия приложения");
        text("Приложение скачает Translator.apk из последнего релиза и предложит установить его поверх — "
                + "настройки и ссылка сохранятся.");
        secondary("Скачать новую версию", v -> startActivity(new Intent(this, UpdateActivity.class)));
    }

    /** Кнопки сохранения всегда внизу экрана, не надо листать */
    private View bottomBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(CARD);
        bar.setPadding(dp(16), dp(10), dp(16), dp(10));
        bar.setElevation(dp(8));

        TextView save = makeButton("Сохранить", false);
        save.setOnClickListener(v -> { if (save()) toast("Сохранено"); });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1);
        lp.rightMargin = dp(10);
        bar.addView(save, lp);

        TextView go = makeButton("Сохранить и открыть", true);
        go.setOnClickListener(v -> {
            if (!save()) return;
            startActivity(new Intent(this, LaunchActivity.class));
            finish();
        });
        bar.addView(go, new LinearLayout.LayoutParams(0, dp(48), 1.4f));
        return bar;
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean on = Prefs.serviceEnabled(this);
        boolean auto = Prefs.canToggleService(this);
        setPill(serviceStatus, auto || on, auto
                ? "Служба включается сама на время запуска"
                : on ? "Служба включена" : "Служба выключена — кнопки нажимать будет некому");
        setPill(autoToggleStatus, auto, auto
                ? "Разрешение выдано: служба работает только несколько секунд при запуске. Включать её вручную не нужно — "
                        + "если она сейчас включена, можно выключить."
                : "Разрешение не выдано — служба работает постоянно");
        if (!auto) styleInfoPill(autoToggleStatus);
        SharedPreferences p = Prefs.get(this);
        String seen = p.getString(Prefs.SEEN, "");
        lastRun.setText(p.getString(Prefs.LAST_RESULT, "Ещё не запускали"));
        seenList.setText(seen.isEmpty() ? "—" : seen);
        probeLog.setText(p.getString(PasteProbe.LOG, "Ещё не запускали"));
        // Полная установка сохранила ссылку на чат — показываем её в разделе 1
        String saved = p.getString(Prefs.URL, "");
        if (!saved.isEmpty() && url.getText().toString().trim().isEmpty()) url.setText(saved);
        p.registerOnSharedPreferenceChangeListener(probeWatch);
    }

    /** Отчёт теста обновляется на экране сам, пока служба дописывает шаги */
    private final SharedPreferences.OnSharedPreferenceChangeListener probeWatch = (prefs, key) -> {
        if (PasteProbe.LOG.equals(key)) probeLog.setText(prefs.getString(PasteProbe.LOG, ""));
    };

    @Override
    protected void onPause() {
        super.onPause();
        Prefs.get(this).unregisterOnSharedPreferenceChangeListener(probeWatch);
    }

    private boolean save() {
        String u = Prefs.chatUrl(url.getText().toString());
        url.setText(u);
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            toast("Вставьте ссылку, которая начинается с https://");
            return false;
        }
        Prefs.get(this).edit()
                .putString(Prefs.URL, u)
                .putString(Prefs.OPEN_LABELS, openLabels.getText().toString())
                .putString(Prefs.EXPAND_LABELS, expandLabels.getText().toString())
                .putString(Prefs.ALLOW_LABELS, allowLabels.getText().toString())
                .putBoolean(Prefs.AUTO_PERMS, autoPerms.isChecked())
                .apply();
        return true;
    }

    // ---------- Элементы ----------

    /** Новая карточка с заголовком; дальнейшие элементы добавляются в неё */
    private void card(LinearLayout page, String number, String title) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(rounded(CARD, 18, STROKE));
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        page.addView(c, lp);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, 0, 0, dp(6));
        TextView badge = new TextView(this);
        badge.setText(number == null ? "•" : number);
        badge.setTextColor(number == null ? ACCENT : Color.WHITE);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(rounded(number == null ? Color.argb(40, 255, 106, 19) : ACCENT, 14, 0));
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(dp(28), dp(28));
        bp.rightMargin = dp(12);
        head.addView(badge, bp);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(TEXT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        head.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        c.addView(head);
        box = c;
    }

    private TextView text(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(MUTED);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        t.setLineSpacing(dp(2), 1f);
        t.setPadding(0, dp(4), 0, dp(4));
        t.setTextIsSelectable(true);
        box.addView(t);
        return t;
    }

    /** Мелкая сноска */
    private TextView note(String s) {
        TextView t = text(s);
        t.setTextColor(HINT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        return t;
    }

    /** Подпись над полем */
    private void label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(TEXT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setPadding(0, dp(12), 0, dp(6));
        box.addView(t);
    }

    private EditText field(String value, String hint, int variation) {
        EditText e = new EditText(this);
        e.setText(value);
        e.setHint(hint);
        e.setInputType(InputType.TYPE_CLASS_TEXT | variation);
        e.setSingleLine(false);
        e.setTextColor(TEXT);
        e.setHintTextColor(HINT);
        e.setHighlightColor(Color.argb(90, 255, 106, 19));
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        e.setPadding(dp(14), dp(12), dp(14), dp(12));
        e.setBackground(fieldBackground());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        box.addView(e, lp);
        return e;
    }

    /** Блок с моноширинным текстом: команда ADB, список кнопок */
    private TextView code(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextColor(Color.parseColor("#E6E6EA"));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        t.setLineSpacing(dp(2), 1f);
        t.setTextIsSelectable(true);
        t.setPadding(dp(12), dp(10), dp(12), dp(10));
        t.setBackground(rounded(CODE, 10, STROKE));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        lp.bottomMargin = dp(4);
        box.addView(t, lp);
        return t;
    }

    /** Плашка статуса: зелёная или красная, текст ставится в onResume */
    private TextView pill() {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setPadding(dp(12), dp(9), dp(12), dp(9));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        lp.bottomMargin = dp(6);
        box.addView(t, lp);
        return t;
    }

    private void setPill(TextView t, boolean ok, String s) {
        t.setText((ok ? "✓  " : "✕  ") + s);
        t.setTextColor(ok ? OK_FG : BAD_FG);
        t.setBackground(rounded(ok ? OK_BG : BAD_BG, 10, 0));
    }

    /** Не ошибка, просто сведения — серая плашка */
    private void styleInfoPill(TextView t) {
        t.setText(t.getText().toString().replaceFirst("^✕  ", "ⓘ  "));
        t.setTextColor(MUTED);
        t.setBackground(rounded(INFO_BG, 10, 0));
    }

    private void divider() {
        View d = new View(this);
        d.setBackgroundColor(STROKE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(16);
        lp.bottomMargin = dp(8);
        box.addView(d, lp);
    }

    /** Второстепенная кнопка внутри карточки */
    private TextView secondary(String s, View.OnClickListener l) {
        TextView b = makeButton(s, false);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        lp.topMargin = dp(8);
        box.addView(b, lp);
        return b;
    }

    private TextView makeButton(String s, boolean primary) {
        TextView b = new TextView(this);
        b.setText(s);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setTextColor(primary ? Color.WHITE : TEXT);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setClickable(true);
        b.setFocusable(true);
        Drawable content = rounded(primary ? ACCENT : FIELD, 12, primary ? 0 : STROKE);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(Color.argb(60, 255, 255, 255)), content, null));
        return b;
    }

    private Drawable fieldBackground() {
        GradientDrawable normal = (GradientDrawable) rounded(FIELD, 12, STROKE);
        GradientDrawable focused = (GradientDrawable) rounded(FIELD, 12, 0);
        focused.setStroke(dp(2), ACCENT);
        android.graphics.drawable.StateListDrawable s = new android.graphics.drawable.StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, focused);
        s.addState(new int[]{}, normal);
        return s;
    }

    private Drawable rounded(int color, int radiusDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(Math.max(1, dp(1)), stroke);
        return g;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
