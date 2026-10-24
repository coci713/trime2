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
import com.osfans.trime.keyboard.AbsKeyboardView;
import com.osfans.trime.keyboard.FlexboxKeyboardView;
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

    public InputView(@NonNull Context context) {
        super(context);
        setClipChildren(false);
        setClipToPadding(false);
        String id = Rime.getRimeStatus().getSchemaId();
        if (TextUtils.isEmpty(id))
            id = Function.getPref(context).getString("select_schema_id", "");
        setKeyboard(id);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        try {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /**
     * ★★ 2026-10-22：把「键盘总高」的变化同步给上层容器。
     *
     * <p>InputView 自己的高度是 RootInputView 建视图时按 {@link ThemeManager#getKeyboardHeight()}
     * 写死的（LayoutParams.height），切换到一个声明了不同总高的键盘（如 4 行的 26 键 = 200dp
     * vs 5 行的 40 键 = 250dp）后必须重设，否则键区会被拉回原高、或者下方留出一条空白。
     */
    private void syncRootKeyboardHeight() {
        TrimeService svc = TrimeService.getInstance();
        if (svc == null) return;
        RootInputView root = svc.getRootInputView();
        if (root == null) return;   // RootInputView 构造期间（自己还没赋值）直接跳过
        root.applyKeyboardHeight();
    }

    /**
     * 反查：{@code mViewCache} 里跟这个 View 实例对应的**真实**键盘 id。
     *
     * <p>{@code ".default"} / {@code ".last"} 这类别名在 mViewCache 里指向的是同一个 View
     * 实例，但「键盘声明的总高」是按真实 id（"kb26" / "number" …）登记的。
     * 所以拿别名去查高度会落空 —— 这里按值反查一次，把别名还原成真实 id。
     */
    private String realKeyboardId(String alias, KeyboardView view) {
        if (view == null) return alias;
        for (java.util.Map.Entry<String, KeyboardView> e : mViewCache.entrySet()) {
            String k = e.getKey();
            if (k == null || k.startsWith(".")) continue;   // 跳过别名本身
            if (e.getValue() == view) return k;
        }
        return alias;
    }

    private void setKeyboardView(KeyboardView keyboardView) {
        if (keyboardView.equals(mKeyboardView))
            return;
        if (keyboardView.isLock()) {
            mViewCache.put(".default", keyboardView);
        }
        oldView = mKeyboardView;
        mKeyboardView = keyboardView;
        ViewParent parent = keyboardView.getParent();
        if (parent != null && parent instanceof ViewGroup) {
            ((ViewGroup) parent).removeView(keyboardView);
        }
        // ★ 2026-10-11 本地定制：重置运行时 ascii 状态，让 isAsciiMode() 只反映键盘自己声明的 ascii_mode。
        //   否则 rime 的 OptionMessage 回调（TrimeService:884）会把 mAsciiMode 污染到其它键盘 View 上
        //   （View 被缓存复用后尤其明显）⇒ 切回主键盘时会带着上一个键盘的英文状态。
        keyboardView.setAsciiMode(false);
        Rime.setRimeOption("ascii_mode", keyboardView.isAsciiMode());
        setShifted(false);
        ModifierState.setShifted(false);
        ModifierState.setShiftLock(false);
        addView(keyboardView, 0, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // ★★ 单手模式：新构造 / 缓存复用的键盘都按服务里的当前状态重排一次
        TrimeService svc = TrimeService.getInstance();
        if (svc != null) setOneHand(svc.getOneHand());
        animateKeyboardIn(keyboardView);
        if (oldView != null) {
            // 旧键盘淡出
            oldView.animate()
                    .alpha(0f)
                    .setDuration(100)
                    .withLayer() // 动画期间使用硬件层加速
                    .withEndAction(() -> {
                        removeView(oldView);
                        oldView.setAlpha(1.0f); // 恢复状态以备下次复用
                    })
                    .start();
        }
        // ★★ 2026-10-22：键盘自己声明了不同总高（如 26 键 200dp）时，同步上层容器高度
        syncRootKeyboardHeight();
    }

    private void setKeyboardView(View keyboardView) {
        oldView = mKeyboardView;
        mKeyboardView = keyboardView;
        ViewParent parent = keyboardView.getParent();
        if (parent != null && parent instanceof ViewGroup) {
            ((ViewGroup) parent).removeView(keyboardView);
        }
        addView(keyboardView, 0, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // ★★ 单手模式：同上（Lua 注入的 View 也会走到这里）
        TrimeService svc = TrimeService.getInstance();
        if (svc != null) setOneHand(svc.getOneHand());
        animateKeyboardIn(keyboardView);
        if (oldView != null) {
            // 旧键盘淡出
            oldView.animate()
                    .alpha(0f)
                    .setDuration(100)
                    .withLayer() // 动画期间使用硬件层加速
                    .withEndAction(() -> {
                        removeView(oldView);
                        oldView.setAlpha(1.0f); // 恢复状态以备下次复用
                    })
                    .start();
        }
        // ★★ 2026-10-22：键盘自己声明了不同总高（如 26 键 200dp）时，同步上层容器高度
        syncRootKeyboardHeight();
    }

    /**
     * ★ 2026-10-22 撤销「键盘切换上浮」动效（连同设置项一起删）：
     * 只保留把复用视图状态复位的必要动作，不再做 alpha/translationY 过渡。
     */
    private void animateKeyboardIn(View view) {
        if (view == null) return;
        view.animate().cancel();
        view.setAlpha(1f);
        view.setTranslationY(0f);
    }

    private String mCurrentSchemaId;
    // 2. 视图缓存：SchemaId -> KeyboardView 实例
    private final Map<String, KeyboardView> mViewCache = new HashMap<>();
    private final Map<String, SymbolsKeyboardView> mSymbolsViewCache = new HashMap<>();

    public void setKeyboard(String id) {
        Log.w("TAG", "setKeyboard:s " + id);
        if (".last".equals(id)) {
            if (oldView != null)
                setKeyboardView(oldView);
            return;
        }
        if (id == null || id.equals(mCurrentSchemaId)) return;
        mCurrentSchemaId = id;
        id = getKeyboardId(id);
        Log.w("TAG", "setKeyboard:e " + id);
        // ★★ 2026-10-22：先登记"当前是哪个键盘"，ThemeManager.getKeyboardHeight() 才能
        //   查到该键盘自己声明的总高（keyboards/*.lua 里的 setKeyboardHeightDp）。
        //   必须在 loadfilex 之前 —— kb26.lua 结尾那段会在 chunk 执行期间就 new
        //   RowKeyboardView，构造函数里立刻要读 getKeyboardHeight()。
        //   ⚠️ getKeyboardId 可能把 id 解析成别名 ".default"（数字键盘的「返回」键就是
        //      select = ".default"），而高度是按**真实键盘 id** 登记的 —— 别名查不到会
        //      退回样式高度，表现为「从数字键盘回来时键盘没缩回去、底部空一截」。
        //      所以这里反查 mViewCache，把别名换成它实际指向的那个 id。
        KeyboardView cachedView = mViewCache.get(id);
        ThemeManager.setActiveKeyboard(
                cachedView != null ? realKeyboardId(id, cachedView) : id);
        // 获取或创建 KeyboardView
        KeyboardView targetView = mViewCache.get(id);
        if (targetView == null) {
            // 初始化 Lua 环境
            Globals globals = JsePlatform.standardGlobals();
            globals.finder = this;
            LuaValue func = globals.loadfilex(id + ".lua");
            try {
                if (func.isfunction()) {
                    LuaValue ret = func.call();
                    if (ret.isuserdata(View.class)) {
                        // ★ 2026-10-11 本地定制：lua 顶层 return View 的键盘（如 default.lua 结尾那段
                        //   「空格滑光标」注入）以前直接调 setKeyboardView(View) 重载 —— 该重载**不会**
                        //   同步 ascii_mode，于是从数字键盘（number.lua 声明 ascii_mode = true）返回主键盘后，
                        //   rime 仍停在英文，必须长按空格才回中文（用户 2026-10-11 报的 bug）。
                        //   这里改走 KeyboardView 重载（会同步 ascii_mode），并补写 mViewCache ——
                        //   原分支提前 return，".default" 一直缺失 ⇒ 每次切回都要重新解析 lua。
                        View v = ret.touserdata(View.class);
                        if (v instanceof KeyboardView) {
                            KeyboardView kv = (KeyboardView) v;
                            mViewCache.put(id, kv);
                            if (kv.isLock())
                                mViewCache.put(".default", kv);
                            setKeyboardView(kv);
                        } else {
                            setKeyboardView(v);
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
                TrimeService.getInstance().showCustomView(symbolsView);
                mCurrentSchemaId = null;
                return;
            } else {
                func = globals.loadfilex("themes/default/keyboards/qwerty36.lua");
                if (func.isfunction())
                    func.call();
                targetView = new RowKeyboardView(getContext(), globals);
            }
            mViewCache.put(id, targetView);
        }
        setKeyboardView(targetView);
    }

    // ★★ 2026-10-10 本地定制：参考同文 LiquidWindow（ResidentWindow，IME 启动期就建好）。
    //   中文2 没有 ResidentWindow 机制，但可以在 IME 启动后的空闲线程把符号面板提前塞进
    //   mSymbolsViewCache，让第一次用户点击「更多/☻」时走 cache-hit 路径，跳过 Lua 解析 +
    //   TabLayout/ViewPager2 构建 + 首屏 99 表情键的 RecyclerView 测量这三轮耗时。
    //   调用方：TrimeService.onCreate() 在 Rime.startup() 后 post 到主线程执行。
    public void prewarmSymbolsView() {
        try {
            String id = "symbols";
            if (mSymbolsViewCache.containsKey(id)) return;
            Globals globals = JsePlatform.standardGlobals();
            globals.finder = this;
            globals.loadfile("symbols.lua").call();
            if (!globals.get("key_maps").istable()) return;
            SymbolsKeyboardView sv = new SymbolsKeyboardView(getContext(), globals);
            mSymbolsViewCache.put(id, sv);
            android.util.Log.w("TAG", "prewarmSymbolsView: cached symbols (init=" + sv + ")");
        } catch (Exception e) {
            android.util.Log.w("TAG", "prewarmSymbolsView failed: " + e);
        }
    }

    private String getKeyboardId(String id) {
        if (id.isEmpty()) {
            String k = Config.getKeyboard(".default");
            if (!TextUtils.isEmpty(k)) {
                if (mViewCache.containsKey(id))
                    return id;
                if (new File(findFile(id + ".lua")).exists())
                    return id;
            }
            id = Rime.getRimeStatus().getSchemaId();
            if (TextUtils.isEmpty(id))
                id = Function.getPref(getContext()).getString("select_schema_id", "");
        }
        Log.w("TAG", "setKeyboard:2 " + id);
        if (mViewCache.containsKey(id))
            return id;
        if (new File(findFile(id + ".lua")).exists())
            return id;

        id = ThemeManager.getKeyboard(id);
        Log.w("TAG", "setKeyboard:4 " + id);
        if (mViewCache.containsKey(id))
            return id;
        if (new File(findFile(id + ".lua")).exists())
            return id;

        id = Rime.getRimeStatus().getSchemaId();
        if (TextUtils.isEmpty(id))
            id = Function.getPref(getContext()).getString("select_schema_id", "");
        Log.w("TAG", "setKeyboard:5 " + id);
        if (mViewCache.containsKey(id))
            return id;
        if (new File(findFile(id + ".lua")).exists())
            return id;

        id = ThemeManager.getKeyboard(id);
        Log.w("TAG", "setKeyboard:6 " + id);
        if (mViewCache.containsKey(id))
            return id;
        if (new File(findFile(id + ".lua")).exists())
            return id;

        return "qwerty36";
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
        if (mKeyboardView instanceof KeyboardView)
            ((KeyboardView) mKeyboardView).setAsciiMode(asciiMode);
    }

    public View getKeyboardView() {
        return mKeyboardView;
    }

    /**
     * ★★ 单手模式（程序侧特性，主题无关）：把当前键盘重排到屏幕一侧。
     *
     * <p>由 {@link TrimeService#setOneHand} 在切换时调用；每次装键盘
     * （{@link #setKeyboardView}）后也会按服务里的当前状态补一次，
     * 保证缓存复用 / 新构造的视图状态一致。只有 RowKeyboardView 支持
     * （Q40 / 小鹤的主键盘都是它），其它类型（符号面板等）忽略。
     */
    public void setOneHand(String mode) {
        if (mKeyboardView instanceof RowKeyboardView) {
            ((RowKeyboardView) mKeyboardView).setOneHand(mode);
        }
    }
}
