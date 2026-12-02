/*
 * Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 * 许可证全文见根目录 LICENSE。
 */

package com.tomato.app;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.TextView;

/**
 * 自绘下拉选择框。
 *
 * 为什么不用 Spinner：系统 Spinner 的弹出层样式由 ROM 决定，
 * 在玻璃界面上很割裂，而且无法定制圆角/材质。
 *
 * 面板用 PopupWindow 挂在锚点下方，位置不够时自动翻到上方。
 */
public class GlassSpinner extends TextView {

    public interface OnSelect {
        void onSelect(int index, String value);
    }

    private String[] items;
    private int selected = 0;
    private OnSelect listener;
    private PopupWindow popup;

    public GlassSpinner(Context c) {
        super(c);
        init();
    }

    private void init() {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        AdaptiveText.setDesired(this, 0xFFFFFFFF);
        setPadding(dp(12), dp(11), dp(12), dp(11));
        setSingleLine(true);
        setBackground(rounded(0x1AFFFFFF, 0x3DFFFFFF, dp(11)));
        setCompoundDrawablePadding(dp(8));
        setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                show();
            }
        });
    }

    public void setItems(String[] items, int selected) {
        this.items = items;
        this.selected = Math.max(0, Math.min(items.length - 1, selected));
        refreshText();
    }

    private void refreshText() {
        // 尾部三角提示这是可展开的下拉，否则看起来就是个普通按钮
        setText(items[selected] + "  ▾");
    }

    public int getSelected() {
        return selected;
    }

    public void setOnSelect(OnSelect l) {
        listener = l;
    }

    private void show() {
        if (items == null || items.length == 0) return;
        Context c = getContext();

        // 面板用 GlassCardView —— 与页面其它卡片同一套折射，
        // 不再是一块"板正"的纯色矩形
        final GlassCardView panel = new GlassCardView(c);
        panel.setRadius(18f);
        panel.setRefraction(26f, 40f, 0.3f, 1.4f);
        // 折射若不可用（部分 GPU 或 PopupWindow 未硬件加速），
        // 必须有个够深的底，否则白色文字浮在浅色玻璃上会看不清
        panel.setFallbackTint(0xEE14161E);

        ListView list = new ListView(c);
        // 背景透明：让折射层透出来
        list.setBackgroundColor(Color.TRANSPARENT);
        list.setDividerHeight(dp(4));          // 项间留空隙，不要挤成一整块
        list.setPadding(dp(7), dp(7), dp(7), dp(7));
        list.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        list.setVerticalScrollBarEnabled(false);
        panel.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final ArrayAdapter<String> adapter = new ArrayAdapter<String>(c,
                android.R.layout.simple_list_item_1, items) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                tv.setPadding(dp(12), dp(10), dp(12), dp(10));
                tv.setSingleLine(true);
                // 选中项：半透明玻璃胶囊 + 细亮边，而不是实心色块
                tv.setBackground(rounded(position == selected ? 0x33FFFFFF : 0x14FFFFFF,
                        position == selected ? 0x8CFFFFFF : 0x26FFFFFF, dp(12)));
                // tag=Boolean 标记"这是下拉面板项 / 是否选中"，
                // AdaptiveText 据此把白玻璃胶囊算进表面色
                tv.setTag(Boolean.valueOf(position == selected));
                AdaptiveText.setDesired(tv,
                        position == selected ? 0xFFFFFFFF : 0xCCFFFFFF);
                tv.getPaint().setFakeBoldText(position == selected);
                return tv;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> parent, View view,
                                    int position, long id) {
                selected = position;
                refreshText();
                dismiss();
                if (listener != null) listener.onSelect(position, items[position]);
            }
        });

        int width = getWidth();
        int height = Math.min(dp(50 * items.length + 14), dp(330));
        popup = new PopupWindow(panel,
                width > 0 ? width : ViewGroup.LayoutParams.WRAP_CONTENT,
                height, true);
        popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                Color.TRANSPARENT));
        popup.setElevation(dp(14));
        popup.setOutsideTouchable(true);
        popup.setFocusable(true);

        int[] loc = new int[2];
        getLocationOnScreen(loc);
        int screenH = getResources().getDisplayMetrics().heightPixels;
        // 下方放不下就翻到上方
        boolean below = (loc[1] + getHeight() + height) < (screenH - dp(8));
        popup.showAtLocation(this, Gravity.NO_GRAVITY, loc[0],
                below ? (loc[1] + getHeight() + dp(4))
                      : Math.max(dp(8), loc[1] - height - dp(4)));

        // 展开动画：从锚点方向轻微缩放淡入，"板正"的菜单缺的就是这个
        panel.setAlpha(0f);
        panel.setScaleX(0.94f);
        panel.setScaleY(0.94f);
        // 用已知尺寸设支点，此时 panel 还没走完布局，getWidth() 会返回 0
        panel.setPivotX((width > 0 ? width : dp(200)) * 0.5f);
        panel.setPivotY(below ? 0f : height);
        panel.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(180)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f))
                .start();

        // 面板项刚创建时宽高还是 0，AdaptiveText 会跳过；布局完成后补一次
        panel.post(new Runnable() {
            @Override public void run() { AdaptiveText.update(); }
        });
    }

    private void dismiss() {
        if (popup != null && popup.isShowing()) popup.dismiss();
        popup = null;
    }

    // ---- 工具 ----

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    /** 半透明圆角背景 + 细边框 */
    static GradientDrawable rounded(int fill, int stroke, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setStroke(Math.max(1, (int) (radius / 8)), stroke);
        d.setCornerRadius(radius);
        return d;
    }

    public void setAccent(boolean on) {
        setBackground(rounded(on ? 0x33FFFFFF : 0x1AFFFFFF,
                on ? 0x66FFFFFF : 0x3DFFFFFF, dp(11)));
    }
}
