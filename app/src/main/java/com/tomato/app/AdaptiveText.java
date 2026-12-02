/*
 * Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 * 许可证全文见根目录 LICENSE。
 */

package com.tomato.app;

import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.EditText;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;

/**
 * 自适应文字对比度 —— Android 侧调度。
 *
 * 与老版 WebView 工程那套（5×5 采样平均亮度 >0.5 切黑字）相比有三点不同：
 *   1. **按控件所在地采样**，不是整屏一个平均值。三团光晕会移动，
 *      某个卡片可能正压在亮斑上，统一色必然有地方看不清
 *   2. **以"卡片"为采样单位**（anchor = 最近的 GlassCardView / 按钮自身），
 *      同一张卡片里的所有文字共用一个表面色 —— 不会逐字黑白乱跳，
 *      避免又变成用户嫌过的"字有好多种颜色"
 *   3. **真算 WCAG 对比度**，见 Contrast.java：选黑白中对比度更高者，
 *      再按层级反推不透明度，保证主 7:1 / 弱 4.5:1
 *
 * 【不碰的东西】不描边、不加投影、不改按钮背景/圆角、不改事件分发。
 * 文字颜色由这里统一托管：各处把 setTextColor(x) 改成 setDesired(v, x)，
 * x 仍表达原来的语义层级与色相，实际显示色由背景决定。
 *
 * 【迟滞】黑白翻转带 1.18 倍对比度差门槛，光晕缓缓移过临界点时不会来回闪。
 */
public final class AdaptiveText {

    private AdaptiveText() {}

    /** 由 MainActivity 提供，避免本类持有 Activity */
    public interface Frame {
        float timeSeconds();
        int screenWidth();
        int screenHeight();
        boolean glassOn();
        boolean acrylic();
    }

    private static Frame frame;

    private static final class Entry {
        final WeakReference<TextView> ref;
        int desired;                 // 原本想设的颜色（层级 + 色相）
        Boolean inkDark;             // 迟滞状态
        int lastText = Integer.MIN_VALUE;
        int lastHint = Integer.MIN_VALUE;

        Entry(TextView tv, int desired) {
            this.ref = new WeakReference<>(tv);
            this.desired = desired;
        }
    }

    private static final ArrayList<Entry> entries = new ArrayList<>();

    public static void setFrame(Frame f) {
        frame = f;
    }

    private static boolean isRegistered(TextView tv) {
        for (Entry e : entries) if (e.ref.get() == tv) return true;
        return false;
    }

    /**
     * 递归注册整棵视图树（动态创建的列表项、Popup 面板项也要各自调一次）。
     * 已托管的 View **不要**用 getCurrentTextColor() 覆盖 desired —— 那已经是
     * 自适应算出来的显示色，再存回去会把原始层级和色相丢掉。
     */
    public static void attach(View v) {
        if (v == null) return;
        if (v instanceof TextView) {
            TextView tv = (TextView) v;
            if (!isRegistered(tv)) setDesired(tv, tv.getCurrentTextColor());
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) attach(g.getChildAt(i));
        }
    }

    /** 设置"想显示的颜色"并托管；重复调用只更新语义，不会重复注册 */
    public static void setDesired(TextView tv, int color) {
        if (tv == null) return;
        for (Entry e : entries) {
            TextView got = e.ref.get();
            if (got == tv) {
                e.desired = color;
                applyOne(e, got);
                return;
            }
        }
        Entry e = new Entry(tv, color);
        entries.add(e);
        applyOne(e, tv);
    }

    /** 模式切换 / 特效开关后立刻重算，并清掉迟滞，免得沿用旧背景的判断 */
    public static void refreshNow() {
        for (Entry e : entries) e.inkDark = null;
        update();
    }

    /** 由 MainActivity 的文字循环限频调用（~150ms 一次） */
    public static void update() {
        if (frame == null) return;
        for (int i = entries.size() - 1; i >= 0; i--) {
            Entry e = entries.get(i);
            TextView tv = e.ref.get();
            if (tv == null) {
                entries.remove(i);       // 面板关闭 / 列表重建，自动回收
                continue;
            }
            applyOne(e, tv);
        }
    }

    private static void applyOne(Entry e, TextView tv) {
        Frame f = frame;
        if (f == null) return;
        int w = f.screenWidth(), h = f.screenHeight();
        if (w <= 0 || h <= 0) return;
        if (tv.getWidth() <= 0 || tv.getHeight() <= 0) return;   // 还没布局

        int surface = surfaceFor(tv, f, w, h);

        int best = Contrast.bestText(surface);
        boolean wantDark = (best == Contrast.INK);
        if (e.inkDark != null) {
            int cur = e.inkDark ? Contrast.INK : Contrast.WHITE;
            int other = e.inkDark ? Contrast.WHITE : Contrast.INK;
            float cCur = Contrast.ratio(surface, cur);
            float cOther = Contrast.ratio(surface, other);
            wantDark = (cOther > cCur * 1.18f) ? !e.inkDark : e.inkDark;
        }
        e.inkDark = wantDark;
        int chosen = wantDark ? Contrast.INK : Contrast.WHITE;

        int text = Contrast.resolve(surface, e.desired, chosen);
        if (differs(text, e.lastText)) {
            e.lastText = text;
            tv.setTextColor(text);
        }
        if (tv instanceof EditText) {
            // hint 用最低一档 4.5:1，仍由背景推导，不再写死 0x66FFFFFF
            int hint = Contrast.withMinContrast(surface, chosen, 4.5f);
            if (differs(hint, e.lastHint)) {
                e.lastHint = hint;
                ((EditText) tv).setHintTextColor(hint);
            }
        }
    }

    /**
     * 光晕移动很慢，次级文字每 150ms 只会变化极小的量。
     * 通道差 ≤3 就不重设颜色，避免整屏文字持续微重绘（也避免肉眼可见的呼吸感）。
     */
    private static boolean differs(int a, int b) {
        if (b == Integer.MIN_VALUE) return true;
        int dr = Math.abs(((a >> 16) & 0xFF) - ((b >> 16) & 0xFF));
        int dg = Math.abs(((a >> 8) & 0xFF) - ((b >> 8) & 0xFF));
        int db = Math.abs((a & 0xFF) - (b & 0xFF));
        return Math.max(dr, Math.max(dg, db)) > 3;
    }

    // ---------- 表面色估算 ----------

    /** 采样锚点：卡片 / 按钮 / 分段控件优先，保证同一块玻璃内文字同色 */
    private static View findAnchor(TextView tv) {
        if (tv instanceof LiquidButtonView || tv instanceof GlassSpinner) return tv;
        ViewParent p = tv.getParent();
        while (p instanceof View) {
            View v = (View) p;
            if (v instanceof GlassCardView || v instanceof LiquidSegmentedControl) return v;
            p = v.getParent();
        }
        return tv;
    }

    private static int surfaceFor(TextView tv, Frame f, int w, int h) {
        View anchor = findAnchor(tv);
        int[] loc = new int[2];
        anchor.getLocationOnScreen(loc);
        float u = (loc[0] + anchor.getWidth() * 0.5f) / w;
        float v = (loc[1] + anchor.getHeight() * 0.5f) / h;
        u = Math.max(0f, Math.min(1f, u));
        v = Math.max(0f, Math.min(1f, v));

        int base;
        if (!f.glassOn()) {
            // 特效关：root 纯色 + 卡片降级渐变
            base = 0xFF11131A;
        } else {
            base = Contrast.sampleBg(u, v, f.timeSeconds(), w / (float) h);
        }
        float glassWhite = !f.glassOn() ? 0.15f : (f.acrylic() ? 0.16f : 0.08f);
        int s = Contrast.mix(base, Contrast.WHITE, glassWhite);

        // 液态玻璃按钮：按它自己 onDrawSurface 的实际覆盖估算
        if (tv instanceof LiquidButtonView) {
            LiquidButtonView b = (LiquidButtonView) tv;
            switch (b.getLiquidStyle()) {
                case LiquidButtonView.STYLE_TINTED:
                    s = Contrast.mix(s, b.getTint(), 0.75f);   // Hue + 75% 同色覆盖
                    break;
                case LiquidButtonView.STYLE_SURFACE:
                    s = Contrast.mix(s, Contrast.WHITE, 0.30f);
                    break;
                default:
                    s = Contrast.mix(s, Contrast.WHITE, 0.10f);
                    break;
            }
        } else if (tv instanceof GlassSpinner) {
            s = Contrast.mix(s, Contrast.WHITE, 0.10f);
        }

        // 分段控件：tag=索引，选中项压在白色玻璃滑块上 → 该用深字
        Object tag = tv.getTag();
        if (tag instanceof Integer) {
            ViewParent p = tv.getParent();
            while (p instanceof View && !(p instanceof LiquidSegmentedControl)) p = p.getParent();
            if (p instanceof LiquidSegmentedControl) {
                boolean sel = ((LiquidSegmentedControl) p).isTabSelected((Integer) tag);
                s = Contrast.mix(s, Contrast.WHITE, sel ? 0.72f : 0.04f);
            }
        } else if (tag instanceof Boolean) {
            // 下拉面板项：tag=是否选中，胶囊是 0x33FFFFFF 白玻璃
            s = Contrast.mix(s, Contrast.WHITE, ((Boolean) tag) ? 0.20f : 0.08f);
        }
        return s;
    }

    /** 仅供调试：当前注册的文字数 */
    public static int registeredCount() {
        int n = 0;
        for (Entry e : entries) if (e.ref.get() != null) n++;
        return n;
    }

}
