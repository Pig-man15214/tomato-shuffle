/*
 * Portions derived from Kyant0/AndroidLiquidGlass
 * https://github.com/Kyant0/AndroidLiquidGlass
 * Upstream: Copyright 2025 Kyant, Apache-2.0
 *
 * 上游文件：components/LiquidButton.kt 与 destinations/ButtonsContent.kt
 * 移植内容：Capsule 形状、lens(12dp, 24dp) 薄透镜、Transparent/Surface/Tinted 表面与按压放大
 *
 * 修改声明（Apache-2.0 §4(b)）：本文件已作如下改动 ——
 *   Compose graphicsLayer → Canvas 绘制；Tinted 用 0xFF0088FF；亮边/光晕按深色主题调低、PLUS 改普通混合；父链统一关 clipChildren
 *
 * 许可证全文见根目录 LICENSE；上游副本见 reference/liquid-glass/LICENSE。
 * 本文件及本项目主体：Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 */

package com.tomato.app;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.BlendMode;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.util.AttributeSet;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.widget.TextView;

/**
 * 液态玻璃按钮 —— 照示例项目 {@code LiquidButton.kt} 的参数做。
 *
 * 【示例的原始效果链】（ButtonsContent.kt / LiquidButton.kt）
 * <pre>
 *   shape = Capsule()
 *   effects = { vibrancy(); blur(2.dp); lens(12.dp, 24.dp) }
 *   onDrawSurface:
 *     tint        → drawRect(tint, BlendMode.Hue) + drawRect(tint.copy(alpha = 0.75f))
 *     surfaceColor→ drawRect(White.copy(0.3f))
 *   height = 48.dp, 按下 scale = 1 + 4.dp / height
 * </pre>
 *
 * 【为什么之前"不对"】旧按钮只是 {@code GradientDrawable}：
 *   半透明底色 + 一条描边 + 11dp 小圆角。没有折射、不是胶囊、
 *   没有按下放大、没有表面色层 —— 所以看着就是块塑料板，不是液态玻璃。
 *
 * 【实现】复用 {@link GlassCardView#shared()} 那份已编译的 AGSL（同一套
 *   Kyant 折射公式），只把参数换成示例的 12dp / 24dp 薄透镜；
 *   再叠表面色、边缘高光、按下光晕与放大。共享 shader 避免重复编译。
 *
 * 【降级】AGSL 不可用时用 Canvas 画圆角玻璃（半透明底 + 顶部高光 + 亮边）。
 *
 * 【范围】只影响 {@code button()} / {@code primaryButton()} 产出的普通按钮。
 *   下拉、分段控件、卡片一律不动。按下动画走 setPressed + ValueAnimator，
 *   **不注册 OnTouchListener、不改父容器拦截**，所以按住仍可正常翻页。
 */
public class LiquidButtonView extends TextView {

    public static final int STYLE_TRANSPARENT = 0;
    public static final int STYLE_SURFACE = 1;
    public static final int STYLE_TINTED = 2;

    // 示例 lens(12.dp, 24.dp)。注意示例内部是 -refractionAmount（向内折射），
    // 这里同样传负值，方向才一致。
    private static final float LENS_HEIGHT_DP = 12f;
    private static final float LENS_AMOUNT_DP = 24f;
    private static final float PRESS_EXTRA_DP = 4f;   // 示例 1 + 4dp/height

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint surfacePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final android.graphics.Path clipPath = new android.graphics.Path();

    private int style = STYLE_TRANSPARENT;
    private int tint = 0xFF0088FF;
    private float surfaceAlpha = 0.30f;   // 示例 White.copy(0.3f)

    private float pressProgress = 0f;
    private ValueAnimator pressAnim;
    private boolean shaderOk = false;
    private static final long START_NANOS = System.nanoTime();

    public LiquidButtonView(Context c) {
        super(c);
        init();
    }

    public LiquidButtonView(Context c, AttributeSet a) {
        super(c, a);
        init();
    }

    private void init() {
        // 旧按钮的 GradientDrawable 背景必须去掉：它会在 onDraw 之前先画一层，
        // 把折射盖掉
        setBackground(null);
        rimPaint.setStyle(Paint.Style.STROKE);
        rimPaint.setStrokeWidth(Math.max(1f, getResources().getDisplayMetrics().density));
        // 胶囊轮廓（示例 Capsule()），同时让按下放大时不被父级裁掉边角
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(),
                        Math.min(view.getWidth(), view.getHeight()) * 0.5f);
            }
        });
        GlassCardView.register(this);
    }

    /**
     * 【按下放大被裁掉的真凶】
     *   按钮的直接父容器（recipeBtns / row1 / row2 / row()）都是 wrap_content 的
     *   LinearLayout，高度刚好等于按钮的 44dp，且 clipChildren 默认 true。
     *   scale 放大后超出这 44dp 的上下部分被父容器裁掉，左右却因为父容器
     *   足够宽而保留 —— 于是变成"上下切平、左右鼓出"的扁块，看起来既像
     *   被裁，又像"高光比按钮还宽"。
     *
     *   scroll / content 之前已经设过 clipChildren=false，但**中间这些
     *   wrap_content 容器没设**，正是漏掉的一环。
     *
     *   这里在 attach 时沿父链逐级关掉 clipChildren / clipToPadding，
     *   不改 GlassCardView 的 clipToOutline（卡片自带 14dp padding，
     *   足够容纳 4dp 放大，圆角裁剪仍保留）。
     */
    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        android.view.ViewParent p = getParent();
        while (p instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) p;
            g.setClipChildren(false);
            g.setClipToPadding(false);
            p = g.getParent();
        }
    }

    /** 供 AdaptiveText 估算按钮表面色（不用反射，避免混淆后失效） */
    public int getLiquidStyle() { return style; }
    public int getTint() { return tint | 0xFF000000; }

    public void setLiquidStyle(int style, int tintColor) {
        this.style = style;
        this.tint = tintColor;
        invalidate();
    }

    public void setSurfaceAlpha(float a) {
        this.surfaceAlpha = a;
        invalidate();
    }

    /** 按下放大 + 光晕。用 setPressed 而非 OnTouchListener —— 不干预事件分发 */
    @Override
    public void setPressed(boolean pressed) {
        boolean changed = isPressed() != pressed;
        super.setPressed(pressed);
        if (!changed) return;

        DisplayMetrics dm = getResources().getDisplayMetrics();
        float extra = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                PRESS_EXTRA_DP, dm);
        float h = Math.max(1f, (float) getHeight());
        final float grow = extra / h;                 // 示例 1 + 4dp/height
        float from = pressProgress;

        if (pressAnim != null) pressAnim.cancel();
        pressAnim = ValueAnimator.ofFloat(from, pressed ? 1f : 0f);
        pressAnim.setDuration(pressed ? 130 : 280);
        pressAnim.setInterpolator(new DecelerateInterpolator(1.4f));
        pressAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator anim) {
                pressProgress = (float) anim.getAnimatedValue();
                float s = 1f + grow * pressProgress;
                setScaleX(s);
                setScaleY(s);
                invalidate();          // scale 不触发 onDraw，折射必须手动刷
            }
        });
        pressAnim.start();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) {
            super.onDraw(canvas);
            return;
        }
        float r = Math.min(w, h) * 0.5f;      // Capsule
        rect.set(0, 0, w, h);

        // 所有玻璃层统一裁到胶囊内：描边半线宽、径向光晕、Hue 混合层
        // 都不可能画到按钮外面，杜绝"高光比按钮还宽"。
        clipPath.reset();
        clipPath.addRoundRect(rect, r, r, android.graphics.Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clipPath);

        RuntimeShader sh = GlassCardView.shared();
        if (sh != null) {
            try {
                drawRefraction(canvas, sh, w, h, r);
                shaderOk = true;
            } catch (Throwable t) {
                shaderOk = false;
                paint.setShader(null);
                drawFallback(canvas, w, h, r);
            }
        } else {
            drawFallback(canvas, w, h, r);
        }

        drawSurface(canvas, w, h, r);
        drawRim(canvas, w, h, r);
        drawPressGlow(canvas, w, h, r);
        canvas.restore();

        super.onDraw(canvas);                  // 文字画在最上层，不受裁剪
    }

    private void drawRefraction(Canvas canvas, RuntimeShader sh,
                                int w, int h, float r) {
        int[] loc = new int[2];
        // 屏幕坐标：与卡片一致，PopupWindow / 不同窗口都能用同一套基准
        getLocationOnScreen(loc);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        float sx = getScaleX() > 0 ? getScaleX() : 1f;
        float sy = getScaleY() > 0 ? getScaleY() : 1f;

        sh.setFloatUniform("uRes", (float) dm.widthPixels, (float) dm.heightPixels);
        sh.setFloatUniform("uTime", (System.nanoTime() - START_NANOS) / 1_000_000_000f);
        sh.setFloatUniform("size", (float) w, (float) h);
        sh.setFloatUniform("uScale", sx, sy);
        sh.setFloatUniform("offset", (float) loc[0], (float) loc[1]);
        sh.setFloatUniform("cornerRadii", r, r, r, r);
        sh.setFloatUniform("refractionHeight", LENS_HEIGHT_DP * dm.density);
        // 负号：示例 lens 内部取 -refractionAmount，向内折射
        sh.setFloatUniform("refractionAmount", -LENS_AMOUNT_DP * dm.density);
        sh.setFloatUniform("depthEffect", 0f);           // 示例 depthEffect=false
        sh.setFloatUniform("chromaticAberration", 0.45f); // 保留很淡的彩虹边

        paint.setShader(sh);
        canvas.drawRoundRect(rect, r, r, paint);
    }

    /** AGSL 不可用时的 Canvas 降级 */
    private void drawFallback(Canvas canvas, int w, int h, float r) {
        int base = (style == STYLE_TINTED) ? tint : 0xFFFFFFFF;
        int a = (style == STYLE_TINTED) ? 0x66 : 0x24;
        int start = (base & 0x00FFFFFF) | (a << 24);
        int end = (base & 0x00FFFFFF) | ((a / 2) << 24);
        paint.setShader(new LinearGradient(0, 0, 0, h, start, end,
                Shader.TileMode.CLAMP));
        canvas.drawRoundRect(rect, r, r, paint);
        paint.setShader(null);
    }

    /** 示例 onDrawSurface：tint（Hue + 75% 覆盖）或 surfaceColor（白 30%） */
    private void drawSurface(Canvas canvas, int w, int h, float r) {
        if (style == STYLE_TRANSPARENT) return;
        if (style == STYLE_SURFACE) {
            surfacePaint.setColor(Color.WHITE);
            surfacePaint.setAlpha((int) (255 * surfaceAlpha));
            surfacePaint.setBlendMode(null);
            canvas.drawRoundRect(rect, r, r, surfacePaint);
            return;
        }
        // TINTED：先 Hue 混合统一色相，再叠 75% 同色（照示例）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                surfacePaint.setColor(tint | 0xFF000000);
                surfacePaint.setBlendMode(BlendMode.HUE);
                canvas.drawRoundRect(rect, r, r, surfacePaint);
            } catch (Throwable ignored) {
                // 个别 ROM 的 BlendMode 实现有差异，跳过这一层即可
            }
        }
        surfacePaint.setBlendMode(null);
        surfacePaint.setColor(tint);
        surfacePaint.setAlpha((int) (255 * 0.75f));
        canvas.drawRoundRect(rect, r, r, surfacePaint);
    }

    /**
     * 亮边 + 顶部反光。
     * 示例 HighlightStyle.Plain 是白 38%，但那是亮色壁纸背景；我们深色主题下
     * 38% 白边 + PLUS 会直接过曝成"硬核白块"，所以按背景明度下调。
     */
    private void drawRim(Canvas canvas, int w, int h, float r) {
        rect.set(1f, 1f, w - 1f, h - 1f);
        rimPaint.setColor(0x3DFFFFFF);       // 24%，深色背景下仍清晰但不刺眼
        canvas.drawRoundRect(rect, r, r, rimPaint);

        if (h > 8) {
            paint.setShader(new LinearGradient(0, 0, 0, h * 0.30f,
                    0x1AFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
            rect.set(1f, 1f, w - 1f, h * 0.30f);
            canvas.drawRoundRect(rect, r, r, paint);
            paint.setShader(null);
        }
        rect.set(0, 0, w, h);
    }

    /**
     * 按下柔光。
     * 【不用 PLUS】示例用 BlendMode.Plus 是因为亮色背景需要"加亮"；
     * 我们背景暗，PLUS 叠加在折射层上会瞬间过曝成一整块白 —— 这正是
     * 截图里"清空"那团硬核白光。改成普通 SRC_OVER，并把光晕半径收进按钮内。
     */
    private void drawPressGlow(Canvas canvas, int w, int h, float r) {
        if (pressProgress <= 0.001f) return;
        float p = pressProgress;
        glowPaint.setBlendMode(null);        // SRC_OVER，不过曝
        glowPaint.setColor(Color.WHITE);
        glowPaint.setAlpha((int) (255 * 0.045f * p));
        canvas.drawRoundRect(rect, r, r, glowPaint);

        float cx = w * 0.5f, cy = h * 0.5f;
        float rad = Math.max(1f, Math.min(w, h) * 0.85f);   // 收在按钮内，不外溢
        glowPaint.setShader(new RadialGradient(cx, cy, rad,
                Color.argb((int) (255 * 0.10f * p), 255, 255, 255),
                Color.TRANSPARENT, Shader.TileMode.CLAMP));
        glowPaint.setAlpha(255);
        canvas.drawRoundRect(rect, r, r, glowPaint);
        glowPaint.setShader(null);
    }

    public boolean isShaderOk() {
        return shaderOk;
    }
}
