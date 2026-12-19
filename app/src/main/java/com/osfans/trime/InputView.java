/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.androlua.LuaUtil;
import com.osfans.trime.core.Rime;
import com.osfans.trime.editor.LuaPatchManager;
import com.osfans.trime.keyboard.AbsKeyboardView;
import com.osfans.trime.keyboard.FlexboxKeyboardView;
import com.osfans.trime.keyboard.KeyView;
import com.osfans.trime.keyboard.KeyboardView;
import com.osfans.trime.keyboard.ModifierState;
import com.osfans.trime.keyboard.RowKeyboardView;
import com.osfans.trime.keyboard.SymbolsKeyboardView;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.util.Function;

import androidx.annotation.NonNull;

import org.luaj.Globals;
import org.luaj.LuaValue;
import org.luaj.lib.ResourceFinder;
import org.luaj.lib.jse.JsePlatform;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

public class InputView extends FrameLayout implements ResourceFinder {

    private View mKeyboardView;
    private Globals globals;
    private View oldView;
    private boolean mNormalAsciiMode;
    // ★★ 2026-10-25 本地定制：缓存与上下文跟踪改成 static。
    //   切换配色时 RootInputView.setStyle() 会重建整棵视图树 ⇒ InputView 换新实例，
    //   实例级缓存会全丢 ⇒ 每个键盘都要重跑 lua + 重造 40 个 KeyView（切配色卡顿的主因）。
    //   静态化后重建时命中缓存，只调 refreshStyle() 原地换肤。
    private static String mKeyboardContext;
    private static String mCurrentKeyboardVersion;
    private boolean mInputFieldKeyboard;
    private static String mDefaultKeyboardId;
    private static final Map<String, String> mViewVersions = new HashMap<>();

    public InputView(@NonNull Context context) {
        this(context, currentSchema(context));
    }

    public InputView(@NonNull Context context, String request) {
        this(context, request, null);
    }

    public InputView(@NonNull Context context, String request, Boolean normalAsciiMode) {
        super(context);
        setClipChildren(false);
        setClipToPadding(false);
        mNormalAsciiMode = normalAsciiMode == null ? Rime.getRimeOption("ascii_mode") : normalAsciiMode;
        setKeyboard(request);
    }

    private static String currentSchema(Context context) {
        String id = Rime.getCurrentRimeSchema();
        return com.osfans.trime.theme.SchemaKeyboardConfig.validId(id) ? id
                : Function.getPref(context).getString("select_schema_id", "");
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        try {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void setKeyboardView(KeyboardView keyboardView) {
        if (mKeyboardView instanceof KeyboardView && !((KeyboardView) mKeyboardView).isAsciiModeLocked())
            mNormalAsciiMode = Rime.getRimeOption("ascii_mode");
        if (keyboardView.isLock() && !mInputFieldKeyboard) {
            mViewCache.put(".default", keyboardView);
            for (Map.Entry<String, KeyboardView> entry : mViewCache.entrySet()) {
                if (entry.getValue() == keyboardView && com.osfans.trime.theme.SchemaKeyboardConfig.validId(entry.getKey())) {
                    mDefaultKeyboardId = entry.getKey(); break;
                }
            }
        }
        keyboardView.setAsciiMode(mNormalAsciiMode);
        Rime.setRimeOption("ascii_mode", keyboardView.isAsciiMode());
        setShifted(false);
        ModifierState.setShifted(false);
        ModifierState.setShiftLock(false);
        displayKeyboardView(keyboardView);
    }

    private void setKeyboardView(View keyboardView) {
        if (keyboardView instanceof KeyboardView) { setKeyboardView((KeyboardView) keyboardView); return; }
        displayKeyboardView(keyboardView);
    }

    private void displayKeyboardView(View keyboardView) {
        if (keyboardView == mKeyboardView) return;
        oldView = mKeyboardView;
        final View outgoing = oldView;
        mKeyboardView = keyboardView;
        keyboardView.animate().cancel(); keyboardView.setAlpha(1f);
        ViewParent parent = keyboardView.getParent();
        if (parent != null && parent instanceof ViewGroup) {
            ((ViewGroup) parent).removeView(keyboardView);
        }
        addView(keyboardView, 0, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // ★★ 单手模式：新构造 / 缓存复用的键盘都按服务里的当前状态重排一次
        TrimeService svc = TrimeService.getInstance();
        if (svc != null) setOneHand(svc.getOneHand());
        animateKeyboardIn(keyboardView);
        if (outgoing != null) {
            // 旧键盘淡出
            outgoing.animate()
                    .alpha(0f)
                    .setDuration(100)
                    .withLayer() // 动画期间使用硬件层加速
                    .withEndAction(() -> {
                        if (outgoing != mKeyboardView) removeView(outgoing);
                        outgoing.setAlpha(1.0f);
                    })
                    .start();
        }
        // ★★ 2026-10-22：键盘自己声明了不同总高（如 26 键 200dp）时，同步上层容器高度
        syncRootKeyboardHeight();
    }

    /**
     * ★ 2026-10-22 撤销「键盘切换上浮」动效：只保留把复用视图状态复位的必要动作，
     * 不再做 alpha/translationY 过渡。
     */
    private void animateKeyboardIn(View view) {
        if (view == null) return;
        view.animate().cancel();
        view.setAlpha(1f);
        view.setTranslationY(0f);
    }

    /**
     * ★★ 2026-10-22：把「键盘总高」的变化同步给上层容器。
     * InputView 自己的高度是 RootInputView 建视图时按 ThemeManager.getKeyboardHeight()
     * 写死的，切换到声明了不同总高的键盘后必须重设。
     */
    private void syncRootKeyboardHeight() {
        TrimeService svc = TrimeService.getInstance();
        if (svc == null) return;
        RootInputView root = svc.getRootInputView();
        if (root == null) return;
        root.applyKeyboardHeight();
    }

    /** 反查缓存里与 view 对应的真实键盘 id（".default"/".last" 别名 → "kb26" 等）。 */
    private String realKeyboardId(String alias, KeyboardView view) {
        if (view == null) return alias;
        for (Map.Entry<String, KeyboardView> e : mViewCache.entrySet()) {
            String k = e.getKey();
            if (k == null || k.startsWith(".")) continue;
            if (e.getValue() == view) return k;
        }
        return alias;
    }

    private String mCurrentSchemaId;

    /** ★ 2026-11-01 本地定制：当前键盘的 id（给 TrimeService.toggleKeyboard 用）。 */
    public String getCurrentKeyboardId() {
        return mCurrentSchemaId;
    }

    // 2. 视图缓存：SchemaId -> KeyboardView 实例（本地定制：static，见字段区注释）
    private static final Map<String, KeyboardView> mViewCache = new HashMap<>();
    private static final Map<String, SymbolsKeyboardView> mSymbolsViewCache = new HashMap<>();
    private static final Map<String, View> mCustomViewCache = new HashMap<>();

    /**
     * ★★ 2026-10-25 本地定制：切换配色后，把所有缓存中的键盘视图原地换肤。
     * 必须在 ThemeManager.setStyle() 之后、RootInputView 重建之前调用。
     */
    public static void refreshCachedStyles() {
        final int kbHeight = ThemeManager.getKeyboardHeight();
        boolean heightChanged = false;
        for (KeyboardView kv : mViewCache.values()) {
            if (kv instanceof RowKeyboardView && ((RowKeyboardView) kv).getBuiltHeight() != kbHeight) {
                heightChanged = true;
                break;
            }
        }
        // 符号面板按旧样式构建，换配色只能重建（清掉后由 prewarmSymbolsView 重新预热）
        mSymbolsViewCache.clear();
        if (heightChanged) {
            mViewCache.clear();
            android.util.Log.w("TAG", "refreshCachedStyles: keyboard height changed, dropping view cache");
            return;
        }
        java.util.IdentityHashMap<KeyboardView, Boolean> seen = new java.util.IdentityHashMap<>();
        KeyView.sResolveCost = 0;
        KeyView.sPressedCost = 0;
        KeyView.sRebuildCost = 0;
        long t0 = System.currentTimeMillis();
        for (KeyboardView kv : mViewCache.values()) {
            if (kv == null || seen.put(kv, Boolean.TRUE) != null) continue;
            try {
                kv.refreshStyle();
            } catch (Throwable e) {
                android.util.Log.w("TAG", "refreshCachedStyles failed: " + e);
            }
        }
        lastRefreshCost = System.currentTimeMillis() - t0;
        lastResolveCost = KeyView.sResolveCost;
        lastPressedCost = KeyView.sPressedCost;
        lastRebuildCost = KeyView.sRebuildCost;
        android.util.Log.w("TAG", "refreshCachedStyles: " + seen.size() + " view(s) in "
                + lastRefreshCost + "ms [resolve " + lastResolveCost
                + ", pressed " + lastPressedCost + ", rebuild " + lastRebuildCost + "]");
    }

    /** 上一次 refreshCachedStyles() 的耗时拆解（诊断用）。 */
    public static long lastRefreshCost = 0;
    public static long lastResolveCost = 0;
    public static long lastPressedCost = 0;
    public static long lastRebuildCost = 0;

    /** 清空所有键盘缓存（Service 销毁 / 换主题时调用，避免静态 Map 拖住 View/Context）。 */
    public static void clearCache() {
        mViewCache.clear();
        mSymbolsViewCache.clear();
        mCustomViewCache.clear();
        mViewVersions.clear();
        mKeyboardContext = null;
        mCurrentKeyboardVersion = null;
        mDefaultKeyboardId = null;
    }

    /** 旋转后清掉符号面板缓存（列数按旧宽度算的，复用会错乱）。 */
    public static void clearSymbolsViewCache() {
        mSymbolsViewCache.clear();
    }

    public void setKeyboard(String id) {
        if (id == null) return;
        mInputFieldKeyboard = ".input.number".equals(id) || ".input.ascii".equals(id);
        String context = Config.getTheme() + "\n" + Config.getKeyboardState() + "\n" + currentSchema(getContext());
        if (!context.equals(mKeyboardContext)) {
            mKeyboardContext = context; mCurrentSchemaId = null; mDefaultKeyboardId = null; oldView = null;
            mViewCache.clear(); mSymbolsViewCache.clear(); mCustomViewCache.clear(); mViewVersions.clear();
        }
        if (".last".equals(id)) {
            if (oldView != null) {
                setKeyboardView(oldView);
                mCurrentSchemaId = null;
            }
            return;
        }
        id = getKeyboardId(id);
        String version = keyboardVersion(id);
        if (id.equals(mCurrentSchemaId) && version.equals(mCurrentKeyboardVersion)) return;
        mCurrentSchemaId = id; mCurrentKeyboardVersion = version;
        if (!".default".equals(id) && !version.equals(mViewVersions.get(id))) { mViewCache.remove(id); mSymbolsViewCache.remove(id); mCustomViewCache.remove(id); }
        Log.w("TAG", "setKeyboard:e " + id);
        // ★★ 2026-10-22：先登记"当前是哪个键盘"，ThemeManager.getKeyboardHeight() 才能查到
        //   该键盘自己声明的总高（keyboards/*.lua 里的 setKeyboardHeightDp）。
        //   ⚠️ 必须在 loadfilex 之前 —— kb26.lua 结尾那段会在 chunk 执行期间就 new
        //      RowKeyboardView，构造函数里立刻要读 getKeyboardHeight()。
        KeyboardView cachedView = mViewCache.get(id);
        // ★ 2026-11-01 横屏分体：横竖屏切换会改变 shouldSplitKeyboard() 判定。
        //   静态缓存不会因旋转失效，若复用旧视图，分体状态仍是构建时的旧值 → 看不到效果。
        //   分体状态与当前需求不一致时，把该视图（含所有别名键）从缓存摘除，走重建分支。
        boolean wantSplit = TrimeService.shouldSplitKeyboard();
        if (cachedView != null && cachedView.isSplit() != wantSplit) {
            final KeyboardView drop = cachedView;
            mViewCache.entrySet().removeIf(e -> e.getValue() == drop);
            cachedView = null;
            android.util.Log.w("TAG", "setKeyboard: split state changed (want="
                    + wantSplit + "), dropping cached view for " + id);
        }
        ThemeManager.setActiveKeyboard(
                cachedView != null ? realKeyboardId(id, cachedView) : id);
        // 获取或创建 KeyboardView
        View customView = mCustomViewCache.get(id);
        if (customView != null) {
            setKeyboardView(customView);
            return;
        }
        KeyboardView targetView = mViewCache.get(id);
        if (targetView == null) {
            // 初始化 Lua 环境
            Globals globals = JsePlatform.standardGlobals();
            globals.finder = this;
            String path = keyboardResourceName(id);
            File base = keyboardFile(id);
            try {
                LuaValue func = globals.loadfilex(base.isFile() ? base.getAbsolutePath() : path);
                if (func.isfunction()) {
                    LuaValue ret = func.call();
                    try { LuaPatchManager.applyFile(globals, globals, base); }
                    catch (Exception e) { ThemeManager.sendMsg("键盘补丁: " + e); }
                    if (ret.isuserdata(View.class)) {
                        // ★ 2026-10-11 本地定制：lua 顶层 return 的 View 若是 KeyboardView（如 default.lua
                        //   结尾「空格滑光标」注入），必须走 KeyboardView 重载以同步 ascii_mode，
                        //   并写入 mViewCache —— 原分支直接 return，".default" 缺失 ⇒ 每次切回都重跑 lua。
                        View v = ret.touserdata(View.class);
                        if (v instanceof KeyboardView) {
                            KeyboardView kv = (KeyboardView) v;
                            mViewCache.put(id, kv);
                            if (kv.isLock()) mViewCache.put(".default", kv);
                            mViewVersions.put(id, version);
                            setKeyboardView(kv);
                        } else {
                            customView = v;
                            mCustomViewCache.put(id, customView);
                            mViewVersions.put(id, version);
                            setKeyboardView(customView);
                        }
                        return;
                    }
                } else {
                    ThemeManager.sendMsg("setKeyboard " + func.tojstring());
                }
            } catch (Exception e) {
                ThemeManager.sendMsg("setKeyboard " + e);
            }
            //Log.w("TAG", "setKeyboard: "+globals.checktable().dump().tojstring() );
            // 创建并存入缓存
            if (globals.get("rows").istable()) {
                targetView = new RowKeyboardView(getContext(), globals);
            } else if (globals.get("flex_box").istable()) {
                targetView = new FlexboxKeyboardView(getContext(), globals);
            } else if (globals.get("keys").istable()) {
                targetView = new AbsKeyboardView(getContext(), globals);
            } else if (globals.get("key_maps").istable()) {
                SymbolsKeyboardView symbolsView = mSymbolsViewCache.get(id);
                if (symbolsView == null) {
                    symbolsView = new SymbolsKeyboardView(getContext(), globals);
                    mSymbolsViewCache.put(id, symbolsView);
                }
                mViewVersions.put(id, version);
                if (TrimeService.getInstance() != null) TrimeService.getInstance().showCustomView(symbolsView);
                mCurrentSchemaId = null;
                return;
            } else {
                globals = JsePlatform.standardGlobals(); globals.finder = this;
                LuaValue func = globals.loadfilex("themes/default/keyboards/qwerty36.lua");
                if (func.isfunction())
                    func.call();
                targetView = new RowKeyboardView(getContext(), globals);
            }
            mViewCache.put(id, targetView);
            mViewVersions.put(id, version);
        }
        setKeyboardView(targetView);
    }

    // ★★ 2026-10-10 本地定制：IME 启动后空闲时把符号面板提前塞进 mSymbolsViewCache，
    //   让第一次点「更多/☻」走 cache-hit，跳过 Lua 解析 + 页面构建 + 首屏测量。
    public void prewarmSymbolsView() {
        try {
            String id = "symbols";
            if (mSymbolsViewCache.containsKey(id)) return;
            long t0 = System.currentTimeMillis();
            Globals globals = JsePlatform.standardGlobals();
            globals.finder = this;
            globals.loadfile("symbols.lua").call();
            if (!globals.get("key_maps").istable()) return;
            SymbolsKeyboardView sv = new SymbolsKeyboardView(getContext(), globals);
            mSymbolsViewCache.put(id, sv);
            mViewVersions.put(id, keyboardVersion(id));
            long t1 = System.currentTimeMillis();
            prewarmLayout(sv);
            android.util.Log.w("TAG", "prewarmSymbolsView: built in " + (t1 - t0)
                    + "ms, laid out in " + (System.currentTimeMillis() - t1) + "ms");
        } catch (Throwable e) {
            android.util.Log.w("TAG", "prewarmSymbolsView failed: " + e);
        }
    }

    /** 给还没 attach 的视图手工量一次、排一次，逼 ViewPager2/RecyclerView 提前建好页面。 */
    private void prewarmLayout(View v) {
        try {
            TrimeService svc = TrimeService.getInstance();
            int w = svc != null ? svc.getWidth() : 0;
            if (w <= 0) w = getResources().getDisplayMetrics().widthPixels;
            int h = ThemeManager.getKeyboardHeight();
            if (w <= 0 || h <= 0) return;
            long a = System.currentTimeMillis();
            v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
            long b = System.currentTimeMillis();
            v.layout(0, 0, w, h);
            long c = System.currentTimeMillis();
            android.util.Log.w("TAG", "prewarmLayout: measure " + (b - a) + "ms, layout " + (c - b) + "ms");
        } catch (Throwable e) {
            android.util.Log.w("TAG", "prewarmLayout failed: " + e);
        }
    }

    private String getKeyboardId(String id) {
        String schemaId = currentSchema(getContext());
        boolean fieldKeyboard = ".input.number".equals(id) || ".input.ascii".equals(id);
        if (fieldKeyboard) id = id.substring(7);
        id = normalizeKeyboardId(id);
        if (!fieldKeyboard && (id.isEmpty() || ".default".equals(id) || id.equals(schemaId))) {
            if (".default".equals(id) && mDefaultKeyboardId != null && Config.getKeyboard(schemaId).isEmpty()) {
                try {
                    if (com.osfans.trime.theme.SchemaKeyboardConfig.read(new File(Config.getThemeDir(Config.getTheme())))
                            .resolve(schemaId, Config.getKeyboardState()) == null) return mDefaultKeyboardId;
                } catch (java.io.IOException ignored) {}
            }
            return ThemeManager.getKeyboard(schemaId);
        }
        // Resolve the local file before validating the identifier. This keeps
        // custom Lua View keyboards working when they use a path-like ID.
        if (keyboardFile(id).isFile()) return id;
        if (!com.osfans.trime.theme.SchemaKeyboardConfig.validId(id)) return ThemeManager.getKeyboard(schemaId);
        try (InputStream ignored = getContext().getAssets().open("themes/default/keyboards/" + keyboardResourceName(id))) { return id; }
        catch (java.io.IOException ignored) { return ThemeManager.getKeyboard(schemaId); }
    }

    private String keyboardVersion(String id) {
        if (".default".equals(id)) return ".default";
        File file = keyboardFile(id), patch = LuaPatchManager.file(file);
        return file.isFile() + ":" + file.lastModified() + ":" + file.length() + ":" + patch.lastModified() + ":" + patch.length();
    }

    private static String normalizeKeyboardId(String id) {
        if (id == null) return "";
        return id.endsWith(".lua") ? id.substring(0, id.length() - 4) : id;
    }

    private static String keyboardResourceName(String id) {
        return id != null && id.endsWith(".lua") ? id : id + ".lua";
    }

    private File keyboardFile(String id) {
        String name = keyboardResourceName(id);
        File direct = new File(name);
        if (direct.isFile()) return direct;
        return new File(findFile(name));
    }

    @Override
    public InputStream findResource(String name) {
        if (TextUtils.isEmpty(name))
            return null;
        try {
            if (new File(name).exists())
                return new FileInputStream(name);
        } catch (Exception e) {
            if (BuildConfig.DEBUG)
                e.printStackTrace();
        }
        try {
            return new FileInputStream(new File(Config.getKeyboardDir(), name));
        } catch (Exception e) {
            if (BuildConfig.DEBUG)
                e.printStackTrace();
        }
        if (!name.endsWith(".lua"))
            return null;
        try {
            return getContext().getAssets().open("themes/default/keyboards/" + name);
        } catch (Exception e) {
            if (BuildConfig.DEBUG)
                e.printStackTrace();
        }
        try {
            //name = name.replace(".lua", "");
            //if (!name.startsWith("themes/default/") && !TextUtils.isEmpty(name)) {
            //    //Toast.makeText(getContext(), "未找到 " + name, Toast.LENGTH_SHORT).show();
            //    return null;
            //}
            return getContext().getAssets().open(name);
        } catch (Exception e) {
            if (BuildConfig.DEBUG)
                e.printStackTrace();
        }
        return null;
    }

    @Override
    public String findFile(String filename) {
        if (TextUtils.isEmpty(filename))
            return null;
        if (filename.startsWith("/"))
            return filename;
        return new File(Config.getKeyboardDir(), filename).getAbsolutePath();
    }

    public void invalidateComposingKeys() {
        if (mKeyboardView instanceof KeyboardView)
            ((KeyboardView) mKeyboardView).invalidateComposingKeys();
    }

    public void invalidateAllKeys() {
        if (mKeyboardView instanceof KeyboardView)
            ((KeyboardView) mKeyboardView).invalidateAllKeys();
        //for (KeyboardView value : mViewCache.values()) {
        //    value.invalidateAllKeys();
        //}
    }

    public boolean isShifted() {
        return ModifierState.isShifted();
    }

    public void setShifted(boolean shifted) {
        if (mKeyboardView instanceof KeyboardView)
            ((KeyboardView) mKeyboardView).setShifted(shifted);
    }

    public void setAsciiMode(boolean asciiMode) {
        if (mKeyboardView instanceof KeyboardView) {
            if (!((KeyboardView) mKeyboardView).isAsciiModeLocked()) mNormalAsciiMode = asciiMode;
            ((KeyboardView) mKeyboardView).setAsciiMode(asciiMode);
        }
    }

    public boolean getNormalAsciiMode() {
        return mKeyboardView instanceof KeyboardView && !((KeyboardView) mKeyboardView).isAsciiModeLocked()
                ? Rime.getRimeOption("ascii_mode") : mNormalAsciiMode;
    }

    public View getKeyboardView() {
        return mKeyboardView;
    }

    /**
     * ★★ 单手模式（程序侧特性，主题无关）：把当前键盘重排到屏幕一侧。
     * 由 TrimeService.setOneHand 在切换时调用；每次装键盘后也会按服务里的当前状态补一次。
     */
    public void setOneHand(String mode) {
        if (mKeyboardView instanceof RowKeyboardView) {
            ((RowKeyboardView) mKeyboardView).setOneHand(mode);
        }
    }
}
