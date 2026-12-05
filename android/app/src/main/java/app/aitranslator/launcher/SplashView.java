package app.aitranslator.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.View;
import android.view.animation.AnimationUtils;

import java.util.HashMap;
import java.util.Map;

/**
 * Заставка «Диалог»: два пузыря с иконки переводят друг другу.
 * Белый пузырь «говорит» новую букву (старая сжимается, новая выскакивает с пружинкой), из угла вспыхивают
 * штрихи, оранжевый переворачивается, как карточка, и показывает перевод. Пары идут по кругу, пузыри
 * покачиваются навстречу друг другу, за ними дышит тёплое свечение.
 * Всё рисуется в координатах 512 × 512 (как assets/icon.svg) и масштабируется под размер вида
 */
public class SplashView extends View {
    public static final int BG = Color.parseColor("#151518");
    private static final int ORANGE = Color.parseColor("#FF6A13");
    private static final String[][] PAIRS = { { "A", "文" }, { "Я", "あ" }, { "Ñ", "한" }, { "Ü", "ع" } };
    /** Появление пузырей, потом один «обмен» за CYCLE_MS */
    private static final long INTRO_MS = 900, CYCLE_MS = 2200;

    private final Path white = bubble(62, 96, 232, 188, 64, true);
    private final Path orange = bubble(216, 204, 240, 186, 62, false);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gap = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint spark = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Знаки заранее переведены в контуры с центром в (0, 0): контур масштабируется и сдвигается плавно,
     *  а текст привязывается к пикселям и при покачивании «дрожит» */
    private final Map<String, Path> glyphs = new HashMap<>();
    private long start = -1;
    private boolean running = true;

    public SplashView(Context context) {
        super(context);
        fill.setStyle(Paint.Style.FILL_AND_STROKE);       // обводка того же цвета скругляет углы и хвостик
        fill.setStrokeWidth(16);
        fill.setStrokeJoin(Paint.Join.ROUND);
        gap.setStyle(Paint.Style.STROKE);                 // тёмная прорезь вокруг белого пузыря
        gap.setStrokeWidth(40);
        gap.setStrokeJoin(Paint.Join.ROUND);
        gap.setColor(BG);
        spark.setStyle(Paint.Style.STROKE);
        spark.setStrokeWidth(17);
        spark.setStrokeCap(Paint.Cap.ROUND);
        spark.setColor(Color.WHITE);
        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setTypeface(Typeface.create("sans-serif-black", Typeface.NORMAL));
        RectF b = new RectF();
        for (String[] pair : PAIRS) {
            for (int i = 0; i < 2; i++) {
                text.setTextSize(i == 0 ? 124 : 112);
                Path p = new Path();
                text.getTextPath(pair[i], 0, pair[i].length(), 0, 0, p);
                p.computeBounds(b, true);
                p.offset(-b.centerX(), -b.centerY());
                glyphs.put(i + pair[i], p);
            }
        }
        ink.setStyle(Paint.Style.FILL);
        glow.setShader(new RadialGradient(276, 286, 230, Color.argb(255, 255, 106, 19), Color.argb(0, 255, 106, 19),
                Shader.TileMode.CLAMP));
    }

    /** Остановить цикл (перед уходом заставки) */
    public void stop() { running = false; }

    @Override
    protected void onDetachedFromWindow() {
        running = false;
        super.onDetachedFromWindow();
    }

    private static Path bubble(float x, float y, float w, float h, float r, boolean tailLeft) {
        Path p = new Path();
        p.moveTo(x + r, y);
        p.lineTo(x + w - r, y);
        p.quadTo(x + w, y, x + w, y + r);
        p.lineTo(x + w, y + h - r);
        p.quadTo(x + w, y + h, x + w - r, y + h);
        if (tailLeft) {
            p.lineTo(x + 150, y + h);
            p.lineTo(x + r, y + h + 58);
            p.lineTo(x + r, y + h);
        } else {
            p.lineTo(x + w - r, y + h + 58);
            p.lineTo(x + w - 150, y + h);
        }
        p.lineTo(x + r, y + h);
        p.quadTo(x, y + h, x, y + h - r);
        p.lineTo(x, y + r);
        p.quadTo(x, y, x + r, y);
        p.close();
        return p;
    }

    private static float clamp(float x) { return Math.max(0f, Math.min(1f, x)); }
    private static float seg(float t, float a, float b) { return clamp((t - a) / (b - a)); }
    private static float easeOut(float x) { float y = 1 - x; return 1 - y * y * y; }
    private static float easeIn(float x) { return x * x * x; }
    /** С перелётом за 1 и возвратом — «пружинка» */
    private static float back(float x) { float s = 2.2f; x -= 1; return x * x * ((s + 1) * x + s) + 1; }
    /** 0 → 1 → 0 */
    private static float bump(float x) { return (float) Math.sin(Math.PI * clamp(x)); }

    @Override
    protected void onDraw(Canvas c) {
        long now = AnimationUtils.currentAnimationTimeMillis();
        if (start < 0) start = now;
        float e = now - start;
        float side = Math.min(getWidth(), getHeight());
        if (side <= 0) return;
        float ph = (float) (e / CYCLE_MS * Math.PI * 2);
        float sin = (float) Math.sin(ph);

        c.save();
        c.translate((getWidth() - side) / 2f, (getHeight() - side) / 2f);
        c.scale(side / 512f, side / 512f);
        glow.setAlpha(Math.round(255 * (0.16f + 0.06f * sin) * clamp(e / 500f)));
        c.drawCircle(276, 286, 230, glow);
        c.translate(256, 256);
        c.scale(0.86f, 0.86f);
        c.translate(-260, -272);

        // Где мы: появление или k-й «обмен» (белый говорит PAIRS[k], до этого показана пара k-1)
        boolean intro = e < INTRO_MS;
        float t = intro ? 0 : (e - INTRO_MS) % CYCLE_MS;
        int k = intro ? 0 : 1 + (int) ((e - INTRO_MS) / CYCLE_MS);
        String[] cur = PAIRS[k % PAIRS.length], prev = PAIRS[(k + PAIRS.length - 1) % PAIRS.length];

        // ---- оранжевый пузырь: переворот с переводом ----
        float oScale, oFlip;
        String oChar;
        if (intro) {
            float in = seg(e, 120, 520);
            oScale = in <= 0 ? 0 : 0.5f + 0.5f * back(in);
            oFlip = 1;
            oChar = cur[1];
        } else {
            boolean first = t < 600;
            oFlip = t < 450 ? 1 : first ? 1 - easeIn(seg(t, 450, 600)) : back(seg(t, 600, 820));
            oScale = 1 + 0.05f * bump(seg(t, 600, 900));
            oChar = first ? prev[1] : cur[1];
        }
        if (oScale > 0) {
            c.save();
            c.translate(336, 297 - sin * 5);
            c.rotate(3 - 1.2f * sin);
            c.scale(oScale * (0.35f + 0.65f * oFlip), oScale);
            c.translate(-336, -297);
            fill.setColor(ORANGE);
            c.drawPath(orange, fill);
            glyph(c, "1" + oChar, 388, 300, Color.WHITE, 1);
            c.restore();
        }

        // ---- «вспышки»: вылетают из угла и гаснут ----
        float ts = intro ? e - 80 : t;                    // при появлении — сразу после белого пузыря
        float grow = easeOut(seg(ts, 300, 470)), shrink = easeIn(seg(ts, 470, 680));
        if (grow > 0 && shrink < 1) {
            line(c, 394, 150, 410, 104, shrink, grow);
            line(c, 422, 172, 460, 148, shrink, grow);
        }

        // ---- белый пузырь: «говорит» новое слово ----
        float wScale = intro ? 0.5f + 0.5f * back(seg(e, 0, 380)) : 1 + 0.07f * bump(seg(t, 60, 420));
        c.save();
        c.translate(178, 190 + sin * 5);
        c.rotate(-6 + 1.2f * sin);
        c.scale(wScale, wScale);
        c.translate(-178, -190);
        c.drawPath(white, gap);
        fill.setColor(Color.WHITE);
        c.drawPath(white, fill);
        int dark = BG;
        if (intro) {
            glyph(c, "0" + cur[0], 178, 190, dark, 1);
        } else if (t < 130) {
            float out = seg(t, 0, 130), s = 1 - 0.6f * easeIn(out);
            glyph(c, "0" + prev[0], 178, 190, withAlpha(dark, 1 - out), s);
        } else {
            float in = seg(t, 130, 380), s = 0.4f + 0.6f * back(in);
            glyph(c, "0" + cur[0], 178, 190, withAlpha(dark, Math.min(1, in * 3)), s);
        }
        c.restore();
        c.restore();

        if (running) postInvalidateOnAnimation();
    }

    private void line(Canvas c, float x0, float y0, float x1, float y1, float from, float to) {
        c.drawLine(x0 + (x1 - x0) * from, y0 + (y1 - y0) * from, x0 + (x1 - x0) * to, y0 + (y1 - y0) * to, spark);
    }

    private static int withAlpha(int color, float a) {
        return (Math.round(255 * clamp(a)) << 24) | (color & 0xFFFFFF);
    }

    /** Знак по центру настоящих границ — одинаково ровно для латиницы, кириллицы, иероглифов и арабского */
    private void glyph(Canvas c, String key, float cx, float cy, int color, float s) {
        Path p = glyphs.get(key);
        if (p == null || (color >>> 24) == 0 || s == 0) return;
        ink.setColor(color);
        c.save();
        c.translate(cx, cy);
        c.scale(s, s);
        c.drawPath(p, ink);
        c.restore();
    }
}
