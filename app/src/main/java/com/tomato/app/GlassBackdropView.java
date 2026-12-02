/*
 * Portions derived from Kyant0/AndroidLiquidGlass
 * https://github.com/Kyant0/AndroidLiquidGlass
 * Upstream: Copyright 2025 Kyant, Apache-2.0
 *
 * 上游文件：internal/Shaders.kt
 * 移植内容：圆映射折射与色散公式
 *
 * 修改声明（Apache-2.0 §4(b)）：本文件已作如下改动 ——
 *   改为程序化解析背景；新增 5 个漂浮玻璃体；色散正比于折射位移；去掉嵌套 shader
 *
 * 许可证全文见根目录 LICENSE；上游副本见 reference/liquid-glass/LICENSE。
 * 本文件及本项目主体：Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 */

package com.tomato.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PaintFlagsDrawFilter;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.util.AttributeSet;
import android.view.Choreographer;
import android.view.View;

/**
 * 全屏液态玻璃背景。
 *
 * 用 RuntimeShader（AGSL，API 33+）在硬件加速的 Canvas 上直接画，不经过 WebView。
 * 动画走 Choreographer，限 30fps —— 装饰性背景不需要 60。
 *
 * 【关键教训：RuntimeShader 不能碰软件 Canvas】
 *   曾把背景渲到离屏 Bitmap（new Canvas(bitmap)）再用 BitmapShader 当折射 content，
 *   但那类 Canvas 是软件渲染的，RuntimeShader 在其上绘制会抛异常 → 直接闪退。
 *   现在折射改为在 shader 里直接调用 bg() 函数，全程硬件路径、无嵌套。
 *
 * 【另一处加固】AGSL 的编译发生在**首次绘制**，不在构造函数里。
 *   所以构造函数里的 try-catch 抓不到编译错误，必须在 onDraw 里再兜一次，
 *   失败就永久降级为静态渐变。
 */
public class GlassBackdropView extends View implements Choreographer.FrameCallback {

    public enum Mode { GLASS, ACRYLIC }

    private RuntimeShader shader;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Paint fallbackPaint;
    private boolean ok = false;
    private boolean failed = false;      // 绘制期失败 → 永久降级，不再尝试
    private boolean running = false;
    private boolean paused = false;
    private long startNanos = 0;
    private long lastFrameNanos = 0;
    private Mode mode = Mode.GLASS;

    // 30fps
    private static final long FRAME_INTERVAL_NS = 33_000_000L;

    public GlassBackdropView(Context c) {
        super(c);
        init();
    }

    public GlassBackdropView(Context c, AttributeSet a) {
        super(c, a);
        init();
    }

    /** 崩溃自愈用：彻底关闭 shader，只画静态渐变 */
    private boolean shaderDisabled = false;

    public void setShaderDisabled(boolean d) {
        shaderDisabled = d;
        if (d) {
            running = false;
            Choreographer.getInstance().removeFrameCallback(this);
        }
        invalidate();
    }

    private void init() {
        buildFallback();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            ok = false;
            return;
        }
        try {
            shader = new RuntimeShader(Shaders.BACKDROP);
            paint.setShader(shader);
            ok = true;
        } catch (Throwable t) {
            ok = false;
        }
    }

    /**
     * 兜底画笔。
     *
     * 【这里踩过一个致命坑】曾经写成
     *     new RadialGradient(x, y, 0f, ...)
     * 半径传 0 → Android 直接抛 IllegalArgumentException("radius must be greater than 0")。
     * 而 buildFallback() 在构造函数里就被无条件调用，于是**每次启动必崩**，
     * 且发生在任何 shader 逻辑之前 —— 崩溃自愈开关完全救不了。
     * （第一版没崩，是因为那时 buildFallback 只在降级分支里调用。）
     *
     * 现在这里用纯色（构造期还不知道尺寸，渐变没有意义），
     * 等 onSizeChanged 拿到真实尺寸后再换成渐变。
     */
    private void buildFallback() {
        fallbackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        fallbackPaint.setColor(0xFF1A0E20);
    }

    public void setMode(Mode m) {
        mode = m;
        applyUniforms();
        invalidate();
    }

    public Mode getMode() {
        return mode;
    }

    private void applyUniforms() {
        if (!ok || shader == null) return;
        float h = getHeight();
        if (h <= 0) h = 1;
        float pxPerDp = h / 800f;
        boolean acrylic = (mode == Mode.ACRYLIC);
        // 折射量 A = 边缘最大位移（sd=0 处 circleMap=1，d=A）；
        // 折射高度 H = 折射带从边缘向内的深度。两者越大，边缘扭曲越夸张。
        float height = acrylic ? 26f : 28f;
        float amount = acrylic ? -22f : -92f;
        float depth = acrylic ? 0.18f : 0.55f;
        float chroma = acrylic ? 0.35f : 1.5f;
        float grain = acrylic ? 0.055f : 0.018f;
        float alpha = acrylic ? 0.90f : 0.95f;

        try {
            shader.setFloatUniform("uRes", (float) getWidth(), (float) getHeight());
            shader.setFloatUniform("uH", height * pxPerDp);
            shader.setFloatUniform("uA", amount * pxPerDp);
            shader.setFloatUniform("uDepth", depth);
            shader.setFloatUniform("uChroma", chroma);
            shader.setFloatUniform("uGrain", grain);
            shader.setFloatUniform("uAlpha", alpha);
            shader.setFloatUniform("uAmp", 1.0f);
        } catch (Throwable t) {
            ok = false;
        }
    }

    public void start() {
        if (running || shaderDisabled) return;
        running = true;
        startNanos = System.nanoTime();
        if (ok) {
            Choreographer.getInstance().postFrameCallback(this);
        }
        invalidate();
    }

    public void stop() {
        running = false;
        Choreographer.getInstance().removeFrameCallback(this);
    }

    /** 批量处理时暂停，把 CPU/GPU 让给图像处理线程 */
    public void setPaused(boolean p) {
        paused = p;
        if (!p) lastFrameNanos = 0;
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (!running) return;
        Choreographer.getInstance().postFrameCallback(this);
        if (paused) return;
        if (frameTimeNanos - lastFrameNanos < FRAME_INTERVAL_NS) return;
        lastFrameNanos = frameTimeNanos;
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        applyUniforms();
        if (fallbackPaint != null && w > 0 && h > 0) {
            fallbackPaint.setShader(new LinearGradient(0, 0, w * 0.3f, h,
                    0xff2a1030, 0xff0a1030, Shader.TileMode.CLAMP));
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        if (!ok || failed || shaderDisabled) {
            canvas.drawRect(0, 0, w, h, fallbackPaint);
            return;
        }

        float t = (System.nanoTime() - startNanos) / 1_000_000_000f;
        try {
            shader.setFloatUniform("uTime", t);
            canvas.drawRect(0, 0, w, h, paint);
        } catch (Throwable e) {
            // AGSL 编译错误在首次绘制时才暴露 —— 这里必须兜住，否则直接闪退
            failed = true;
            ok = false;
            paint.setShader(null);
            canvas.drawRect(0, 0, w, h, fallbackPaint);
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        start();
    }

    @Override
    protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    public boolean isShaderOk() {
        return ok && !failed;
    }

    /** 背景动画起点，卡片折射要用同一个起点才能与背景同步 */
    public static long getStartNanos(GlassBackdropView v) {
        return v == null ? System.nanoTime() : v.startNanos;
    }
}
