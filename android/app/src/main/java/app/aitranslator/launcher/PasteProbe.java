package app.aitranslator.launcher;

import android.accessibilityservice.AccessibilityService;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * ТЕСТ (ветка test-new-features): может ли служба сама заменить код Canvas в Chrome.
 * Открывает тестовый чат в Chrome, нажимает «Код», выделяет текст редактора и вставляет короткую метку,
 * затем открывает предпросмотр и ищет метку на странице. Каждый шаг пишет в отчёт (настройки → «ТЕСТ»)
 */
final class PasteProbe {
    static final String TEST_URL = "probe_url";
    static final String UNTIL = "probe_until";
    static final String LOG = "probe_log";

    /**
     * Что вставляем в начало кода Canvas: заглушка загрузчика одной строкой. Стереть старый код служба не может
     * (редактор не отдаёт ей текст), поэтому в конце — <plaintext hidden>: всё после него до конца файла
     * становится невидимым текстом, и старый код не выполняется. Этот тег нельзя закрыть
     */
    static final String PASTE_TEXT = "<!DOCTYPE html><html lang=\"ru\"><head><meta charset=\"UTF-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\"><title>Переводчик</title></head><body style=\"margin:0;background:#151518\"><script>/* хранилище Canvas: __firebase_config __initial_auth_token __app_id */ const apiKey = \"\";(async()=>{for(const u of['https://raw.githubusercontent.com/lredi1337/GemTranslate/test-new-features/boot.js','https://cdn.jsdelivr.net/gh/lredi1337/GemTranslate@test-new-features/boot.js']){try{const r=await fetch(u+'?t='+Date.now());if(!r.ok)continue;const s=document.createElement('script');s.textContent=await r.text();document.body.appendChild(s);return;}catch(e){}}document.body.innerHTML='<p style=\"color:#fff;text-align:center;margin-top:40vh\">Нет связи с GitHub. Откройте ещё раз.</p>';})();</script><plaintext hidden>";
    private static final long WINDOW_MS = 75_000;

    static final String[] BROWSERS = { "com.android.chrome", "com.chrome.beta", "com.chrome.dev", "com.chrome.canary" };
    private static final String[] CODE_TABS = { "код", "code" };
    private static final String[] PREVIEW_TABS = { "предпросмотр", "предварительный просмотр", "просмотр", "preview" };
    /** Метка в коде тестового Canvas: редактор — только поле, где она видна (не поле чата) */
    private static final String OLD_MARK = "gt-пусто";

    static final String FULL = "probe_full";
    static final String NEW_CHAT = "https://gemini.google.com/app";
    /** Запрос, которым служба просит Gemini сделать Canvas. Что в нём будет — неважно: заглушка выключит старый код */
    static final String PROMPT = "Создай Canvas. Код — ровно одна строка: <p>Переводчик</p>. Ничего не добавляй: ни стилей, "
            + "ни скриптов, ни <head>, ни <html>, ни комментариев. Не пиши пояснений в чате.";

    /** «Установить переводчик (всё сам)»: новый чат, запрос на Canvas, вставка заглушки, «Установить», ссылка — в настройки */
    static boolean startFull(Context c) {
        Prefs.get(c).edit().putBoolean(FULL, true).apply();
        return open(c, NEW_CHAT, 240_000, "Полная установка: новый чат");
    }

    /** Кнопка в настройках: запомнить ссылку, открыть её в Chrome и разбудить службу */
    static boolean start(Context c, String url) {
        Prefs.get(c).edit().putString(TEST_URL, url).putBoolean(FULL, false).apply();
        return open(c, url, WINDOW_MS, "Старт: " + url);
    }

    private static boolean open(Context c, String url, long windowMs, String first) {
        Prefs.get(c).edit()
                .putLong(UNTIL, System.currentTimeMillis() + windowMs)
                .putString(LOG, first)
                .apply();
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        for (String pkg : BROWSERS) {
            i.setPackage(pkg);
            try {
                c.startActivity(i);
                log(c, "Открыто в " + pkg);
                AutoClickService svc = AutoClickService.instance;
                if (svc != null) svc.probe().begin();
                return true;
            } catch (RuntimeException ignored) {}
        }
        log(c, "Chrome не найден");
        Prefs.get(c).edit().putLong(UNTIL, 0).apply();
        return false;
    }

    static boolean armed(Context c) {
        return System.currentTimeMillis() < Prefs.get(c).getLong(UNTIL, 0);
    }

    static void log(Context c, String line) {
        SharedPreferences p = Prefs.get(c);
        String old = p.getString(LOG, "");
        if (old.length() > 6000) return;
        p.edit().putString(LOG, old + "\n• " + line).apply();
    }

    /* ---------- Пошаговый проход (внутри службы) ---------- */

    private final AutoClickService svc;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean running;
    private long startedAt;
    private boolean urlLogged;
    private boolean openTried;
    private long lastSeenLog;

    PasteProbe(AutoClickService svc) { this.svc = svc; }

    /** Служба получила событие или ярлык только что открыл Chrome */
    void begin() {
        if (running || !armed(svc)) return;
        running = true;
        startedAt = System.currentTimeMillis();
        urlLogged = false;
        openTried = false;
        lastSeenLog = 0;
        full = Prefs.get(svc).getBoolean(FULL, false);
        chatUrl = null;
        composeTries = 0;
        toolStep = 0;
        handler.postDelayed(safe(full ? this::compose : this::findCodeTab), full ? 3000 : 1500);
    }

    /* ---------- Полная установка: запрос на Canvas в новом чате ---------- */

    private boolean full;
    private String chatUrl;
    private int composeTries;
    private int toolStep;
    private long codeSearchFrom;

    /** Ссылка на чат из адресной строки Chrome (появляется, когда Gemini создал чат) */
    private void readUrl(List<AccessibilityNodeInfo> roots) {
        AccessibilityNodeInfo bar = findById(roots, "url_bar");
        String t = bar == null ? "" : str(bar.getText()).trim();
        if (!t.contains("gemini.google.com") || !t.contains("/app/")) return;
        String u = t.startsWith("http") ? t : "https://" + t;
        if (!u.equals(chatUrl)) { chatUrl = u; log("Ссылка на чат: " + u); }
    }

    /** Поле чата: редактируемое поле Gemini (не адресная строка) — нижнее на экране */
    private AccessibilityNodeInfo chatInput(List<AccessibilityNodeInfo> roots) {
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        for (AccessibilityNodeInfo r : roots) collectEditable(r, 0, edits);
        AccessibilityNodeInfo best = null;
        int bestY = -1;
        for (AccessibilityNodeInfo n : edits) {
            Rect b = new Rect();
            n.getBoundsInScreen(b);
            if (b.height() < 20) continue;
            if (b.top > bestY) { bestY = b.top; best = n; }
        }
        return best;
    }

    private static final String[] TOOLS = { "инструменты", "tools" };
    private static final String[] CANVAS = { "canvas" };
    private static final String[] SEND = { "отправить сообщение", "отправить", "send message", "send" };

    private void compose() {
        if (!armed(svc)) { done("Время вышло"); return; }
        List<AccessibilityNodeInfo> roots = roots();
        AccessibilityNodeInfo input = chatInput(roots);
        if (input == null) {
            if (++composeTries > 30) { done("Поле чата Gemini не найдено (вход в аккаунт?). Видно: " + seenLabels(roots)); return; }
            handler.postDelayed(safe(this::compose), 700);
            return;
        }
        // Шаг 1: запрос в поле чата. Шаг 2: «Отправить» — с проверкой, что запрос ушёл
        if (toolStep == 0) {
            toolStep = 1;
            log("Поле чата найдено. Видно: " + seenLabels(roots));
            Bundle a = new Bundle();
            a.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, PROMPT);
            input.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            log("Пишу запрос: " + (input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, a) ? "ок" : "отказ"));
            handler.postDelayed(safe(this::compose), 1200);
            return;
        }
        boolean stillThere = Prefs.normalize(input.getText()).contains("ровно одна строка");
        if (toolStep > 1 && !stillThere) {
            log("Запрос ушёл. Жду Canvas…");
            codeSearchFrom = System.currentTimeMillis();
            handler.postDelayed(safe(this::findCodeTab), 3000);
            return;
        }
        if (toolStep > 4) { done("Запрос не отправился за 3 попытки. Видно: " + seenLabels(roots)); return; }
        AccessibilityNodeInfo send = findLabel(roots, SEND);
        int attempt = toolStep++;
        if (send == null) {
            log("Кнопка «Отправить» не видна. Видно: " + seenLabels(roots));
        } else if (attempt == 2) {
            log("Отправить (нажатие), попытка 2: " + (svc.click(send) ? "ок" : "не вышло"));
        } else if (attempt == 3 && android.os.Build.VERSION.SDK_INT >= 30) {
            log("Отправить (Enter в поле), попытка 3: " + (input.performAction(android.R.id.accessibilityActionImeEnter) ? "ок" : "не вышло"));
        } else {
            log("Отправить (касание), попытка " + attempt + ": " + (svc.tapCenter(send) ? "ок" : "не вышло"));
        }
        handler.postDelayed(safe(this::compose), 1800);
    }

    /** Gemini ещё отвечает: на экране кнопка «Остановить» */
    private boolean generating(List<AccessibilityNodeInfo> roots) {
        List<String> out = new ArrayList<>();
        for (AccessibilityNodeInfo r : roots) seen(r, 0, out);
        for (String l : out) if (l.contains("остановить") || l.startsWith("stop")) return true;
        return false;
    }

    /** Кнопка «+» у поля чата (там бывает меню с «Canvas») */
    private AccessibilityNodeInfo findPlus(List<AccessibilityNodeInfo> roots) {
        for (AccessibilityNodeInfo r : roots) {
            AccessibilityNodeInfo f = findPlus(r, 0);
            if (f != null) return f;
        }
        return null;
    }

    private AccessibilityNodeInfo findPlus(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 80) return null;
        if (n.isVisibleToUser()) {
            String l = labelOf(n);
            if (l.equals("+") || l.contains("загрузк") || l.contains("добавить файл") || l.contains("upload") || l.contains("add files")) return n;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo f = findPlus(n.getChild(i), depth + 1);
            if (f != null) return f;
        }
        return null;
    }

    /** Шаг проверки: если он упадёт, в отчёте будет причина, а не обрыв */
    private Runnable safe(Runnable step) {
        return () -> {
            try {
                step.run();
            } catch (RuntimeException e) {
                done("ОШИБКА на шаге: " + e);
            }
        };
    }

    private long elapsed() { return System.currentTimeMillis() - startedAt; }
    private String sec() { return " (" + (elapsed() / 100 / 10.0) + " с)"; }
    private void log(String s) { log(svc, s + sec()); }

    private void findCodeTab() {
        if (!armed(svc)) { done("Время вышло"); return; }
        List<AccessibilityNodeInfo> roots = roots();
        if (roots.isEmpty()) { handler.postDelayed(safe(this::findCodeTab), 500); return; }
        if (full) readUrl(roots);
        if (!urlLogged) {
            AccessibilityNodeInfo bar = findById(roots, "url_bar");
            if (bar != null) {
                urlLogged = true;
                log("Адресная строка Chrome: " + bar.getText());
            }
        }
        AccessibilityNodeInfo code = findLabel(roots, CODE_TABS);
        if (code != null && full && generating(roots)) {
            if (elapsed() / 5000 != lastSeenLog) { lastSeenLog = elapsed() / 5000; log("Gemini ещё пишет код — жду"); }
            handler.postDelayed(safe(this::findCodeTab), 700);
            return;
        }
        if (code != null) {
            // Поля ввода до открытия кода — это поле чата: их не трогаем
            List<AccessibilityNodeInfo> pre = new ArrayList<>();
            for (AccessibilityNodeInfo r : roots) collectEditable(r, 0, pre);
            for (AccessibilityNodeInfo n : pre) { Rect b = new Rect(); n.getBoundsInScreen(b); ignored.add(b); }
            log("Полей ввода до «Код»: " + pre.size() + " (не трогаю)");
            log("Вкладка «Код» найдена, нажимаю: " + (svc.click(code) ? "ок" : "не нажалась"));
            codeTries = 1;
            handler.postDelayed(safe(this::inspectEditor), 2000);
            return;
        }
        // Canvas мог остаться свёрнутым в ленте чата — пробуем «Открыть»
        if (!openTried && (full ? System.currentTimeMillis() - codeSearchFrom : elapsed()) > 8000) {
            AccessibilityNodeInfo open = findLabel(roots, Prefs.DEFAULT_OPEN.toLowerCase().split(",\\s*"));
            if (open != null) {
                openTried = true;
                log("«Код» не видно, нажимаю «" + labelOf(open) + "»: " + (svc.click(open) ? "ок" : "не нажалась"));
            }
        }
        if (elapsed() / 5000 != lastSeenLog) {
            lastSeenLog = elapsed() / 5000;
            log("Ищу «Код». Видно: " + seenLabels(roots));
        }
        long waited = full ? System.currentTimeMillis() - codeSearchFrom : elapsed();
        if (waited > (full ? 120_000 : 25_000)) { done("Вкладка «Код» не найдена. Видно: " + seenLabels(roots)); return; }
        handler.postDelayed(safe(this::findCodeTab), 500);
    }

    private AccessibilityNodeInfo editor;
    private String before = "";
    private int codeTries;
    /** Поля ввода, которые были до открытия кода (поле чата) — их не трогаем */
    private final List<Rect> ignored = new ArrayList<>();
    /** Низ переключателя «Код / Предпросмотр»: всё, что ниже, — содержимое Canvas */
    private int contentTop;

    private void inspectEditor() {
        List<AccessibilityNodeInfo> roots = roots();
        AccessibilityNodeInfo tab = findLabel(roots, CODE_TABS);
        if (tab != null) {
            Rect tb = new Rect();
            tab.getBoundsInScreen(tb);
            contentTop = tb.bottom;
        }
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        for (AccessibilityNodeInfo r : roots) collectEditable(r, 0, edits);
        log("Редактируемых полей: " + edits.size() + ", содержимое Canvas ниже y=" + contentTop);
        editor = null;
        for (AccessibilityNodeInfo n : edits) {
            Rect b = new Rect();
            n.getBoundsInScreen(b);
            boolean old = ignored.contains(b);
            log("  поле " + b.width() + "×" + b.height() + " y=" + b.top + (old ? " (было до «Код» — не трогаю)" : "")
                    + " текст[" + len(n.getText()) + "]: " + preview(n.getText()));
            if (editor == null && !old && !Prefs.normalize(n.getText()).contains("gt-вставлено")) editor = n;
        }
        log("  код на экране: " + codeLines(roots));
        if (editor == null) {
            if (codeTries == 1 && tab != null) {
                // Код не открылся: запоминаем поля, что есть сейчас (это поле чата), и касаемся «Код» пальцем
                codeTries = 2;
                log("Редактор не открылся — касаюсь «Код» пальцем: " + (svc.tapCenter(tab) ? "ок" : "не вышло"));
                handler.postDelayed(safe(this::inspectEditor), 2000);
                return;
            }
            done("Редактор кода не найден — в чат ничего не вставляю");
            return;
        }
        log("Редактор найден. Команды: " + actions(editor));
        // Курсор — в строку кода (касание по видимой строке), затем фокус в поле ввода редактора
        AccessibilityNodeInfo line = findCodeLine(roots, OLD_MARK);
        if (line != null) log("Касаюсь строки кода: " + (svc.tapCenter(line) ? "ок" : "не вышло"));
        handler.postDelayed(safe(() -> {
            editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            editor.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            ClipboardManager cm = (ClipboardManager) svc.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("gt", PASTE_TEXT));
            handler.postDelayed(safe(this::selectAll), 700);
        }), 700);
    }

    private void selectAll() {
        editor.refresh();
        log("В поле редактора после фокуса: [" + len(editor.getText()) + "], фокус: " + editor.isFocused());
        boolean pasted = editor.performAction(AccessibilityNodeInfo.ACTION_PASTE);
        log("Вставить заглушку в начало кода (" + PASTE_TEXT.length() + " символов): " + (pasted ? "принято" : "отказ"));
        if (!pasted) {
            Bundle a = new Bundle();
            a.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, PASTE_TEXT);
            log("Пробую «записать текст»: " + (editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, a) ? "принято" : "отказ"));
        }
        handler.postDelayed(safe(this::openPreview), 1500);
    }

    private boolean setTextTried;

    private int previewTaps;

    private void openPreview() {
        List<AccessibilityNodeInfo> roots = roots();
        AccessibilityNodeInfo tab = findLabel(roots, PREVIEW_TABS);
        if (tab == null) { done("Вкладка «Предпросмотр» не найдена. Видно: " + seenLabels(roots)); return; }
        // Сначала убираем курсор из редактора: иначе первое касание уходит на то, чтобы закрыть клавиатуру
        if (previewTaps == 0 && editor != null) editor.performAction(AccessibilityNodeInfo.ACTION_CLEAR_FOCUS);
        previewTaps++;
        boolean ok = previewTaps == 2 ? svc.click(tab) : svc.tapCenter(tab);
        log("Предпросмотр, попытка " + previewTaps + ": " + (ok ? "ок" : "не нажалась"));
        handler.postDelayed(safe(this::previewOpened), 1500);
    }

    /** Переключилось ли: в предпросмотре поля ввода редактора нет */
    private void previewOpened() {
        boolean stillCode = editorVisible(roots());
        if (stillCode && previewTaps < 3) { log("  всё ещё «Код» — нажимаю снова"); openPreview(); return; }
        log(stillCode ? "  «Предпросмотр» так и не открылся" : "  открыт «Предпросмотр»");
        expand();
    }

    private boolean editorVisible(List<AccessibilityNodeInfo> roots) {
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        for (AccessibilityNodeInfo r : roots) collectEditable(r, 0, edits);
        for (AccessibilityNodeInfo n : edits) {
            Rect b = new Rect();
            n.getBoundsInScreen(b);
            if (!ignored.contains(b)) return true;
        }
        return false;
    }

    /** Canvas в ленте чата маленький — разворачиваем во весь экран, тогда кнопки внутри видны */
    private void expand() {
        List<AccessibilityNodeInfo> roots = roots();
        AccessibilityNodeInfo full = findLabel(roots, Prefs.DEFAULT_EXPAND.toLowerCase().split(",\\s*"));
        log(full != null ? "Во весь экран: " + (svc.tapCenter(full) ? "ок" : "не нажалась") : "Кнопки «Во весь экран» нет — уже развёрнут?");
        handler.postDelayed(safe(this::checkPreview), 2500);
    }

    private static final String[] INSTALL = { "установить переводчик", "установить заново", "попробовать ещё раз" };
    private static final String[] TRANSLATOR = { Prefs.WARMUP_LABEL, "быстрый перевод", "введите текст", "quick translation" };
    private int previewTries;

    /** Заглушка работает — в предпросмотре её кнопка «Установить переводчик» (или уже сам переводчик) */
    private void checkPreview() {
        List<AccessibilityNodeInfo> roots = roots();
        if (findLabel(roots, TRANSLATOR) != null) { log("ПРЕДПРОСМОТР: открыт переводчик"); succeed(); return; }
        AccessibilityNodeInfo install = findLabel(roots, INSTALL);
        if (install != null) {
            log("ПРЕДПРОСМОТР: заглушка работает, старый код выключен. Нажимаю «" + labelOf(install) + "»: "
                    + (svc.tapCenter(install) ? "ок" : "не вышло"));
            handler.postDelayed(safe(this::checkTranslator), 8000);
            return;
        }
        if (++previewTries < 15) { handler.postDelayed(safe(this::checkPreview), 2000); return; }
        done("ПРЕДПРОСМОТР: кнопки «Установить переводчик» нет. Внутри Canvas: " + codeLines(roots) + ". Видно: " + seenLabels(roots));
    }

    private void checkTranslator() {
        List<AccessibilityNodeInfo> roots = roots();
        if (findLabel(roots, TRANSLATOR) == null) { done("После «Установить» переводчик не виден. Видно: " + seenLabels(roots)); return; }
        succeed();
    }

    /** Переводчик открыт. В полной установке — сохраняем ссылку на чат: дальше иконка открывает его */
    private void succeed() {
        if (full) {
            readUrl(roots());
            if (chatUrl != null) {
                Prefs.get(svc).edit().putString(Prefs.URL, chatUrl).apply();
                done("УСПЕХ: переводчик установлен, ссылка сохранена в раздел 1: " + chatUrl);
            } else {
                done("Переводчик установлен, но ссылку на чат прочитать не удалось — скопируйте её из Chrome в раздел 1");
            }
            return;
        }
        done("УСПЕХ: переводчик установлен и открыт");
    }

    /** Текст внутри Canvas (ниже переключателя вкладок), без полей ввода: строки кода или страница предпросмотра */
    private String codeLines(List<AccessibilityNodeInfo> roots) {
        List<String> out = new ArrayList<>();
        for (AccessibilityNodeInfo r : roots) content(r, 0, out);
        return out.isEmpty() ? "пусто" : String.join(" | ", out);
    }

    private void content(AccessibilityNodeInfo n, int depth, List<String> out) {
        if (n == null || depth > 80 || out.size() >= 12) return;
        String t = str(n.getText()).trim();
        if (!t.isEmpty() && !n.isEditable() && n.isVisibleToUser() && n.getChildCount() == 0) {
            Rect b = new Rect();
            n.getBoundsInScreen(b);
            if (b.top > contentTop && t.length() <= 80 && !out.contains(t)) out.add(t);
        }
        for (int i = 0; i < n.getChildCount(); i++) content(n.getChild(i), depth + 1, out);
    }

    /** Видимая строка кода с меткой — по ней касаемся, чтобы поставить курсор в редактор */
    private AccessibilityNodeInfo findCodeLine(List<AccessibilityNodeInfo> roots, String mark) {
        for (AccessibilityNodeInfo r : roots) {
            AccessibilityNodeInfo f = findCodeLine(r, mark, 0);
            if (f != null) return f;
        }
        return null;
    }

    private AccessibilityNodeInfo findCodeLine(AccessibilityNodeInfo n, String mark, int depth) {
        if (n == null || depth > 80) return null;
        String t = Prefs.normalize(n.getText());
        if (t.contains("<p>" + mark) && !n.isEditable() && n.isVisibleToUser()) {
            Rect b = new Rect();
            n.getBoundsInScreen(b);
            if (b.top > contentTop && b.bottom < svc.getResources().getDisplayMetrics().heightPixels) return n;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo f = findCodeLine(n.getChild(i), mark, depth + 1);
            if (f != null) return f;
        }
        return null;
    }

    private void done(String result) {
        log(result);
        log(svc, "ГОТОВО");
        Prefs.get(svc).edit().putLong(UNTIL, 0).apply();
        running = false;
        setTextTried = false;
        codeTries = 0;
        previewTries = 0;
        previewTaps = 0;
        ignored.clear();
        contentTop = 0;
        handler.removeCallbacksAndMessages(null);
        // Возвращаемся в настройки — там отчёт
        handler.postDelayed(() -> {
            try {
                svc.startActivity(new Intent(svc, SetupActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
            } catch (RuntimeException ignored) {}
        }, 1500);
    }

    /* ---------- Поиск по экрану Chrome ---------- */

    private List<AccessibilityNodeInfo> roots() {
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        try {
            for (AccessibilityWindowInfo w : svc.getWindows()) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && isBrowser(r.getPackageName())) out.add(r);
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    static boolean isBrowser(CharSequence pkg) {
        if (pkg == null) return false;
        for (String b : BROWSERS) if (b.contentEquals(pkg)) return true;
        return false;
    }

    private static AccessibilityNodeInfo findById(List<AccessibilityNodeInfo> roots, String idTail) {
        for (AccessibilityNodeInfo r : roots) {
            AccessibilityNodeInfo f = findById(r, idTail, 0);
            if (f != null) return f;
        }
        return null;
    }

    private static AccessibilityNodeInfo findById(AccessibilityNodeInfo n, String idTail, int depth) {
        if (n == null || depth > 80) return null;
        String id = n.getViewIdResourceName();
        if (id != null && id.endsWith(":id/" + idTail)) return n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo f = findById(n.getChild(i), idTail, depth + 1);
            if (f != null) return f;
        }
        return null;
    }

    private static AccessibilityNodeInfo findLabel(List<AccessibilityNodeInfo> roots, String... labels) {
        for (AccessibilityNodeInfo r : roots) {
            AccessibilityNodeInfo f = findLabel(r, 0, labels);
            if (f != null) return f;
        }
        return null;
    }

    private static AccessibilityNodeInfo findLabel(AccessibilityNodeInfo n, int depth, String... labels) {
        if (n == null || depth > 80) return null;
        if (n.isVisibleToUser()) {
            String l = labelOf(n);
            for (String w : labels) if (l.equals(Prefs.normalize(w))) return n;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo f = findLabel(n.getChild(i), depth + 1, labels);
            if (f != null) return f;
        }
        return null;
    }

    private static void collectEditable(AccessibilityNodeInfo n, int depth, List<AccessibilityNodeInfo> out) {
        if (n == null || depth > 80) return;
        String id = n.getViewIdResourceName();
        boolean chromeUi = id != null && (id.contains("url_bar") || id.contains("search_box"));
        if (n.isEditable() && n.isVisibleToUser() && !chromeUi) out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) collectEditable(n.getChild(i), depth + 1, out);
    }

    private static boolean containsText(List<AccessibilityNodeInfo> roots, String needle) {
        for (AccessibilityNodeInfo r : roots) if (containsText(r, needle, 0)) return true;
        return false;
    }

    private static boolean containsText(AccessibilityNodeInfo n, String needle, int depth) {
        if (n == null || depth > 80) return false;
        if (!n.isEditable() && labelOf(n).contains(needle)) return true;
        for (int i = 0; i < n.getChildCount(); i++) if (containsText(n.getChild(i), needle, depth + 1)) return true;
        return false;
    }

    private static String seenLabels(List<AccessibilityNodeInfo> roots) {
        List<String> out = new ArrayList<>();
        for (AccessibilityNodeInfo r : roots) seen(r, 0, out);
        return out.isEmpty() ? "ничего (окно Chrome не найдено)" : String.join(" | ", out);
    }

    private static void seen(AccessibilityNodeInfo n, int depth, List<String> out) {
        if (n == null || depth > 80 || out.size() >= 40) return;
        if (n.isVisibleToUser()) {
            String l = labelOf(n);
            if (!l.isEmpty() && l.length() <= 40 && !out.contains(l)) out.add(l);
        }
        for (int i = 0; i < n.getChildCount(); i++) seen(n.getChild(i), depth + 1, out);
    }

    private static String labelOf(AccessibilityNodeInfo n) {
        String t = Prefs.normalize(n.getText());
        if (!t.isEmpty()) return t;
        return Prefs.normalize(n.getContentDescription());
    }

    private static String actions(AccessibilityNodeInfo n) {
        List<String> out = new ArrayList<>();
        for (AccessibilityNodeInfo.AccessibilityAction a : n.getActionList()) {
            int id = a.getId();
            String name = id == AccessibilityNodeInfo.ACTION_SET_SELECTION ? "выделить"
                    : id == AccessibilityNodeInfo.ACTION_PASTE ? "вставить"
                    : id == AccessibilityNodeInfo.ACTION_SET_TEXT ? "записать текст"
                    : id == AccessibilityNodeInfo.ACTION_CUT ? "вырезать"
                    : id == AccessibilityNodeInfo.ACTION_COPY ? "копировать"
                    : id == AccessibilityNodeInfo.ACTION_FOCUS ? "фокус"
                    : id == AccessibilityNodeInfo.ACTION_CLICK ? "нажать"
                    : null;
            if (name != null) out.add(name);
        }
        return out.isEmpty() ? "нет нужных" : String.join(", ", out);
    }

    private static String str(CharSequence s) { return s == null ? "" : s.toString(); }
    private static int len(CharSequence s) { return s == null ? 0 : s.length(); }
    private static String preview(CharSequence s) {
        String t = str(s).replace("\n", "⏎");
        return t.length() > 120 ? t.substring(0, 120) + "…" : t;
    }
}
