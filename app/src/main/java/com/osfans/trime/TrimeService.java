/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime;

import static com.osfans.trime.core.RimeKeyMap.RimeKey_VoidSymbol;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ClipDescription;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.input.InputManager;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Html;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.CursorAnchorInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityViewCommand;

import com.androlua.LuaActivity;
import com.androlua.LuaDialog;
import com.androlua.LuaUtil;
import com.osfans.trime.candidate.CandidateView;
import com.osfans.trime.candidate.CandidatesManager;
import com.osfans.trime.core.CandidateItem;
import com.osfans.trime.core.Rime;
import com.osfans.trime.core.RimeMessage;
import com.osfans.trime.core.RimeProto;
import com.osfans.trime.dialog.KeyboardDialog;
import com.osfans.trime.dialog.OptionsDialog;
import com.osfans.trime.dialog.SchemaGroupDialog;
import com.osfans.trime.dialog.StyleDialog;
import com.osfans.trime.dialog.SwitchBoard;
import com.osfans.trime.dialog.ThemeDialog;
import com.osfans.trime.enums.InlineModeType;
import com.osfans.trime.enums.WindowsPositionType;
import com.osfans.trime.keyboard.FloatKeyboard;
import com.osfans.trime.keyboard.ModifierState;
import com.osfans.trime.KeyboardPrefs;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.theme.ThemeSchedule;
import com.osfans.trime.util.Function;
import com.osfans.trime.util.HttpUtil;
import com.osfans.trime.util.SpeechLog;
import com.osfans.trime.util.Cloud;
import com.osfans.trime.cloud.CloudInputController;
import com.osfans.trime.cloud.CloudInputSnapshot;
import com.osfans.trime.cloud.CloudCandidateFilter;
import com.osfans.trime.cloud.AiCloudInput;
import com.osfans.trime.cloud.AiCloudRequest;

import org.luaj.Globals;
import org.luaj.LuaTable;
import org.luaj.LuaValue;
import org.luaj.lib.ResourceFinder;
import org.luaj.lib.jse.JsePlatform;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class TrimeService extends InputMethodService {
    // 1. 常量与静态变量
    private static final String TAG = "TrimeService";
    private static TrimeService sInstance;


    // 成员变量 - 逻辑处理与状态
    private Rime mRime;
    private final Handler mHandler = new Handler();
    private final java.util.concurrent.ExecutorService mKeyboardSettings = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final Rime.Consumer<RimeMessage<?>> mMessageHandler = this::handleRimeMessage;
    private AlertDialog mOptionsDialog;
    private CharSequence lastCommittedText;
    private InlineModeType inlinePreedit = InlineModeType.INLINE_NONE;

    // ★ 2026-11-21 打字统计 · 实际击键码长：
    //   mCodeKeys 是「上一次上屏以来敲了几个编码键（字母）」，上屏时取走并清零。
    //   为什么不读 Rime.getLastRawInput()：自动上屏发生在**按键处理的那一瞬间**，
    //   处理完码串已经被清空，那个缓存还停在上一次的值 ⇒ 每字少算一个键
    //   （三码字会被算成 2 码）。自己数按键没有这个时序问题。
    //   mPendingSelectCost 是 selectCandidate() 留下的选字消耗，由紧接着的 commitText 取走。
    private int mCodeKeys = 0;
    private int mPendingSelectCost = 0;
    /**
     * ★ 2026-11-21：这次上屏是不是「首选」（第一个候选）。
     *
     * <p>默认 true —— 空格上屏、自动上屏（码表唯一）本来就都是首选。
     * 两种情况会翻成 false：
     * <ul>
     *   <li>点候选栏里第 2 个及以后的候选（{@link #selectCandidate(int)} 知道 index）</li>
     *   <li>组合中按下 2~9 / 0 选重（Rime 默认数字键 = 第 n 个候选）</li>
     * </ul>
     * 上屏时取走并复位。之所以在「上屏那一刻」判定而不是在按键时累加：
     * 按数字和候选真的上屏之间可能隔着无效按键，按键侧计数会和上屏次数对不上。
     */
    private boolean mPendingSelectFirst = true;
    /**
     * ★ 2026-11-21：上一次候选列表的文本（按显示顺序）。
     *
     * <p>上屏那一刻拿这次上屏的文本在这份列表里反查位置：第 0 个 = 首选，
     * 第 1 个往后 = 非首选。这样**不用去猜用户用什么键选重** ——
     * 空格、数字 1~9、分号、斜杠、逗号、句号，最终都等价于「从候选列表里挑了第几个」。
     *
     * <p>为什么这个时机是对的：{@code Rime.emitResponse()} 先发 Commit 消息（type 4）、
     * 再发 Composition、最后才发候选列表（type 8）。所以处理提交时，这份缓存里还是
     * 用户刚挑的那一页；等候选列表消息到达才被换成新的。
     */
    private String[] mLastCandidates = new String[0];

    // ★ 2026-12-23：删除键「右滑恢复 / 左滑再删」历史。
    //   每次删除键真正删掉已上屏文字时，记下被删的那一个字符（含 emoji 代理对 / 选区文本）；
    //   在删除键上横向滑动时逐字恢复或再删除。其它按键（打字/候选/移动光标/换输入框）会清空，
    //   避免在错误位置把旧字符插回去。
    private static final int DELETE_HISTORY_MAX = 120;
    private final ArrayList<String> mDeleteHistory = new ArrayList<>();
    /** 历史尾部已恢复的条数：0=全删着；k=最后 k 条已插回输入框。 */
    private int mDeleteHistoryRestored = 0;

    // ★ 2026-10-17：打字速度统计（算法移植自中文1 trime_pro 的 Trime.getSpeed）
    //   只有「距上次上屏 <5 秒、且本次上屏 <6 字」的连续输入才计入，隔 30 秒重新起算；
    //   至少上屏 4 次、累计 ≥32 字才认为数据可信（否则刚开始打字会显示一个离谱的高值）。
    //   显示位置见 ToolbarView#setSpeed（挂在工具栏收起键 ▽ 上，零宽度成本）。
    private long mSpeedLastTime = 0;
    private long mSpeedTimeSum = 0;
    private long mSpeedCharSum = 0;
    private long mSpeedTotalChars = 0;
    private long mSpeedCommitCount = 0;

    // 成员变量 - 标志位
    private boolean mShowExtractedCandidatesView = false;
    private boolean keyUpNeeded;
    private boolean enterAsLineBreak;
    private String mActionLabel;
    private boolean mTempAsciiMode;
    // ★ 2026-10-27：当前输入框是不是「验证码框」——决定要不要挂短信监听、要不要提示。
    private boolean mIsCodeField;
    /** 上一次弹过的验证码，用于两条通道去重（读库 + 通知监听）。 */
    private String mLastShownCode = "";
    // 这里刻意不用方法引用 `this::onSmsCode`：R8 处理包级可见方法的方法引用时会生成
    // LambdaMetafactory.altMetafactory 调用，而本机 R8 在 JDK 21 上找不到该方法，
    // 直接 `NoSuchMethodError` 把 release 打挂。匿名内部类没有这个问题。
    private final SmsCodeReader.Listener mSmsListener = new SmsCodeReader.Listener() {
        @Override
        public void onCode(SmsCodeReader.Sms sms) {
            onSmsCode(sms);
        }
    };
    private boolean canCompose;
    private boolean reset_ascii_mode;
    private boolean mAsciiMode;
    private View mCustomView;
    private List<String> mClipboard;
    /**
     * ★ 2026-10-22 图片剪贴板历史（只存文件名，路径由 {@link #getClipboardImages()} 拼）。
     *
     * <p>和 {@link #mClipboard}（纯文本 List&lt;String&gt;）分开存——内置面板和 Lua 面板的
     * 文字历史都是 List&lt;String&gt;，塞不进图片；图片单独一份，用户主题的 Lua 剪贴板
     * 面板（scripts/clip.lua）读它来画缩略图区。
     */
    private ArrayList<String> mClipboardImages;
    /** 图片历史条数上限（超出淘汰最老的，并删掉对应文件）。 */
    private static final int IMAGE_HISTORY_MAX = 20;

    private ClipboardManager manager;
    private ClipboardManager.OnPrimaryClipChangedListener mOnPrimaryClipChangedListener;
    private int mClipboardSize = 300;
    private ArrayList<String> mPhrase;
    private RootInputView mRootInputView;

    // ===== ★ 2026-12-01：实体键盘（外接键盘）输入支持，从上游 1cd15d3 精简移植 =====
    // 两个系统容器共用同一个 RootInputView：软键盘容器 + 候选栏容器，任何时刻只有一个挂载它。
    private FrameLayout mSoftInputHost;
    private FrameLayout mHardwareCandidatesHost;
    private volatile boolean mHardwareInput;
    private volatile boolean mInputSessionActive;
    /** 服务已销毁：所有回调统一靠这个短路，避免销毁后触碰已释放的视图。 */
    private volatile boolean mDestroyed;
    private boolean mHardwareCandidatesShown;
    private boolean mHardwareBarDismissed;
    private boolean mSoftWindowActive;
    /** 首页设置：连接实体键盘时是否仍显示虚拟键盘（默认 false）。 */
    static final String PREF_HARDWARE_SOFT_KEYBOARD = "hardware_show_soft_keyboard";
    private int mObservedKeyboardId = -1;
    private boolean mPhysicalKeyboardKnown;
    private boolean mPhysicalKeyboardPresent;
    private InputManager mInputManager;
    private final InputManager.InputDeviceListener mKeyboardDevices = new InputManager.InputDeviceListener() {
        @Override public void onInputDeviceAdded(int id) { onKeyboardDevicesChanged(); }
        @Override public void onInputDeviceChanged(int id) { onKeyboardDevicesChanged(); }
        @Override public void onInputDeviceRemoved(int id) {
            if (mObservedKeyboardId == id) mObservedKeyboardId = -1;
            onKeyboardDevicesChanged();
        }
    };
    private final Runnable mHardwareCandidatesRunnable = this::refreshHardwareCandidates;
    // 实体按键的释放事件独立于虚拟按键的 keyUpNeeded，避免混用时相互覆盖。
    private final HashMap<Long, Integer> mHardwareReleaseKeys = new HashMap<>();
    private final HashSet<Long> mConsumedHardwareKeys = new HashSet<>();

    /** ★ 2026-10-12：⊞「方案开关板」单例（挂在键盘区域原地展开，非对话框）。 */
    private SwitchBoard mSwitchBoard;
    private int orientation;
    private int uiMode;
    private Configuration mLastConfiguration;
    private String mLastInputClass;
    private Globals globals;
    private Cloud mCloudClient;
    private CloudInputController mCloudInput;
    private CloudInputSnapshot mCloudSnapshot;
    private AiCloudInput mAiCloudClient;
    private CloudInputController mAiCloudInput;
    private CloudInputSnapshot mAiCloudSnapshot;
    private String mAiCloudBackend = "";
    private List<String> mAiCloudWords = java.util.Collections.emptyList();
    private final Runnable mRefreshCloud = this::refreshCloudInput;
    private Speech mSpeech;
    private boolean mShowComposingText;
    private int mCurrSelEnd;
    private int mCurrSelStart;
    private int previousIdx;
    private int nextIdx;
    private RectF mPopupRectF=new RectF();

    // 3. 静态访问器与生命周期
    public static TrimeService getInstance() {
        return sInstance;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        CandidatesManager.initStroke(this);
        sInstance = this;
        // ★ 2026-10-29：兜底还原「语音静音媒体音量」的残留。
        //   语音时会把 STREAM_MUSIC 调到 0，正常收尾会还原；但进程被系统杀掉
        //   （vivo 很常见）就来不及 ⇒ 用户会以为手机没声音了。这里每次启动查一次。
        com.osfans.trime.speech.DoubaoRecognizer.restoreStaleMediaVolume(this);
        // ★★ 2026-10-28 本地定制：按时间自动换主题/配色（见 ThemeSchedule）。
        //   必须在 ThemeManager.setTheme() **之前** 把「现在该用哪套」写进偏好，
        //   否则主题会先按上次的配色加载，然后才被换掉 —— 肉眼可见闪一下。
        ThemeSchedule.applyPrefsOnly();
        mLastConfiguration=new Configuration(getResources().getConfiguration());
        orientation=mLastConfiguration.orientation;uiMode=mLastConfiguration.uiMode;
        ThemeManager.setTheme(Config.getTheme());
        scheduleThemeSwitch();
        mRootInputView = new RootInputView(this);
        // ★ 2026-12-01 实体键盘：监听外接键盘插拔，切换软/硬输入模式。
        mInputManager = (InputManager) getSystemService(INPUT_SERVICE);
        if (mInputManager != null) mInputManager.registerInputDeviceListener(mKeyboardDevices, mHandler);
        // ★★ 2026-10-22：InputView 在 RootInputView 构造里就把键盘载进来了（那时
        //   getRootInputView() 还是 null，InputView.syncRootKeyboardHeight() 会跳过），
        //   所以这里补一次：让「键盘文件自己声明的总高」（如 26 键 200dp）在首次显示就生效。
        mRootInputView.applyKeyboardHeight();
        LuaUtil.rmDir(new File(Config.getDataDir()), "LOCK");
        mRime = new Rime(new Runnable() {
            @Override
            public void run() {
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        // String soft_cursor_key = "soft_cursor";
                        // Rime.setRimeOption(soft_cursor_key, true); //軟光標
                        // mRootInputView.setSchema(Rime.getCurrentRimeSchema());
                        String id = Function.getPref(TrimeService.this).getString("select_schema_id", "");
                        if (!TextUtils.isEmpty(id))
                            Rime.selectRimeSchema(id);
                    }
                });
            }
        });
        mRime.startup();
        Rime.registerRimeMessageHandler(mMessageHandler);
        mCloudClient = new Cloud();
        CloudInputController.Scheduler cloudScheduler = new CloudInputController.Scheduler() {
            @Override public CloudInputController.Cancel later(Runnable work, long delay) {
                mHandler.postDelayed(work, delay); return () -> mHandler.removeCallbacks(work);
            }
            @Override public long now() { return SystemClock.elapsedRealtime(); }
        };
        mCloudInput = new CloudInputController(cloudScheduler, mCloudClient::request, this::displayCloudCandidates);
        mAiCloudClient = new AiCloudInput();
        mAiCloudInput = new CloudInputController(cloudScheduler, mAiCloudClient::request, this::displayAiCloudCandidates,
                text -> text == null ? "" : text, 800);
        registerClipEvents();
        // ★★ 2026-10-22 剪贴板同步（SyncClipboard 协议，见 ClipSyncManager）。
        //   只在键盘显示期间轮询：onWindowShown 起、onWindowHidden 停（省电，
        //   也避开 Android 12+ 后台启动限制）。息屏无感同步属第二期。
        ClipSyncManager.init(this);
        // ★★ 2026-10-27：短信验证码监听健康自检。之前电池白名单申请被写成「进验证码框且监听未连」才触发，
        // 而监听刚装完是连着的，导致白名单提示从未弹出，vivo 几分钟内就把监听杀了。
        // 改为 IME 一启动就检查：授权了就申请电池白名单 + 未连上就后台重绑。
        ensureSmsListenerHealth();
        // ★★ 2026-10-10 本地定制：IME 启动后提前预建符号面板，塞进 InputView.mSymbolsViewCache，
        //   让首次用户打开「更多/☻」时直接 cache-hit，避免 Lua 解析 + TabLayout 构建 + 99 表情键
        //   RecyclerView 首屏测量的冷启动卡顿（同文用 ResidentWindow 隐式做到，中文2 靠显式预建）。
        //   必须 post 到主线程：SymbolsKeyboardView 构造会读 ThemeManager + 访问 View 树。
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                try { mRootInputView.getInputView().prewarmSymbolsView(); }
                catch (Exception e) { android.util.Log.w(TAG, "prewarmSymbolsView: " + e); }
            }
        });
        //String id = Function.getPref(this).getString("select_schema_id", "");
        //if(!TextUtils.isEmpty(id))
        //    mRootInputView.setSchema(id);

        ViewCompat.addAccessibilityAction(mRootInputView, "nextCandidate", new AccessibilityViewCommand() {
            @Override
            public boolean perform(@NonNull View view, @Nullable CommandArguments arguments) {
                if (!isComposing())
                    return false;
                mRootInputView.nextCandidate();
                return true;
            }
        });
        ViewCompat.addAccessibilityAction(mRootInputView, "prevCandidate", new AccessibilityViewCommand() {
            @Override
            public boolean perform(@NonNull View view, @Nullable CommandArguments arguments) {
                if (!isComposing())
                    return false;
                mRootInputView.prevCandidate();
                return true;
            }
        });
        ViewCompat.addAccessibilityAction(mRootInputView, "selectCandidate", new AccessibilityViewCommand() {
            @Override
            public boolean perform(@NonNull View view, @Nullable CommandArguments arguments) {
                if (!isComposing())
                    return false;
                selectCandidate(Rime.getHighlightRimeCandidate());
                return true;
            }
        });
        ViewCompat.addAccessibilityAction(mRootInputView, "delete", new AccessibilityViewCommand() {
            @Override
            public boolean perform(@NonNull View view, @Nullable CommandArguments arguments) {
                if (!isComposing())
                    return false;
                onKey(KeyEvent.KEYCODE_DEL, 0);
                return true;
            }
        });
    }

    @Override
    public void onDestroy() {
        // ★ 2026-11-02：打字统计的合并写盘可能还挂着，销毁前兜底落盘，防丢最后几字
        TypingStats.flushIfLoaded();
        // ★ 2026-12-15：剪贴板落盘已改为合并异步，销毁前同步写完，防丢最后一次复制。
        // 先阻止新回调，再清理两套 Handler；已取出的回调也会检查实例归属。
        mDestroyed = true;
        if (mCloudInput != null) mCloudInput.dispose();
        if (mCloudClient != null) mCloudClient.close();
        if (mAiCloudInput != null) mAiCloudInput.dispose();
        if (mAiCloudClient != null) mAiCloudClient.close();
        if (mInputManager != null) mInputManager.unregisterInputDeviceListener(mKeyboardDevices);
        Rime.unregisterRimeMessageHandler(mMessageHandler);
        if (mRootInputView != null) mRootInputView.dispose();
        mHandler.removeCallbacksAndMessages(null);
        mKeyboardSettings.shutdownNow();
        unregisterClipEvents();
        if (sInstance == this) sInstance = null;
        try {
            ClipboardStore.get(this).flushSync();
        } catch (Throwable ignored) {
        }
        // ★ 2026-12-01 实体键盘：注销设备监听，避免销毁后回调到失效的 Service。
        if (mInputManager != null) mInputManager.unregisterInputDeviceListener(mKeyboardDevices);
        unregisterClipEvents();
        ClipSyncManager.destroy();
        mHandler.removeCallbacksAndMessages(null);
        sInstance = null;
        // ★ 键盘视图缓存现在是静态的（切配色复用），Service 销毁时一并释放，
        //   否则静态 Map 会一直拖住这些 View 和它们的 Context。
        InputView.clearCache();
        Rime.unregisterRimeMessageHandler(mMessageHandler);
        mRime.finalize();
        ThemeManager.callFunction("onDestroy");
        super.onDestroy();
    }

    @Override
    public void onWindowShown() {
        super.onWindowShown();
        android.util.Log.w("Trime", "onWindowShown: kbShown="
                + (mRootInputView == null ? false : mRootInputView.isShown()));
        if (!isActive()) return;
        syncSoftInputHost();
        // ★ 2026-12-01 实体键盘：只有确认处于"纯候选模式"（软键盘被抑制且候选栏已显示）
        //   才跳过软键盘那套；否则一律走原有软键盘流程，避免误判导致虚拟键盘弹不出来。
        // ★ 2026-12-02：不再依赖 mHardwareCandidatesShown（它是"意图标志"，可能因为
        //   在候选视图创建前就被置 true 而永远为 true，导致容器一直 GONE）。抑制软键盘时
        //   一律挂到候选容器并强制可见，然后重新调度一次候选刷新。
        if (suppressSoftKeyboard()) {
            mRootInputView.updateNavigationBar(false);
            if (mSoftInputHost != null) {
                if (mSoftInputHost.getVisibility() != View.VISIBLE) {
                    mSoftInputHost.setVisibility(View.VISIBLE);
                }
                attachInputRoot(mSoftInputHost, true);
            }
            makeWindowTransparent();
            mHardwareCandidatesShown = false;
            scheduleHardwareCandidates();
            return;
        }
        showSoftInputRoot();
        mSoftWindowActive = true;
        panelLog("onWindowShown tag=" + getCustomViewTag());
        showToolbarView(true);
        // ★★ 2026-11-07 修复「编辑盘按方向键就退出 + 底部残留两块色块」：
        //   旧逻辑在这里无条件 showCustomView(null)（另外 showClipboardView/showSymbolsView/
        //   showExtractedCandidatesView 内部也各调一次），本意是「键盘重新弹出时清掉旧面板」。
        //   但微信在输入框里按 ↑ 会重排输入区、重新走一遍 onWindowShown —— 于是编辑盘被当场踢掉；
        //   而窗口高度是按「面板还在」时算的，收缩不同步，底部就留下面板两条边（两个色块）。
        //   改成：**当前挂着自定义面板时，完全跳过这组清理**。面板只由「再点同一个工具栏按钮」
        //   或「换 app（onStartInput 里包名变了）」来关闭。
        if (getCustomViewTag().isEmpty()) {
            showClipboardView(false);
            showSymbolsView(false);
            showExtractedCandidatesView(false);
            showCustomView(null);
        }
        String soft_cursor_key = "soft_cursor";
        Rime.setRimeOption(soft_cursor_key, true); //軟光標
        ThemeManager.callFunction("onWindowShown");
        if (mSpeech == null) mSpeech = new Speech(this);
        // ★ 2026-12-22：键盘弹出即后台预热一条豆包 WS 连接（只握手、不建会话，
        //   空闲 60s 自动回收、键盘收起 destroy 立刻关）。用户点语音键时直接复用，
        //   跳过 DNS+TCP+TLS+WS 握手（正常 150~350ms，网络抖时 2.4s），首字更快。
        mSpeech.prewarm();
        // 键盘显示 ⇒ 开始剪贴板同步轮询（未启用/未配置地址时内部直接返回）
        ClipSyncManager.startPolling();
    }

    @Override
    public void onFinishInput() {
        // ★ 2026-12-07：结束输入会话时清理硬件按键配对状态。
        if(mRootInputView!=null)mRootInputView.hideAiHandwritingView();
        mInputSessionActive = false;
        if (mRime != null) mRime.setCloudHistoryPrivate(true);
        clearCloudInput();
        mHardwareInput = false;
        mHardwareBarDismissed = false;
        mHardwareReleaseKeys.clear();
        mConsumedHardwareKeys.clear();
        mHandler.removeCallbacks(mHardwareCandidatesRunnable);
        Log.w(TAG, "onFinishInput: " + Rime.isComposing());
        // ★ 2026-11-02：离开输入框时把合并中的打字统计落盘（频率低，不影响手感）
        TypingStats.flushIfLoaded();
        clearInputComposition();
        mRootInputView.clearHardwarePreedit();
        scheduleHardwareCandidates();
        // ★ 2026-10-27：离开输入框 ⇒ 收掉验证码条并停止短信监听（省电，也避免在别的框里弹）
        mIsCodeField = false;
        dismissSmsCodeBar();
        SmsCodeReader.get().stop();
        super.onFinishInput();
        ThemeManager.callFunction("onFinishInput");

    }

    @Override
    public void onWindowHidden() {
        // ★ 2026-12-01 实体键盘：系统可能先隐藏软键盘窗口，再显示实体键盘候选容器。
        clearCloudInput();
        if(mRootInputView!=null){mRootInputView.hideMenu();mRootInputView.hideAiHandwritingView();}
        mHardwareInput = false;
        boolean hadHardwareCandidates = mHardwareCandidatesShown;
        mHardwareCandidatesShown = false;
        if (hadHardwareCandidates && mInputSessionActive) mHardwareBarDismissed = true;
        mHandler.removeCallbacks(mHardwareCandidatesRunnable);
        if (isActive()) {
            mRootInputView.updateNavigationBar(false);
            requestHardwareCursorUpdates(0);
        }
        Log.w(TAG, "onWindowHidden: " + Rime.isComposing());
        boolean switchingToHardware = mInputSessionActive && mSoftWindowActive
                && !hadHardwareCandidates && suppressSoftKeyboard() && !mHardwareBarDismissed;
        if (switchingToHardware) scheduleHardwareCandidates();
        else {
            clearInputComposition();
            mRootInputView.clearHardwarePreedit();
        }
        if (hadHardwareCandidates) {
            // 某些系统只隐藏窗口，未清除候选容器可见性。延后清理，避免递归隐藏窗口。
            mHandler.post(() -> {
                if (isActive() && !mHardwareCandidatesShown) setCandidatesViewShown(false);
            });
        }
        super.onWindowHidden();
        if (mSoftWindowActive) ThemeManager.callFunction("onWindowHidden");
        mSoftWindowActive = false;
        ClipSyncManager.stopPolling();
        if (mSpeech != null)
            mSpeech.destroy();
        mSpeech = null;
    }

    /** 清理输入会话的组字状态；Switcher 方案菜单用 Escape 退出。 */
    private void clearInputComposition() {
        if (mRime == null || !mRime.isReady()) return;
        if (Rime.isComposing()) {
            if (!mRootInputView.isCandidatesOnly()) onKey(KeyEvent.KEYCODE_ESCAPE, 0);
            mRime.clearComposition();
        }
    }

    /**
     * ★ 2026-11-28 → 2026-12-01 演进：
     * 原先这里返回 null（避开"AOSP 对已有 parent 的 CandidateView 再次 addView"崩溃）。
     * 现在实体键盘支持需要 AOSP 候选栏窗口，改为每次新建空 host 再把共用的 RootInputView
     * 搬进来（attachInputRoot），不会缓存同一个 View，因此不会触发那个崩溃。
     */
    @Override
    public View onCreateCandidatesView() {
        // ★ 2026-12-01 实体键盘：返回一个**新建空容器**（不是缓存同一个 View），
        //   再把共用的 RootInputView 搬进来。这样既支持"接键盘只显示候选栏"，
        //   又不会重蹈 11-28 那个「对已有 parent 的 View 再次 addView」崩溃。
        mHardwareCandidatesHost = createInputHost();
        return mHardwareCandidatesHost;
    }

    @Override
    public View onCreateInputView() {
        mSoftInputHost = createInputHost();
        syncSoftInputHost();
        return mSoftInputHost;
    }

    private FrameLayout createInputHost() {
        FrameLayout host = new FrameLayout(this);
        host.setClipChildren(false);
        host.setClipToPadding(false);
        return host;
    }

    // ===== 实体键盘支持：设备检测 / 双容器搬移 / 候选刷新（移植自上游 1cd15d3）=====

    private boolean isActive() {
        // ★ 2026-12-20 恢复上游 1.0.7 的 !mDestroyed 判断：合并时丢了，
        //   onDestroy 先置 mDestroyed=true 再清 sInstance，中间空窗期回调会误判还活着。
        return !mDestroyed && sInstance == this;
    }

    /** 首页显式切换混合输入模式，不修改 Android 的全局设置。 */
    void refreshHardwareKeyboardMode() {
        if (isActive()) {
            mHardwareBarDismissed = false;
            updateInputViewShown();
        }
    }

    private void observeHardwareKeyboard(KeyEvent event) {
        int code = event.getKeyCode();
        InputDevice device = event.getDevice();
        if (!isKeyboardDevice(device) || code < KeyEvent.KEYCODE_A || code > KeyEvent.KEYCODE_Z
                || !event.isFromSource(InputDevice.SOURCE_KEYBOARD)) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !device.isExternal()
                && device.getKeyboardType() != InputDevice.KEYBOARD_TYPE_ALPHABETIC) return;
        if (mObservedKeyboardId != event.getDeviceId()) {
            mObservedKeyboardId = event.getDeviceId();
            mPhysicalKeyboardKnown = false;
            // 首个真实字母键补足设备识别，先更新显示再交给 Rime 组字。
            updateInputViewShown();
        }
    }

    private boolean hasPhysicalKeyboard() {
        // 不在每次候选更新时重新枚举输入设备；热插拔、配置变化及首次实体按键会使缓存失效。
        if (!mPhysicalKeyboardKnown) {
            mPhysicalKeyboardPresent = detectPhysicalKeyboard();
            mPhysicalKeyboardKnown = true;
        }
        return mPhysicalKeyboardPresent;
    }

    /** Configuration 和输入设备相互补充，兼容厂商未正确上报实体键盘的情况。 */
    private boolean detectPhysicalKeyboard() {
        // ★ 2026-12-01 本地修正：上游"枚举到 external 字母键盘就算实体键盘"在本机会误判——
        //   vivo 上配对过但未连接的蓝牙键盘仍留在 InputDevice 列表里（isExternal+ALPHAKEY），
        //   结果软键盘被错误抑制、根本弹不出来。改为：
        //   ① configuration 明确有硬键盘；或 ② 真正收到过该设备的字母键（mObservedKeyboardId）。
        //   只有确实在用实体键盘时才切到候选栏模式，纯配对记录不算。
        // 不信任 configuration / 设备枚举：vivo 上配对未连接的蓝牙键盘会误判，
        // 导致软键盘被抑制、只有候选栏没有键盘。只有真正收到过实体设备字母键才算。
        if (mObservedKeyboardId >= 0) return true;
        return false;
    }

    private boolean isKeyboardDevice(InputDevice device) {
        return device != null && !device.isVirtual()
                && (device.getSources() & InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD
                && (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1 || device.isEnabled());
    }

    private boolean suppressSoftKeyboard() {
        // 使用输入法自己的显式选项，默认连接实体键盘时只显示候选。
        return !Function.loadBoolean(this, PREF_HARDWARE_SOFT_KEYBOARD, false) && hasPhysicalKeyboard();
    }

    @Override
    public boolean onEvaluateInputViewShown() {
        // ★ 2026-12-02 实测（vivo 10AF412H71003U5）：上游在这里返回 false，
        //   本机会把**整个输入法窗口**判为不可见并隐藏（SurfaceFlinger：
        //   "InputMethod invisible reason=hidden by parent or layer flag"，
        //   window isVisible=false / mLastHidden=true），候选栏再怎么画都看不见。
        //   所以实体键盘抑制软键盘时必须返回 true，让窗口保持可见；
        //   软键盘本身由 mSoftInputHost 的 GONE 隐藏。
        if (suppressSoftKeyboard()) return true;
        return super.onEvaluateInputViewShown();
    }

    @Override
    public boolean onShowInputRequested(int flags, boolean configChange) {
        // ★ 2026-12-02：同理，不能像上游那样返回 false —— 返回 false 会让本机系统
        //   认为没有显示请求，连候选窗口都不建立。软键盘抑制靠 host 可见性实现。
        boolean requested = super.onShowInputRequested(flags, configChange);
        if (suppressSoftKeyboard() && !configChange) {
            mHardwareBarDismissed = false;
            scheduleHardwareCandidates();
        }
        return requested;
    }

    /**
     * ★ 2026-12-02：把 IME 窗口整条链路刷成透明。
     *
     * <p>候选栏是浮层，窗口其余区域必须是"透过去"的。只在 onConfigureWindow 里设不够：
     * 那时 {@code android.R.id.inputArea} 还没创建（findViewById 返回 null），
     * 主题给输入区铺的底色会留下来 —— 表现就是候选栏下方一整块纯黑。
     * 所以窗口真正显示后（onWindowShown）再刷一遍。
     */
    private void makeWindowTransparent() {
        Window w = getWindow() == null ? null : getWindow().getWindow();
        if (w == null) return;
        w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        w.getDecorView().setBackgroundColor(android.graphics.Color.TRANSPARENT);
        View area = w.findViewById(android.R.id.inputArea);
        if (area != null) area.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        if (mSoftInputHost != null) mSoftInputHost.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        if (mRootInputView != null) {
            mRootInputView.setBackgroundColor(android.graphics.Color.TRANSPARENT);
            View root = mRootInputView.getInputViewRoot();
            if (root != null) root.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        }
    }

    private void syncSoftInputHost() {
        if (mSoftInputHost != null) {
            // ★ 2026-12-02：输入视图容器**始终可见**。
            //   之前实体键盘下把它设 GONE 来"隐藏软键盘"，结果连承载候选栏的容器一起隐藏了。
            //   现在软键盘本身由 RootInputView 的 mRoot(GONE) 控制，容器不需要再藏。
            if (mSoftInputHost.getVisibility() != View.VISIBLE) {
                mSoftInputHost.setVisibility(View.VISIBLE);
            }
        }
    }

    private void onKeyboardDevicesChanged() {
        mPhysicalKeyboardKnown = false;
        if (isActive()) {
            mHardwareBarDismissed = false;
            updateInputViewShown();
        }
    }

    private void attachInputRoot(FrameLayout host, boolean candidatesOnly) {
        if (host == null || mRootInputView == null) return;
        mRootInputView.setCandidatesOnly(candidatesOnly);
        if (mRootInputView.getParent() == host) {
            ViewGroup.LayoutParams lp=mRootInputView.getLayoutParams();
            int height=candidatesOnly?getHeight():ViewGroup.LayoutParams.MATCH_PARENT;
            if(lp.width!=ViewGroup.LayoutParams.MATCH_PARENT||lp.height!=height){lp.width=ViewGroup.LayoutParams.MATCH_PARENT;lp.height=height;mRootInputView.setLayoutParams(lp);}
            return;
        }
        ViewParent old = mRootInputView.getParent();
        if (old instanceof ViewGroup) ((ViewGroup) old).removeView(mRootInputView);
        host.addView(mRootInputView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                candidatesOnly ? getHeight() : ViewGroup.LayoutParams.MATCH_PARENT, Gravity.BOTTOM));
        mRootInputView.requestApplyInsets();
    }

    private boolean isSoftInputAreaVisible() {
        // isInputViewShown() 在部分系统版本中表示整个 IME 窗口，候选窗口也会返回 true。
        View frame = getWindow().findViewById(android.R.id.inputArea);
        return !suppressSoftKeyboard() && isShowInputRequested() && frame != null
                && frame.getVisibility() == View.VISIBLE && mSoftInputHost != null
                && mSoftInputHost.getVisibility() == View.VISIBLE;
    }

    private void showSoftInputRoot() {
        attachInputRoot(mSoftInputHost, false);
        if (mRootInputView != null) mRootInputView.updateNavigationBar(true);
        if (mHardwareCandidatesShown) {
            mHardwareCandidatesShown = false;
            setCandidatesViewShown(false);
        }
        // ★ 2026-12-07 用户明确要求：**点输入框时键盘瞬间弹出，不要进场动画**。
        //   动画只保留给「切换键盘 / 展开候选栏」这类**面板切换**场景（那些在
        //   RootInputView 里，窗口高度不变，不产生 insets 抖动）。
        //   ★ 原进场动画（420ms 上浮+淡入）是 Soul 抖动循环的**放大器**：动画期间
        //   translationY 让键盘 View 连续移动约 25 帧，Soul 的布局/预绘制监听器每帧被
        //   触发一次并误判「键盘不该在这」⇒ 反复发 hide ⇒ 重建输入会话。
        //   实测：有动画时一轮 10~15 次 hide / 持续 12~72 秒；去掉后只剩 5 次 / 2.7 秒。
        if (mRootInputView != null) {
            mRootInputView.animate().cancel();
            mRootInputView.setAlpha(1f);
            mRootInputView.setTranslationY(0f);
        }
    }

    /**
     * 键盘收起（★ 2026-12-07 方案 C：窗口级立即隐藏，不播退场动画）。
     *
     * <p>历史上的版本为了「键盘下沉+淡出」把 {@code super.hideWindow()} 延迟 500ms，
     * 这段延迟里键盘仍占着 insets 高度，Soul 的 insets 动画回调被反复触发而持续发 hide，
     * 形成 hide→show 循环（实测连跑 33.7s / 23 次 hide），表现为「点输入框要点两次」。
     * 现改为瞬时隐藏，insets 只变化一次，循环无从建立（与 Cyime 行为一致）。
     *
     * <p>★ 2026-12-07 A/B 实测结论：在「无进场动画 + 瞬时隐藏」下，Soul 只会在用户主动
     * 收起时发 hide（实测 12 轮，最早一次在显示后 626ms，无一次落在 100ms 内，也没有
     * hide→show 交错），所以「显示保护期 + 包白名单」已确认多余并永久删除。
     * Soul 的会话抖动（连续 FINISH_INPUT 后重建会话）仍然存在，但不再伴随 hide ⇒
     * 抖动本身无害，真正打掉键盘的是被删掉的进场动画。
     */
    @Override
    public void hideWindow() {
        final View target = mRootInputView;
        // ★ 2026-12-07 方案 C（照 Cyime）：**不再播窗口级退场动画，立即隐藏**。
        //   原实现为播「下沉+淡出」把 super.hideWindow() 延迟 500ms（后又缩到 240ms），
        //   这段延迟里键盘仍占着 insets 高度，Soul 的 insets 动画回调被反复触发而持续发
        //   hide（实测 500ms 时循环连跑 33.7s / 23 次 hide）——「要点两次」的根因就在
        //   这段窗口级延迟上，缩短只是缓解、消不掉。
        //   Cyime（XimeInputMethodService.hideWindow）的做法：普通键盘收起直接
        //   super.hideWindow()，退场动画只在语音悬浮条等**窗口内部**场景播；它的
        //   「慢慢撕开」效果是面板切换（窗口高度不变），不是窗口收起。
        //   因此窗口收起改为瞬时：insets 只变化一次，Soul 的循环无从建立。
        //   键盘弹出的进场动画已于同日删除（用户要求点输入框时瞬间弹出），
        //   它正是 Soul 抖动循环的放大器，见 showSoftInputRoot() 里的说明。
        if (target != null) {
            target.animate().cancel();   // 摘掉可能残留的动画，避免姿态跳变
            target.setAlpha(1f);
            target.setTranslationY(0f);
        }
        super.hideWindow();
    }

    private void scheduleHardwareCandidates() {
        // Native 回调可能来自 rime-main；不能在回调中操作窗口或等待 JNI。
        if (!isActive()) return;
        mHandler.removeCallbacks(mHardwareCandidatesRunnable);
        mHandler.post(mHardwareCandidatesRunnable);
    }

    private void refreshHardwareCandidates() {
        if (!isActive() || mRootInputView == null) return;
        syncSoftInputHost();
        // 没在用实体键盘 ⇒ 确保 RootInputView 挂在软键盘容器，不做候选栏切换。
        if (!suppressSoftKeyboard() && !mHardwareInput) {
            if (mRootInputView.getParent() != mSoftInputHost) showSoftInputRoot();
            return;
        }
        if (isSoftInputAreaVisible() && isInputViewShown()) {
            showSoftInputRoot();
            return;
        }
        mRootInputView.updateNavigationBar(false);
        boolean composing = isComposing() || Rime.hasMenu();
        boolean show = mInputSessionActive && !mHardwareBarDismissed && canCompose
                && mRime != null && mRime.isReady()
                && (hasPhysicalKeyboard() || (mHardwareInput && composing));
        if (show != mHardwareCandidatesShown) {
            mHardwareCandidatesShown = show;
            // 由系统控制候选窗口的显示和隐藏，不调用 showSoftInput。
            setCandidatesViewShown(show);
        }
        if (show) {
            // ★ 2026-12-02：候选栏改挂到**输入视图容器**，不再走 candidates 视图。
            //   candidatesArea 的可见性由系统内部 mShowCandidates 控制，在这台 vivo 上
            //   实测会一直是 GONE（hostVis=VISIBLE 但 isShown()=false），候选栏排好位置
            //   却画不出来。输入视图走的是 IME 窗口的正常显示路径，容器一定在窗口里。
            //   软键盘本身由 RootInputView 的 mRoot(GONE) 隐藏，只留候选栏。
            if (mSoftInputHost != null) {
                if (mSoftInputHost.getVisibility() != View.VISIBLE) {
                    mSoftInputHost.setVisibility(View.VISIBLE);
                }
                attachInputRoot(mSoftInputHost, true);
            }
            // 顺带把 candidates 容器也扶正，避免它残留 GONE 影响触摸区域。
            if (mHardwareCandidatesHost != null
                    && mHardwareCandidatesHost.getVisibility() != View.VISIBLE) {
                mHardwareCandidatesHost.setVisibility(View.VISIBLE);
            }
            showToolbarView(!composing);
        } else if (mHardwareCandidatesShown) {
            mHardwareCandidatesShown = false;
            setCandidatesViewShown(false);
        }
    }

    @Override
    public void updateInputViewShown() {
        super.updateInputViewShown();
        syncSoftInputHost();
        if (mRootInputView != null && isActive()) scheduleHardwareCandidates();
    }

    @Override
    public void onStartCandidatesView(EditorInfo info, boolean restarting) {
        super.onStartCandidatesView(info, restarting);
        // ★ 2026-12-02：候选栏已改挂输入视图容器，这里只需重新调度一次刷新。
        if (!isActive() || isSoftInputAreaVisible()) return;
        scheduleHardwareCandidates();
        requestHardwareCursorUpdates(InputConnection.CURSOR_UPDATE_MONITOR | InputConnection.CURSOR_UPDATE_IMMEDIATE);
    }

    /** 通过 InputConnection 请求光标锚点（InputMethodService 无此方法，需走 IC）。 */
    private void requestHardwareCursorUpdates(int flags) {
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) ic.requestCursorUpdates(flags);
    }

    /**
     * ★ 2026-10-12 本地定制：供「方案开关板」{@code SwitchBoard} 把面板挂到键盘区域用。
     */
    public RootInputView getRootInputView() {
        return mRootInputView;
    }

    /**
     * ★ 2026-10-12 本地定制：把 IME 窗口 token 暴露给包外的对话框
     * （{@code ThemeDialog} / {@code OptionsDialog} 需要它才能正确挂到输入法窗口上）。
     */
    public IBinder getImeToken() {
        return getToken();
    }

    @Override
    public void onConfigureWindow(Window win, boolean isFullscreen, boolean isCandidatesOnly) {
        super.onConfigureWindow(win, isFullscreen, isCandidatesOnly);
        // CyIME 同款：窗口整屏，内容才能用 translation 浮到任意位置而不被裁切
        win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        // ★ 2026-12-02：必须用 TRANSLUCENT（半透明），不能用 RGBA_8888。
        //   RGBA_8888 在 WindowManager 看来仍是**不透明**格式，窗口没被绘制到的区域
        //   会按黑底填充 —— 短信里候选栏下方那整块纯黑就是这么来的。
        // ★ 2026-12-07 结论：改 OPAQUE 实测动画依旧不渲染（且隐藏时残留黑块），
        //   TRANSLUCENT 不是破坏动画的根因，回退 TRANSLUCENT。
        win.setFormat(PixelFormat.TRANSLUCENT);
        // 实体键盘候选栏是浮层，窗口其余区域必须透明。
        win.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        win.getDecorView().setBackgroundColor(android.graphics.Color.TRANSPARENT);
        win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        win.setDimAmount(0f);
        // 输入区容器也可能带主题底色，一并清掉。
        View inputArea = win.findViewById(android.R.id.inputArea);
        if (inputArea != null) inputArea.setBackgroundColor(android.graphics.Color.TRANSPARENT);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        mPhysicalKeyboardKnown = false;
        Configuration previous=mLastConfiguration;
        boolean sizeChanged=previous==null||previous.screenWidthDp!=newConfig.screenWidthDp
                ||previous.screenHeightDp!=newConfig.screenHeightDp||previous.densityDpi!=newConfig.densityDpi
                ||Float.compare(previous.fontScale,newConfig.fontScale)!=0;
        boolean orientationChanged = orientation != newConfig.orientation;
        boolean appearanceChanged = orientationChanged || uiMode != newConfig.uiMode;
        mLastConfiguration=new Configuration(newConfig);
        orientation = newConfig.orientation;
        uiMode = newConfig.uiMode;
        if (orientationChanged) {
            // Clear composing text and candidates for orientation change.
            escape();
            // ★ 2026-11-02：清符号/表情面板缓存 —— 修复横屏后「列数/间距错乱、重启才正常」
            //   （SymbolsKeyboardView 在静态缓存里，旋转时不失效就会沿用竖屏宽度算的列数）
            InputView.clearSymbolsViewCache();
        }
        // The framework can synchronously call onStartInput/onStartInputView
        // from super. Those callbacks must already see the new theme, inline
        // preedit mode and keyboard, rather than the previous orientation's.
        if (appearanceChanged||sizeChanged) reloadTheme();
        if(mRootInputView!=null)mRootInputView.resetCursorAnchor();
        super.onConfigurationChanged(newConfig);
        updateInputHostSize(mSoftInputHost);
        if(mRootInputView!=null){
            if(mRootInputView.getParent()==mHardwareCandidatesHost)attachInputRoot(mHardwareCandidatesHost,true);
            mRootInputView.requestLayout();mRootInputView.requestApplyInsets();
        }
        ThemeManager.callFunction("onConfigurationChanged", newConfig);
    }

    public boolean isLandscape() {
        return orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    /**
     * 是否应在当前状态下启用横屏分体键盘（Gboard 式：每行中间留一条中缝，双手拇指分左右操作）。
     * 对应设置「横屏模式」(keyboard_landscape_mode)：
     *   0 = NEVER   永远不分体
     *   1 = LANDSCAPE  仅设备处于横屏时
     *   2 = AUTO    横屏或宽屏（平板/折叠屏，smallestScreenWidthDp≥600）时
     *   3 = ALWAYS  始终分体
     */
    public static boolean shouldSplitKeyboard() {
        int mode = KeyboardPrefs.landscapeMode();
        if (mode <= 0) return false;            // NEVER
        if (mode >= 3) return true;             // ALWAYS
        TrimeService s = TrimeService.getInstance();
        boolean landscape = (s != null) && s.isLandscape();
        if (mode == 1) return landscape;        // 只在横屏
        // mode == 2 AUTO：横屏或宽屏
        if (landscape) return true;
        if (s != null) {
            Configuration cfg = s.getResources().getConfiguration();
            if (cfg.smallestScreenWidthDp >= 600) return true;
        }
        return false;
    }


    @Override
    public void setInputView(View view) {
        ViewParent parent = view.getParent();
        if (parent != null && parent instanceof ViewGroup) {
            ((ViewGroup) parent).removeView(view);
        }
        //FrameLayout fr = new FrameLayout(this);
        //fr.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.BOTTOM));
        super.setInputView(view);
        FrameLayout mInputFrame = getWindow().findViewById(android.R.id.inputArea);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) view.getLayoutParams();
        lp.height = getHeight();
        lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
        lp.gravity = Gravity.BOTTOM;
        view.setLayoutParams(lp);
        mInputFrame.updateViewLayout(view, lp);
    }

    private void updateInputHostSize(View host){
        if(host==null||host.getLayoutParams()==null)return;
        ViewGroup.LayoutParams lp=host.getLayoutParams();
        int height=getHeight();
        if(lp.width!=ViewGroup.LayoutParams.MATCH_PARENT||lp.height!=height){
            lp.width=ViewGroup.LayoutParams.MATCH_PARENT;lp.height=height;host.setLayoutParams(lp);
        }
    }

    @Override
    public void onComputeInsets(InputMethodService.Insets outInsets) {
        super.onComputeInsets(outInsets);
        if (mRootInputView == null || !isActive()) return;
        // ★ 2026-12-01 实体键盘：候选窗口不压缩应用高度，透明区域不吞掉应用点击。
        if (mRootInputView.isCandidatesOnly() || suppressSoftKeyboard()) {
            computeHardwareCandidateInsets(outInsets);
            return;
        }
        outInsets.contentTopInsets = outInsets.visibleTopInsets;
        View mRoot = mRootInputView.getRoot();
        if (mRoot == null) return;
        int[] lc = getLocationInWindow(mRoot);
        outInsets.touchableRegion.setEmpty();
        if (Config.isFloatMode()) {
            outInsets.contentTopInsets = getHeight();
            outInsets.visibleTopInsets = getHeight();
            // 悬浮态 mRoot 做了 setScaleX/Y，触摸区必须用缩放后的视觉宽高，
            // 否则会多出一块透明可点区域挡住宿主 App。
            int vw = Math.round(mRoot.getWidth() * mRoot.getScaleX());
            int vh = Math.round(mRoot.getHeight() * mRoot.getScaleY());
            outInsets.touchableRegion.set(lc[0], lc[1], lc[0] + vw, lc[1] + vh);
            View mPreedit = mRootInputView.getPreedit();
            if (mPreedit.getVisibility() == View.VISIBLE) {
                int[] plc = getLocationInWindow(mPreedit);
                outInsets.touchableRegion.union(new Rect(plc[0], plc[1], plc[0] + mPreedit.getWidth(), plc[1] + mPreedit.getHeight()));
            }
            View mCloud = mRootInputView.getCloud();
            if (mCloud.getVisibility() == View.VISIBLE) {
                int[] plc = getLocationInWindow(mCloud);
                outInsets.touchableRegion.union(new Rect(plc[0], plc[1], plc[0] + mCloud.getWidth(), plc[1] + mCloud.getHeight()));
            }
        } else {
            outInsets.contentTopInsets = lc[1];
            outInsets.visibleTopInsets = lc[1];
            outInsets.touchableRegion.set(0, lc[1], mRoot.getWidth(), lc[1] + mRoot.getHeight());
            View mPreedit = mRootInputView.getPreedit();
            if (mPreedit.getVisibility() == View.VISIBLE) {
                int[] plc = getLocationInWindow(mPreedit);
                outInsets.touchableRegion.union(new Rect(plc[0], plc[1], plc[0] + mPreedit.getWidth(), plc[1] + mPreedit.getHeight()));
            }
            View mCloud = mRootInputView.getCloud();
            if (mCloud.getVisibility() == View.VISIBLE) {
                int[] plc = getLocationInWindow(mCloud);
                outInsets.touchableRegion.union(new Rect(plc[0], plc[1], plc[0] + mPreedit.getWidth(), plc[1] + mPreedit.getHeight()));
            }
        }
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION;
        addTouchableView(outInsets, mRootInputView.getOnlineCandidates());
    }

    /**
     * ★ 2026-12-01 实体键盘：只让候选栏/preedit/云候选区域可触摸，其余交还应用。
     *
     * <p>★ 2026-12-02 参考 CyIME（Cyletix/CyIME）`computeImeInsets` 的 compact 分支：
     * 浮条**没贴底边时上报「不占地方」**（content/visible 都给 height），
     * 这样应用完全不平移，也就不存在「候选栏上移 → 应用平移 → 光标变 → 候选栏再上移」
     * 的追跑死循环；浮条照样能画出来（窗口没被隐藏时 visibleInsets 不会裁剪绘制）。
     * 只有浮条贴着屏幕底边（≤24dp）时才上报占用，应用才会把输入框抬到它上方。
     */
    private void computeHardwareCandidateInsets(Insets outInsets) {
        View decor = getWindow().getWindow().getDecorView();
        int height = decor.getHeight() > 0 ? decor.getHeight() : getHeight();
        boolean candidatesOnly = mRootInputView.isCandidatesOnly();
        View bar = candidatesOnly ? mRootInputView.getRoot() : null;

        int barTop = height;
        int barBottom = height;
        if (bar != null) {
            int[] loc = getLocationInWindow(bar);
            if (loc[1] > 0) {
                barTop = Math.min(height, loc[1]);
                barBottom = Math.min(height, loc[1] + bar.getHeight());
            }
        }
        int nearBottomPx = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 24,
                getResources().getDisplayMetrics());
        int reserve = (bar != null && height - barBottom <= nearBottomPx) ? barTop : height;

        outInsets.contentTopInsets = reserve;
        outInsets.visibleTopInsets = reserve;
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION;
        outInsets.touchableRegion.setEmpty();
        if (candidatesOnly) {
            // 只把真正可见的几块并进去，浮条与光标之间的透明区域必须继续把触摸交给应用。
            addTouchableView(outInsets, bar);
            addTouchableView(outInsets, mRootInputView.getPreedit());
            addTouchableView(outInsets, mRootInputView.getCloud());
            addTouchableView(outInsets, mRootInputView.getOnlineCandidates());
        }
        if (decor.getWidth() > 0)
            outInsets.touchableRegion.op(new Rect(0, 0, decor.getWidth(), height), android.graphics.Region.Op.INTERSECT);
    }

    private void addTouchableView(Insets insets, View view) {
        if (view == null || !view.isShown() || view.getWidth() <= 0 || view.getHeight() <= 0) return;
        int[] loc = getLocationInWindow(view);
        insets.touchableRegion.union(new Rect(loc[0], loc[1], loc[0] + view.getWidth(), loc[1] + view.getHeight()));
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        // ★ 2026-12-22：输入视图启动时再确保预热一次（onWindowShown 可能早于 mSpeech 创建）
        if (mSpeech != null) mSpeech.prewarm();
        // ★ 2026-12-01 实体键盘：onCreateInputView 返回的是空 host，必须在这里把共用的
        //   RootInputView 挂回软键盘容器，否则键盘区域是空的（虚拟键盘弹不出来）。
        syncSoftInputHost();
        if (!suppressSoftKeyboard()) showSoftInputRoot();
        else scheduleHardwareCandidates();
        // ★ 2026-10-28 本地定制：每次弹键盘便宜地比一次时段（没到切换点直接 return），
        //   顺便重排定时器 —— 用户可能刚在设置里改过时间。
        if (ThemeSchedule.applyIfNeeded(this, false)) scheduleThemeSwitch();
        // ★ 2026-10-19：词组提醒词库异步预热（有缓存秒开；内部只跑一次，失败静默）
        DictHint hint = DictHint.get(this);
        if (hint != null) {
            hint.ensureLoaded();
            hint.reset(); // 切换输入框 ⇒ 清空打字缓冲，别把上个输入框的字拿来组词
        }

        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            // 核心代码：必须请求明确的监听模式
            // CURSOR_UPDATE_MONITOR: 持续监听光标和锚点位置变化
            // CURSOR_UPDATE_IMMEDIATE: 立即请求一次当前的位置
            ic.requestCursorUpdates(InputConnection.CURSOR_UPDATE_MONITOR);
        }

        // ★ 2026-10-27：验证码状态必须放在这里算 —— 第一次弹键盘时
        //   onStartInput 早于 onCreateInputView，那时 mRootInputView 还是 null，
        //   放那边算出来的结果会"post 出去没人接"，验证码条永远不显示。
        updateSmsCodeState(info);

        // ★ 2026-11-21：释义开关还开着 ⇒ 恢复释义浮层（键盘收起时在 onFinishInputView 收掉了）
        try {
            boolean zd = Rime.isEngineAvailable() && Rime.getRimeOption(DefOverlay.OPTION);
            Config.setZidianMode(zd);   // 进程重启后静态缓存会丢，这里按真实 option 同步一次
            if (zd) setDefOverlay(true);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onFinishInputView(boolean finishingInput) {
        super.onFinishInputView(finishingInput);
        // ★ 2026-10-12：键盘收起时一并收掉「方案开关板」，避免残留浮层。
        if (mSwitchBoard != null) mSwitchBoard.dismiss();
        // ★ 2026-11-21：释义浮层同样跟着收（否则会留在应用界面上）
        setDefOverlay(false);
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            // 退出时显式关闭监听，防止内存泄漏或状态错乱
            ic.requestCursorUpdates(0);
        }
        // ★ 2026-10-27：键盘收起 ⇒ 验证码条跟着收，短信监听也停（省电）
        mIsCodeField = false;
        dismissSmsCodeBar();
        SmsCodeReader.get().stop();
    }

    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        if(mRootInputView!=null)mRootInputView.hideAiHandwritingView();
        if(!restarting&&mRootInputView!=null)mRootInputView.hideMenu();
        clearDeleteHistory();
        mPhysicalKeyboardKnown = false;
        // Function.printStackTrace("onStartInput");
        //if (BuildConfig.DEBUG)
            android.util.Log.w(TAG, "onStartInput: " + attribute + ":" + restarting);
        super.onStartInput(attribute, restarting);
        // ★ 2026-12-01 实体键盘：进入输入会话，允许硬件按键处理与候选栏显示。
        if (!isActive()) return;
        clearCloudInput();
        if (!restarting) {
            mHardwareBarDismissed = false;
            mHardwareInput = false;
            mHardwareReleaseKeys.clear();
            mConsumedHardwareKeys.clear();
            mRootInputView.clearHardwarePreedit();
            mRootInputView.resetCursorAnchor();
        }
        mInputSessionActive = true;
        mHardwareBarDismissed = false;
        mPhysicalKeyboardKnown = false;
        // ★ 2026-11-07：换 app（包名变了）⇒ 收起上一个 app 残留的自定义面板。
        //   这是 onWindowShown 不再无条件清理之后，面板唯一的「自动关闭」出口：
        //   同一 app 内换输入框不动面板（编辑盘可以一直留着），换 app 才清。
        String pkg = attribute == null || attribute.packageName == null ? "" : attribute.packageName;
        if (!pkg.equals(mLastInputPkg)) {
            panelLog("onStartInput pkg " + mLastInputPkg + " -> " + pkg + " tag=" + getCustomViewTag());
            mLastInputPkg = pkg;
            if (!getCustomViewTag().isEmpty()) showCustomView(null);
        }
        // ★ 2026-10-12：切换输入框时收掉「方案开关板」（面板是键盘区域的浮层）。
        if (mSwitchBoard != null) mSwitchBoard.dismiss();
        mShowComposingText = ThemeManager.getStyle().getStyle("composition", ThemeManager.getStyle().getStyle("preedit")).getBoolean("show", true);
        inlinePreedit = ThemeManager.getInlinePreedit();
        // 获取 imeOptions 整数值
        int imeOptions = attribute.imeOptions;
        if ((imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0) {
            // 提取主要的回车动作ID
            // imeOptions & EditorInfo.IME_MASK_ACTION 会得到回车键的实际动作ID
            int actionId = imeOptions & EditorInfo.IME_MASK_ACTION;
            // 根据动作类型来更改你输入法界面的回车键显示
            // ★ 2026-12-04：主题的 action_labels 是回车键文字的唯一来源（用户要求：回车键显示「回车」，
            //   不是输入框塞过来的 "Action"）。主题定义了该动作就用主题文字；主题没定义时才回退到
            //   输入框的 actionLabel，再回退到系统默认。这样纯色主题 default 态显示「回车」，搜索/发送等
            //   场景仍按主题显示对应中文，其它没有 action_labels 的主题行为不变。
            String actionKey;
            switch (actionId) {
                case EditorInfo.IME_ACTION_SEARCH:
                    actionKey = "search";
                    break;
                case EditorInfo.IME_ACTION_SEND:
                    actionKey = "send";
                    break;
                case EditorInfo.IME_ACTION_NEXT:
                    actionKey = "next";
                    break;
                case EditorInfo.IME_ACTION_PREVIOUS:
                    actionKey = "previous";
                    break;
                case EditorInfo.IME_ACTION_GO:
                    actionKey = "go";
                    break;
                case EditorInfo.IME_ACTION_DONE:
                    actionKey = "done";
                    break;
                default:
                    actionKey = "none";
                    break;
            }
            String themeAction = ThemeManager.getActionLabel(actionKey, "");
            if (!TextUtils.isEmpty(themeAction)) {
                mActionLabel = themeAction;
            } else if (!TextUtils.isEmpty(attribute.actionLabel)) {
                mActionLabel = attribute.actionLabel.toString();
            } else {
                mActionLabel = ThemeManager.getActionLabel(actionKey, "Enter");
            }
        }
        canCompose = false;
        enterAsLineBreak = false;
        mTempAsciiMode = false;
        int inputType = attribute.inputType;
        int inputClass = inputType & InputType.TYPE_MASK_CLASS;
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        String keyboard = null;
        switch (inputClass) {
            case InputType.TYPE_CLASS_NUMBER:
            case InputType.TYPE_CLASS_PHONE:
            case InputType.TYPE_CLASS_DATETIME:
                mTempAsciiMode = true;
                keyboard = "number";
                break;
            case InputType.TYPE_CLASS_TEXT:
                if (variation == InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE) {
                    // Make enter-key as line-breaks for messaging.
                    enterAsLineBreak = true;
                }
                if (variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                        || variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                        || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        || variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
                        || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD) {
                    mTempAsciiMode = true;
                    keyboard = "ascii";
                    inputClass = 0;
                } else {
                    canCompose = true;
                    keyboard = Rime.getCurrentRimeSchema();//"default";
                }
                break;
            default: //0
                canCompose = (inputType > 0); //0x80000 FX重命名文本框
                //if (canCompose) break;
                //if (restarting)
                keyboard = Rime.getCurrentRimeSchema();
                break;
        }
        //Rime.get();
        if (reset_ascii_mode) mAsciiMode = false;
        // Select a keyboard based on the input type of the editing field.
        //mKeyboardSwitch.init(getMaxWidth()); //橫豎屏切換時重置鍵盤
        //if (BuildConfig.DEBUG)
        android.util.Log.w(TAG, "onStartInput: " + keyboard);
        keyboard = getInitialKeyboard();
        if (!TextUtils.isEmpty(keyboard))
            setKeyboard(keyboard);
        else
            updateRimeOption();
        mLastInputClass = keyboard;
        canCompose = canCompose && !Rime.getCurrentRimeSchema().isEmpty();
        //if (!onEvaluateInputViewShown()) setCandidatesViewShown(canCompose); //實體鍵盤進入文本框時顯示候選欄
        // ★ 2026-10-27：切输入框时重算验证码状态。
        //   必须**同时**在 onStartInput 和 onStartInputView 各调一次：
        //   · 键盘已经显示时在同一页面里换输入框，只会走 onStartInput，不走 onStartInputView；
        //   · 第一次弹键盘时 onStartInput 又早于 onCreateInputView（mRootInputView 还是 null）。
        //   两处都调才覆盖得全；重复调用是幂等的（poll 有 (date,code) 去重）。
        updateSmsCodeState(attribute);
        ThemeManager.callFunction("onStartInput", attribute, restarting);
        if (mRime != null) mRime.setCloudHistoryPrivate(!cloudEditorAllowed());
        scheduleHardwareCandidates();
    }

    public void sendEvent(String s) {
        onEvent(new Event(s));
    }

    public void sendEvent(LuaValue s) {
        onEvent(new Event(s));
    }

    // 5. 事件处理逻辑 (Event & Key Handling)
    /**
     * ★ 2026-11-21：统计「这一次按键」—— 按键次数 / 删除键 / 编码键数。
     *
     * <p>必须在 {@link #onEvent(Event)} 的最前面调用：后面几条分支都会提前 return
     * （提交、语音定稿…），挂在中间就会漏计。
     *
     * <p>⚠️ 字母键有**两条**到达路径，都要认：
     * <ul>
     *   <li>主题里写 {@code key: a} ⇒ Event 带 code = KEYCODE_A，text 为空</li>
     *   <li>主题里写 {@code click: a} ⇒ Event 带 text = "a"，code 为 0</li>
     * </ul>
     * 只认 text 会让「用 key 定义字母」的主题一个键都数不到（实测码长直接空白）。
     *
     * <p>只统计打字相关的键：字母、删除、空格。工具栏按钮/功能键不算，
     * 这样「删除键占比 = 删除 ÷ 按键」才有意义。
     */
    private void noteTypingKey(Event event) {
        if (event == null) return;
        try {
            String t = event.getText();
            int code = event.getCode();
            char ch = 0;
            if (!TextUtils.isEmpty(t) && t.length() == 1) {
                ch = t.charAt(0);
            } else if (code >= KeyEvent.KEYCODE_A && code <= KeyEvent.KEYCODE_Z) {
                // key 定义的字母键：code 就是 KEYCODE_A..Z，换成小写字母
                ch = (char) ('a' + (code - KeyEvent.KEYCODE_A));
            }
            if (ch != 0 && ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z'))) {
                TypingStats.get(this).onKey(ch, false);
                mCodeKeys++;
                return;
            }
            if (code == KeyEvent.KEYCODE_DEL) {
                TypingStats.get(this).onKey(code, true);
                if (mCodeKeys > 0) mCodeKeys--;
                return;
            }
            // 空格：算一次按键，但不算编码键（它正是「选字键」）
            if (code == KeyEvent.KEYCODE_SPACE || " ".equals(t)) {
                TypingStats.get(this).onKey(code, false);
                return;
            }
            // ★ 2026-11-21：选重键 —— 组合中按 ; ' , . / 或数字 = 从候选栏挑第 n 个上屏。
            //   wubi092 的 key_binder：分号→第2、斜杠→第2、逗号/句号→第3、单引号→第4。
            //   这些键上屏的是「被选中的候选」，不是标点本身 —— 必须在**按键层面**标记为非首选。
            //   ⚠️ 不能靠「候选列表反查」：本机开着 paging_mode，Rime 发的是 CandidateMenuMessage，
            //      而缓存只挂在 CandidateListMessage 上 ⇒ mLastCandidates 恒为空，反查永远失败。
            //   ⚠️ 必须用 isComposing() 门控：同样的键在非组合状态是普通标点输入，不算选重。
            if (isComposing()) {
                int idx = ch != 0 ? selectIndexByChar(ch) : -1;
                if (idx < 0) idx = selectIndexByCode(code);
                if (idx >= 0) {
                    mPendingSelectFirst = (idx == 0);
                    mPendingSelectCost = 1;
                }
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 选重键 → 候选序号（0-based，即 -1 表示不是选重键）。
     * 映射照抄 wubi092.schema.yaml 的 key_binder，改键位时这里要跟着改。
     */
    private static int selectIndexByChar(char ch) {
        switch (ch) {
            case ';':   // semicolon → send 2（第 2 个 → index 1）
            case '/':   // slash      → send 2
                return 1;
            case ',':   // comma      → send 3（第 3 个 → index 2）
            case '.':   // period     → send 3
                return 2;
            case '\'':  // apostrophe → send 4（第 4 个 → index 3）
                return 3;
            case '1': return 0;
            case '2': return 1;
            case '3': return 2;
            case '4': return 3;
            case '5': return 4;
            case '6': return 5;
            case '7': return 6;
            case '8': return 7;
            case '9': return 8;
            case '0': return 9;
            default: return -1;
        }
    }

    /** 同 {@link #selectIndexByChar(char)}，但参数是 Android KEYCODE（text 为空时走这条）。 */
    private static int selectIndexByCode(int code) {
        if (code == KeyEvent.KEYCODE_SEMICOLON || code == KeyEvent.KEYCODE_SLASH) return 1;
        if (code == KeyEvent.KEYCODE_COMMA || code == KeyEvent.KEYCODE_PERIOD) return 2;
        if (code == KeyEvent.KEYCODE_APOSTROPHE) return 3;
        if (code >= KeyEvent.KEYCODE_1 && code <= KeyEvent.KEYCODE_9) {
            return code - KeyEvent.KEYCODE_1;
        }
        if (code == KeyEvent.KEYCODE_0) return 9;
        return -1;
    }

    public void onEvent(Event event) {
        // ★★ 2026-12-19：恢复本地老菜单（SwitchBoard）。
        //   1.0.7 上游在这里提前拦截 MENU/F4/Ctrl+Grave 调 showMenu()（MenuKeyboardView），
        //   导致下面 switch 的 KEYCODE_MENU → SwitchBoard.toggle() 永远走不到。
        //   用户明确要原来那个菜单，删掉这段拦截，让 ⊞ 键回到老分支。
        // ★★ 2026-11-21：软键盘**唯一**的按键入口就是这里（KeyView → mTrime.onEvent）。
        //   之前把打字统计挂在 onKey() 上是错的 —— 那个方法只有剪贴板面板和符号面板会调，
        //   普通字母键一个都不经过它，所以「按键次数」长期偏小、码长也数不准。
        noteTypingKey(event);
        // ★ 2026-12-23：删除键事件保留删除历史（供右滑恢复）；其它任何按键都清空历史。
        if (event == null || event.getCode() != KeyEvent.KEYCODE_DEL) clearDeleteHistory();
        // ★★ 2026-10-12 本地定制：按了任意键（含工具栏按钮）⇒ 收起工具栏上的剪贴板建议条，
        //   恢复正常按钮（用户要求：「如果我做了其它的点击动作比如按了按钮，内容消失」）。
        dismissClipboardSuggestion();
        // ★★ 2026-10-29：语音那段字还带下划线挂在输入框里，用户就敲键盘了 ⇒ 先定稿。
        //   不定稿的话，下面 commitTextAndClearComposition("2") 在 App 侧会把整个
        //   composing 区（= 整句语音文本）替换成 "2"，用户看到的就是「一打字整框全清」。
        //   语音键本身除外：它自己会走 start()/stop() 里的定稿逻辑。
        if (event.getCode() != KeyEvent.KEYCODE_VOICE_ASSIST) finishVoiceOnUserInput();
        if (BuildConfig.DEBUG) android.util.Log.w(TAG, "onEvent: " + event);
        if (BuildConfig.DEBUG) android.util.Log.w(TAG, "onEvent:1 " + event.getCode());
        if (BuildConfig.DEBUG) android.util.Log.w(TAG, "onEvent:2 " + event.getMask());
        String c = event.getCommit();
        if (BuildConfig.DEBUG) android.util.Log.w(TAG, "onEvent:3 " + c);
        if (!TextUtils.isEmpty(c)) {
            commitTextAndClearComposition(c);
            return;
        }

        String s = event.getText();
        if (BuildConfig.DEBUG) android.util.Log.w(TAG, "onEvent:4 " + s);
        if (!TextUtils.isEmpty(s)) {
            onText(s);
        } else if (event.getCode() > 0) {
            int code = event.getCode();
            switch (code) {
                case KeyEvent.KEYCODE_SWITCH_CHARSET:
                    if (Config.isKeyboardEffectToggle(event.getToggle())) {
                        Config.setKeyboardEffectEnabled(event.getToggle(),!Config.isKeyboardEffectEnabled(event.getToggle()));
                        refreshKeyboardEffects();
                        return;
                    }
                    if (Config.CLOUD_INPUT_OPTION.equals(event.getToggle())) {
                        setCloudInputEnabled(!Config.isCloudInput());
                        break;
                    }
                    if (Config.AI_CLOUD_INPUT_OPTION.equals(event.getToggle())) {
                        setAiCloudInputEnabled(!Config.isAiCloudInput());
                        break;
                    }
                    if (Config.CLOUD_HISTORY_OPTION.equals(event.getToggle())) {
                        setCloudHistoryEnabled(!Config.isCloudHistory());
                        break;
                    }
                    commitText();
                    // ★ 2026-11-04：float_mode 是程序侧运行时模式。Rime 不注册这个 option（default.yaml、
                    //   各方案 switches 里都没有）⇒ toggleRuntimeOption 不会回调 OptionMessage ⇒ 原来 Mode_float
                    //   键点了没反应。改成直接走程序侧（跟单手 ⊞ 开关一致），并同步 setRuntimeOption 让键帽
                    //   states（"固定"/"悬浮"）显示跟随。small_mode 保持原 Rime option 路径不动。
                    if ("float_mode".equals(event.getToggle())) {
                        boolean v = !Config.isFloatMode();
                        mRootInputView.setFloatMode(v);
                        mRime.setRuntimeOption("float_mode", v);
                    } else {
                        mRime.toggleRuntimeOption(event.getToggle());
                    }
                    break;
                case KeyEvent.KEYCODE_EISU:
                    // ★ 2026-11-01：改成 toggle —— 已经在编辑键盘上再点「编辑键」就回默认键盘。
                    //   上游是 setKeyboard(select)，而 InputView.setKeyboard 遇到相同 id 直接 return
                    //   ⇒ 编辑面板打开后再点一下毫无反应，用户只能靠别的键逃出去。
                    toggleKeyboard(event.getSelect());
                    break;
                case KeyEvent.KEYCODE_LANGUAGE_SWITCH:
                    IBinder imeToken = getToken();
                    InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                    if (event.getSelect().contentEquals(".next")) {
                        imm.switchToNextInputMethod(imeToken, false);
                    } else if (!TextUtils.isEmpty(event.getSelect())) {
                        imm.switchToLastInputMethod(imeToken);
                    } else {
                        ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).showInputMethodPicker();
                    }
                    break;
                case KeyEvent.KEYCODE_FUNCTION:
                    String cmd = event.getCommand();
                    String opt = event.getOption();
                    panelLog("KEYCODE_FUNCTION cmd=" + cmd + " opt=" + opt + " tag=" + getCustomViewTag());
                    // ★ 2026-12-19：菜单命令也走本地老菜单（SwitchBoard），不用上游 MenuKeyboardView
                    if("menu".equals(cmd)){toggleSwitchBoard();return;}
                    if (cmd.equals("filter")) {
                        if (opt.equals("char"))
                            CandidatesManager.toggleFilterChar();
                        else
                            CandidatesManager.filterStroke(opt, event.getLabel());
                        filterCandidate();
                    } else if (cmd.equals("voice_polish")) {
                        // ★ 2026-11-22：语音键上滑 → 智能整理（把刚上屏的语音整段润色）
                        if (mSpeech != null) mSpeech.polishRedo();
                    } else if (cmd.equals("voice_undo")) {
                        // ★ 2026-11-22：语音键下滑 → 撤销整理（换回原文）
                        if (mSpeech != null) mSpeech.polishUndo();
                    } else if (cmd.equals("editor_pad")) {
                        // ★ 2026-11-05：工具栏「编辑盘」按钮 → 弹出 CyIME 式编辑盘；再点一次关闭
                        if (mRootInputView != null) {
                            if ("editor_pad".equals(getCustomViewTag())) {
                                showCustomView(null);
                            } else {
                                showCustomView(new EditorPadView(this));
                                setCustomViewTag("editor_pad");
                            }
                        }
                    } else if (cmd.endsWith(".lua") && TextUtils.isEmpty(opt)) {
                        s = Function.handle(this, cmd, getActiveText(1), getActiveText(2), getActiveText(3), getActiveText(4));
                    } else if (cmd.equals("commit")) {
                        s = String.format(event.getOption(), getActiveText(1), getActiveText(2), getActiveText(3), getActiveText(4));
                    } else {
                        String arg = String.format(event.getOption(), getActiveText(1), getActiveText(2), getActiveText(3), getActiveText(4));
                        if ((cmd.equals("gpt") || cmd.equals("gpt2")) && (TextUtils.isEmpty(arg) || (event.getOption().contains("%") && event.getOption().equals(arg)))) {
                            Toast.makeText(this, "输入内容不能为空，请输入一些文字后重试", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        Log.w(TAG, "onEvent: " + event.getOption());
                        Log.w(TAG, "onEvent: " + arg);

                        s = Function.handle(this, event.getCommand(), arg);
                    }
                    // ★ 2026-10-20：整段提交（lua 函数 / commit / gpt 生成结果）不进词组词流。
                    //   走单参 commitText(s) 会默认 checkDict=true，把 AI 生成的一整段话
                    //   塞进 DictHint 的滚动缓冲里查词，弹「词组」提示 —— 明显误报。
                    if (s != null) commitText(s, false);
                    break;
                case KeyEvent.KEYCODE_VOICE_ASSIST: //語音輸入
                    // ★ 2026-10-28 用户要求：语音键改成**开关式**
                    //   灰（空闲）→ 点一下 → 橙（正在听，常亮）
                    //   橙（进行中）→ 点一下 → 灰（结束这一段，已识别的文字保留）
                    //   原来无条件 start()：内部把「进行中」当成"重开一场新会话"，
                    //   所以橙色状态下再点永远回不到灰，用户看到的只能是橙→橙。
                    if (mSpeech != null) {
                        SpeechLog.i("voice key: mask=" + event.getMask()
                                + " busy=" + mSpeech.isBusy());
                        if (mSpeech.isBusy()) mSpeech.stop();
                        else mSpeech.start();
                    }
                    break;
                case KeyEvent.KEYCODE_SETTINGS:
                    switch (event.getOption()) {
                        case "cloud":
                            com.osfans.trime.cloud.CloudInputActivity.open(this);
                            break;
                        case "ai_handwriting":
                            if (mRootInputView != null) mRootInputView.showAiHandwritingView();
                            break;
                        case "keyboard_effects":
                            showKeyboardEffectsMenu();
                            break;
                        case "theme":
                            if (!TextUtils.isEmpty(event.getSelect()))
                                setTheme(event.getSelect());
                            else
                                showThemeDialog();
                            break;
                        case "color":
                            if (!TextUtils.isEmpty(event.getSelect()))
                                setStyle(event.getSelect());
                            else
                                showColorDialog();
                            break;
                        case "schema":
                            if (!TextUtils.isEmpty(event.getSelect()))
                                mRime.selectSchema(event.getSelect());
                            else
                                showSchemaDialog();
                            break;
                        case "group":
                            if (!TextUtils.isEmpty(event.getSelect())) {
                                Config.setGroup(event.getSelect());
                                restart();
                            } else {
                                showSchemaGroupDialog();
                            }
                            break;
                        case "keyboard":
                            if (!TextUtils.isEmpty(event.getSelect())) {
                                saveDefaultKeyboard(event.getSelect());
                            } else {
                                showKeyboardDialog();
                            }
                            break;
                        default:
                            Function.showPrefDialog(this);
                            break;
                    }
                    break;
                case KeyEvent.KEYCODE_PROG_RED:
                    showColorDialog();
                    break;
                case KeyEvent.KEYCODE_MENU:
                    toggleSwitchBoard();
                    break;
                case KeyEvent.KEYCODE_CLEAR:
                    // ★ 2026-12-03：Q/A 下滑「swipe_down: Clear」= 删除全部（全选+清空）。
                    //   此前 Clear 落到 default → onKey(KEYCODE_CLEAR) 无对应处理 ⇒ 下滑失效。
                    //   （用户反馈 Q/A 下滑「全选加清空」失效，根因见 handleKey 注释）
                    // ★★ 2026-12-05 修复：必须**先清 Rime 引擎的组词**，再清编辑器文本。
                    //   editorClearAll() 只操作 InputConnection：它拿到的 len 是「编辑器里已有的字」，
                    //   输入框本来是空的时候 len == 0 ⇒ 提交空串等于什么都没做，而 Rime 里的编码
                    //   （以及候选栏）原样留着 —— 这正是用户报的「只有编码时下滑清不掉」。
                    //   输入框里已有字时能清掉，是因为那时 len > 0 走了全选+覆盖空的分支。
                    //   顺序不能反：先 clearComposition 让引擎丢掉编码，再清编辑器；
                    //   即便引擎回调稍有延迟，finishComposingText + 全选清空也能兜住。
                    if (Rime.isComposing()) mRime.clearComposition();
                    editorClearAll();
                    break;
                default:
                    onKey(event.getCode(), event.getMask());
                    break;
            }
        }
    }

    public void onUp(int keyCode) {
        if (BuildConfig.DEBUG)
            android.util.Log.i(TAG, "onUp: " + keyCode + ":" + mSpeech.getState());
        if (mSpeech != null) {
            if (mSpeech.getState() == Speech.STATE_BEGIN)
                mSpeech.stop();
            else if (mSpeech.getState() == Speech.STATE_READY || mSpeech.getState() == Speech.STATE_START)
                mSpeech.cancel();
        }
    }

    public void onKey(int keyCode, int mask) {
        // ★ 2026-11-21：按键统计**不在这里做** —— 这个方法是 onEvent() 的 default 分支
        //   调进来的（字母键走的正是这条路），在这里再计一次会翻倍。
        //   统一在 onEvent() 最前面的 noteTypingKey() 里数。
        // ★ 2026-10-12：物理/硬件按键同样收起剪贴板建议条
        dismissClipboardSuggestion();
        // ★★ 2026-10-29：语音识别中按删除 ⇒ 先把已识别的字定稿，再让编辑器照常删一个字。
        //   不定稿的话，编辑器删的是 composing 里的字，而语音下一帧 partial 是「整场累积
        //   文本」，会立刻把删掉的字写回来；更糟的是「输入框被改动」会被判成用户接管，
        //   收尾时把整句 composing 清掉（用户看到的就是「按删除，整句全没了」）。
        //   这里只做定稿 + 静默结束会话，**不拦截事件**，删除语义仍是删一个字。
        //   ★ 2026-10-29 追加：不止删除键 —— 任何按键都算「用户接管」，一律先定稿
        //     （打字时更要，否则 commitText 会把整段 composing 替换成新打的字）。
        finishVoiceOnUserInput();
        if (BuildConfig.DEBUG) android.util.Log.w(TAG, "onKey: " + keyCode);
        // ★★ 2026-10-10 本地定制：空格左右滑 = 移动文本光标。
        //   "Left"/"Right" → KEYCODE_DPAD_LEFT/RIGHT；原本会先被 onRimeKey 送进 RIME 引擎，
        //   若引擎把它消费掉就到不了编辑器光标（这正是「滑了光标不动」的根因）。
        //   这里让方向键直接转发给编辑器，RIME 不再拦截（原 DPAD 候选导航代码已注释，无副作用）。
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (BuildConfig.DEBUG) android.util.Log.w(TAG, "onKey DPAD->editor cursor: " + keyCode);
            // ★★ 2026-10-13 本地定制：光标左右移改用 InputConnection.setSelection()，
            //   不再把 DPAD 键事件丢给编辑器。原因：DPAD 走到文本首/尾时，EditText 的
            //   onKeyDown 返回 false，事件继续冒泡到 ViewRootImpl 做焦点查找（focusSearch）
            //   ⇒ 焦点跳到相邻控件，表现为「空格滑到尽头，光标跑出输入框」（用户报的问题）。
            //   setSelection 由编辑器自己 clamp 在文本范围内，绝不会越界。
            //   带 Shift/Ctrl 修饰（选字等）时仍走原生键事件，保留原语义。
            boolean shifted = mRootInputView != null && mRootInputView.isShifted();
            if (mask == 0 && !shifted
                    && moveCursorBy(keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1)) return;
            sendDownUpKeyEvents(keyCode, mask);
            return;
        }
        if (keyCode == KeyEvent.KEYCODE_DEL && mask == 0 && !Rime.isComposing()) {
            onDeleteKeyWithHistory(mask);
            return;
        }
        if (handleKey(keyCode, mask)) return;
        if (keyCode >= Key.getSymbolStart()) {
            keyUpNeeded = false;
            commitText(Event.getDisplayLabel(keyCode));
            return;
        }
        keyUpNeeded = false;
        // ★ 2026-12-07 修「UU 远程桌面里英文/数字打不进去」。
        //   英文模式（ascii_mode）下 Rime 不消费字母/数字 ⇒ 之前落到 sendDownUpKeyEvents，
        //   它用 InputConnection.sendKeyEvent 模拟按键；远程桌面类 App（UU远程等）**不响应
        //   模拟按键**，只认 commitText ⇒ 英文、数字全部丢失。
        //   而中文走 Rime ⇒ commitText 正常；Shift+字母是中文模式下的临时英文，同样走
        //   Rime ⇒ 也正常 —— 与用户观察完全吻合。
        //   改为：可打印字符一律用 commitText 上屏（这也是 IME 的规范做法），
        //   特殊键（回车/退格/Tab/ESC）与带 Ctrl/Alt/Meta 的组合键仍走原生键事件。
        if (commitPrintableChar(keyCode, mask)) return;
        sendDownUpKeyEvents(keyCode, mask);
    }

    /**
     * ★ 2026-12-07：可打印字符用 {@link #commitText(String)} 上屏，返回 true 表示已处理。
     * <p>为什么不一律用 {@link #sendDownUpKeyEvents(int, int)}：那是「模拟按键」，
     * 远程桌面 / 部分网页输入框 / 虚拟机类 App 不响应模拟的 KeyEvent，只认文本提交。
     * <p>保留原生键事件的情况：回车、退格、Tab、ESC（编辑器要的是键语义而非字符），
     * 以及带 Ctrl/Alt/Meta 的组合键（Ctrl+A/C/V、Alt+Tab 等快捷键语义）。
     */
    private boolean commitPrintableChar(int keyCode, int mask) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_DEL:
            case KeyEvent.KEYCODE_FORWARD_DEL:
            case KeyEvent.KEYCODE_TAB:
            case KeyEvent.KEYCODE_ESCAPE:
                return false;
            default:
                break;
        }
        if (Event.hasModifier(mask, KeyEvent.META_CTRL_ON)
                || Event.hasModifier(mask, KeyEvent.META_ALT_ON)
                || Event.hasModifier(mask, KeyEvent.META_META_ON)) {
            return false;
        }
        int meta = 0;
        if (Event.hasModifier(mask, KeyEvent.META_SHIFT_ON)
                || (mRootInputView != null && mRootInputView.isShifted())) {
            meta |= KeyEvent.META_SHIFT_ON;
        }
        int cp = android.view.KeyCharacterMap
                .load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD)
                .get(keyCode, meta);
        if (cp == 0) return false;   // 无对应字符（方向键、功能键等）⇒ 交回原生路径
        commitText(new String(Character.toChars(cp)));
        return true;
    }

    /** 软键（虚拟键盘）默认 virtual=true。 */
    private boolean handleKey(int keyCode, int mask) {
        return handleKey(keyCode, mask, true);
    }

    /**
     * ★ 2026-12-02 参考上游：handleKey 增加 {@code virtual} 区分实体/软键。
     *
     * <p>实体键盘（{@code onKeyEvent}）传 {@code false}；软键默认 {@code true}。
     * {@code virtual} 会透传给 {@code processKeyAsync}/{@code onRimeKey}，
     * 最终进入 Key 消息，让下游能区分按键来源。
     */
    private boolean handleKey(int keyCode, int mask, boolean virtual) {
        keyUpNeeded = false;
        //if(keyCode==KeyEvent.KEYCODE_DPAD_LEFT&&mRootInputView.prevCandidate())
        //    return true;
        //if(keyCode==KeyEvent.KEYCODE_DPAD_RIGHT&&mRootInputView.nextCandidate())
        //    return true;
        int[] event = Event.getRimeEvent(keyCode, mask);
        // ★★ 2026-12-02 做1：字母（组词中的数字）走 fire-and-forget，主线程不再同步等引擎。
        //   仅当：映射到有效 Rime 键 + 组词键 + 非 ascii 模式 + 引擎可用 + **无修饰键**。
        //   无修饰键必须严格：Ctrl+A（全选）、Ctrl+C/V/X/Z 等组合键要落到下面 handleAction
        //   （2942 行 selectAll / 复制粘贴撤销），若被乐观消费就永远走不到 ⇒ 功能丢失
        //   （用户反馈 Q/A 下滑「全选加清空」失效，根因是 Clear={Control_L}{Control+a}{BackSpace}
        //   的 {Control+a} 被异步路径吞掉）。
        //   回车/退格/空格/方向键/修饰键同样回落同步（消费判定依赖引擎返回值，不能乐观）。
        if (event[0] != RimeKey_VoidSymbol
                && mask == 0
                && isAsyncFastKey(keyCode)
                && !Rime.isAsciiMode()
                && Rime.isEngineAvailable()) {
            mRime.processKeyAsync(event[0], event[1], virtual);
            keyUpNeeded = true;
            return true;
        }
        if (onRimeKey(event, virtual)) {
            keyUpNeeded = true;
        } else if (handleAction(keyCode, mask) || handleOption(keyCode) || handleEnter(keyCode) || handleBack(keyCode)) {
            // Handled
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.ICE_CREAM_SANDWICH_MR1 && Function.openCategory(this, keyCode)) {
            // Handled
        } else {
            keyUpNeeded = true;
            return false;
        }
        return true;
    }

    /**
     * ★ 2026-12-02 做1：判定能否走「不阻塞异步」快速路径的组词键。
     *
     * <p>A-Z 恒为组词键（引擎非 ascii 模式下必然消费，构建/延长组词）；
     * 0-9 仅在组词中才走异步 —— 组词中数字常被引擎消费（选候选/入码），
     * 而空组词时按数字必须透传给应用插入（否则数字会被吞掉）。
     *
     * <p>回车/退格/空格/方向键/修饰键不在此列：它们的消费判定依赖引擎同步返回值
     * （是否提交/清屏/透传），改乐观消费会破坏语义，保持原同步路径。
     */
    private boolean isAsyncFastKey(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) return true;
        return keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9 && Rime.isComposing();
    }

    public void onText(CharSequence text) {
        String s = text.toString();
        if (!isAsciiPrintable(s.charAt(0))) {
            commitText();
        }
        if (s.length() == 1) {
            mRime.simulateKeySequence(s);
            return;
        }

        String t;
        Pattern p = Pattern.compile("^(\\{[^{}]+\\}).*$");
        Pattern pText = Pattern.compile("^((\\{Escape\\})?[^{}]+).*$");
        Matcher m;
        while (!s.isEmpty()) {
            m = pText.matcher(s);
            if (m.matches()) {
                t = m.group(1);
                if (!isAsciiPrintable(t.charAt(0))) {
                    commitText(t);
                } else {
                    mRime.simulateKeySequence(t);
                }
            } else {
                m = p.matcher(s);
                t = m.matches() ? m.group(1) : s.substring(0, 1);
                onEvent(new Event(t));
            }
            s = s.substring(t.length());
        }
        keyUpNeeded = false;
    }

    /**
     * 检查字符是否为 ASCII 可见字符 (码点在 32 到 126 之间)
     * 包含空格、数字、字母、标准标点符号。
     */
    public static boolean isAsciiPrintable(char ch) {
        return ch >= 32 && ch < 127;
    }

    // 6. 文本提交与 Rime 消息处理 (Text Commitment & Rime Logic)
    public void commitText(CharSequence text) {
        commitText(text, true);
    }

    /**
     * @param checkDict 是否触发词组提醒。true = 逐字打字路径（Rime 提交 / 按键提交）；
     *                  false = 整段提交路径（语音识别结果、剪贴板粘贴等）——整句里
     *                  出现词组是正常的，不需要提醒，不区分会乱报。
     */
    public void commitText(CharSequence text, boolean checkDict) {
        commitText(text, checkDict, null);
    }

    /**
     * @param rawInput 这次上屏实际敲的键串（{@link Rime#getLastRawInput()}）。
     *                 用于判断"打的是简码还是全码"——用简码上屏时不再提示同一条简码。
     *                 null / 空 = 未知（非按键路径），按全码处理。
     */
    public void commitText(CharSequence text, boolean checkDict, String rawInput) {
        if (TextUtils.isEmpty(text)) return;
        clearDeleteHistory();
        lastCommittedText = text;
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) ic.commitText(text, 1);
        recordTypingSpeed(text);
        // ★ 2026-11-01 打字统计：正常上屏计入字数/提交次数
        // ★ 2026-11-21 修正码长口径：分子 = 这次**实际敲的编码键 + 选字键**，
        //   分母 = 本次上屏的汉字数。旧实现拿「a~z 按键总数 ÷ 历史累计字数」，
        //   分子是本版才开始记的、分母是几万字的历史累计 ⇒ 算出 0.5 这种不可能的值
        //   （一码一字也至少是 1.0）。现在分子分母同一次上屏，比值必然 ≥ 1。
        int codeLen = 0;
        int selectCost = 0;
        boolean firstPick = true;
        try {
            // ⚠️ 不能用 rawInput 是否为空当门槛：自动上屏（码表唯一）那一刻码串已经被清空，
            //   拿它做判断会把「自动上屏」整批丢掉，而它们恰恰是最典型的首选上屏。
            //   这里只看「上次上屏以来敲了几个字母」。
            codeLen = mCodeKeys;
            if (codeLen > 0) {
                // 选字消耗：空格/数字/;',./ 选重都只是一次触摸 ⇒ 1 键
                selectCost = mPendingSelectCost > 0 ? mPendingSelectCost : 1;
                // ★ 首选判定：只用按键层面记录的 mPendingSelectFirst。
                //   选重键（数字 2~9/0、; ' , . /）和点候选栏第 2 个及以后，都会在
                //   noteTypingKey / selectCandidate 里把它翻成 false。
                //   ⚠️ 不再用 isNonFirstCandidate() 反查候选列表 —— paging_mode 下
                //      那套缓存恒为空，反查永远返回首选（实测 nonFirstSelects 一直 0）。
                firstPick = mPendingSelectFirst;
            }
        } catch (Exception ignored) {
        }
        mCodeKeys = 0;
        mPendingSelectCost = 0;
        mPendingSelectFirst = true;
        try {
            TypingStats.get(this).onCommit(text, false, codeLen, selectCost, firstPick);
        } catch (Exception ignored) {
        }
        if (checkDict) checkDictHint(text, rawInput);
        // ★ 2026-12-01：移除 11-21 的 stats_debug.txt 临时诊断写盘（日志太多，用户要求清理）
    }

    /**
     * ★ 2026-11-01 打字统计：粘贴性质上屏（剪贴板点选、词库/面板提交）。
     * 只把文本送进输入框，**不计入**打字字数与提交次数，也不更新速度。
     * 主题脚本（clip.lua / clip_paste.lua）应改调本方法而非 {@link #commitText(CharSequence)}。
     */
    public void commitTextAsPaste(CharSequence text) {
        if (TextUtils.isEmpty(text)) return;
        clearDeleteHistory();
        lastCommittedText = text;
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) ic.commitText(text, 1);
        // ★ 2026-11-21：粘贴字数单独统计（不算打字字数，但统计页要显示「粘贴 N 字」）
        try { TypingStats.get(this).onPaste(text); } catch (Exception ignored) {}
    }

    /**
     * ★ 2026-10-19 本地定制：词组提醒 —— 逐字上屏的字刚好是方案词库里的词组时，
     * 工具栏浮动提示一下（纯提示、不改文字）。查词在内存 Map 上做（微秒级）；
     * 首次触发时异步加载词库（中文2 自定义 rime 目录下的 *.dict.yaml，有缓存秒开）。
     * 详见 DictHint；设置页「词组提醒」可关。
     */
    private void checkDictHint(CharSequence text, String rawInput) {
        DictHint hint = DictHint.get(this);
        if (hint == null) return;
        hint.check(text == null ? null : text.toString(), rawInput, words -> {
            if (words == null || words.isEmpty()) return;
            final Handler h = getHandler();
            if (h == null || mRootInputView == null) {
                android.util.Log.w("DictHintUi", "post 失败: handler=" + (h == null ? "null" : "ok")
                        + " rootView=" + (mRootInputView == null ? "null" : "ok"));
                return;
            }
            h.post(() -> mRootInputView.showDictHint(words));
        });
    }

    // ══════════════════════════════════════════════════════════════════════════
    // ★★ 2026-10-27 本地定制：短信验证码一键填入
    //   链路：SmsCodeReader（READ_SMS + ContentObserver）→ TrimeService.onSmsCode
    //        → ToolbarView 验证码条 → 点击 → fillSmsCode → commitText
    //   只在「像验证码框」的输入框里工作，其余场景完全静默（不挂监听、不查库）。
    // ══════════════════════════════════════════════════════════════════════════

    /** hint / label 里出现这些词就认为是验证码框（英文按小写匹配）。 */
    private static final String[] CODE_HINT_WORDS = {
            "验证码", "校验码", "确认码", "动态码", "短信密码", "验证代码",
            "code", "otp", "captcha", "verify", "verification",
    };

    /**
     * 当前输入框是否像「验证码框」。
     *
     * <p>判定刻意宽松：**数字/电话类输入框一律算**。原因很实际 ——
     * 绝大多数 App 的验证码框既不写 hint 也不写 label，只看关键词会漏掉九成；
     * 而误判的代价很小（只是多挂一个 ContentObserver，且只有 10 分钟内收到过
     * 验证码短信时才会真的冒出提示条），漏判的代价是功能等于没有。
     */
    static boolean isCodeField(EditorInfo ei) {
        if (ei == null) return false;
        int cls = ei.inputType & InputType.TYPE_MASK_CLASS;
        int vari = ei.inputType & InputType.TYPE_MASK_VARIATION;
        boolean numeric = cls == InputType.TYPE_CLASS_NUMBER
                || cls == InputType.TYPE_CLASS_PHONE;
        // 密码类变体也常是验证码框：很多 App 用 password 类型收 OTP，inputType 既不是 NUMBER 也无 hint，
        // 若不认就会整功能失效（实测某次打开输入框 inputType=0x0 hint=null 即为此类）。
        boolean passwordish = (cls == InputType.TYPE_CLASS_TEXT
                && (vari == InputType.TYPE_TEXT_VARIATION_PASSWORD
                    || vari == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    || vari == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))
                || (cls == InputType.TYPE_CLASS_NUMBER
                    && vari == InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        StringBuilder sb = new StringBuilder();
        if (ei.hintText != null) sb.append(ei.hintText).append(' ');
        if (ei.label != null) sb.append(ei.label).append(' ');
        if (ei.fieldName != null) sb.append(ei.fieldName);
        String hint = sb.toString().toLowerCase(java.util.Locale.ROOT);
        if (!hint.isEmpty()) {
            for (String w : CODE_HINT_WORDS) {
                if (hint.contains(w)) return true;
            }
        }
        return numeric || passwordish;
    }

    /**
     * ★ 2026-10-27：监听健康自检（IME 启动 / 进验证码框时都调）。
     * 授权了就确保在前台常驻 + 申请电池白名单（只问一次），未连上就后台请求系统重绑。
     * 不再卡「!isConnected」——之前监听刚装完是连着的，白名单提示因此从未弹出，vivo 几分钟内杀掉监听。
     */
    private void ensureSmsListenerHealth() {
        if (!KeyboardPrefs.smsCodeFill()) return;
        if (!SmsNotificationListener.isEnabled(this)) return;
        if (!SmsNotificationListener.isConnected()) {
            SmsNotificationListener.reconnect(this);
        }
        if (!KeyboardPrefs.batteryExemptRequested()) {
            KeyboardPrefs.markBatteryExemptRequested();
            try {
                Intent it = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                it.setData(Uri.parse("package:" + getPackageName()));
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(it);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 每次 {@code onStartInput} / {@code onStartInputView} 各调一次：决定要不要挂监听 / 要不要引导授权。 */
    private void updateSmsCodeState(EditorInfo ei) {
        boolean want = KeyboardPrefs.smsCodeFill() && isCodeField(ei);
        android.util.Log.i("SmsCode", "updateSmsCodeState: want=" + want
                + " inputType=0x" + Integer.toHexString(ei == null ? -1 : ei.inputType)
                + " hint=" + (ei == null || ei.hintText == null ? "null" : ei.hintText)
                + " rootView=" + (mRootInputView == null ? "null" : "ok"));
        mIsCodeField = want;
        if (!want) {
            dismissSmsCodeBar();
            SmsCodeReader.get().stop();
            return;
        }
        // ★ 有通知通道（无障碍 / 通知监听）时，完全不再跑 READ_SMS 读库扫描：
        //   vivo 在 provider 层过滤掉验证码短信，读库永远查不到，每进一次验证码框就白查一遍
        //   （实测 3728 行）。通知通道在短信到达时就 cacheCode() 了，这里直接取缓存即可。
        //   这同时修掉一个隐性 bug：a11y 本身不需要 READ_SMS 权限，旧逻辑却先判 READ_SMS、
        //   没权限就 return，导致「只开无障碍、没给读短信」的用户整功能失效。
        boolean a11yOn = SmsAccessibilityService.isEnabled(this);
        boolean listenerOn = SmsNotificationListener.isEnabled(this)
                && SmsNotificationListener.isConnected();
        SmsCodeReader.Sms hit;
        if (a11yOn || listenerOn) {
            SmsCodeReader.get().stop();                       // 确保不残留 ContentObserver
            hit = SmsCodeReader.getCached(SmsCodeReader.MAX_AGE_MS);
        } else {
            // 两个通知通道都不可用 → 退回归读库（非 vivo 机型有效），并引导去开无障碍
            if (!SmsCodeReader.isPermitted(this)) {
                // 没权限：只在第一次进验证码框时引导一次，不反复打扰
                if (!KeyboardPrefs.smsGuideShown()) {
                    KeyboardPrefs.markSmsGuideShown();
                    postShowSmsCode(null);
                }
                return;
            }
            ensureSmsListenerHealth();
            postShowListenerGuide();
            SmsCodeReader.get().start(this, mSmsListener);
            // 「短信先到、用户之后才点验证码框」：那时 observer 还没注册，主动查一次
            hit = SmsCodeReader.get().poll();
            if (hit == null) hit = SmsCodeReader.getCached(SmsCodeReader.MAX_AGE_MS);
        }
        if (hit != null) {
            postShowSmsCode(hit.code);
        } else {
            dismissSmsCodeBar();
        }
    }

    /** {@link SmsCodeReader} 的回调（主线程）。 */
    void onSmsCode(SmsCodeReader.Sms sms) {
        if (sms == null) return;
        // 先缓存 —— 通知通道常常在「用户还没点到验证码框」时就到了
        SmsCodeReader.cacheCode(sms.code);
        if (!mIsCodeField) return;
        if (!KeyboardPrefs.smsCodeFill()) return;
        // 两条通道（读库 / 通知监听）可能同时命中同一条短信，同一个码只弹一次
        if (sms.code.equals(mLastShownCode)) return;
        mLastShownCode = sms.code;
        postShowSmsCode(sms.code);
    }

    private void postShowSmsCode(final String code) {
        final Handler h = getHandler();
        if (h == null) return;
        h.post(() -> {
            if (mRootInputView != null) {
                mRootInputView.showSmsCode(code);
                return;
            }
            // 第一次弹键盘时 onStartInput 早于 onCreateInputView，view 还是 null ——
            // 别把这次显示丢掉，隔 300ms 再试一次（view 建好就有地方挂了）。
            h.postDelayed(() -> {
                if (mRootInputView != null) mRootInputView.showSmsCode(code);
            }, 300);
        });
    }

    /** 监听被系统杀掉时的恢复引导（点击胶囊跳通知使用权设置页）。 */
    private void postShowListenerGuide() {
        final Handler h = getHandler();
        if (h == null) return;
        h.post(() -> {
            if (mRootInputView != null) {
                mRootInputView.showListenerGuide();
                return;
            }
            h.postDelayed(() -> {
                if (mRootInputView != null) mRootInputView.showListenerGuide();
            }, 300);
        });
    }

    private void dismissSmsCodeBar() {
        final Handler h = getHandler();
        if (h == null || mRootInputView == null) return;
        h.post(() -> mRootInputView.dismissSmsCode());
    }

    /**
     * 把验证码上屏（由工具栏验证码条点击触发）。
     *
     * <p>{@code checkDict=false}：整段数字不该触发词组提醒。
     */
    public void fillSmsCode(String code) {
        if (TextUtils.isEmpty(code)) return;
        android.util.Log.i("SmsCode", "fill: " + code);
        commitText(code, false);
    }

    /**
     * ★ 2026-10-17：记录一次上屏，用于统计打字速度。
     * <p>
     * 算法与中文1（trime_pro）完全一致，只把「速度写到候选提示码」改成「写到工具栏收起键」：
     * <ul>
     *   <li>停顿 &gt; 30 秒 ⇒ 用「平均每字耗时」当新起点，旧数据不拖累；</li>
     *   <li>距上次上屏 &lt; 5 秒且本次 &lt; 6 字 ⇒ 计入（长句/整段粘贴不算打字）；</li>
     *   <li>速度 = 60000 / (累计耗时 / 累计字数)，即字/分钟。</li>
     * </ul>
     */
    private void recordTypingSpeed(CharSequence text) {
        long now = System.currentTimeMillis();
        if (now - mSpeedLastTime > 30 * 1000 && mSpeedCharSum > 0) {
            mSpeedLastTime = now - mSpeedTimeSum / mSpeedCharSum;
            mSpeedTimeSum = mSpeedTimeSum / mSpeedCharSum;
            mSpeedCharSum = 1;
        }
        if (now - mSpeedLastTime < 5 * 1000 && text.length() > 0 && text.length() < 6) {
            mSpeedTimeSum += now - mSpeedLastTime;
            mSpeedCharSum += text.length();
            mSpeedTotalChars += text.length();
            mSpeedCommitCount++;
        }
        mSpeedLastTime = now;
        updateSpeedText();
    }

    /** 打字速度（字/分钟）。返回 0 表示样本还不够，界面不显示。 */
    public int getSpeed() {
        if (mSpeedCommitCount < 4 || mSpeedCharSum < 4 || mSpeedTotalChars < 32) return 0;
        try {
            return (int) (60 * 1000 / ((double) mSpeedTimeSum / mSpeedCharSum));
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 把当前速度刷到工具栏（收起键 ▽ 上）。
     *
     * <p>★ 2026-10-20 修：本方法由 {@link #recordTypingSpeed} 调用，而那条链的入口是
     * {@link #handleRimeMessage} —— 它跑在 {@code RimeDispatcher} 的单线程 executor 上
     * （{@code Rime.processKey → withRimeContext → dispatcher.submit}，logcat 里
     * tid 是 9623 而不是主线程 9532），**不是** UI 线程。
     *
     * <p>以前这里直接 {@code setText}，会触发 {@code CalledFromWrongThreadException}，
     * 又被下面的 {@code catch (Exception ignored)} 吃掉 ⇒ 症状是「速度数字永远不刷新」，
     * 而不是崩溃，几乎没法从日志发现。
     *
     * <p>现在统一 post 到主线程再碰 View —— 与 {@link #checkDictHint} 的做法保持一致。
     */
    private void updateSpeedText() {
        final int speed = getSpeed();
        final Handler h = getHandler();
        if (h == null) return;
        h.post(() -> {
            try {
                if (mRootInputView != null) mRootInputView.setTypingSpeed(speed);
            } catch (Exception ignored) {
                // 输入法还没初始化完 / 工具栏未建 ⇒ 下一轮状态刷新会再刷
            }
            // ★ 2026-11-21：把速度样本喂给统计（最快速度 / 当前速度）。主线程，安全。
            try {
                TypingStats.get(this).onSpeed(speed);
            } catch (Exception ignored) {
            }
        });
    }

    public void commitTextAndClearComposition(CharSequence text) {
        // ★ 2026-10-29：点候选上屏也走这条路（不经过 onEvent）——
        //   语音下划线还挂着时同样要先把语音定稿，否则整段 composing 被替换成这个词。
        finishVoiceOnUserInput();
        commitText(text, true, mRime.getLastRawInput());
        mRime.clearComposition();
    }

    private boolean commitText() {
        if (isComposing()) {
            String text = mRime.getComposingText();
            if (!TextUtils.isEmpty(text)) {
                commitText(text);
            }
            mRime.clearComposition();
        }
        return false; // 原有逻辑返回 false
    }

    private boolean onRimeKey(int[] event) {
        return onRimeKey(event, true);
    }

    /** ★ 2026-12-01 实体键盘：virtual=false 表示来自外接键盘的按键。 */
    private boolean onRimeKey(int[] event, boolean virtual) {
        if (event[0] == RimeKey_VoidSymbol)
            return false;
        boolean ret = mRime.processKey(event[0], event[1], virtual);
        // ★ 2026-10-25：这条日志以前是无条件的，release 包也执行 —— 每次按键一次 Log.w
        //   （字符串拼接 + logd socket 写入），而且是**主线程同步路径**上的开销。
        if (BuildConfig.DEBUG) Log.w(TAG, "onRimeKey: " + ret);
        //commitText();
        return ret;
    }

    /** Switcher 使用临时 .default schema；有菜单时不能当成"无方案"（对应上游 0.9.6 新增）。 */
    public boolean isRimeSwitcherMenu() {
        if (mRime == null || !mRime.isReady() || !Rime.hasMenu()) return false;
        RimeProto.Status status = mRime.getStatusCached();
        return status != null && ".default".equals(status.getSchemaId());
    }


    private boolean composeEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        if (keyCode == KeyEvent.KEYCODE_MENU) return false; //不處理Menu鍵
        if (keyCode >= Key.getSymbolStart()) return false; //只處理安卓標準按鍵
        if (event.getRepeatCount() == 0 && KeyEvent.isModifierKey(keyCode)) {
            boolean ret =
                    onRimeKey(
                            Event.getRimeEvent(
                                    keyCode, event.getAction() == KeyEvent.ACTION_DOWN ? 0 : Rime.META_RELEASE_ON));
            if (isComposing()) setCandidatesViewShown(canCompose); //藍牙鍵盤打字時顯示候選欄
            return ret;
        }
        if (!canCompose || Rime.isVoidKeycode(keyCode)) return false;
        if (BuildConfig.DEBUG) android.util.Log.w(TAG, "onKeyDown:4 " + keyCode);
        return true;
    }

    public void onRelease(int keyCode) {
        if (BuildConfig.DEBUG) android.util.Log.i(TAG, "onRelease: " + keyCode);
        if (keyUpNeeded) {
            onRimeKey(Event.getRimeEvent(keyCode, Rime.META_RELEASE_ON));
        }
    }

    /** 实体按键配对 id：同一设备同一键的按下/抬起共享一个 id。 */
    private static long hardwareKeyId(KeyEvent event) {
        return ((long) event.getDeviceId() << 32) | (event.getKeyCode() & 0xffffffffL);
    }

    private boolean canHandleHardwareKey(int keyCode) {
        if (!isActive() || !mInputSessionActive || !canCompose || mRime == null || !mRime.isReady()) return false;
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode >= Key.getSymbolStart() || Rime.isVoidKeycode(keyCode)) return false;
        return true;
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // ★ 2026-12-01 实体键盘：先观察设备，再按配对机制送进 Rime。
        // ★ 2026-12-19：实体键盘 MENU 也走本地老菜单（SwitchBoard）
        if(isActive()&&keyCode==KeyEvent.KEYCODE_MENU){if(event.getRepeatCount()==0)toggleSwitchBoard();mConsumedHardwareKeys.add(hardwareKeyId(event));return true;}
        if(isActive()&&mRootInputView!=null&&(keyCode==KeyEvent.KEYCODE_BACK||keyCode==KeyEvent.KEYCODE_ESCAPE)
                &&mRootInputView.menuBack()){mConsumedHardwareKeys.add(hardwareKeyId(event));return true;}
        if (isActive()) observeHardwareKeyboard(event);
        if (!canHandleHardwareKey(keyCode)) {
            // 保留本地原有的 DPAD_CENTER 兜底（在未进入输入会话时也能选字/回车）。
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                try {
                    if (Rime.isComposing()) {
                        selectCandidate(Rime.getHighlightRimeCandidate());
                        return true;
                    } else {
                        onKey(KeyEvent.KEYCODE_ENTER, 0);
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
            return super.onKeyDown(keyCode, event);
        }
        if (keyCode != KeyEvent.KEYCODE_BACK) {
            mHardwareInput = true;
            mHardwareBarDismissed = false;
        }
        long id = hardwareKeyId(event);
        boolean handled;
        if (KeyEvent.isModifierKey(keyCode)) {
            // 修饰键只处理一次，避免原 composeEvent + onKeyEvent 重复发送。
            if (event.getRepeatCount() != 0)
                return mConsumedHardwareKeys.contains(id) || super.onKeyDown(keyCode, event);
            mHardwareReleaseKeys.put(id, keyCode);
            handled = onRimeKey(Event.getRimeEvent(keyCode, 0), false);
        } else if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER && Rime.isComposing()) {
            selectCandidate(Rime.getHighlightRimeCandidate());
            handled = true;
        } else {
            handled = onKeyEvent(event);
        }
        if (handled && event.getRepeatCount() == 0) mConsumedHardwareKeys.add(id);
        scheduleHardwareCandidates();
        return handled || mConsumedHardwareKeys.contains(id) || super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        long id = hardwareKeyId(event);
        Integer releaseKey = mHardwareReleaseKeys.remove(id);
        boolean consumed = mConsumedHardwareKeys.remove(id);
        if (releaseKey != null && isActive() && mInputSessionActive && mRime != null && mRime.isReady()) {
            onRimeKey(Event.getRimeEvent(releaseKey, Rime.META_RELEASE_ON), false);
            scheduleHardwareCandidates();
        }
        // 若按下未被输入法消费，抬起也必须交还应用。
        if (consumed) return true;
        return super.onKeyUp(keyCode, event);
    }

    /**
     * 處理實體鍵盤事件
     *
     * @param event {@link KeyEvent 按鍵事件}
     * @return 是否成功處理
     */
    private boolean onKeyEvent(KeyEvent event) {
        //Log.info("onKeyEvent=" + event);
        int keyCode = event.getKeyCode();

        // ★ 2026-10-29：硬件键盘同样 —— 语音下划线还挂着时敲任何键，先定稿，
        //   否则下面 commitText 会把整段 composing 替换成这一个字符。
        finishVoiceOnUserInput();

        boolean ret = true;
        keyUpNeeded = isComposing();

        if (!isComposing()) {
            if (keyCode == KeyEvent.KEYCODE_DEL
                    || keyCode == KeyEvent.KEYCODE_ENTER
                    || keyCode == KeyEvent.KEYCODE_ESCAPE
                    || keyCode == KeyEvent.KEYCODE_BACK) {
                return false;
            }
        }/* else if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (mCandidatesViewShown || mInputViewShown)
                keyCode = KeyEvent.KEYCODE_ESCAPE; //返回鍵清屏
            else
                return false;
        }*/

        if (event.getAction() == KeyEvent.ACTION_DOWN
                && event.isCtrlPressed()
                && event.getRepeatCount() == 0
                && !KeyEvent.isModifierKey(keyCode)) {
            if (handleAction(keyCode, event.getMetaState())) return true;
        }

        int c = event.getUnicodeChar();
        String s = String.valueOf((char) c);
        int mask = 0;
        int i = Event.getClickCode(s);
        if (i > 0) {
            keyCode = i;
        } else { //空格、回車等
            mask = event.getMetaState();
        }
        ret = handleKey(keyCode, mask, false);
        if (BuildConfig.DEBUG) android.util.Log.w(TAG, "onKeyDown:3 " + keyCode + ret);
        if (isComposing()) setCandidatesViewShown(canCompose); //藍牙鍵盤打字時顯示候選欄
        return ret;
    }


    private int idx = 0;

    private void handleRimeMessage(RimeMessage<?> message) {
        // ★ 2026-10-25：这条以前也是无条件的，而且比上面那条更贵 ——
        //   ① 每次按键会走 5 条消息（commit / composition / candidate / status），全部打一遍；
        //   ② message.getData() 里是候选数组 / Context 对象，toString() 要拼一长串；
        //   ③ 它跑在 Rime 线程，而**主线程正在 RimeDispatcher.submit().get() 上同步等它**
        //      ⇒ 日志开销 100% 计进按键延迟。实测这是「按下去出字慢」的可观组成部分。
        if (!isActive()) return;
        scheduleCloudInput();
        if (BuildConfig.DEBUG)
            Log.w("rime", "handleRimeMessage:1 " + message.getClass() + ":" + message.getData());
        if (message instanceof RimeMessage.CommitTextMessage) {
            commitText(((RimeMessage.CommitTextMessage) message).data.getText(),
                    true, mRime.getLastRawInput());
        } else if (message instanceof RimeMessage.SchemaMessage) {
            String schemaId = ((RimeMessage.SchemaMessage) message).getData().getId();
            mRootInputView.setSchema(schemaId);
            // ★ 2026-11-21：统计页「各输入方式」要按方案分桶，这里同步一次当前方案
            try {
                TypingStats.get(this).setSchemaId(schemaId);
            } catch (Exception ignored) {
            }
            // 切方案：通知词组提醒按新方案的词库在后台重载（主线程零阻塞）
            DictHint.get(this).onSchemaChanged();
        } else if (message instanceof RimeMessage.DeployMessage) {
            RimeMessage.DeployMessage msg = (RimeMessage.DeployMessage) message;
            if (msg.getData() == RimeMessage.DeployMessage.State.Success) {
                idx = 0;
                // 重新部署后词库文件可能变了：作废节流、后台重载
                DictHint.get(this).onSchemaChanged();
                //setKeyboard(Rime.getCurrentRimeSchema());
                //Log.w(TAG, "handleRimeMessage:getCurrentRimeSchema " + Rime.getCurrentRimeSchema());
                mHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (idx++ > 20)
                            return;
                        //Log.w(TAG, "handleRimeMessage:getCurrentRimeSchema " + Rime.getCurrentRimeSchema());
                        if (TextUtils.isEmpty(Rime.getCurrentRimeSchema())) {
                            mHandler.postDelayed(this, 10);
                        } else {
                            mRootInputView.setSchema(Rime.getCurrentRimeSchema());
                        }
                    }
                }, 10);
            }
        } else if (message instanceof RimeMessage.CompositionMessage) {
            updateComposing(((RimeMessage.CompositionMessage) message).getData());
        } else if (message instanceof RimeMessage.CandidateListMessage) {
            // ★ 2026-11-21：先缓存候选文本，再刷 UI —— 首选率要靠它反查位置
            cacheCandidateTexts(((RimeMessage.CandidateListMessage) message).getData());
            updateCandidate();
        } else if (message instanceof RimeMessage.CandidateMenuMessage) {
            updateCandidate();
        } else if (message instanceof RimeMessage.OptionMessage) {
            if (!mRime.isReady()) return;
            RimeMessage.OptionMessage.Data data = ((RimeMessage.OptionMessage) message).getData();
            // Native 通知可能来自工作线程。UI 只异步处理，不能在回调里等待 Rime。
            mHandler.post(() -> {
                if (!isActive() || !mRime.isReady()) return;
                mRootInputView.refreshMenu();
                if ("ascii_mode".equals(data.getOption())) {
                    mRootInputView.setAsciiMode(Rime.getRimeOption("ascii_mode"));
                    updateRimeOption();
                } else if ("small_mode".equals(data.getOption())) {
                    // 同步本地缓存：之后 isSmallMode() 不再打 JNI（见 Config.refreshRimeOptions 注释）
                    Config.setCachedOption("small_mode", data.isValue());
                    mRootInputView.setSmallMode(data.isValue());
                } else if ("float_mode".equals(data.getOption())) {
                    Config.setCachedOption("float_mode", data.isValue());
                    mRootInputView.setFloatMode(data.isValue());
                } else if ("zidian".equals(data.getOption())) {
                    // ★ 2026-11-21：释义开关。开/关都影响候选栏是否画 comment（释义改由浮层显示），
                    //   必须重 bind 一次，否则字间距不会立刻恢复/收紧。
                    Config.setZidianMode(data.isValue());
                    updateCandidate();
                } else {
                    updateRimeOption();
                }
            });
        } else if (message instanceof RimeMessage.StatusMessage) {
            RimeProto.Status status = ((RimeMessage.StatusMessage) message).getData();
            updateStatus(status);
        }
    }

    private boolean mComposing;
    // 1. 复用 Runnable，避免 GC 压力
    private final Runnable mStatusRunnable = new Runnable() {
        @Override
        public void run() {
            // 在执行时再次获取最新的状态，确保 UI 与数据同步
            boolean isComp = mComposing;
            showToolbarView(!isComp);
            // ★ 2026-10-17：工具栏每次出现前刷一次速度（工具栏刚被懒创建时也能补上）
            updateSpeedText();
            mRootInputView.invalidateComposingKeys();
        }
    };

    private void updateStatus(RimeProto.Status status) {
        boolean isComposing = status.isComposing();

        // 2. 状态预判：如果状态没变，直接拦截，不往主线程 post 消息
        if (mComposing == isComposing) {
            return;
        }

        // 3. 更新状态变量（放在 post 之前）
        mComposing = isComposing;

        // 4. 防抖处理：撤回旧任务，确保队列里只有一个最新的状态切换任务
        mHandler.removeCallbacks(mStatusRunnable);

        // 5. 延迟/异步执行
        // 如果对实时性要求极高，用 post；如果怕连续抖动，用 postDelayed(mStatusRunnable, 10)
        mHandler.post(mStatusRunnable);
    }

    private void updateComposing(RimeProto.Context.Composition data) {
        if (mShowComposingText)
            setComposingText(data.getPreedit());

        if (inlinePreedit != InlineModeType.INLINE_NONE) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    String s = null;
                    switch (inlinePreedit) {
                        case INLINE_PREVIEW:
                            s = data.getCommitTextPreview();
                            break;
                        case INLINE_COMPOSITION:
                            s = data.getPreedit();
                            break;
                        case INLINE_INPUT:
                            s = Rime.getRimeRawInput();
                            break;
                    }
                    if (s == null) s = "";
                    InputConnection ic = getCurrentInputConnection();
                    if (ic != null) {
                        CharSequence cs = ic.getSelectedText(0);
                        if (cs == null || !TextUtils.isEmpty(s)) ic.setComposingText(s, 1);
                    }
                }
            });
        }
    }


    public void updateComposing(String type) {
        String s = null;
        switch (type) {
            case "preview":
                s = mRime.getComposingText();
                break;
            case "composition":
                s = mRime.getCompositionCached().getPreedit();
                break;
            case "input":
                s = Rime.getRimeRawInput();
                break;
            default:
                return;
        }
        if (s == null) s = "";
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            CharSequence cs = ic.getSelectedText(0);
            if (cs == null || !TextUtils.isEmpty(s)) ic.setComposingText(s, 1);
        }
    }

    public void updateComposing() {
        if (inlinePreedit != InlineModeType.INLINE_NONE) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    String s = null;
                    switch (inlinePreedit) {
                        case INLINE_PREVIEW:
                            s = mRime.getComposingText();
                            break;
                        case INLINE_COMPOSITION:
                            s = mRime.getCompositionCached().getPreedit();
                            break;
                        case INLINE_INPUT:
                            s = Rime.getRimeRawInput();
                            break;
                    }
                    if (s == null) s = "";
                    InputConnection ic = getCurrentInputConnection();
                    if (ic != null) {
                        CharSequence cs = ic.getSelectedText(0);
                        if (cs == null || !TextUtils.isEmpty(s)) ic.setComposingText(s, 1);
                    }
                }
            });
        }
    }


    @Override
    public void onUpdateCursorAnchorInfo(CursorAnchorInfo cursorAnchorInfo) {
        mRootInputView.onUpdateCursorAnchorInfo(cursorAnchorInfo);
    }

    @Override
    public void onUpdateSelection(
            int oldSelStart,
            int oldSelEnd,
            int newSelStart,
            int newSelEnd,
            int candidatesStart,
            int candidatesEnd) {
        super.onUpdateSelection(
                oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd);
        if ((candidatesEnd != -1) && ((newSelStart != candidatesEnd) || (newSelEnd != candidatesEnd))) {
            //移動光標時，更新候選區
            if ((newSelEnd < candidatesEnd) && (newSelEnd >= candidatesStart)) {
                int n = newSelEnd - candidatesStart;
                mRime.setRimeCaretPos(n);
                updateComposing();
            }
        }
        if ((candidatesStart == -1 && candidatesEnd == -1) && (newSelStart == 0 && newSelEnd == 0)) {
            //上屏後，清除候選區
            escape();
        }
        mCurrSelEnd = newSelEnd;
        mCurrSelStart = newSelStart;
        // ★★ 2026-12-15：豆包「detect drift」同款 —— 语音 composing 活跃时，
        //   用户/App 把光标挪离我们写的区域 ⇒ 点光标 = 定稿上屏 + 结束语音（立即恢复音量）。
        //   {@link #markVoiceWrite()} 置位的下一帧算「我们的写入」，其余 = 用户/App 动光标。
        //   窗口兜底：写一次 composing 可能引出多帧回调，落在窗口内的一并算我们的。
        if (voiceComposingActive() && mSpeech != null && mSpeech.isBusy()) {
            boolean ours = mVoiceExpectNextSelection;
            mVoiceExpectNextSelection = false;
            long dt = android.os.SystemClock.uptimeMillis() - mVoiceLastWriteAt;
            if (!ours && dt > VOICE_DRIFT_WINDOW_MS) {
                notifyVoiceCursorMoved();
            }
        }
        previousIdx = 0;
        nextIdx = 0;
    }


    // 7. 视图状态管理与更新 (View State Management)

    /**
     * ★ 2026-10-28 本地定制：定时换主题的「到点动作」。
     *
     * <p>键盘一直开着、跨过 20:00 这种切换点时没人调 {@link #onStartInputView}，
     * 所以必须自己排一个闹钟。这里用的是 {@link Handler#postDelayed}（不唤醒休眠），
     * 够用：设备睡过去的话，下次亮屏弹键盘时 {@link ThemeSchedule#applyIfNeeded} 会补上。
     */
    private final Runnable mThemeScheduleTick = new Runnable() {
        @Override
        public void run() {
            try {
                ThemeSchedule.applyIfNeeded(TrimeService.this, true);
            } catch (Throwable e) {
                android.util.Log.w(TAG, "theme schedule tick: " + e);
            }
            scheduleThemeSwitch();   // 排下一个切换点
        }
    };

    /** 按当前配置把「下一次切换」的闹钟排上（未启用 / 两时间相同则不排）。 */
    public void scheduleThemeSwitch() {
        mHandler.removeCallbacks(mThemeScheduleTick);
        long delay = ThemeSchedule.millisToNextBoundary();
        if (delay <= 0) return;
        // +1s 余量：正好卡在边界毫秒上容易因为时钟抖动判成「还是旧时段」
        mHandler.postDelayed(mThemeScheduleTick, delay + 1000L);
        logTiming("theme schedule: next switch in " + (delay / 1000) + "s");
    }

    public void reloadTheme() {
        reloadTheme(false);
    }

    public void reloadTheme(boolean clearComposition) {
        if (!isActive() || mRootInputView == null) return;
        long t0 = System.currentTimeMillis();
        if (clearComposition && Rime.isComposing()) {
            onKey(KeyEvent.KEYCODE_ESCAPE, 0);
            mRime.clearComposition();
        }
        String theme = Config.getTheme();
        // ★ 2026-12-19：换主题=键盘 lua 全换，必须清缓存（老版本 setTheme 一直有，
        //   上游 AppearanceDialogSupport 的 reloadTheme 漏了 ⇒ 残留旧主题视图）
        InputView.clearCache();
        long t1 = System.currentTimeMillis();
        ThemeManager.loadTheme(theme);
        long t2 = System.currentTimeMillis();
        mRootInputView.setTheme(theme);
        long t3 = System.currentTimeMillis();
        logTiming("reloadTheme '" + theme + "': clear " + (t1 - t0)
                + "ms, loadTheme " + (t2 - t1) + "ms [lua " + ThemeManager.lastStyleLuaCost
                + "], rebuild " + (t3 - t2) + "ms, total " + (t3 - t0) + "ms");
    }

    public void reloadStyle() {
        if (!isActive() || mRootInputView == null) return;
        if (Rime.isComposing()) {
            onKey(KeyEvent.KEYCODE_ESCAPE, 0);
            mRime.clearComposition();
        }
        String style = Config.getStyle();
        ThemeManager.loadStyle(style);
        // ★★ 2026-12-19：这条是「主题与定制」换配色的入口（AppearanceDialogSupport → reloadStyle）。
        //   键盘视图是 InputView 的静态缓存，setKeyboard() 的 context/version 都**不含配色**，
        //   所以换色时 setKeyboard() 会直接命中缓存 return，字母键停留旧颜色。
        //   必须显式让缓存里的键原地 resolveStyle()（老的 setStyle(String) 路径一直有这一步，
        //   合并 1.0.7 新增 reloadStyle() 入口时漏掉了）。
        InputView.refreshCachedStyles();
        mRootInputView.setStyle(style);
    }

    public void setTheme(String theme) {
        if (Rime.isComposing()) {
            onKey(KeyEvent.KEYCODE_ESCAPE, 0);
            mRime.clearComposition();
        }
        // ★★ 2026-10-25：换主题 = 键盘 lua 文件全换，缓存里的 KeyboardView 结构已经不适用
        //   （配色切换只改颜色才复用；主题切换必须整块重建）。符号面板同理。
        InputView.clearCache();
        ThemeManager.setTheme(theme);
        mRootInputView.setTheme(theme);
        //setInputView(onCreateInputView());
        //showToolbarView(true);
    }

    public void setStyle(String theme) {
        long t0 = System.currentTimeMillis();
        if (Rime.isComposing()) {
            onKey(KeyEvent.KEYCODE_ESCAPE, 0);
            mRime.clearComposition();
        }
        ThemeManager.setStyle(theme);
        long t1 = System.currentTimeMillis();
        // ★★ 2026-10-25：先让缓存中的键盘视图原地换肤（不重建），
        //   接着 RootInputView 重建时会命中缓存直接 attach ⇒ 省掉 lua 解析和
        //   KeyView 重造（原来切配色卡一下的主因）。
        InputView.refreshCachedStyles();
        long t2 = System.currentTimeMillis();
        mRootInputView.setStyle(theme);
        long t3 = System.currentTimeMillis();
        logTiming("setStyle '" + theme + "': lua " + ThemeManager.lastStyleLuaCost
                + "ms, rekey " + (t2 - t1) + "ms [resolve " + InputView.lastResolveCost
                + ", pressed " + InputView.lastPressedCost + ", rebuild " + InputView.lastRebuildCost
                + "], rebuild " + (t3 - t2) + "ms, total " + (t3 - t0) + "ms");
        //setInputView(onCreateInputView());
    }

    /**
     * 计时落盘：vivo ROM 会过滤第三方 logcat，切配色这类一次性操作抓不到日志，
     * 所以 debug 包同时写一份到 files/setstyle.log
     * （读法：`adb exec-out run-as com.nirenr.trime cat files/setstyle.log`）。
     */
    private void logTiming(String msg) {
        android.util.Log.w(TAG, msg);
        if (!BuildConfig.DEBUG) return;   // release 包不落盘
        try {
            java.io.File f = new java.io.File(getFilesDir(), "setstyle.log");
            // 防止无限增长
            if (f.exists() && f.length() > 256 * 1024) f.delete();
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            w.write(System.currentTimeMillis() + "\t" + msg + "\n");
            w.close();
        } catch (Throwable ignore) {
        }
    }

    public void showExtractedCandidatesView(boolean b) {
        mRootInputView.showExtractedCandidatesView(b);
        mShowExtractedCandidatesView = b;
        //updateCandidate();
    }

    public void showSymbolsView(boolean b) {
        mRootInputView.showSymbolsView(b);
    }

    public RootInputView getRootView() {
        return mRootInputView;
    }

    public InputView getInputView() {
        return mRootInputView.getInputView();
    }

    public View getKeyboardView() {
        return mRootInputView.getInputView().getKeyboardView();
    }

    public CandidateView getCandidateView() {
        return mRootInputView.getCandidateView();
    }

    // ═══════════════════════════════════════════════════════════════
    // ★ 2026-11-21：候选释义浮层（Rime 的 zidian「字典/释义」开关联动）
    //   用户要求：打开释义开关 → 自动弹出浮层显示当前候选的完整释义；关掉 → 收起。
    //   挂接点见 SwitchBoard.toggle()（切 zidian 后调 setDefOverlay）。
    // ═══════════════════════════════════════════════════════════════
    private DefOverlay mDefOverlay;

    public void setDefOverlay(boolean on) {
        if (on) {
            if (mDefOverlay == null) mDefOverlay = new DefOverlay(this);
            mDefOverlay.show();
        } else if (mDefOverlay != null) {
            mDefOverlay.hide();
        }
    }

    public boolean isDefOverlayShowing() {
        return mDefOverlay != null && mDefOverlay.isShowing();
    }

    public void setClipboardSize(int size) {
        mClipboardSize = size;
    }

    /**
     * ★★ 2026-11-01 本地定制：当前 {@link #showCustomView} 里显示的是哪块面板。
     *
     * <p>主题脚本（scripts/clip.lua 等）用它实现「<b>再点一次同一个工具栏按钮 = 关闭面板</b>」：
     * 脚本一进来先问 {@link #getCustomViewTag()} 是不是自己，是就直接关掉返回，
     * 不再重建一遍面板（以前重建出来长得一模一样，用户以为「点了没反应」）。
     *
     * <p>空串 = 没有自定义面板（显示的是正常键盘）。
     */
    private String mCustomViewTag = "";

    /** ★ 2026-11-07：上一次 onStartInput 的包名，用于「换 app 才收起面板」。 */
    private String mLastInputPkg = "";

    /**
     * ★ 2026-11-07：面板/窗口生命周期落盘日志（vivo logcat 被吞，只能写文件）。
     * 路径：{@code Android/data/com.nirenr.trime/files/panel_debug.txt}。
     */
    public void panelLog(String s) {
        try {
            java.io.File dir = getExternalFilesDir(null);
            if (dir == null) return;
            java.io.File f = new java.io.File(dir, "panel_debug.txt");
            if (f.length() > 512 * 1024) f.delete();
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US);
            String line = fmt.format(new java.util.Date()) + " " + s + "\n";
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            w.write(line);
            w.close();
        } catch (Throwable ignored) {
        }
    }

    public String getCustomViewTag() {
        return mCustomViewTag == null ? "" : mCustomViewTag;
    }

    public void setCustomViewTag(String tag) {
        mCustomViewTag = tag == null ? "" : tag;
    }

    public void showCustomView(View keyboardView) {
        // 面板被关掉时自动清标识，脚本那边不用记着清
        if (keyboardView == null) mCustomViewTag = "";
        // ★ 2026-11-07：onStartInput 可能早于 onCreateInputView（mRootInputView 还是 null），
        //   这里必须挡住，否则「换 app 时清面板」会在首启时 NPE。
        if (mRootInputView == null) return;
        panelLog("showCustomView " + (keyboardView == null ? "null" : keyboardView.getClass().getSimpleName())
                + " tag=" + mCustomViewTag);
        // ★ 2026-11-05：自定义面板（剪贴板 clip.lua / 计算器 calc.lua / 编辑盘）一律**保留顶部
        //   candidate/toolbar 行**，只替换键盘区。这样打开面板时工具栏仍可见，
        //   且工具栏按钮（含再点一次同一个 = 关闭）能正常操作面板。
        mRootInputView.showCustomView(keyboardView, true);
    }

    /**
     * ★ 2026-11-05：编辑盘（{@link EditorPadView}）用。光标左右移 —— 走
     * {@code InputConnection.setSelection()}，避免 DPAD 事件在文本首/尾冒泡把焦点带走。
     *
     * @param delta -1 左移一格，+1 右移一格
     * @return true 表示已由本方法处理（含边界吞掉），false 表示回退原生键事件
     */
    public boolean editorMoveCursor(int delta) {
        // ★ 2026-12-15：编辑盘一动手（改字）就先把语音 composing 定稿保留，
        //   免得「点修改」时字还挂在下划线里被 App 整段替换掉。
        finishVoiceOnUserInput();
        return moveCursorBy(delta);
    }

    /**
     * ★ 2026-11-05：编辑盘「段首」—— 直接跳光标到文本最前（{@code setSelection(0)}）。
     * 不走 {@code KEYCODE_MOVE_HOME} keyevent：部分输入框（短信/聊天）不响应方向类 keyevent，
     * 实测「点了没反应」。setSelection 由编辑器自己 clamp，必生效。
     */
    public void editorMoveToStart() {
        finishVoiceOnUserInput();
        setSelectionTo(0);
    }

    /**
     * ★ 2026-11-05：编辑盘「段尾」—— 直接跳光标到文本最后（{@code setSelection(len)}）。
     */
    public void editorMoveToEnd() {
        finishVoiceOnUserInput();
        setSelectionTo(-1);
    }

    private void setSelectionTo(int pos) {
        clearDeleteHistory();
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        try {
            if (pos < 0) {
                ExtractedText et = ic.getExtractedText(new ExtractedTextRequest(), 0);
                int len = (et != null && et.text != null) ? et.text.length() : 0;
                ic.setSelection(len, len);
            } else {
                ic.setSelection(0, 0);
            }
        } catch (Exception e) {
            // 编辑器断开等异常，静默
        }
    }

    /**
     * ★ 2026-11-05：编辑盘用。给编辑器直接发 key 事件，<b>绕过 RIME 引擎</b> ——
     * 编辑盘只做文本编辑（光标/删除/回车/剪贴板/选择），不参与编码。
     * 组合键（如 Ctrl+C）用 {@code mask} 传 {@code KeyEvent.META_CTRL_ON} 等。
     */
    public void editorSendKey(int keyCode, int mask) {
        // ★ 2026-12-15：编辑盘任何按键（删除/回车/撤销/粘贴…）都先定稿语音 composing
        finishVoiceOnUserInput();
        // ★ 2026-12-23：编辑盘删除键同样记入删除历史（主键盘/编辑盘共用同一份，
        //   右滑恢复、左滑再删）；其它编辑动作会改文本/光标，清空历史。
        if (keyCode == KeyEvent.KEYCODE_DEL && mask == 0) {
            String deleted = captureDeleteTarget(getCurrentInputConnection());
            sendDownUpKeyEvents(keyCode, mask);
            if (deleted != null) rememberDeleted(deleted);
            return;
        }
        clearDeleteHistory();
        sendDownUpKeyEvents(keyCode, mask);
    }

    // ---- ★ 2026-12-23：删除历史（删除键右滑恢复 / 左滑再删） -------------------

    /** 清空删除历史（切换输入框、打字上屏、移动光标等时调用）。 */
    public void clearDeleteHistory() {
        if (!mDeleteHistory.isEmpty() || mDeleteHistoryRestored != 0) {
            mDeleteHistory.clear();
            mDeleteHistoryRestored = 0;
        }
    }

    /** 记下被删掉的一段文字。 */
    private void rememberDeleted(String deleted) {
        if (deleted == null || deleted.isEmpty()) return;
        // 之前右滑恢复过若干条：新的删除覆盖掉恢复尾巴，避免历史分叉。
        while (mDeleteHistoryRestored > 0 && !mDeleteHistory.isEmpty()) {
            mDeleteHistory.remove(mDeleteHistory.size() - 1);
            mDeleteHistoryRestored--;
        }
        mDeleteHistory.add(deleted);
        while (mDeleteHistory.size() > DELETE_HISTORY_MAX) mDeleteHistory.remove(0);
    }

    /** 取光标前即将被删掉的文字（选区优先；否则取 1 个 code point，emoji 不拆半）。 */
    private String captureDeleteTarget(InputConnection ic) {
        if (ic == null) return null;
        try {
            CharSequence sel = ic.getSelectedText(0);
            if (sel != null && sel.length() > 0)
                return sel.length() > 64 ? sel.subSequence(0, 64).toString() : sel.toString();
            CharSequence before = ic.getTextBeforeCursor(2, 0);
            if (before == null || before.length() == 0) return null;
            int len = before.length();
            char last = before.charAt(len - 1);
            if (Character.isLowSurrogate(last) && len >= 2
                    && Character.isHighSurrogate(before.charAt(len - 2)))
                return before.subSequence(len - 2, len).toString();
            return String.valueOf(last);
        } catch (Exception e) {
            return null;
        }
    }

    /** 删除键（无修饰、非组词）：照常删一个字，并记入删除历史。 */
    private void onDeleteKeyWithHistory(int mask) {
        String deleted = captureDeleteTarget(getCurrentInputConnection());
        boolean handled = handleKey(KeyEvent.KEYCODE_DEL, mask);
        if (!handled) {
            keyUpNeeded = false;
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL, mask);
        }
        if (deleted != null) rememberDeleted(deleted);
    }

    /** 右滑删除键：恢复一个被删掉的字符/串。 */
    public boolean deleteHistoryRestore() {
        if (mDeleteHistory.isEmpty() || mDeleteHistoryRestored >= mDeleteHistory.size()) return false;
        int idx = mDeleteHistory.size() - 1 - mDeleteHistoryRestored;
        String text = mDeleteHistory.get(idx);
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || TextUtils.isEmpty(text)) return false;
        try {
            ic.commitText(text, 1);
            mDeleteHistoryRestored++;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 左滑删除键：把刚恢复的字符再删掉；没有恢复过则正常删一个字。 */
    public boolean deleteHistoryRedo() {
        InputConnection ic = getCurrentInputConnection();
        if (mDeleteHistoryRestored > 0) {
            int idx = mDeleteHistory.size() - mDeleteHistoryRestored;
            String text = mDeleteHistory.get(idx);
            if (ic != null && !TextUtils.isEmpty(text)) {
                try {
                    ic.deleteSurroundingText(text.length(), 0);
                    mDeleteHistoryRestored--;
                    return true;
                } catch (Exception ignored) {
                }
            }
            return false;
        }
        if (ic == null) return false;
        onKey(KeyEvent.KEYCODE_DEL, 0);
        return true;
    }

    /**
     * ★ 2026-11-09：编辑盘删除键「上滑清空」—— 把输入框内容整段删光。
     * 用 setSelection(0,len) + commitText("")，而不是 Ctrl+A / DEL 键事件：
     * 组合键在部分输入框（短信/搜索）不响应，键事件还可能让焦点跑出输入框
     * （理由同 {@link #editorMoveToStart()}）。清空后一并复位编辑盘选区锚点。
     */
    public void editorClearAll() {
        // ★ 2026-12-15：语音 composing 先定稿再清空（幂等；用户主动清空语义不变）
        finishVoiceOnUserInput();
        clearDeleteHistory();
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        boolean batched = false;
        try {
            ic.finishComposingText();
            ExtractedText et = ic.getExtractedText(new ExtractedTextRequest(), 0);
            int len = (et != null && et.text != null) ? et.startOffset + et.text.length() : 0;
            // getExtractedText 对超长文本可能只给片段（partial* >= 0）。片段起始不在 0
            // 就说明前面还有内容，此时按长度清不干净 —— 退回「全选 + 覆盖为空」。
            boolean partial = et != null && (et.partialStartOffset >= 0 || et.partialEndOffset >= 0);
            ic.beginBatchEdit();
            batched = true;
            if (len > 0 && !partial) {
                ic.setSelection(0, len);
            } else if (!ic.performContextMenuAction(android.R.id.selectAll)) {
                return;     // 既拿不到全长、又不支持全选 ⇒ 不做破坏性操作
            }
            ic.commitText("", 1);
            mEditorSelAnchor = -1;
        } catch (Exception ignored) {
        } finally {
            if (batched) {
                try {
                    ic.endBatchEdit();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * ★★ 2026-11-01 本地定制：再点一次同一个「切键盘」键 = 回默认键盘。
     *
     * <p>上游 {@link InputView#setKeyboard} 第一句就是
     * {@code if (id.equals(mCurrentSchemaId)) return;} —— 已经在编辑键盘上再点「编辑键」，
     * 什么都不会发生，用户只能靠别的键逃出去。工具栏的编辑键 / 123 键都有这个毛病。
     *
     * <p>{@code .default / .next / .last} 这类是相对指令，不参与 toggle，原样透传。
     */
    public void toggleKeyboard(String id) {
        if (mRootInputView == null || TextUtils.isEmpty(id)) return;
        if (id.startsWith(".")) {
            setKeyboard(id);
            return;
        }
        InputView iv = mRootInputView.getInputView();
        String cur = iv == null ? "" : iv.getCurrentKeyboardId();
        setKeyboard(id.equals(cur) ? ".default" : id);
    }

    private void updateCandidate() {
        mRootInputView.updateCandidate();
    }

    /** 缓存当前候选列表的文本（首选率反查位置用）。 */
    private void cacheCandidateTexts(RimeMessage.CandidateListMessage.Data data) {
        try {
            CandidateItem[] arr = data == null ? null : data.getCandidates();
            if (arr == null || arr.length == 0) {
                mLastCandidates = new String[0];
                return;
            }
            String[] out = new String[arr.length];
            for (int i = 0; i < arr.length; i++) {
                out[i] = arr[i] == null ? "" : arr[i].getText();
            }
            mLastCandidates = out;
        } catch (Throwable ignored) {
            mLastCandidates = new String[0];
        }
    }

    /**
     * 这次上屏的文本是不是候选列表里「第 2 个及以后」的那一项。
     *
     * <p>只认**第一次出现**的位置：候选列表里偶尔会有重复文本，取最早那个才不会误判。
     * 列表为空（自动上屏、没有候选栏）时返回 false ⇒ 算首选。
     */
    private boolean isNonFirstCandidate(CharSequence text) {
        if (text == null) return false;
        String[] arr = mLastCandidates;
        if (arr.length <= 1) return false;
        String t = text.toString();
        for (int i = 0; i < arr.length; i++) {
            if (t.equals(arr[i])) return i > 0;
        }
        return false;
    }

    private void filterCandidate() {
        mRootInputView.filterCandidate();
    }

    public void setComposingText(String s) {
        mRootInputView.setComposingText(s);
    }

    // ═══════════════════════════════════════════════════════════════
    // ★★ 2026-10-24 语音「实时上屏」：识别中的文字直接写进输入框
    //
    //   旧做法：中间结果只画在键盘上方的预编辑浮条（mPreedit）里，等整段识别完
    //   才 commitText 一次性进输入框 ⇒ 用户说话时输入框是空的，得抬头看键盘上方。
    //
    //   现在：把识别文本作为 **InputConnection 的 composing 文本** 写进输入框
    //   （就是打字时那种带下划线的未定稿状态）。好处有两个：
    //     ① 字直接出现在该出现的地方，不用盯着键盘；
    //     ② 服务端晚 1.4~2.2s 到的「修正版」直接 setComposingText 整体覆盖即可，
    //        不像 commitText 那样需要先删掉旧的再写新的 —— 结构上不可能重复上屏。
    //   会话收尾时 finishVoiceComposing() 定稿（下划线消失）。
    // ═══════════════════════════════════════════════════════════════

    /**
     * 上一次写进输入框的语音 composing 文本。
     * ★ 2026-10-25：用来发现「用户已经点了发送」—— App 发送后会清空输入框，
     * 我们再按整场累积文本写一遍就会把已发出去的内容重复写出来。
     * 详见 {@link #isVoiceComposingIntact()}。
     */
    private String mVoiceComposing = "";
    /**
     * ★ 2026-12-15：是否至少一次在输入框里读回过我们自己写的语音 composing。
     * <p>有些 App 的 InputConnection 不把 composing 文本算进 getTextBeforeCursor（或刷新滞后），
     * 若从没读到过就一律判「被清空」，会把整场语音误杀（说话不出字、最终结果被 cancel 丢掉）。
     */
    private boolean mVoiceComposingSeen = false;

    /**
     * ★ 2026-12-15：我们自己刚写过一次语音 composing（下一次 {@code onUpdateSelection} 是我们的）。
     * {@link #onUpdateSelection} 用它区分「我们写导致的光标变化」和「用户/App 自己动的光标」。
     */
    private volatile boolean mVoiceExpectNextSelection = false;

    /** 上次我们写语音 composing 的时刻（uptimeMillis），配合短窗口兜底判「这次变化是我们的」。 */
    private volatile long mVoiceLastWriteAt = 0;

    /** 本会话是否已发过 requestCursorUpdates（只在第一次写 composing 时发）。 */
    private volatile boolean mVoiceCursorRequested = false;

    /**
     * ★ 2026-12-15：光标漂移检测的「短窗口兜底」时长（毫秒）。
     * 写一次 composing 有时会引出 2~3 帧 onUpdateSelection（set + finish 各一次），
     * 第一帧由 {@code mVoiceExpectNextSelection} 吃掉，落在该窗口内的后续帧也算我们的。
     */
    private static final long VOICE_DRIFT_WINDOW_MS = 400;

    /** ★ 2026-12-15：语音 composing 是否活跃（事件驱动接管判据）。 */
    private boolean voiceComposingActive() {
        return mVoiceComposing != null && !mVoiceComposing.isEmpty();
    }

    /** 记一笔「我们刚写了」，下一次 onUpdateSelection 不再当成用户动光标。 */
    private void markVoiceWrite() {
        mVoiceLastWriteAt = android.os.SystemClock.uptimeMillis();
        mVoiceExpectNextSelection = true;
    }

    /**
     * ★ 2026-12-15：用户把光标移动/选区改到了别处 ⇒ 语音那段字交给他（定稿 + 停上屏）。
     *
     * <p>这是豆包「detect drift」的同款判据：豆包（classes2.dex，ImeProcessAsrInputBy-CR）
     * 发现光标位置与它预期的 composing 区域对不上时，就重算区域并把字交给用户。
     *
     * <p>我们原来的回读判据（{@link #voiceComposingState()}）做不到这件事 —— 把光标前后
     * 文本拼起来整句还在，就判 INTACT，于是用户移到句中改字后，下一帧 partial 又把
     * composing 区整体重写一遍，光标被拽回句尾。
     */
    public void notifyVoiceCursorMoved() {
        Speech s = mSpeech;
        if (s != null) s.takeOverByCursorMove();
    }

    /**
     * ★★ 2026-10-29：语音那段字还带下划线挂在输入框里时，用户敲了键盘 —— 先把它定稿。
     *
     * <p><b>为什么必须定稿，不能「让它挂着、正常打字」</b>：
     * 输入框那边的 {@code BaseInputConnection.replaceText()} 是这么干活的 —— 只要
     * composing span 还存在，{@code ic.commitText("2", 1)} 就会把<b>整个 composing 区</b>
     * 替换成 "2"。语音的 composing 是一整句话，于是用户看到的就是
     * <b>「打个字，前面整段全被清掉」</b>（不是删一个字，是整段替换）。
     * 定稿之后 composing span 被移除，commitText 才是「在光标处插入」。
     *
     * <p>顺带把还在跑的语音会话静默结束：用户已经开始自己打字了，不该再往输入框里写。
     * 走 {@link Speech#onUserEdit()} 而不是 {@link Speech#cancel()} —— 后者会把整句删掉。
     *
     * @return true 表示确实定稿了一次（之前有语音文本挂着）
     */
    private boolean finishVoiceOnUserInput() {
        boolean had = mVoiceComposing != null && !mVoiceComposing.isEmpty();
        boolean busy = mSpeech != null && mSpeech.isBusy();
        SpeechLog.i("finishVoiceOnUserInput: had=" + had + " busy=" + busy);
        // ① 有语音 composing 就先定稿（转成普通文本，去掉下划线）。
        //    finishVoiceComposing() 已做成幂等，重复调无副作用。
        if (had) finishVoiceComposing();
        // ② 只要这一场语音**还没彻底交账**，用户一按键就把它标记为「已被接管」。
        //   ★★ 2026-10-30：判据从「isBusy()」放宽到「isBusy() || had」，这是
        //   「末尾按退格 ⇒ 整句重复上屏」的真正根因：
        //     豆包 VAD 一判说完，onEnd 立刻 setState(DONE) ⇒ isBusy() 变 false，
        //     但服务端的**最终结果还要 ~0.8s 才到**（实测 13.971 DONE → 14.775 result）。
        //     用户恰在这 1s 里按退格：定稿成功、mVoiceComposing 清空，可因为 busy=false
        //     这里没调 onUserEdit ⇒ mAborted 未置位 ⇒ 迟到的 onResult 见
        //     voiceComposingState() 因「记录为空」返回 INTACT，就把整句 setComposingText
        //     又写一遍 ⇒ 用户看到「已经上屏的那句又出现一次」。
        //   句中删除不复现：那时会话还在跑，busy=true，mAborted 正常置位，迟到结果被丢。
        //   所以 had=true 也必须收尾 —— 有待定稿的语音文本，就说明这场还没交账。
        if (mSpeech != null && (busy || had)) mSpeech.onUserEdit();
        return had;
    }

    /** 语音实时上屏：把识别中的文本作为 composing 写进输入框（带下划线，可被后续修正版整体替换）。 */
    public void setVoiceComposingText(CharSequence text) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        mVoiceComposing = text == null ? "" : text.toString();
        ic.setComposingText(text == null ? "" : text, 1);
        // ★ 2026-12-15：记一笔「这是我们的写入」，下一帧 onUpdateSelection 才算我们的。
        //   否则写 composing 引起的回调会被当成用户动光标，把正在识别的语音误判成接管。
        markVoiceWrite();
    }

    /** 语音定稿：把输入框里的 composing 转成正式文本（去掉下划线）。 */
    public void finishVoiceComposing() {
        // ★★ 2026-10-30：**幂等保护** —— 没有待定稿的语音 composing 就直接返回。
        //   根因：一次退格会走到两次 finishVoiceComposing()：
        //     ① finishVoiceOnUserInput() 里直接调一次；
        //     ② 紧接着 mSpeech.onUserEdit() → abortByUserTakeover(true) 又调一次
        //        （它按 Speech.mLastVoiceText 判断，而那个字段此刻还没清空）。
        //   在 vivo 等定制输入框上，第二次 finishComposingText() 会把**已经提交的文字
        //   再提交一遍** —— 用户看到的就是「语音还没定稿时按退格，已经上屏的字又出现一次」。
        //   语音 composing 是否还在，mVoiceComposing 是唯一权威来源（set/finish 都同步它），
        //   为空就说明没有可定稿的东西，直接返回即可，同时天然消掉所有重复定稿路径。
        if (mVoiceComposing == null || mVoiceComposing.isEmpty()) {
            SpeechLog.i("finishVoiceComposing: SKIP (nothing pending)");
            return;
        }
        SpeechLog.i("finishVoiceComposing: COMMIT " + mVoiceComposing.length() + " chars");
        InputConnection ic = getCurrentInputConnection();
        mVoiceComposing = "";
        mVoiceComposingSeen = false;
        if (ic != null) {
            ic.finishComposingText();
            markVoiceWrite();   // 定稿本身也是一次写入，别让回调误判成用户动光标
        }
    }

    /** 语音取消：把输入框里的 composing 整个删掉（连同已显示的字）。 */
    public void clearVoiceComposing() {
        InputConnection ic = getCurrentInputConnection();
        mVoiceComposing = "";
        mVoiceComposingSeen = false;
        if (ic == null) return;
        // setComposingText("") 在标准实现里会清空 composing 区；个别输入框不会，
        // 再补一次 finishComposingText 收尾（此时 composing 已空，等于无操作）。
        ic.setComposingText("", 1);
        ic.finishComposingText();
        markVoiceWrite();
    }

    /**
     * 开新语音会话前清掉「上次写了什么」的记录。
     * 新会话时输入框里是什么状态完全未知（可能用户已经发走了、也可能手动改过），
     * 拿旧记录去比对会误判成「被接管」，把新会话的头一帧显示吞掉。
     */
    public void resetVoiceComposing() {
        mVoiceComposing = "";
        mVoiceComposingSeen = false;
        // ★ 2026-12-16：漂移检测标志一并复位 —— 上一场收尾时 markVoiceWrite() 留下的
        //   mVoiceExpectNextSelection=true 若不清，新会话第一次用户动光标会被当成「我们的写入」
        //   而漏判一次（点光标没结束语音）。
        mVoiceExpectNextSelection = false;
        mVoiceLastWriteAt = 0;
    }

    /**
     * 我们上次写进输入框的语音 composing 现在还在不在（没被 App 或用户动过）。
     * <p>
     * 用来发现「用户点了发送」：聊天类 App 在发送后会清空输入框（并把 composing 提交掉），
     * 此时如果还按「整场累积文本」继续 setComposingText，就会把**已经发出去的那段**
     * 又写一遍 —— 用户看到的就是「发送后麦克风还在收，然后已发送的文字 + 新文字全再来一次」。
     * <p>
     * 判据故意宽松：只比对尾部 12 个字（长文本整段比容易被 App 的行内样式/富文本改写干扰），
     * 拿不到文本时一律返回 true（宁可漏判，也不要误判成「被接管」把正常语音掐断）。
     */
    public boolean isVoiceComposingIntact() {
        return voiceComposingState() == VOICE_COMPOSING_INTACT;
    }

    /** 输入框里的语音 composing 完全没被动过。 */
    public static final int VOICE_COMPOSING_INTACT = 2;
    /** 输入框里还剩我们文本的一部分（用户删/改了几个字）。 */
    public static final int VOICE_COMPOSING_PARTIAL = 1;
    /** 输入框里已经没有我们的文本了（被 App 清空 / 用户全删 / 换成别的内容）。 */
    public static final int VOICE_COMPOSING_GONE = 0;

    /**
     * ★★ 2026-10-29：判断输入框里的语音 composing 处于哪种状态。
     *
     * <p>原来的 {@link #isVoiceComposingIntact()} 只有「在 / 不在」两种答案，导致
     * 「用户按删除改了一个字」和「用户点了发送、输入框被清空」被当成同一件事 ——
     * 前者应该<b>保留剩下的字并定稿</b>，后者<b>一个字都不能再写</b>。
     *
     * <p>判据用「光标前文本」与「我们记录的文本」的**最长公共前缀**：
     * 改了几个字 ⇒ 前缀仍然很长；被清空 / 换成别的内容 ⇒ 前缀很短。
     */
    public int voiceComposingState() {
        String expect = mVoiceComposing == null ? "" : mVoiceComposing;
        if (expect.isEmpty()) return VOICE_COMPOSING_INTACT; // 还没写过东西，无从判断
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return VOICE_COMPOSING_INTACT;
        CharSequence before, after;
        int span = Math.max(expect.length() + 64, 256);
        try {
            before = ic.getTextBeforeCursor(span, 0);
            after = ic.getTextAfterCursor(span, 0);
        } catch (Throwable e) {
            return VOICE_COMPOSING_INTACT; // 个别输入框不支持读光标前后文本
        }
        if (before == null && after == null) return VOICE_COMPOSING_INTACT;
        // ★★ 2026-12-15：**光标前后拼成整段再比对**。原先只看 getTextBeforeCursor 的尾部：
        //   用户只要把光标点到句中 / 选区（点「修改」改字的第一步），光标前文本就不再以整句
        //   结尾 ⇒ 被误判成 GONE ⇒ 走 abort(false) 只清记录不定稿 ⇒ composing span 留在
        //   输入框里 ⇒ 下一次输入把整段 composing 替换掉，已上屏的整句全消失。
        String got = (before == null ? "" : before.toString())
                + (after == null ? "" : after.toString());
        // 快速判等：整段里还包含我们的 composing（或尾部 12 字）就算没被动过
        int probe = Math.min(12, expect.length());
        String tail = expect.substring(expect.length() - probe);
        if (got.contains(expect) || got.contains(tail)) {
            mVoiceComposingSeen = true;
            return VOICE_COMPOSING_INTACT;
        }
        // ★ 2026-12-15：一次都没读回过自己的 composing ⇒ 这个输入框的 getTextBeforeCursor
        //   可能压根不包含 composing 区（或刷新滞后）。不能判成「被清空」—— 否则
        //   Speech 的巡查 300ms 后就 abort 整场语音、cancel 掉识别器（最终结果直接丢），
        //   用户看到的就是「说话不出字、停掉后才蹦出来」。按「读不到」处理，等同 intact。
        if (!mVoiceComposingSeen) {
            return VOICE_COMPOSING_INTACT;
        }
        // 前缀够长就算「用户改了几个字」：短文本留 2 个字，长文本至少留一半
        int need = Math.max(2, Math.min(8, expect.length() / 2));
        int n = Math.min(got.length(), expect.length());
        int i = 0;
        while (i < n && got.charAt(i) == expect.charAt(i)) i++;
        if (i >= need) return VOICE_COMPOSING_PARTIAL;
        // 光标/编辑可能只动了头尾其中一段：整段里还留着头片段或尾片段也算「改了几个字」
        String headSeg = expect.substring(0, Math.min(need, expect.length()));
        if (got.contains(headSeg) || (expect.length() >= need
                && got.contains(expect.substring(expect.length() - need)))) {
            return VOICE_COMPOSING_PARTIAL;
        }
        return VOICE_COMPOSING_GONE;
    }

    /**
     * 语音开始前收尾 Rime 的预编辑：用户刚打了拼音没选字就点语音时，
     * 先把拼音提交上屏，否则 Rime 内部组合状态与语音的 composing 会互相打架。
     */
    public void flushRimeComposition() {
        try {
            if (mRime == null) return;
            if (!isComposing()) return;
            String t = mRime.getComposingText();
            mRime.clearComposition();
            if (!TextUtils.isEmpty(t)) commitText(t, false);
        } catch (Throwable ignore) {
        }
    }

    public void setCloudText(String s) {
        if (mRootInputView != null)
            mRootInputView.setCloudText(s);
    }

    public void setKeyboard(String id) {
        mRootInputView.setKeyboard(id);
    }

    // ═══════════════════════════════════════════════════════════════
    // ★★ 单手模式（2026-10-13 起为**程序侧**实现，与主题完全无关）
    //
    //   状态："" = 普通 / "left" / "right"。
    //   切换入口：① ⊞ 菜单（SwitchBoard 里的「单手键盘」大方格，与 UTF-8 同排）；
    //             ② 键盘空侧竖条上的浮动把手（RowKeyboardView.OneHandHandle）。
    //   RowKeyboardView 构造时读这里，之后 setOneHand() 即时重排当前键盘
    //   （不重建、不切 id、不走 mViewCache ⇒ 不存在 lock 顶替 ".default" 的坑）。
    // ═══════════════════════════════════════════════════════════════
    private String mOneHandMode = "";

    /** 上次使用的手向（再次从菜单开启单手时沿用，免得每次都要重新点箭头换手）。 */
    private String mOneHandLast = "left";

    public String getOneHand() {
        return mOneHandMode;
    }

    public String getOneHandLastHand() {
        return mOneHandLast;
    }

    public void setOneHand(String mode) {
        String m = ("left".equals(mode) || "right".equals(mode)) ? mode : "";
        if (m.equals(mOneHandMode)) return;
        mOneHandMode = m;
        if (!m.isEmpty()) mOneHandLast = m;
        Log.w("TrimeService", "setOneHand: " + m);
        if (mRootInputView != null) {
            InputView iv = mRootInputView.getInputView();
            if (iv != null) iv.setOneHand(m);
        }
    }

    public String getInitialKeyboard() {
        String schema = Rime.getCurrentRimeSchema();
        if (!com.osfans.trime.theme.SchemaKeyboardConfig.validId(schema))
            schema = Function.loadString(this, "select_schema_id", "");
        return com.osfans.trime.keyboard.InputKeyboardPolicy.request(getCurrentInputEditorInfo(), schema);
    }

    private void saveDefaultKeyboard(String keyboard) {
        final String schema = Rime.getCurrentRimeSchema(), theme = Config.getTheme();
        final KeyboardState state = Config.getKeyboardState();
        mKeyboardSettings.execute(() -> {
            try {
                File directory = new File(Config.getThemeDir(theme));
                if (!com.osfans.trime.theme.SchemaKeyboardConfig.validId(schema)
                        || !com.osfans.trime.theme.KeyboardCatalog.isLockable(directory, keyboard))
                    throw new java.io.IOException("该键盘不能设为本主题的默认键盘");
                com.osfans.trime.theme.SchemaKeyboardConfig.Document document = com.osfans.trime.theme.SchemaKeyboardConfig.read(directory);
                com.osfans.trime.theme.SchemaKeyboardConfig.writeMappings(directory, document, document.with(schema, state, keyboard));
                Config.clearKeyboard(theme, schema, state);
                mHandler.post(() -> { if (isActive() && theme.equals(Config.getTheme())) reloadTheme(true); });
            } catch (Exception e) { mHandler.post(() -> { if (isActive()) sendMsg("默认键盘保存失败：" + e.getMessage()); }); }
        });
    }

    public void setKeyboard(View id) {
        mRootInputView.showCustomView(id);
    }

    // 8. 输入法操作辅助 (Input Helpers)
    public void selectCandidate(int index) {
        // ★ 2026-11-21：首选率统计 —— index==0 记一次「首选上屏」
        try {
            TypingStats.get(this).onCandidateSelected(index == 0);
        } catch (Exception ignored) {
        }
        // ★ 2026-11-21：选字消耗 + 是否首选（算实际击键码长 / 首选率用）。
        //   圈内口径「首选 +1、第 n 位 +1+n」是给全键盘数字选重算的；
        //   这是触屏键盘，空格、数字键、点候选都只是**一次触摸** ⇒ 一律按 1 键算，
        //   不去编一个「第 n 位要 n+1 键」的虚高数字。
        mPendingSelectCost = 1;
        mPendingSelectFirst = index == 0;
        mRime.selectCandidate(index);
    }

    /** Starts the configured system or cloud speech recognizer from a keyboard key gesture. */
    public void startVoiceInput() {
        if (!isActive()) return;
        if (mSpeech == null) mSpeech = new Speech(this);
        mSpeech.start();
    }

    public void selectPagedCandidate(int index) {
        mRime.selectPagedCandidate(index);
    }

    public void selectRimeSchema(String id) {
        mRime.selectSchema(id);
    }

    public void deploy() {
        mRime.deploy();
    }

    /** 设置页编辑语音词库后重载校正词典，无需重启输入法。 */
    public void reloadVoiceDict() {
        if (mSpeech != null) mSpeech.reloadVoiceDict();
    }

    /**
     * ★ 2026-12-24：导入备份后应用（在设置页主线程调用）。
     *
     * <p>先按恢复后的主题/配色重建键盘，再触发部署：备份不含 build/，所以 requestDeploy()
     * 会走 reload(true) 完整编译恢复出来的方案与词库；若引擎正忙（未就绪/有其它任务）导致
     * 没能进入部署，则退回 restart()（同样因为 build 缺失而重新编译）。</p>
     *
     * @return true 表示已进入后台部署流程；false 表示改走了重启引擎或当前没有可用引擎。
     */
    public boolean applyRestoredData() {
        try {
            reloadTheme();
        } catch (Throwable t) {
            Log.w(TAG, "applyRestoredData reloadTheme: " + t);
        }
        boolean started = false;
        try {
            started = mRime.requestDeploy();
        } catch (Throwable t) {
            Log.w(TAG, "applyRestoredData deploy: " + t);
        }
        if (!started) {
            try {
                restart();
            } catch (Throwable t) {
                Log.w(TAG, "applyRestoredData restart: " + t);
            }
        }
        return started;
    }

    private boolean isComposing() {
        return Rime.isComposing();
    }

    public boolean isShifted() {
        return mRootInputView.isShifted();
    }

    public void setShifted(boolean shifted) {
        ModifierState.setShifted(shifted);
        mRootInputView.setShifted(shifted);
    }

    private void onPickCandidate(int index) {
    }

    // 1. 复用 Runnable，减少内存抖动
    private final Runnable mRimeOptionRunnable = new Runnable() {
        @Override
        public void run() {
            mRootInputView.invalidateAllKeys();
        }
    };

    private void updateRimeOption() {
        // 2. 移除旧任务（去重）
        mHandler.removeCallbacks(mRimeOptionRunnable);

        // 3. 延迟一小段时间执行（节流）
        // 10ms-16ms 是一个合理的区间，可以合并极短时间内的多次请求
        mHandler.postDelayed(mRimeOptionRunnable, 10);
    }

    void refreshRimeStateManagement() {
        updateRimeOption();
    }

    // 9. 按键与编辑操作辅助 (Key & Edit Helpers)
    private boolean handleAction(int code, int mask) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return false;
        if (Event.hasModifier(mask, KeyEvent.META_CTRL_ON)) {
            // ★ 2026-10-15：同文 hook_ctrl_a / hook_ctrl_cv / hook_ctrl_zy 开关。
            //   中文2 原本无条件全拦，为不破坏既有习惯，三个默认 true；关掉该开关则放行给 App 自己处理。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (code == KeyEvent.KEYCODE_V && Event.hasModifier(mask, KeyEvent.META_ALT_ON) && Event.hasModifier(mask, KeyEvent.META_SHIFT_ON))
                    return ic.performContextMenuAction(android.R.id.pasteAsPlainText);
                if (code == KeyEvent.KEYCODE_S && Event.hasModifier(mask, KeyEvent.META_ALT_ON)) {
                    if (KeyboardPrefs.hookCtrlA() && ic.getSelectedText(0) == null)
                        ic.performContextMenuAction(android.R.id.selectAll);
                    return ic.performContextMenuAction(android.R.id.shareText);
                }
                if (KeyboardPrefs.hookCtrlZY()) {
                    if (code == KeyEvent.KEYCODE_Z) {
                        if (Event.hasModifier(mask, KeyEvent.META_SHIFT_ON))
                            return ic.performContextMenuAction(android.R.id.redo);
                        return ic.performContextMenuAction(android.R.id.undo);
                    }
                }
            }
            if (code == KeyEvent.KEYCODE_DEL && Event.hasModifier(mask, KeyEvent.META_SHIFT_ON)) {
                backToSentence();
                return true;
            }
            if (KeyboardPrefs.hookCtrlA() && code == KeyEvent.KEYCODE_A)
                return ic.performContextMenuAction(android.R.id.selectAll);
            if (KeyboardPrefs.hookCtrlCV()) {
                if (code == KeyEvent.KEYCODE_X) return ic.performContextMenuAction(android.R.id.cut);
                if (code == KeyEvent.KEYCODE_C) return ic.performContextMenuAction(android.R.id.copy);
                if (code == KeyEvent.KEYCODE_V) return ic.performContextMenuAction(android.R.id.paste);
            }
        }
        return false;
    }

    public void backToSentence() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        CharSequence text = ic.getTextBeforeCursor(1024, 0);
        if (TextUtils.isEmpty(text)) return;
        for (int i = text.length() - 1; i > 0; i--) {
            if (",.!?\n，。！？：:".indexOf(text.charAt(i)) != -1) {
                if (text.length() - i > 1) {
                    ic.deleteSurroundingText(text.length() - i - 1, 0);
                    return;
                }
            }
        }
        if (text.length() < 128) ic.deleteSurroundingText(text.length(), 0);
    }

    /**
     * ★★ 2026-10-13 本地定制：把光标左右移动 delta 个字符（-1 = 左，+1 = 右）。
     * <p>
     * 为什么不用 {@code sendDownUpKeyEvents(KEYCODE_DPAD_*)}：DPAD 键事件经
     * {@link InputConnection#sendKeyEvent} 交给编辑器后，若 EditText 已无法再移动
     * （光标在文本开头/结尾），它的 {@code onKeyDown} 会返回 false，事件继续冒泡到
     * {@code ViewRootImpl} 触发**焦点查找**（focusSearch），焦点于是跳到相邻控件 ——
     * 这就是用户反馈的「空格滑动移动光标会移出输入框」。用 {@code setSelection} 则完全
     * 由编辑器自己把位置 clamp 在 [0, 文本长度] 内，不存在越界。
     * <p>
     * 另外，滑动发送的是「每 20px 一次」的高频事件，{@code getExtractedText} 有跨进程
     * 开销，但普通输入框文本量小（短信/聊天），实测可接受。
     *
     * @return true = 已处理（含「已在边界，吞掉事件」）；false = 拿不到编辑器状态，交给原逻辑
     */
    private boolean moveCursorBy(int delta) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return false;
        ExtractedText et;
        try {
            et = ic.getExtractedText(new ExtractedTextRequest(), 0);
        } catch (Exception e) {
            return false;   // 编辑器已断开等异常情况，退回原生键事件
        }
        if (et == null || et.text == null) return false;
        int selStart = et.selectionStart, selEnd = et.selectionEnd;
        if (selStart < 0 || selEnd < 0) return false;
        int len = et.text.length();
        int target;
        if (selStart != selEnd) {
            // 有选区：先折叠到对应的一端（与编辑器原生方向键行为一致）
            target = delta < 0 ? selStart : selEnd;
        } else {
            target = selStart + delta;
            if (target < 0) target = 0;
            if (target > len) target = len;
        }
        // 已在边界：吃掉事件，别让它冒泡出去把焦点带走
        if (target == selStart && target == selEnd) return true;
        ic.setSelection(target, target);
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    // ★★ 2026-11-07 编辑盘方向键：一律自己算光标位置，绝不发 DPAD 键事件
    //
    //   用户反馈：「不管按上下键、左右键，都不应该把焦点移到输入框之外」。
    //   旧实现 up/down 走 editorSendKey(KEYCODE_DPAD_UP/DOWN) —— 那是个**真键事件**，
    //   在单行输入框里按 ↑ 会被 TextView 判成「本控件不处理」再往上传，焦点直接跑到
    //   别的可聚焦控件上（键盘跟着收/输入框失焦）。左右键早已改成 setSelection，
    //   所以只有上下有这个问题。
    //
    //   现在 up/down 也走 setSelection：从 ExtractedText 里算出「上一行/下一行同一列」的
    //   绝对偏移。到首行再按 ↑ → 回到文本开头；到末行再按 ↓ → 跳到文本末尾；两者都不会
    //   让事件冒泡出去。选区模式下（编辑盘中央 Tt）保留锚点，setSelection 扩选。
    // ═══════════════════════════════════════════════════════════════

    /** 选区模式下锚点（不动的那个端点）；-1 = 当前没在扩选。 */
    private int mEditorSelAnchor = -1;

    /** 编辑盘「选择」模式开关；关掉时清掉锚点。 */
    public void editorSetSelectMode(boolean on) {
        // ★ 2026-12-15：进入选区模式同样算「用户要改字」⇒ 先把语音 composing 定稿
        if (on) finishVoiceOnUserInput();
        if (!on) mEditorSelAnchor = -1;
    }

    /** 编辑盘左右键：{@code delta} = -1 左移一格 / +1 右移一格；{@code sel} = 是否扩选。 */
    public boolean editorMoveCursor(int delta, boolean sel) {
        finishVoiceOnUserInput();
        clearDeleteHistory();
        return moveCursorStep(delta, sel);
    }

    /** 编辑盘上下键：{@code dir} = -1 上一行 / +1 下一行；{@code sel} = 是否扩选。 */
    public boolean editorMoveLine(int dir, boolean sel) {
        finishVoiceOnUserInput();
        clearDeleteHistory();
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return false;
        ExtractedText et;
        try {
            et = ic.getExtractedText(new ExtractedTextRequest(), 0);
        } catch (Exception e) {
            return false;
        }
        if (et == null || et.text == null) return false;
        CharSequence t = et.text;
        int len = t.length();
        int selStart = et.selectionStart, selEnd = et.selectionEnd;
        if (selStart < 0 || selEnd < 0 || selStart > len || selEnd > len) return false;
        int cur = activeCursor(selStart, selEnd, dir);
        int target = lineMoveTarget(t, cur, dir);
        // 已经在首/末行且无处可去：吃掉，绝不让它冒泡出去抢焦点
        if (target == cur) return true;
        return applyCursor(ic, cur, target, sel);
    }

    private boolean moveCursorStep(int delta, boolean sel) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return false;
        ExtractedText et;
        try {
            et = ic.getExtractedText(new ExtractedTextRequest(), 0);
        } catch (Exception e) {
            return false;
        }
        if (et == null || et.text == null) return false;
        int len = et.text.length();
        int selStart = et.selectionStart, selEnd = et.selectionEnd;
        if (selStart < 0 || selEnd < 0 || selStart > len || selEnd > len) return false;
        int cur = activeCursor(selStart, selEnd, delta);
        int target = cur + delta;
        if (target < 0) target = 0;
        if (target > len) target = len;
        if (target == cur && !sel) return true;   // 边界：吃掉
        return applyCursor(ic, cur, target, sel);
    }

    /**
     * 光标的「活动端」：没有选区时就是光标；有选区时取正在动的那一头。
     * 扩选过程中我们记着锚点，另一端就是活动端；没有锚点（如 Ctrl+A 选全选）时按方向取。
     */
    private int activeCursor(int selStart, int selEnd, int dir) {
        if (selStart == selEnd) return selStart;
        if (mEditorSelAnchor >= 0) return selStart == mEditorSelAnchor ? selEnd : selStart;
        return dir < 0 ? selStart : selEnd;
    }

    private boolean applyCursor(InputConnection ic, int cur, int target, boolean sel) {
        try {
            if (sel) {
                if (mEditorSelAnchor < 0) mEditorSelAnchor = cur;
                int a = mEditorSelAnchor;
                ic.setSelection(Math.min(a, target), Math.max(a, target));
            } else {
                mEditorSelAnchor = -1;
                ic.setSelection(target, target);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 上/下一行同列偏移；到边界就贴到文本首/尾。 */
    private static int lineMoveTarget(CharSequence t, int cur, int dir) {
        int len = t.length();
        if (len == 0) return 0;
        if (cur < 0) cur = 0;
        if (cur > len) cur = len;
        int lineStart = cur;
        while (lineStart > 0 && t.charAt(lineStart - 1) != '\n') lineStart--;
        int col = cur - lineStart;
        if (dir < 0) {
            if (lineStart == 0) return 0;              // 首行：回文本开头，不再往上
            int prevEnd = lineStart - 1;               // 上一行末尾（'\n' 的位置）
            int prevStart = prevEnd;
            while (prevStart > 0 && t.charAt(prevStart - 1) != '\n') prevStart--;
            return prevStart + Math.min(col, prevEnd - prevStart);
        } else {
            int lineEnd = cur;
            while (lineEnd < len && t.charAt(lineEnd) != '\n') lineEnd++;
            if (lineEnd >= len) return len;            // 末行：到文本末尾
            int nextStart = lineEnd + 1;
            int nextEnd = nextStart;
            while (nextEnd < len && t.charAt(nextEnd) != '\n') nextEnd++;
            return nextStart + Math.min(col, nextEnd - nextStart);
        }
    }

    private void sendDownUpKeyEvents(int keyCode, int mask) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        ic.clearMetaKeyStates(KeyEvent.META_FUNCTION_ON | KeyEvent.META_SHIFT_MASK | KeyEvent.META_ALT_MASK | KeyEvent.META_CTRL_MASK | KeyEvent.META_META_MASK | KeyEvent.META_SYM_ON);
        if (keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_EQUALS) {
            mask |= KeyEvent.META_NUM_LOCK_ON;
        }

        if (mRootInputView != null && mRootInputView.isShifted()) {
            if (keyCode == KeyEvent.KEYCODE_MOVE_HOME || keyCode == KeyEvent.KEYCODE_MOVE_END || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_PAGE_DOWN || (keyCode >= KeyEvent.KEYCODE_DPAD_UP && keyCode <= KeyEvent.KEYCODE_DPAD_RIGHT))
                mask |= KeyEvent.META_SHIFT_ON;
        }
        if (Event.hasModifier(mask, KeyEvent.META_SHIFT_ON))
            sendKeyDown(ic, KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON);
        if (Event.hasModifier(mask, KeyEvent.META_CTRL_ON))
            sendKeyDown(ic, KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON);
        if (Event.hasModifier(mask, KeyEvent.META_ALT_ON))
            sendKeyDown(ic, KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON);
        sendKeyDown(ic, keyCode, mask);
        sendKeyUp(ic, keyCode, mask);
        if (Event.hasModifier(mask, KeyEvent.META_ALT_ON))
            sendKeyUp(ic, KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON);
        if (Event.hasModifier(mask, KeyEvent.META_CTRL_ON))
            sendKeyUp(ic, KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON);
        if (Event.hasModifier(mask, KeyEvent.META_SHIFT_ON))
            sendKeyUp(ic, KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON);
    }

    private void sendKeyDown(InputConnection ic, int key, int meta) {
        sendKey(ic, key, meta, KeyEvent.ACTION_DOWN);
    }

    private void sendKeyUp(InputConnection ic, int key, int meta) {
        sendKey(ic, key, meta, KeyEvent.ACTION_UP);
    }

    private void sendKey(InputConnection ic, int key, int meta, int action) {
        long now = System.currentTimeMillis();
        if (action == KeyEvent.ACTION_UP) now += 10;
        if (ic != null) ic.sendKeyEvent(new KeyEvent(now, now, action, key, 0, meta));
    }

    private boolean handleOption(int keyCode) {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            // ★ 2026-12-19：恢复老版实体键盘 MENU 行为（选项对话框），不用上游菜单面板
            new com.osfans.trime.dialog.OptionsDialog(this).show(getToken());
            return true;
        }
        return false;
    }

    private boolean handleEnter(int keyCode) {
        if (keyCode == KeyEvent.KEYCODE_ENTER) {
            if (enterAsLineBreak) commitText("\n");
            else sendKeyChar('\n');
            return true;
        }
        return false;
    }

    private boolean handleBack(int keyCode) {
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if(mRootInputView.menuBack())return true;
            Function.printStackTrace("back");
            requestHideSelf(0);
            return true;
        }
        return false;
    }

    private void escape() {
        if (isComposing()) onKey(KeyEvent.KEYCODE_ESCAPE, 0);
    }

    // 10. 对话框与测量辅助 (Dialog & Dimension Helpers)
    public AlertDialog showDialog(AlertDialog dialog) {
        Window window = dialog.getWindow();
        WindowManager.LayoutParams lp = window.getAttributes();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && Settings.canDrawOverlays(this))
            lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        else
            lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG;
        lp.token = getToken();
        window.setAttributes(lp);
        window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        dialog.show();
        window = dialog.getWindow();
        if (window != null) {
            lp = window.getAttributes();
            // 设置为屏幕宽度的 50%，避免撑满全屏
            DisplayMetrics dm = getResources().getDisplayMetrics();
            lp.width = (int) (dm.widthPixels * 0.5);
            window.setAttributes(lp);
        }
        return dialog;
    }

    public AlertDialog showWidthDialog(AlertDialog dialog) {
        Window window = dialog.getWindow();
        WindowManager.LayoutParams lp = window.getAttributes();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && Settings.canDrawOverlays(this))
            lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        else
            lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG;
        lp.token = getToken();
        window.setAttributes(lp);
        window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);

        dialog.show();
        window = dialog.getWindow();
        if (window != null) {
            lp = window.getAttributes();
            // 设置为屏幕宽度的 80%，避免撑满全屏
            DisplayMetrics dm = getResources().getDisplayMetrics();
            window.setAttributes(lp);
        }
        return dialog;
    }

    public AlertDialog showListDialog(AlertDialog dialog) {
        Window window = dialog.getWindow();
        WindowManager.LayoutParams lp = window.getAttributes();
        IBinder token = PrefLauncher.getToken();
        if (token != null) {
            lp.token = token;
        } else {
            lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG;
            lp.token = getToken();
        }
        lp.gravity = Gravity.CENTER;
        window.setAttributes(lp);
        window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        try {
            dialog.show();
        } catch (Exception e) {
            e.printStackTrace();
        }
        return dialog;
    }

    public void showSchemaGroupDialog() {
        new SchemaGroupDialog(this).show(getToken());
    }

    public void showSchemaDialog() {
        new OptionsDialog(this).show(getToken());
    }

    public void showMenu(){if(isActive()&&mRootInputView!=null)mRootInputView.showMenu(false);}
    public void showKeyboardEffectsMenu(){if(isActive()&&mRootInputView!=null)mRootInputView.showKeyboardEffectsMenu();}
    public void showKeyboardEffectsMenuDirect(){if(isActive()&&mRootInputView!=null)mRootInputView.showKeyboardEffectsMenuDirect();}
    /** ★ 2026-12-30：从 ⊞ 开关板直达 AI 手写键盘（1.1.2 入口名「AI手写」）。 */
    public void showAiHandwritingView(){if(isActive()&&mRootInputView!=null)mRootInputView.showAiHandwritingView();}
    public void refreshKeyboardEffects(){
        if(!isActive()||mRootInputView==null)return;
        mRootInputView.refreshKeyboardEffects();
        mRootInputView.refreshMenu();
        mRootInputView.invalidateAllKeys();
    }

    /**
     * ★★ 2026-10-12 本地定制：Windows 键（TB_menu）打开「方案开关」板。
     * （简繁 / 释义 / 注音 等 OpenCC 开关，照同文做法在键盘位置原地展开，再按一次关闭。）
     * ★ 2026-12-19：所有菜单入口统一走这里，不再用上游 1.0.7 的 MenuKeyboardView。
     */
    public void toggleSwitchBoard() {
        if (mSwitchBoard == null) mSwitchBoard = new SwitchBoard(this);
        mSwitchBoard.toggle();
    }

    public void showColorDialog() {
        new StyleDialog(this).show(getToken());
    }

    public void showThemeDialog() {
        new ThemeDialog(this).show(getToken());
    }

    public void showKeyboardDialog() {
        new KeyboardDialog(this).show(getToken());
    }

    public IBinder getToken() {
        return mRootInputView.getRoot().getWindowToken();
    }

    public int getHeight() {
        return getResources().getDisplayMetrics().heightPixels;
    }

    public int getStatusBarHeight() {
        int result = 0;
        int resourceId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (resourceId > 0) {
            result = getResources().getDimensionPixelSize(resourceId);
        }
        return result;
    }

    public int getWidth() {
        // ★ 2026-11-04：float_mode 不再复用 small_mode 的窄宽度。
        //   之前 floatMode 走 Config.getSmallModeWidth()（默认 0.8*maxWidth），悬浮态下
        //   mCenterLayout 被压到 0.8 宽，但 40 键键盘的最小按键宽度会撑破容器 ⇒
        //   键盘比 toolbar 宽（用户反馈"toolbar 缩小比较键盘更小"）。
        //   悬浮键盘应基于满宽再整体等比缩放（RootInputView floatMode 分支 setScaleX/Y），
        //   所以 floatMode 时返回 maxWidth，toolbar 与键盘等宽。
        // ★ 2026-12-28：悬浮优先于单手。两者同时开时若还按 small 宽返回，
        //   悬浮键盘又会被压成 0.8 宽并左对齐（今天刚修的问题会复现）。
        if (Config.isSmallMode() && !Config.isFloatMode())
            //if (Rime.getRimeOption("small_mode"))
            return Math.max(Math.min(Config.getSmallModeWidth(), (getMaxWidth())), (int) (getMaxWidth() * 0.2));
        return getMaxWidth();
    }

    public int getWidth(int availableWidth) {
        int width=Math.max(1,availableWidth);
        // ★ 悬浮模式不再走 small_mode 窄宽度：RootInputView.onMeasure 会用它改写
        //   mCenterLayout 的 LP 宽度，若这里按 small 宽（默认 0.8）返回，悬浮键盘只有
        //   1008 宽、缩放后整体偏右贴边（用户反馈"悬浮还是没有解决"）。
        //   悬浮是满宽 + 整体 setScaleX/Y 等比缩放，宽度必须与普通模式一致。
        if (Config.isSmallMode() && !Config.isFloatMode())
            return Math.max(Math.min(Config.getSmallModeWidth(width),width),Math.max(1,(int)(width*0.2)));
        return width;
    }

    public int[] getLocationInWindow(View view) {
        int[] ret = new int[2];
        view.getLocationInWindow(ret);
        return ret;
    }

    // 11. 文本获取辅助 (Text Extraction)
    private String getActiveText(int type) {
        if (type == 2) return Rime.getRimeRawInput();
        String s = mRime.getComposingText();
        if (TextUtils.isEmpty(s)) {
            InputConnection ic = getCurrentInputConnection();
            if (ic == null) return "";
            CharSequence cs = ic.getSelectedText(0);
            if (type == 1 && TextUtils.isEmpty(cs)) cs = lastCommittedText;
            if (TextUtils.isEmpty(cs)) cs = ic.getTextBeforeCursor(type == 4 ? 1024 : 1, 0);
            if (TextUtils.isEmpty(cs)) cs = ic.getTextAfterCursor(1024, 0);
            if (cs != null) s = cs.toString();
        }
        return s;
    }

    private String getAfterText() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return "";
        CharSequence cs = ic.getTextAfterCursor(10240, 0);
        return cs != null ? cs.toString() : "";
    }

    private String getBeforeText() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return "";
        CharSequence cs = ic.getTextBeforeCursor(10240, 0);
        return cs != null ? cs.toString() : "";
    }

    private String getBeforeChar() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return "";
        CharSequence cs = ic.getTextBeforeCursor(1, 0);
        return cs != null ? cs.toString() : "";
    }

    public boolean isLongPressPopup() {
        return false;
    }

    public boolean isKeySwipeTap() {
        return false;
    }

    public String getActionLabel() {
        return mActionLabel;
    }

    public Object doFile(String path, String option) {
        if (globals == null) {
            globals = JsePlatform.standardGlobals();
            globals.finder = new ResourceFinder() {
                @Override
                public InputStream findResource(String filename) {
                    File f = new File(filename);
                    if (f.exists()) {
                        try {
                            return new FileInputStream(f);
                        } catch (FileNotFoundException e) {
                            e.printStackTrace();
                        }
                    }
                    f = new File(Config.getThemeDir(Config.getTheme()), filename);
                    if (f.exists()) {
                        try {
                            return new FileInputStream(f);
                        } catch (FileNotFoundException e) {
                            e.printStackTrace();
                        }
                    }
                    f = new File(Config.getScriptsDir(), filename);
                    if (f.exists()) {
                        try {
                            return new FileInputStream(f);
                        } catch (FileNotFoundException e) {
                            e.printStackTrace();
                        }
                    }
                    return null;
                }

                @Override
                public String findFile(String filename) {
                    File f = new File(filename);
                    if (f.exists()) {
                        return f.getAbsolutePath();
                    }
                    f = new File(Config.getScriptsDir(), filename);
                    if (f.exists()) {
                        return f.getAbsolutePath();
                    }
                    return filename;
                }
            };
        }
        LuaTable env = new LuaTable();
        env.setmetamethod("__index", globals);
        try {
            return globals.loadfile(path).jcall(option);
        } catch (Exception e) {
            sendMsg(e.toString());
        }
        return null;
    }

    public Object doFile(String path, Object... option) {
        if (globals == null) {
            globals = JsePlatform.standardGlobals();
            globals.finder = new ResourceFinder() {
                @Override
                public InputStream findResource(String filename) {
                    File f = new File(filename);
                    if (f.exists()) {
                        try {
                            return new FileInputStream(f);
                        } catch (FileNotFoundException e) {
                            e.printStackTrace();
                        }
                    }
                    f = new File(Config.getScriptsDir(), filename);
                    if (f.exists()) {
                        try {
                            return new FileInputStream(f);
                        } catch (FileNotFoundException e) {
                            e.printStackTrace();
                        }
                    }
                    return null;
                }

                @Override
                public String findFile(String filename) {
                    File f = new File(filename);
                    if (f.exists()) {
                        return f.getAbsolutePath();
                    }
                    f = new File(Config.getScriptsDir(), filename);
                    if (f.exists()) {
                        return f.getAbsolutePath();
                    }
                    return filename;
                }
            };
        }
        LuaTable env = new LuaTable();
        env.setmetamethod("__index", globals);
        try {
            return globals.loadfile(path).jcall(option);
        } catch (Exception e) {
            sendMsg(e.toString());
        }
        return null;
    }


    private void registerClipEvents() {
        loadClipboard();
        loadClipboardImages();
        loadPhrase();
        manager = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (manager == null)
            return;
        mOnPrimaryClipChangedListener = new ClipboardManager.OnPrimaryClipChangedListener() {
            private long lastProcessTime = 0L;    // 记录上一次处理的时间戳

            @Override
            public void onPrimaryClipChanged() {
                long currentTime = SystemClock.uptimeMillis();
                if (currentTime - lastProcessTime < 100) {
                    return;
                }
                try {
                    // 1. 先通过 Description 快速判断是否有文本内容，这比直接获取内容开销更小
                    if (manager.hasPrimaryClip()) {
                        ClipData clip = manager.getPrimaryClip(); // 只读取一次，缓存到局部变量

                        if (clip != null && clip.getItemCount() > 0) {
                            ClipData.Item item = clip.getItemAt(0);
                            CharSequence addedText = item.getText();

                            if (!TextUtils.isEmpty(addedText)) {
                                String text = addedText.toString();
                                addClipboard(text);
                                lastProcessTime = currentTime;
                                // ★★ 2026-10-22 推给同步器（内部按 hash 防循环，
                                //   服务器刚推下来的内容会被跳过，不会推回去）。
                                ClipSyncManager.onLocalClip(text);
                                // ★★ 2026-10-12 本地定制：复制之后把内容显示到工具栏上
                                //   （同文 ClipboardSuggestionUi 的做法）⇒ 点一下就能粘贴，
                                //   不必再「点粘贴键 → 打开剪贴板面板 → 点条目」两步走。
                                showClipboardSuggestion(text);
                            } else {
                                // ★★ 2026-10-22 图片：content:// URI 形态的剪贴板。
                                //   文本为 null 但 URI 非空就是图片/文件（同步拉下来的也是这形态）。
                                Uri uri = item.getUri();
                                if (uri != null) {
                                    String mime = null;
                                    try {
                                        mime = clip.getDescription().getMimeType(0);
                                    } catch (Exception ignored) {
                                    }
                                    if (mime == null) mime = "image/png";
                                    if (mime.startsWith("image/")) {
                                        ClipSyncManager.onLocalImage(uri, mime);
                                        CharSequence label = clip.getDescription().getLabel();
                                        String name = label != null ? label.toString()
                                                : uri.getLastPathSegment();
                                        // MediaStore 的 URI 末段是数字 id（如 content://media/external/images/media/12345），
                                        // 查询 DISPLAY_NAME 拿到真实文件名，药丸才不像 "[图片] 12345"
                                        if (name == null || name.matches("\\d+")) {
                                            android.database.Cursor c = null;
                                            try {
                                                c = getContentResolver().query(uri,
                                                        new String[]{android.provider.OpenableColumns.DISPLAY_NAME},
                                                        null, null, null);
                                                if (c != null && c.moveToFirst()) {
                                                    String dn = c.getString(0);
                                                    if (!TextUtils.isEmpty(dn)) name = dn;
                                                }
                                            } catch (Exception ignored) {
                                            } finally {
                                                if (c != null) c.close();
                                            }
                                        }
                                        showClipboardFileSuggestion(uri, mime, name);
                                        lastProcessTime = currentTime;
                                    }
                                }
                            }
                        }
                    }
                } catch (SecurityException e) {
                    // 处理 Android 10+ 后台读取剪切板权限限制
                    Log.e("Clipboard", "No permission to access clipboard: " + e.getMessage());
                } catch (Exception e) {
                    e.printStackTrace();
                }

            }
        };
        manager.addPrimaryClipChangedListener(mOnPrimaryClipChangedListener);
    }

    private void unregisterClipEvents() {
        if (manager == null)
            return;
        manager.removePrimaryClipChangedListener(mOnPrimaryClipChangedListener);
    }


    public void loadPhrase() {
        mPhrase = JsonUtil.load(new File(Config.getDataDir(), "phrase.json"));
    }

    public void addPhrase(String text) {
        if (mPhrase.contains(text))
            mPhrase.remove(text);
        mPhrase.add(0, text);
        for (int size = mPhrase.size() - 1; size >= 120; size--) {
            mPhrase.remove(size);
        }
        JsonUtil.save(new File(Config.getDataDir(), "phrase.json"), mPhrase);
    }

    public void removePhrase(int i) {
        mPhrase.remove(i);
        JsonUtil.save(new File(Config.getDataDir(), "phrase.json"), mPhrase);
    }

    public List<String> getPhrase() {
        return mPhrase;
    }

    private void loadClipboard() {
        // ★ 2026-12-01：明文 JSON → App 私有 SQLite（AES-GCM 加密），只迁移一次
        ClipboardStore.get(this).migrateFromPlainFiles(new File(Config.getDataDir()));
        mClipboard = new ArrayList<>(ClipboardStore.get(this).load(ClipboardStore.KIND_TEXT));
    }

    /** ★ 2026-12-01 图片剪贴板历史（加密库里只存文件名）。 */
    private void loadClipboardImages() {
        ClipboardStore.get(this).migrateFromPlainFiles(new File(Config.getDataDir()));
        mClipboardImages = new ArrayList<>(ClipboardStore.get(this).load(ClipboardStore.KIND_IMAGE));
    }

    /** 图片历史（完整路径，新的在前）。Lua 剪贴板面板读它画缩略图。 */
    public ArrayList<String> getClipboardImages() {
        if (mClipboardImages == null) loadClipboardImages();
        File dir = new File(getExternalFilesDir(null), "sync");
        ArrayList<String> out = new ArrayList<>();
        for (String name : mClipboardImages) {
            out.add(new File(dir, name).getAbsolutePath());
        }
        return out;
    }

    /** 记一条图片历史（同步拉下来的 / 本地复制的都走这里；去重置顶，上限 20 条）。 */
    public void addClipboardImage(String fileName) {
        if (fileName == null || fileName.isEmpty()) return;
        if (mClipboardImages == null) loadClipboardImages();
        if (mClipboardImages.contains(fileName)) mClipboardImages.remove(fileName);
        mClipboardImages.add(0, fileName);
        // ★ 2026-10-22 超出上限的老条目连文件一起删：只移出列表不删盘的话，
        //   sync 目录会随「PC 每次复制同一张图都换个时间戳文件名」无限涨。
        ArrayList<String> evicted = new ArrayList<>();
        for (int i = mClipboardImages.size() - 1; i >= IMAGE_HISTORY_MAX; i--) {
            evicted.add(mClipboardImages.remove(i));
        }
        ClipboardStore.get(this).save(ClipboardStore.KIND_IMAGE, mClipboardImages);
        for (String name : evicted) deleteSyncedFile(name);
    }

    /** 删 sync 目录下的一个文件（图片历史淘汰/用户删除共用）。 */
    private void deleteSyncedFile(String name) {
        if (TextUtils.isEmpty(name)) return;
        try {
            File f = new File(new File(getExternalFilesDir(null), "sync"), name);
            if (f.exists() && !f.delete()) Log.w(TAG, "deleteSyncedFile: 删文件失败 " + f);
        } catch (Exception e) {
            Log.w(TAG, "deleteSyncedFile: " + e);
        }
    }

    /** 删一条图片历史（同时删文件，省得 sync 目录无限涨）。 */
    public void removeClipboardImage(int i) {
        if (mClipboardImages == null) loadClipboardImages();
        if (i < 0 || i >= mClipboardImages.size()) return;
        String name = mClipboardImages.remove(i);
        ClipboardStore.get(this).save(ClipboardStore.KIND_IMAGE, mClipboardImages);
        deleteSyncedFile(name);
    }

    /** ★★ 2026-12-10：一次清空文字剪贴板历史（内存 + 加密库只写一次）。
     *  面板「清空」按钮原本在 Lua 里逐条 removeClipboard(i)，每条都触发一次
     *  {@link ClipboardStore#save}（整库 DELETE + 逐条加密 INSERT），n 条 = n 次事务
     *  + O(n²) 次加密，全在主线程 ⇒ 条目一多就卡。这里一次 clear + 一次 save。 */
    public void clearClipboardText() {
        if (mClipboard != null && !mClipboard.isEmpty()) {
            mClipboard.clear();
            ClipboardStore.get(this).save(ClipboardStore.KIND_TEXT, mClipboard);
        }
        // ★ 2026-12-15：清空后正在显示的文字药丸要收起，否则还挂着一条已删掉的内容。
        dismissClipboardSuggestion();
    }

    /** ★★ 2026-10-31：只清空图片剪贴板历史（内存列表 + 磁盘文件），文字不动。
     *  剪贴板面板「清空」按钮点击走这条 —— 用户能单独清掉图片而不动文字。 */
    public void clearClipboardImages() {
        if (mClipboardImages == null) loadClipboardImages();
        int n = mClipboardImages.size();
        if (n == 0) return;
        for (String name : new ArrayList<>(mClipboardImages)) deleteSyncedFile(name);
        mClipboardImages.clear();
        ClipboardStore.get(this).save(ClipboardStore.KIND_IMAGE, mClipboardImages);
        Log.i(TAG, "clearClipboardImages: 清空 " + n + " 张图片历史");
    }

    /** ★★ 2026-10-31：清空整个剪贴板（文字 + 图片，含磁盘文件）。
     *  「短语」收藏是另一个 tab，不动它，避免误删用户手动收藏。长按「清空」走这条。 */
    public void clearAllClipboard() {
        if (mClipboard != null && !mClipboard.isEmpty()) {
            mClipboard.clear();
            ClipboardStore.get(this).save(ClipboardStore.KIND_TEXT, mClipboard);
        }
        clearClipboardImages();
        dismissClipboardSuggestion();
        Log.i(TAG, "clearAllClipboard: 文字 + 图片已全部清空");
    }

    /**
     * 从 Lua 剪贴板面板点图片：塞进系统剪贴板 + 立即插入当前编辑器。
     *
     * @param path {@link #getClipboardImages()} 返回的完整路径
     */
    public void pasteClipboardImage(String path) {
        if (TextUtils.isEmpty(path)) return;
        try {
            File f = new File(path);
            if (!f.exists()) {
                sendMsg("图片文件不存在");
                return;
            }
            Uri uri = android.content.FileProvider.getUriForFile(
                    this, getPackageName() + ".fileprovider", f);
            String mime = mimeOfFile(f.getName());
            applySyncedFile(uri, mime, f.getName());
            commitImageToEditor(uri, mime);
        } catch (Exception e) {
            Log.e(TAG, "pasteClipboardImage: " + e);
            sendMsg("粘贴图片失败");
        }
    }

    /** 按扩展名猜 MIME（和 ClipSyncManager 里那份保持一致）。 */
    private static String mimeOfFile(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".bmp")) return "image/bmp";
        if (n.endsWith(".heic")) return "image/heic";
        if (n.endsWith(".heif")) return "image/heif";
        return "image/png";
    }

    /**
     * 把图片插进当前编辑器（{@code InputConnection.commitContent}，API 24+）。
     *
     * <p>ToolbarView 药丸点击和 Lua 面板点图都走这里。返回 false = 目标 App 没声明
     * {@code contentMimeTypes}（很多国产 App 没声明），调用方应提示用户用 App 自己的
     * 「长按 → 粘贴」（URI 读权限在 setPrimaryClip 时已授给当前编辑器包）。
     */
    public boolean commitImageToEditor(Uri uri, String mime) {
        if (uri == null) return false;
        if (android.os.Build.VERSION.SDK_INT < 25) return false;
        try {
            android.view.inputmethod.InputConnection ic = getCurrentInputConnection();
            android.view.inputmethod.EditorInfo ei = getCurrentInputEditorInfo();
            if (ic == null || ei == null) return false;
            String[] supported = ei.contentMimeTypes;
            boolean ok = false;
            if (supported != null) {
                for (String m : supported) {
                    if (m != null && (m.equals(mime) || m.equals("*/*") || m.equals("image/*"))) {
                        ok = true;
                        break;
                    }
                }
            }
            if (!ok) return false;
            android.view.inputmethod.InputContentInfo ics =
                    new android.view.inputmethod.InputContentInfo(
                            uri, new ClipDescription("image", new String[]{mime}));
            return ic.commitContent(ics,
                    android.view.inputmethod.InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
                    null);
        } catch (Exception e) {
            Log.w(TAG, "commitImageToEditor: " + e);
            return false;
        }
    }

    public void addClipboard(String text) {
        if (mClipboard.contains(text))
            mClipboard.remove(text);
        mClipboard.add(0, text);
        for (int size = mClipboard.size() - 1; size >= mClipboardSize; size--) {
            mClipboard.remove(size);
        }
        ClipboardStore.get(this).save(ClipboardStore.KIND_TEXT, mClipboard);
    }

    public void removeClipboard(int i) {
        mClipboard.remove(i);
        ClipboardStore.get(this).save(ClipboardStore.KIND_TEXT, mClipboard);
    }

    public List<String> getClipboard() {
        return mClipboard;
    }

    /** ★ 2026-12-01：剪贴板收藏（Lua 面板专用，数据存加密库，不再落 SD 卡明文）。 */
    public String getClipboardFavorites() {
        List<String> lines = ClipboardStore.get(this).load(ClipboardStore.KIND_FAVORITE);
        StringBuilder sb = new StringBuilder();
        for (String s : lines) sb.append(s).append('\n');
        return sb.toString();
    }

    public void setClipboardFavorites(String data) {
        List<String> lines = new ArrayList<>();
        if (data != null) {
            for (String s : data.split("\n")) {
                if (!s.isEmpty()) lines.add(s);
            }
        }
        ClipboardStore.get(this).save(ClipboardStore.KIND_FAVORITE, lines);
    }

    public void showClipboardView(boolean b) {
        mRootInputView.showClipboardView(b);
    }

    /**
     * ★★ 2026-10-12 本地定制：把剪贴板内容显示到工具栏上（同文 ClipboardSuggestionUi 的行为）。
     * 由 {@link #registerClipEvents()} 的剪贴板监听调用。
     */
    public void showClipboardSuggestion(CharSequence text) {
        if (mRootInputView == null) return;
        final CharSequence t = text;
        // 剪贴板回调可能来自非 UI 线程 ⇒ 统一切回主线程
        mRootInputView.post(new Runnable() {
            @Override
            public void run() {
                if (mRootInputView != null) mRootInputView.showClipboardSuggestion(t);
            }
        });
    }

    /** ★ 2026-10-12：收起工具栏上的剪贴板建议条（任何按键都会调它）。 */
    public void dismissClipboardSuggestion() {
        if (mRootInputView == null) return;
        mRootInputView.dismissClipboardSuggestion();
    }

    /**
     * ★★ 2026-10-22 剪贴板同步：把服务器推来的文本写进系统剪贴板。
     *
     * <p>由 {@link ClipSyncManager} 轮询到新内容时调用（已切回主线程）。
     *
     * <p>顺序有讲究：先 {@link #addClipboard} 进历史 + 弹药丸，再
     * {@code setPrimaryClip}。这样即使系统监听器有 100ms 去抖把随后的
     * onPrimaryClipChanged 吞掉，内容也已经进了历史，不会「剪贴板变了但面板里没有」。
     *
     * <p>setPrimaryClip 触发的监听会回调 {@link ClipSyncManager#onLocalClip}，
     * 但那时 hash 命中 {@code lastRemoteHash} 被跳过 ⇒ 不会推回服务器形成循环。
     */
    public void applySyncedClip(String text) {
        if (TextUtils.isEmpty(text)) return;
        addClipboard(text);
        showClipboardSuggestion(text);
        try {
            if (manager != null) {
                manager.setPrimaryClip(ClipData.newPlainText("sync", text));
            }
        } catch (Exception e) {
            Log.e(TAG, "applySyncedClip: " + e);
        }
    }

    /**
     * ★★ 2026-10-22 剪贴板同步：把服务器推来的图片/文件塞进系统剪贴板。
     *
     * <p>URI 是自家 FileProvider 的（{@code com.nirenr.trime.fileprovider}，目录
     * {@code getExternalFilesDir("sync")}）。除 setPrimaryClip 外还做两件事：
     *
     * <ul>
     *   <li>给**当前编辑器 App** 授 URI 读权限 —— 它自己的「长按 → 粘贴」菜单读的是
     *       剪贴板里的 content:// URI，没权限会 SecurityException；</li>
     *   <li>先弹药丸再写剪贴板（避开监听器 100ms 去抖把同步内容吞掉）。</li>
     * </ul>
     *
     * <p>药丸点下去的粘贴走 {@code InputConnection.commitContent()}（IME 插入富内容
     * 的正道，会自动把读权限授给编辑器），目标 App 不支持时 Toast 提示。
     */
    public void applySyncedFile(Uri uri, String mime, String name) {
        if (uri == null) return;
        addClipboardImage(name); // 进图片历史 ⇒ Lua 剪贴板面板的缩略图区能看到
        showClipboardFileSuggestion(uri, mime, name);
        try {
            if (manager != null) {
                ClipData clip = new ClipData(
                        new ClipDescription(name, new String[]{mime}),
                        new ClipData.Item(uri));
                manager.setPrimaryClip(clip);
                grantUriToEditor(uri);
            }
        } catch (Exception e) {
            Log.e(TAG, "applySyncedFile: " + e);
        }
    }

    /** 把 FileProvider URI 的读权限授给当前编辑器（让它自己的粘贴菜单能读）。 */
    private void grantUriToEditor(Uri uri) {
        try {
            EditorInfo ei = getCurrentInputEditorInfo();
            String pkg = ei != null ? ei.packageName : null;
            if (pkg != null) {
                grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Log.i(TAG, "grantUriToEditor: " + pkg);
            }
        } catch (Exception e) {
            Log.w(TAG, "grantUriToEditor: " + e);
        }
    }

    /** 工具栏药丸显示图片剪贴板（同步拉下来 / 本地复制图片都走这里）。 */
    public void showClipboardFileSuggestion(Uri uri, String mime, String name) {
        if (mRootInputView == null) return;
        mRootInputView.showClipboardFileSuggestion(uri, mime, name);
    }

    private void showToolbarView(boolean b) {
        mRootInputView.showToolbarView(b);
    }

    // ★ 2026-10-12：语音输入状态常量（主题工具栏的语音键用它变色，让用户看到输入状态）
    public static final int VOICE_IDLE = 0;      // 空闲
    public static final int VOICE_LISTENING = 1; // 正在听（录音中）
    public static final int VOICE_BUSY = 2;      // 说完了，正在识别

    /** ★ 2026-10-12：把语音状态转发给输入视图（语音键变色） */
    public void setVoiceState(int state) {
        if (mRootInputView != null) {
            mRootInputView.setVoiceState(state);
        }
    }

    /** ★ 2026-11-22：录音音量 → 波形指示条（由 Speech.onAudioLevel 转发）。 */
    public void setVoiceLevel(float level) {
        if (mRootInputView != null) mRootInputView.setVoiceLevel(level);
    }

    /**
     * ★ 2026-11-22：点波形 = 结束这段录音。
     *
     * <p>与语音键的 click 走同一套开关语义（busy ⇒ stop，否则 start），
     * 但波形只在录音中显示，所以实际永远是「停」。
     */
    public void toggleVoiceFromWave() {
        if (mSpeech == null) return;
        SpeechLog.i("wave click: busy=" + mSpeech.isBusy());
        if (mSpeech.isBusy()) mSpeech.stop();
        else mSpeech.start();
    }

    public void restart() {
        mRime.restart();
    }

    private AlertDialog mDlg;

    public void sendMsg(final String text) {
        //Function.printStackTrace("sendMsg " + text);
        LuaActivity.logs.add(text);
        Log.w(TAG, "sendMsg: " + text);
        //sendMsgAux(text);
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    sendMsgAux(text);
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
        });
    }

    public void sendMsgAux(final String text) {
        Log.w(TAG, "sendMsgAux: " + text);
        //if(!isInputViewShown()&&PrefLauncher.getToken()==null){
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
        //return;
        //}
       /*if (mDlg == null) {
            mDlg=showListDialog(new AlertDialog.Builder(this)
                    .setTitle("提示")
                    .setAdapter( new ArrayListAdapter<>(this,new String[]{text}),null)
                    .setNegativeButton("取消",null)
                    .setOnDismissListener(new DialogInterface.OnDismissListener() {
                        @Override
                        public void onDismiss(DialogInterface dialog) {
                            mDlg=null;
                        }
                    })
                    .create());
        } else {
            ArrayListAdapter<String> adapter = (ArrayListAdapter<String>) mDlg.getListView().getAdapter();
            adapter.add(text);
        }*/
    }

    public LuaDialog createDialog(String title, String[] items) {
        LuaDialog dlg = new LuaDialog(this);
        dlg.setTitle(title);
        dlg.setItems(items);
        dlg.setNegativeButton(getString(R.string.cancel), null);
        return dlg;
    }

    public void setCandidates(ArrayList<String> list) {
        if (list == null) {
            list = new ArrayList<>();
        }
        ArrayList<CandidateItem> items = new ArrayList<CandidateItem>(list.size());
        for (String s : list) {
            items.add(new CandidateItem(s));
        }
        mRootInputView.setCandidates(items);
        mComposing = !items.isEmpty();
    }

    public void addCompositions(ArrayList<String> list) {
        mRootInputView.addCompositions(list);
    }

    public void setComposition(String list) {
        mRootInputView.setComposition(list);
    }

    public void setCompositionFromHtml(String list) {
        mRootInputView.setComposition(Html.fromHtml(list));
    }

    public void addCloud(String s) {

    }

    public void addCloud(String index, String comment) {

    }

    public void setCloudInputEnabled(boolean enabled) {
        if (!isActive()) return;
        Config.setCloudInput(enabled);
        mCloudSnapshot = null;
        if (mCloudInput != null) mCloudInput.reset();
        mRootInputView.refreshMenu();
        mRootInputView.invalidateComposingKeys();
        if (enabled) {
            Toast.makeText(this, "云输入已开启：拼音会发送至 Google 输入工具查询", Toast.LENGTH_LONG).show();
            scheduleCloudInput();
        }
    }
    public void setAiCloudInputEnabled(boolean enabled) {
        if (!isActive()) return;
        Config.setAiCloudInput(enabled);
        mAiCloudSnapshot = null;
        if (mAiCloudInput != null) mAiCloudInput.reset();
        mRootInputView.refreshMenu();
        mRootInputView.invalidateComposingKeys();
        if (enabled) {
            String source = ThemeManager.getAiClient() == null ? "蓝心小V" : "已配置的AI";
            Toast.makeText(this, "AI云输入已开启：当前编码和候选将发送至" + source + "查询", Toast.LENGTH_LONG).show();
            scheduleCloudInput();
        }
    }
    public void setCloudHistoryEnabled(boolean enabled) {
        Config.setCloudHistory(enabled);
        if (!isActive()) return;
        if (mRime != null) mRime.refreshCloudHistoryOptions();
        mRootInputView.refreshMenu();
        mRootInputView.invalidateComposingKeys();
    }
    private void scheduleCloudInput() {
        if (!Config.isCloudInput() && !Config.isAiCloudInput()) return;
        mHandler.removeCallbacks(mRefreshCloud);
        mHandler.postDelayed(mRefreshCloud, 20);
    }
    private void clearCloudInput() {
        mHandler.removeCallbacks(mRefreshCloud);
        mCloudSnapshot = null;
        if (mCloudInput != null) mCloudInput.reset();
        mAiCloudSnapshot = null;
        mAiCloudWords = java.util.Collections.emptyList();
        if (mAiCloudInput != null) mAiCloudInput.reset();
    }
    private boolean cloudEditorAllowed() {
        EditorInfo info = getCurrentInputEditorInfo();
        if (info == null || !mInputSessionActive || !canCompose) return false;
        int variation = info.inputType & InputType.TYPE_MASK_VARIATION;
        return (info.inputType & InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT
                && variation != InputType.TYPE_TEXT_VARIATION_PASSWORD
                && variation != InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                && variation != InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                && (info.imeOptions & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) == 0;
    }
    private void refreshCloudInput() {
        if (!isActive() || mCloudInput == null) return;
        if ((!Config.isCloudInput() && !Config.isAiCloudInput()) || !cloudEditorAllowed() || mRime == null || !mRime.isReady()
                || mRootInputView.getWindowVisibility() != View.VISIBLE || !mRootInputView.isShown()) {
            clearCloudInput(); return;
        }
        CloudInputSnapshot snapshot = mRime.cloudInputSnapshot(Config.isAiCloudInput());
        if (snapshot == null) { clearCloudInput(); return; }
        if (Config.isCloudInput()) {
            mCloudSnapshot = snapshot;
            mCloudInput.update(snapshot.key, snapshot.preedit, snapshot.eligible);
        }
        if (Config.isAiCloudInput() && mAiCloudInput != null) {
            mAiCloudSnapshot = snapshot; mAiCloudBackend = AiCloudInput.backendKey();
            try {
                mAiCloudInput.update(snapshot.key, AiCloudRequest.payload(snapshot, mAiCloudBackend),
                        snapshot.eligible && snapshot.raw.length() >= 2);
            } catch (org.json.JSONException e) { mAiCloudInput.reset(); }
        }
    }
    private void displayCloudCandidates(List<String> words) {
        if (!isActive() || mRootInputView == null) return;
        CloudInputSnapshot owner = mCloudSnapshot;
        ArrayList<String> visible = new ArrayList<>();
        if (owner != null && !words.isEmpty() && Config.isCloudInput() && cloudEditorAllowed() && mRime.isReady()) {
            CloudInputSnapshot current = mRime.cloudInputSnapshot();
            if (current != null && current.eligible && current.key.equals(owner.key))
                visible.addAll(CloudCandidateFilter.visible(words, current.local, 8));
        }
        mRootInputView.setCloudCandidates(owner == null ? "" : owner.key, visible);
    }
    public void pickCloudCandidate(String key, String word) {
        if (!isActive() || !Config.isCloudInput() || !cloudEditorAllowed() || !mRime.isReady()) return;
        CloudInputSnapshot current = mRime.cloudInputSnapshot();
        if (current == null || !current.eligible || !current.key.equals(key)) { clearCloudInput(); return; }
        mRime.rememberCloudCandidate(key, word);
        clearCloudInput();
        commitTextAndClearComposition(word);
    }

    private void displayAiCloudCandidates(List<String> words) {
        if (!isActive() || mRootInputView == null) return;
        CloudInputSnapshot owner=mAiCloudSnapshot;
        mAiCloudWords=java.util.Collections.emptyList();
        if(owner!=null&&!words.isEmpty()&&Config.isAiCloudInput()&&cloudEditorAllowed()
                &&mRime.isReady()&&mAiCloudBackend.equals(AiCloudInput.backendKey())){
            CloudInputSnapshot current=mRime.cloudInputSnapshot();
            if(current!=null&&current.eligible&&current.key.equals(owner.key))
                mAiCloudWords=CloudCandidateFilter.visible(words,current.local,8);
        }
        mRootInputView.setAiCloudCandidates(owner==null?"":owner.key,mAiCloudWords);
    }
    public void pickOnlineCandidate(boolean ai,String key,String word) {
        if(ai)pickAiCloudCandidate(key,word);else pickCloudCandidate(key,word);
    }
    public void pickAiCloudCandidate(String key,String word) {
        if(!isActive()||!Config.isAiCloudInput()||!cloudEditorAllowed()||!mRime.isReady()
                ||!mAiCloudWords.contains(word)||!mAiCloudBackend.equals(AiCloudInput.backendKey()))return;
        CloudInputSnapshot current=mRime.cloudInputSnapshot(true);
        if(current==null||!current.eligible||!current.key.equals(key)){clearCloudInput();return;}
        for(CloudInputSnapshot.Choice item:current.choices)if(item.text.equals(word)){
            clearCloudInput(); mRime.selectAiCloudCandidate(key,item.index,word); return;
        }
        mRime.rememberCloudCandidate(key,word);
        clearCloudInput();commitTextAndClearComposition(word);
    }

    public Rime getRime() {
        return mRime;
    }


    public Handler getHandler() {
        return mHandler;
    }
}
