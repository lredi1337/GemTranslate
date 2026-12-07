package app.aitranslator.launcher;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

/** Нажатие на иконку: открыть чат с переводчиком в Gemini; кнопки «Открыть» и «Развернуть» нажмёт служба */
public class LaunchActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Prefs.publishSetupShortcut(this);
        String url = Prefs.url(this);
        if (url.isEmpty()) {
            startActivity(new Intent(this, SetupActivity.class));
            finish();
            return;
        }
        // Пока ждём службу, окно ярлыка (прозрачное) не должно забирать касания — телефон остаётся «живым»
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        // Разрешение из ADB есть: служба включается только на время запуска и потом выключается сама
        if (Prefs.canToggleService(this)) {
            boolean wasOn = Prefs.serviceEnabled(this);
            Prefs.get(this).edit().putBoolean(Prefs.AUTO_MANAGED, !wasOn || Prefs.get(this).getBoolean(Prefs.AUTO_MANAGED, false)).apply();
            if (!wasOn) Prefs.enableService(this);
            waitForServiceThenOpen(url, System.currentTimeMillis());
            return;
        }
        launchNow(url);
    }

    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean cancelled;

    /**
     * Служба подключается не мгновенно — ждём её недолго (до 0,8 с), чтобы заставка закрыла чат с первого кадра.
     * Не успела — открываем Gemini всё равно: служба покажет заставку, как только подключится
     */
    private void waitForServiceThenOpen(String url, long startedAt) {
        if (cancelled) return;
        if (AutoClickService.instance != null || System.currentTimeMillis() - startedAt > 800) {
            launchNow(url);
            return;
        }
        handler.postDelayed(() -> waitForServiceThenOpen(url, startedAt), 50);
    }

    /** «Назад», пока ждём службу, — отменить запуск */
    @Override
    public void onBackPressed() {
        cancelled = true;
        handler.removeCallbacksAndMessages(null);
        AutoClickService svc = AutoClickService.instance;
        if (svc != null) {
            svc.cancelLaunch("Запуск отменён");
        } else {
            Prefs.disarm(this, "Запуск отменён");
            if (Prefs.get(this).getBoolean(Prefs.AUTO_MANAGED, false)) Prefs.disableService(this);
        }
        finish();
        overridePendingTransition(0, 0);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void launchNow(String url) {
        // Переводчик, вероятно, ещё открыт в фоне — просто возвращаем Gemini, как нажатием на его значок:
        // без перезагрузки чата и без повторных «Разрешить». Служба проверит, что переводчик на экране,
        // и если нет (Android выгрузил Gemini, открыт другой чат) — сама откроет ссылку обычным путём
        android.content.Intent resume = Prefs.serviceEnabled(this) ? Prefs.resumeIntent(this)
                : Prefs.skipResume(this, "служба нажатий выключена");
        if (resume != null) {
            Prefs.armResume(this);
            // Заставка сразу: если Gemini вместо переводчика покажет чат, его не будет видно
            AutoClickService svc = AutoClickService.instance;
            if (svc != null) {
                svc.showSplash();
                // Служба откроет «Недавние» и нажмёт карточку Gemini — переводчик выйдет как был, без перезагрузки
                svc.resumeViaRecents();
                finish();
                overridePendingTransition(0, 0);
                return;
            }
            try {
                startActivity(resume);
                finish();
                overridePendingTransition(0, 0);
                return;
            } catch (RuntimeException e) {
                // не вышло — открываем ссылку как обычно
            }
        }
        if (Prefs.serviceEnabled(this)) {
            Prefs.arm(this);
            // Заставка закрывает чат Gemini, пока служба нажимает кнопки, — видна только «загрузка»
            AutoClickService svc = AutoClickService.instance;
            if (svc != null) svc.showSplash();
        } else {
            Toast.makeText(this, "Автонажатие выключено — включите в настройках (долгое нажатие на иконку)", Toast.LENGTH_LONG).show();
        }
        if (!openChatHere(url) && !openChat(this, url)) {
            Toast.makeText(this, "Не удалось открыть ссылку — проверьте её в настройках", Toast.LENGTH_LONG).show();
            startActivity(new Intent(this, SetupActivity.class));
        }
        finish();
        overridePendingTransition(0, 0);
    }

    /**
     * Открыть чат в задаче ярлыка (без FLAG_ACTIVITY_NEW_TASK): тогда следующее нажатие на иконку ярлыка
     * Android обработает как обычно — выведет эту задачу с переводчиком на экран, не запуская ярлык и не трогая Gemini.
     * Если Gemini всё равно уйдёт в свою задачу — ничего не теряем, всё работает как раньше
     */
    private boolean openChatHere(String url) {
        Intent intent = chatIntent(this, url);
        if (intent == null) return false;
        intent.removeFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Интент ссылки на чат для того приложения, что первым её примет (Gemini, затем Google); null — ни одно */
    static Intent chatIntent(Context c, String url) {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(Prefs.chatUrl(url))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        for (String pkg : Prefs.GEMINI_PACKAGES) {
            intent.setPackage(pkg);
            if (intent.resolveActivity(c.getPackageManager()) != null) return intent;
        }
        return null;
    }

    /** Открыть ссылку в приложении Gemini, а если его нет — чем откроется */
    static boolean openChat(Context c, String url) {
        // Сначала приложение Gemini, затем Google (на части телефонов Gemini живёт внутри него), и только потом — что выберет система
        Intent intent = chatIntent(c, url);
        if (intent != null) {
            try {
                c.startActivity(intent);
                return true;
            } catch (ActivityNotFoundException ignored) {
                // не приняло — ниже отдадим системе
            }
        }
        intent = new Intent(Intent.ACTION_VIEW, Uri.parse(Prefs.chatUrl(url))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            c.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException e) {
            return false;
        }
    }
}
