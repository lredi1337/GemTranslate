package app.aitranslator.launcher;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Обновление ярлыка без браузера: скачивает Translator.apk из последнего релиза, показывает ход загрузки,
 * затем кнопку «Обновить» — она открывает системное окно установки поверх старой версии.
 * Открывается из настроек ярлыка и из переводчика (кнопка «Скачать приложение», через службу)
 */
public class UpdateActivity extends Activity {
    static final String APK_URL = "https://github.com/lredi1337/GemTranslate/releases/latest/download/Translator.apk";
    private static final String ACTION_INSTALLED = "app.aitranslator.launcher.INSTALL_STATUS";

    // Состояние загрузки живёт дольше окна: закрыли и открыли снова — видно, как идёт
    private static final int IDLE = 0, LOADING = 1, READY = 2, FAILED = 3, LATEST = 4;
    private static int state = IDLE;
    private static int percent = -1;
    private static String error = "";
    private static String readyVersion = "";
    private static UpdateActivity shown;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView status;
    private ProgressBar bar;
    private TextView action;
    private boolean waitingPermission;
    private BroadcastReceiver receiver;

    private static final int BG = SplashView.BG;
    private static final int CARD = Color.parseColor("#1F1F24");
    private static final int STROKE = Color.parseColor("#34343C");
    private static final int FIELD = Color.parseColor("#2A2A31");
    private static final int ACCENT = Color.parseColor("#FF6A13");
    private static final int TEXT = Color.parseColor("#F2F2F5");
    private static final int MUTED = Color.parseColor("#A1A1AB");

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.TRANSPARENT);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.argb(150, 0, 0, 0));
        root.setOnClickListener(v -> { if (state != LOADING) finish(); });

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClickable(true);
        card.setPadding(dp(22), dp(22), dp(22), dp(18));
        card.setBackground(rounded(CARD, 22, STROKE));
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        clp.leftMargin = clp.rightMargin = dp(20);
        root.addView(card, clp);

        TextView title = new TextView(this);
        title.setText("Обновление переводчика");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        card.addView(title);

        status = new TextView(this);
        status.setTextColor(MUTED);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        status.setLineSpacing(dp(2), 1f);
        status.setPadding(0, dp(8), 0, dp(14));
        card.addView(status);

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        bar.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(FIELD));
        card.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setPadding(0, dp(18), 0, 0);
        TextView close = button("Закрыть", false);
        close.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1);
        lp.rightMargin = dp(10);
        buttons.addView(close, lp);
        action = button("Обновить", true);
        action.setOnClickListener(v -> onAction());
        buttons.addView(action, new LinearLayout.LayoutParams(0, dp(48), 1.3f));
        card.addView(buttons);

        setContentView(root);

        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { onInstallStatus(i); }
        };
        IntentFilter f = new IntentFilter(ACTION_INSTALLED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(receiver, f);

        shown = this;
        // Уже скачано и это новее — сразу предлагаем «Обновить», иначе качаем заново
        if (state == IDLE || state == FAILED || state == LATEST) startDownload(getApplicationContext());
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Вернулись из «Установка неизвестных приложений»: разрешили — ставим
        if (waitingPermission) {
            waitingPermission = false;
            if (getPackageManager().canRequestPackageInstalls()) install();
        }
    }

    @Override
    protected void onDestroy() {
        if (shown == this) shown = null;
        try { unregisterReceiver(receiver); } catch (Exception ignored) {}
        super.onDestroy();
    }

    private void onAction() {
        if (state == READY) {
            if (!getPackageManager().canRequestPackageInstalls()) {
                waitingPermission = true;
                status.setText("Разрешите ярлыку устанавливать обновления: включите переключатель и вернитесь назад.");
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
                return;
            }
            install();
        } else if (state == FAILED || state == LATEST) {
            startDownload(getApplicationContext());
        }
    }

    private void render() {
        bar.setVisibility(state == LOADING || state == READY ? android.view.View.VISIBLE : android.view.View.GONE);
        bar.setIndeterminate(state == LOADING && percent < 0);
        bar.setProgress(state == READY ? 100 : Math.max(0, percent));
        switch (state) {
            case LOADING:
                status.setText(percent < 0 ? "Скачиваю новую версию…" : "Скачиваю новую версию… " + percent + "%");
                setAction("Обновить", false);
                break;
            case READY:
                status.setText("Версия " + readyVersion + " скачана. Нажмите «Обновить» — она установится поверх, "
                        + "настройки и ссылка сохранятся.");
                setAction("Обновить", true);
                break;
            case LATEST:
                status.setText("У вас уже последняя версия.");
                setAction("Проверить снова", true);
                break;
            case FAILED:
                status.setText(error);
                setAction("Повторить", true);
                break;
            default:
                status.setText("");
                setAction("Обновить", false);
        }
    }

    private void setAction(String s, boolean enabled) {
        action.setText(s);
        action.setEnabled(enabled);
        action.setAlpha(enabled ? 1f : 0.4f);
    }

    private static void post() {
        UpdateActivity a = shown;
        if (a != null) a.ui.post(a::render);
    }

    /* ---------- Загрузка ---------- */

    private static File apkFile(Context c) {
        File dir = new File(c.getCacheDir(), "update");
        dir.mkdirs();
        return new File(dir, "Translator.apk");
    }

    private static void startDownload(Context c) {
        if (state == LOADING) return;
        state = LOADING;
        percent = -1;
        new Thread(() -> download(c), "apk-download").start();
    }

    private static void download(Context c) {
        File tmp = new File(apkFile(c).getPath() + ".part");
        try {
            HttpURLConnection con = (HttpURLConnection) new URL(APK_URL).openConnection();
            con.setInstanceFollowRedirects(true);
            con.setConnectTimeout(20_000);
            con.setReadTimeout(30_000);
            con.setRequestProperty("Cache-Control", "no-cache");
            int code = con.getResponseCode();
            if (code / 100 != 2) throw new Exception("HTTP " + code);
            long total = con.getContentLengthLong();
            try (InputStream in = con.getInputStream(); OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                long done = 0;
                int n, last = -1;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    done += n;
                    if (total > 0) {
                        int p = (int) (done * 100 / total);
                        if (p != last) { last = p; percent = p; post(); }
                    }
                }
            }
            File apk = apkFile(c);
            apk.delete();
            if (!tmp.renameTo(apk)) throw new Exception("не удалось сохранить файл");

            PackageInfo got = c.getPackageManager().getPackageArchiveInfo(apk.getPath(), 0);
            PackageInfo mine = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            if (got == null || !c.getPackageName().equals(got.packageName)) throw new Exception("скачанный файл повреждён");
            if (got.getLongVersionCode() <= mine.getLongVersionCode()) {
                state = LATEST;
            } else {
                readyVersion = got.versionName == null ? String.valueOf(got.getLongVersionCode()) : got.versionName;
                state = READY;
            }
        } catch (Exception e) {
            tmp.delete();
            error = "Не получилось скачать обновление (" + e.getMessage() + "). Проверьте интернет и нажмите «Повторить».";
            state = FAILED;
        }
        post();
    }

    /* ---------- Установка ---------- */

    private void install() {
        status.setText("Открываю установку…");
        setAction("Обновить", false);
        new Thread(() -> {
            try {
                PackageInstaller pi = getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(getPackageName());
                File apk = apkFile(this);
                params.setSize(apk.length());
                int id = pi.createSession(params);
                try (PackageInstaller.Session s = pi.openSession(id)) {
                    try (InputStream in = new FileInputStream(apk); OutputStream out = s.openWrite("Translator.apk", 0, apk.length())) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        s.fsync(out);
                    }
                    Intent cb = new Intent(ACTION_INSTALLED).setPackage(getPackageName());
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                    s.commit(PendingIntent.getBroadcast(this, id, cb, flags).getIntentSender());
                }
            } catch (Exception e) {
                ui.post(() -> fail("Не получилось начать установку (" + e.getMessage() + ")."));
            }
        }, "apk-install").start();
    }

    private void onInstallStatus(Intent i) {
        int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(confirm);
            }
            render();
            return;
        }
        if (st == PackageInstaller.STATUS_SUCCESS) {
            status.setText("Готово.");
            finish();
            return;
        }
        if (st == PackageInstaller.STATUS_FAILURE_ABORTED) {
            render(); // отменили в системном окне — кнопка «Обновить» остаётся
            return;
        }
        if (st == PackageInstaller.STATUS_FAILURE_CONFLICT || st == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE) {
            fail("Новая версия подписана другим ключом, поверх её не поставить. Удалите старое приложение "
                    + "и установите новое (ссылку на чат придётся вставить заново).");
            return;
        }
        String msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        fail("Установка не удалась" + (msg == null ? "." : " (" + msg + ")."));
    }

    private void fail(String s) {
        status.setText(s);
        setAction("Обновить", state == READY);
    }

    /* ---------- Вид ---------- */

    private TextView button(String s, boolean primary) {
        TextView b = new TextView(this);
        b.setText(s);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setTextColor(primary ? Color.WHITE : TEXT);
        b.setClickable(true);
        b.setFocusable(true);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(Color.argb(60, 255, 255, 255)),
                rounded(primary ? ACCENT : FIELD, 12, primary ? 0 : STROKE), null));
        return b;
    }

    private GradientDrawable rounded(int color, int radiusDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(Math.max(1, dp(1)), stroke);
        return g;
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
