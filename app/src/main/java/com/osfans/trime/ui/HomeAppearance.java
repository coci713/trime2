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
import android.widget.FrameLayout;
import android.widget.ListView;
import android.widget.TextView;

/**
 * Visual tokens for the launcher and utility pages (log / cloud / schema download).
 *
 * <p>★ 2026-12-19：配色与 {@code SettingsTheme.kt} 的紫罗兰方案对齐——设置页是固定的
 * 紫罗兰（primary 0xFF6B4CA8 / primaryContainer 0xFFEADDFF / background 0xFFFFFBFF），
 * 之前这里写死一套系统蓝灰，日志页跟设置页放一起严重撞色。日志/云输入/在线方案这些
 * 独立页统一用这套紫色，观感就和设置页一致。和键盘主题无关（键盘主题是另一码事）。
 */
public final class HomeAppearance {
    public final int page, surface, ink, muted, outline, accent, soft, success, successSurface;
    public final boolean dark;
    private final Context context;
    public HomeAppearance(Context context, boolean dynamic) {
        this.context = context;
        dark = (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        // 与 SettingsTheme.kt 的 LightColors / DarkColors 逐项对齐
        page = dark ? 0xff141218 : 0xfffffbff;            // background
        surface = dark ? 0xff211f26 : 0xfff2ecf4;         // surfaceContainer
        ink = dark ? 0xffe6e1e5 : 0xff1c1b1f;             // onSurface
        muted = dark ? 0xffcac4d0 : 0xff49454e;           // onSurfaceVariant
        outline = dark ? 0xff938f99 : 0xff79747e;         // outline
        accent = dark ? 0xffcfbcff : 0xff6b4ca8;          // primary
        soft = dark ? 0xff4f378b : 0xffeaddff;            // primaryContainer
        // dynamic 取色一律不用：设置页本身是固定紫，系统动态色会让日志页又变回蓝色
        success = dark ? 0xff85d8ad : 0xff176844;
        successSurface = dark ? 0xff233e38 : 0xffdbefe5;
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
        // ★ 2026-12-19：水波纹颜色跟紫罗兰主题走（原来是写死的蓝色 0x20245bb1）
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(dark ? 0x28ffffff : 0x266b4ca8), shape(color,radius,stroke), shape(Color.WHITE,radius,0)));
        v.setOnClickListener(action); v.setFocusable(true);
    }
    /** ListView owns clicks; its pressed state is drawn on the visible card, above its content. */
    public FrameLayout listCard(View content, int radius) {
        FrameLayout card = new FrameLayout(context);
        card.setBackground(shape(surface, radius, outline));
        card.setForeground(new RippleDrawable(ColorStateList.valueOf(dark ? 0x28ffffff : 0x20245bb1),
                null, shape(Color.WHITE, radius, 0)));
        card.setDuplicateParentStateEnabled(true);
        card.addView(content, new FrameLayout.LayoutParams(-1, -2));
        return card;
    }
    /** Use the platform thumb to seek through long lists without taking over item touches. */
    public void fastScroll(ListView list) {
        list.setVerticalScrollBarEnabled(true);
        list.setVerticalScrollbarPosition(View.SCROLLBAR_POSITION_RIGHT);
        list.setScrollBarStyle(View.SCROLLBARS_INSIDE_INSET);
        list.setFastScrollEnabled(true);
    }
    public TextView text(String text, int sp, int color, boolean medium) {
        TextView v = new TextView(context); v.setText(text); v.setTextSize(sp); v.setTextColor(color);
        if (medium) v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return v;
    }
}
