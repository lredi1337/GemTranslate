package app.aitranslator.launcher;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Настройки и общее состояние запуска (ярлык ↔ служба) */
final class Prefs {
    static final String URL = "url";
    static final String OPEN_LABELS = "open_labels";
    static final String EXPAND_LABELS = "expand_labels";
    static final String ARMED_AT = "armed_at";
    static final String ARMED_UNTIL = "armed_until";
    static final String LAST_RESULT = "last_result";
    static final String SEEN = "seen";
    static final String AUTO_PERMS = "auto_perms";
    static final String ALLOW_LABELS = "allow_labels";
    /** Текущий запуск — попытка вернуться в уже открытый переводчик (без повторного открытия ссылки) */
    static final String RESUME = "resume";
    /** Когда переводчик последний раз точно был на экране и в каком приложении (Gemini или Google) */
    static final String LAST_OK_AT = "last_ok_at";
    static final String LAST_PKG = "last_pkg";
    /** Возвращаться в открытый переводчик, если с прошлого удачного запуска прошло не больше этого */
    static final long RESUME_WINDOW_MS = 12L * 60 * 60 * 1000;
    /** Сколько ждать переводчик на экране при возврате, прежде чем открыть чат заново */
    static final long RESUME_WAIT_MS = 1500;

    static final String WARMUP_LABEL = "подготовить микрофон и камеру";
    static final String DEFAULT_ALLOW = "Разрешить, Allow";

    static final String DEFAULT_OPEN = "Открыть, Open";
    static final String DEFAULT_EXPAND = "Развернуть, Во весь экран, Полноэкранный режим, Открыть в полноэкранном режиме, На весь экран, Expand, Full screen, Fullscreen, Enter full screen, Enter fullscreen, Maximize";

    /** Сколько служба ждёт кнопки после нажатия на ярлык */
    static final long ARM_WINDOW_MS = 20_000;

    static final String[] GEMINI_PACKAGES = { "com.google.android.apps.bard", "com.google.android.googlequicksearchbox" };

    private Prefs() {}

    static SharedPreferences get(Context c) {
        return c.getSharedPreferences("launcher", Context.MODE_PRIVATE);
    }

    static String url(Context c) { return chatUrl(get(c).getString(URL, "")); }

    /**
     * Ссылка на чат в том виде, который принимает приложение Gemini.
     * Если в браузере вошли в несколько аккаунтов Google, ссылка второго выглядит как gemini.google.com/u/1/app/…:
     * приложение Gemini такую не открывает, и Android отдаёт её браузеру. Номер аккаунта убираем —
     * приложение откроет чат в своём текущем аккаунте
     */
    static String chatUrl(String raw) {
        String u = raw == null ? "" : raw.trim();
        return u.replaceFirst("^(https?://gemini\\.google\\.com)/u/\\d+(?=/)", "$1");
    }

    static List<String> labels(Context c, String key, String def) {
        List<String> out = new ArrayList<>();
        for (String s : get(c).getString(key, def).split("[,;\\n]")) {
            String n = normalize(s);
            if (!n.isEmpty()) out.add(n);
        }
        return out;
    }

    static String normalize(CharSequence s) {
        if (s == null) return "";
        return s.toString().toLowerCase(Locale.ROOT).replaceAll("[\\s\\u00A0]+", " ").replaceAll("^[\\s.…:]+|[\\s.…:]+$", "");
    }

    /** Ярлык нажат: следующие 20 секунд служба ищет кнопки */
    static void arm(Context c) {
        long now = System.currentTimeMillis();
        get(c).edit().putLong(ARMED_AT, now).putLong(ARMED_UNTIL, now + ARM_WINDOW_MS).putBoolean(RESUME, false)
                .putString(LAST_RESULT, "Запущено, жду кнопки…").putString(SEEN, "").apply();
    }

    /** Возврат идёт через «Недавние»: служба сама откроет их и нажмёт карточку Gemini (ярлык ничего Gemini не посылает) */
    static final String RESUME_RECENTS = "resume_recents";
    /** Сколько переводчик пролежал без дела (мс): от последнего раза, когда служба его видела, до нажатия на иконку */
    static final String RESUME_IDLE = "resume_idle";
    /**
     * Чему научились: самый короткий простой, после которого Gemini перезагрузил переводчик,
     * и самый долгий, после которого не перезагрузил (мс; -1 — ещё не знаем)
     */
    static final String RELOAD_IDLE_MIN = "reload_idle_min";
    static final String NO_RELOAD_IDLE_MAX = "no_reload_idle_max";

    /** Запомнить, перезагрузил ли Gemini переводчик после простоя idle */
    static void noteResumeReload(Context c, long idle, boolean reloaded) {
        if (idle < 0) return;
        SharedPreferences p = get(c);
        long min = p.getLong(RELOAD_IDLE_MIN, -1), max = p.getLong(NO_RELOAD_IDLE_MAX, -1);
        if (reloaded) {
            if (min < 0 || idle < min) min = idle;
            if (max >= idle) max = idle - 1; // противоречие — верим перезагрузке
        } else {
            if (max < idle) max = idle;
            if (min >= 0 && min <= idle) min = idle + 1;
        }
        p.edit().putLong(RELOAD_IDLE_MIN, min).putLong(NO_RELOAD_IDLE_MAX, max).apply();
    }

    /** Ярлык нажат, а переводчик, вероятно, ещё открыт в фоне: служба проверит это за пару секунд */
    static void armResume(Context c) {
        long now = System.currentTimeMillis();
        long lastOk = get(c).getLong(LAST_OK_AT, 0);
        get(c).edit().putLong(ARMED_AT, now).putLong(ARMED_UNTIL, now + ARM_WINDOW_MS).putBoolean(RESUME, true).putBoolean(RESUME_RECENTS, true)
                .putLong(RESUME_IDLE, lastOk > 0 ? now - lastOk : -1)
                .putString(LAST_RESULT, "Возвращаюсь в открытый переводчик…").putString(SEEN, "").apply();
    }

    /**
     * Можно ли просто вернуть Gemini из фона: переводчик недавно был открыт во весь экран.
     * Возвращает интент ссылки на чат (тот же, что при запуске) или null — тогда открываем ссылку обычным путём
     */
    static android.content.Intent resumeIntent(Context c) {
        SharedPreferences p = get(c);
        long lastOk = p.getLong(LAST_OK_AT, 0);
        if (lastOk == 0) return skipResume(c, "переводчик ещё не открывали или прошлый возврат не вышел");
        long ago = System.currentTimeMillis() - lastOk;
        if (ago > RESUME_WINDOW_MS) return skipResume(c, "переводчик открывали " + ago / 3_600_000 + " ч назад");
        // Возвращаем ТОЙ ЖЕ ссылкой, которой переводчик открывали: задача Gemini в «Недавних» запущена именно ею,
        // и Android, видя тот же интент, просто выводит задачу на передний план, как есть.
        // Значок Gemini так не умеет: его интент с задачей не совпадает, и Gemini открывал поверх новый экран чата
        String pkg = p.getString(LAST_PKG, "");
        boolean known = false;
        for (String g : GEMINI_PACKAGES) if (g.equals(pkg)) known = true;
        if (!known) return skipResume(c, "переводчик был открыт в «" + pkg + "», а не в Gemini");
        String url = url(c);
        if (url.isEmpty()) return skipResume(c, "ссылка на чат не задана");
        android.content.Intent i = LaunchActivity.chatIntent(c, url);
        if (i == null) return skipResume(c, "ссылку не принимает ни Gemini, ни Google");
        p.edit().remove(RESUME_SKIP).apply();
        return i;
    }

    /** При возврате Gemini показал чат, а не переводчик: дальше — обычный запуск, но время считаем от нажатия на иконку */
    static void continueAsLaunch(Context c) {
        get(c).edit().putLong(ARMED_UNTIL, System.currentTimeMillis() + ARM_WINDOW_MS).putBoolean(RESUME, false)
                .putString(LAST_RESULT, "Запущено, жду кнопки…").apply();
    }

    /** Почему ярлык не стал возвращаться в открытый переводчик — служба покажет это в «Последнем запуске» */
    static final String RESUME_SKIP = "resume_skip";

    static android.content.Intent skipResume(Context c, String why) {
        get(c).edit().putString(RESUME_SKIP, why).apply();
        return null;
    }

    /** Переводчик на экране во весь экран — запомнить для следующего возврата */
    static void markTranslatorShown(Context c, CharSequence pkg) {
        get(c).edit().putLong(LAST_OK_AT, System.currentTimeMillis())
                .putString(LAST_PKG, pkg == null ? "" : pkg.toString()).apply();
    }

    /** Переводчика на экране нет (закрыли, вышли в чат) — следующий запуск откроет ссылку */
    static void forgetTranslatorShown(Context c) {
        get(c).edit().putLong(LAST_OK_AT, 0).apply();
    }

    /** Продлить ожидание: после «Развернуть» ещё нужно дождаться окна разрешений */
    static void extend(Context c, long ms, String result) {
        get(c).edit().putLong(ARMED_UNTIL, System.currentTimeMillis() + ms).putString(LAST_RESULT, result).apply();
    }

    /** Продлить ожидание, не трогая «Последний запуск»: ещё нажимаем «Разрешить» */
    static void extendAtLeast(Context c, long ms) {
        long until = System.currentTimeMillis() + ms;
        if (get(c).getLong(ARMED_UNTIL, 0) < until) get(c).edit().putLong(ARMED_UNTIL, until).apply();
    }

    static void disarm(Context c, String result) {
        get(c).edit().putLong(ARMED_UNTIL, 0).putString(LAST_RESULT, result).apply();
    }

    static final String AUTO_MANAGED = "auto_managed";
    /** Команда для компьютера — с настоящим именем пакета (в форке оно может быть другим) */
    static String adbCommand(Context c) {
        return "adb shell pm grant " + c.getPackageName() + " android.permission.WRITE_SECURE_SETTINGS";
    }

    /** Долгое нажатие на иконку → «Настройки». Создаётся из кода, чтобы работать при любом имени пакета */
    static void publishSetupShortcut(Context c) {
        try {
            android.content.pm.ShortcutManager sm = c.getSystemService(android.content.pm.ShortcutManager.class);
            if (sm == null) return;
            android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW)
                    .setClass(c, SetupActivity.class);
            android.content.pm.ShortcutInfo info = new android.content.pm.ShortcutInfo.Builder(c, "setup")
                    .setShortLabel(c.getString(R.string.shortcut_setup))
                    .setIcon(android.graphics.drawable.Icon.createWithResource(c, R.mipmap.ic_launcher))
                    .setIntent(intent)
                    .build();
            sm.setDynamicShortcuts(java.util.Collections.singletonList(info));
        } catch (RuntimeException ignored) {}
    }

    /** Выдано ли через ADB разрешение менять системные настройки (включать/выключать свою службу) */
    static boolean canToggleService(Context c) {
        return c.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /** Включить свою службу «Специальных возможностей» (только с разрешением из ADB) */
    static boolean enableService(Context c) {
        if (!canToggleService(c)) return false;
        try {
            android.content.ContentResolver cr = c.getContentResolver();
            String me = new ComponentName(c, AutoClickService.class).flattenToString();
            String list = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (list == null || list.isEmpty()) list = me;
            else if (!serviceEnabled(c)) list = list + ":" + me;
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, list);
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Выключить свою службу (только с разрешением из ADB) — например, если запуск отменили до её подключения */
    static void disableService(Context c) {
        if (!canToggleService(c)) return;
        try {
            android.content.ContentResolver cr = c.getContentResolver();
            String list = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(list)) return;
            ComponentName me = new ComponentName(c, AutoClickService.class);
            List<String> keep = new ArrayList<>();
            for (String s : list.split(":")) if (!me.equals(ComponentName.unflattenFromString(s))) keep.add(s);
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, TextUtils.join(":", keep));
        } catch (RuntimeException ignored) {}
    }

    static boolean serviceEnabled(Context c) {
        String enabled = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) return false;
        ComponentName me = new ComponentName(c, AutoClickService.class);
        for (String s : enabled.split(":")) {
            ComponentName cn = ComponentName.unflattenFromString(s);
            if (me.equals(cn)) return true;
        }
        return false;
    }
}
