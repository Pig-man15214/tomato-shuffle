/*
 * Copyright 2026 由混元4和杨浩哲共同创作
 * SPDX-License-Identifier: Apache-2.0
 * 许可证全文见根目录 LICENSE。
 */

package com.tomato.app;

import android.util.Base64;

import java.nio.charset.StandardCharsets;

/**
 * 配方码：XFQ1.&lt;algorithm&gt;.&lt;rounds&gt;.&lt;base64url(seed)&gt;[.x]
 *
 * 【默认（4 段）】与老版网页格式**逐字一致**，网页生成的码直接粘过来就能用。
 * 【精确模式（5 段，末段 "x"）】使用标准 mulberry32 的置换表。
 *   老版 parseRecipeCode 严格要求 4 段，所以这种码在老版会显示"无法识别"——
 *   这是有意的：精确模式的大图老版本来就解不开，不该让人误以为能解。
 *
 * 【模式位为什么必须进配方码】
 *   不写进去的话，用户关掉 App 再打开就不知道该用哪个模式解 —— 尤其精确模式
 *   与兼容模式在大图上结果不同，猜错就是"解出一半噪声"。
 *   所以模式必须随码保存、随码恢复。
 *
 * 【尾部空段的坑】JS 的 split(".") 保留尾部空串，Java 的 split("\\.") 默认丢弃。
 *   空种子时码是 "XFQ1.password.1."，旧写法会得到 3 段直接判无效。
 *   这里统一用 split("\\.", -1) 保留空段。
 */
public final class RecipeCode {

    /** 精确模式标记（第 5 段） */
    public static final String EXACT_MARK = "x";

    public static final String[] ALGORITHMS = {
            "gilbert", "snake", "zorder", "block",
            "channel", "password", "light", "strong"
    };
    public static final String[] LABELS = {
            "Gilbert 曲线", "蛇形扫描", "Z-order 曲线", "分块打乱",
            "RGB 通道", "密码像素", "轻度混淆", "强混合"
    };
    /** 只有「密码像素」强制要求填种子（对应原版 requiresSeed） */
    public static final boolean[] REQUIRES_SEED = {
            false, false, false, false, false, true, false, false
    };

    public static final String[] FORMATS = {"png", "jpeg", "webp"};
    public static final String[] FORMAT_LABELS = {
            "PNG（无损）", "JPEG（小体积）", "WebP"
    };

    /** 兼容模式：与老版完全一致的 4 段码 */
    public static String toCode(String algorithm, int rounds, String seedText) {
        return toCode(algorithm, rounds, seedText, true);
    }

    public static String toCode(String algorithm, int rounds, String seedText,
                                boolean compatible) {
        String b64 = Base64.encodeToString(
                (seedText == null ? "" : seedText).getBytes(StandardCharsets.UTF_8),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        String code = "XFQ1." + algorithm + "." + rounds + "." + b64;
        return compatible ? code : code + "." + EXACT_MARK;
    }

    public static final class Parsed {
        public String algorithm;
        public int rounds;
        public String seedText;
        public boolean compatible = true;
    }

    /** 解析失败返回 null（格式不对、算法名不认识、种子不是合法 base64） */
    public static Parsed parse(String code) {
        if (code == null) return null;
        // -1 保留尾部空段：空种子时第 4 段是 ""
        String[] parts = code.trim().split("\\.", -1);
        if (parts.length != 4 && parts.length != 5) return null;
        if (!"XFQ1".equals(parts[0])) return null;
        boolean compatible = true;
        if (parts.length == 5) {
            if (!EXACT_MARK.equals(parts[4])) return null;   // 未知扩展，不猜
            compatible = false;
        }
        boolean known = false;
        for (String a : ALGORITHMS) {
            if (a.equals(parts[1])) { known = true; break; }
        }
        if (!known) return null;
        int rounds;
        try {
            rounds = Integer.parseInt(parts[2]);
        } catch (NumberFormatException e) {
            return null;
        }
        String seedText;
        try {
            byte[] bytes = Base64.decode(parts[3],
                    Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            seedText = new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
        Parsed p = new Parsed();
        p.algorithm = parts[1];
        p.rounds = Math.min(5, Math.max(1, rounds));
        p.seedText = seedText;
        p.compatible = compatible;
        return p;
    }

    public static int indexOf(String algorithm) {
        for (int i = 0; i < ALGORITHMS.length; i++) {
            if (ALGORITHMS[i].equals(algorithm)) return i;
        }
        return 0;
    }
}
