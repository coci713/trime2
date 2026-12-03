/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.theme;

import static com.osfans.trime.theme.ThemeManager.dp2px;

import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.fonts.Font;
import android.graphics.fonts.FontFamily;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;

import com.androlua.LuaBitmapDrawable;
import com.osfans.trime.Config;
import com.osfans.trime.util.Function;

import org.luaj.LuaTable;
import org.luaj.LuaValue;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

public class Style {

    private final LuaValue mTable;
    private final HashMap<String, Style> mStyleCache = new HashMap<>();
    private final HashMap<String, KeyStyle> mKeyStyleCache = new HashMap<>();

    public Style(LuaValue t) {
        mTable = t.isnil() ? new LuaTable() : t;
    }

    public Style(LuaValue t, Style def) {
        this(t);
        setStyle(def);
    }

    public void setMeta(LuaValue t) {
        LuaTable mt = new LuaTable();
        mt.set("__index", t);
        mTable.setmetatable(mt);
    }

    public void setStyle(Style t) {
        LuaTable mt = new LuaTable();
        mt.set("__index", t.getTable());
        mTable.setmetatable(mt);
    }

    public LuaValue getTable() {
        return mTable;
    }

    public int getColor(String key) {
        return getColor(key, 0);
    }

    /**
     * ★ 2026-11-04：background 允许写成渐变表 {colors={...}, angle=90}，
     * 此时老代码 optint() 会抛 LuaError（KeyboardPreview / getBackgroundColor 都会读它），
     * 所以统一兜底成默认值。
     */
    public int getColor(String key, int def) {
        try {
            return mTable.get(key).optint(def);
        } catch (Throwable ignore) {
            return def;
        }
    }

    public Drawable getDrawable(String key) {
        LuaValue v = mTable.get(key);
        float radiusPx = dp2px((float) mTable.get("corner_radius").optdouble(0f));
        if (v.isint()) {
            return createGradientDrawable(v.toint(),radiusPx,dp2px((float) mTable.get("stroke_width").optdouble(0)), mTable.get("stroke_color").optint(0));
        } else if (v.isstring()) {
            File file = Config.findStyleMedia(v.tojstring(), "images");
            if (file != null) return new LuaBitmapDrawable(file.getAbsolutePath());
        }
        return null;
    }

    public Drawable getDrawable(String key, int def) {
        LuaValue v = mTable.get(key);
        float radiusPx = dp2px((float) mTable.get("corner_radius").optdouble(0f));
        if (v.isint()) {
            return createGradientDrawable(v.toint(),radiusPx,dp2px((float) mTable.get("stroke_width").optdouble(0)), mTable.get("stroke_color").optint(0));
        } else if (v.isstring()) {
            File file = Config.findStyleMedia(v.tojstring(), "images");
            if (file != null) return new LuaBitmapDrawable(file.getAbsolutePath());
        }
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        try {
            drawable.setColor(v.optint(def));
        } catch (Throwable ignore) {
            drawable.setColor(def);
        }
        drawable.setCornerRadius(radiusPx);
        return drawable;
    }

    /**
     * ★ 2026-11-04：统一解析 background 的三种写法。
     * <ol>
     *   <li>数字（纯色）→ GradientDrawable；</li>
     *   <li>字符串 → 样式目录 / images 目录里的图片（老主题路径，保持兼容）；</li>
     *   <li>表 <code>{ colors = {0xAARRGGBB, ...}, angle = 90 }</code> → 渐变
     *       GradientDrawable（★ 新增，让「落日余晖」这类渐变键盘底不用图片）。</li>
     * </ol>
     * ⚠️ 本机 luaj 实测（LuaCheck.java）：{@code 0xFF882700} 是 {@code LuaInteger}，
     * 且 {@code isint()=true, isnumber()=true, isstring()=true} —— 数字也会
     * 被 {@code isstring()} 判为 true。所以<b>不能</b>用 {@code !isstring()} 排除数字，
     * 必须按具体类型（LuaInteger / LuaDouble / LuaString）判断，否则纯色 background
     * 会被当成图片文件名去找文件。
     */
    private Drawable drawableFrom(LuaValue v, float radiusPx, int def) {
        if (v == null || v.isnil()) return null;

        if (v.istable()) {
            LuaValue colors = v.get("colors");
            if (!colors.istable() || colors.length() < 2) return null;
            int[] arr = new int[colors.length()];
            for (int i = 0; i < arr.length; i++) arr[i] = colors.get(i + 1).optint(def);
            float angle = (float) v.get("angle").optdouble(90.0);
            GradientDrawable g = new GradientDrawable(orientationOf(angle), arr);
            g.setShape(GradientDrawable.RECTANGLE);
            g.setCornerRadius(radiusPx);
            return g;
        }

        if (v instanceof org.luaj.LuaInteger || v instanceof org.luaj.LuaDouble) {
            return createGradientDrawable(v.optint(def), radiusPx,
                    dp2px((float) mTable.get("stroke_width").optdouble(0)),
                    mTable.get("stroke_color").optint(0));
        }

        if (v instanceof org.luaj.LuaString) {
            File f = new File(Config.getStylePath(v.tojstring()));
            if (f.exists()) return new LuaBitmapDrawable(f.getAbsolutePath());
            f = new File(Config.getImagePath(v.tojstring()));
            if (f.exists()) return new LuaBitmapDrawable(f.getAbsolutePath());
        }
        return null;
    }

    /** 把 CyIME 的渐变角度（0=左→右，90=上→下，135=左上→右下）映射到 8 个方向。 */
    private static GradientDrawable.Orientation orientationOf(float angle) {
        float a = ((angle % 360f) + 360f) % 360f;
        if (a >= 67.5f && a < 112.5f) return GradientDrawable.Orientation.TOP_BOTTOM;
        if (a >= 247.5f && a < 292.5f) return GradientDrawable.Orientation.BOTTOM_TOP;
        if (a < 22.5f || a >= 337.5f) return GradientDrawable.Orientation.LEFT_RIGHT;
        if (a >= 157.5f && a < 202.5f) return GradientDrawable.Orientation.RIGHT_LEFT;
        if (a >= 112.5f && a < 157.5f) return GradientDrawable.Orientation.TL_BR;
        if (a >= 22.5f && a < 67.5f) return GradientDrawable.Orientation.BL_TR;
        if (a >= 202.5f && a < 247.5f) return GradientDrawable.Orientation.TR_BL;
        return GradientDrawable.Orientation.BR_TL;
    }

    // 提取公共方法
    private Drawable createGradientDrawable(int color, float radius, int strokeWidth, int strokeColor) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setColor(color);
        drawable.setCornerRadius(radius);

        // 添加边框逻辑
        if (strokeWidth > 0) {
            drawable.setStroke(strokeWidth, strokeColor);
        }

        return drawable;
    }

    public Style getStyle(String key) {
        Style style = mStyleCache.get(key);
        if (style == null) {
            style = new Style(mTable.get(key));
            mStyleCache.put(key, style);
        }
        return style;
    }
    public Style getStyle(int key) {
        Style style = mStyleCache.get(Integer.toString(key));
        if (style == null) {
            style = new Style(mTable.get(key+1));
            mStyleCache.put(Integer.toString(key), style);
        }
        return style;
    }
    public Style getStyle(String key, Style def) {
        if(TextUtils.isEmpty(key))
            return def;
        Style style = mStyleCache.get(key);
        if (style == null) {
            LuaValue v = mTable.get(key);
            if (!v.istable())
                return def;
            style = new Style(v, def);
            mStyleCache.put(key, style);
        }
        return style;
    }

    public KeyStyle getKeyStyle(String key){
        KeyStyle style = mKeyStyleCache.get(key);
        if (style == null) {
            LuaValue v = mTable.get(key);
            style = new KeyStyle(v);
            mKeyStyleCache.put(key, style);
        }
        return style;
    }

    public KeyStyle getKeyStyle(){
        String key="key";
        KeyStyle style = mKeyStyleCache.get(key);
        if (style == null) {
            LuaValue v = mTable.get(key);
            style = new KeyStyle(v);
            mKeyStyleCache.put(key, style);
        }
        return style;
    }

    public KeyStyle getKeyStyle(String key, KeyStyle def) {
        if(TextUtils.isEmpty(key))
            return def;
        KeyStyle style = mKeyStyleCache.get(key);
        if (style == null) {
            LuaValue v = mTable.get(key);
            if (!v.istable())
                return def;
            style = new KeyStyle(v, def);
            mKeyStyleCache.put(key, style);
        }
        return style;
    }


    public float getTextSize(int def) {
        return mTable.get("text_size").optint(def);
    }

    public int getTextColor(int def) {
        return mTable.get("text_color").optint(def);
    }

    public int getSize(String key, int def) {
        LuaValue o = mTable.get(key);
        if(!o.isint())
            return def;
        return dp2px(o.toint());
    }

    public Drawable getBackground(int def) {
        return getDrawable("background", def);
    }

    public int getBackgroundColor(int def) {
        return getColor("background", def);
    }

    public float getFloat(String key, float def) {
        return (float) mTable.get(key).optdouble(def);
    }

    public int getHeight(int def) {
        return getSize("height", def);
    }

    public int getWidth(int def) {
        return getSize("width", def);
    }

    public boolean hasKey(String key) {
        return !mTable.rawget(key).isnil();
    }

    public int getGravity(int def) {
        return parse(getString("gravity", ""), def);
    }
    public String getString(String key) {
        return mTable.get(key).optjstring("");
    }
    public String getString(String key, String def) {
        return mTable.get(key).optjstring(def);
    }

    // 建立字符串到常量值的映射表
    private static final Map<String, Integer> GRAVITY_MAP = new HashMap<>();

    static {
        GRAVITY_MAP.put("top", Gravity.TOP);
        GRAVITY_MAP.put("bottom", Gravity.BOTTOM);
        GRAVITY_MAP.put("left", Gravity.LEFT);
        GRAVITY_MAP.put("right", Gravity.RIGHT);
        GRAVITY_MAP.put("center", Gravity.CENTER);
        GRAVITY_MAP.put("center_vertical", Gravity.CENTER_VERTICAL);
        GRAVITY_MAP.put("center_horizontal", Gravity.CENTER_HORIZONTAL);
        GRAVITY_MAP.put("start", Gravity.START);
        GRAVITY_MAP.put("end", Gravity.END);
        // 可以根据需要继续添加 fill, clip_vertical 等
    }

    public static int parse(String gravityStr, int defaultGravity) {
        if (TextUtils.isEmpty(gravityStr)) return defaultGravity;

        int result = 0;
        // 支持类似 "center|bottom" 的写法
        String[] parts = gravityStr.toLowerCase().split("\\|");

        for (String part : parts) {
            String key = part.trim();
            if (GRAVITY_MAP.containsKey(key)) {
                result |= GRAVITY_MAP.get(key); // 按位或运算
            }
        }

        return result == 0 ? defaultGravity : result;
    }

    public LuaValue get(String key) {
        return mTable.get(key);
    }

    /**
     * ★★ 2026-10-25 本地定制：Typeface 全局缓存（按「字段名 + 字体文件名组合」）。
     *
     * <p>原实现每次调用都要 {@code new Font.Builder(ttf).build()} +
     * {@code Typeface.CustomFallbackBuilder.build()} —— 加载字体文件、构建回退链，
     * 单次几十毫秒。{@link KeyStyle#getFont()} 只在自己实例上缓存一次，而切换配色会
     * 产生 40 个新的 KeyStyle ⇒ 40 次字体构建（实测切一次配色 ~400ms 主要花在这）。
     *
     * <p>字体只跟「字体文件名组合」有关、与配色无关，所以可以跨 KeyStyle 复用。
     */
    private static final java.util.HashMap<String, Typeface> sFontCache = new java.util.HashMap<>();

    public Typeface getFont(String key) {
        LuaValue n = get(key);
        if (n.isnil()) {
            n = ThemeManager.getStyle().getStyle("keyboard").get(key);
            if (n.isnil())
                return Typeface.DEFAULT;
        }
        // 缓存键：字段名 + 实际取值（字符串，或表里的文件名序列）
        String cacheKey = null;
        try {
            StringBuilder sb = new StringBuilder(key).append('#');
            if (n.istable()) {
                for (int i = 1; i <= n.length(); i++)
                    sb.append(n.get(i).optjstring("")).append('|');
            } else {
                sb.append(n.optjstring(""));
            }
            cacheKey = sb.toString();
        } catch (Throwable ignore) {
        }
        if (cacheKey != null) {
            Typeface hit = sFontCache.get(cacheKey);
            if (hit != null) return hit;
        }
        Typeface result = buildFont(n);
        if (cacheKey != null && result != null) sFontCache.put(cacheKey, result);
        return result;
    }

    /** 真正构建 Typeface（字体文件加载 + 回退链），结果由 {@link #sFontCache} 缓存。 */
    private Typeface buildFont(LuaValue n) {
        if (n.istable()) {
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    ArrayList<FontFamily> lt = new ArrayList<>();
                    for (int i = 1; i <= n.length(); i++) {
                        try {
                            File f = new File(Config.getFontPath(n.get(i).optjstring("")));
                            if (f.exists())
                                lt.add(new FontFamily.Builder(new Font.Builder(f).build()).build());
                        } catch (Exception e) {
                            e.printStackTrace();
                        }
                    }
                    if (lt.isEmpty())
                        return Typeface.DEFAULT;
                    Typeface.CustomFallbackBuilder tf = new Typeface.CustomFallbackBuilder(lt.get(0));
                    for (int i = 1; i < lt.size(); i++) {
                        tf.addCustomFallback(lt.get(i));
                    }
                    return tf.build();
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
        String name = n.optjstring("");
        if (name != null) {
            try {
                File f = new File(Config.getFontPath(name));
                if (f.exists()) return Typeface.createFromFile(f);
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
        return Typeface.DEFAULT;
    }

    public int getInt(String s) {
        LuaValue i = get(s);
        if(i.isint())
            return i.toint();
        return 0;
    }
    public int getInt(String s,int def) {
        LuaValue i = get(s);
        if(i.isint())
            return i.toint();
        return def;
    }


    public boolean getBoolean(String s) {
        return get(s).optboolean(false);
    }
    public boolean getBoolean(String s,boolean def) {
        return get(s).optboolean(def);
    }

    public int getLength() {
        return mTable.length();
    }
}
