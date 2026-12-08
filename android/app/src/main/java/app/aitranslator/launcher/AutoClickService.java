package app.aitranslator.launcher;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.SharedPreferences;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * После нажатия на ярлык (и только в течение 20 секунд) ищет в Gemini кнопку «Открыть» у Canvas,
 * нажимает её, затем «Развернуть». Видит только приложение Gemini (см. res/xml/auto_click.xml).
 */
public class AutoClickService extends AccessibilityService {
    /** Пауза после нажатия, прежде чем искать следующую кнопку (было 0,7 с — «Развернуть» ждала лишнее) */
    private static final long MIN_GAP_AFTER_CLICK_MS = 400;
    /** Если «Открыть» не видно столько времени, Canvas, вероятно, уже открыт — можно сразу «Развернуть» */
    private static final long EXPAND_WITHOUT_OPEN_AFTER_MS = 6000;
    private static final int MAX_DEPTH = 60;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean scanPosted;
    private long session;          // момент запуска ярлыка, к которому относится текущее состояние
    private boolean openClicked;
    private boolean expanded;
    private long warmupAt;          // когда нажали скрытую кнопку «Подготовить микрофон и камеру»
    private long expandedAt;
    private int warmTaps;
    private int warmTapsSinceAllow; // касаний полоски после последнего «Разрешить»
    private long lastDialogAt;
    private long askingSince;       // переводчик сообщил «Запрашиваю…» — ждём окно
    private boolean geminiSeen;     // Gemini уже был на экране в этом запуске
    private long lastGeminiAt;
    private boolean splashLiftedForAllow;
    private int allowTaps;
    private long lastAllowTapAt;
    private String warmupMethod = "";
    private String expandResult = "";
    private String openedLabel = "";
    private long lastClickAt;
    private final Set<String> seen = new LinkedHashSet<>();

    /* ---------- Хронология запуска: по ней видно, какой шаг занимает время ---------- */
    private final List<String> steps = new ArrayList<>();
    private long stepsArmedAt;
    private boolean warmWasVisible;   // скрытая полоска переводчика была на экране при прошлой проверке
    private boolean dialogWasVisible; // окно «Требуется разрешение» было на экране при прошлой проверке
    private String lastWarmState = "";
    /** Запуск (ARMED_AT), в котором заставку уже убрали до конца проверки — больше её не показываем */
    private long revealedFor;

    /** Отметить шаг: «название 2,7» — секунды от нажатия на иконку */
    private void step(String what) {
        stepAt(what, System.currentTimeMillis());
    }

    /** Шаг с известным моментом (часы телефона) — встаёт в хронологию на своё место */
    private void stepAt(String what, long at) {
        if (steps.size() >= 26 || stepsArmedAt <= 0) return;
        long ms = at - stepsArmedAt;
        int i = stepTimes.size();
        while (i > 0 && stepTimes.get(i - 1) > ms) i--;
        stepTimes.add(i, ms);
        steps.add(i, what + " " + (ms / 100 / 10.0));
    }

    private final List<Long> stepTimes = new ArrayList<>();
    /** Моменты начала загрузки страницы переводчика, уже записанные в хронологию */
    private final Set<Long> loadMarks = new LinkedHashSet<>();
    private static final String LOAD_MARK = "gt-start ";

    /**
     * Переводчик пишет в скрытую подпись «gt-start <время>», когда Canvas начал загружать страницу.
     * В хронологии видно, сколько ждали сам Gemini, а сколько — переводчик
     */
    private void noteLoadMarks(List<AccessibilityNodeInfo> roots) {
        if (loadMarks.size() >= 3) return;
        for (AccessibilityNodeInfo r : roots) findLoadMarks(r, 0);
    }

    private void findLoadMarks(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > MAX_DEPTH) return;
        String l = labelOf(n);
        if (l.startsWith(LOAD_MARK)) {
            try {
                long at = Long.parseLong(l.substring(LOAD_MARK.length()).trim());
                if (at > stepsArmedAt - 60_000 && loadMarks.add(at)) {
                    stepAt(loadMarks.size() == 1 ? "страница начала грузиться" : "страница снова грузится", at);
                }
            } catch (NumberFormatException ignored) {}
            return;
        }
        for (int i = 0; i < n.getChildCount(); i++) findLoadMarks(n.getChild(i), depth + 1);
    }

    private final Runnable scan = () -> {
        scanPosted = false;
        scanNow();
    };

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (isArmed()) schedule(120);
    }

    @Override
    public void onInterrupt() {}

    /* ---------- Заставка поверх Gemini, пока идут нажатия ---------- */

    /** Запущенная служба (в том же процессе) — через неё ярлык показывает заставку */
    static AutoClickService instance;
    private View splash;
    private final Runnable splashFailsafe = () -> {
        hideSplash(0);
        turnOffIfAutoManaged(600);
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        // Ярлык не ждал службу и уже открыл Gemini — показываем заставку и начинаем, как только подключились
        // (и при попытке возврата тоже: Gemini часто показывает сначала чат — пусть его закроет заставка)
        if (isArmed()) {
            showSplash();
            schedule(150);
        }
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        if (instance == this) instance = null;
        removeSplashNow();
        return super.onUnbind(intent);
    }

    /**
     * Заставка во весь экран: зацикленная анимация «Диалог» (см. SplashView). Касания проходят сквозь неё,
     * поэтому нажатия службы попадают в Gemini. Слой «Специальных возможностей» — отдельного разрешения не нужно
     */
    void showSplash() {
        handler.removeCallbacks(splashFailsafe);
        handler.postDelayed(splashFailsafe, Prefs.ARM_WINDOW_MS + 30_000); // страховка: не висеть вечно
        if (splash != null) return;
        if (!isArmed()) return; // запуск уже закончился или отменён
        // Переводчик уже показан, а проверка микрофона идёт в фоне — заставку не возвращаем
        if (revealedFor != 0 && revealedFor == Prefs.get(this).getLong(Prefs.ARMED_AT, 0)) return;
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm == null) return;
        float d = getResources().getDisplayMetrics().density;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(SplashView.BG);
        // Анимация «Диалог»: пузыри с иконки переводят друг другу (появление и цикл — внутри SplashView)
        SplashView anim = new SplashView(this);
        int animSize = Math.round(240 * d);
        root.addView(anim, new FrameLayout.LayoutParams(animSize, animSize, Gravity.CENTER));
        splashIcon = anim;

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED   // иначе анимация рисуется процессором и дёргается
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        try {
            wm.addView(root, lp);
            splash = root;
        } catch (RuntimeException ignored) {
            // Не получилось показать — работаем без заставки
            return;
        }
        showCancelButton(wm, d);
    }

    /* ---------- Кнопка «Отмена» на заставке ---------- */

    private View cancelButton;
    private WindowManager.LayoutParams cancelLp;
    private final Rect cancelBounds = new Rect();

    /**
     * Отдельное маленькое окно поверх заставки: сама заставка пропускает касания (их получает Gemini),
     * а эта кнопка — нет. Нажатие останавливает запуск и сразу показывает Gemini
     */
    private void showCancelButton(WindowManager wm, float d) {
        if (cancelButton != null) return;
        android.widget.TextView b = new android.widget.TextView(this);
        b.setText("Отмена");
        b.setTextColor(Color.parseColor("#E3E3E8"));
        b.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15);
        b.setGravity(Gravity.CENTER);
        int padH = Math.round(28 * d), padV = Math.round(12 * d);
        b.setPadding(padH, padV, padH, padV);
        b.setMinWidth(Math.round(140 * d));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(Color.parseColor("#2B2D31"));
        bg.setStroke(Math.max(1, Math.round(d)), Color.parseColor("#3A3D42"));
        bg.setCornerRadius(100 * d);
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), bg, null));
        b.setContentDescription("Отменить запуск переводчика");
        b.setOnClickListener(v -> cancelLaunch("Запуск отменён — Gemini открыт как есть"));
        b.setAlpha(0f);
        b.animate().alpha(1f).setStartDelay(500).setDuration(300).start();

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.y = Math.round(72 * d);
        try {
            wm.addView(b, lp);
            cancelButton = b;
            cancelLp = lp;
        } catch (RuntimeException ignored) {}
    }

    private void removeCancelButton() {
        View v = cancelButton;
        cancelButton = null;
        cancelLp = null;
        if (v == null) return;
        try { ((WindowManager) getSystemService(WINDOW_SERVICE)).removeView(v); } catch (RuntimeException ignored) {}
    }

    /** Кнопка «Отмена» не должна перехватить касание службы: если точка под ней — на мгновение делаем её «прозрачной» */
    private boolean underCancelButton(float x, float y) {
        View v = cancelButton;
        if (v == null || !v.isAttachedToWindow()) return false;
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        cancelBounds.set(loc[0], loc[1], loc[0] + v.getWidth(), loc[1] + v.getHeight());
        cancelBounds.inset(-Math.round(8 * getResources().getDisplayMetrics().density), -Math.round(8 * getResources().getDisplayMetrics().density));
        return cancelBounds.contains(Math.round(x), Math.round(y));
    }

    private void setCancelTouchable(boolean touchable) {
        View v = cancelButton;
        WindowManager.LayoutParams lp = cancelLp;
        if (v == null || lp == null) return;
        if (touchable) lp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        else lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        v.setVisibility(touchable ? View.VISIBLE : View.INVISIBLE);
        try { ((WindowManager) getSystemService(WINDOW_SERVICE)).updateViewLayout(v, lp); } catch (RuntimeException ignored) {}
    }

    /** Отменить запуск: убрать заставку сразу, ничего больше не нажимать, выключить службу (если включало приложение) */
    void cancelLaunch(String why) {
        if (!isArmed() && splash == null) return;
        handler.removeCallbacks(scan);
        scanPosted = false;
        Prefs.disarm(this, why);
        restorePackages();
        resumeNote = "";
        session = 0;
        handler.removeCallbacks(splashFailsafe);
        removeCancelButton();
        View v = splash;
        if (v != null) {
            stopBreathing();
            v.animate().alpha(0f).setDuration(150).withEndAction(this::removeSplashNow).start();
        }
        turnOffIfAutoManaged(400);
    }

    /** Плавно убрать заставку через delayMs (дать переводчику дорисоваться под ней) */
    void hideSplash(long delayMs) {
        handler.removeCallbacks(splashFailsafe);
        handler.postDelayed(() -> {
            removeCancelButton();
            View v = splash;
            if (v == null) return;
            // Уход: анимация доигрывает, пока исчезает (цикл остановится вместе с заставкой);
            // логотип чуть приближается и растворяется вместе с фоном — как открытие приложения
            if (splashIcon != null) splashIcon.animate().scaleX(1.12f).scaleY(1.12f).setDuration(260)
                    .setInterpolator(new android.view.animation.AccelerateInterpolator()).start();
            v.animate().alpha(0f).setDuration(260).withEndAction(this::removeSplashNow).start();
        }, delayMs);
    }

    private SplashView splashIcon;

    /** Остановить цикл анимации заставки (перед уходом или отменой) */
    private void stopBreathing() {
        if (splashIcon != null) splashIcon.stop();
    }

    private void removeSplashNow() {
        removeCancelButton();
        stopBreathing();
        splashIcon = null;
        View v = splash;
        splash = null;
        if (v == null) return;
        try { ((WindowManager) getSystemService(WINDOW_SERVICE)).removeView(v); } catch (RuntimeException ignored) {}
    }

    /** Закончить запуск: записать итог и убрать заставку */
    private void finish(String result, long hideDelayMs) {
        // Сколько занял весь запуск — от нажатия на иконку до того, как заставка начнёт исчезать
        // (по этой цифре видно, ускорилось ли открытие). При возврате время уже есть в тексте
        long armedAt = Prefs.get(this).getLong(Prefs.ARMED_AT, 0);
        if (!resumeNote.isEmpty() && !isResume()) {
            result = "Возврат не вышел: " + resumeNote + ". Дальше как обычно: " + result;
        } else if (!isResume()) {
            String skip = Prefs.get(this).getString(Prefs.RESUME_SKIP, "");
            if (!skip.isEmpty()) result = "Возврат не пробовал: " + skip + ". " + result;
        }
        resumeNote = "";
        Prefs.get(this).edit().remove(Prefs.RESUME_SKIP).apply();
        result = "Ярлык " + apkVersionName() + ". " + result;
        if (armedAt > 0 && !isResume()) {
            long total = System.currentTimeMillis() - armedAt + hideDelayMs;
            result = result + ". Весь запуск — " + total / 100 / 10.0 + " с";
            if (!steps.isEmpty()) result = result + "\n\nШаги (секунды от нажатия на иконку): " + String.join(" · ", steps);
        }
        Prefs.disarm(this, result);
        session = 0;
        hideSplash(hideDelayMs);
        turnOffIfAutoManaged(hideDelayMs + 600);
    }

    /**
     * Службу включало само приложение (разрешение из ADB) — выключаем её, когда всё сделано:
     * так она не мешает банкам и другим приложениям, которые не любят включённые «Специальные возможности»
     */
    private void turnOffIfAutoManaged(long delayMs) {
        if (!Prefs.get(this).getBoolean(Prefs.AUTO_MANAGED, false) || !Prefs.canToggleService(this)) return;
        handler.postDelayed(() -> {
            if (isArmed()) return; // за это время снова нажали на иконку — пусть работает
            removeSplashNow();
            try { disableSelf(); } catch (RuntimeException ignored) {}
        }, delayMs);
    }

    private boolean isResume() {
        return Prefs.get(this).getBoolean(Prefs.RESUME, false);
    }

    private boolean isArmed() {
        return System.currentTimeMillis() < Prefs.get(this).getLong(Prefs.ARMED_UNTIL, 0);
    }

    private void schedule(long delayMs) {
        if (scanPosted) return;
        scanPosted = true;
        handler.postDelayed(scan, delayMs);
    }

    private void scanNow() {
        SharedPreferences p = Prefs.get(this);
        long now = System.currentTimeMillis();
        long until = p.getLong(Prefs.ARMED_UNTIL, 0);
        long armedAt = p.getLong(Prefs.ARMED_AT, 0);
        if (now >= until) {
            if (session != 0 && session == armedAt) {
                session = 0;
                if (p.getString(Prefs.LAST_RESULT, "").startsWith("Запущено")) {
                    if (expanded) {
                        finish(expandResult + (warmupAt > 0
                                ? (allowTaps > 0 ? "; «Разрешить» нажато " + allowTaps + " раз(а), но переводчик не подтвердил доступ" : "; окно разрешений не появилось (" + warmupMethod + ")")
                                : "; переводчик не загрузился или кнопка подготовки микрофона не найдена — обновите код переводчика в Canvas"), 0);
                        return;
                    }
                    finish(openClicked
                            ? "Нажато «" + openedLabel + "», но кнопка «Развернуть» не найдена — впишите её подпись из списка ниже"
                            : "Кнопки не найдены за 20 секунд — сверьте подписи со списком ниже", 0);
                }
            }
            hideSplash(0);
            return;
        }
        if (session != armedAt) { // новый запуск ярлыка
            session = armedAt;
            openClicked = false;
            expanded = false;
            warmupAt = 0;
            warmTaps = 0;
            warmTapsSinceAllow = 0;
            lastDialogAt = 0;
            askingSince = 0;
            geminiSeen = false;
            lastGeminiAt = 0;
            splashLiftedForAllow = false;
            allowTaps = 0;
            lastAllowTapAt = 0;
            warmupMethod = "";
            lastClickAt = 0;
            seen.clear();
            steps.clear();
            stepTimes.clear();
            loadMarks.clear();
            stepsArmedAt = armedAt;
            warmWasVisible = false;
            dialogWasVisible = false;
            lastWarmState = "";
            recentsOpenedAt = 0;
            recentsTappedAt = 0;
            permsNotBefore = 0;
            resumeWatchUntil = 0;
            resumeWatchMs = 0;
            reloadNoted = false;
            infoLogged = false;
            resumeIdleMs = p.getLong(Prefs.RESUME_IDLE, -1);
            recentsLabels.clear();
        }
        // Пользователь ушёл из Gemini (домой, в другое приложение, «назад» до выхода) — запуск прерываем,
        // иначе заставка висела бы поверх всего телефона до конца ожидания
        List<AccessibilityNodeInfo> roots = roots();
        if (!roots.isEmpty()) {
            if (!geminiSeen) step("Gemini");
            geminiSeen = true;
            lastGeminiAt = now;
        } else if (geminiSeen && now - lastGeminiAt > 1500 && !isResume()) { // при возврате у «Недавних» свои сроки
            cancelLaunch("Запуск прерван: Gemini закрыт или свёрнут");
            return;
        } else if (!geminiSeen && now - armedAt > 12_000) {
            cancelLaunch("Gemini не открылся за 12 секунд — проверьте ссылку в настройках");
            return;
        }

        if (p.getBoolean(Prefs.RESUME, false)) {
            handleResume(now, armedAt, roots);
            return;
        }

        if (now - lastClickAt < MIN_GAP_AFTER_CLICK_MS) {
            schedule(Math.min(400, MIN_GAP_AFTER_CLICK_MS - (now - lastClickAt) + 50));
            return;
        }

        // Развернули — дальше доступ к микрофону и камере: скрытая кнопка переводчика, затем «Разрешить» в окне Gemini
        if (expanded) {
            handlePermissions(now, roots);
            return;
        }

        List<String> openLabels = Prefs.labels(this, Prefs.OPEN_LABELS, Prefs.DEFAULT_OPEN);
        List<String> expandLabels = Prefs.labels(this, Prefs.EXPAND_LABELS, Prefs.DEFAULT_EXPAND);
        Found found = new Found();
        for (AccessibilityNodeInfo root : roots) walk(root, 0, openLabels, expandLabels, found);
        p.edit().putString(Prefs.SEEN, String.join(" · ", seen)).apply();

        // Хронология: переводчик уже ожил в маленьком окне Canvas, ещё до «Развернуть»
        if (found.translatorVisible && !stepsHas("переводчик виден")) step("переводчик виден до разворота");

        // Переводчик уже развёрнут во весь экран (запуск ярлыка повторно): кнопок нет — сразу к разрешениям
        // (через 1,5 с после запуска — чтобы верхняя панель Canvas, если она есть, успела появиться)
        if (!openClicked && !found.canvasScreen && found.translatorVisible && now - armedAt > 1500) {
            Prefs.markTranslatorShown(this, roots.get(0).getPackageName());
            expandResult = "Переводчик уже был открыт";
            if (!p.getBoolean(Prefs.AUTO_PERMS, true)) {
                finish(expandResult, 300);
                return;
            }
            expanded = true;
            expandedAt = now;
            Prefs.extend(this, PERMS_WINDOW_MS, expandResult + "; прошу доступ к микрофону и камере…");
            schedule(300);
            return;
        }

        // Уже на экране Canvas (вкладки «Код» / «Предварительный просмотр») — «Открыть» не нужно, сразу разворачиваем
        boolean mayExpand = openClicked || found.canvasScreen || (found.open == null && now - armedAt > EXPAND_WITHOUT_OPEN_AFTER_MS);
        // Подписи у значка нет — на экране Canvas ищем кнопку по месту (через секунду после «Открыть», когда экран встал)
        if (found.expand == null && mayExpand && found.canvasScreen && now - lastClickAt > 1000) {
            found.expand = expandByPosition(found.topButtons);
        }
        if (found.expand != null && mayExpand) {
            if (click(found.expand)) {
                step("«Развернуть»");
                String expLabel = labelOf(found.expand);
                if (expLabel.isEmpty()) expLabel = "значок справа вверху";
                expandResult = (openClicked ? "Нажато «" + openedLabel + "», затем «" : "Нажато «") + expLabel
                        + "» за " + (now - armedAt) / 100 / 10.0 + " с";
                if (!p.getBoolean(Prefs.AUTO_PERMS, true)) {
                    finish(expandResult, 700); // дать Canvas развернуться под заставкой
                    return;
                }
                expanded = true;
                expandedAt = now;
                lastClickAt = now;
                Prefs.extend(this, PERMS_WINDOW_MS, expandResult + "; прошу доступ к микрофону и камере…");
                schedule(500);
                return;
            }
        } else if (found.open != null && !openClicked) {
            if (click(found.open)) {
                step("«Открыть»");
                openClicked = true;
                openedLabel = labelOf(found.open);
                lastClickAt = now;
                p.edit().putString(Prefs.LAST_RESULT, "Запущено: нажато «" + openedLabel + "», жду «Развернуть»…").apply();
            }
        }
        // События приходят не всегда — проверяем ещё раз, пока не истекло время
        schedule(POLL_MS);
    }

    private long resumeGeminiAt;   // когда при возврате впервые увидели Gemini

    /**
     * Возврат в открытый переводчик: Gemini вышел из фона — переводчик во весь экран? Тогда всё, ничего не нажимаем.
     * Нет (Gemini перезапустился, открыт чат или другой экран) — открываем ссылку и запускаем обычным путём
     */
    private void handleResume(long now, long armedAt, List<AccessibilityNodeInfo> roots) {
        // Сначала — «Недавние»: нажать на карточку Gemini, как пальцем. Так Android выводит задачу на экран,
        // ничего не посылая Gemini, и переводчик остаётся открытым (любая ссылка или значок сбрасывают его на чат)
        if (Prefs.get(this).getBoolean(Prefs.RESUME_RECENTS, false) && recentsTappedAt == 0
                && (roots.isEmpty() || recentsOpenedAt > 0)) {
            handleRecents(now, armedAt);
            return;
        }
        if (!roots.isEmpty()) {
            if (resumeGeminiAt < armedAt) resumeGeminiAt = now;
            List<String> openLabels = Prefs.labels(this, Prefs.OPEN_LABELS, Prefs.DEFAULT_OPEN);
            List<String> expandLabels = Prefs.labels(this, Prefs.EXPAND_LABELS, Prefs.DEFAULT_EXPAND);
            Found found = new Found();
            for (AccessibilityNodeInfo root : roots) walk(root, 0, openLabels, expandLabels, found);
            if (found.translatorVisible && !found.canvasScreen) {
                Prefs.markTranslatorShown(this, roots.get(0).getPackageName());
                resumedCheckMic(now, armedAt, "Вернулись в уже открытый переводчик" + (recentsTappedAt > 0 ? " через «Недавние»" : ""), true);
                return;
            }
            // Gemini вышел, но показал чат (или экран Canvas): ссылку заново не открываем — чат уже здесь,
            // просто продолжаем как обычный запуск: заставка и нажатия «Открыть» / «Развернуть» прямо на этом экране
            if (found.open != null || found.canvasScreen || found.expand != null) {
                resumeNote = (recentsTappedAt > 0 ? "нажал карточку Gemini в «Недавних»; " : "«Недавние» не открывал; ")
                        + "Gemini вернулся за " + (resumeGeminiAt - armedAt) / 100 / 10.0 + " с, но показал "
                        + (found.canvasScreen ? "экран Canvas с вкладками" : "чат") + ", а не переводчик";
                Prefs.forgetTranslatorShown(this);
                Prefs.continueAsLaunch(this);
                showSplash();
                schedule(0);
                return;
            }
            // Окно Canvas во весь экран есть, а подписи переводчика ещё нет: служба только что включилась,
            // и встроенный браузер Gemini строит дерево кнопок заново (или переводчик перезагружается) — ждём дольше,
            // а не открываем ссылку заново: это перезагрузило бы чат и превратило возврат в долгий запуск
            boolean bigWeb = bigWebView(roots);
            long waited = now - resumeGeminiAt;
            // Вернулись нажатием карточки в «Недавних» — Android вывел задачу как была, ничего не посылая Gemini.
            // Переводчик при этом часто «невидим» для службы (встроенный браузер ещё не построил для неё дерево кнопок),
            // а чат под ним виден. Если бы Gemini показал чат, была бы кнопка «Открыть» (ветка выше), — её нет,
            // значит, чат закрыт переводчиком во весь экран: считаем, что вернулись, и снимаем заставку
            // Но только если под ним чат с ответами (кнопки «Хороший ответ» и т. п.): пустой новый чат значит,
            // что Gemini был закрыт и нажатие запустило его заново — тогда открываем ссылку, как обычно
            if (recentsTappedAt > 0 && waited > RECENTS_TRUST_MS && chatHasAnswers()) {
                Prefs.markTranslatorShown(this, roots.get(0).getPackageName());
                resumedCheckMic(now, armedAt, "Вернулись в уже открытый переводчик через «Недавние»", false);
                return;
            }
            if (waited > (bigWeb ? RESUME_WEB_WAIT_MS : Prefs.RESUME_WAIT_MS)) {
                // Gemini вышел сам (не через «Недавние»), а переводчика не видно — пробуем карточку в «Недавних»,
                // прежде чем открывать ссылку заново
                if (Prefs.get(this).getBoolean(Prefs.RESUME_RECENTS, false) && recentsOpenedAt == 0) {
                    handleRecents(now, armedAt);
                    return;
                }
                List<String> shown = new ArrayList<>(seen);
                resumeNote = (recentsTappedAt > 0 ? "нажал карточку Gemini в «Недавних»; " : "«Недавние» не открывал; ")
                        + "Gemini вернулся за " + (resumeGeminiAt - armedAt) / 100 / 10.0 + " с, но "
                        + (bigWeb ? "окно Canvas не показало переводчик за " + waited / 100 / 10.0 + " с"
                                  : (found.canvasScreen ? "открыт экран Canvas с вкладками, а не переводчик" : "переводчика на экране не было (видимо, Gemini открыл чат)"))
                        + (shown.isEmpty() ? "" : "; видно: " + String.join(" · ", shown.subList(0, Math.min(6, shown.size()))));
                resumeFallback();
                return;
            }
        } else if (now - Math.max(armedAt, recentsTappedAt) > Prefs.RESUME_WAIT_MS + 1500) {
            resumeNote = (recentsTappedAt > 0 ? "нажал карточку Gemini в «Недавних», но " : "")
                    + "Gemini не вышел на экран за " + (now - armedAt) / 100 / 10.0 + " с (видимо, Android его выгрузил)";
            resumeFallback();
            return;
        }
        schedule(150);
    }

    /**
     * Переводчик снова на экране — будет ли он перезагружаться? Узнаём по его скрытой полоске:
     *  • полоска видна сразу и пишет «Микрофон и камера готовы» — страница живая, доступ на ней уже выдан:
     *    заканчиваем через полсекунды (не перезагрузилась ли за это время — увидим: полоска пропадёт);
     *  • полоски не видно — Gemini перезагружает переводчик (страница грузится заново): ждём её под заставкой
     *    и проходим доступ, как при обычном запуске, — с нажатием «Разрешить»;
     *  • полоска есть, но доступа нет («Подготовить…») — касаемся её, как обычно.
     * Всё под заставкой: переводчик показываем, когда доступ подтверждён
     */
    private void resumedCheckMic(long now, long armedAt, String what, boolean stripVisible) {
        restorePackages();
        String result = what + " за " + (now - armedAt) / 100 / 10.0 + " с";
        if (!Prefs.get(this).getBoolean(Prefs.AUTO_PERMS, true)) {
            finish(result + " — без перезагрузки", 0);
            return;
        }
        Prefs.continueAsLaunch(this);
        expandResult = result;
        expanded = true;
        long delay = stripVisible ? RESUME_ALIVE_CHECK_MS : 0;
        expandedAt = now + delay;
        permsNotBefore = now + delay;
        warmupAt = 0;
        // Будет ли перезагрузка — по тому, чему научились на прошлых возвратах (простой переводчика без дела)
        SharedPreferences sp = Prefs.get(this);
        long min = sp.getLong(Prefs.RELOAD_IDLE_MIN, -1), max = sp.getLong(Prefs.NO_RELOAD_IDLE_MAX, -1);
        String idle = resumeIdleMs < 0 ? "?" : (resumeIdleMs / 60_000 > 0 ? resumeIdleMs / 60_000 + " мин" : resumeIdleMs / 1000 + " с");
        if (resumeIdleMs >= 0 && max >= 0 && resumeIdleMs <= max) {
            resumeWatchMs = 0; // после такого простоя перезагрузки не было — не ждём
            step("простой " + idle + " — перезагрузки не жду");
        } else if (resumeIdleMs >= 0 && min >= 0 && resumeIdleMs >= min) {
            // После такого простоя Gemini уже перезагружал переводчик — и начинал не сразу (через ~7 с), а потом ещё
            // и «Разрешить» с повторной перезагрузкой. Ждать всё это дольше, чем просто открыть ссылку заново
            expanded = false;
            permsNotBefore = 0;
            resumeNote = "простой " + idle + " — после такого Gemini перезагружает переводчик, поэтому сразу открыл ссылку";
            resumeFallback();
            return;
        } else {
            resumeWatchMs = RESUME_WATCH_MS;
            step("простой " + idle + " — смотрю, будет ли перезагрузка");
        }
        resumeWatchUntil = resumeWatchMs > 0 ? now + delay + resumeWatchMs : 0;
        step(stripVisible ? "переводчик на экране" : "переводчика не видно — жду, пока загрузится");
        Prefs.extend(this, PERMS_WINDOW_MS, result + "; проверяю доступ к микрофону и камере…");
        schedule(delay);
    }

    /** Полоска видна сразу: столько ждём, не начнётся ли перезагрузка, прежде чем верить «готовы» */
    private static final long RESUME_ALIVE_CHECK_MS = 500;
    /** Возврат: полоска переводчика так и не появилась и окна разрешений нет — заканчиваем */
    private static final long RESUME_NO_STRIP_MS = 10_000;
    /** До этого момента доступ не проверяем (возврат: ждём, не начнётся ли перезагрузка переводчика) */
    private long permsNotBefore;
    /** Возврат: до этого времени ждём, не перезагрузит ли Gemini переводчик (0 — не ждём) */
    private long resumeWatchUntil;
    private long resumeWatchMs;
    private boolean reloadNoted;
    private long resumeIdleMs = -1;
    /** Простой неизвестной длины: столько ждём перезагрузку, чтобы узнать, бывает ли она после такого простоя */
    private static final long RESUME_WATCH_MS = 8000;

    /** Страница переводчика начала грузиться уже после нажатия на иконку — Gemini её перезагрузил */
    private boolean infoLogged;
    private static final String PAGE_INFO = "gt-info";
    /** Сколько после возврата ждать сведения страницы о простое (старая версия переводчика их не пишет) */
    private static final long PAGE_INFO_WAIT_MS = 1500;

    /** Число после ключа в подписи страницы («пауза=435» → 435); -1 — нет */
    private static long pageNumber(String info, String key) {
        int i = info.indexOf(key);
        if (i < 0) return -1;
        int j = i + key.length(), k = j;
        while (k < info.length() && Character.isDigit(info.charAt(k))) k++;
        try { return k > j ? Long.parseLong(info.substring(j, k)) : -1; } catch (NumberFormatException e) { return -1; }
    }

    private String findPrefixed(AccessibilityNodeInfo n, int depth, String prefix) {
        if (n == null || depth > MAX_DEPTH) return null;
        String l = labelOf(n);
        if (l.startsWith(prefix)) return l;
        for (int i = 0; i < n.getChildCount(); i++) {
            String h = findPrefixed(n.getChild(i), depth + 1, prefix);
            if (h != null) return h;
        }
        return null;
    }

    private boolean newLoadMark() {
        for (long at : loadMarks) if (at >= stepsArmedAt) return true;
        return false;
    }

    private long recentsOpenedAt;
    private long recentsTappedAt;
    /** Что служба видела в «Недавних» — для «Последнего запуска», если карточку не нашла */
    private final Set<String> recentsLabels = new LinkedHashSet<>();
    private static final long RECENTS_FIND_MS = 1800;
    /** Сколько после нажатия карточки ждать кнопку «Открыть» (признак чата), прежде чем считать, что переводчик на экране */
    private static final long RECENTS_TRUST_MS = 1000;

    /** Ярлык нажат, переводчик, вероятно, открыт в фоне — вернуться в него через «Недавние» */
    void resumeViaRecents() {
        schedule(0);
    }

    private void handleRecents(long now, long armedAt) {
        if (recentsOpenedAt == 0) {
            widenPackages();
            if (!performGlobalAction(GLOBAL_ACTION_RECENTS)) {
                resumeNote = "не удалось открыть «Недавние»";
                resumeFallback();
                return;
            }
            recentsOpenedAt = now;
            step("«Недавние»");
            schedule(250);
            return;
        }
        AccessibilityNodeInfo card = findGeminiCard();
        if (card != null && click(card)) {
            recentsTappedAt = now;
            resumeGeminiAt = 0; // ждём переводчик заново — с момента нажатия карточки
            step("карточка Gemini");
            schedule(150);
            return;
        }
        if (now - recentsOpenedAt > RECENTS_FIND_MS) {
            List<String> shown = new ArrayList<>(recentsLabels);
            resumeNote = "в «Недавних» не нашёл карточку Gemini за " + (now - recentsOpenedAt) / 100 / 10.0 + " с"
                    + (shown.isEmpty() ? " (служба не видит, что там на экране)" : "; видно: " + String.join(" · ", shown.subList(0, Math.min(10, shown.size()))));
            resumeFallback();
            return;
        }
        schedule(150);
    }

    /** В чате Gemini есть ответы — значит, это чат с переводчиком, а не пустой новый чат после перезапуска Gemini */
    private boolean chatHasAnswers() {
        for (String l : seen) {
            if (l.contains("хороший ответ") || l.contains("плохой ответ") || l.contains("good response") || l.contains("bad response")
                    || l.equals("поделиться") || l.equals("share") || l.equals("другие варианты")) return true;
        }
        return false;
    }

    /** Карточка Gemini в «Недавних»: подпись содержит «gemini» (самая короткая — это обычно имя приложения) */
    private AccessibilityNodeInfo findGeminiCard() {
        AccessibilityNodeInfo best = null;
        int bestLen = Integer.MAX_VALUE;
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r == null || r.getPackageName() == null) continue;
                String pkg = r.getPackageName().toString();
                if (pkg.equals(getPackageName()) || isGemini(pkg)) continue;
                AccessibilityNodeInfo n = findLabel(r, 0, "gemini");
                if (n != null && inDockArea(n)) n = null;
                if (n != null) {
                    int len = labelOf(n).length();
                    if (len < bestLen) { best = n; bestLen = len; }
                }
            }
        } catch (RuntimeException ignored) {}
        return best;
    }

    /**
     * Значок в нижней четверти экрана — это ряд приложений под карточками (на части телефонов он есть в «Недавних»),
     * а не карточка открытого Gemini: его нажатие запустило бы Gemini заново, с пустым чатом
     */
    private boolean inDockArea(AccessibilityNodeInfo n) {
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        int h = getResources().getDisplayMetrics().heightPixels;
        return h > 0 && b.centerY() > h * 3 / 4;
    }

    private AccessibilityNodeInfo findLabel(AccessibilityNodeInfo n, int depth, String word) {
        if (n == null || depth > MAX_DEPTH) return null;
        String label = labelOf(n);
        AccessibilityNodeInfo hit = null;
        if (!label.isEmpty() && n.isVisibleToUser()) {
            if (recentsLabels.size() < 40) recentsLabels.add(label.length() > 40 ? label.substring(0, 40) + "…" : label);
            if (label.contains(word) && !inDockArea(n)) hit = n;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo h = findLabel(n.getChild(i), depth + 1, word);
            if (h != null && (hit == null || labelOf(h).length() < labelOf(hit).length())) hit = h;
        }
        return hit;
    }

    /** На время поиска в «Недавних» служба видит все приложения (обычно — только Gemini) */
    private void widenPackages() {
        try {
            android.accessibilityservice.AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) return;
            info.packageNames = null;
            setServiceInfo(info);
        } catch (RuntimeException ignored) {}
    }

    private void restorePackages() {
        try {
            android.accessibilityservice.AccessibilityServiceInfo info = getServiceInfo();
            if (info == null || info.packageNames != null) return;
            info.packageNames = Prefs.GEMINI_PACKAGES.clone();
            setServiceInfo(info);
        } catch (RuntimeException ignored) {}
    }

    /** Возврат не вышел — почему (покажем в «Последнем запуске» перед итогом обычного запуска) */
    private String resumeNote = "";
    /** Сколько ждать подпись переводчика при возврате, если окно Canvas во весь экран на месте */
    private static final long RESUME_WEB_WAIT_MS = 5000;

    /** На экране встроенный браузер почти во весь экран — похоже, это развёрнутый Canvas */
    private boolean bigWebView(List<AccessibilityNodeInfo> roots) {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        long screen = (long) dm.widthPixels * dm.heightPixels;
        for (AccessibilityNodeInfo r : roots) {
            Rect w = largestWebView(r, 0);
            if (w != null && (long) w.width() * w.height() > screen * 0.6) return true;
        }
        return false;
    }

    /** Переводчика в фоне не оказалось — открываем чат по ссылке, как при обычном запуске (с заставкой и нажатиями) */
    private void resumeFallback() {
        restorePackages();
        Prefs.forgetTranslatorShown(this);
        String url = Prefs.url(this);
        Prefs.arm(this);
        showSplash();
        if (url.isEmpty() || !LaunchActivity.openChat(this, url)) {
            cancelLaunch("Не удалось открыть ссылку — проверьте её в настройках");
            return;
        }
        schedule(POLL_MS);
    }

    /** Сколько ждать доступ к микрофону после «Развернуть»: переводчик под заставкой ещё загружается */
    private static final long PERMS_WINDOW_MS = 25_000;
    /** Полоски переводчика не видно столько времени — касаемся у левого края (переводчик без русской подписи) */
    private static final long EDGE_TAP_AFTER_MS = 4000;
    private static final long WARM_RETAP_MS = 3000;
    private static final long WARM_RETAP_IGNORED_MS = 900;
    /** Как часто перепроверять экран, если Gemini не присылает событий (они сами запускают проверку через 0,12 с) */
    private static final long POLL_MS = 250;

    // Подписи скрытой кнопки переводчика: он сам сообщает, что происходит с доступом
    private static final String WARM_ASKING = "запрашиваю микрофон и камеру";
    private static final String WARM_READY = "микрофон и камера готовы";
    private static final String WARM_DENIED = "доступ к микрофону запрещён";
    private static final String WARM_FAILED = "микрофон недоступен";

    /**
     * После разворачивания: коснуться «пальцем» скрытой полоски переводчика (служебное нажатие Gemini не принимает),
     * дождаться окна «Требуется разрешение» и коснуться «Разрешить». Готово — когда переводчик сам подтвердил доступ
     * (новая версия Canvas), а со старой — когда окно закрылось и повторное касание его больше не вызывает
     */
    private void handlePermissions(long now, List<AccessibilityNodeInfo> roots) {
        // Возврат: что страница сообщает о своём простое (до возможной перезагрузки) — в «Последний запуск»
        if (permsNotBefore > 0 && !infoLogged) {
            String info = null;
            for (AccessibilityNodeInfo r : roots) if ((info = findPrefixed(r, 0, PAGE_INFO)) != null) break;
            if (info != null) {
                infoLogged = true;
                step("страница: " + info.substring(PAGE_INFO.length()).trim());
                // Страница спала в фоне (таймеры стояли) — Gemini её вот-вот перезагрузит, а потом ещё раз после
                // «Разрешить». Быстрее сразу открыть ссылку. Не спала — перезагрузки не будет: заканчиваем без ожидания
                long slept = pageNumber(info, "пауза=");
                if (slept >= 5 && allowTaps == 0) {
                    expanded = false;
                    permsNotBefore = 0;
                    resumeWatchUntil = 0;
                    Prefs.noteResumeReload(this, resumeIdleMs, true);
                    resumeNote = "страница спала в фоне " + slept + " с — после такого Gemini перезагружает переводчик, поэтому сразу открыл ссылку";
                    resumeFallback();
                    return;
                }
                if (slept == 0 && resumeWatchUntil > 0) {
                    resumeWatchUntil = 0;
                    step("страница не спала — перезагрузки не будет");
                }
            } else if (resumeWatchUntil > 0 && now - expandedAt > PAGE_INFO_WAIT_MS) {
                infoLogged = true; // старая версия переводчика без сведений — дальше по простою, как раньше
            }
        }
        if (now < permsNotBefore) {
            schedule(permsNotBefore - now);
            return;
        }
        List<String> allow = Prefs.labels(this, Prefs.ALLOW_LABELS, Prefs.DEFAULT_ALLOW);
        Found f = new Found();
        for (AccessibilityNodeInfo r : roots) collectDialog(r, 0, allow, f);
        boolean dialog = f.permissionText && f.allow != null;
        if (dialog != dialogWasVisible) step(dialog ? "окно разрешения" : "окно закрылось");
        dialogWasVisible = dialog;

        if (dialog) {
            lastDialogAt = now;
            askingSince = 0;
            if (allowTaps < 6 && now - lastAllowTapAt > 1200) {
                // Окно разрешений может не принимать касания, пока поверх что-то нарисовано (защита Android).
                // Первое касание — сквозь заставку; не сработало — убираем её на мгновение, нажимаем и возвращаем
                step(allowTaps == 0 ? "«Разрешить»" : "«Разрешить» ещё раз");
                if (allowTaps >= 1 && splash != null) {
                    splashLiftedForAllow = true;
                    removeSplashNow();
                    AccessibilityNodeInfo target = f.allow;
                    handler.postDelayed(() -> {
                        tapCenter(target);
                        handler.postDelayed(this::showSplash, 500);
                    }, 120);
                    allowTaps++;
                    lastAllowTapAt = now;
                    warmTapsSinceAllow = 0;
                } else if (tapCenter(f.allow)) {
                    allowTaps++;
                    lastAllowTapAt = now;
                    warmTapsSinceAllow = 0;
                }
                Prefs.extendAtLeast(this, 12_000);
            }
            schedule(POLL_MS);
            return;
        }

        // Что сообщает сам переводчик (новая версия Canvas пишет итог в подпись скрытой кнопки)
        AccessibilityNodeInfo warm = null;
        String state = "";
        for (AccessibilityNodeInfo r : roots) {
            warm = findLabel(r, 0, Prefs.WARMUP_LABEL, WARM_ASKING, WARM_READY, WARM_DENIED, WARM_FAILED);
            if (warm != null) { state = labelOf(warm); break; }
        }
        String allowed = allowTaps > 0 ? "; доступ к микрофону и камере разрешён"
                + (splashLiftedForAllow ? " (заставку пришлось убрать на время нажатия)" : "") : null;
        if (warm != null) Prefs.markTranslatorShown(this, roots.isEmpty() ? null : roots.get(0).getPackageName());
        boolean warmVisible = warm != null;
        if (warmVisible && !warmWasVisible) noteLoadMarks(roots); // метка стоит раньше подписи полоски
        if (warmVisible != warmWasVisible) {
            // Пропал и появился снова — переводчик перезагрузился (Canvas так делает после выдачи доступа)
            step(warmVisible ? (stepsHas("переводчик пропал") ? "переводчик снова" : "переводчик загрузился") : "переводчик пропал");
        }
        warmWasVisible = warmVisible;
        if (warmVisible && !state.equals(lastWarmState)) {
            if (WARM_ASKING.equals(state)) step("запрос доступа");
            else if (WARM_READY.equals(state)) step("доступ есть");
            else if (WARM_DENIED.equals(state) || WARM_FAILED.equals(state)) step("отказ");
            lastWarmState = state;
        }
        // Возврат: живая страница пишет «готовы» ещё с прошлого раза, но после долгого простоя Gemini через пару секунд
        // перезагружает переводчик (а затем, на запросе микрофона, — ещё раз, после «Разрешить»). Ждём под заставкой:
        // перезагрузка началась — проходим доступ, как при обычном запуске; не началась за отведённое время — готово
        if (resumeWatchUntil > 0 && allowTaps == 0 && !reloadNoted) {
            boolean reloaded = stepsHas("переводчик пропал") || newLoadMark();
            if (reloaded) {
                reloadNoted = true;
                Prefs.noteResumeReload(this, resumeIdleMs, true);
                step("Gemini перезагрузил переводчик");
                expandedAt = now; // дальше — как после «Развернуть»: ждём новую страницу и просим доступ
                Prefs.extendAtLeast(this, PERMS_WINDOW_MS);
            } else if (now < resumeWatchUntil) {
                schedule(POLL_MS);
                return;
            } else {
                reloadNoted = true;
                if (resumeWatchMs >= RESUME_WATCH_MS) Prefs.noteResumeReload(this, resumeIdleMs, false);
                if (warm == null) expandedAt = now;
            }
        }
        switch (state) {
            case WARM_READY:
                // Переводчик сам подтвердил доступ — он уже живой и нарисован. После «Разрешить» чуть ждём,
                // пока закроется окно Gemini (раньше ждали 1,2 с)
                finish(expandResult + (allowed != null ? allowed : "; доступ к микрофону и камере уже есть")
                        + (permsNotBefore > 0 ? (newLoadMark() ? " (переводчик перезагрузился)" : " (переводчик не перезагружался)") : ""),
                        allowed != null ? 450 : 250);
                return;
            case WARM_DENIED:
                finish(expandResult + "; доступ к микрофону запрещён — разрешите его в окне при первом нажатии микрофона", 300);
                return;
            case WARM_FAILED:
                finish(expandResult + (allowed != null ? allowed : "")
                        + "; микрофон или камера не отвечают (заняты другим приложением?)", 300);
                return;
            case WARM_ASKING:
                // Запрос идёт — окно вот-вот появится (или уже было нажато и переводчик перезагружается)
                if (askingSince == 0) askingSince = now;
                if (now - askingSince > 10_000) {
                    finish(expandResult + "; переводчик ждёт ответа на запрос доступа, но окна не видно — нажмите «Разрешить» сами", 0);
                    return;
                }
                schedule(POLL_MS);
                return;
            default:
                askingSince = 0;
        }

        // Окно только что закрылось: дать переводчику перезагрузиться (или появиться второму окну).
        // Переводчик уже перезагрузился и ждёт касания (подпись снова «Подготовить…») — касаемся сразу
        boolean reloadedAndReady = warm != null && Prefs.WARMUP_LABEL.equals(state);
        // «Разрешить» нажато, переводчик перезагрузился и готов: показываем его сразу, а проверка микрофона
        // идёт уже в фоне. Если Gemini вдруг не сохранил разрешение, окно появится и служба нажмёт его сама
        if (reloadedAndReady && allowTaps > 0 && now - lastDialogAt < 5000) {
            long armedAt = Prefs.get(this).getLong(Prefs.ARMED_AT, 0);
            if (revealedFor != armedAt) {
                revealedFor = armedAt;
                step("переводчик показан");
                hideSplash(0);
            }
        }
        if (allowTaps > 0 && now - lastDialogAt < 1500 && !reloadedAndReady) {
            schedule(POLL_MS);
            return;
        }

        // Новый переводчик сразу меняет подпись полоски на «Запрашиваю…». Подпись прежняя спустя 0,9 с —
        // касание не дошло (Canvas ещё разворачивался): повторяем сразу, а не через 3 с
        // Не больше двух быстрых повторов: старый переводчик подпись не меняет вовсе — дальше обычный порядок
        boolean tapIgnored = warm != null && warmupAt > 0 && warmTapsSinceAllow < 3 && Prefs.WARMUP_LABEL.equals(state);
        boolean dueTap = warmupAt == 0 || now - warmupAt > (tapIgnored ? WARM_RETAP_IGNORED_MS : WARM_RETAP_MS)
                || (reloadedAndReady && allowTaps > 0 && warmTapsSinceAllow == 0); // первое касание после «Разрешить»
        if (warm != null) {
            // Касались полоски, окна нет, а переводчик молчит — старая версия Canvas: доступ, похоже, есть.
            // После «Разрешить» — одно проверочное касание, до него — два
            int enough = allowTaps > 0 ? 1 : 2;
            if (warmTapsSinceAllow >= enough && now - warmupAt > 2500) {
                finish(expandResult + (allowed != null ? allowed : "; окно разрешений не появилось — похоже, доступ уже есть"),
                        allowed != null ? 1200 : 200);
                return;
            }
            if (dueTap && tapWarmupStrip(warm, roots)) {
                step("касание полоски");
                warmupAt = now;
                warmTaps++;
                warmTapsSinceAllow++;
                warmupMethod = "касание по кнопке";
            }
        } else if (permsNotBefore > 0 && allowTaps == 0 && now - expandedAt > RESUME_NO_STRIP_MS) {
            // Возврат из «Недавних»: переводчик на экране, но служба его кнопку не видит, и окна разрешений нет —
            // наугад у края не касаемся и заставку дольше не держим, просто заканчиваем
            finish(expandResult + "; переводчик так и не появился для службы за " + RESUME_NO_STRIP_MS / 1000
                    + " с, окна разрешений не было — проверку доступа пропустил", 0);
            return;
        } else if (now - expandedAt > EDGE_TAP_AFTER_MS) {
            // Кнопки с подписью нет: переводчик ещё грузится или он не на русском — касаемся у левого края
            if (warmTapsSinceAllow >= 3 && now - warmupAt > 2500) {
                finish(expandResult + (allowed != null ? allowed
                        : "; окно разрешений не появилось, кнопка подготовки микрофона не найдена — похоже, доступ уже есть"), 200);
                return;
            }
            if (dueTap && tapWarmupStrip(null, roots)) {
                step("касание у края");
                warmupAt = now;
                warmTaps++;
                warmTapsSinceAllow++;
                warmupMethod = "касание у левого края";
            }
        }
        schedule(POLL_MS);
    }

    private boolean stepsHas(String prefix) {
        for (String st : steps) if (st.startsWith(prefix)) return true;
        return false;
    }

    /** Касание «пальцем» по центру узла */
    private boolean tapCenter(AccessibilityNodeInfo node) {
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (r.isEmpty()) return false;
        return tapAt(r.exactCenterX(), r.exactCenterY());
    }

    /** Касание «пальцем» в точку экрана; если там кнопка «Отмена» — на время касания она пропускает его в Gemini */
    private boolean tapAt(float x, float y) {
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription tap = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 60)).build();
        if (!underCancelButton(x, y)) return dispatchGesture(tap, null, null);
        setCancelTouchable(false);
        handler.postDelayed(() -> {
            dispatchGesture(tap, null, null);
            handler.postDelayed(() -> setCancelTouchable(true), 400);
        }, 150);
        return true;
    }

    /** Коснуться прозрачной полоски переводчика: по её месту, а если её не видно — у левого края области Canvas */
    private boolean tapWarmupStrip(AccessibilityNodeInfo warm, List<AccessibilityNodeInfo> roots) {
        Rect r = new Rect();
        if (warm != null) warm.getBoundsInScreen(r);
        float x, y;
        if (!r.isEmpty() && r.height() > 10) {
            // Высота касания сообщает переводчику версию ярлыка (для «Настройки → Обновления»):
            // 32 полосы, номер полосы = versionCode % 31, средняя (16) пропущена — она значит «старый ярлык»
            int k = apkVersionCode() % 31;
            int band = k < 16 ? k : k + 1;
            x = r.exactCenterX();
            y = r.top + r.height() * (band + 0.5f) / 32f;
        } else {
            Rect web = null;
            for (AccessibilityNodeInfo root : roots) {
                Rect found = largestWebView(root, 0);
                if (found != null && (web == null || found.height() * found.width() > web.height() * web.width())) web = found;
            }
            if (web == null) return false;
            float density = getResources().getDisplayMetrics().density;
            x = web.left + density * 1.5f;
            y = web.exactCenterY();
        }
        return tapAt(x, y);
    }

    private String apkVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    @SuppressWarnings("deprecation")
    private int apkVersionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    private Rect largestWebView(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > MAX_DEPTH) return null;
        Rect best = null;
        CharSequence cls = n.getClassName();
        if (cls != null && cls.toString().contains("WebView")) {
            best = new Rect();
            n.getBoundsInScreen(best);
            return best; // самый внешний WebView — дальше не спускаемся
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            Rect c = largestWebView(n.getChild(i), depth + 1);
            if (c != null && (best == null || c.width() * c.height() > best.width() * best.height())) best = c;
        }
        return best;
    }

    /** Найти узел с одной из подписей — даже скрытый (кнопка переводчика шириной 3 px и прозрачная) */
    private AccessibilityNodeInfo findLabel(AccessibilityNodeInfo n, int depth, String... labels) {
        if (n == null || depth > MAX_DEPTH) return null;
        String l = labelOf(n);
        for (String label : labels) if (label.equals(l)) return n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo hit = findLabel(n.getChild(i), depth + 1, labels);
            if (hit != null) return hit;
        }
        return null;
    }

    private void collectDialog(AccessibilityNodeInfo n, int depth, List<String> allow, Found f) {
        if (n == null || depth > MAX_DEPTH) return;
        if (n.isVisibleToUser()) {
            String label = labelOf(n);
            if (label.contains("разрешени") || label.contains("permission")) f.permissionText = true;
            if (f.allow == null && allow.contains(label)) f.allow = n;
        }
        for (int i = 0; i < n.getChildCount(); i++) collectDialog(n.getChild(i), depth + 1, allow, f);
    }

    private static final class Found {
        boolean permissionText;
        AccessibilityNodeInfo allow;
        AccessibilityNodeInfo open;    // последняя подходящая — у самого свежего Canvas в чате
        AccessibilityNodeInfo expand;  // первая подходящая
        boolean canvasScreen;          // вверху вкладки «Код» / «Предварительный просмотр» — открыт экран Canvas
        boolean translatorVisible;     // на экране сам переводчик (его скрытая кнопка «Подготовить микрофон и камеру»)
        final List<AccessibilityNodeInfo> topButtons = new ArrayList<>();
    }

    /** Вкладки вверху экрана Canvas — по ним понятно, что это Canvas, а не обычный чат */
    private static final java.util.Set<String> CANVAS_TABS = new java.util.HashSet<>(java.util.Arrays.asList(
            "код", "code", "предварительный просмотр", "предпросмотр", "preview"));

    /**
     * Кнопка «во весь экран» на экране Canvas — значок без подписи. Справа вверху: […][⤢][⋮].
     * Берём кнопку, стоящую сразу слева от самой правой («⋮»)
     */
    private AccessibilityNodeInfo expandByPosition(List<AccessibilityNodeInfo> top) {
        int w = getResources().getDisplayMetrics().widthPixels;
        List<AccessibilityNodeInfo> right = new ArrayList<>();
        Rect r = new Rect();
        for (AccessibilityNodeInfo n : top) {
            n.getBoundsInScreen(r);
            if (r.width() > 0 && r.width() < w * 0.3f && r.centerX() > w * 0.6f) right.add(n);
        }
        if (right.size() < 2) return null;
        right.sort((a, b) -> {
            Rect ra = new Rect(), rb = new Rect();
            a.getBoundsInScreen(ra);
            b.getBoundsInScreen(rb);
            return Integer.compare(rb.centerX(), ra.centerX()); // справа налево
        });
        return right.get(1);
    }

    private List<AccessibilityNodeInfo> roots() {
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && isGemini(r.getPackageName())) out.add(r);
            }
        } catch (RuntimeException ignored) {}
        if (out.isEmpty()) {
            AccessibilityNodeInfo r = getRootInActiveWindow();
            if (r != null && isGemini(r.getPackageName())) out.add(r);
        }
        return out;
    }

    private static boolean isGemini(CharSequence pkg) {
        if (pkg == null) return false;
        for (String g : Prefs.GEMINI_PACKAGES) if (g.contentEquals(pkg)) return true;
        return false;
    }

    private void walk(AccessibilityNodeInfo n, int depth, List<String> openLabels, List<String> expandLabels, Found found) {
        if (n == null || depth > MAX_DEPTH) return;
        // Скрытая кнопка переводчика прозрачная — Android может считать её невидимой, поэтому проверяем без этого условия
        String own = labelOf(n);
        if (Prefs.WARMUP_LABEL.equals(own) || WARM_READY.equals(own) || WARM_ASKING.equals(own)
                || WARM_DENIED.equals(own) || WARM_FAILED.equals(own)) found.translatorVisible = true;
        if (n.isVisibleToUser()) {
            boolean top = inTopBar(n);
            String label = labelOf(n);
            if (!label.isEmpty()) {
                if (label.length() <= 40 && (n.isClickable() || hasClickableParent(n)) && seen.size() < 60) seen.add(label);
                // «Открыть» Canvas — только в ленте чата: вверху кнопка меню «Открыть панель навигации»
                if (!top && matches(label, openLabels)) found.open = n;
                // «Развернуть» — в верхней полосе экрана Canvas
                if (found.expand == null && matches(label, expandLabels)) found.expand = n;
                if (top && CANVAS_TABS.contains(label)) found.canvasScreen = true;
            }
            if (top && n.isClickable()) found.topButtons.add(n);
        }
        for (int i = 0; i < n.getChildCount(); i++) walk(n.getChild(i), depth + 1, openLabels, expandLabels, found);
    }

    /** Верхняя полоса экрана (меню, заголовок, «новый чат») — там нужных кнопок нет, ничего не нажимаем */
    private boolean inTopBar(AccessibilityNodeInfo n) {
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        int screenH = getResources().getDisplayMetrics().heightPixels;
        return r.bottom > 0 && r.bottom < screenH * 0.12f;
    }

    private static String labelOf(AccessibilityNodeInfo n) {
        String t = Prefs.normalize(n.getText());
        if (!t.isEmpty()) return t;
        return Prefs.normalize(n.getContentDescription());
    }

    private static boolean hasClickableParent(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo p = n.getParent();
        for (int i = 0; p != null && i < 3; i++, p = p.getParent()) if (p.isClickable()) return true;
        return false;
    }

    /**
     * Только точное совпадение подписи. Раньше подходило и начало подписи — и служба нажимала кнопку меню
     * «Открыть панель навигации» вместо «Открыть» у Canvas
     */
    private static boolean matches(String label, List<String> wanted) {
        if (NAV_WORDS.matcher(label).find()) return false;
        for (String w : wanted) if (label.equals(w)) return true;
        return false;
    }

    private static final java.util.regex.Pattern NAV_WORDS =
            java.util.regex.Pattern.compile("навигац|меню|navigation|menu|drawer|боков");

    private boolean click(AccessibilityNodeInfo node) {
        for (AccessibilityNodeInfo c = node; c != null; c = c.getParent()) {
            if (c.isClickable()) {
                if (c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                break;
            }
        }
        // Не нажалось как кнопка — касаемся середины, как пальцем
        return tapCenter(node);
    }
}
