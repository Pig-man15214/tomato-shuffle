/*
 * Portions derived from Kyant0/AndroidLiquidGlass
 * https://github.com/Kyant0/AndroidLiquidGlass
 * Upstream: Copyright 2025 Kyant, Apache-2.0
 *
 * 上游文件：components/LiquidBottomTabs.kt 与 utils/DampedDragAnimation.kt
 * 移植内容：按压放大、拖动吸附、容器整体果冻位移与弹簧驱动
 *
 * 修改声明（Apache-2.0 §4(b)）：本文件已作如下改动 ——
 *   Compose → 原生 View/Canvas；DOWN 一律拦截以合并点击/拖动两条路径；加长按锁页面滚动；形变改由 LiquidShape 做左右对称化
 *
 * 许可证全文见根目录 LICENSE；上游副本见 reference/liquid-glass/LICENSE。
 * 本文件及本项目主体：Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 */

package com.tomato.app;

import android.content.Context;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 液态分段控件 —— 移植自原项目 LiquidBottomTabs + DampedDragAnimation。
 *
 * 【交互】
 *  - 点某个 tab：滑块先"胀大变形"，滑过去，再恢复（press → animate → release）
 *  - 按住滑块：放大到 78/56 ≈ 1.39 倍（原项目 pressedScale）
 *  - 拖动滑块跨 tab：实时跟手，松手吸附到最近的 tab
 *  - 快速拖动：横向拉伸、纵向压缩 —— 液体被拽动的形变
 *
 * 【Q弹从哪来】两处，缺一不可：
 *  1. 速度弹簧 dampingRatio=0.5（欠阻尼）→ 松手后速度会过冲回弹，
 *     而不是单调归零。这是"弹"的物理来源。
 *  2. 形变（LiquidShape，见该类注释）：**拉伸量取 |v|，左右对称**。
 *     原项目公式把速度符号编进缩放系数，往左只会缩短；这里改成
 *     方向决定支点偏移，两侧都是"被拽长 + 压扁"，见 LiquidShape。
 *
 * 【用户实测发现的坑】原项目那条公式本身就不对称：
 *     scaleX /= 1 - clamp(v*0.75, ±0.2)   → v<0 时 ×0.83（缩短）
 *     scaleY *= 1 - clamp(v*0.25, ±0.2)   → v<0 时 ×1.05（几乎看不见）
 *   纵向系数只有横向 1/3，所以往左观感上永远只是"整体缩小"。
 *
 * 【整体跟随】panelOffset = 4dp * sign(f) * EaseOut(|f|)，
 *    f = offsetAnim / width。整个容器（含文字）随拖拽轻微位移后弹回，
 *   这是"果冻感"的另一半 —— 只动滑块会显得僵硬。
 */
public class LiquidSegmentedControl extends FrameLayout
        implements Choreographer.FrameCallback {

    public interface OnChange {
        void onChange(int index);
    }

    // ---- 原项目弹簧参数（照搬）----
    private static final float K_VALUE = 1000f, D_VALUE = 1f;
    private static final float K_VELOCITY = 300f, D_VELOCITY = 0.5f;
    private static final float K_PRESS = 1000f, D_PRESS = 1f;
    private static final float K_SCALE_X = 250f, D_SCALE_X = 0.6f;
    private static final float K_SCALE_Y = 250f, D_SCALE_Y = 0.7f;
    private static final float K_OFFSET = 300f, D_OFFSET = 1f;

    /** 原项目 pressedScale = 78f / 56f */
    private static final float PRESSED_SCALE = 78f / 56f;

    private final Spring valueSpring;
    private final Spring velocitySpring;
    private final Spring pressSpring;
    private final Spring scaleXSpring;
    private final Spring scaleYSpring;
    private final Spring offsetSpring;

    private GlassCardView slider;
    private LinearLayout tabRow;
    private final TextView[] tabs;
    private final int count;
    private int currentIndex = 0;
    private OnChange listener;

    private boolean dragging = false;
    private boolean pendingRelease = false;
    private float lastTouchX = 0;
    private long lastFrameNanos = 0;

    // 速度估算
    private long lastValueTime = 0;
    private float lastValueSample = 0;


    public LiquidSegmentedControl(Context c, String[] labels) {
        super(c);
        count = labels.length;

        float density = getResources().getDisplayMetrics().density;

        valueSpring = new Spring(0f, K_VALUE, D_VALUE, 0.001f);
        velocitySpring = new Spring(0f, K_VELOCITY, D_VELOCITY, 0.01f);
        pressSpring = new Spring(0f, K_PRESS, D_PRESS, 0.001f);
        scaleXSpring = new Spring(1f, K_SCALE_X, D_SCALE_X, 0.001f);
        scaleYSpring = new Spring(1f, K_SCALE_Y, D_SCALE_Y, 0.001f);
        offsetSpring = new Spring(0f, K_OFFSET, D_OFFSET, 0.5f);

        // 滑块要能超出容器显示（放大后 78dp > 容器 64dp），不能被父级裁掉
        setClipChildren(false);
        setClipToPadding(false);

        // ---- 滑块（在文字下方，先添加）----
        slider = new GlassCardView(c);
        int pillH = (int) (56 * density);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(0, pillH);
        slp.gravity = Gravity.CENTER_VERTICAL;
        slider.setLayoutParams(slp);
        slider.setRadius(28f);          // 高度一半 → 胶囊
        slider.setRefraction(16f, 30f, 0.3f, 1.6f);
        addView(slider);

        // ---- 文字行（在滑块上方，后添加）----
        tabRow = new LinearLayout(c);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        rlp.gravity = Gravity.CENTER_VERTICAL;
        tabRow.setLayoutParams(rlp);
        addView(tabRow);

        tabs = new TextView[count];
        for (int i = 0; i < count; i++) {
            TextView tv = new TextView(c);
            tv.setText(labels[i]);
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            AdaptiveText.setDesired(tv, 0xFFFFFFFF);
            // tag=索引：AdaptiveText 用它判断该项是否压在白色玻璃滑块上
            tv.setTag(Integer.valueOf(i));
            tv.setSingleLine(true);
            tv.setLayoutParams(new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            // 不设 onClick：父容器已接管全部触摸，
            // 保留子 View 点击会造成两条回调路径（正是之前状态错乱的原因）
            tabs[i] = tv;
            tabRow.addView(tv);
        }

        post(new Runnable() {
            @Override
            public void run() {
                layoutSlider();
            }
        });
    }



    public void setOnChange(OnChange l) {
        listener = l;
    }

    public int getCurrent() {
        return currentIndex;
    }

    private void layoutSlider() {
        int w = getWidth();
        if (w <= 0 || count <= 0) return;
        int tabW = w / count;
        ViewGroup.LayoutParams lp = slider.getLayoutParams();
        if (lp.width != tabW) {
            lp.width = tabW;
            slider.setLayoutParams(lp);
        }
        apply();
    }

    /**
     * 选中某个 tab：press（胀大变形）→ 移动 → 逼近目标后 release 恢复。
     * **只有这一个入口会回调 onChange** —— 保证视觉选中与业务状态永远同源。
     */
    public void selectTo(int index) {
        if (index < 0 || index >= count) return;
        boolean changed = (index != currentIndex);
        currentIndex = index;
        press();
        valueSpring.setTarget((float) index);
        pendingRelease = true;
        startLoop();
        if (changed && listener != null) {
            listener.onChange(index);
        }
    }

    private void press() {
        pressSpring.setTarget(1f);
        scaleXSpring.setTarget(PRESSED_SCALE);
        scaleYSpring.setTarget(PRESSED_SCALE);
        startLoop();
    }

    /** 松手：等位置逼近目标后才回落形状（对应原项目 release 的 awaitFrame + 阈值等待） */
    private void release() {
        pendingRelease = true;
        offsetSpring.setTarget(0f);
        velocitySpring.setTarget(0f);
        startLoop();
    }

    private void checkRelease() {
        if (!pendingRelease) return;
        float range = Math.max(1f, (float) (count - 1));
        float threshold = range * 0.025f;
        if (Math.abs(valueSpring.getValue() - valueSpring.getTarget()) < threshold) {
            pressSpring.setTarget(0f);
            scaleXSpring.setTarget(1f);
            scaleYSpring.setTarget(1f);
            pendingRelease = false;
        }
    }

    // ---- 手势 ----
    //
    // 【曾经的状态不一致 bug】
    //   旧实现是"两条路"：
    //     A. 按在滑块上 → 父容器拦截 → onTouchEvent → 只有这条路会回调 onChange
    //     B. 按在别的 tab 上 → 不拦截 → 子 TextView 的 onClick → selectTo()，
    //        **而 selectTo 当初没有回调 onChange**
    //   结果：走 B 时滑块动了（视觉选中变了），但 MainActivity 的 mode 没变
    //   —— 这就是"按钮显示批量，界面还是单图"。
    //   连点时更容易触发，因为滑块正在移动，命中范围在变，两条路会随机切换。
    //
    // 【修法】只用一条路：父容器接管**全部**触摸（DOWN 一律拦截），
    //   抬起时若没超过滑动阈值就当点击，按 x 坐标直接算出目标 tab ——
    //   与滑块当前动画位置无关，所以连点也不会算错。

    // 【按住时长按/拖动时页面会跟着滚】
    //   控件放在 ScrollView 里。ScrollView 的 onInterceptTouchEvent 在 MOVE
    //   超过 touchSlop 就会把事件抢走开始滚动，同时给本控件发 ACTION_CANCEL。
    //   于是"按住按钮手抖一下"= 页面翻页 + 按压被取消。
    //   解法是 DOWN 时 requestDisallowInterceptTouchEvent(true)：整个按压期间
    //   祖先容器不得拦截，MOVE 全部归控件自己（正好用于拖动滑块）。
    //   UP / CANCEL 再恢复，否则页面以后就再也滚不动了。
    private void setScrollLock(boolean locked) {
        // 从自己往上逐级请求，避免中间还夹着别的 ViewGroup 时漏掉
        android.view.ViewParent p = getParent();
        while (p != null) {
            p.requestDisallowInterceptTouchEvent(locked);
            p = p.getParent();
        }
    }

    private float downX = 0;
    private float downY = 0;
    private boolean moved = false;
    private final float touchSlop = android.view.ViewConfiguration.get(getContext())
            .getScaledTouchSlop();

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        // 一律接管：避免子 View 的 onClick 与父容器手势并存导致状态分叉
        return ev.getAction() == MotionEvent.ACTION_DOWN || dragging;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        int w = getWidth();
        if (w <= 0 || count <= 0) return false;
        float tabW = (float) w / count;

        switch (ev.getAction()) {
            case MotionEvent.ACTION_DOWN:
                dragging = true;
                moved = false;
                downX = ev.getX();
                downY = ev.getY();
                lastTouchX = ev.getX();
                lastValueTime = System.nanoTime();
                lastValueSample = valueSpring.getValue();
                // 整个按压期间锁住页面滚动（含长按放大后拖动）
                setScrollLock(true);
                press();
                return true;

            case MotionEvent.ACTION_MOVE:
                if (!dragging) return false;
                if (!moved) {
                    float dist = Math.abs(ev.getX() - downX) + Math.abs(ev.getY() - downY);
                    if (dist > touchSlop) moved = true;
                }
                float dx = ev.getX() - lastTouchX;
                lastTouchX = ev.getX();
                // 累积位移到 target：跟手且不受弹簧滞后影响
                float target = valueSpring.getTarget() + dx / tabW;
                target = Math.max(0f, Math.min(count - 1, target));
                valueSpring.setTarget(target);
                // 容器整体跟随位移
                offsetSpring.setTarget(offsetSpring.getTarget() + dx);
                startLoop();
                return true;

            case MotionEvent.ACTION_UP:
                if (!dragging) return false;
                dragging = false;
                setScrollLock(false);           // 恢复页面滚动
                int idx;
                if (moved) {
                    // 拖动：吸附到最近的位置
                    float v = valueSpring.getValue();
                    idx = Math.round(v);
                } else {
                    // 点击：直接按抬起时的 x 算 —— 不看滑块动画位置，连点也不会错
                    idx = (int) Math.floor(ev.getX() / tabW);
                }
                idx = Math.max(0, Math.min(count - 1, idx));
                selectTo(idx);
                release();
                return true;

            case MotionEvent.ACTION_CANCEL:
                // 被系统手势/父容器打断（现在已加锁，正常不会发生）。
                // 关键：CANCEL 的坐标不可信，不能拿它去算目标 tab 误选，
                // 直接弹回当前选中项，并恢复页面滚动，避免锁死。
                if (!dragging) return false;
                dragging = false;
                setScrollLock(false);
                valueSpring.setTarget((float) currentIndex);
                offsetSpring.setTarget(0f);
                velocitySpring.setTarget(0f);
                release();
                return true;
        }
        return super.onTouchEvent(ev);
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        // 切后台时若 UP/CANCEL 丢失，锁会残留在祖先 ScrollView 上，
        // 回来后整页都滚不动。这里做局部兜底（只管本控件，不碰其它按钮）。
        if (visibility != VISIBLE && dragging) {
            setScrollLock(false);
            dragging = false;
            valueSpring.setTarget((float) currentIndex);
            offsetSpring.setTarget(0f);
            velocitySpring.setTarget(0f);
            release();
        }
        super.onWindowVisibilityChanged(visibility);
    }

    // ---- 每帧驱动 ----

    private void startLoop() {
        Choreographer.getInstance().removeFrameCallback(this);
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        boolean busy = false;

        float dt = 0.016f;
        if (lastFrameNanos != 0) {
            dt = (frameTimeNanos - lastFrameNanos) / 1_000_000_000f;
            if (dt <= 0f) dt = 0.016f;
            if (dt > 0.064f) dt = 0.064f;   // 限幅：防止掉帧时数值爆炸
        }
        lastFrameNanos = frameTimeNanos;

        // 拖拽中估算速度 → 交给速度弹簧（欠阻尼，松手会回弹）
        if (dragging) {
            long now = System.nanoTime();
            float dv = valueSpring.getValue() - lastValueSample;
            float dsec = (now - lastValueTime) / 1_000_000_000f;
            if (dsec > 0.0005f) {
                float instVelocity = dv / dsec;
                velocitySpring.setTarget(instVelocity);
            }
            lastValueTime = now;
            lastValueSample = valueSpring.getValue();
        }

        busy |= !valueSpring.step(dt);
        busy |= !velocitySpring.step(dt);
        busy |= !pressSpring.step(dt);
        busy |= !scaleXSpring.step(dt);
        busy |= !scaleYSpring.step(dt);
        busy |= !offsetSpring.step(dt);

        checkRelease();
        apply();

        if (busy || dragging) {
            Choreographer.getInstance().postFrameCallback(this);
        } else {
            lastFrameNanos = 0;
        }
    }

    /** 把弹簧值换算成滑块与容器的实际变换 */
    private void apply() {
        int w = getWidth();
        if (w <= 0 || count <= 0 || slider == null) return;
        float tabW = (float) w / count;

        // 容器整体跟随：4dp * sign(f) * EaseOut(|f|)
        float f = offsetSpring.getValue() / Math.max(1f, w);
        f = Math.max(-1f, Math.min(1f, f));
        float panelOffset = (4f * getResources().getDisplayMetrics().density)
                * Math.signum(f) * easeOut(Math.abs(f));

        // 形变：速度越快越"拉长压扁"。
        // 【这里刻意不照搬原项目公式】原版把速度符号直接编进缩放系数，
        // 结果往右拉长、往左缩短；纵向系数又太小，往左只剩"整体变小"。
        // 改成 |v| 决定拉伸量（左右对称），符号决定支点方向，见 LiquidShape。
        LiquidShape.Result shape = LiquidShape.compute(
                velocitySpring.getValue(),
                scaleXSpring.getValue(),
                scaleYSpring.getValue());

        // 支点偏离中心会让缩放后的 bounding box 平移。GlassCardView 用
        // getLocationOnScreen + getGlobalVisibleRect 取变换后的左上角，
        // 所以 offset 会自动跟上；shader 内 uScale 仍按"中心缩放"近似，
        // 满速时残余偏差约 0.055×滑块宽（几 px），折射里看不出来。
        slider.setPivotX(slider.getWidth() * shape.pivotFrac);
        slider.setPivotY(slider.getHeight() * 0.5f);
        slider.setTranslationX(valueSpring.getValue() * tabW + panelOffset);
        slider.setScaleX(shape.scaleX);
        slider.setScaleY(shape.scaleY);
        tabRow.setTranslationX(panelOffset);

        // 关键：translation/scale 只改 RenderNode 的变换矩阵，
        // **不会触发 onDraw**。若不手动 invalidate，shader 里的 offset uniform
        // 就一直停在旧值 —— 表现为"滑块滑到右边了，里面的背景还是左边的"。
        slider.invalidate();

        for (int i = 0; i < count; i++) {
            boolean sel = (i == currentIndex);
            // selected 语义交给 AdaptiveText：选中项底下是白玻璃滑块 → 自动转深字
            AdaptiveText.setDesired(tabs[i], sel ? 0xFFFFFFFF : 0xB3FFFFFF);
            tabs[i].getPaint().setFakeBoldText(sel);
            tabs[i].invalidate();
        }
    }

    /** 供 AdaptiveText 估算选中项的表面色（白色玻璃滑块） */
    public boolean isTabSelected(int index) {
        return index == currentIndex;
    }

    /** Compose 的 EaseOut = CubicBezierEasing(0, 0, 0.58, 1) */
    private static float easeOut(float x) {
        return cubicBezierY(x, 0f, 0f, 0.58f, 1f);
    }

    /**
     * 求三次贝塞尔在给定 x 处的 y。
     * P0=(0,0), P3=(1,1)，所以 x(t)、y(t) 只由 x1,y1,x2,y2 决定。
     * 先用二分求 t（够用且不会发散），再算 y。
     */
    private static float cubicBezierY(float x, float x1, float y1, float x2, float y2) {
        if (x <= 0f) return 0f;
        if (x >= 1f) return 1f;
        float lo = 0f, hi = 1f, t = x;
        for (int i = 0; i < 20; i++) {
            float cx = bez(t, x1, x2);
            if (cx < x) lo = t; else hi = t;
            t = (lo + hi) * 0.5f;
        }
        return bez(t, y1, y2);
    }

    /** 一维三次贝塞尔：B(t) = 3(1-t)²t*P1 + 3(1-t)t²*P2 + t³ */
    private static float bez(float t, float p1, float p2) {
        float mt = 1f - t;
        return 3f * mt * mt * t * p1 + 3f * mt * t * t * p2 + t * t * t;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        post(new Runnable() {
            @Override
            public void run() {
                layoutSlider();
            }
        });
    }

    @Override
    protected void onDetachedFromWindow() {
        Choreographer.getInstance().removeFrameCallback(this);
        // 兜底：Activity 重建 / 控件被移除时，别把滚动锁永久留在祖先上
        setScrollLock(false);
        dragging = false;
        super.onDetachedFromWindow();
    }
}
