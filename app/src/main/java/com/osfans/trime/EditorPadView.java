package com.osfans.trime;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import com.osfans.trime.keyboard.LiquidGlassFrameLayout;
import com.osfans.trime.theme.KeyStyle;
import com.osfans.trime.theme.Style;
import com.osfans.trime.theme.ThemeManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * ★ 2026-11-05：CyIME 式「编辑盘」（纯 Canvas 自绘）。
 *
 * <p>对齐 CyIME 截图布局：左右两列各 3 外键（撤销/重做/剪切、删除/全选/回车）+ 圆盘四角斜向
 * 空隙 4 内键（段首/段尾/复制/粘贴，内侧被圆盘裁成内凹弧）+ 中央圆盘（4 个 90° 扇区方向键 +
 * 方形「Tt/选择」键）。按下某方向时该扇区以**浅黄绿实心楔形**高亮（环形扇区，绕开中央键）。
 * 每个键 = 图标 + 文字。
 *
 * <p>触发：工具栏「编辑盘」按钮 → {@code command="editor_pad"}。为保留工具栏，由
 * {@code RootInputView.showCustomView(view, true)} 把本视图放进键盘区（顶部 candidate/toolbar 行不动）。
 */
public class EditorPadView extends View {

    // ★ 2026-11-07 v4 键面风格。
    private static final int STYLE_FLAT = 0;    // 原扁平玻璃版（精确回退）
    private static final int STYLE_CAP = 1;     // 立体键帽：上亮下暗的线性渐变（当前）
    private static final int STYLE_SPHERE = 2;  // 球面键（备选；用户觉得按键不该像球/玻璃发光）

    /** 键面风格：0=扁平 1=立体键帽 2=球面。中间圆盘永远是球体，与此无关。 */
    private static final int KEY_STYLE = STYLE_CAP;

    private static final String[] LEFT_CMDS = {"undo", "redo", "cut"};
    private static final String[] RIGHT_CMDS = {"delete", "select_all", "enter"};
    // 内键：圆盘四角斜向（canvas 坐标 y 向下）：段首=225 上左, 段尾=315 上右, 复制=135 下左, 粘贴=45 下右
    private static final String[] INNER_CMDS = {"home", "end", "copy", "paste"};
    private static final float[] INNER_ANG = {225f, 315f, 135f, 45f};
    private static final String[] DIRS = {"up", "right", "down", "left"};

    private static final class KeyDef {
        final String cmd;
        final RectF rect;
        final Path path;
        final boolean inner;
        // ★ 2026-12-15：键帽渐变的每键缓存（原先每帧每键 new 4 个 LinearGradient）。
        final CapShaders cap = new CapShaders();
        KeyDef(String cmd, RectF rect, Path path, boolean inner) {
            this.cmd = cmd; this.rect = rect; this.path = path; this.inner = inner;
        }
    }

    /** 立体键帽的 4 层线性渐变缓存：参数（几何/颜色/按下态）不变就直接复用。 */
    private static final class CapShaders {
        float top, bottom;
        int topC, midC, botC;
        boolean pressed;
        LinearGradient body, hi, dark, refl;
    }

    private final TrimeService mService;
    private final Style mStyle;
    private final KeyStyle mKey;
    private final KeyStyle mKeyPressed;
    /** 玻璃透镜用的「key」样式：读取 glass_* 参数（liquid_glass_silver 等配色才有）。 */
    private final Style mGlassStyle;
    /** 当前配色是否开了液态玻璃（true 才叠加透镜，普通配色保持原样）。 */
    private final boolean mGlassEnabled;

    private final int mPanelTop, mPanelBottom;
    private final int mTextColor, mTextColorPressed;
    private final boolean mDark;

    private final int mGlassFill;
    private final int mGlassFillPressed;
    private final int mRim;
    private final int mTopHi;
    private final int mDepth;
    private final int mSectorGlow;     // 方向高亮楔形（= 主题强调色）
    private final int mDeleteFill;
    private final int mDeleteFillPressed;
    private final int mDeleteText;
    private final int mEnterTop;
    private final int mEnterBot;
    private final int mKeyBg;          // 主题键底色（采样后）
    private final int mAccent;         // 主题强调色
    private final int mAccentText;     // 强调色上的文字色
    private final int mEnterText;      // 回车键上的文字色

    private float mCornerPx;
    private final float mTextSizePx;
    private final Typeface mFont;

    private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mIcon = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float mW, mH, mPadR, mPadCX, mPadCY, mSelectR, mHoleHalf, mHoleCorner, mGap;
    private final List<KeyDef> mKeys = new ArrayList<>();
    private final Map<String, Path> mSectorPaths = new HashMap<>();
    // ★ 2026-12-15：onDraw 每帧复用，避免逐键 new RectF / new Path。
    private final RectF mTmpRect = new RectF();
    private final Path mTmpPath = new Path();
    private final Path mDialClipPath = new Path();
    private final RectF mSelectRect = new RectF();
    private final Path mSelectPath = new Path();
    private final CapShaders mSelectCap = new CapShaders();
    private Shader mDialShader, mDialHiShader;
    private float mDialShaderCx, mDialShaderCy, mDialShaderR;

    // --- ★ 2026-12-07：CyIME 式「键内炫光」移植（同 KeyView：按下键面炸开粒子 + 渐变光晕）---
    private static final int GLOW_DURATION_MS = 500;
    private static final float GLOW_HOLD_ALPHA = 0.4f;
    private static final int GLOW_RELEASE_MS = 180;
    /** 非强调色主题（文字色近灰）用固定七彩池；强调色主题由文字色 HSV ±40° 派生 5 色相。 */
    private static final int[] GLOW_PALETTE = {
            0xFF83E8AC, 0xFFFFD58F, 0xFF9C9AEC, 0xFFB19BCC,
            0xFFEFACD2, 0xFFD9ED8B, 0xFF89E9D0};
    private static final PorterDuffXfermode GLOW_SCREEN =
            new PorterDuffXfermode(PorterDuff.Mode.SCREEN);

    private static class GlowSquare {
        float x, y, side, angle, spin;
    }

    private ValueAnimator mGlowAnimator;
    private ValueAnimator mGlowReleaseAnimator;
    private float mGlowProgress = 1f;      // 0..1，1=动画结束
    private float mGlowHold = 0f;          // 按住保持亮度（重复键/长按）
    private int mGlowColor = 0;
    private GlowSquare[] mGlowSquares;
    private boolean mGlowActive;
    private String mGlowCmd;               // 正在炫光的键（松开后仍持续到动画结束）
    private boolean mGlowLogged;
    private final Paint mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlowHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGlowSquarePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private RadialGradient mHaloShader;
    private float mHaloW, mHaloH;
    private int mHaloColor;

    private String mDownCmd;
    private boolean mSelecting;

    private static final String CENTER = "select";

    public EditorPadView(Context context) {
        super(context);
        mService = TrimeService.getInstance();
        mStyle = ThemeManager.getStyle();
        mKey = mStyle.getKeyStyle();
        mKeyPressed = mKey.getKeyStyle("pressed", mKey);
        // 玻璃透镜：跟随当前配色的 key 样式。普通配色没有 liquid_glass ⇒ 不叠透镜，保持原样。
        mGlassStyle = mStyle.getStyle("key");
        // ★★ 2026-12-07 用户反馈：开了「炫光」但编辑盘没效果。
        //   原因：这个类原先**只认按键级**的 liquid_glass，完全不处理面板级的
        //   glass_panel_styles —— 而毛玻璃配色（纯色那批）开的是面板级开关。
        //   其它面板（SymbolsKeyboardView / ClipboardKeyboardView / ExpandedCandidateView）
        //   全都是靠 <面板样式>.getBoolean("glass_panel_styles") 门控的，这里照同一套补上。
        //
        //   取值范围跟着编辑盘的来路走：它从工具栏唤起、顶掉候选/键盘区。
        //   ★★ 2026-12-07 修正：纯色毛玻璃配色（frosted_* / liquid_glass_*）的 panelStyle()
        //   只给 symbol / clipboard / candidate.expanded 三处打 glass_panel_styles=true，
        //   顶层 / toolbar / candidate **都没有** —— 我上一版只查后三处，结果门控恒为 false，
        //   炫光根本没开（用户反馈「看不到炫光」的真因）。
        //   所以这里把三个实际打标的面板也纳入，任一为 true 即开；普通配色全都 false ⇒ 不受影响。
        boolean glassOn = mGlassStyle.getBoolean("liquid_glass", false);
        if (!glassOn) {
            try {
                glassOn = mStyle.getBoolean("glass_panel_styles", false)
                        || mStyle.getStyle("toolbar").getBoolean("glass_panel_styles", false)
                        || mStyle.getStyle("candidate").getBoolean("glass_panel_styles", false)
                        || mStyle.getStyle("candidate").getStyle("expanded").getBoolean("glass_panel_styles", false)
                        || mStyle.getStyle("symbol").getBoolean("glass_panel_styles", false)
                        || mStyle.getStyle("clipboard").getBoolean("glass_panel_styles", false);
            } catch (Throwable ignored) {
                glassOn = false;
            }
        }
        mGlassEnabled = glassOn;   // 字段是 final，只能赋一次 ⇒ 先在局部变量里算完
        // ★ 2026-12-07 诊断：确认门控是否真的开了（用户反馈「看不到炫光」时读 logcat）。
        android.util.Log.w("EditorPad", "glassEnabled=" + mGlassEnabled
                + " glassStyle=key liquid_glass=" + mGlassStyle.getBoolean("liquid_glass", false)
                + " candExpGlass=" + mStyle.getStyle("candidate").getStyle("expanded").getBoolean("glass_panel_styles", false)
                + " symGlass=" + mStyle.getStyle("symbol").getBoolean("glass_panel_styles", false));

        // ★★ 2026-11-07 v6：深浅判定不能用 getBackgroundColor 的兜底值。
        //   主题 background 常常写成图片/表，getBackgroundColor 拿不到就返回兜底色，
        //   于是深色配色被判成浅色 —— 球体取色整条链路都跟着错。
        int surf = 0;
        try {
            surf = mStyle.getColor("background", 0);
        } catch (Throwable ignored) {
        }
        if (surf == 0 || Color.alpha(surf) == 0) {
            String bgImg = "";
            try {
                bgImg = mStyle.getString("background", "");
            } catch (Throwable ignored) {
            }
            surf = sampleImageColor(bgImg, 0xfff4eef1);
        }
        if (surf == 0) surf = 0xfff4eef1;
        mDark = luminance(surf) < 0.5f;
        mPanelTop = lighten(surf, mDark ? 0.05f : 0.08f);
        mPanelBottom = darken(surf, mDark ? 0.90f : 0.95f);

        mTextColor = mKey.getTextColor();
        mTextColorPressed = mKeyPressed.getTextColor();

        // ★★ 2026-11-07 配色全部跟着主题走（深色主题一套 / 浅色主题一套）：
        //   主题的键背景基本都是 9-patch 图片，KeyStyle.getBackgroundColor() 碰到字符串只
        //   返回常量兜底值 ⇒ 以前换任何配色，编辑盘都是同一个样子。现在改成「数值直接取，
        //   图片就从图中央采样主色」，玻璃键 / 圆盘 / 方向高亮 / 回车键于是都能反映当前配色。
        int keyBg = resolveKeyBg(mKey, mDark ? 0xff3c3c3c : 0xfff2f2f2);
        int keyBgPressed = resolveKeyBg(mKeyPressed, mDark ? lighten(keyBg, 0.18f) : darken(keyBg, 0.88f));
        // 按下态和常态太接近时，按深浅各自推开一点，保证「按下去」看得出来
        if (Math.abs(luminance(keyBgPressed) - luminance(keyBg)) < 0.05f) {
            keyBgPressed = mDark ? lighten(keyBg, 0.20f) : darken(keyBg, 0.85f);
        }
        // 主题强调色：回车键样式（k37）的底色 —— Q40 与小鹤两套主题都叫这个名字，取不到就退回按下色
        KeyStyle accentStyle = mStyle.getKeyStyle("k37", mKeyPressed);
        int accentRaw = resolveKeyBg(accentStyle, mDark ? lighten(keyBg, 0.35f) : darken(keyBg, 0.70f));
        // 有些配色（如「默认·深色」）回车键就是普通灰键 ⇒ 强调色和键底色几乎一样，
        // 方向高亮会看不见。这时按深浅把亮度推开，保持「主题灰阶」但保证能分辨。
        int accent = accentRaw;
        if (Math.abs(luminance(accent) - luminance(keyBg)) < 0.18f) {
            accent = mDark ? lighten(keyBg, 0.55f) : darken(keyBg, 0.55f);
        }

        mKeyBg = keyBg;
        mAccent = accent;
        mAccentText = contrastOn(accent);
        mEnterText = contrastOn(accentRaw);

        // 玻璃配色的键底色 alpha 往往只有 0x10~0x18，沙盘上直接画等于没画。
        // 提一点 alpha 让「半透明键面 + 同一张动态底图」呈现和主键盘一样的玻璃感。
        int glassAlpha = Color.alpha(keyBg);
        if (glassAlpha > 0 && glassAlpha < 180)
            glassAlpha = Math.min(145, Math.max(85, glassAlpha + 80));
        mGlassFill = Color.argb(glassAlpha, Color.red(keyBg), Color.green(keyBg), Color.blue(keyBg));
        int pressAlpha = Color.alpha(keyBgPressed);
        if (pressAlpha > 0 && pressAlpha < 200)
            pressAlpha = Math.min(175, Math.max(110, pressAlpha + 90));
        mGlassFillPressed = Color.argb(pressAlpha,
                Color.red(keyBgPressed), Color.green(keyBgPressed), Color.blue(keyBgPressed));
        mRim = mDark ? Color.argb(175, 255, 255, 255) : Color.argb(200, 255, 255, 255);
        mTopHi = mDark ? Color.argb(46, 255, 255, 255) : Color.argb(120, 255, 255, 255);
        mDepth = mDark ? Color.argb(26, 0, 0, 0) : Color.argb(10, 0, 0, 0);
        // 方向高亮楔形 = 主题强调色
        mSectorGlow = Color.argb(mDark ? 215 : 235, Color.red(accent), Color.green(accent), Color.blue(accent));
        // 删除：保留「红」这个语义色，明度跟着主题深浅走
        mDeleteFill = mDark ? Color.argb(210, 0x8A, 0x4A, 0x4E) : Color.argb(210, 0xEB, 0xB6, 0xB9);
        mDeleteFillPressed = lighten(mDeleteFill, 0.12f);
        mDeleteText = mDark ? Color.rgb(0xFF, 0xD4, 0xD6) : Color.rgb(0x7A, 0x2A, 0x2E);
        // 回车：主题强调色渐变
        mEnterTop = lighten(accentRaw, mDark ? 0.10f : 0.06f);
        mEnterBot = darken(accentRaw, 0.82f);

        mCornerPx = Math.max(2f, mKey.getCornerRadius());
        float textSp = mKey.getTextSize();
        mTextSizePx = textSp > 0 ? ThemeManager.dp2px(textSp * 0.62f) : ThemeManager.dp2px(13f);
        Typeface font = mKey.getFont();
        mFont = font == null ? Typeface.DEFAULT : font;
        // ★★ 2026-11-07 v4：背景必须和键盘**同一个** Drawable。
        //   以前这里自己用 lighten/darken 造了个上下渐变，主题 background 明明是纯色
        //   （如 0xFFD0D3DC），编辑盘看着就跟键盘不是一个底色。
        // 编辑盘用「和主键盘完全相同」的背景：动态玻璃配色的 keyboard.background
        // 是一张 GIF/纹理，主键盘的彩色玻璃感全靠它。
        try {
            setBackground(mStyle.getStyle("keyboard").getBackground(mStyle.getBackgroundColor(0xffdddddd)));
        } catch (Throwable t) {
            setBackground(mStyle.getBackground(0xffdddddd));
        }
        // ★ 2026-12-04：必须用硬件加速画布。AGSL RuntimeShader（真液态玻璃）只能在硬件
        //   加速 Canvas 上运行；SOFTWARE 层会让 drawLens 退化成 Compat 伪玻璃——也就是
        //   「键面只被调了调、没有玻璃感」。移除软件层，让编辑盘跟随主键盘的 AGSL 渲染；
        //   玻璃渲染失败时 drawLens 内部静默回退 false，键帽照常绘制，不会崩。
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        mW = w; mH = h;
        float cx = w / 2f, cy = h / 2f;
        mPadCX = cx; mPadCY = cy;
        float colW = w / 5f, rowH = h / 3f;
        float unit = Math.min(colW, rowH);

        mPadR = unit * 1.15f;
        mSelectR = mPadR * 0.30f;
        mHoleHalf = mSelectR * 1.35f;
        mHoleCorner = mSelectR * 0.45f;

        // 4 个扇区（pie − 中央圆角方形洞）
        mSectorPaths.clear();
        float[] a1 = {225f, 315f, 45f, 135f};
        float[] a2 = {315f, 405f, 135f, 225f};
        for (int i = 0; i < DIRS.length; i++) mSectorPaths.put(DIRS[i], makeSector(a1[i], a2[i]));

        mKeys.clear();
        float keyW = unit * 0.86f, keyH = unit * 0.86f;
        mCornerPx = keyW * 0.22f;
        for (int r = 0; r < 3; r++) {
            float lx = colW / 2f - keyW / 2f;
            float rx = w - colW / 2f - keyW / 2f;
            float y = r * rowH + rowH / 2f - keyH / 2f;
            RectF lr = new RectF(lx, y, lx + keyW, y + keyH);
            mKeys.add(new KeyDef(LEFT_CMDS[r], lr, roundRectPath(lr, mCornerPx), false));
            RectF rr = new RectF(rx, y, rx + keyW, y + keyH);
            mKeys.add(new KeyDef(RIGHT_CMDS[r], rr, roundRectPath(rr, mCornerPx), false));
        }
        // 内键与圆盘之间留缝隙：裁切圆比圆盘大 gap，并把内键整体外推 gap
        mGap = unit * 0.075f;
        float gap = mGap;
        float dist = mPadR + Math.min(keyW, keyH) * 0.12f + gap;
        for (int i = 0; i < 4; i++) {
            double a = Math.toRadians(INNER_ANG[i]);
            float kx = cx + (float) Math.cos(a) * dist;
            float ky = cy + (float) Math.sin(a) * dist;
            RectF r = new RectF(kx - keyW / 2, ky - keyH / 2, kx + keyW / 2, ky + keyH / 2);
            Path p = roundRectPath(r, mCornerPx);
            Path cut = new Path();
            cut.addCircle(cx, cy, mPadR + gap, Path.Direction.CW);
            p.op(p, cut, Path.Op.DIFFERENCE);
            mKeys.add(new KeyDef(INNER_CMDS[i], r, p, true));
        }
        // 中央选择键的几何缓存（原先每帧 new RectF + new Path）。
        float half = mSelectR * 0.92f;
        mSelectRect.set(cx - half, cy - half, cx + half, cy + half);
        mSelectPath.reset();
        mSelectPath.addRoundRect(mSelectRect, half * 0.32f, half * 0.32f, Path.Direction.CW);
        // 圆盘透镜按圆形裁剪：drawLens 只接受矩形 bounds（圆角取自样式），
        // 不裁的话方形的玻璃底板会在圆形圆盘四角露出来，看起来像「圆盘外套了个方块」。
        mDialClipPath.reset();
        mDialClipPath.addCircle(mPadCX, mPadCY, mPadR, Path.Direction.CW);
        mDialShader = null;
        mDialHiShader = null;
    }

    private Path makeSector(float a1, float a2) {
        Path p = new Path();
        RectF outer = new RectF(mPadCX - mPadR, mPadCY - mPadR, mPadCX + mPadR, mPadCY + mPadR);
        p.moveTo(mPadCX, mPadCY);
        p.arcTo(outer, a1, a2 - a1, false);
        p.close();
        Path hole = new Path();
        hole.addRoundRect(new RectF(mPadCX - mHoleHalf, mPadCY - mHoleHalf,
                mPadCX + mHoleHalf, mPadCY + mHoleHalf), mHoleCorner, mHoleCorner, Path.Direction.CW);
        p.op(p, hole, Path.Op.DIFFERENCE);
        return p;
    }

    private Path roundRectPath(RectF r, float rad) {
        Path p = new Path();
        p.addRoundRect(r, rad, rad, Path.Direction.CW);
        return p;
    }

    // ---- 玻璃透镜垫底 ----------------------------------------------------

    /** 只把 drawLens 的首次结果记下来（每帧每键都会调，不能全打）。 */
    private boolean mLensLogged;

    /**
     * 玻璃透镜垫底：把 host 背景（keyboard.background 底图）按玻璃参数折射进按键形状。
     * 键帽本身半透明，透镜透上来 = 玻璃键 + 原样式（渐变、圆角、描边全保留）。
     * 失败（无 glass、无背景、渲染异常）一律静默回退，绝不抛异常。
     */
    private void drawKeyLens(Canvas canvas, Path path, boolean pressed) {
        if (!mGlassEnabled) return;
        try {
            RectF b = mTmpRect;
            path.computeBounds(b, true);
            canvas.save();
            canvas.clipPath(path);   // 内键凹弧处不溢出，只把透镜画在真实键形内
            boolean ok = LiquidGlassFrameLayout.drawLens(this, canvas, b, mGlassStyle,
                    pressed ? 1f : 0f, .5f, .5f);
            if (!mLensLogged) {
                mLensLogged = true;
                // 一次说清楚：门控开了没 / drawLens 成功没 / 是不是硬件加速走 AGSL / 有没有背景。
                android.util.Log.w("EditorPad", "drawLens ok=" + ok
                        + " hwAccel=" + canvas.isHardwareAccelerated()
                        + " api=" + android.os.Build.VERSION.SDK_INT
                        + " bg=" + (getBackground() != null)
                        + " key=" + mGlassStyle.getString("background", "?"));
            }
            canvas.restore();
        } catch (Throwable ignored) {
        }
    }

    /** 中央圆盘透镜垫底（整圆），球面渐变叠其上，二者都保留。 */
    private void drawDialLens(Canvas canvas) {
        if (!mGlassEnabled) return;
        try {
            RectF r = mTmpRect;
            r.set(mPadCX - mPadR, mPadCY - mPadR, mPadCX + mPadR, mPadCY + mPadR);
            // 透镜本体是圆角矩形，必须裁进圆形，否则四角会露出方形底板。
            int saved = canvas.save();
            try {
                canvas.clipPath(mDialClipPath);
                LiquidGlassFrameLayout.drawLens(this, canvas, r, mGlassStyle, 0f, .5f, .5f);
            } finally {
                canvas.restoreToCount(saved);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * ★★ 2026-12-07 用户：「按下的时候透明，让垫底那层炫光透出来」。
     *   炫光透镜画在键帽**下面**，键帽半透明时正好把它盖住；按下时把键帽体再压透明一档，
     *   透镜的按压高光（dent + ripple + glint）就透出来了。
     *   只在玻璃配色（mGlassEnabled）下生效，普通配色保持原样。
     *   <p>⚠️ 必须放在**共享的 fill 计算处**（onDraw / drawSelectKey），不能放在某个键面
     *   绘制方法里 —— 当前 KEY_STYLE=STYLE_CAP 走 drawCapKey，而 drawGlassKey 是 STYLE_FLAT
     *   专用的，放那里等于没写（之前就是踩了这个坑）。
     */
    private int glassPressAlpha(int fill, boolean pressed) {
        if (!pressed || !mGlassEnabled) return fill;
        int a = (int) (Color.alpha(fill) * 0.62f);
        return Color.argb(Math.max(a, 0x40), Color.red(fill), Color.green(fill), Color.blue(fill));
    }

    // ---- ★ 2026-12-07：键内炫光（CyIME KeyGlow 同款，完整移植自主键盘 KeyView）----

    /**
     * 按下即起炫光。与主键盘同款双闸：全局开关（偏好 key_glow，即用户说的「炫光/全特效」）
     * + 样式 key.pressed.glow（默认开）。两个都过才炸粒子。
     */
    private void startGlow(String cmd) {
        if (cmd == null) return;
        if (!mGlowLogged) {
            mGlowLogged = true;
            android.util.Log.w("EditorPad", "glowGate global="
                    + KeyEffects.isGlowEnabled(getContext())
                    + " style=" + mKeyPressed.isGlowEnabled() + " cmd=" + cmd);
        }
        if (!KeyEffects.isGlowEnabled(getContext())) return;
        if (!mKeyPressed.isGlowEnabled()) return;
        if (mGlowAnimator != null) mGlowAnimator.cancel();
        if (mGlowReleaseAnimator != null) { mGlowReleaseAnimator.cancel(); mGlowReleaseAnimator = null; }
        int[] cols = themedGlowPalette(mKey.getTextColor());
        if (cols == null) cols = GLOW_PALETTE;
        mGlowColor = cols[new Random().nextInt(cols.length)];
        mGlowSquares = new GlowSquare[4];
        Random r = new Random();
        for (int i = 0; i < 4; i++) {
            GlowSquare s = new GlowSquare();
            s.x = 0.2f + (i % 2) * 0.6f + (r.nextFloat() - 0.5f) * 0.25f;
            s.y = 0.15f + (i / 2) * 0.7f + (r.nextFloat() - 0.5f) * 0.25f;
            s.side = 0.85f + r.nextFloat() * 0.50f;
            s.angle = r.nextFloat() * 60f - 30f;
            s.spin = r.nextFloat() * 100f - 50f;
            mGlowSquares[i] = s;
        }
        mGlowHold = GLOW_HOLD_ALPHA;
        mGlowProgress = 0f;
        mGlowActive = true;
        mGlowCmd = cmd;
        mGlowAnimator = ValueAnimator.ofFloat(0f, 1f);
        mGlowAnimator.setDuration(GLOW_DURATION_MS);
        mGlowAnimator.addUpdateListener(a -> {
            mGlowProgress = (float) a.getAnimatedValue();
            invalidate();
        });
        mGlowAnimator.start();
        invalidate();
    }

    /** 抬起：粒子动画自然衰减；只把「按住保持」的底色淡出（180ms），与主键盘一致。 */
    private void stopGlow() {
        if (!mGlowActive) return;
        if (mGlowReleaseAnimator != null) mGlowReleaseAnimator.cancel();
        float from = mGlowHold;
        mGlowReleaseAnimator = ValueAnimator.ofFloat(from, 0f);
        mGlowReleaseAnimator.setDuration(GLOW_RELEASE_MS);
        mGlowReleaseAnimator.addUpdateListener(a -> {
            mGlowHold = (float) a.getAnimatedValue();
            invalidate();
        });
        mGlowReleaseAnimator.addListener(new android.animation.Animator.AnimatorListener() {
            @Override public void onAnimationStart(android.animation.Animator a) {}
            @Override public void onAnimationEnd(android.animation.Animator a) {
                if (mGlowProgress >= 1f) { mGlowActive = false; mGlowCmd = null; }
                invalidate();
            }
            @Override public void onAnimationCancel(android.animation.Animator a) {}
            @Override public void onAnimationRepeat(android.animation.Animator a) {}
        });
        mGlowReleaseAnimator.start();
    }

    /**
     * 画键面炫光：底色泛光 + 径向渐变光晕 + 4 个旋转方形粒子（全部裁剪进键形内、文字之下）。
     * 与主键盘 {@code KeyView.drawGlow} 一致，只是裁剪用自绘的键路径而非圆角矩形。
     */
    private void drawGlow(Canvas canvas, Path path, RectF rect) {
        if (!mGlowActive || mGlowSquares == null || path == null || rect == null) return;
        float t = mGlowProgress;
        float w = rect.width(), h = rect.height();
        if (w <= 0 || h <= 0) return;
        float fade = glowRemaining(t);
        float hold = mGlowHold;
        if (t >= 1f && hold <= 0f) { mGlowActive = false; mGlowCmd = null; return; }

        canvas.save();
        canvas.clipPath(path);   // 裁剪进键形（含内键凹弧），炫光不外溢
        // 1. 底色泛光（整个键面被炫光色罩一层，随时间衰减；按住时保持）
        mGlowPaint.setColor(mGlowColor);
        float baseAlpha = (t < 1f) ? Math.max(fade * 0.75f, hold) : hold;
        if (baseAlpha > 0f) {
            mGlowPaint.setAlpha((int) (baseAlpha * 255));
            canvas.drawRect(rect, mGlowPaint);
        }
        // 2. 径向渐变光晕（Screen 混合，中心 25% 亮 → 透明）
        if (t < 1f) {
            mGlowHaloPaint.setShader(haloShader(w, h));
            mGlowHaloPaint.setXfermode(GLOW_SCREEN);
            mGlowHaloPaint.setAlpha((int) (fade * 255));
            canvas.drawRect(rect, mGlowHaloPaint);
        }
        // 3. 4 个方形粒子（自旋 + 向外扩散 + 缩小，3 层羽化保持直角）
        if (t < 1f) {
            float travel = glowTravel(t);
            mGlowSquarePaint.setColor(mGlowColor);
            mGlowSquarePaint.setXfermode(GLOW_SCREEN);
            float minDim = Math.min(w, h);
            float lx = rect.left, ly = rect.top;
            for (GlowSquare s : mGlowSquares) {
                float side = minDim * s.side * glowSquareSize(t);
                float px = lx + w * s.x;
                float py = ly + h * (s.y - travel * 0.06f);
                canvas.save();
                canvas.rotate(s.angle + s.spin * travel, px, py);
                for (int layer = 2; layer >= 0; layer--) {
                    float edge = side * layer * 0.015f;
                    float ext = side + edge * 2f;
                    mGlowSquarePaint.setAlpha((int) (fade * (layer == 0 ? 0.22f : 0.035f) * 255));
                    float corner2 = side * 0.09f + edge;
                    canvas.drawRoundRect(px - ext / 2f, py - ext / 2f,
                            px + ext / 2f, py + ext / 2f, corner2, corner2, mGlowSquarePaint);
                }
                canvas.restore();
            }
        }
        canvas.restore();
    }

    // 径向渐变缓存：动画期间键宽高与炫光色都不变，没必要每帧重建（RadialGradient 构造较重）
    private RadialGradient haloShader(float w, float h) {
        if (mHaloShader != null && mHaloW == w && mHaloH == h && mHaloColor == mGlowColor) {
            return mHaloShader;
        }
        mHaloW = w;
        mHaloH = h;
        mHaloColor = mGlowColor;
        mHaloShader = new RadialGradient(w * 0.5f, h * 0.55f, Math.max(w, h) * 0.8f,
                new int[]{ (mGlowColor & 0x00FFFFFF) | 0x40000000, 0x00000000 },
                new float[]{ 0f, 1f }, Shader.TileMode.CLAMP);
        return mHaloShader;
    }

    /** 光色：强调色两侧 ±40° 的五个色相（同 CyIME themedGlowPalette）；强调色近灰返回 null 用七彩池。 */
    private static int[] themedGlowPalette(int accent) {
        if (accent == 0) return null;
        float[] hsv = new float[3];
        android.graphics.Color.colorToHSV(accent, hsv);
        if (hsv[1] < .15f) return null;
        float saturation = Math.max(.35f, Math.min(.55f, hsv[1]));
        int[] out = new int[5];
        float[] shifts = {0f, -20f, 20f, -40f, 40f};
        for (int i = 0; i < 5; i++) {
            out[i] = android.graphics.Color.HSVToColor(new float[]{
                    (hsv[0] + shifts[i] + 360f) % 360f, saturation, .96f});
        }
        return out;
    }

    private static float glowRemaining(float t) {
        float r = 1f - Math.max(0f, Math.min(1f, t));
        return r * r * (3f - 2f * r);
    }

    private static float glowSquareSize(float t) {
        return 0.3f + 0.7f * (1f - Math.max(0f, Math.min(1f, t)));
    }

    private static float glowTravel(float t) {
        float r = 1f - Math.max(0f, Math.min(1f, t));
        return 1f - r * r * r * r;
    }

    // ---- 绘制 -------------------------------------------------------------

    @Override
    protected void onDraw(Canvas canvas) {
        // 背景交给 View 自己（与键盘同一个 Drawable），这里不再自造面板渐变

        // ★★ 2026-11-07 关键修复：mFill 是共享 Paint，各绘制方法会用 setColor() 设
        //   带 alpha 的轮廓色（78/170 等）。而 Paint 的 alpha 会**乘到 shader 颜色上**，
        //   setShader() 并不会重置它 —— 于是下一帧画球/键时透明度被上一帧残留的 alpha
        //   调制，表现为「按住某个键球就变亮/变暗」。每帧开头强制归位。
        mFill.setAlpha(255);
        mFill.setColorFilter(null);
        mFill.setPathEffect(null);
        mFill.setStyle(Paint.Style.FILL);
        mIcon.setAlpha(255);

        drawDial(canvas);
        for (String dir : DIRS) {
            drawSector(canvas, dir);
            // 方向扇区键同样有炫光（按下时在楔形上炸粒子）
            if (dir.equals(mGlowCmd)) {
                Path sec = mSectorPaths.get(dir);
                if (sec != null) {
                    RectF sr = mTmpRect;
                    sec.computeBounds(sr, true);
                    drawGlow(canvas, sec, sr);
                }
            }
        }
        drawSelectKey(canvas);
        drawArrows(canvas);

        for (KeyDef k : mKeys) {
            boolean pressed = k.cmd.equals(mDownCmd);
            int fill;
            if (k.cmd.equals("enter")) fill = mEnterTop;
            else if (k.cmd.equals("delete")) fill = pressed ? mDeleteFillPressed : mDeleteFill;
            else fill = glassPressAlpha(pressed ? mGlassFillPressed : mGlassFill, pressed);

            // 玻璃透镜垫底：键帽叠其上（半透明），既出玻璃又保留原样式
            drawKeyLens(canvas, k.path, pressed);

            if (KEY_STYLE == STYLE_FLAT) {
                if (k.cmd.equals("enter")) {
                    drawEnterKey(canvas, k.path, k.rect, pressed);
                } else if (k.cmd.equals("delete")) {
                    drawGlassKey(canvas, k.path, pressed, fill, true);
                } else {
                    drawGlassKey(canvas, k.path, pressed, -1, false);
                }
            } else if (KEY_STYLE == STYLE_SPHERE) {
                drawSphereKey(canvas, k.path, k.rect, fill, pressed, STYLE_SPHERE);
            } else {
                drawCapKey(canvas, k.path, k.rect, fill, pressed, k.cap);
            }
            // ★ 2026-12-07 键内炫光：盖在键帽上、文字之下（同主键盘 KeyView 顺序）
            if (k.cmd.equals(mGlowCmd)) drawGlow(canvas, k.path, k.rect);
            drawKeyContent(canvas, k, textColorFor(k, pressed));
        }
    }

    /**
     * 中间圆盘 = 球体，边缘自然柔化（不描边）。
     *
     * <p><b>取色必须自适应底色亮度</b>：深色配色下键底是 ~(68,69,76)，只提亮 10% 等于没提，
     * 球和背景只差几个色阶、完全看不出；浅色配色下键底已接近纯白，中心提不动，
     * 只能靠**边缘压暗**来显出球面。
     * 所以：暗底 → 中心大幅提亮（最多 +66%），亮底 → 中心几乎不动、边缘压得更狠。
     */
    private void drawDial(Canvas canvas) {
        drawDialLens(canvas);   // 玻璃透镜垫底，球面渐变透上来
        mFill.setAlpha(255);   // shader 颜色会被 paint.alpha 调制，先归位
        int base = mGlassFillPressed;
        float lb = luminance(base);
        float hiAmt = Math.min(0.66f, (1f - lb) * 0.88f);   // 暗色提亮多，亮色提不动
        int hi = lighten(base, hiAmt);
        int edge = darken(base, lb > 0.55f ? 0.58f : 0.52f); // 亮色靠边缘压暗出球感

        // ★ 2026-12-15：圆盘渐变按几何缓存，只在尺寸变化后重建。
        if (mDialShader == null || mDialShaderCx != mPadCX || mDialShaderCy != mPadCY
                || mDialShaderR != mPadR) {
            mDialShaderCx = mPadCX; mDialShaderCy = mPadCY; mDialShaderR = mPadR;
            mDialShader = new RadialGradient(mPadCX, mPadCY - mPadR * 0.22f, mPadR,
                    new int[]{hi, base, edge}, new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP);
            mDialHiShader = new LinearGradient(0, mPadCY - mPadR, 0, mPadCY,
                    mTopHi, Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP);
        }
        mFill.setShader(mDialShader);
        canvas.drawCircle(mPadCX, mPadCY, mPadR, mFill);
        mFill.setShader(null);

        // 顶部柔光：球的上缘受点光，别太亮
        mFill.setShader(mDialHiShader);
        canvas.drawCircle(mPadCX, mPadCY, mPadR, mFill);
        mFill.setShader(null);
    }

    private void drawSector(Canvas canvas, String dir) {
        if (!dir.equals(mDownCmd)) return;
        Path sec = mSectorPaths.get(dir);
        mFill.setShader(null);
        mFill.setColor(mSectorGlow);
        canvas.drawPath(sec, mFill);
        mFill.setStyle(Paint.Style.STROKE);
        mFill.setStrokeWidth(ThemeManager.dp2px(1.2f));
        mFill.setColor(darken(mSectorGlow, 0.82f));
        canvas.drawPath(sec, mFill);
        mFill.setStyle(Paint.Style.FILL);
        mFill.setAlpha(255);
    }

    private void drawArrows(Canvas canvas) {
        float dist = mSelectR * 1.75f;
        float s = mSelectR * 0.5f;
        // 按下的那个方向压在高亮楔形上，换成楔形底色的对比色，保证箭头看得清
        for (String dir : DIRS) {
            int col = dir.equals(mDownCmd) ? mAccentText : mTextColor;
            float cx = mPadCX, cy = mPadCY;
            if ("up".equals(dir)) cy -= dist;
            else if ("down".equals(dir)) cy += dist;
            else if ("left".equals(dir)) cx -= dist;
            else cx += dist;
            drawChevron(canvas, dir, cx, cy, s, col);
        }
    }

    private void drawSelectKey(Canvas canvas) {
        float half = mSelectR * 0.92f;
        RectF r = mSelectRect;
        Path sq = mSelectPath;
        boolean selPressed = CENTER.equals(mDownCmd);
        int fill;
        if (mSelecting) fill = mSectorGlow;
        else if (selPressed) fill = glassPressAlpha(mGlassFillPressed, true);
        else fill = mDark ? lighten(mGlassFillPressed, 0.06f) : lighten(mKeyBg, 0.32f);
        drawKeyLens(canvas, sq, mSelecting || selPressed);   // 玻璃透镜垫底
        if (KEY_STYLE == STYLE_FLAT) {
            drawGlassKey(canvas, sq, mSelecting || selPressed, fill, false);
        } else if (KEY_STYLE == STYLE_SPHERE) {
            drawSphereKey(canvas, sq, r, fill, mSelecting || selPressed, STYLE_SPHERE);
        } else {
            drawCapKey(canvas, sq, r, fill, mSelecting || selPressed, mSelectCap);
        }
        // 中央「Tt/选择」键同样有炫光
        if (CENTER.equals(mGlowCmd)) drawGlow(canvas, sq, r);
        int col = mSelecting ? mAccentText : (selPressed ? mTextColorPressed : mTextColor);
        drawCenteredText(canvas, "Tt", mPadCX, mPadCY - half * 0.30f, half * 0.62f, col);
        drawCenteredText(canvas, mSelecting ? "取消" : "选择", mPadCX, mPadCY + half * 0.42f, half * 0.42f, col);
    }

    private void drawEnterKey(Canvas canvas, Path path, RectF b, boolean pressed) {
        int top = pressed ? lighten(mEnterTop, 0.08f) : mEnterTop;
        int bot = pressed ? lighten(mEnterBot, 0.08f) : mEnterBot;
        canvas.save();
        canvas.clipPath(path);
        mFill.setShader(new LinearGradient(0, b.top, 0, b.bottom, top, bot, Shader.TileMode.CLAMP));
        canvas.drawPath(path, mFill);
        mFill.setShader(null);
        mFill.setShader(new LinearGradient(0, b.top, 0, b.top + b.height() * 0.4f,
                Color.argb(70, 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP));
        canvas.drawRect(b.left, b.top, b.right, b.bottom, mFill);
        mFill.setShader(null);
        canvas.restore();
        mFill.setStyle(Paint.Style.STROKE);
        mFill.setStrokeWidth(ThemeManager.dp2px(1.2f));
        mFill.setColor(Color.argb(70, 255, 255, 255));
        canvas.drawPath(path, mFill);
        mFill.setStyle(Paint.Style.FILL);
        mFill.setAlpha(255);
    }

    private void drawGlassKey(Canvas canvas, Path path, boolean pressed, int fillOverride, boolean tinted) {
        RectF b = mTmpRect;
        path.computeBounds(b, true);
        int fill = fillOverride != -1 ? fillOverride : (pressed ? mGlassFillPressed : mGlassFill);
        canvas.save();
        canvas.clipPath(path);
        mFill.setShader(null);
        mFill.setColor(fill);
        canvas.drawPath(path, mFill);
        mFill.setShader(new LinearGradient(0, b.top, 0, b.top + b.height() * 0.42f,
                mTopHi, Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP));
        canvas.drawRect(b.left, b.top, b.right, b.bottom, mFill);
        mFill.setShader(null);
        mFill.setShader(new LinearGradient(0, b.bottom - b.height() * 0.4f, 0, b.bottom,
                Color.argb(0, 0, 0, 0), mDepth, Shader.TileMode.CLAMP));
        canvas.drawRect(b.left, b.top, b.right, b.bottom, mFill);
        mFill.setShader(null);
        canvas.restore();
        mFill.setStyle(Paint.Style.STROKE);
        mFill.setStrokeWidth(pressed ? ThemeManager.dp2px(1.8f) : ThemeManager.dp2px(1f));
        mFill.setColor(pressed ? Color.argb(220, 255, 255, 255) : mRim);
        canvas.drawPath(path, mFill);
        mFill.setStyle(Paint.Style.FILL);
        mFill.setAlpha(255);
    }

    /**
     * ★ 2026-11-07 v3：球面键帽。立体感来源和圆盘完全一致 —— {@link RadialGradient}
     * 从偏上方的光源向外扩散，中心亮、边缘暗。**不加任何投影 / 底部厚边**。
     *
     * <p>A（磨砂球）：柔和球面 + 顶部一条弱高光带，哑光质感。
     * <p>B（玻璃球）：更强的中心高光 + 左上 specular 光点 + 底部环境反光，像玻璃珠。
     *
     * <p>球体一律用不透明色：半透明会把面板背景透上来，球就「瘪」了。
     */
    private void drawSphereKey(Canvas canvas, Path path, RectF b, int fill, boolean pressed, int style) {
        int base = Color.argb(255, Color.red(fill), Color.green(fill), Color.blue(fill));
        boolean gloss = style == STYLE_SPHERE;
        float cx = b.centerX();
        float cy = b.top + b.height() * (pressed ? 0.42f : 0.34f);   // 光源在偏上方
        // 半径必须让「键的边缘」落到渐变的暗端，否则只吃到中段、看着还是平的
        float r = Math.min(b.width(), b.height()) * 0.78f;

        int hi = lighten(base, pressed ? 0.20f : (gloss ? 0.66f : 0.50f));
        int mid = pressed ? darken(base, 0.95f) : base;
        int rim = darken(base, pressed ? 0.70f : (gloss ? 0.52f : 0.60f));

        canvas.save();
        canvas.clipPath(path);
        mFill.setStyle(Paint.Style.FILL);

        // ① 球面主体：中心亮 → 边缘明显暗
        mFill.setShader(new RadialGradient(cx, cy, r,
                new int[]{hi, mid, rim}, new float[]{0f, 0.34f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(b.left, b.top, b.right, b.bottom, mFill);
        mFill.setShader(null);

        // ② 底部环境反光：球的下缘不会死黑
        mFill.setShader(new LinearGradient(0, b.bottom - b.height() * 0.22f, 0, b.bottom,
                Color.argb(0, 255, 255, 255),
                Color.argb(pressed ? 28 : (gloss ? 70 : 40), 255, 255, 255),
                Shader.TileMode.CLAMP));
        canvas.drawRect(b.left, b.top, b.right, b.bottom, mFill);
        mFill.setShader(null);

        // ③ 高光
        if (gloss) {
            // 顶部高光带（球体上缘受光）
            mFill.setShader(new LinearGradient(0, b.top, 0, b.top + b.height() * 0.32f,
                    Color.argb(pressed ? 40 : 100, 255, 255, 255),
                    Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP));
            canvas.drawRect(b.left, b.top, b.right, b.bottom, mFill);
            mFill.setShader(null);
            // 左上一个集中的光点 —— 玻璃球的关键
            float hx = cx - b.width() * 0.15f;
            float hy = b.top + b.height() * 0.22f;
            float hr = Math.min(b.width(), b.height()) * 0.24f;
            mFill.setShader(new RadialGradient(hx, hy, hr,
                    new int[]{Color.argb(pressed ? 80 : 155, 255, 255, 255),
                            Color.argb(0, 255, 255, 255)},
                    new float[]{0f, 1f}, Shader.TileMode.CLAMP));
            canvas.drawRect(b.left, b.top, b.right, b.bottom, mFill);
            mFill.setShader(null);
        } else {
            // 磨砂球：只有顶部一条柔和高光带
            mFill.setShader(new LinearGradient(0, b.top, 0, b.top + b.height() * 0.30f,
                    Color.argb(pressed ? 32 : 72, 255, 255, 255),
                    Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP));
            canvas.drawRect(b.left, b.top, b.right, b.bottom, mFill);
            mFill.setShader(null);
        }
        canvas.restore();

        // ④ 很淡的一圈轮廓，只用来勾出球体边界（不做上亮下暗的硬转折）
        mFill.setStyle(Paint.Style.STROKE);
        mFill.setStrokeWidth(ThemeManager.dp2px(1f));
        mFill.setColor(pressed ? Color.argb(190, 255, 255, 255)
                : Color.argb(mDark ? 90 : 110, 255, 255, 255));
        canvas.drawPath(path, mFill);
        mFill.setStyle(Paint.Style.FILL);
        mFill.setAlpha(255);
    }

    /**
     * ★ 2026-11-07 v4：立体键帽（按键专用，**不是球**）。
     *
     * <p>按键要的是「一块有厚度的键帽」：上缘受光略亮、下缘背光略暗，中间线性过渡，
     * 再贴一条上缘内高光、一条下缘内暗边。**不用径向渐变**（那是球 / 玻璃发光），
     * **不加投影厚边**（上一版被否）。
     */
    private void drawCapKey(Canvas canvas, Path path, RectF b, int fill, boolean pressed, CapShaders cache) {
        // 半透明玻璃键帽：保留 fill 的 alpha（玻璃键底色），让底下的透镜透上来，
        // 但给上下限——保证键帽可读、删除/回车这类特殊键不至于全透。
        int baseA = Color.alpha(fill);
        if (baseA < 90) baseA = 90;
        if (baseA > 205) baseA = 205;
        int base = Color.argb(baseA, Color.red(fill), Color.green(fill), Color.blue(fill));
        int topC = lighten(base, pressed ? 0.06f : 0.34f);
        int midC = pressed ? darken(base, 0.94f) : base;
        int botC = darken(base, pressed ? 0.80f : 0.80f);

        // ★ 2026-12-15：渐变按「几何 + 颜色 + 按下态」缓存，稳态绘制零 Shader 分配。
        if (cache == null) cache = mSelectCap;
        if (cache.body == null || cache.top != b.top || cache.bottom != b.bottom
                || cache.topC != topC || cache.midC != midC || cache.botC != botC
                || cache.pressed != pressed) {
            cache.top = b.top; cache.bottom = b.bottom;
            cache.topC = topC; cache.midC = midC; cache.botC = botC; cache.pressed = pressed;
            cache.body = new LinearGradient(0, b.top, 0, b.bottom,
                    new int[]{topC, midC, botC}, new float[]{0f, 0.42f, 1f}, Shader.TileMode.CLAMP);
            cache.hi = new LinearGradient(0, b.top, 0, b.top + b.height() * 0.20f,
                    Color.argb(pressed ? 30 : 130, 255, 255, 255),
                    Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP);
            cache.dark = new LinearGradient(0, b.bottom - b.height() * 0.28f, 0, b.bottom,
                    Color.argb(0, 0, 0, 0),
                    Color.argb(pressed ? 34 : 80, 0, 0, 0), Shader.TileMode.CLAMP);
            cache.refl = new LinearGradient(0, b.bottom - b.height() * 0.055f, 0, b.bottom,
                    Color.argb(0, 255, 255, 255),
                    Color.argb(pressed ? 18 : 52, 255, 255, 255), Shader.TileMode.CLAMP);
        }

        canvas.save();
        canvas.clipPath(path);
        mFill.setStyle(Paint.Style.FILL);
        // ① 顶面：上亮 → 中 → 下暗（线性，键帽弧面）
        mFill.setShader(cache.body);
        canvas.drawRect(b.left, b.top, b.right, b.bottom, mFill);
        mFill.setShader(null);
        // ② 上缘内高光：贴着上边的一条
        mFill.setShader(cache.hi);
        canvas.drawRect(b.left, b.top, b.right, b.bottom, mFill);
        mFill.setShader(null);
        // ③ 下缘内暗边（大范围压暗，键帽背光）
        mFill.setShader(cache.dark);
        canvas.drawRect(b.left, b.top, b.right, b.bottom, mFill);
        mFill.setShader(null);
        // ④ 最底一条反射光：键帽下缘倒角被反上来的一点亮，压在暗边之上
        mFill.setShader(cache.refl);
        canvas.drawRect(b.left, b.top, b.right, b.bottom, mFill);
        mFill.setShader(null);
        canvas.restore();

        // ⑤ 极淡轮廓，勾边不抢戏
        mFill.setStyle(Paint.Style.STROKE);
        mFill.setStrokeWidth(ThemeManager.dp2px(1f));
        mFill.setColor(pressed ? Color.argb(170, 255, 255, 255)
                : Color.argb(mDark ? 78 : 100, 255, 255, 255));
        canvas.drawPath(path, mFill);
        mFill.setStyle(Paint.Style.FILL);
        mFill.setAlpha(255);   // 别把轮廓的 alpha 留给下一个键（同帧内会互相污染）
    }

    private int textColorFor(KeyDef k, boolean pressed) {
        if (k.cmd.equals("delete")) return pressed ? Color.WHITE : mDeleteText;
        if (k.cmd.equals("enter")) return mEnterText;
        return pressed ? mTextColorPressed : mTextColor;
    }

    // ---- 主题取色 ---------------------------------------------------------

    /**
     * 取一个键样式的底色：数值色直接用；写的是 9-patch 图片路径时，从图中央采样平均色。
     *
     * <p>为什么必须这样：中文2 的主题几乎都把键背景写成图片（{@code Q/默认/zj.9.png} 之类），
     * {@link KeyStyle#getBackgroundColor()} 对字符串只会返回常量兜底值，
     * 于是编辑盘以前完全不受配色影响。
     */
    private static int resolveKeyBg(KeyStyle ks, int def) {
        if (ks == null) return def;
        int c = 0;
        try {
            c = ks.getColor("background", 0);
        } catch (Throwable ignored) {
        }
        if (Color.alpha(c) != 0) return c;
        String img = "";
        try {
            img = ks.getString("background", "");
        } catch (Throwable ignored) {
        }
        int sampled = sampleImageColor(img, 0);
        return sampled != 0 ? sampled : def;
    }

    /** 从图片中央采样平均色（避开 9-patch 外圈 1px 的黑色拉伸标记）。 */
    private static int sampleImageColor(String name, int def) {
        if (name == null || name.isEmpty()) return def;
        Bitmap bmp = null;
        try {
            String path = Config.findImagePath(name);
            if (path == null || path.isEmpty()) return def;
            bmp = BitmapFactory.decodeFile(path);
            if (bmp == null) return def;
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (w < 8 || h < 8) return def;
            int dx = Math.max(1, w / 10), dy = Math.max(1, h / 10);
            int x0 = w / 2 - dx, x1 = w / 2 + dx;
            int y0 = h / 2 - dy, y1 = h / 2 + dy;
            long r = 0, g = 0, b = 0, n = 0;
            for (int y = y0; y <= y1; y++) {
                for (int x = x0; x <= x1; x++) {
                    int p = bmp.getPixel(x, y);
                    if (Color.alpha(p) < 200) continue;
                    r += Color.red(p);
                    g += Color.green(p);
                    b += Color.blue(p);
                    n++;
                }
            }
            if (n == 0) return def;
            return Color.rgb((int) (r / n), (int) (g / n), (int) (b / n));
        } catch (Throwable t) {
            return def;
        } finally {
            if (bmp != null) {
                try {
                    bmp.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 底色上应该用深字还是白字。 */
    private static int contrastOn(int bg) {
        return luminance(bg) > 0.55f ? Color.rgb(0x22, 0x22, 0x22) : Color.WHITE;
    }

    private void drawKeyContent(Canvas canvas, KeyDef k, int color) {
        float cx = k.rect.centerX(), cy = k.rect.centerY();
        if (k.inner) {
            float dx = cx - mPadCX, dy = cy - mPadCY;
            float len = (float) Math.hypot(dx, dy);
            if (len > 0.001f) {
                cx += dx / len * (k.rect.width() * 0.16f);
                cy += dy / len * (k.rect.height() * 0.16f);
            }
        }
        float hs = Math.min(k.rect.width(), k.rect.height()) * 0.17f;
        float iconCy = cy - k.rect.height() * 0.13f;
        float labelCy = cy + k.rect.height() * 0.26f;
        drawIcon(canvas, k.cmd, cx, iconCy, hs, color);
        drawCenteredText(canvas, labelOf(k.cmd), cx, labelCy,
                Math.min(mTextSizePx, k.rect.width() * 0.24f), color);
    }

    // ---- 图标（矢量绘制）--------------------------------------------------

    private void drawIcon(Canvas c, String cmd, float ix, float iy, float hs, int color) {
        mIcon.setColor(color);
        mIcon.setStyle(Paint.Style.STROKE);
        mIcon.setStrokeWidth(Math.max(1.2f, hs * 0.18f));
        mIcon.setStrokeCap(Paint.Cap.ROUND);
        mIcon.setStrokeJoin(Paint.Join.ROUND);
        mIcon.setPathEffect(null);
        switch (cmd) {
            case "undo": curvedArrow(c, ix, iy, hs, false); break;
            case "redo": curvedArrow(c, ix, iy, hs, true); break;
            case "home": barChevron(c, ix, iy, hs, true); break;
            case "end": barChevron(c, ix, iy, hs, false); break;
            case "delete": backspace(c, ix, iy, hs); break;
            case "select_all": dashedSquare(c, ix, iy, hs); break;
            case "cut": scissors(c, ix, iy, hs); break;
            case "copy": copyIcon(c, ix, iy, hs); break;
            case "paste": clipboard(c, ix, iy, hs); break;
            case "enter": returnArrow(c, ix, iy, hs); break;
            default: break;
        }
        mIcon.setStyle(Paint.Style.FILL);
        mIcon.setPathEffect(null);
    }

    private void curvedArrow(Canvas c, float ix, float iy, float hs, boolean redo) {
        float s = redo ? -1f : 1f;
        Path p = mTmpPath;
        p.reset();
        p.moveTo(ix + s * hs * 0.55f, iy + hs * 0.45f);
        p.cubicTo(ix + s * hs * 0.55f, iy - hs * 0.55f,
                  ix - s * hs * 0.55f, iy - hs * 0.55f,
                  ix - s * hs * 0.5f, iy + hs * 0.02f);
        c.drawPath(p, mIcon);
        float tx = ix - s * hs * 0.5f, ty = iy + hs * 0.02f;
        c.drawLine(tx, ty, tx + s * hs * 0.28f, ty - hs * 0.30f, mIcon);
        c.drawLine(tx, ty, tx + s * hs * 0.34f, ty + hs * 0.04f, mIcon);
    }

    private void barChevron(Canvas c, float ix, float iy, float hs, boolean home) {
        if (home) {
            c.drawLine(ix - hs * 0.55f, iy - hs * 0.55f, ix - hs * 0.55f, iy + hs * 0.55f, mIcon);
            c.drawLine(ix + hs * 0.15f, iy - hs * 0.48f, ix - hs * 0.28f, iy, mIcon);
            c.drawLine(ix - hs * 0.28f, iy, ix + hs * 0.15f, iy + hs * 0.48f, mIcon);
        } else {
            c.drawLine(ix + hs * 0.55f, iy - hs * 0.55f, ix + hs * 0.55f, iy + hs * 0.55f, mIcon);
            c.drawLine(ix - hs * 0.15f, iy - hs * 0.48f, ix + hs * 0.28f, iy, mIcon);
            c.drawLine(ix + hs * 0.28f, iy, ix - hs * 0.15f, iy + hs * 0.48f, mIcon);
        }
    }

    private void backspace(Canvas c, float ix, float iy, float hs) {
        Path p = mTmpPath;
        p.reset();
        p.moveTo(ix - hs * 0.7f, iy);
        p.lineTo(ix - hs * 0.2f, iy - hs * 0.5f);
        p.lineTo(ix + hs * 0.65f, iy - hs * 0.5f);
        p.lineTo(ix + hs * 0.65f, iy + hs * 0.5f);
        p.lineTo(ix - hs * 0.2f, iy + hs * 0.5f);
        p.close();
        c.drawPath(p, mIcon);
        c.drawLine(ix + hs * 0.08f, iy - hs * 0.2f, ix + hs * 0.42f, iy + hs * 0.2f, mIcon);
        c.drawLine(ix + hs * 0.42f, iy - hs * 0.2f, ix + hs * 0.08f, iy + hs * 0.2f, mIcon);
    }

    private void dashedSquare(Canvas c, float ix, float iy, float hs) {
        float r = hs * 0.58f;
        mIcon.setPathEffect(new DashPathEffect(new float[]{hs * 0.34f, hs * 0.24f}, 0));
        c.drawRect(ix - r, iy - r, ix + r, iy + r, mIcon);
        mIcon.setPathEffect(null);
    }

    private void scissors(Canvas c, float ix, float iy, float hs) {
        float r = hs * 0.55f;
        c.drawLine(ix - r * 0.7f, iy - r, ix + r * 0.45f, iy + r * 0.35f, mIcon);
        c.drawLine(ix + r * 0.7f, iy - r, ix - r * 0.45f, iy + r * 0.35f, mIcon);
        c.drawCircle(ix - r * 0.38f, iy + r * 0.78f, r * 0.28f, mIcon);
        c.drawCircle(ix + r * 0.38f, iy + r * 0.78f, r * 0.28f, mIcon);
    }

    private void copyIcon(Canvas c, float ix, float iy, float hs) {
        float r = hs * 0.16f;
        RectF rr = mTmpRect;
        rr.set(ix - hs * 0.6f, iy - hs * 0.55f, ix + hs * 0.2f, iy + hs * 0.25f);
        c.drawRoundRect(rr, r, r, mIcon);
        rr.set(ix - hs * 0.15f, iy - hs * 0.2f, ix + hs * 0.6f, iy + hs * 0.6f);
        c.drawRoundRect(rr, r, r, mIcon);
    }

    private void clipboard(Canvas c, float ix, float iy, float hs) {
        float r = hs * 0.16f;
        RectF rr = mTmpRect;
        rr.set(ix - hs * 0.45f, iy - hs * 0.42f, ix + hs * 0.45f, iy + hs * 0.62f);
        c.drawRoundRect(rr, r, r, mIcon);
        rr.set(ix - hs * 0.2f, iy - hs * 0.62f, ix + hs * 0.2f, iy - hs * 0.32f);
        c.drawRoundRect(rr, r, r, mIcon);
    }

    private void returnArrow(Canvas c, float ix, float iy, float hs) {
        Path p = mTmpPath;
        p.reset();
        p.moveTo(ix + hs * 0.6f, iy - hs * 0.45f);
        p.lineTo(ix + hs * 0.6f, iy + hs * 0.15f);
        p.lineTo(ix - hs * 0.45f, iy + hs * 0.15f);
        c.drawPath(p, mIcon);
        c.drawLine(ix - hs * 0.45f, iy + hs * 0.15f, ix - hs * 0.15f, iy - hs * 0.12f, mIcon);
        c.drawLine(ix - hs * 0.45f, iy + hs * 0.15f, ix - hs * 0.15f, iy + hs * 0.42f, mIcon);
    }

    private void drawChevron(Canvas canvas, String dir, float cx, float cy, float s, int color) {
        mIcon.setColor(color);
        mIcon.setStyle(Paint.Style.STROKE);
        mIcon.setStrokeWidth(Math.max(1.2f, s * 0.30f));
        mIcon.setStrokeCap(Paint.Cap.ROUND);
        mIcon.setStrokeJoin(Paint.Join.ROUND);
        mIcon.setPathEffect(null);
        Path p = mTmpPath;
        p.reset();
        switch (dir) {
            case "up":
                p.moveTo(cx - s, cy + s * 0.6f); p.lineTo(cx, cy - s * 0.6f); p.lineTo(cx + s, cy + s * 0.6f);
                break;
            case "down":
                p.moveTo(cx - s, cy - s * 0.6f); p.lineTo(cx, cy + s * 0.6f); p.lineTo(cx + s, cy - s * 0.6f);
                break;
            case "left":
                p.moveTo(cx + s * 0.6f, cy - s); p.lineTo(cx - s * 0.6f, cy); p.lineTo(cx + s * 0.6f, cy + s);
                break;
            default:
                p.moveTo(cx - s * 0.6f, cy - s); p.lineTo(cx + s * 0.6f, cy); p.lineTo(cx - s * 0.6f, cy + s);
                break;
        }
        canvas.drawPath(p, mIcon);
        mIcon.setStyle(Paint.Style.FILL);
    }

    private String labelOf(String cmd) {
        switch (cmd) {
            case "undo": return "撤销";
            case "redo": return "重做";
            case "cut": return "剪切";
            case "copy": return "复制";
            case "paste": return "粘贴";
            case "select_all": return "全选";
            case "home": return "段首";
            case "end": return "段尾";
            case "delete": return mSwipeClear ? "清空" : "删除";
            case "enter": return "回车";
            default: return cmd;
        }
    }

    private void drawCenteredText(Canvas canvas, String s, float cx, float cy, float sizePx, int color) {
        if (s == null || s.isEmpty()) return;
        mText.setColor(color);
        mText.setTextSize(sizePx);
        mText.setTypeface(mFont);
        mText.setTextAlign(Paint.Align.CENTER);
        Paint.FontMetrics fm = mText.getFontMetrics();
        float baseline = cy - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(s, cx, baseline, mText);
    }

    private static int darken(int color, float f) {
        int a = Color.alpha(color);
        return Color.argb(a, (int) (Color.red(color) * f), (int) (Color.green(color) * f), (int) (Color.blue(color) * f));
    }

    private static int lighten(int color, float f) {
        int a = Color.alpha(color);
        return Color.argb(a,
                (int) (Color.red(color) + (255 - Color.red(color)) * f),
                (int) (Color.green(color) + (255 - Color.green(color)) * f),
                (int) (Color.blue(color) + (255 - Color.blue(color)) * f));
    }

    private static float luminance(int color) {
        return (0.2126f * Color.red(color) + 0.7152f * Color.green(color) + 0.0722f * Color.blue(color)) / 255f;
    }

    // ---- 触摸 -------------------------------------------------------------

    // ★★ 2026-11-07：长按连发（删除键 / 四个方向键）。
    //   以前只有抬起时执行一次，删除长按完全没用 —— 删一段字得一下一下点。
    //   现在按下立即响应一次，停 380ms 后每 65ms 重复；手指滑走、抬起、取消都立刻停。
    private static final long REPEAT_START_MS = 380;
    private static final long REPEAT_STEP_MS = 65;
    /** true = 本次按下已经执行过（含连发），抬起时不再补一次。 */
    private boolean mDownHandled;

    // ★ 2026-11-09：删除键「上滑清空」—— 从删除键竖直上滑 >=SWIPE_UP_DP 即整段清空。
    private static final float SWIPE_UP_DP = 32f;
    private float mDownX, mDownY;
    private boolean mSwipeClear;
    // ★ 2026-12-23：删除键横向滑动 = 右滑恢复被删字 / 左滑再删（与主键盘删除键同一套历史）。
    private boolean mSwipeHistory;
    private float mSwipeAnchorX;

    private final Runnable mRepeatRunnable = new Runnable() {
        @Override
        public void run() {
            String cmd = mDownCmd;
            if (cmd == null || !repeatable(cmd)) return;
            doAction(cmd);
            postDelayed(this, REPEAT_STEP_MS);
        }
    };

    private static boolean repeatable(String cmd) {
        return "delete".equals(cmd) || "up".equals(cmd) || "down".equals(cmd)
                || "left".equals(cmd) || "right".equals(cmd);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        float x = ev.getX(), y = ev.getY();
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDownCmd = hit(x, y);
                mDownHandled = false;
                mSwipeClear = false;
                mSwipeHistory = false;
                mDownX = x;
                mDownY = y;
                mSwipeAnchorX = x;
                if (mDownCmd != null && repeatable(mDownCmd)) {
                    doAction(mDownCmd);                 // 立刻响应，别等长按
                    mDownHandled = true;
                    postDelayed(mRepeatRunnable, REPEAT_START_MS);
                }
                startGlow(mDownCmd);                    // 按下即炫光
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE: {
                // ★ 2026-11-09：删除键「上滑清空」。按下的是删除键、手指基本竖直上滑
                //   且越过阈值 ⇒ 锁定为清空，停掉连发，抬起时整段删光。
                //   水平滑动手势（从删除键横滑到别的键）不满足竖直条件，照旧走切键逻辑。
                if ("delete".equals(mDownCmd) && !mSwipeClear) {
                    float dy = mDownY - y;
                    float dx = Math.abs(x - mDownX);
                    float swipeMin = ThemeManager.dp2px(SWIPE_UP_DP);
                    if (dy >= swipeMin && dx <= dy * 0.9f) {
                        mSwipeClear = true;
                        removeCallbacks(mRepeatRunnable);
                        mDownHandled = true;             // 抬起时不再补执行删除
                        invalidate();
                        return true;
                    }
                }
                if (mSwipeClear) return true;            // 已判定上滑，锁住删除键高亮
                // ★ 2026-12-23：删除键横向滑动 —— 右滑逐字恢复、左滑再删。
                //   进入后停掉连发并锁住抬手补删，不再走下面的「滑到别的键」切键逻辑。
                if ("delete".equals(mDownCmd)) {
                    float step = ThemeManager.dp2px(14f);
                    if (!mSwipeHistory && Math.abs(x - mSwipeAnchorX) >= step) {
                        mSwipeHistory = true;
                        removeCallbacks(mRepeatRunnable);
                        mDownHandled = true;
                    }
                    if (mSwipeHistory) {
                        while (x - mSwipeAnchorX >= step) {
                            mSwipeAnchorX += step;
                            if (mService != null) mService.deleteHistoryRestore();
                        }
                        while (mSwipeAnchorX - x >= step) {
                            mSwipeAnchorX -= step;
                            if (mService != null) mService.deleteHistoryRedo();
                        }
                        invalidate();
                        return true;
                    }
                }
                String h = hit(x, y);
                if (!java.util.Objects.equals(h, mDownCmd)) {
                    mDownCmd = h;
                    removeCallbacks(mRepeatRunnable);    // 手指滑到别的键 ⇒ 停连发
                    mDownHandled = true;                 // 抬起时别在新区补执行
                    startGlow(h);                        // 滑到新键：重新起炫光
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                if (mSwipeHistory) {
                    mSwipeHistory = false;
                    mDownCmd = null;
                    mDownHandled = false;
                    removeCallbacks(mRepeatRunnable);
                    stopGlow();
                    invalidate();
                    return true;
                }
                if (mSwipeClear) {
                    mSwipeClear = false;
                    mDownCmd = null;
                    mDownHandled = false;
                    removeCallbacks(mRepeatRunnable);
                    stopGlow();
                    invalidate();
                    if (mService != null) mService.editorClearAll();
                    return true;
                }
                String cmd = hit(x, y);
                String down = mDownCmd;
                mDownCmd = null;
                removeCallbacks(mRepeatRunnable);
                boolean handled = mDownHandled;
                mDownHandled = false;
                stopGlow();
                invalidate();
                if (!handled && cmd != null && cmd.equals(down)) doAction(cmd);
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                mDownCmd = null;
                mDownHandled = false;
                mSwipeClear = false;
                mSwipeHistory = false;
                removeCallbacks(mRepeatRunnable);
                stopGlow();
                invalidate();
                return true;
        }
        return super.onTouchEvent(ev);
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(mRepeatRunnable);   // 面板被摘掉时别留连发任务
        mDownCmd = null;
        mDownHandled = false;
        mSwipeClear = false;
        mSwipeHistory = false;
        if (mGlowAnimator != null) { mGlowAnimator.cancel(); mGlowAnimator = null; }
        if (mGlowReleaseAnimator != null) { mGlowReleaseAnimator.cancel(); mGlowReleaseAnimator = null; }
        mGlowActive = false;
        mGlowCmd = null;
        super.onDetachedFromWindow();
    }

    private String hit(float x, float y) {
        float dx = x - mPadCX, dy = y - mPadCY;
        float d2 = dx * dx + dy * dy;
        if (d2 <= mSelectR * mSelectR) return CENTER;
        float cutR = mPadR + mGap;
        for (KeyDef k : mKeys) {
            if (k.rect.contains(x, y)) {
                if (k.inner && d2 <= cutR * cutR) continue;
                return k.cmd;
            }
        }
        if (d2 <= mPadR * mPadR) {
            double ang = Math.toDegrees(Math.atan2(dy, dx));
            if (ang < 0) ang += 360;
            if (ang >= 225 && ang < 315) return "up";
            if (ang >= 315 || ang < 45) return "right";
            if (ang >= 45 && ang < 135) return "down";
            return "left";
        }
        return null;
    }

    private void doAction(String cmd) {
        if (CENTER.equals(cmd)) {
            mSelecting = !mSelecting;
            if (mService != null) mService.editorSetSelectMode(mSelecting);
            invalidate();
            return;
        }
        if (mService == null) return;
        boolean sel = mSelecting;
        switch (cmd) {
            // ★★ 2026-11-07：上下键不再发 DPAD 键事件 —— 那会让焦点跑出输入框。
            //   改成按文本行自己算光标位置（TrimeService.editorMoveLine）。
            case "up":    mService.editorMoveLine(-1, sel); break;
            case "down":  mService.editorMoveLine(1, sel); break;
            case "left":  mService.editorMoveCursor(-1, sel); break;
            case "right": mService.editorMoveCursor(1, sel); break;
            case "delete": mService.editorSendKey(android.view.KeyEvent.KEYCODE_DEL, 0); break;
            case "enter":  mService.editorSendKey(android.view.KeyEvent.KEYCODE_ENTER, 0); break;
            case "undo":   mService.editorSendKey(android.view.KeyEvent.KEYCODE_Z, android.view.KeyEvent.META_CTRL_ON); break;
            case "redo":   mService.editorSendKey(android.view.KeyEvent.KEYCODE_Y, android.view.KeyEvent.META_CTRL_ON); break;
            case "cut":    mService.editorSendKey(android.view.KeyEvent.KEYCODE_X, android.view.KeyEvent.META_CTRL_ON); break;
            case "copy":   mService.editorSendKey(android.view.KeyEvent.KEYCODE_C, android.view.KeyEvent.META_CTRL_ON); break;
            case "paste":  mService.editorSendKey(android.view.KeyEvent.KEYCODE_V, android.view.KeyEvent.META_CTRL_ON); break;
            case "select_all": mService.editorSendKey(android.view.KeyEvent.KEYCODE_A, android.view.KeyEvent.META_CTRL_ON); break;
            case "home":   mService.editorMoveToStart(); break;   // ★ 2026-11-05：MOVE_HOME keyevent 部分输入框不响应 → 直接 setSelection(0)
            case "end":    mService.editorMoveToEnd(); break;     // ★ 2026-11-05：同上 → setSelection(len)
            default: break;
        }
    }
}
