/*
 * Portions derived from Kyant0/AndroidLiquidGlass
 * https://github.com/Kyant0/AndroidLiquidGlass
 * Upstream: Copyright 2025 Kyant, Apache-2.0
 *
 * 上游文件：internal/Shaders.kt 与 effects/Lens.kt、highlight/HighlightStyle.kt
 * 移植内容：折射/高光公式与玻璃层形态
 *
 * 修改声明（Apache-2.0 §4(b)）：本文件已作如下改动 ——
 *   shader 内直接计算背景函数而非采样 content；改用 getLocationOnScreen 兼容 PopupWindow；运行时探测 scale 语义；首次绘制异常时降级为 Canvas 绘制
 *
 * 许可证全文见根目录 LICENSE；上游副本见 reference/liquid-glass/LICENSE。
 * 本文件及本项目主体：Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 */

package com.tomato.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.LinearLayout;

/**
 * 折射卡片 / 液态滑块。
 *
 * 【折射公式】与背景同一套（来自 Kyant 的项目），但**不使用嵌套 content shader**：
 *   直接内置 bg() 函数，用 offset（卡片在窗口中的位置）换算成屏幕坐标后算背景色。
 *   因为背景本来就是解析函数，算出来的与采样 content 得到的是同一个值。
 *
 * 【为什么敢用 shader 了】
 *   之前连续三版闪退，我误判成"卡片折射 shader 导致崩溃"。
 *   实际真凶是构造期一行渐变参数写错（半径传 0），发生在任何 shader 逻辑之前。
 *   既然现在证明 RuntimeShader 在这台设备上能正常工作（全屏背景就是它画的），
 *   卡片折射就可以恢复 —— 这也正是"折射感"的主要来源。
 *
 * 【共享单例】所有卡片共用一个 RuntimeShader 实例，绘制前设置自己的参数。
 *   每个卡片各建一个会让同一份 AGSL 被编译十几次，且增加驱动风险。
 *   绘制在主线程顺序执行，共享是安全的。
 *
 * 【降级】编译失败/不支持 → 永久退回 Canvas 绘制（半透明底 + 顶部高光 + 亮边框）。
 */
public class GlassCardView extends LinearLayout {

    /** 全局禁用：崩溃自愈时置位 */
    private static volatile boolean refractionDisabled = false;

    private static RuntimeShader shared;
    private static boolean sharedFailed = false;
    private static final long START_NANOS = System.nanoTime();

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint highlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private float radiusPx = 0;
    private float refractionHeightDp = 26f;
    private float refractionAmountDp = 56f;
    private float depthEffect = 0.35f;
    private float chromatic = 1.2f;
    private boolean ok = false;

    public GlassCardView(Context c) {
        super(c);
        init();
    }

    public GlassCardView(Context c, AttributeSet a) {
        super(c, a);
        init();
    }

    private void init() {
        setOrientation(LinearLayout.VERTICAL);
        setWillNotDraw(false);   // LinearLayout 默认不调 onDraw
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(Math.max(1f, getResources().getDisplayMetrics().density));
        register();
    }

    public static void setRefractionDisabled(boolean d) {
        refractionDisabled = d;
        invalidateAll();
    }

    public static boolean isRefractionDisabled() {
        return refractionDisabled;
    }

    // ---- 统一重绘 ----
    //
    // 【为什么需要】折射 shader 里算背景要用到卡片在窗口中的位置（offset）。
    // 但 translationX/滚动只改渲染节点或布局偏移，**不会触发 onDraw** ——
    // 于是 offset uniform 停在旧值，表现为"卡片动了，里面的背景没动"。
    // 所以必须显式 invalidate。这里维护一个注册表，由外部统一触发。
    // 类型用 View：LiquidButtonView 也注册进来，跟着背景动画 / 滚动一起重绘，
    // 否则按钮里的折射内容会停在旧位置（和卡片当初同一个 bug）。
    private static final java.util.List<java.lang.ref.WeakReference<View>> registry =
            new java.util.ArrayList<>();

    public static void invalidateAll() {
        synchronized (registry) {
            for (int i = registry.size() - 1; i >= 0; i--) {
                View v = registry.get(i).get();
                if (v == null) {
                    registry.remove(i);
                } else {
                    v.invalidate();
                }
            }
        }
    }

    /** 供 LiquidButtonView 注册到统一重绘表 */
    public static void register(View v) {
        synchronized (registry) {
            registry.add(new java.lang.ref.WeakReference<>(v));
        }
    }

    private void register() {
        register(this);
    }

    /** package-private：按钮复用同一份已编译的 AGSL，避免重复编译 */
    static RuntimeShader shared() {
        if (sharedFailed || refractionDisabled) return null;
        if (shared != null) return shared;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            sharedFailed = true;
            return null;
        }
        try {
            shared = new RuntimeShader(Shaders.REFRACTION);
            return shared;
        } catch (Throwable t) {
            sharedFailed = true;
            return null;
        }
    }

    public void setRadius(float dp) {
        radiusPx = dp(getResources().getDisplayMetrics(), dp);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
            }
        });
        setClipToOutline(true);
        invalidate();
    }

    /**
     * @param amountDp 边缘最大位移（sd=0 处 d=A），越大边缘扭曲越夸张
     * @param heightDp 折射带从边缘向内的深度
     */
    public void setRefraction(float heightDp, float amountDp, float depth, float chroma) {
        this.refractionHeightDp = heightDp;
        this.refractionAmountDp = amountDp;
        this.depthEffect = depth;
        this.chromatic = chroma;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            super.onDraw(canvas);
            return;
        }

        RuntimeShader sh = shared();
        if (sh == null) {
            drawCanvasGlass(canvas, w, h);
            return;
        }

        // AGSL 编译发生在首次绘制 —— 这里必须兜住，失败就永久降级
        try {
            int[] loc = new int[2];
            // 必须用**屏幕坐标**，不能用 getLocationInWindow()：
            // PopupWindow 是一个独立的 Window，其中的 View 用 getLocationInWindow
            // 拿到的是相对 Popup 自身窗口的坐标（接近 0,0），
            // 于是折射会去采样屏幕左上角的背景 —— 表现为"菜单里背景不对"。
            // 屏幕坐标对所有窗口都是同一套基准，配合 uRes=屏幕尺寸正好对上。
            getLocationOnScreen(loc);
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();

            // 卡片被 scale（滑块按压放大、菜单展开动画）时，
            // 本地坐标 → 屏幕坐标 还多一层 scale 映射，且 scale 以中心为支点会平移边缘。
            // 关键在于：getLocationOnScreen() 返回的到底是**变换后**的 bounding box
            // 左上角，还是未含 scale 的布局位置 —— 不同实现/版本不一致，
            // 猜错就会整体偏移 w*(s-1)，肉眼很明显。
            // 所以用 getGlobalVisibleRect() 的宽度做一次运行时探测（只做一次）：
            //   宽度 ≈ w*s → loc 已含 scale，offset 直接用 loc
            //   宽度 ≈ w   → loc 不含 scale，需补 -w*(s-1)/2
            float sx = getScaleX();
            float sy = getScaleY();
            if (sx <= 0f) sx = 1f;
            if (sy <= 0f) sy = 1f;
            detectScaleSemantics(w, h, sx, sy);

            float offX = locIncludesScale ? loc[0] : (loc[0] - w * (sx - 1f) * 0.5f);
            float offY = locIncludesScale ? loc[1] : (loc[1] - h * (sy - 1f) * 0.5f);

            sh.setFloatUniform("uRes", (float) dm.widthPixels, (float) dm.heightPixels);
            sh.setFloatUniform("uTime", (System.nanoTime() - START_NANOS) / 1_000_000_000f);
            sh.setFloatUniform("size", (float) w, (float) h);
            sh.setFloatUniform("uScale", sx, sy);
            sh.setFloatUniform("offset", offX, offY);
            sh.setFloatUniform("cornerRadii", radiusPx, radiusPx, radiusPx, radiusPx);
            sh.setFloatUniform("refractionHeight", refractionHeightDp * dm.density);
            sh.setFloatUniform("refractionAmount", refractionAmountDp * dm.density);
            sh.setFloatUniform("depthEffect", depthEffect);
            sh.setFloatUniform("chromaticAberration", chromatic);

            paint.setShader(sh);
            canvas.drawRect(0, 0, w, h, paint);
            ok = true;

            // 折射之上再补一道边缘亮线，让边界更清晰（真实玻璃的边缘反光）
            drawRim(canvas, w, h);
            // 不调 super.onDraw：子 View 在 dispatchDraw 里画，在折射层之上
        } catch (Throwable e) {
            sharedFailed = true;
            ok = false;
            paint.setShader(null);
            drawCanvasGlass(canvas, w, h);
        }
    }

    // 只在 scale 明显不等于 1 时才探测得到结果；scale=1 时两种公式等价，默认值安全
    private static boolean semanticsChecked = false;
    private static boolean locIncludesScale = true;

    private void detectScaleSemantics(int w, int h, float sx, float sy) {
        if (semanticsChecked) return;
        if (Math.abs(sx - 1f) < 0.02f && Math.abs(sy - 1f) < 0.02f) return;
        try {
            android.graphics.Rect r = new android.graphics.Rect();
            getGlobalVisibleRect(r);
            float dWith = Math.abs(r.width() - w * sx);
            float dWithout = Math.abs(r.width() - w);
            locIncludesScale = (dWith <= dWithout);
            semanticsChecked = true;
        } catch (Throwable ignored) {
            // 探测失败就用默认值
        }
    }

    /** 边缘亮线：上缘更亮，模拟玻璃边缘反光 */
    private void drawRim(Canvas canvas, int w, int h) {
        float r = radiusPx > 0 ? radiusPx : Math.min(w, h) * 0.5f;
        rect.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
        strokePaint.setColor(0x66FFFFFF);
        canvas.drawRoundRect(rect, r, r, strokePaint);

        if (h > 8) {
            rect.set(1f, 1f, w - 1f, h * 0.3f);
            highlightPaint.setShader(new LinearGradient(0, 0, 0, h * 0.3f,
                    0x40FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
            canvas.drawRoundRect(rect, r, r, highlightPaint);
        }
    }

    /** 降级时用的底色。浮层（如下拉菜单）需要更深的底，否则白字看不清 */
    private int fallbackTint = 0x26FFFFFF;

    public void setFallbackTint(int color) {
        fallbackTint = color;
    }

    /** 降级路径：纯 Canvas 玻璃感（半透明底 + 顶部高光 + 亮边框） */
    private void drawCanvasGlass(Canvas canvas, int w, int h) {
        float r = radiusPx > 0 ? radiusPx : Math.min(w, h) * 0.5f;
        rect.set(0, 0, w, h);
        int start = fallbackTint;
        int end = (fallbackTint & 0x00FFFFFF) | (((fallbackTint >>> 24) / 2) << 24);
        fillPaint.setShader(new LinearGradient(0, 0, 0, h, start, end,
                Shader.TileMode.CLAMP));
        canvas.drawRoundRect(rect, r, r, fillPaint);
        drawRim(canvas, w, h);
        super.onDraw(canvas);
    }

    public boolean isRefractionOk() {
        return ok;
    }

    private static float dp(android.util.DisplayMetrics m, float v) {
        return android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_DIP, v, m);
    }
}
