/*
 * Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 * 许可证全文见根目录 LICENSE。
 */

package com.tomato.app;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Choreographer;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 小番茄混淆 —— 原生版（无 WebView）。
 *
 * 渲染：AGSL RuntimeShader（API 33+），玻璃效果由 Android 直接画，
 *       不经过浏览器引擎。用户设备是 Android 15（API 35），AGSL 可用。
 * 算法：Shuffle.java，从原网页 CPU 路径逐行移植，已通过可逆性验证。
 * 并发：Processor 用 4 线程，每张图一个任务（整图置换算法无法按条带切分）。
 */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 1001;

    private final Handler main = new Handler(Looper.getMainLooper());

    private GlassBackdropView backdrop;
    private FrameLayout root;
    private LinearLayout content;

    private LiquidSegmentedControl modeSwitch;
    private GlassSpinner algoSpinner;
    private GlassSpinner formatSpinner;
    private EditText seedEdit;
    private EditText roundEdit;
    private EditText recipeEdit;
    private TextView hintText;
    private TextView paramError;
    private TextView statusText;
    private View progressBar;
    private View progressFill;
    private ImageView singlePreview;
    private TextView singleInfo;
    private final java.util.List<TextView> actionButtons = new java.util.ArrayList<>();
    private LinearLayout batchList;
    private LinearLayout singleArea;
    private TextView modeFab;

    private int algoIndex = 0;
    private int formatIndex = 0;
    private int mode = 0;               // 0=单图 1=批量

    /** 置换模式：默认兼容老版；关掉后用标准 mulberry32（大图完整打乱） */
    private boolean compatMode = true;
    private TextView compatBtn;
    private TextView compatHint;

    private Bitmap currentBitmap;
    private final List<Processor.Item> batchItems = new ArrayList<>();

    // ---- 分批「添加图片」----
    // 相册单次最多 100 张，用户需要多次选图**累积到同一个列表**，一起打包。
    // 旧实现每次选图都 clearAll() + batchItems.clear()，直接覆盖上一次的选择。
    private final java.util.Set<String> addedUris = new java.util.HashSet<>();
    private final java.util.LinkedList<List<Uri>> importQueue = new java.util.LinkedList<>();
    private boolean importRunning = false;   // 批与批串行，保证顺序 = 选择顺序
    /** 只在「清空 / 单图换图」时自增，用来作废在飞的导入结果；追加选图不自增 */
    private volatile int importGeneration = 0;

    private boolean glassOn = true;
    private int glassMode = 0;          // 0=玻璃 1=亚克力
    private boolean shaderDisabled = false;   // 崩溃自愈：关掉全屏背景 shader


    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // ---- 崩溃自愈 ----
        // GPU 驱动层的 native 崩溃，Java 的 try-catch 抓不到。
        // 只能用"上次是否活过启动确认期"来判断：
        // 启动时先标记 pending，活过 4 秒再清除；下次启动若发现 pending 还在，
        // 说明上次崩了 → 自动关闭折射，保证至少能打开用。
        final android.content.SharedPreferences prefs =
                getSharedPreferences("glass", MODE_PRIVATE);
        boolean crashedLastTime = prefs.getBoolean("pending", false);
        if (crashedLastTime) {
            // 分两级降级：先只关卡片折射（背景玻璃保留），
            // 若还崩（说明连背景 shader 都不行），下次再关背景。
            int level = prefs.getInt("level", 0) + 1;
            prefs.edit().putInt("level", level).apply();
            if (level >= 2) {
                shaderDisabled = true;
                Toast.makeText(this, "上次启动异常，已切换为静态背景",
                        Toast.LENGTH_LONG).show();
            } else {
                GlassCardView.setRefractionDisabled(true);
                Toast.makeText(this, "上次启动异常，已关闭卡片折射（背景玻璃保留）",
                        Toast.LENGTH_LONG).show();
            }
        }
        prefs.edit().putBoolean("pending", true).apply();
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                prefs.edit().putBoolean("pending", false).apply();
            }
        }, 4000);

        // 上次崩过就把堆栈显示出来 —— 省得再靠猜
        final String crash = TomatoApp.lastCrash(getApplication());
        if (crash != null) {
            showCrashDialog(crash);
        }

        // 置换模式持久化：用户切到精确模式后，下次打开不能悄悄变回兼容，
        // 否则按旧配方码去解会变成"一半噪声"
        compatMode = getSharedPreferences("recipe", MODE_PRIVATE)
                .getBoolean("compatible", true);

        setupWindow();
        buildUI();
        if (shaderDisabled) backdrop.setShaderDisabled(true);
        backdrop.start();
    }

    // ===================== 窗口 =====================

    private void setupWindow() {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            w.setDecorFitsSystemWindows(false);
        } else {
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            w.setNavigationBarContrastEnforced(false);
        }
        // 【顶部灰底的第二层来源】
        //   API 30+ 在 setDecorFitsSystemWindows(false) 且状态栏透明时，
        //   系统会自动加一层半透明对比度 scrim，保证白色图标在任意背景上可见。
        //   之前只关了导航栏的，状态栏漏了 —— 于是顶部留了一块灰。
        //   显式关掉，让玻璃背景真正铺到状态栏下面。
        //   （老版用的是 windowLightStatusBar=true，系统走浅色栏路径不加 scrim，
        //    所以没暴露；新版深色主题必须自己关。）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            w.setStatusBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams p = w.getAttributes();
            p.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(p);
        }
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
    }

    // ===================== UI =====================

    private void buildUI() {
        backdrop = new GlassBackdropView(this);
        backdrop.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF0A0C14);
        root.addView(backdrop);

        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        scroll.setClipToPadding(false);
        // 滑块按下会放大到 78dp（超出容器 64dp），父级不能裁剪它
        scroll.setClipChildren(false);
        // 滚动会改变卡片在窗口中的位置，而滚动不触发 onDraw ——
        // 不手动 invalidate 的话，折射采样的 offset 会停在旧位置
        scroll.getViewTreeObserver().addOnScrollChangedListener(
                new android.view.ViewTreeObserver.OnScrollChangedListener() {
                    @Override
                    public void onScrollChanged() {
                        GlassCardView.invalidateAll();
                    }
                });

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(12), dp(16), dp(120));
        content.setClipChildren(false);
        scroll.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll);

        // ---- 标题 ----
        TextView title = new TextView(this);
        title.setText("小番茄混淆");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        AdaptiveText.setDesired(title, Color.WHITE);
        title.getPaint().setFakeBoldText(true);
        title.setPadding(0, dp(28), 0, dp(2));
        content.addView(title);

        TextView sub = new TextView(this);
        sub.setText("本地处理 · 不联网 · 可逆置换");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        AdaptiveText.setDesired(sub, 0xB3FFFFFF);
        sub.setPadding(0, 0, 0, dp(14));
        content.addView(sub);

        // ---- 模式切换 ----
        modeSwitch = new LiquidSegmentedControl(this, new String[]{"单图模式", "批量模式"});
        FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(64));
        mlp.topMargin = dp(0);
        content.addView(modeSwitch, mlp);
        modeSwitch.setOnChange(new LiquidSegmentedControl.OnChange() {
            @Override
            public void onChange(int index) {
                mode = index;
                refreshModeViews();
            }
        });
        space(dp(14));

        // ---- 参数卡片 ----
        LinearLayout card = card();
        content.addView(card, lp(0));

        algoSpinner = addSpinner(card, "混淆算法", RecipeCode.LABELS, 0,
                new GlassSpinner.OnSelect() {
                    @Override
                    public void onSelect(int index, String value) {
                        algoIndex = index;
                        updateHint();
                        updateRecipe();
                    }
                });

        LinearLayout seedRow = row(card, "密码 / 种子");
        seedEdit = new EditText(this);
        seedEdit.setHint("可选；同种子才能精确解回");
        // hint 颜色由 AdaptiveText 按背景对比度统一给出
        AdaptiveText.setDesired(seedEdit, Color.WHITE);
        seedEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        seedEdit.setSingleLine(true);
        seedEdit.setBackground(GlassSpinner.rounded(0x1AFFFFFF, 0x3DFFFFFF, dp(11)));
        seedEdit.setPadding(dp(12), dp(11), dp(12), dp(11));
        seedEdit.addTextChangedListener(new SimpleWatcher() {
            @Override
            public void after() {
                updateRecipe();
            }
        });
        seedRow.addView(seedEdit, lp(0));

        LinearLayout roundRow = row(card, "轮数");
        roundEdit = new EditText(this);
        roundEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        roundEdit.setText("1");
        AdaptiveText.setDesired(roundEdit, Color.WHITE);
        roundEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        roundEdit.setSingleLine(true);
        roundEdit.setBackground(GlassSpinner.rounded(0x1AFFFFFF, 0x3DFFFFFF, dp(11)));
        roundEdit.setPadding(dp(12), dp(11), dp(12), dp(11));
        roundEdit.addTextChangedListener(new SimpleWatcher() {
            @Override
            public void after() {
                updateRecipe();
            }
        });
        roundRow.addView(roundEdit, lp(0));

        formatSpinner = addSpinner(card, "导出格式", RecipeCode.FORMAT_LABELS, 0,
                new GlassSpinner.OnSelect() {
                    @Override
                    public void onSelect(int index, String value) {
                        formatIndex = index;
                    }
                });

        paramError = new TextView(this);
        paramError.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        AdaptiveText.setDesired(paramError, 0xFFFF9A9A);
        paramError.setPadding(0, dp(4), 0, 0);
        paramError.setVisibility(View.GONE);
        card.addView(paramError);

        hintText = new TextView(this);
        hintText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        AdaptiveText.setDesired(hintText, 0xB3FFFFFF);
        hintText.setLineSpacing(dp(2), 1.25f);
        hintText.setPadding(0, dp(8), 0, 0);
        card.addView(hintText);

        space(dp(14));

        // ---- 配方码 ----
        LinearLayout recipeCard = card();
        content.addView(recipeCard, lp(0));
        recipeCard.addView(label("配方码"));
        recipeEdit = new EditText(this);
        AdaptiveText.setDesired(recipeEdit, Color.WHITE);
        recipeEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        recipeEdit.setSingleLine(true);
        recipeEdit.setBackground(GlassSpinner.rounded(0x1AFFFFFF, 0x3DFFFFFF, dp(11)));
        recipeEdit.setPadding(dp(12), dp(11), dp(12), dp(11));
        recipeCard.addView(recipeEdit, lp(0));

        LinearLayout recipeBtns = new LinearLayout(this);
        recipeBtns.setOrientation(LinearLayout.HORIZONTAL);
        recipeBtns.setPadding(0, dp(8), 0, 0);
        recipeCard.addView(recipeBtns);
        recipeBtns.addView(button("应用配方码", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyRecipe();
            }
        }), lp(1f, 0));

        // ---- 置换模式 ----
        // 默认兼容模式：复刻老版 mulberry32 的精度退化，与网页版互通。
        // 精确模式：标准 mulberry32，大图完整打乱，但大图不与老版互通。
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setPadding(0, dp(12), 0, 0);
        recipeCard.addView(modeRow);
        TextView modeLabel = label("置换模式");
        modeLabel.setPadding(0, 0, dp(10), 0);   // 覆盖 label() 的下 padding
        modeLabel.setGravity(Gravity.CENTER_VERTICAL);
        modeRow.addView(modeLabel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT, 0f));

        compatBtn = button("", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                compatMode = !compatMode;
                getSharedPreferences("recipe", MODE_PRIVATE)
                        .edit().putBoolean("compatible", compatMode).apply();
                refreshCompatUi();
                updateRecipe();
                toast(compatMode ? "已切回兼容老版" : "已切到标准置换（大图不与网页版互通）");
            }
        });
        compatBtn.setPadding(dp(10), 0, dp(10), 0);
        modeRow.addView(compatBtn, new LinearLayout.LayoutParams(
                0, dp(36), 1f));

        compatHint = new TextView(this);
        compatHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        AdaptiveText.setDesired(compatHint, 0x99FFFFFF);
        compatHint.setLineSpacing(dp(2), 1.2f);
        compatHint.setPadding(0, dp(6), 0, 0);
        recipeCard.addView(compatHint);

        refreshCompatUi();

        space(dp(14));

        // ---- 单图区 ----
        singleArea = new LinearLayout(this);
        singleArea.setOrientation(LinearLayout.VERTICAL);
        content.addView(singleArea);

        // 预览区：折射卡片（与其它卡片一致）
        LinearLayout previewCard = card();
        singleArea.addView(previewCard, lp(0));
        singlePreview = new ImageView(this);
        singlePreview.setAdjustViewBounds(true);
        singlePreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        singlePreview.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(220)));
        previewCard.addView(singlePreview);
        singleInfo = new TextView(this);
        singleInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        AdaptiveText.setDesired(singleInfo, 0xB3FFFFFF);
        singleInfo.setPadding(0, dp(8), 0, 0);
        singleInfo.setText("还没有图片");
        previewCard.addView(singleInfo);

        // ---- 批量列表 ----
        batchList = new LinearLayout(this);
        batchList.setOrientation(LinearLayout.VERTICAL);
        content.addView(batchList, lp(0));

        space(dp(14));

        // ---- 进度 ----
        // 轨道和填充叠在同一个 FrameLayout 里：填充宽度按比例改，轨道铺满
        FrameLayout progressWrap = new FrameLayout(this);
        progressWrap.setLayoutParams(lp(0));
        progressWrap.setVisibility(View.GONE);

        View track = new View(this);
        track.setBackground(GlassSpinner.rounded(0x18FFFFFF, 0x00000000, dp(2)));
        progressWrap.addView(track, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(4)));

        progressFill = new View(this);
        GradientDrawable pg = new GradientDrawable();
        pg.setColor(0xFF4DA3FF);
        pg.setCornerRadius(dp(2));
        progressFill.setBackground(pg);
        progressWrap.addView(progressFill, new FrameLayout.LayoutParams(0, dp(4)));

        progressBar = progressWrap;      // 统一控制显隐
        content.addView(progressWrap);

        statusText = new TextView(this);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        AdaptiveText.setDesired(statusText, 0xB3FFFFFF);
        statusText.setPadding(0, dp(8), 0, 0);
        statusText.setVisibility(View.GONE);
        content.addView(statusText);

        space(dp(14));

        // ---- 操作按钮 ----
        // 批量模式下是「追加」：多次选图累积到同一列表，一起打包 ZIP。
        // 相册单次通常限 100 张，所以这个语义很重要。
        content.addView(primaryButton("添加图片", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickImages();
            }
        }), lp(0));

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setPadding(0, dp(8), 0, 0);
        content.addView(row1, lp(0));
        row1.addView(registerAction(button("混淆", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runProcess("encode");
            }
        })), lp(1f, 0));
        row1.addView(registerAction(button("解混淆", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runProcess("decode");
            }
        })), lp(1f, dp(8)));

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setPadding(0, dp(8), 0, 0);
        content.addView(row2, lp(0));
        row2.addView(registerAction(button("保存结果", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveResult();
            }
        })), lp(1f, 0));
        row2.addView(registerAction(button("打包 ZIP", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveZip();
            }
        })), lp(1f, dp(8)));
        row2.addView(button("清空", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                clearAll();
            }
        }), lp(1f, dp(8)));

        TextView foot = new TextView(this);
        foot.setText("8 种算法全部内置，与原网页配方码互通。\n"
                + "相册单次最多选 100 张时，可反复点「添加图片」，全部一起打包。\n"
                + "图片仅在本地处理。");
        foot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        AdaptiveText.setDesired(foot, 0x80FFFFFF);
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(0, dp(20), 0, dp(8));
        content.addView(foot);

        // ---- 玻璃模式切换（右下）----
        modeFab = new TextView(this);
        modeFab.setText("玻璃");
        modeFab.setGravity(Gravity.CENTER);
        AdaptiveText.setDesired(modeFab, Color.WHITE);
        modeFab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        modeFab.setBackground(GlassSpinner.rounded(0x26FFFFFF, 0x59FFFFFF, dp(18)));
        modeFab.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cycleGlass();
            }
        });
        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(dp(64), dp(36));
        flp.gravity = Gravity.BOTTOM | Gravity.END;
        flp.rightMargin = dp(16);
        flp.bottomMargin = dp(72);
        root.addView(modeFab, flp);

        setContentView(root);

        // ---- 自适应文字对比度 ----
        // 背景是程序化渐变且三团光晕会缓慢移动，文字不能钉死成白色：
        // 把整棵视图树交给 AdaptiveText 托管，由它按各自底下的表面色算黑白字。
        AdaptiveText.setFrame(new AdaptiveText.Frame() {
            @Override public float timeSeconds() {
                return (System.nanoTime() - GlassBackdropView.getStartNanos(backdrop))
                        / 1_000_000_000f;
            }
            @Override public int screenWidth() {
                return getResources().getDisplayMetrics().widthPixels;
            }
            @Override public int screenHeight() {
                return getResources().getDisplayMetrics().heightPixels;
            }
            @Override public boolean glassOn() { return glassOn; }
            @Override public boolean acrylic() { return glassMode == 1; }
        });
        AdaptiveText.attach(root);
        startTextLoop();

        updateHint();
        updateRecipe();
        refreshModeViews();
        applyGlass();
    }

    /**
     * 文字颜色刷新循环：与背景动画同源于 Choreographer，但降到 ~150ms 一次。
     * 光晕移动很慢，这个频率足够；每次只是几十个 View 的纯算术，无 GPU 回读。
     */
    private final Choreographer.FrameCallback textLoop =
            new Choreographer.FrameCallback() {
                private long last = 0;

                @Override
                public void doFrame(long frameTimeNanos) {
                    Choreographer.getInstance().postFrameCallback(this);
                    if (frameTimeNanos - last < 150_000_000L) return;
                    last = frameTimeNanos;
                    AdaptiveText.update();
                }
            };

    private void startTextLoop() {
        Choreographer.getInstance().removeFrameCallback(textLoop);
        Choreographer.getInstance().postFrameCallback(textLoop);
    }

    // ===================== UI 工具 =====================

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private LinearLayout.LayoutParams lp(int topMargin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = topMargin;
        return p;
    }

    private LinearLayout.LayoutParams lp(float weight, int leftMargin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                0, dp(44), weight);
        p.leftMargin = leftMargin;
        return p;
    }

    private void space(int h) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, h));
        content.addView(v);
    }

    /**
     * 卡片容器：真·折射玻璃。
     * 注入背景 shader 作为 content，卡片会**扭曲它盖住的背景**；
     * AGSL 不可用时自动降级为半透明白卡片。
     */
    private GlassCardView card() {
        GlassCardView c = new GlassCardView(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(14), dp(14), dp(14), dp(14));
        c.setRadius(18f);
        c.setRefraction(28f, 42f, 0.35f, 1.5f);
        return c;
    }

    /** 虚线圆角边框 —— 用于空态占位，明确表示"这里可以放东西" */
    private GradientDrawable dashed(int fill, int stroke, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setStroke(Math.max(1, (int) (radius / 10)), stroke,
                radius * 0.55f, radius * 0.45f);
        d.setCornerRadius(radius);
        return d;
    }

    private TextView label(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        AdaptiveText.setDesired(t, 0xCCFFFFFF);
        t.setPadding(0, 0, 0, dp(6));
        return t;
    }

    private LinearLayout row(LinearLayout parent, String text) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.VERTICAL);
        r.setPadding(0, dp(10), 0, 0);
        r.addView(label(text));
        parent.addView(r);
        return r;
    }

    private GlassSpinner addSpinner(LinearLayout parent, String text, String[] items,
                                    int sel, GlassSpinner.OnSelect cb) {
        LinearLayout r = row(parent, text);
        GlassSpinner s = new GlassSpinner(this);
        s.setItems(items, sel);
        s.setOnSelect(cb);
        r.addView(s, lp(0));
        return s;
    }

    private TextView button(String text, View.OnClickListener cb) {
        // 照示例 ButtonsContent.kt 的第一个「Transparent Liquid Button」：
        // 胶囊 + 12/24dp 薄透镜折射 + 边缘亮线，不叠表面色。
        // 返回类型仍是 TextView，所有调用点（setText / setEnabled / setAlpha）不变。
        LiquidButtonView b = new LiquidButtonView(this);
        b.setLiquidStyle(LiquidButtonView.STYLE_TRANSPARENT, 0);
        b.setText(text);
        b.setGravity(Gravity.CENTER);
        AdaptiveText.setDesired(b, Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setOnClickListener(cb);
        return b;
    }

    /** 登记需要按"是否有图"置灰的按钮 */
    private TextView registerAction(TextView b) {
        actionButtons.add(b);
        return b;
    }

    /** 没有图片、或正在导入时把处理/保存类按钮置灰，避免只对半批图跑了处理 */
    private void refreshButtons() {
        boolean has = ((mode == 0) ? (currentBitmap != null) : !batchItems.isEmpty())
                && !isImporting();
        for (TextView b : actionButtons) {
            b.setEnabled(has);
            b.setAlpha(has ? 1f : 0.38f);
        }
    }

    private TextView primaryButton(String text, View.OnClickListener cb) {
        // 照示例 ButtonsContent.kt 的「Tinted Liquid Button」：
        // tint = 0xFF0088FF，Hue 混合 + 75% 覆盖，白字。
        LiquidButtonView b = new LiquidButtonView(this);
        b.setLiquidStyle(LiquidButtonView.STYLE_TINTED, 0xFF0088FF);
        b.setText(text);
        b.setGravity(Gravity.CENTER);
        AdaptiveText.setDesired(b, Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.getPaint().setFakeBoldText(true);
        b.setPadding(0, dp(13), 0, dp(13));
        b.setOnClickListener(cb);
        return b;
    }

    private static class SimpleWatcher implements android.text.TextWatcher {
        @Override
        public void beforeTextChanged(CharSequence s, int start, int count, int after) {
        }

        @Override
        public void onTextChanged(CharSequence s, int start, int before, int count) {
        }

        @Override
        public void afterTextChanged(android.text.Editable s) {
            after();
        }

        public void after() {
        }
    }

    // ===================== 交互 =====================

    private void refreshModeViews() {
        singleArea.setVisibility(mode == 0 ? View.VISIBLE : View.GONE);
        batchList.setVisibility(mode == 1 ? View.VISIBLE : View.GONE);
        statusText.setText(mode == 1
                ? (batchItems.isEmpty()
                    ? "还没有添加图片 · 可分批添加，一起打包 ZIP"
                    : batchItems.size() + " 张待处理 · 可继续添加")
                : "");
        statusText.setVisibility(mode == 1 ? View.VISIBLE : View.GONE);
        refreshButtons();
    }

    private void updateHint() {
        String[] hints = {
                "Gilbert 曲线原版：像素沿空间填充曲线重排，速度快。",
                "蛇形扫描：按奇偶行来回遍历像素后偏移置换。",
                "Z-order 曲线：按 Morton 顺序遍历像素再置换，更碎片化。",
                "分块打乱：按 32×32 图块重排，抗压缩性较好。",
                "RGB 通道混淆：交换颜色通道并做行偏移，最快。",
                "密码像素打乱：用密码生成随机像素映射；解混淆必须同一密码。",
                "轻度混淆：组合大图块重排与通道交换，保留较多局部结构。",
                "强混合：组合 Gilbert、分块、RGB 和 Z-order 多阶段处理。"
        };
        hintText.setText(hints[algoIndex]);
    }

    private Shuffle.Recipe currentRecipe() {
        String algo = RecipeCode.ALGORITHMS[algoIndex];
        int rounds = 1;
        try {
            rounds = Integer.parseInt(roundEdit.getText().toString().trim());
        } catch (Exception ignored) {
        }
        rounds = Math.min(5, Math.max(1, rounds));
        String seed = seedEdit.getText().toString().trim();
        return new Shuffle.Recipe(algo, rounds, seed, compatMode);
    }

    /** 刷新置换模式按钮与说明。默认兼容模式 */
    private void refreshCompatUi() {
        if (compatBtn == null) return;
        if (compatMode) {
            compatBtn.setText("兼容老版（默认）");
            compatHint.setText("与网页版完全互通。大图沿用老版的随机数序列（与标准算法分叉），打乱强度不变。");
        } else {
            compatBtn.setText("标准置换（新版）");
            compatHint.setText("标准 mulberry32，跨实现可复现。大图与网页版不互通，请用本版按同一配方码解开。");
        }
    }

    private void updateRecipe() {
        Shuffle.Recipe r = currentRecipe();
        recipeEdit.setText(RecipeCode.toCode(
                r.algorithm, r.rounds, r.seedText, r.compatible));
        if (RecipeCode.REQUIRES_SEED[algoIndex] && r.seedText.isEmpty()) {
            paramError.setText("密码像素打乱需要填写密码 / 种子，解混淆时也要用同一个。");
            paramError.setVisibility(View.VISIBLE);
        } else {
            paramError.setVisibility(View.GONE);
        }
    }

    private void applyRecipe() {
        RecipeCode.Parsed p = RecipeCode.parse(recipeEdit.getText().toString());
        if (p == null) {
            toast("配方码无法识别");
            return;
        }
        algoIndex = RecipeCode.indexOf(p.algorithm);
        algoSpinner.setItems(RecipeCode.LABELS, algoIndex);
        seedEdit.setText(p.seedText);
        roundEdit.setText(String.valueOf(p.rounds));
        // 模式随码恢复：精确模式的码带第 5 段，不解出来就会用错置换表
        compatMode = p.compatible;
        getSharedPreferences("recipe", MODE_PRIVATE)
                .edit().putBoolean("compatible", compatMode).apply();
        refreshCompatUi();
        updateRecipe();          // 回填规范化后的码
        updateHint();
        toast(compatMode ? "已应用配方（兼容老版）" : "已应用配方（标准置换）");
    }

    private void pickImages() {
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.setType("image/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        if (mode == 1) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(Intent.createChooser(i, "添加图片"), REQ_PICK);
        } catch (Exception e) {
            toast("无法打开选择器");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return;

        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            int n = data.getClipData().getItemCount();
            for (int i = 0; i < n; i++) uris.add(data.getClipData().getItemAt(i).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;

        if (mode == 0) {
            // 单图只有一张，替换当前预览即可。
            // 【不能调 clearAll()】那会回收批量列表、删除缓存文件 ——
            // 用户先选了一批图，切到单图换一张，再切回来就全没了。
            clearSingleOnly();
            Bitmap b = loadBitmap(uris.get(0));
            if (b != null) {
                currentBitmap = b;
                singlePreview.setImageBitmap(b);
                singleInfo.setText(b.getWidth() + " × " + b.getHeight());
                refreshButtons();
            } else {
                toast("无法读取这张图片");
            }
            return;
        }
        enqueueBatchImport(uris);
    }

    /** 只清当前单图预览，不动批量列表与缓存 */
    private void clearSingleOnly() {
        currentBitmap = null;
        singlePreview.setImageBitmap(null);
        singleInfo.setText("还没有图片");
    }

    // ===================== 分批添加图片 =====================

    /**
     * 把新选的一批 Uri **追加**进导入队列，而不是覆盖已有选择。
     *
     * 【为什么需要队列】相册单次选取有上限（常见 100 张），用户要分多次选。
     * 若每批各开一个 2 路线程池并发跑，两批回调顺序会乱，列表顺序就不再等于
     * 选择顺序；而且同时 4 路拷贝大文件也没有收益。所以批内 2 路并发、
     * 批与批之间串行排队，顺序严格等于用户选图的先后。
     *
     * 【去重】按 Uri 字符串跳过已在列表里的图。分批时很容易和上一批重叠，
     * 静默加进去会让 ZIP 里多出重复文件。占位在入队时就写入，
     * 所以同一批内部的重复 Uri 也会被跳过；导入失败时再把占位退回，
     * 让用户下次能重试那一张。
     */
    private void enqueueBatchImport(List<Uri> uris) {
        List<Uri> fresh = new ArrayList<>();
        int dup = 0;
        for (Uri u : uris) {
            String key = u.toString();
            if (addedUris.contains(key)) {
                dup++;
                continue;
            }
            addedUris.add(key);
            fresh.add(u);
        }
        if (fresh.isEmpty()) {
            toast("这 " + dup + " 张已经在列表里了");
            return;
        }
        final int dupFinal = dup;

        synchronized (importQueue) {
            importQueue.add(fresh);
            if (importRunning) {
                statusText.setVisibility(View.VISIBLE);
                statusText.setText("已排队，当前 " + batchItems.size() + " 张 …");
                refreshButtons();       // 导入期间处理类按钮保持置灰
                return;
            }
            importRunning = true;
        }
        if (dupFinal > 0) toast("跳过 " + dupFinal + " 张重复图片");
        startNextImportBatch();
    }

    private boolean isImporting() {
        synchronized (importQueue) {
            return importRunning;
        }
    }

    /** 取队列里的下一批；队列空则收尾并恢复按钮 */
    private void startNextImportBatch() {
        List<Uri> next;
        synchronized (importQueue) {
            if (importQueue.isEmpty()) {
                importRunning = false;
                next = null;
            } else {
                next = importQueue.removeFirst();
            }
        }
        if (next == null) {
            // 用 refreshModeViews 统一收口：空列表显示「还没有添加图片」，
            // 非空显示「N 张待处理」，并刷新按钮可用态
            refreshModeViews();
            return;
        }
        runImportBatch(next);
    }

    /**
     * 导入一批：后台并发 + 零解码拷贝。
     *
     * 每张只是 64KB 缓冲的字节拷贝 + 96px 缩略图，2 路并发，UI 实时显示进度。
     * 结果**追加**到 batchItems，不清空、不调 Processor.clear() ——
     * 否则前几批的缓存文件会被删掉，打包时全丢。
     */
    private void runImportBatch(final List<Uri> uris) {
        final int gen = importGeneration;      // 追加选图不自增，只有「清空」才作废在飞结果
        final int total = uris.size();
        final int already = batchItems.size();
        // 用数组按原顺序收集，避免并发导致批内顺序错乱
        final Processor.Item[] results = new Processor.Item[total];
        final AtomicInteger done = new AtomicInteger(0);
        final AtomicInteger okCount = new AtomicInteger(0);
        final ExecutorService imp = Executors.newFixedThreadPool(2);
        final List<Future<?>> futures = new ArrayList<>(total);

        statusText.setVisibility(View.VISIBLE);
        statusText.setText("正在添加 0/" + total + "（已有 " + already + " 张）…");
        refreshButtons();

        for (int i = 0; i < total; i++) {
            final int idx = i;
            final Uri u = uris.get(i);
            futures.add(imp.submit(new Runnable() {
                @Override
                public void run() {
                    Processor.Item it = null;
                    try {
                        it = Processor.importUri(MainActivity.this, u,
                                nameOf(u), orientationOf(u), getContentResolver());
                    } catch (Throwable ignored) {
                    }
                    results[idx] = it;
                    if (it != null) okCount.incrementAndGet();
                    final int d = done.incrementAndGet();
                    // 节流：每 4 张或最后一张刷一次 UI
                    if (d % 4 == 0 || d == total) {
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                if (gen == importGeneration) {
                                    statusText.setText("正在添加 " + d + "/" + total
                                            + "（已有 " + batchItems.size() + " 张）…");
                                }
                            }
                        });
                    }
                }
            }));
        }

        // 等待整批完成再一次性重建列表（避免边导入边重绘几百次）
        new Thread(new Runnable() {
            @Override
            public void run() {
                for (Future<?> f : futures) {
                    try { f.get(); } catch (Throwable ignored) {}
                }
                imp.shutdown();
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen == importGeneration) {
                            int ok = 0;
                            for (int i = 0; i < total; i++) {
                                Processor.Item it = results[i];
                                if (it != null) {
                                    batchItems.add(it);      // 追加，不覆盖
                                    ok++;
                                } else {
                                    // 读取失败：退回 Uri 占位，允许下次重新添加
                                    addedUris.remove(uris.get(i).toString());
                                }
                            }
                            rebuildBatchList();
                            int failed = total - ok;
                            toast("已添加 " + ok + " 张，共 " + batchItems.size() + " 张"
                                    + (failed > 0 ? "（" + failed + " 张读取失败）" : ""));
                        }
                        startNextImportBatch();     // 继续跑排队的下一批 / 收尾
                    }
                });
            }
        }, "import-waiter").start();
    }

    private String nameOf(Uri uri) {
        String n = null;
        Cursor c = null;
        try {
            c = getContentResolver().query(uri,
                    new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                n = c.getString(0);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        if (n == null || n.isEmpty()) n = "image_" + System.currentTimeMillis();
        return n;
    }

    /** 读取图片的 EXIF 方向（用 MediaStore 的 ORIENTATION 字段，零依赖） */
    private int orientationOf(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri,
                    new String[]{MediaStore.Images.Media.ORIENTATION}, null, null, null);
            if (c != null && c.moveToFirst()) return c.getInt(0);
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return 0;
    }

    private Bitmap loadBitmap(Uri uri) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            InputStream is = getContentResolver().openInputStream(uri);
            if (is == null) return null;
            BitmapFactory.decodeStream(is, null, bounds);
            is.close();

            int w = bounds.outWidth;
            int h = bounds.outHeight;
            if (w <= 0 || h <= 0) return null;

            int[] fit = Processor.fitSize(w, h);
            int targetW = fit[0];
            int targetH = fit[1];

            // 用 inSampleSize 先做整数降采样，避免一次性分配超大 Bitmap
            int sample = 1;
            while ((w / sample) > targetW * 2 && (h / sample) > targetH * 2) sample *= 2;

            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            InputStream is2 = getContentResolver().openInputStream(uri);
            if (is2 == null) return null;
            Bitmap raw = BitmapFactory.decodeStream(is2, null, opts);
            is2.close();
            if (raw == null) return null;

            Bitmap scaled = raw;
            if (raw.getWidth() != targetW || raw.getHeight() != targetH) {
                scaled = Bitmap.createScaledBitmap(raw, targetW, targetH, true);
                if (scaled != raw) raw.recycle();
            }

            int rot = orientationOf(uri);
            if (rot != 0) {
                Matrix m = new Matrix();
                m.postRotate(rot);
                Bitmap rotated = Bitmap.createBitmap(scaled, 0, 0,
                        scaled.getWidth(), scaled.getHeight(), m, true);
                if (rotated != scaled) scaled.recycle();
                scaled = rotated;
            }
            return scaled;
        } catch (Exception e) {
            return null;
        }
    }

    // ===================== 处理 =====================

    private void runProcess(String direction) {
        Shuffle.Recipe recipe = currentRecipe();
        if (RecipeCode.REQUIRES_SEED[algoIndex] && recipe.seedText.isEmpty()) {
            toast("请先填写密码 / 种子");
            return;
        }

        progressBar.setVisibility(View.VISIBLE);
        setProgress(0);

        if (mode == 0) {
            if (currentBitmap == null) {
                toast("请先添加图片");
                progressBar.setVisibility(View.GONE);
                return;
            }
            processSingle(recipe, direction);
        } else {
            if (batchItems.isEmpty()) {
                toast("请先添加图片");
                progressBar.setVisibility(View.GONE);
                return;
            }
            processBatch(recipe, direction);
        }
    }

    private void processSingle(final Shuffle.Recipe recipe, final String direction) {
        backdrop.setPaused(false);
        statusText.setVisibility(View.VISIBLE);
        statusText.setText("处理中…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Bitmap src = currentBitmap;
                    final int w = src.getWidth();
                    final int h = src.getHeight();
                    int[] px = new int[w * h];
                    src.getPixels(px, 0, w, 0, 0, w, h);
                    long t0 = System.currentTimeMillis();
                    int[] out = Shuffle.run(px, w, h, recipe, direction, null);
                    final long ms = System.currentTimeMillis() - t0;
                    final Bitmap res = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    res.setPixels(out, 0, w, 0, 0, w, h);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            currentBitmap = res;
                            singlePreview.setImageBitmap(res);
                            singleInfo.setText(w + " × " + h + " · " + ms + "ms");
                            setProgress(1);
                            statusText.setText("完成，用时 " + ms + "ms");
                        }
                    });
                } catch (final Throwable t) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            statusText.setText("处理失败：" + t.getMessage());
                        }
                    });
                }
            }
        }).start();
    }

    private void processBatch(final Shuffle.Recipe recipe, final String direction) {
        backdrop.setPaused(true);
        statusText.setVisibility(View.VISIBLE);
        statusText.setText("处理中…");
        Processor.run(this, batchItems, recipe, direction,
                new Processor.Callback() {
                    @Override
                    public void onItemDone(final int index, final Processor.Item item) {
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                updateBatchItem(index);
                            }
                        });
                    }

                    @Override
                    public void onProgress(final int done, final int total) {
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                setProgress((float) done / total);
                                statusText.setText("正在处理 " + done + "/" + total);
                            }
                        });
                    }

                    @Override
                    public void onAllDone(final int ok, final int failed, final long elapsed) {
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                backdrop.setPaused(false);
                                setProgress(1);
                                statusText.setText(ok + "/" + batchItems.size()
                                        + " 张成功，用时 " + (elapsed / 1000) + "s"
                                        + (failed > 0 ? ("，失败 " + failed) : ""));
                                toast("处理完成：" + ok + " 张");
                            }
                        });
                    }
                });
    }

    private void setProgress(float ratio) {
        int full = content.getWidth() - content.getPaddingLeft() - content.getPaddingRight();
        if (full <= 0) return;
        int w = Math.max(0, Math.min(full, (int) (full * ratio)));
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) progressFill.getLayoutParams();
        p.width = w;
        progressFill.setLayoutParams(p);
    }

    // ===================== 批量列表 =====================

    private void rebuildBatchList() {
        batchList.removeAllViews();
        for (int i = 0; i < batchItems.size(); i++) {
            batchList.addView(makeBatchItem(i), lp(dp(8)));
        }
    }

    private void updateBatchItem(int index) {
        if (index >= batchList.getChildCount()) return;
        View v = batchList.getChildAt(index);
        if (v == null) return;
        Processor.Item item = batchItems.get(index);
        TextView status = (TextView) v.getTag();
        if (status != null) {
            status.setText(item.status + (item.note.isEmpty() ? "" : " · " + item.note));
            AdaptiveText.setDesired(status, item.failed ? 0xFFFF9A9A : 0xB3FFFFFF);
        }
    }

    private View makeBatchItem(final int index) {
        final Processor.Item item = batchItems.get(index);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(10), dp(10), dp(10), dp(10));
        GradientDrawable g = new GradientDrawable();
        g.setColor(0x14FFFFFF);
        g.setStroke(1, 0x33FFFFFF);
        g.setCornerRadius(dp(14));
        row.setBackground(g);

        ImageView thumb = new ImageView(this);
        thumb.setLayoutParams(new LinearLayout.LayoutParams(dp(46), dp(46)));
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (item.thumb != null) {
            thumb.setImageBitmap(item.thumb);
        }
        row.addView(thumb);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(10);
        textCol.setLayoutParams(tlp);

        TextView name = new TextView(this);
        name.setText(item.name);
        AdaptiveText.setDesired(name, Color.WHITE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        name.setSingleLine(true);
        textCol.addView(name);

        TextView status = new TextView(this);
        status.setText(item.status);
        AdaptiveText.setDesired(status, 0xB3FFFFFF);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        textCol.addView(status);
        row.setTag(status);
        row.addView(textCol);

        TextView remove = new TextView(this);
        remove.setText("移除");
        AdaptiveText.setDesired(remove, 0xFF9A9AFF);
        remove.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        remove.setPadding(dp(8), dp(4), dp(4), dp(4));
        remove.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (index < batchItems.size()) {
                    Processor.Item gone = batchItems.remove(index);
                    // 移除了就允许再次添加同一张图
                    if (gone != null && gone.sourceUri != null) addedUris.remove(gone.sourceUri);
                    rebuildBatchList();
                    statusText.setText(batchItems.size() + " 张待处理");
                    refreshButtons();
                }
            }
        });
        row.addView(remove);
        return row;
    }

    // ===================== 保存 =====================

    private void saveResult() {
        if (mode == 0) {
            if (currentBitmap == null) {
                toast("没有可保存的图片");
                return;
            }
            int n = saveBitmap(currentBitmap, "已处理_" + System.currentTimeMillis());
            toast(n > 0 ? "已保存到相册目录" : "保存失败");
        } else {
            // 结果已落盘，逐张读入再转存相册，避免一次性加载所有结果
            statusText.setVisibility(View.VISIBLE);
            statusText.setText("正在保存…");
            final List<Processor.Item> ready = new ArrayList<>();
            for (Processor.Item item : batchItems) {
                if (item.outFile != null && item.outFile.exists()) ready.add(item);
            }
            if (ready.isEmpty()) {
                toast("还没有已完成的图片");
                return;
            }
            new Thread(new Runnable() {
                @Override
                public void run() {
                    int ok = 0;
                    for (Processor.Item item : ready) {
                        Bitmap b = BitmapFactory.decodeFile(item.outFile.getAbsolutePath());
                        if (b == null) continue;
                        if (saveBitmap(b, baseName(item.name) + "_已处理") > 0) ok++;
                        b.recycle();
                    }
                    final int n = ok;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            statusText.setText("已保存 " + n + " 张到 相册/TomatoShuffle");
                            toast("已保存 " + n + " 张");
                        }
                    });
                }
            }).start();
        }
    }

    private String baseName(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private int saveBitmap(Bitmap bmp, String name) {
        try {
            String ext = RecipeCode.FORMATS[formatIndex];
            String mime = "png".equals(ext) ? "image/png"
                    : ("jpeg".equals(ext) ? "image/jpeg" : "image/webp");
            Bitmap.CompressFormat cf = "png".equals(ext)
                    ? Bitmap.CompressFormat.PNG
                    : ("jpeg".equals(ext) ? Bitmap.CompressFormat.JPEG
                    : Bitmap.CompressFormat.WEBP);
            String fileName = name + "." + ("jpeg".equals(ext) ? "jpg" : ext);

            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
            cv.put(MediaStore.Images.Media.MIME_TYPE, mime);
            cv.put(MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/TomatoShuffle");
            cv.put(MediaStore.Images.Media.IS_PENDING, 1);

            Uri uri = getContentResolver().insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) return 0;
            OutputStream os = getContentResolver().openOutputStream(uri);
            if (os == null) return 0;
            boolean ok = bmp.compress(cf, 95, os);
            os.flush();
            os.close();
            cv.clear();
            cv.put(MediaStore.Images.Media.IS_PENDING, 0);
            getContentResolver().update(uri, cv, null, null);
            return ok ? 1 : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private void saveZip() {
        List<Processor.Item> ready = new ArrayList<>();
        for (Processor.Item item : batchItems) {
            if (item.outFile != null && item.outFile.exists()) ready.add(item);
        }
        if (ready.isEmpty()) {
            toast("没有已完成的图片可打包");
            return;
        }
        final List<Processor.Item> items = ready;
        statusText.setVisibility(View.VISIBLE);
        statusText.setText("正在打包…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String name = "小番茄混淆_批量_" + System.currentTimeMillis() + ".zip";
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    cv.put(MediaStore.Downloads.MIME_TYPE, "application/zip");
                    cv.put(MediaStore.Downloads.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS + "/TomatoShuffle");
                    cv.put(MediaStore.Downloads.IS_PENDING, 1);
                    Uri uri = getContentResolver().insert(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) {
                        fail("无法创建文件");
                        return;
                    }
                    OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os == null) {
                        fail("无法写入");
                        return;
                    }
                    ZipOutputStream zos = new ZipOutputStream(os);
                    byte[] buf = new byte[65536];
                    int n = 0;
                    // 相册/微信导出的图常同名，ZipEntry 重名会直接抛异常导致打包失败。
                    // 用 used 集合给重名项加序号。
                    java.util.Set<String> used = new java.util.HashSet<>();
                    for (Processor.Item item : items) {
                        String base = baseName(item.name);
                        String entry = base;
                        int k = 2;
                        while (!used.add(entry)) entry = base + "_" + (k++);
                        // outFile 实际是 PNG（混淆结果是噪声，必须无损才能解回去），
                        // 条目扩展名要与真实内容一致
                        zos.putNextEntry(new ZipEntry(entry + ".png"));
                        // 从磁盘流式拷入，不把整张图读进内存
                        java.io.FileInputStream fis =
                                new java.io.FileInputStream(item.outFile);
                        int len;
                        while ((len = fis.read(buf)) > 0) zos.write(buf, 0, len);
                        fis.close();
                        zos.closeEntry();
                        n++;
                    }
                    zos.finish();
                    zos.close();
                    cv.clear();
                    cv.put(MediaStore.Downloads.IS_PENDING, 0);
                    getContentResolver().update(uri, cv, null, null);
                    done("已打包 " + n + " 张到 下载/TomatoShuffle");
                } catch (final Exception e) {
                    fail(String.valueOf(e.getMessage()));
                }
            }

            private void fail(final String msg) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        statusText.setText("打包失败：" + msg);
                        toast("打包失败：" + msg);
                    }
                });
            }

            private void done(final String msg) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        statusText.setText(msg);
                        toast(msg);
                    }
                });
            }
        }).start();
    }

    private void clearAll() {
        // 作废所有在飞 / 排队的导入：不清掉的话，用户点「清空」后
        // 旧批次回调仍会把图片加回来，看起来像清空没生效
        importGeneration++;
        synchronized (importQueue) {
            importQueue.clear();
        }
        addedUris.clear();

        // 缩略图是 Bitmap，得显式回收；290 张虽只有几 MB，
        // 但反复选图不清会一直累积在 native 堆里
        for (Processor.Item it : batchItems) {
            if (it.thumb != null && !it.thumb.isRecycled()) it.thumb.recycle();
            it.thumb = null;
        }
        batchItems.clear();
        batchList.removeAllViews();
        currentBitmap = null;
        singlePreview.setImageBitmap(null);
        singleInfo.setText("还没有图片");
        progressBar.setVisibility(View.GONE);
        // 原图与结果都在缓存目录，清空时一并释放，避免反复选图把磁盘塞满
        Processor.clear(this);
        refreshModeViews();
    }

    // ===================== 玻璃模式 =====================

    private void cycleGlass() {
        // 玻璃 → 亚克力 → 关 → 玻璃
        if (!glassOn) {
            glassOn = true;
            glassMode = 0;
        } else if (glassMode == 0) {
            glassMode = 1;
        } else {
            glassOn = false;
        }
        applyGlass();
        // 表面色整个变了（彩色玻璃 ↔ 纯色），迟滞状态必须清掉立刻重判
        AdaptiveText.refreshNow();
    }

    private void applyGlass() {
        if (!glassOn) {
            backdrop.setVisibility(View.GONE);
            backdrop.stop();
            // 关键：折射 shader 内置了 bg() 函数，**不依赖背景 View 是否可见**。
            // 只隐藏背景 View 的话，卡片仍会自己算出彩色背景 ——
            // 这就是"特效关了框里还有背景"的原因。必须一并禁用卡片折射。
            GlassCardView.setRefractionDisabled(true);
            stopCardLoop();
            modeFab.setText("特效关");
            root.setBackgroundColor(0xFF11131A);
            return;
        }
        GlassCardView.setRefractionDisabled(false);
        backdrop.setVisibility(View.VISIBLE);
        backdrop.start();
        backdrop.setMode(glassMode == 1
                ? GlassBackdropView.Mode.ACRYLIC
                : GlassBackdropView.Mode.GLASS);
        modeFab.setText(glassMode == 1 ? "亚克力" : "玻璃");
        root.setBackgroundColor(0xFF0A0C14);
        startCardLoop();
        if (!backdrop.isShaderOk()) {
            toast("设备不支持 AGSL，已用静态背景");
        }
    }

    /** 把上次的崩溃堆栈弹出来，方便定位 */
    private void showCrashDialog(String text) {
        try {
            android.app.AlertDialog.Builder b =
                    new android.app.AlertDialog.Builder(this);
            b.setTitle("上次崩溃的堆栈");
            b.setMessage(text);
            b.setPositiveButton("知道了", null);
            b.setNeutralButton("复制", new android.content.DialogInterface.OnClickListener() {
                @Override
                public void onClick(android.content.DialogInterface d, int w) {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager)
                                    getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText(
                                "crash", TomatoApp.lastCrash(getApplication())));
                        toast("已复制");
                    }
                }
            });
            b.show();
        } catch (Throwable ignored) {
            // 弹窗失败也不能影响启动
        }
    }

    /**
     * 背景动画每帧变化时，卡片折射也要跟着重绘 ——
     * 否则背景在动、卡片里的折射内容却是静止的。
     * 与背景同为 30fps，够用且省电。
     */
    private final Choreographer.FrameCallback cardLoop =
            new Choreographer.FrameCallback() {
                private long last = 0;

                @Override
                public void doFrame(long frameTimeNanos) {
                    if (!glassOn) return;      // 特效关就停
                    Choreographer.getInstance().postFrameCallback(this);
                    if (frameTimeNanos - last < 33_000_000L) return;
                    last = frameTimeNanos;
                    GlassCardView.invalidateAll();
                }
            };

    private void startCardLoop() {
        Choreographer.getInstance().removeFrameCallback(cardLoop);
        Choreographer.getInstance().postFrameCallback(cardLoop);
    }

    private void stopCardLoop() {
        Choreographer.getInstance().removeFrameCallback(cardLoop);
        GlassCardView.invalidateAll();     // 最后刷一次，确保切到降级外观
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        backdrop.stop();
        Choreographer.getInstance().removeFrameCallback(textLoop);
        AdaptiveText.setFrame(null);
        super.onDestroy();
    }
}
