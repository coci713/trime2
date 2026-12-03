/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime.core;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import com.androlua.LuaApplication;
import com.osfans.trime.BuildConfig;
import com.osfans.trime.Config;
import com.osfans.trime.R;
import com.osfans.trime.TrimeApplication;
//import com.osfans.trime.core.isStorageAvailable;
import com.osfans.trime.data.opencc.OpenCCDictManager;
import com.osfans.trime.util.Function;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;




public class Rime implements RimeApi, RimeLifecycleOwner {
    public static final int META_SHIFT_ON = RimeKeyEvent.getModifierByName("Shift");
    public static final int META_CTRL_ON = RimeKeyEvent.getModifierByName("Control");
    public static final int META_ALT_ON = RimeKeyEvent.getModifierByName("Alt");
    public static final int META_RELEASE_ON = RimeKeyEvent.getModifierByName("Release");
    private static boolean isAsciiMode;
    private final RimeLifecycleImpl lifecycleImpl = new RimeLifecycleImpl();

    // WARNING: Kotlin Flows cannot be directly mapped to standard Java, this is a conceptual conversion.
    private static final SharedFlowImpl<RimeMessage> messageFlow_ = new SharedFlowImpl<>(15);
    //TODO 获取 LuaApplication.getInstance().getApplicationContext();
    private final TrimeApplication appContext = LuaApplication.getInstance();
    private static boolean isComposing = false;
    private static boolean hasMenu = false;
    private static boolean paging = false;

    public static boolean isComposing() {
        return isComposing;
    }

    public static void toggleOption(String toggle) {
        setRimeOption(toggle, !getRimeOption(toggle));
        if(toggle.equals("ascii_mode"))
           isAsciiMode =getRimeOption(toggle);
    }

    public static boolean isAsciiMode() {
        return isAsciiMode;
    }

    public static boolean isVoidKeycode(int keycode) {
        int XK_VoidSymbol = 0xffffff;
        return keycode <= 0 || keycode == XK_VoidSymbol;
    }

    public boolean onText(CharSequence text) {
        if (text == null || text.length() == 0) return false;
        return Boolean.TRUE.equals(withRimeContext(() -> {
            boolean it = simulateRimeKeySequence(text.toString().replace("{}", "{braceleft}{braceright}"));
            if (it) Rime.this.emitResponse();
            return it;
        }));
    }

    // 对应 Kotlin 的 private set
    private void setComposing(boolean composing) {
        isComposing = composing;
    }

    public static boolean hasMenu() {
        return hasMenu;
    }

    // 对应 Kotlin 的 private set
    private void setHasMenu(boolean hasMenu) {
        this.hasMenu = hasMenu;
    }

    public static boolean isPaging() {
        return paging;
    }

    // 对应 Kotlin 的 private set
    private void setPaging(boolean paging) {
        this.paging = paging;
    }

    @Override
    public SharedFlowImpl<?> getMessage() {
        return messageFlow_;
    }

    @Override
    public RimeLifecycle getLifecycle() {
        return lifecycleImpl;
    }

    @Override
    public Executor getLifecycleExecutor() {
        return RimeLifecycleOwner.super.getLifecycleExecutor();
    }

    @Override
    public RimeLifecycle.State getState() {
        return lifecycleImpl.getCurrentState();
    }

    @Override
    public boolean isReady() {
        return lifecycleImpl.getCurrentState() == RimeLifecycle.State.READY;
    }

    @Override
    public RimeSchema getSchemaCached() {
        return schemaCached;
    }

    @Override
    public RimeProto.Status getStatusCached() {
        return statusCached;
    }

    @Override
    public RimeProto.Context.Composition getCompositionCached() {
        return compositionCached;
    }

    @Override
    public RimeProto.Context.Menu getMenuCached() {
        return menuCached;
    }


    private RimeSchema schemaCached;
    private RimeProto.Status statusCached = new RimeProto.Status();
    private RimeProto.Context.Composition compositionCached = new RimeProto.Context.Composition();
    private RimeProto.Context.Menu menuCached = new RimeProto.Context.Menu();

    // Simulating delegated property: AppPrefs.defaultInstance().general.asciiSwitchTips
    private boolean getShowAsciiSwitchTips() {
        // Assume AppPrefs.defaultInstance().general.getAsciiSwitchTips() is implemented in Java
        //return AppPrefs.defaultInstance().general.getAsciiSwitchTips();
        return false;
    }

    private String lastAsciiTipsText = "";
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private AtomicReference<ScheduledFuture<?>> asciiSwitchTipsJob = new AtomicReference<>(null);

    // Executor for Rime context operations (simulating CoroutineDispatcher)
    private final RimeDispatcher dispatcher;

    /**
     * 引擎「不可用窗口」的截止时间（{@link SystemClock#elapsedRealtime()}），0 表示当前可用。
     *
     * <p>⚠️ 为什么需要它（2026-10-25 22:12 / 10-26 13:39 两次真机崩溃的根因）：
     * {@code startupRime()} 里最后一步是 {@code rime->start_maintenance(fullCheck)}，
     * 而 librime 的 {@code Deployer::StartMaintenance()} 是**起一条后台线程**去重写
     * build/*.table.bin / *.prism.bin 的，函数立刻返回（见 librime src/rime/deployer.cc）。
     * 也就是说 <b>startRime() 返回 ≠ 部署完成</b>。
     *
     * <p>部署（{@code deploy()}）的实现是 {@code exitRime() → startRime()}：session 被销毁后，
     * 这条后台线程还在重写词库文件。此时任何 JNI 调用都会走到
     * {@code Rime::session()} 去懒创建 session，进而 {@code Dictionary::Load()} 读到半写好的
     * 词库文件，表现为 marisa::StringTable / __strncmp 的 SIGSEGV。
     *
     * <p>所以：窗口期内 {@link #withRimeContext} 直接短路，UI 侧的直调 JNI 统一用
     * {@link #isEngineAvailable()} 挡住；窗口由 librime 的 deploy success/failure 消息关闭
     * （{@code Deployer::Run()} 必定成对发出 start 与 success/failure），另加看门狗兜底。
     */
    private static volatile long sEngineDownUntil = 0L;

    /** 引擎当前是否可安全调用 JNI（不在部署/销毁窗口里）。 */
    public static boolean isEngineAvailable() {
        long until = sEngineDownUntil;
        return until == 0L || SystemClock.elapsedRealtime() > until;
    }

    private static void enterEngineDownWindow(long timeoutMs) {
        sEngineDownUntil = SystemClock.elapsedRealtime() + timeoutMs;
    }

    private static void exitEngineDownWindow() {
        sEngineDownUntil = 0L;
    }

    // 部署消息的「安静期」释放。
    // librime 的 Deployer::Run() 是 do-while：一个批次跑完就发一次 success，之后可能还有后续批次
    // （见 librime src/rime/deployer.cc）。所以收到 success/failure 不能立刻放开窗口，
    // 要等一段时间内没有新消息、确认维护线程真的收工了再放开。
    private static final android.os.Handler sGateHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static final Runnable sEngineRelease = Rime::exitEngineDownWindow;

    private static void scheduleEngineRelease(long delayMs) {
        sGateHandler.removeCallbacks(sEngineRelease);
        sGateHandler.postDelayed(sEngineRelease, delayMs);
    }

    private static void cancelEngineRelease() {
        sGateHandler.removeCallbacks(sEngineRelease);
    }

    /**
     * 实例代际计数。每 new 一个 Rime 就 +1。
     *
     * <p>⚠️ 2026-11-01 修复「切到别的输入法再切回来就打不了字，只有重新部署才好」：
     * IME 服务被销毁 ≠ 进程退出。用户切走时 Android 会 destroy 本服务（进程仍在），
     * 切回来时重建服务、重建 Rime 实例。而 {@link #sEngineDownUntil} 是 <b>static</b>，
     * 会被上一代实例的 {@code nativeFinalize()} 写成「24 小时后」并残留下来 ⇒
     * 新引擎其实已经起来了，{@link #isEngineAvailable()} 却一直返回 false，
     * 所有 JNI（含 processKey）被 {@link #withRimeContext} 短路 ⇒ 按键完全无反应。
     * 「重新部署」之所以能救，是因为 {@code deploy()} 走 {@code dispatcher.post()} 绕过了这个检查，
     * 部署完成后 librime 的 deploy success 消息会把窗口清零。
     *
     * <p>修法：① 新实例 {@code nativeStartup()} 时无条件清掉上一代留下的窗口；
     * ② {@code nativeFinalize()} 只在「自己仍是最新一代」时才设窗口，避免旧实例晚到的销毁
     * 把新一代实例的引擎又关掉。
     */
    private static final java.util.concurrent.atomic.AtomicInteger sGeneration =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private final int mGeneration = sGeneration.incrementAndGet();

    /**
     * ★ 2026-12-02 做1：按键代际计数。每投递一次按键（同步或异步）就 +1，
     * 处理任务在真正执行时若发现已有更新的代际（mInputGeneration 已前进），
     * 说明本任务是「过期键」，其 composition / candidate / status 刷新一律丢弃，
     * 只保留 commit（提交是不可丢失的最终态）。
     *
     * <p>配合 {@link #processKeyAsync} 的 fire-and-forget：主线程不再等引擎，
     * 快速连打时中间态被合并，只显示最新一次按键后的候选，杜绝旧键覆盖新键。
     */
    private final java.util.concurrent.atomic.AtomicInteger mInputGeneration =
            new java.util.concurrent.atomic.AtomicInteger(0);

    public Rime(Runnable runnable) {
        if (lifecycleImpl.getCurrentState() != RimeLifecycle.State.STOPPED) {
            throw new IllegalStateException("Rime has already been created!");
        }

        this.dispatcher = new RimeDispatcher(new RimeDispatcher.RimeController() {
            @Override
            public void nativeStartup() {
                Log.w("rime", "nativeStartup: " );
                // ★★ 2026-11-01：新引擎已起来 ⇒ 上一代实例 finalize 留下的「不可用窗口」必须作废，
                //   否则本进程内所有 JNI 都会被 isEngineAvailable() 挡掉（切输入法后打不了字的根因）。
                //   顺带撤掉上一代可能还挂着的「安静期后放开窗口」延时任务，免得它把
                //   本代刚开始的部署窗口（180s）提前清掉。
                cancelEngineRelease();
                exitEngineDownWindow();
                // 静态的输入状态同样是跨实例残留：上一代若在销毁途中没走完 onFinishInput，
                // isComposing 会停在 true，新实例一上来就「以为自己在打字」。
                isComposing = false;
                hasMenu = false;
                paging = false;
                engineLog("startup gen=" + mGeneration + " (cleared engine-down window)");
                // ⚠️ 这里千万别调任何 JNI：startRime() 内部的 start_maintenance 是异步的，
                //    首次安装/配置变更时它正在重写词库，此时创建 session 会崩（10-26 13:39 实测）。
                startRime(false);
                runnable.run();
                lifecycleImpl.emitState(RimeLifecycle.State.READY);
            }

            @Override
            public void nativeFinalize() {
                Log.w("rime", "nativeFinalize: " );
                // 引擎即将销毁：此后一律不允许再碰 JNI（进程可能马上死，也防销毁途中被调用）。
                // 但只在「自己仍是最新一代」时才设 —— 若已经有更新的实例启动过，这个窗口
                // 会把新一代的引擎一起关掉（切走→切回的异步销毁顺序）。
                if (mGeneration == sGeneration.get()) {
                    enterEngineDownWindow(24L * 3600 * 1000);
                    engineLog("finalize gen=" + mGeneration + " (engine-down 24h)");
                } else {
                    engineLog("finalize gen=" + mGeneration + " (stale, gen now "
                            + sGeneration.get() + ", window untouched)");
                }
                exitRime();
            }
        });
    }

    /** 引擎生命周期落盘日志（vivo 会吞第三方 logcat，只能写文件）。超 200KB 自动清空。 */
    private static void engineLog(String msg) {
        try {
            java.io.File dir = LuaApplication.getInstance().getExternalFilesDir(null);
            if (dir == null) return;
            java.io.File f = new java.io.File(dir, "rime_engine.log");
            if (f.length() > 200 * 1024) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            w.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                    .format(new java.util.Date()) + " " + msg + "\n");
            w.close();
        } catch (Throwable ignored) {
        }
    }

    // Helper method to run code on the Rime dispatcher (Simulating withContext)
    private <T> T withRimeContext(Callable<T> block) {
        // 引擎正在维护/重建：不排队（排队的活会被一个几十秒的部署堵住，UI 直接卡死），
        // 直接放弃这次调用，等部署结束后 UI 自然会再刷新一次。
        if (!isEngineAvailable()) {
            return null;
        }
        try {
            return dispatcher.submit(() -> {
                // 二次检查：任务可能在「入队」到「轮到它执行」之间碰上部署开始
                // （2026-10-26 13:45 实测：部署任务跑完后，队列里先前排下的任务立刻执行，
                //   而此时 librime 的维护线程还在重写 userdb，LevelDb::Open 里空指针崩）
                if (!isEngineAvailable()) {
                    return null;
                }
                return block.call();
            });
        } catch (Exception e) {
            //Timber.e(e, "Rime context execution failed.");
            return null; // Handle error appropriately
        }
    }

    // --- RimeApi Implementation (Public Methods) ---

    @Override
    public boolean isEmpty() {
        return Boolean.TRUE.equals(withRimeContext(new Callable<Boolean>() {
            @Override
            public Boolean call() throws Exception {
                return getCurrentRimeSchema().equals(".default");
            }
        })); // 無方案
    }

    @Override
    public void deploy() {
        restartEngine(true);
    }

    public void restart() {
        restartEngine(false);
    }

    /** 返回是否成功进入工作队列，供部署对话框处理引擎未就绪的情况（对应上游 requestDeploy）。 */
    public boolean requestDeploy() {
        return restartEngine(true);
    }

    /**
     * 异步重建引擎（exitRime → startRime）。
     *
     * <p>⚠️ 必须异步：全量部署要几十秒，而 submit 的等待上限只有 2 秒。
     * 原来是 {@code withRimeContext{...}}，2 秒后调用方（UI 线程）就往下走了，
     * 部署却还在后台继续跑，于是 UI 每次布局都去直调 JNI，和部署撞车崩溃。
     *
     * <p>进度仍然由 librime 自己抛的 DeployMessage 通知（DeployDialog 一直在监听）。
     *
     * @return true 表示部署任务已成功投递到引擎队列。
     */
    private boolean restartEngine(final boolean fullCheck) {
        // 先只关 10 秒：正常情况下 librime 会立刻发 deploy start，收到后延长到 180 秒；
        // 万一它连消息都不发（start_maintenance 早退），最多也只卡 10 秒，不会让键盘永久失联。
        enterEngineDownWindow(10_000L);
        boolean posted = dispatcher.post(() -> {
            try {
                exitRime();
                // 注意：startRime() 返回时维护线程还在跑（start_maintenance 是异步的），
                // 所以不能在这里放开窗口，必须等 deploy 消息。
                startRime(fullCheck);
            } catch (Throwable e) {
                Log.w("rime", "restartEngine failed: " + e);
                exitEngineDownWindow();
            }
        });
        if (!posted) {
            Log.w("rime", "restartEngine skipped: dispatcher not running");
            exitEngineDownWindow();
        }
        return posted;
    }

    @Override
    public boolean syncUserData() {
        return withRimeContext(Rime::syncRimeUserData);
    }

    @Override
    public boolean processKey(int value, long modifiers, boolean isVirtual) {
        // ★ 2026-12-02 做1：代际在「投递时」递增（与异步路径一致），
        //   执行时若已有更新键投递，本键按过期丢弃其组成/候选刷新。
        final int gen = mInputGeneration.incrementAndGet();
        return Boolean.TRUE.equals(withRimeContext(() ->
                processKeyInner(value, (int) modifiers, isVirtual, gen)));
    }

    /**
     * ★ 2026-12-02 做1：异步投递一个按键到引擎，主线程不等待（fire-and-forget）。
     *
     * <p>用于字母/数字这类「引擎几乎必然消费」的组词键：投递后立即返回，
     * 引擎在后台线程处理，结果经 {@code emitResponse} 异步刷 UI。
     * 若投递前已有更新的按键，本任务的 composition/candidate/status 会被
     * {@link #emitResponse(int)} 的过期检查丢弃，只送 commit。
     *
     * <p>注意：调用方（{@code handleKey}）已乐观判定本键会被消费并返回 true，
     * 这里只负责把键送进引擎，不返回消费结果。
     */
    public void processKeyAsync(int value, int modifiers, boolean isVirtual) {
        final int gen = mInputGeneration.incrementAndGet();
        boolean posted = dispatcher.post(() -> {
            // 二次检查（与 withRimeContext 一致）：投递到执行之间可能撞上部署/销毁窗口，
            // 此时 JNI 不可安全调用，直接丢弃本键（部署中打字本就被暂停）。
            if (!isEngineAvailable()) {
                if (BuildConfig.DEBUG) {
                    Log.w("rime", "processKeyAsync: engine unavailable, key dropped gen=" + gen
                            + " key=" + Integer.toHexString(value));
                }
                return;
            }
            processKeyInner(value, modifiers, isVirtual, gen);
        });
        if (!posted && BuildConfig.DEBUG) {
            Log.w("rime", "processKeyAsync: dispatcher not running, key dropped gen=" + gen
                    + " key=" + Integer.toHexString(value));
        }
    }

    @Override
    public boolean processKey(int value) {
        return RimeApi.super.processKey(value);
    }

    @Override
    public boolean processKey(int value, long modifiers) {
        return RimeApi.super.processKey(value, modifiers);
    }

    @Override
    public boolean processKey(KeyValue value, KeyModifiers modifiers) {
        return RimeApi.super.processKey(value, modifiers);
    }

    @Override
    public boolean processKey(KeyValue value, KeyModifiers modifiers, boolean isVirtual) {
        final int gen = mInputGeneration.incrementAndGet();
        return Boolean.TRUE.equals(withRimeContext(() ->
                processKeyInner(value.getValue(), modifiers.toInt(), isVirtual, gen)));
    }

    @Override
    public boolean simulateKeySequence(String sequence) {
        boolean composing = isComposing();
        if(BuildConfig.DEBUG)Log.w("rime", "simulateKeySequence:old1 "+composing);
        return Boolean.TRUE.equals(withRimeContext(() -> {
            //Timber.d("simulateKeySequence: " + sequence);
            String old = compositionCached.getCommitTextPreview();
            if(BuildConfig.DEBUG)Log.w("rime", "simulateKeySequence:old2 "+old );
            boolean success = simulateRimeKeySequence(sequence);
            if (success) {
                RimeProto.Commit commit = getRimeCommit();
                String input = getRimeRawInput();
                if(BuildConfig.DEBUG)Log.w("rime", "simulateKeySequence:1 "+commit);
                if(BuildConfig.DEBUG)Log.w("rime", "simulateKeySequence:2 "+input );
                if (commit.getText() != null && !commit.getText().isEmpty()) {
                    emitResponse(commit);
                    if(BuildConfig.DEBUG)Log.w("rime", "simulateKeySequence:3 "+isComposing() );
                    if(composing&&!isComposing()&&commit.getText().equals(old))
                        emitResponse(new RimeProto.Commit(sequence));
                    return true;
                } else if(!input.isEmpty()){
                   if(BuildConfig.DEBUG)Log.w("rime", "simulateKeySequence:4 "+input);
                    emitResponse(commit);
                    return true;
                } else {
                    //if(!TextUtils.isEmpty(old)) {
                    //    emitResponse(new RimeProto.Commit(old));
                    //    clearRimeComposition();
                    //}
                    if(BuildConfig.DEBUG)Log.w("rime", "simulateKeySequence:5 "+sequence);
                    emitResponse(new RimeProto.Commit(sequence));
                    return false;
                }
            } else {
                return false;
            }
        }));//.also(result -> //Timber.d("simulateKeySequence " + (result ? "success" : "failed")));
    }

    @Override
    public boolean selectCandidate(int idx) {
        return Boolean.TRUE.equals(withRimeContext(() -> {
            boolean it = selectRimeCandidate(idx);
            if (it) Rime.this.emitResponse();
            return it;
        }));
    }

    @Override
    public boolean forgetCandidate(int idx) {
        return Boolean.TRUE.equals(withRimeContext(() -> {
            boolean it = forgetRimeCandidate(idx);
            if (it) Rime.this.emitResponse();
            return it;
        }));
    }

    @Override
    public boolean selectPagedCandidate(int idx) {
        return Boolean.TRUE.equals(withRimeContext(() -> {
            boolean it = selectRimeCandidateOnCurrentPage(idx);
            if (it) Rime.this.emitResponse();
            return it;
        }));
    }

    @Override
    public boolean deletedPagedCandidate(int idx) {
        return Boolean.TRUE.equals(withRimeContext(() -> {
            boolean it = deleteRimeCandidateOnCurrentPage(idx);
            if (it) Rime.this.emitResponse();
            return it;
        }));
    }

    @Override
    public boolean changeCandidatePage(boolean backward) {
        return Boolean.TRUE.equals(withRimeContext(() -> {
            boolean it = changeRimeCandidatePage(backward);
            if (it) Rime.this.emitResponse();
            return it;
        }));
    }

    @Override
    public void moveCursorPos(int position) {
         withRimeContext((Callable<String>) () -> {
             setRimeCaretPos(position);
             Rime.this.emitResponse();
             return null;
         });
    }

    @Override
    public SchemaItem[] availableSchemata() {
        return withRimeContext(Rime::getAvailableRimeSchemaList);
    }

    @Override
    public SchemaItem[] enabledSchemata() {
        return withRimeContext(Rime::getSelectedRimeSchemaList);
    }

    @Override
    public boolean setEnabledSchemata(String[] schemaIds) {
        return Boolean.TRUE.equals(withRimeContext(() -> selectRimeSchemas(schemaIds)));
    }

    @Override
    public SchemaItem[] selectedSchemata() {
        return withRimeContext(Rime::getRimeSchemaList);
    }

    @Override
    public String selectedSchemaId() {
        return withRimeContext(Rime::getCurrentRimeSchema);
    }

    @Override
    public boolean selectSchema(String schemaId) {
        return Boolean.TRUE.equals(withRimeContext(() -> selectRimeSchema(schemaId)));
    }

    @Override
    public RimeSchema currentSchema() {
        return withRimeContext(() -> new RimeSchema(getCurrentRimeSchema()));
    }

    @Override
    public boolean commitComposition() {
        return Boolean.TRUE.equals(withRimeContext(() -> {
            boolean it = commitRimeComposition();
            if (it) Rime.this.emitResponse();
            return it;
        }));
    }

    @Override
    public void clearComposition() {
        withRimeContext((Callable<String>) () -> {
            clearRimeComposition();
            Rime.this.emitResponse();
            return null;
        });
    }

    @Override
    public void setRuntimeOption(String option, boolean value) {
        withRimeContext((Callable<String>) () -> {
            setRimeOption(option, value);
            return null;
        });
    }

    public void toggleRuntimeOption(String option) {
        withRimeContext((Callable<String>) () -> {
            toggleOption(option);
            return null;
        });
    }

    @Override
    public boolean getRuntimeOption(String option) {
        return Boolean.TRUE.equals(withRimeContext(() -> getRimeOption(option)));
    }

    @Override
    public CandidateItem[] getCandidates(int startIndex, int limit) {
        return withRimeContext(() -> getRimeCandidates(startIndex, limit));
    }

    // --- Private Helper Methods ---

    @SuppressLint("StringFormatIn//Timber")
    public static void startRime(boolean fullCheck) {
        DataManager.sync();
        String sharedDataDir = DataManager.getSharedDataDir().getAbsolutePath();
        String userDataDir = DataManager.getUserDataDir().getAbsolutePath();
        //Timber.d(
        //        String.format(Locale.CHINA,
        //                "Starting rime with: sharedDataDir: %s userDataDir: %s fullCheck: %b",
        //                sharedDataDir,
        //                userDataDir,
        //                fullCheck
        //        )
        //);
        startupRime(sharedDataDir, userDataDir, BuildConfig.BUILD_VERSION_NAME, fullCheck);
    }

    /**
     * ★ 2026-10-20：最近一次**非空**的原始输入串（如 "d" / "dope"）。
     * <p>用途：提交时判断用户这次是打**简码**还是**全码**。提交键（空格/选重）处理完
     * 会把输入清空，所以只在非空时覆盖，提交瞬间读到的就是刚打完的那串键。
     * 由 {@code processKeyInner} 在 Rime 上下文锁内更新，主线程读它不抢锁。
     */
    private volatile String lastRawInput = "";

    public String getLastRawInput() {
        return lastRawInput;
    }

    private boolean processKeyInner(int value, int modifiers, boolean isVirtual, int gen) {
        //lastAsciiTipsText = getAsciiTipsText();
        boolean handled = processRimeKey(value, modifiers);
        String raw = getRimeRawInput();
        if (raw != null && !raw.isEmpty()) lastRawInput = raw;
        emitResponse(gen);
        if (!handled) {
            handleRimeMessage(
                    9, // RimeMessage.MessageType.Key,
                    new Object[]{value, modifiers, isVirtual}
            );
        }
        return handled;
    }

    private String getAsciiTipsText() {
        RimeProto.Status status = getRimeStatus();
        if (status.isAsciiMode()) {
            return "En";
        } else if (status.getSchemaName() != null &&
                !status.getSchemaName().startsWith(".")) {
            // Java equivalent of take(2)
            return status.getSchemaName();
            //return status.getSchemaName().length() >= 2 ? status.getSchemaName().substring(0, 2) : status.getSchemaName();
        } else {
            return "";
        }
    }

    public void emitResponse() {
        emitResponse(Rime.getRimeCommit());
    }

    /**
     * ★ 2026-12-02 做1：带代际的响应发射。{@code gen} 为投递该键时的代际，
     * 执行时若 {@code mInputGeneration} 已前进（更新的键已投递），本键即为过期键。
     *
     * <p>过期键的处理：commit 始终发送（提交是最终态，不可丢），
     * composition / candidate / status 刷新则丢弃 —— 后面更新的键会发来最新状态，
     * 避免「旧键的候选覆盖新键」的闪变。
     *
     * @param gen 投递代际；-1 表示不检查过期（非按键路径，如选字/模拟按键）。
     */
    public void emitResponse(int gen) {
        emitResponse(Rime.getRimeCommit(), gen);
    }

    private void emitResponse(RimeProto.Commit commit) {
        emitResponse(commit, -1);
    }

    private void emitResponse(RimeProto.Commit commit, int gen) {
        // 1) commit 永远送达（无论是否过期）
        handleRimeMessage(4, new Object[]{commit});

        // 2) 过期键：丢弃组成/候选/状态刷新，等更新键的任务发最新状态
        if (gen != -1 && gen != mInputGeneration.get()) {
            return;
        }

        RimeProto.Context context = getRimeContext();
        handleRimeMessage(5, new Object[]{context.getComposition()});

        //if (context.getComposition().getLength() <= 0 && !lastAsciiTipsText.equals(getAsciiTipsText())) {
        //    showAsciiSwitchTips();
        //}

        if (getRimeOption("paging_mode")) {
            handleRimeMessage(6, new Object[]{context.getMenu()});
        } else {
            CandidateItem[] candidates = getRimeCandidates(0, 1);
            handleRimeMessage(
                    8,
                    new Object[]{candidates.length, candidates}
            );
        }
        handleRimeMessage(7, new Object[]{getRimeStatus()});
    }

    public static void handleRimeMessage(int type, Object[] params) {
        // 1. 调用静态工厂方法创建消息
        RimeMessage<?> message = RimeMessage.nativeCreate(type, params);

        // 2. 日志记录 (//Timber 在 Java 中推荐使用占位符或字符串拼接)
        //Timber.d("Handling %s", message);

        // 3. 遍历并执行所有处理器
        // 假设 rimeMessageHandlers 是一个 List<Consumer<RimeMessage<?>>>
        // 或者类似的函数式接口集合
        for (Consumer<RimeMessage<?>> handler : rimeMessageHandlers) {
            handler.accept(message);
        }

        // 4. 发送到 Flow (MutableSharedFlow 的 tryEmit 在 Java 中可以直接调用)
        messageFlow_.tryEmit(message);
    }

    public void handleRimeMessage(RimeMessage<?> message) {
        if (message instanceof RimeMessage.SchemaMessage) {
            RimeMessage.SchemaMessage msg = (RimeMessage.SchemaMessage) message;
            this.statusCached = getRimeStatus();
            isComposing=statusCached.isComposing();
            isAsciiMode =statusCached.isAsciiMode();
            this.schemaCached = new RimeSchema(msg.getData().getId());
         } else if (message instanceof RimeMessage.OptionMessage) {
            RimeMessage.OptionMessage msg = (RimeMessage.OptionMessage) message;
            RimeProto.Status status = getRimeStatus();
            isComposing=status.isComposing();
            this.statusCached = status;
            updateSchemaCached(status);

            if ("ascii_mode".equals(msg.getData().getOption())) {
                isAsciiMode =status.isAsciiMode();
                showAsciiSwitchTips();
            }

        } else if (message instanceof RimeMessage.DeployMessage) {
            RimeMessage.DeployMessage msg = (RimeMessage.DeployMessage) message;
            // 部署开始/结束的消息。start ⇒ 维护线程确实起来了，把窗口延长到足够跑完全量部署；
            // success/failure ⇒ 一个批次结束，安静 1.5s 后才真正放开（可能还有后续批次）。
            if (msg.getData() == RimeMessage.DeployMessage.State.Start) {
                cancelEngineRelease();
                enterEngineDownWindow(180_000L);
            } else {
                scheduleEngineRelease(1500);
                // 部署会重建 session，small_mode / float_mode 这类运行时 option 回到默认 false
                com.osfans.trime.Config.resetCachedOptions();
            }
            Context context = LuaApplication.getInstance();
            NotificationManager notificationManager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            int notificationId = 1001; // 固定 ID 以便更新同一条通知
            long startTime = SystemClock.elapsedRealtime(); // 记录起始点

            if (msg.getData() == RimeMessage.DeployMessage.State.Start) {
                OpenCCDictManager.buildOpenCCDict();

                // 发送通知，并实时显示耗时
                Notification notification = new NotificationCompat.Builder(context, "rime_deploy_channel")
                        .setContentTitle("正在部署")
                        .setContentText("请稍候...")
                        .setSmallIcon(R.drawable.icon) // 替换为你的图标
                        .setOngoing(true) // 设置为正在进行，防止被划掉
                        .setUsesChronometer(true) // 核心：开启计时器
                        .setWhen(System.currentTimeMillis())
                        .build();
                notificationManager.notify(notificationId, notification);

            } else if (msg.getData() == RimeMessage.DeployMessage.State.Success) {
                // 计算总耗时（秒）
                long duration = (SystemClock.elapsedRealtime() - startTime) / 1000;

                // 显示完成通知，并显示总耗时
                Notification notification = new NotificationCompat.Builder(context, "rime_deploy_channel")
                        .setContentTitle("部署成功")
                        .setContentText("部署已完成，总耗时：" + duration + "秒")
                        .setSmallIcon(R.drawable.icon) // 替换为你的图标
                        .setOngoing(false) // 允许划掉
                        .setUsesChronometer(false) // 停止计时
                        .setTimeoutAfter(duration<5?1000:30000)
                        .build();
                notificationManager.notify(notificationId, notification);
            } else if (msg.getData() == RimeMessage.DeployMessage.State.Failure) {
                long duration = (SystemClock.elapsedRealtime() - startTime) / 1000;

                // 显示失败通知，并显示总耗时
                Notification notification = new NotificationCompat.Builder(context, "rime_deploy_channel")
                        .setContentTitle("部署失败")
                        .setContentText("部署过程中出现错误，已停止。耗时：" + duration + "秒")
                        .setSmallIcon(R.drawable.icon) // 替换为你的图标
                        .setOngoing(false)
                        .build();
                notificationManager.notify(notificationId, notification);
            }

        } else if (message instanceof RimeMessage.CompositionMessage) {
            RimeProto.Context.Composition data = ((RimeMessage.CompositionMessage) message).getData();
            isComposing=statusCached.isComposing();
            this.compositionCached = data;
         } else if (message instanceof RimeMessage.CandidateMenuMessage) {
            RimeProto.Context.Menu menu = ((RimeMessage.CandidateMenuMessage) message).getData();
            paging = menu.getPageNumber() != 0;
            hasMenu = menu.getCandidates() != null && menu.getCandidates().length!=0;

        } else if (message instanceof RimeMessage.CandidateListMessage) {
            RimeMessage.CandidateListMessage.Data list = ((RimeMessage.CandidateListMessage) message).getData();
            hasMenu = list.getCandidates() != null && list.getCandidates().length!=0;

        } else if (message instanceof RimeMessage.StatusMessage) {
            RimeProto.Status status = ((RimeMessage.StatusMessage) message).getData();
            this.statusCached = status;
            isComposing=statusCached.isComposing();
            isAsciiMode =statusCached.isAsciiMode();
            updateSchemaCached(status);
        }
    }

    private void updateSchemaCached(RimeProto.Status status) {
        try {
            String schemaId = status.getSchemaId();
            String schemaName = status.getSchemaName();
            // Engine response update won't send SchemaMessage, but usually update RimeStatus
            if (schemaCached==null||!schemaId.equals(schemaCached.getSchemaId())) {
                schemaCached = new RimeSchema(schemaId);
                // notify downstream consumers that schema has changed
                RimeMessage.SchemaMessage message = new RimeMessage.SchemaMessage(
                        new SchemaItem(schemaId, schemaName)
                );
                messageFlow_.tryEmit(message);
            }
        }catch (Exception e){
            e.printStackTrace();
        }

    }

    private void showAsciiSwitchTips() {
        //Function.printStackTrace("showAsciiSwitchTips");
        if (!getShowAsciiSwitchTips()) return;
        String tipsText = getAsciiTipsText();
        if (tipsText.isEmpty()) return;

        RimeProto.Context.Composition tips = new RimeProto.Context.Composition(tipsText);
        handleRimeMessage(5, new Object[]{tips});

        // Cancel previous job if running
        ScheduledFuture<?> prevJob = asciiSwitchTipsJob.getAndSet(null);
        if (prevJob != null) {
            prevJob.cancel(true);
        }

        // Schedule the new job (1000L delay)
        Runnable job = () -> {
            RimeProto.Context ctx = getRimeContext();
            handleRimeMessage(5, new Object[]{ctx.getComposition()});
        };
        asciiSwitchTipsJob.set(scheduler.schedule(job, 1000L, TimeUnit.MILLISECONDS));
    }
    // 1. 在类中定义一个成员变量来保存监听器
    private final Rime.Consumer<RimeMessage<?>> mMessageHandler = this::handleRimeMessage;

    public void startup() {
        if (lifecycleImpl.getCurrentState() != RimeLifecycle.State.STOPPED) {
            //Timber.w("Skip starting rime: not at stopped state!");
            return;
        }
        if (appContext.isStorageAvailable()) {
            // ★ 2026-11-27 自愈：进程重建（如切换 IME 回中文2）时先清理损坏的用户词库。
            //   librime 打开损坏的 *.userdb 会在 LevelDb::Open → Fetch 里空指针 SIGSEGV
            //   （进程被杀/异常退出会让 leveldb 未正常关闭，lost/ 积累损坏数据），
            //   导致键盘无法唤起、必须进设置跑一次才恢复。见 repairCorruptedUserdb()。
            repairCorruptedUserdb();
            registerRimeMessageHandler(mMessageHandler);
            lifecycleImpl.emitState(RimeLifecycle.State.STARTING);
            dispatcher.start();
        }
    }

    /**
     * ★ 2026-11-27 自愈：启动前检测并隔离损坏的用户词库（leveldb）。
     *
     * <p>根因：vivo 后台限制杀掉 IME 进程 / 进程异常退出时，librime 的 *.userdb（leveldb）
     * 来不及正常关闭，反复累积损坏（lost/ 目录里出现隔离的 log + MANIFEST）。
     * 下次进程重建（从同文等 IME 切回中文2 会重建进程）打开损坏库，
     * {@code UserDictionary::Load → LevelDb::Open → MetaFetch → Fetch} 空指针 SIGSEGV，
     * 进程直接死亡 ⇒ 键盘无法唤起（用户只能"进设置跑一次"触发重建才恢复）。
     *
     * <p>检测条件：{@code *.userdb/lost/} 有隔离数据，或 {@code LOG} 含 corruption。
     * 命中就把整个库改名 {@code <name>.corrupt.bak}（保留现场），librime 启动时自动重建空库
     * （词频从零积累，但彻底避免启动崩溃）。
     */
    private void repairCorruptedUserdb() {
        try {
            File userDir = new File(Config.getUserDataDir());
            File[] dirs = userDir.listFiles();
            if (dirs == null) return;
            for (File d : dirs) {
                if (!d.isDirectory() || !d.getName().endsWith(".userdb")) continue;
                boolean corrupt = false;
                File lost = new File(d, "lost");
                if (lost.isDirectory()) {
                    String[] ls = lost.list();
                    if (ls != null && ls.length > 0) corrupt = true;
                }
                if (!corrupt) {
                    File log = new File(d, "LOG");
                    if (log.isFile() && log.length() > 0) {
                        byte[] buf = new byte[(int) Math.min(log.length(), 64 * 1024)];
                        int n;
                        try (FileInputStream in = new FileInputStream(log)) {
                            n = in.read(buf);
                        }
                        if (n > 0) {
                            String s = new String(buf, 0, n, "UTF-8");
                            if (s.contains("Corruption") || s.contains("corruption")) corrupt = true;
                        }
                    }
                }
                if (corrupt) {
                    File bak = new File(d.getParent(), d.getName() + ".corrupt.bak");
                    if (bak.exists()) deleteRecursive(bak);
                    if (d.renameTo(bak)) {
                        engineLog("corrupted userdb quarantined -> " + bak.getName());
                    }
                }
            }
        } catch (Throwable t) {
            engineLog("repairCorruptedUserdb error: " + t);
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursive(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    public void finalize() {
        if (lifecycleImpl.getCurrentState() != RimeLifecycle.State.READY) {
            //Timber.w("Skip stopping rime: not at ready state!");
            // ★ 2026-11-01：状态不是 READY 也要摘掉监听。旧服务的 handler 若残留在
            //   static 的 rimeMessageHandlers 里，新实例的每条消息都会被它再处理一遍，
            //   而它持有的 mRootInputView 早已随服务销毁 —— 轻则重复刷新，重则 NPE。
            unregisterRimeMessageHandler(mMessageHandler);
            return;
        }
        lifecycleImpl.emitState(RimeLifecycle.State.STOPPING);
        //Timber.i("Rime finalize()");
        List<Runnable> pendingJobs = dispatcher.stop();
        if (!pendingJobs.isEmpty()) {
            //Timber.w(pendingJobs.size() + " job(s) didn't get a chance to run!");
        }
        lifecycleImpl.emitState(RimeLifecycle.State.STOPPED);
        unregisterRimeMessageHandler(mMessageHandler);
        scheduler.shutdownNow();
    }


    // --- Companion Object / Static JNI Methods ---

    static {
        System.loadLibrary("rime_jni");
    }

    private static final List<Consumer<RimeMessage<?>>> rimeMessageHandlers = new ArrayList<>();

    // init
    public static native void startupRime(
            String sharedDir,
            String userDir,
            String versionName,
            boolean fullCheck
    );

    public static native void exitRime();

    public static native boolean deployRimeSchemaFile(String schemaFile);

    public static native boolean deployRimeConfigFile(
            String fileName,
            String versionKey
    );

    public static native boolean syncRimeUserData();

    // input
    public static native boolean processRimeKey(
            int keycode,
            int mask
    );

    public static native boolean commitRimeComposition();

    public static native void clearRimeComposition();

    // output
    public static native RimeProto.Commit getRimeCommit();

    public static native RimeProto.Context getRimeContext();

    public static native RimeProto.Status getRimeStatus();

    // runtime options
    public static native void setRimeOption(
            String option,
            boolean value
    );

    public static native boolean getRimeOption(String option);

    public static native SchemaItem[] getRimeSchemaList();

    public static native String getCurrentRimeSchema();

    public static native boolean selectRimeSchema(String schemaId);

    // testing
    public static native boolean simulateRimeKeySequence(String keySequence);

    public static native String getRimeRawInput();

    public static native int getRimeCaretPos();

    public static native void setRimeCaretPos(int caretPos);

    public static native boolean selectRimeCandidateOnCurrentPage(int index);

    public static native boolean deleteRimeCandidateOnCurrentPage(int index);

    public static native boolean selectRimeCandidate(int index);

    public static native boolean forgetRimeCandidate(int index);

    public static native boolean changeRimeCandidatePage(boolean backward);

    public static native boolean highlightRimeCandidate(int index);

    public static native int getHighlightRimeCandidate();

    public static native SchemaItem[] getAvailableRimeSchemaList();

    public static native SchemaItem[] getSelectedRimeSchemaList();

    public static native boolean selectRimeSchemas(String[] schemaIds);

    public static native CandidateItem[] getRimeCandidates(
            int startIndex,
            int limit
    );

    public String getComposingText() {
        RimeProto.Context.Composition cc = getCompositionCached();
        if(cc!=null)
           return cc.getCommitTextPreview();
        return "";
    }


    @FunctionalInterface
    public interface Consumer<T> {

        /**
         * Performs this operation on the given argument.
         *
         * @param t the input argument
         */
        void accept(T t);

        /**
         * Returns a composed {@code Consumer} that performs, in sequence, this
         * operation followed by the {@code after} operation. If performing either
         * operation throws an exception, it is relayed to the caller of the
         * composed operation.  If performing this operation throws an exception,
         * the {@code after} operation will not be performed.
         *
         * @param after the operation to perform after this operation
         * @return a composed {@code Consumer} that performs in sequence this
         * operation followed by the {@code after} operation
         * @throws NullPointerException if {@code after} is null
         */
        default Consumer<T> andThen(Consumer<? super T> after) {
            Objects.requireNonNull(after);
            return (T t) -> {
                accept(t);
                after.accept(t);
            };
        }
    }

    public static void registerRimeMessageHandler(Consumer<RimeMessage<?>> handler) {
        if (rimeMessageHandlers.contains(handler)) return;
        rimeMessageHandlers.add(handler);
    }

    public static void unregisterRimeMessageHandler(Consumer<RimeMessage<?>> handler) {
         rimeMessageHandlers.remove(handler);
    }

    public static void unregisterAllRimeMessageHandlers() {
        rimeMessageHandlers.clear();
    }
}
