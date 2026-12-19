package com.osfans.trime.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.View;
import android.widget.TextView;

/** Visual tokens for the launcher, independent of the active keyboard theme. */
public final class HomeAppearance {
    public final int page, surface, ink, muted, outline, accent, soft, success, successSurface;
    public final boolean dark;
    private final Context context;
    public HomeAppearance(Context context, boolean dynamic) {
        this.context = context;
        dark = (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        page = dark ? 0xff171e28 : 0xffeaf0fa;
        surface = dark ? 0xff26313f : 0xfffafcff;
        ink = dark ? 0xfff0f4fa : 0xff182230;
        muted = dark ? 0xffb7c3d3 : 0xff526176;
        outline = dark ? 0xff425064 : 0xffd7e0ee;
        accent = dynamic && Build.VERSION.SDK_INT >= 31 ? systemColor(dark ? "system_accent1_200" : "system_accent1_700", dark ? 0xffa9c7ff : 0xff245bb1) : dark ? 0xffa9c7ff : 0xff245bb1;
        soft = dynamic && Build.VERSION.SDK_INT >= 31 ? systemColor(dark ? "system_accent1_800" : "system_accent1_100", dark ? 0xff34465c : 0xffdbe8fc) : dark ? 0xff34465c : 0xffdbe8fc;
        success = dark ? 0xff85d8ad : 0xff176844;
        successSurface = dark ? 0xff233e38 : 0xffdbefe5;
    }

    /**
     * ★ 2026-12-19：跟随**输入法主题**配色的一套 token，供日志页等独立页使用。
     *
     * <p>上游原版 {@link #HomeAppearance(Context, boolean)} 写死系统深浅色的蓝灰，
     * 注释里明说"independent of the active keyboard theme"——日志页用它就跟用户
     * 设的主题（如「纯色·毛玻璃暖砂」的米白+暖棕）严重冲突。这里从主题里取 4 个
     * 核心色（页面底 / 键文字 / 键面 / 候选选中），派生其余 token，保持同一色系。
     * 取不到就回退到系统原配色，绝不崩。
     */
    public static HomeAppearance fromInputTheme(Context context) {
        try {
            com.osfans.trime.theme.Style s = com.osfans.trime.theme.ThemeManager.ensureStyleForUi();
            if (s == null) return new HomeAppearance(context, false);
            com.osfans.trime.theme.Style key = s.getStyle("key", null);
            int page = s.getBackgroundColor(0);
            int ink = key != null ? key.getTextColor(0) : 0;
            int keyBg = key != null ? key.getColor("background", 0) : 0;
            if (page == 0 || ink == 0) return new HomeAppearance(context, false);
            return new HomeAppearance(context, page, ink, keyBg);
        } catch (Throwable t) {
            return new HomeAppearance(context, false);
        }
    }

    /** 用输入法主题色构造。page/ink/keyBg 已由 {@link #fromInputTheme(Context)} 校验非零。 */
    private HomeAppearance(Context context, int page, int ink, int keyBg) {
        this.context = context;
        this.page = opaque(page, 0xffeaf0fa);
        this.ink = opaque(ink, 0xff182230);
        // 深色/浅色由页面底色亮度决定，与系统 uiMode 无关（跟随主题）
        float[] hsv = new float[3];
        android.graphics.Color.colorToHSV(this.page, hsv);
        dark = hsv[2] < 0.5f;
        // 卡片面：键面有透明度，叠到页面底上得到实际显示色；取不到则用页面色的轻微深浅版
        int surfaceSrc = keyBg != 0 ? keyBg : mix(this.page, this.ink, 0.06f);
        surface = blendOver(surfaceSrc, this.page);
        // 次要文字 = 主文字与页面底混合，降低对比但保持同色系
        muted = mix(this.ink, this.page, dark ? 0.38f : 0.32f);
        outline = mix(this.page, this.ink, dark ? 0.28f : 0.18f);
        // 强调色 = 主文字色（暖砂就是暖棕，跟候选选中同色系）
        accent = this.ink;
        soft = mix(this.page, this.ink, dark ? 0.20f : 0.10f);
        success = dark ? 0xff85d8ad : 0xff176844;
        successSurface = dark ? 0xff233e38 : 0xffdbefe5;
    }

    /** 把可能带 alpha 的颜色叠在不透明底色上，得到实际显示色。 */
    private static int blendOver(int fg, int bg) {
        int a = android.graphics.Color.alpha(fg);
        if (a >= 255) return fg;
        if (a <= 0) return bg;
        return android.graphics.Color.rgb(
                (android.graphics.Color.red(fg) * a + android.graphics.Color.red(bg) * (255 - a)) / 255,
                (android.graphics.Color.green(fg) * a + android.graphics.Color.green(bg) * (255 - a)) / 255,
                (android.graphics.Color.blue(fg) * a + android.graphics.Color.blue(bg) * (255 - a)) / 255);
    }

    /** 两色线性混合，ratio 为 toward 的占比。 */
    private static int mix(int from, int toward, float ratio) {
        int r = Math.round(android.graphics.Color.red(from) * (1 - ratio) + android.graphics.Color.red(toward) * ratio);
        int g = Math.round(android.graphics.Color.green(from) * (1 - ratio) + android.graphics.Color.green(toward) * ratio);
        int b = Math.round(android.graphics.Color.blue(from) * (1 - ratio) + android.graphics.Color.blue(toward) * ratio);
        return android.graphics.Color.rgb(r, g, b);
    }

    /** 保证颜色不透明（去掉 alpha 通道，用 def 兜底全透明）。 */
    private static int opaque(int color, int def) {
        if (color == 0 || android.graphics.Color.alpha(color) == 0) return def;
        if (android.graphics.Color.alpha(color) == 255) return color;
        return blendOver(color, def);
    }
    private int systemColor(String name, int fallback) {
        int id = context.getResources().getIdentifier(name, "color", "android");
        return id == 0 ? fallback : context.getColor(id);
    }
    public int dp(float v) { return (int)(v * context.getResources().getDisplayMetrics().density + .5f); }
    public GradientDrawable shape(int color, int radius, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color); d.setCornerRadius(dp(radius));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }
    public void clickable(View v, int color, int radius, int stroke, View.OnClickListener action) {
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(dark ? 0x28ffffff : 0x20245bb1), shape(color,radius,stroke), shape(Color.WHITE,radius,0)));
        v.setOnClickListener(action); v.setFocusable(true);
    }
    public TextView text(String text, int sp, int color, boolean medium) {
        TextView v = new TextView(context); v.setText(text); v.setTextSize(sp); v.setTextColor(color);
        if (medium) v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return v;
    }
}
