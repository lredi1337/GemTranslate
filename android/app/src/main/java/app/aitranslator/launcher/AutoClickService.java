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
    private static final long MIN_GAP_AFTER_CLICK_MS = 700;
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
        if (steps.size() >= 24 || stepsArmedAt <= 0) return;
        long ms = System.currentTimeMillis() - stepsArmedAt;
        steps.add(what + " " + (ms / 100 / 10.0));
    }

    private final Runnable scan = () -> {
        scanPosted = false;
        scanNow();
    };

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!requestPosted) {
            requestPosted = true;
            handler.postDelayed(requestCheck, 120);
        }
        if (isArmed()) schedule(120);
    }

    /* ---------- Запросы переводчика: «Вставить» и «Скачать приложение» ---------- */

    /**
     * Переводчик пишет в скрытую кнопку #gt-request подпись «gt-req paste 123» или «gt-req apk 123» и ставит фокус
     * в своё скрытое поле. Служба находит подпись поиском по тексту (его делает сам WebView, это быстро) — так же,
     * как при запуске находит скрытую кнопку «Подготовить микрофон и камеру»
     */
    private static final String REQ = "gt-req";
    private static final String PASTE_MARK = "gt-paste";
    private static final String APK_MARK = "gt-apk-update";
    private String lastRequest = "";
    private long lastFullWalk;
    private boolean textSearchWorks;
    private boolean requestPosted;
    private final Runnable requestCheck = () -> {
        requestPosted = false;
        checkRequests();
    };

    private void checkRequests() {
        long now = System.currentTimeMillis();
        // Обход всего дерева дороже поиска по тексту — запасной путь, не чаще раза в 1,5 с
        boolean walk = !textSearchWorks && now - lastFullWalk > 1500;
        if (walk) lastFullWalk = now;
        for (AccessibilityNodeInfo root : roots()) {
            List<AccessibilityNodeInfo> hits = null;
            try { hits = root.findAccessibilityNodeInfosByText(REQ); } catch (RuntimeException ignored) {}
            if (hits != null && !hits.isEmpty() && !textSearchWorks) {
                textSearchWorks = true; // поиск по тексту находит подпись — обходить дерево больше не нужно
                Prefs.get(this).edit().putBoolean(Prefs.TEXT_SEARCH_OK, true).apply();
            }
            if ((hits == null || hits.isEmpty()) && walk) {
                AccessibilityNodeInfo n = findRequest(root, 0);
                if (n != null) hits = java.util.Collections.singletonList(n);
            }
            if (hits == null) continue;
            for (AccessibilityNodeInfo n : hits) {
                String label = labelOf(n);
                if (!label.startsWith(REQ) || label.equals(lastRequest)) continue;
                lastRequest = label;
                handleRequest(label, root);
                return;
            }
        }
    }

    private AccessibilityNodeInfo findRequest(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > MAX_DEPTH) return null;
        if (labelOf(n).startsWith(REQ)) return n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo hit = findRequest(n.getChild(i), depth + 1);
            if (hit != null) return hit;
        }
        return null;
    }

    private void handleRequest(String label, AccessibilityNodeInfo root) {
        boolean apk = label.contains(" apk");
        AccessibilityNodeInfo field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        String mark = apk ? APK_MARK : PASTE_MARK;
        if (!isMarked(field, mark)) field = findMarked(root, 0, mark);
        String result;
        if (!apk) {
            if (field == null) {
                result = "поле для вставки не найдено";
            } else {
                if (!field.isFocused()) field.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                result = field.performAction(AccessibilityNodeInfo.ACTION_PASTE) ? "вставлено" : "Gemini не выполнил «Вставить»";
            }
        } else {
            // Отвечаем переводчику, что запрос принят: иначе он скопирует ссылку для браузера по-старому
            if (field != null) {
                android.os.Bundle args = new android.os.Bundle();
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "gt-ok");
                field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            }
            try {
                startActivity(new android.content.Intent(this, UpdateActivity.class)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
                result = "открыто окно обновления" + (field == null ? " (ответ переводчику не отправлен)" : "");
            } catch (RuntimeException e) {
                result = "Android не дал открыть окно обновления: " + e.getMessage();
            }
        }
        Prefs.get(this).edit().putString(Prefs.LAST_REQUEST,
                (apk ? "«Скачать приложение»: " : "«Вставить»: ") + result
                        + " (" + android.text.format.DateFormat.format("d.MM HH:mm", System.currentTimeMillis()) + ")").apply();
    }

    private AccessibilityNodeInfo findMarked(AccessibilityNodeInfo n, int depth, String mark) {
        if (n == null || depth > MAX_DEPTH) return null;
        if (isMarked(n, mark)) return n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo hit = findMarked(n.getChild(i), depth + 1, mark);
            if (hit != null) return hit;
        }
        return null;
    }

    private static boolean isMarked(AccessibilityNodeInfo n, String mark) {
        if (n == null || !n.isEditable()) return false;
        return has(n.getViewIdResourceName(), mark) || has(n.getHintText(), mark)
                || has(n.getContentDescription(), mark);
    }

    private static boolean has(CharSequence s, String mark) {
        return s != null && s.toString().contains(mark);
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
        textSearchWorks = Prefs.get(this).getBoolean(Prefs.TEXT_SEARCH_OK, false);
        // Ярлык не ждал службу и уже открыл Gemini — показываем заставку и начинаем, как только подключились
        // (при возврате в открытый переводчик заставки нет: он и так на экране)
        if (isArmed()) {
            if (!isResume()) showSplash();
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
        if (!isArmed() || isResume()) return; // запуск уже закончился или отменён; при возврате заставка не нужна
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
            stepsArmedAt = armedAt;
            warmWasVisible = false;
            dialogWasVisible = false;
            lastWarmState = "";
        }
        // Пользователь ушёл из Gemini (домой, в другое приложение, «назад» до выхода) — запуск прерываем,
        // иначе заставка висела бы поверх всего телефона до конца ожидания
        List<AccessibilityNodeInfo> roots = roots();
        if (!roots.isEmpty()) {
            if (!geminiSeen) step("Gemini");
            geminiSeen = true;
            lastGeminiAt = now;
        } else if (geminiSeen && now - lastGeminiAt > 1500) {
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
        if (!roots.isEmpty()) {
            if (resumeGeminiAt < armedAt) resumeGeminiAt = now;
            List<String> openLabels = Prefs.labels(this, Prefs.OPEN_LABELS, Prefs.DEFAULT_OPEN);
            List<String> expandLabels = Prefs.labels(this, Prefs.EXPAND_LABELS, Prefs.DEFAULT_EXPAND);
            Found found = new Found();
            for (AccessibilityNodeInfo root : roots) walk(root, 0, openLabels, expandLabels, found);
            if (found.translatorVisible && !found.canvasScreen) {
                Prefs.markTranslatorShown(this, roots.get(0).getPackageName());
                finish("Вернулись в уже открытый переводчик — без перезагрузки за "
                        + (now - armedAt) / 100 / 10.0 + " с", 0);
                return;
            }
        }
        boolean geminiButNoTranslator = !roots.isEmpty() && now - resumeGeminiAt > Prefs.RESUME_WAIT_MS;
        if (geminiButNoTranslator || now - armedAt > Prefs.RESUME_WAIT_MS + 1500) {
            resumeFallback();
            return;
        }
        schedule(150);
    }

    /** Переводчика в фоне не оказалось — открываем чат по ссылке, как при обычном запуске (с заставкой и нажатиями) */
    private void resumeFallback() {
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
        switch (state) {
            case WARM_READY:
                // Переводчик сам подтвердил доступ — он уже живой и нарисован. После «Разрешить» чуть ждём,
                // пока закроется окно Gemini (раньше ждали 1,2 с)
                finish(expandResult + (allowed != null ? allowed : "; доступ к микрофону и камере уже есть"),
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
