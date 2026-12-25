/*
 * Copyright (C) 2015-present, osfans
 * waxaca@163.com https://github.com/osfans
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.osfans.trime;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Vibrator;
import android.speech.RecognitionListener;
import android.speech.RecognitionService;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.TextUtils;
import android.util.Log;
import android.view.accessibility.AccessibilityManager;
import android.widget.Toast;


import com.osfans.trime.data.opencc.OpenCCDictManager;
import com.osfans.trime.speech.DoubaoRecognizer;
import com.osfans.trime.speech.Recognizer;
import com.osfans.trime.speech.RecognizerListener;
import com.osfans.trime.speech.VivoRecognizer;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.util.AudioRecorderHelper;
import com.osfans.trime.util.Function;
import com.osfans.trime.util.SpeechLog;
import com.osfans.trime.core.Rime;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

import static android.Manifest.permission.RECORD_AUDIO;
import static android.content.Context.VIBRATOR_SERVICE;

/**
 * {@link RecognitionListener 語音輸入}
 */
class Speech implements RecognitionListener, RecognizerListener {
    public static final String RES_ID = "RES_ID";
    public static final String NAME = "NAME";
    public static final String config = "config";

    private final SoundPool mSoundPool;
    /** ★ 2026-11-22：语音「智能整理 / 撤销」状态管理（上滑润色、下滑撤销）。 */
    private final com.osfans.trime.speech.VoicePolishManager mPolish =
            new com.osfans.trime.speech.VoicePolishManager();
    /** ★ 2026-12-25：上屏前的本地词典校正（A 股全量名称 + 用户自定义词，同音纠错）。 */
    private final com.osfans.trime.speech.VoiceDictCorrector mDict;
    /** 引擎无关的识别器接口（豆包 / vivo 都实现它）。 */
    private Recognizer vSpeech;
    /** ★ 2026-10-22 上游 0.8.4：主题 {@code asr_config} 配了自定义 ASR 服务器时走它（优先于内置引擎）。 */
    private final AiClient mAsrClient;
    private AudioRecorderHelper mAudioRecorderHelper;
    private int mSoundCancel;
    private int mSoundError;
    private int mSoundStart;
    private int mSoundSuccess;
    private int mSoundEnd;
    private final Vibrator mVibrator;
    private int duration = 10;
    private SpeechRecognizer speech = null;
    private Intent recognizerIntent;
    private String TAG = "Speech";
    private Context context;
    private int state = STATE_CANCEL;
    /** ★ 2026-10-28：本次点击已经自动重试过几次（见 maybeRetryAfterEarlyError）。
     *  上限 {@link #MAX_AUTO_RETRY}，不会死循环。 */
    private int mAutoRetry = 0;
    /** 一次点击最多替用户重连几次。豆包 WS 走代理首次握手偶发被 reset，
     *  重连一次多半就成；给到 2 次是留余量，再多就是在跟用户耗时间了。 */
    private static final int MAX_AUTO_RETRY = 2;
    /**
     * ★ 2026-10-28：**起麦看门狗**。
     * <p>
     * 语义（改成「先开麦、后连网」之后）：从点下语音键到**连上服务端**（收到 onReady）。
     * 正常只要 0.3~0.5s，代理慢时 3s 左右。超时说明卡在某个不设超时的阻塞调用里
     * （DNS 解析、TLS 握手、设备注册都可能），界面会一直橙着、一个字都不出。
     * 到点强制 cancel + 报错，交给自动重试；重试用尽就回灰并提示。
     * <p>
     * 为什么是 12s：单次尝试的上限是「连接 4s + 握手 5s」= 9s，看门狗要略大于它，
     * 才不会把「慢但马上要成功」的会话误杀；又不能太大，否则网络真断时用户要干等。
     */
    private static final long START_WATCHDOG_MS = 12_000;
    /** 本场会话是否已经真正开始收音（进过 STATE_BEGIN）。没进过就失败 = 连不上，值得重试。 */
    private boolean mGotAudio = false;
    /**
     * ★ 2026-10-28：本场会话是否已经**连上服务端**（收到 onReady）。
     * <p>
     * 改成「先开麦、后连网」之后，{@link #mGotAudio} 在点下去 50ms 内就为 true 了，
     * 不能再拿它当「连接是否成功」的判据 —— 否则握手失败也不会自动重连。
     * 重试/看门狗一律看这个。
     */
    private boolean mGotReady = false;

    /** 起麦看门狗（见 {@link #START_WATCHDOG_MS}）。 */
    private final Runnable mStartWatchdog = new Runnable() {
        @Override
        public void run() {
            if (mGotReady || !isBusy()) return;
            SpeechLog.e("watchdog: not connected after " + START_WATCHDOG_MS + "ms, abort & retry");
            if (vSpeech != null) vSpeech.cancel();
            // onError 里会 setState(ERROR) ⇒ 触发自动重连；重试用尽则弹提示 + 回灰，
            // 绝不会一直橙着。
            onError("语音连接超时");
        }
    };

    // ★★ 2026-10-24 语音「实时上屏」
    //   true（默认）= 识别中的文字作为 composing 直接写进输入框（带下划线），
    //                 修正版到了整体覆盖，收尾时定稿 —— 用户在输入框里就能看到字。
    //   false        = 老行为：中间结果只画在键盘上方的预编辑浮条里，整段说完才一次性上屏。
    //   可用 pref voice_inline_composing=false 关掉（个别输入框对 composing 支持差时）。
    private final boolean mInline;
    /** inline 模式下输入框里当前 composing 的内容（用于取消/出错时判断要不要清）。 */
    private String mLastVoiceText = "";
    // ★ 2026-10-25 用户接管保护：
    //   实时上屏时文字是输入框里的 composing。用户在识别过程中点「发送」，App 会把输入框
    //   清空，而我们的会话还在跑 ⇒ 下一帧 onPartial 又把「整场累积文本」写回去，
    //   表现就是「已发送的文字 + 新收的音」全部再上屏一次。
    //   这里连续两次发现 composing 不在输入框里（一次可能是 App 刷新延迟，不轻信），
    //   就判定用户已经接管，立刻结束会话且**不再回写任何文字**。
    private int mComposingMiss = 0;
    /** 已被用户接管而中止的会话：后续迟到的 onPartial/onResult 一律丢弃。 */
    private boolean mAborted = false;
    /** 诊断：本场是否已经记录过第一帧 onPartial（每场只记一条，不刷屏）。 */
    private boolean mPartialLogged = false;
    /**
     * 「用户接管」巡查间隔。
     * <p>
     * ★ 2026-10-25 第二版：只靠 onPartial 触发检测是不够的 —— 用户往往是**说完了**
     * 才点发送，此时服务端不再推新帧，就没人去检查输入框，只能等 idle 阈值(1.2s)
     * 到点、收尾流程走完才变灰，表现就是「按了发送，麦克风还红 1~2 秒」。
     * 现在改成定时巡查：会话中每 150ms 看一次输入框，连续两次发现 composing 没了
     * 就判定被接管 ⇒ 最坏 ~300ms 收手。
     */
    private static final long TAKEOVER_CHECK_MS = 150;
    private final Handler mUi = new Handler(Looper.getMainLooper());
    private final Runnable mTakeoverCheck = new Runnable() {
        @Override
        public void run() {
            checkTakeover();
        }
    };
    public static final int STATE_DONE = -1;
    public static final int STATE_ERROR = -2;
    public static final int STATE_READY = 0;
    public static final int STATE_BEGIN = 1;
    public static final int STATE_END = 2;
    public static final int STATE_START = 3;
    public static final int STATE_CANCEL = -3;

    public Speech(TrimeService context) {
        this.context = context;
        mDict = new com.osfans.trime.speech.VoiceDictCorrector(context);
        // ★ 2026-10-24 恢复默认开启。
        //   之前回退是因为「重复上屏」——但根因不在 composing 本身，而在**分段判错**：
        //   当时靠文本相似度猜「这条是同一段的修正版还是新的一段」，猜错就整段重复。
        //   现在 DoubaoRecognizer 改用服务端给的 start_time/end_time 显式分段，
        //   整场文本恒为一条单调更新的字符串（见 parseResult），composing 只是被整体覆盖，
        //   结构上不可能重复。豆包输入法本身就是边说边写进输入框，用户要的也是这个。
        mInline = Function.getPref(context).getBoolean("voice_inline_composing", true);
        // ★ 2026-10-19：语音引擎选项已从设置里移除（只剩豆包），默认值同步改 doubao。
        //   vivo/system 分支代码保留作后路：手工把 pref 写成对应值仍可用。
        String[] name = Function.getPref(context).getString("recognition_service", "doubao").split("/");
        // ★ 2026-10-22 上游 0.8.4：主题 asr_config 配了自定义 ASR 服务器 ⇒ 用它（录音+HTTP 识别），
        //   没配才走内置引擎（豆包/vivo/系统）。默认仍是 doubao，不受影响。
        mAsrClient = ThemeManager.getAsrClient();
        if (name.length == 1) {
            if (mAsrClient != null && name[0].equals("ai")) {
                mAudioRecorderHelper = new AudioRecorderHelper();
            } else if (name[0].equals("vivo")) {
                vSpeech = new VivoRecognizer(context, this);
            } else if (name[0].equals("doubao")) {
                // 非官方「豆包输入法」流式语音识别（免费，无需火山引擎 token）
                vSpeech = new DoubaoRecognizer(context, this);
            } else {
                if (mAsrClient != null) {
                    mAudioRecorderHelper = new AudioRecorderHelper();
                } else {
                    vSpeech = new VivoRecognizer(context, this);
                }
                /* speech = SpeechRecognizer.createSpeechRecognizer(context);
                if (speech != null)
                    speech.setRecognitionListener(this);*/
            }
        } else {
            try {
                Log.i(TAG, "Speech: " + name[1] + ":" + name[2]);
                speech = SpeechRecognizer.createSpeechRecognizer(context, new ComponentName(name[1], name[2]));
                if (speech != null)
                    speech.setRecognitionListener(this);
            } catch (Exception e) {
                e.printStackTrace();

                speech = SpeechRecognizer.createSpeechRecognizer(context);
                if (speech != null)
                    speech.setRecognitionListener(this);
            }
        }
        mVibrator = (Vibrator) context.getSystemService(VIBRATOR_SERVICE);
        SharedPreferences pref = Function.getPref(context);
        duration = (int) (pref.getInt("key_vibrate_duration", duration) * 1.5);

        /*if(!SpeechRecognizer.isRecognitionAvailable(context)){
            HashMap<String, ComponentName> list = getService(context);
            Log.i(TAG, "Speech: "+list);
        //}
        if(!list.isEmpty()){
            speech =  SpeechRecognizer.createSpeechRecognizer(context,list.values().iterator().next());
        }*/
        // ★ 2026-10-30：提示音改走「系统音效」流（USAGE_ASSISTANCE_SONIFICATION），
        //   不再挂在 STREAM_MUSIC 上。
        //   原因：语音期间会把媒体音量调到 0（见 DoubaoRecognizer.muteMediaForVoice），
        //   提示音若还走 STREAM_MUSIC，就等于连「叮」一起静音 —— 用户全程听不到任何
        //   开始/结束反馈，只能看界面。换到音效流后，媒体音乐照样被静音，但提示音还在。
        mSoundPool = new SoundPool.Builder().setMaxStreams(4)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build())
                .build();
        mSoundCancel = mSoundPool.load(context, R.raw.speech_recognition_cancel, 1);
        mSoundError = mSoundPool.load(context, R.raw.speech_recognition_error, 1);
        mSoundStart = mSoundPool.load(context, R.raw.speech_recognition_start, 1);
        mSoundSuccess = mSoundPool.load(context, R.raw.speech_recognition_success, 1);
        mSoundEnd = mSoundPool.load(context, R.raw.speech_speech_end, 1);

    }


    private HashMap<String, ComponentName> getService(Context context) {
        HashMap<String, ComponentName> appMap = new HashMap<>();
        ArrayList<String> list = new ArrayList<String>();
        PackageManager manager = context.getPackageManager();
        Intent mainIntent = new Intent(RecognitionService.SERVICE_INTERFACE); //取出Intent 为Action_Main的程序
        List<ResolveInfo> apps = manager.queryIntentServices(mainIntent, 0); //利用包管理器将起取出来
        Collections.sort(apps, new ResolveInfo.DisplayNameComparator(manager));

        int count = apps.size();
        for (int i = 0; i < count; i++) {
            //ApplicationInfo application = new ApplicationInfo();
            ResolveInfo info = apps.get(i);

            CharSequence title = info.loadLabel(manager);
            ComponentName componentName = new ComponentName(
                    info.serviceInfo.applicationInfo.packageName,
                    info.serviceInfo.name);
            appMap.put(title.toString(), componentName);
        }
        return appMap;
    }

    private void playSound(int id) {
        mSoundPool.play(id, 0.5f, 0.5f, 0, 0, 1);
        vibrate();
    }

    public void vibrate() {
        if (mVibrator != null) {
            mVibrator.cancel();
            mVibrator.vibrate(duration);
        }
    }

    private void alert(String text) {
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show();
    }


    public void start() {
        if (speech == null && vSpeech == null && mAsrClient == null) {
            alert("未正确设置识别引擎");
            playSound(mSoundError);
            return;
        }
        Log.i(TAG, "start " + state);
        SpeechLog.i("start state=" + stateName(state));
        mAutoRetry = 0;   // ★ 2026-10-28：用户每次点击都重新给足自动重试的机会
        // ★★ 2026-10-19：会话**仍在进行**时被再次点击（豆包长会话 VAD 连续识别，
        //   最多 60s 不自动结束），旧逻辑映射成 stop()/cancel()——用户看到的是
        //   「第二次点麦克风没反应」（其实只是把还在进行的会话结束了）。
        //   现在改成：先静默结束旧会话，立刻开新的 ⇒ 每次点击都是一次全新语音输入。
        switch (state) {
            case STATE_BEGIN:
            case STATE_START:
            case STATE_READY:
            case STATE_END:
                if (mAudioRecorderHelper != null)
                    mAudioRecorderHelper.stopRecord(); // 自定义 ASR：丢弃上一段，开新会话
                if (vSpeech != null) vSpeech.cancel();
                if (speech != null) speech.cancel();
                if (mInline) {
                    // ★ 2026-10-24：已识别的字已经实时写在输入框里了 ⇒ 定稿保留，
                    //   再开新会话接着往下写。这同时解决豆包 60s 硬上限的问题：
                    //   快到点时再点一下语音键，前面说的内容不会丢。
                    TrimeService t = TrimeService.getInstance();
                    if (t != null) {
                        if (mLastVoiceText != null && !mLastVoiceText.isEmpty())
                            t.finishVoiceComposing();
                        t.setComposingText("");
                    }
                    mLastVoiceText = "";
                } else {
                    showPartial("");
                }
                startListening();
                return;
            default:
                startListening();
        }
    }

    private void startListening() {
        // ★ 2026-10-28：这里曾经加过 `if (vSpeech.isActive()) vSpeech.cancel()`，然后因为
        //   「重试那次 1ms 就 run error」被撤掉 —— 真因是当时 cancel() **不推进会话代际**：
        //   旧线程不认为自己过期，finally 里照样 cleanup()，把新会话刚建好的 socket 关掉。
        //   现在 DoubaoRecognizer.cancel() 会 mGen.incrementAndGet()、startInputting() 会复位
        //   mCancelled，这条链路已经安全，所以下面 vSpeech 分支又加回了这个防御性 cancel。
        mGotAudio = false;   // 新会话：还没开始收音
        mGotReady = false;   // 新会话：还没连上服务端
        // ★ 2026-10-25：每次开新会话都清掉「用户接管」标记，否则上一轮点了发送之后
        //   所有后续语音都会被 onPartial/onResult 直接丢弃（看着像语音失灵）。
        mAborted = false;
        mPartialLogged = false;
        stopTakeoverCheck();
        if (mInline) {
            TrimeService t = TrimeService.getInstance();
            if (t != null) {
                // 新会话：忘掉上一轮「写了什么」，否则会拿旧记录比对、误判成被接管
                t.resetVoiceComposing();
                // 语音的 composing 与 Rime 的预编辑是两套状态：用户刚打了拼音没选字就点语音时，
                // 先把拼音提交上屏，否则两边会互相覆盖。
                t.flushRimeComposition();
            }
        }
        if (mAudioRecorderHelper != null) {
            mAudioRecorderHelper.startRecord();
            setState(STATE_BEGIN);   // ★ 走 setState：ASR 路径也要让语音键变红（上游直接赋值不刷新 UI）
        } else if (vSpeech != null) {
            // ★ 2026-10-28：上一场若还没彻底收尾（mRunning 仍为 true），
            //   startInputting() 里的 `if (mRunning) return;` 会直接吞掉这次点击 ——
            //   表现就是「点了麦克风没反应」。这里先 cancel 让它立刻过期。
            //   现在 cancel() 会推进会话代际、startInputting() 会复位 mCancelled，
            //   旧线程因此不会再关掉新会话的 socket（这条链路以前正是「1ms 就 run error」的根因）。
            final boolean wasActive = vSpeech.isActive();
            if (wasActive) vSpeech.cancel();
            SpeechLog.i("startListening: vSpeech.startInputting() wasActive=" + wasActive);
            vSpeech.startInputting();
            setState(STATE_START);
        } else if (speech != null) {
            recognizerIntent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            //recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "en");
            //recognizerIntent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.getPackageName());
            //recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            //recognizerIntent.putExtra(RecognizerIntent.EXTRA_PROMPT, "開始語音");
            speech.startListening(recognizerIntent);
            setState(STATE_START);
        }
        // 起麦看门狗：真正进 STATE_BEGIN（或收尾）时在 setState 里撤掉
        mUi.removeCallbacks(mStartWatchdog);
        mUi.postDelayed(mStartWatchdog, START_WATCHDOG_MS);
    }

    public void cancel() {
        stopTakeoverCheck();
        playSound(mSoundCancel);
        setState(STATE_CANCEL);
        vibrate();
        // ★ 2026-10-24：inline 模式下 showPartial("") 会把输入框里的 composing 清掉，
        //   正是「取消 = 这段不要了」的语义。
        showPartial("");
        // ★ 2026-10-22：自定义 ASR 路径也要把录音停掉（上游漏了 ⇒ 取消后麦克风一直录、
        //   ByteArrayOutputStream 无限涨）
        if (mAudioRecorderHelper != null)
            mAudioRecorderHelper.stopRecord();
        if (vSpeech != null)
            vSpeech.cancel();
        if (speech != null)
            speech.cancel();
    }

    public void stop() {
        Log.i(TAG, "stop");
        vibrate();
        if (mAudioRecorderHelper != null) {
            // ★ 2026-10-28：已经在「识别中」了就别再提交一次（重复点语音键会 stop 两次，
            //   第二次 stopRecord() 拿不到数据、recognizeAudio(null) 白跑一趟）。
            if (state == STATE_END) return;
            setState(STATE_END);
            playSound(mSoundEnd);
            byte[] bs = mAudioRecorderHelper.stopRecord();
            mAsrClient.recognizeAudio(bs, new AiClient.AiCallback() {
                @Override
                public void onSuccess(String result) {
                    Log.w(TAG, "onSuccess: " + result);
                    playSound(mSoundSuccess);
                    setState(STATE_DONE);
                    TrimeService trime = TrimeService.getInstance();
                    if (trime == null) return;
                    boolean s2t2 = Function.getPref(context).getBoolean("voice_input_s2t", false);
                    boolean s2t = !Rime.getRimeOption("simplification");
                    if (result != null) {
                        if (s2t2) {
                            if (s2t)
                                result = OpenCCDictManager.convertLine(result, "s2t.json");
                            else
                                result = OpenCCDictManager.convertLine(result, "t2s.json");
                        }
                        Object ret = ThemeManager.callFunction("onSpeechResults", result);
                        if (ret != null) {
                            if (ret.equals(Boolean.FALSE))
                                return;
                            if (ret instanceof String)
                                result = ret.toString();
                        }
                        trime.commitText(result, false); // 同内置引擎：语音整句不进词组词流
                    }
                }

                @Override
                public void onFailure(Exception e) {
                    Log.w(TAG, "onFailure: " + e.getMessage());
                    setState(STATE_ERROR);
                    playSound(mSoundError);
                }
            });
            return;
        }
        if (vSpeech != null) {
            // ★ 2026-12-15 回退「点停即定稿」：曾经在这里立刻 finishVoiceComposing()，
            //   但 onResult 的最终版（二遍/三遍修正版）是靠 setComposingText **整体覆盖**
            //   composing 区上屏的；提前定稿后 composing 区没了，最终版会被当作新文本
            //   追加在已定稿的那段后面 ⇒ 同一句话重复一遍（用户 11:40 实测）。
            //   所以必须让 composing 挂着，等 onResult 覆盖后再定稿；延迟靠缩短握手等待解决。
            SpeechLog.i("stop: vSpeech.stop()");
            vSpeech.stop();
            // ★ 2026-10-28：立刻回灰。引擎要等 FinishSession/FinishTask 握手完才回调 onEnd，
            //   这中间有 1~2s，期间一直是橙的 —— 用户点了「停」却看着还亮着，以为没反应。
            //   文字不受影响：已识别的部分早已作为 composing 写进输入框，最终结果回来还会覆盖一次。
            setState(STATE_DONE);
        }
        if (speech != null)
            speech.stopListening();
    }

    /**
     * ★ 2026-12-22：后台预热语音连接（键盘弹出时由 TrimeService 调用）。
     * 豆包引擎会先建好一条只握手、未建会话的连接放池里，点语音键时直接用它。
     */
    public void prewarm() {
        if (vSpeech != null) vSpeech.prewarm();
    }

    public void destroy() {
        if (mAudioRecorderHelper != null)
            mAudioRecorderHelper.release();
        if (vSpeech != null)
            vSpeech.cancel();
        if (speech != null)
            speech.cancel();
        if (speech != null)
            speech.destroy();
        if (vSpeech != null)
            vSpeech.destroy();
        // ★ 2026-10-22 自定义 ASR 路径：释放 AudioRecord，否则麦克风句柄跟着 IME 一直占着
        if (mAudioRecorderHelper != null)
            mAudioRecorderHelper.release();
        vSpeech = null;
        speech = null;
    }

    @Override
    public void onBeginningOfSpeech() {
        setState(STATE_BEGIN);
        Log.i(TAG, "onBeginningOfSpeech");
    }

    @Override
    public void onBufferReceived(byte[] buffer) {
        //Log.i(TAG, "onBufferReceived: " + buffer);
    }

    @Override
    public void onEndOfSpeech() {
        setState(STATE_END);
        Log.i(TAG, "onEndOfSpeech");
        playSound(mSoundEnd);
        //alert("正在识别...");
    }

    @Override
    public void onError(int errorCode) {
        setState(STATE_ERROR);
        showPartial("");
        //speech.stopListening();
        //speech.destroy();
        String errorMessage = getErrorText(errorCode);
        alert(errorMessage);
        playSound(mSoundError);
    }

    @Override
    public void onEvent(int arg0, Bundle arg1) {
        Log.i(TAG, "onEvent");
    }

    @Override
    public void onPartialResults(Bundle arg0) {
        Log.i(TAG, "onPartialResults");
    }

    @Override
    public void onReadyForSpeech(Bundle arg0) {
        setState(STATE_READY);
        Log.i(TAG, "onReadyForSpeech");
        //alert("开始说话：");
        playSound(mSoundStart);
        vibrate();
    }

    @Override
    public void onResults(Bundle results) {
        if (speech == null)
            return;
        //stop();
        playSound(mSoundSuccess);
        setState(STATE_DONE);
        showPartial("");
        //Log.i(TAG, "onResults"+results);
        TrimeService trime = TrimeService.getInstance();
        if (trime == null) return;
        ArrayList<String> matches = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        //String opencc_config = Function.getPref(context).getString("voice_input_s2t_config","none");
        boolean s2t2 = Function.getPref(context).getBoolean("voice_input_s2t", false);
        boolean s2t = !Rime.getRimeOption("simplification");
        if (matches != null) {
            for (String result : matches) {
                if (s2t2) {
                    if (s2t)
                        result = OpenCCDictManager.convertLine(result, "s2t.json");
                    else
                        result = OpenCCDictManager.convertLine(result, "t2s.json");
                }
                Object ret = ThemeManager.callFunction("onSpeechResults", result);
                if (ret != null) {
                    if (ret.equals(Boolean.FALSE))
                        return;
                    if (ret instanceof String)
                        result = ret.toString();
                }
                trime.commitText(result, false); // ★ 2026-10-19：语音整句提交不进词组词流（否则整句里的词组会乱报）
            }
        }
    }

    @Override
    public void onRmsChanged(float rmsdB) {
        //Log.i(TAG, "onRmsChanged: " + rmsdB);
    }

    /** ★ 2026-11-22：自定义引擎（豆包）录音音量 → 波形指示条。 */
    @Override
    public void onAudioLevel(float level) {
        TrimeService trime = TrimeService.getInstance();
        if (trime != null) trime.setVoiceLevel(level);
    }

    private static String getErrorText(int errorCode) {
        String message;
        switch (errorCode) {
            case SpeechRecognizer.ERROR_AUDIO:
                message = "錄音錯誤";
                break;
            case SpeechRecognizer.ERROR_CLIENT:
                message = "客戶端錯誤";
                break;
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                message = "权限不足";
                break;
            case SpeechRecognizer.ERROR_NETWORK:
                message = "網絡錯誤";
                break;
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                message = "網絡超時";
                break;
            case SpeechRecognizer.ERROR_NO_MATCH:
                message = "未能識別";
                break;
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                message = "識別服務忙";
                break;
            case SpeechRecognizer.ERROR_SERVER:
                message = "服務器錯誤";
                break;
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                message = "無語音輸入";
                break;
            default:
                message = "未知錯誤";
                break;
        }
        return message;
    }

    public int getState() {
        return state;
    }

    /**
     * ★ 2026-10-28：会话是否进行中（正在听 / 正在识别）。
     * <p>
     * 工具栏语音键改成**开关式**后靠它判断该 start 还是 stop：
     * 灰（空闲）点一下开始；橙（进行中）点一下结束。
     * 原来每次点击都无条件 {@link #start()}（内部把「进行中」当重启），
     * 所以橙色状态点一下永远回不到灰。
     */
    public boolean isBusy() {
        switch (state) {
            case STATE_BEGIN:
            case STATE_START:
            case STATE_READY:
            case STATE_END:
                return true;
            default:
                return false;
        }
    }

    private static String stateName(int s) {
        switch (s) {
            case STATE_DONE: return "DONE";
            case STATE_ERROR: return "ERROR";
            case STATE_READY: return "READY";
            case STATE_BEGIN: return "BEGIN";
            case STATE_END: return "END";
            case STATE_START: return "START";
            case STATE_CANCEL: return "CANCEL";
            default: return String.valueOf(s);
        }
    }

    // ★★ 2026-10-12：语音输入状态可视化
    //   原来点完语音键，除了提示音之外屏幕上没有任何变化，用户不知道到底在不在录。
    //   现在：① 状态变化 ⇒ 通知界面给工具栏的语音键变色（正在听=红 / 正在识别=橙）
    //        ② 中间识别结果 ⇒ 用 setComposingText 实时显示在预编辑条上
    private void setState(int s) {
        if (s != state) SpeechLog.i("setState " + stateName(state) + " -> " + stateName(s));
        if (s == STATE_BEGIN) mGotAudio = true;   // 已经进到"开始收音"，后续失败算正常失败
        // 起麦看门狗：开始收音了就撤（成功），收尾了也撤（失败已由 onError 处理）
        if (s == STATE_BEGIN || s == STATE_DONE || s == STATE_ERROR || s == STATE_CANCEL)
            mUi.removeCallbacks(mStartWatchdog);
        state = s;
        notifyVoiceState();
        maybeRetryAfterEarlyError(s);
    }

    /**
     * ★ 2026-10-28：**启动即失败**自动重试一次。
     * <p>
     * 豆包 ASR 要连服务端（走代理），首次 WS 握手偶发被 reset，而且 {@code connect()}
     * 要卡 ~6s 才抛错。日志特征：{@code run error} +
     * {@code session done: audioFrames=0 taskStarted=false sessionStarted=false}。
     * 用户看到的就是「点一下变橙，但麦克风根本没起来；再点一次才行」——这里替用户点第二次。
     * <p>
     * 判据是「**这一场从来没进过 STATE_BEGIN**」（= 一帧都没采到），不是固定时间窗口：
     * 那种失败不可能是「说完了没识别出来」，重试不会重复上屏。
     * 每次点击最多重试 {@link #MAX_AUTO_RETRY} 次，不会死循环。
     * 重试期间**不弹错误提示**（见 onError）：用户只点了一下，不该先看到报错再看到成功。
     */
    private void maybeRetryAfterEarlyError(int s) {
        // 只给自定义 ASR 引擎（豆包/vivo）重试：系统 SpeechRecognizer 与 asr_config 的
        // HTTP 路径重试语义不同（后者可能重复提交），不能一概而论。
        if (vSpeech == null) return;
        if (s != STATE_ERROR || mGotReady || mAutoRetry >= MAX_AUTO_RETRY) return;
        mAutoRetry++;
        SpeechLog.i("error before recording started, auto retry " + mAutoRetry + "/" + MAX_AUTO_RETRY);
        mUi.postDelayed(new Runnable() {
            @Override
            public void run() {
                // 用户在等待期间自己又点了一下 / 已经开新会话 ⇒ 别再抢着开一条
                if (!isBusy()) startListening();
            }
        }, 400L * mAutoRetry);
    }

    private void notifyVoiceState() {
        final TrimeService trime = TrimeService.getInstance();
        if (trime == null || trime.getHandler() == null)
            return;
        final int s = state;
        trime.getHandler().post(new Runnable() {
            @Override
            public void run() {
                int v;
                switch (s) {
                    case STATE_READY:
                    case STATE_START:
                    case STATE_BEGIN:
                        v = TrimeService.VOICE_LISTENING;
                        break;
                    case STATE_END:
                        v = TrimeService.VOICE_BUSY;
                        break;
                    default:
                        // ★ 2026-10-28：终态一律回灰。
                        //   曾经这里加过「引擎 isActive 就保持橙色」来压掉「闪一下灰」，
                        //   结果**把真正的失败也藏了**：连接失败 → ERROR，但引擎对象还没清完
                        //   ⇒ 图标一直橙着、其实没在录音，用户以为在录，说完了什么都没有。
                        //   闪灰的真正根因是「抬手把键面颜色刷回默认」，已由
                        //   KeyView.mLockTextColor 解决，这里不需要再兜。
                        v = TrimeService.VOICE_IDLE;
                        break;
                }
                trime.setVoiceState(v);
            }
        });
    }

    /**
     * ★★ 2026-10-24：中间/最终识别结果的显示。
     * <p>
     * inline 模式（默认）：直接把文本作为 composing 写进**输入框**（带下划线）。
     * 服务端晚到的修正版再调一次本方法整体覆盖即可 —— composing 是可替换区域，
     * 不存在「首版已经 commit 出去、修正版只能追加」的重复上屏问题。
     * <p>
     * 老模式：只画在键盘上方的预编辑浮条里，等整段识别完再一次性 commitText。
     */
    private void showPartial(String text) {
        TrimeService trime = TrimeService.getInstance();
        if (trime == null) return;
        String t = text == null ? "" : text;
        if (mInline) {
            if (t.isEmpty()) {
                mComposingMiss = 0;
                mLastVoiceText = t;
                trime.clearVoiceComposing();   // 空 = 清掉输入框里的 composing
            } else {
                // ★ 2026-10-25：写之前先确认「上次写的还在不在输入框里」。
                //   用户点了发送 ⇒ 输入框被清空 ⇒ 不能再按整场累积文本写回去，
                //   否则已发送的那段会跟着新内容一起又出现一遍。
                //   连续两次判否才动手（一次可能只是 App 的刷新延迟）。
                //   ★ 2026-10-29：这里也改用三态判断 —— 用户只是按了删除改字时，
                //   要保留剩下的字并定稿，不能当成「已发送」收尾（否则下划线一直挂着）。
                // ★ 2026-12-15：这里只跳过这一帧、**不累计 mComposingMiss**。
                //   连续两帧 partial（间隔可能只有 100ms）各判否一次就会立刻 abort 整场语音，
                //   而 App 刷新滞后完全可能连续两帧读不到。真正的接管判定交给 150ms 的定时巡查
                //   （连续两次巡查判否 ≈ 300ms），这里多判一次只会让误杀来得更快。
                if (!trime.isVoiceComposingIntact()) {
                    return; // 本帧先不写，下一帧/巡查再确认
                }
                mComposingMiss = 0;
                mLastVoiceText = t;
                trime.setVoiceComposingText(t);
                // 开始/续期定时巡查：用户可能说完才点发送，那时不会再有新帧来触发检测
                startTakeoverCheck();
            }
            // 输入框里已经有字了，浮条再显示一份只会重复 ⇒ 顺手清掉
            trime.setComposingText("");
        } else {
            trime.setComposingText(t);
        }
    }

    /**
     * ★★ 2026-10-29：**用户在语音识别过程中改动了输入框**（最典型：按删除键改错字）。
     *
     * <p>语义：已经识别出来的字<b>全部保留并定稿</b>，本次会话静默结束；之后就是普通
     * 已上屏文本，可以随便逐字删改、也能接着打字。
     *
     * <p>为什么要「定稿 + 结束」而不是「删一个字继续识别」：
     * 识别结果是<b>整场累积文本</b>，下一帧 partial 一到达就会把整句重新写一遍，
     * 用户刚删掉的字会立刻长回来 —— 边识别边改在协议层就不可能成立。
     * 所以正确的做法是「你一动手，我就把这句交给你」，而不是跟用户抢输入框。
     *
     * <p>与 {@link #abortByUserTakeover()} 的分工：那个用于「App 把输入框清空了
     * （点了发送）」，此刻一个字都不能再写；这里用于「用户只动了几个字」，
     * 剩下的必须留下 —— 所以先定稿，再静默收尾。
     */
    public void onUserEdit() {
        // ★★ 2026-10-30：**不再要求 isBusy()**。
        //   根因：豆包 VAD 判定说完 ⇒ onEnd 立刻 setState(DONE) ⇒ isBusy() 变 false，
        //   但服务端的最终结果还要 ~0.8s 才回来（日志：13.971 DONE → 14.775 result）。
        //   用户在这段窗口里按退格，原来这里直接 return ⇒ mAborted 没置位 ⇒
        //   迟到的 onResult 把整句重新写一遍 ⇒ 「末尾删除后整句重复上屏」。
        //   现在无条件收尾：mAborted 置位后，迟到的 onPartial/onResult/onError 全被丢弃；
        //   cancel() 也让引擎自己不再送最终结果（会话本就该结束了）。
        SpeechLog.i("user edited input box: finish composing & abort session (busy=" + isBusy() + ")");
        abortByUserTakeover(true);
    }

    private void abortByUserTakeover() {
        abortByUserTakeover(false);
    }

    /**
     * 用户在识别过程中接管了输入框（最典型的就是点了「发送」）。
     * <p>
     * 此时必须做到两件事：<b>立刻结束会话</b>（不再继续收音），
     * 并且<b>绝不把已识别文本再回写一次</b> —— 用户已经把文字发出去了，
     * 再写一遍就是重复上屏。
     * <p>
     * 注意不能走 {@link #cancel()}：那个会 showPartial("") 把输入框清空，
     * 而此刻输入框里的内容是用户自己的（发送后可能已经开始打新字），不能动。
     *
     * @param keepText true = 用户只是改了几个字（按了删除），已识别的文本要**定稿保留**；
     *                 false = App 把输入框清空了（点了发送），一个字都不能再动。
     *                 <p>
     *                 顺序很关键：先置 {@code mAborted} 再定稿 —— 否则定稿与 cancel 之间
     *                 挤进一帧 partial，会把这句重新写成 composing，用户刚定稿的字又变回下划线。
     */
    private void abortByUserTakeover(boolean keepText) {
        Log.i(TAG, "input box taken over by user (keepText=" + keepText + "), aborting voice session");
        mAborted = true;          // 先掐掉后续 onPartial / onResult / onError
        stopTakeoverCheck();
        if (mInline) {
            TrimeService t = TrimeService.getInstance();
            // ★★ 2026-12-15：**无论 keepText 与否，只要还挂着语音 composing 记录就收尾定稿**。
            //   以前 keepText=false 分支只 resetVoiceComposing()、不碰输入框 ⇒ 输入框里的
            //   composing span 还留着（只是我们忘了记录）。用户随后一「改字」（点编辑盘 /
            //   打字 / commitText），App 的 replaceText 会把**整个 composing 区**替换成新字
            //   ⇒ 已上屏的整句话全消失 —— 这正是历史 bug（f7e3e793）复现的机制。
            //   finishVoiceComposing() 幂等：记录为空直接跳过；输入框已被 App 清空时
            //   finishComposingText() 也无副作用。
            if (t != null) t.finishVoiceComposing();
        }
        mLastVoiceText = "";
        if (vSpeech != null) vSpeech.cancel();
        if (speech != null) speech.cancel();
        setState(STATE_DONE); // 立刻回灰：别等 idle 阈值到点、收尾流程走完
    }

    /** 启动（或续期）「输入框被接管」定时巡查。 */
    private void startTakeoverCheck() {
        if (!mInline) return;
        mUi.removeCallbacks(mTakeoverCheck);
        mUi.postDelayed(mTakeoverCheck, TAKEOVER_CHECK_MS);
    }

    private void stopTakeoverCheck() {
        mUi.removeCallbacks(mTakeoverCheck);
        mComposingMiss = 0;
    }

    /**
     * 定时巡查一次：输入框里我们写的 composing 还在不在。
     * 连续两次判否才收手（一次可能只是目标 App 的刷新延迟）。
     */
    private void checkTakeover() {
        if (!mInline || mAborted) return;
        TrimeService trime = TrimeService.getInstance();
        if (trime == null) return;
        if (mLastVoiceText == null || mLastVoiceText.isEmpty()) return; // 还没写过字
        if (trime.isVoiceComposingIntact()) {
            mComposingMiss = 0;
            mUi.postDelayed(mTakeoverCheck, TAKEOVER_CHECK_MS);
            return;
        }
        if (handleComposingMismatch(trime)) return;
        mUi.postDelayed(mTakeoverCheck, TAKEOVER_CHECK_MS);
    }

    /**
     * ★★ 2026-10-29：输入框里的语音 composing 与我们的记录对不上了 —— 分清两种原因。
     *
     * <ul>
     *   <li><b>用户改了几个字</b>（按删除改错字）：已识别的字要<b>保留并定稿</b>，
     *       下划线消失，之后是普通文本随便改。这是 {@link #onUserEdit()}。</li>
     *   <li><b>输入框被清空 / 换成别的内容</b>（点了发送）：一个字都不能再写，
     *       否则已发出去的内容会被重新写一遍。这是 {@link #abortByUserTakeover(boolean)}。</li>
     * </ul>
     *
     * <p>以前这里只有「在 / 不在」两种判断，一律按后者处理 ⇒ 用户按一下删除，
     * 整句被当成「已发送」收尾，剩下的字虽然没被清掉，但下划线一直挂着、也改不了。
     *
     * @return true 表示已经处理过（会话已收尾），调用方应立刻 return
     */
    private boolean handleComposingMismatch(TrimeService trime) {
        if (++mComposingMiss < 3) return false;   // 一两次可能只是 App 的刷新延迟（150ms×2≈300ms）
        // ★ 2026-12-16：PARTIAL（用户改了几个字）与 GONE（被清空/发送）现在都走
        //   takeOverByEdit()（定稿保留已识别的字 + cancel 立即恢复音量），只留日志区分。
        int st = trime.voiceComposingState();
        SpeechLog.i("composing mismatch state=" + st + " -> commit & end session (cancel, restore volume)");
        takeOverByEdit();
        return true;
    }

    /**
     * ★★ 2026-12-15：回读发现输入框对不上 ⇒ 用户/App 动了那段字。
     *
     * <p><b>模仿豆包输入法的关键区别在这里</b>：豆包（classes2.dex，
     * ImeProcessAsrInputBy-CR）发现用户改字时只做两件事 ——
     * ① 按光标漂移重算并把 composing 区域重新对齐；
     * ② <b>识别会话继续跑，绝不 cancel</b>。所以它不会出现「说一半停住」。
     *
     * <p>我们原来的做法是 {@link #abortByUserTakeover(boolean)} 直接
     * {@code vSpeech.cancel()} 掐掉整场 —— 而回读判据在微信这类自绘输入框上
     * 会误判（把「光标点到句中/选区」当成「输入框被清空」），于是正在说话的用户
     * 被整场掐断：字停在那儿，后面说的全部不再上屏。这就是「说一半停住」的根因。
     *
     * <p><b>★★ 2026-12-15：这里又必须 cancel。</b>
     * 上一版为了「不 cancel 让它自然收尾」，实测出<b>音量不恢复</b>：
     * 悬浮窗里语音输入、打字发送后，媒体音量一直静音（日志里
     * {@code media volume muted 51 -> 0} 之后要等 6s~54s 才出现
     * {@code media volume restored}）。原因很简单 —— 不 cancel 识别器，
     * 录音线程继续跑、音频 focus 一直被占着，音量就一直被我们压着。
     *
     * <p>定稿保留这一点仍要（{@link #abortByUserTakeover(boolean)} 的
     * keepText=true 就是这个语义），只是<b>补上 cancel</b>：
     * 已识别的字定稿交出去，同时立即释放音频 focus、恢复媒体音量、按键回灰。
     */
    private void takeOverByEdit() {
        SpeechLog.i("takeOverByEdit: commit current & end session (cancel, restore volume)");
        // 定稿保留已识别的字 + cancel 识别器（立即释放音频 focus / 恢复音量）
        abortByUserTakeover(true);
    }

    /**
     * ★★ 2026-12-15：**用户把光标移进语音文本里** ⇒ 点光标 = 已说部分上屏 + 结束语音。
     *
     * <p>触发源是 {@link TrimeService#onUpdateSelection()} 的**光标漂移检测**（豆包
     * detect drift 同款）：我们自己写 composing 时先 {@code markVoiceWrite()} 置位，
     * 下一次回调视为我们的；不在窗口内 = 用户/App 动了光标。
     *
     * <p>当天先试「点光标后语音继续 + 增量插光标处」（局部追加），实测不生效；
     * 又试「定稿 + 不 cancel」（{@link #takeOverByEdit()}），日志显示音频 focus /
     * 媒体音量被静音到录音自然结束才恢复（实测最久 54s）—— 用户点光标就是
     * <b>要结束</b>，必须立即释放。
     *
     * <p>最终拍板：<b>点光标 = 定稿上屏 + cancel 会话（立即释放音频 focus、恢复音量）</b>，
     * 即 {@link #abortByUserTakeover(boolean)}。语义 = 用户接管了输入框（他要改字）。
     */
    public void takeOverByCursorMove() {
        SpeechLog.i("takeOverByCursorMove: cursor moved -> commit & end session (cancel, restore volume)");
        abortByUserTakeover(true);
    }

    @Override
    public void onPartial(String text) {
        if (mAborted || TextUtils.isEmpty(text))
            return;
        if (!mPartialLogged) {
            mPartialLogged = true;
            SpeechLog.i("onPartial first len=" + text.length());
        }
        showPartial(text);
    }


    @Override
    public void onReady() {
        // ★ 2026-10-28：录音已经在 onBegin 里起来了（引擎改成「先开麦、后连网」），
        //   这里**不要再 setState**：那会把 BEGIN 打回 READY，白跑一次状态迁移。
        //   提示音也搬到 onBegin —— 按下就该响，不能等握手完（走代理时要 0.3~4s）。
        mGotReady = true;   // 连接成功：不再自动重试，看门狗也撤
        mUi.removeCallbacks(mStartWatchdog);
        SpeechLog.i("onReady: session connected");
    }

    @Override
    public void onBegin() {
        onBeginningOfSpeech();
        // ★ 2026-10-28：「开始说话」的提示音/振动放在这里 = 按下语音键 50ms 内就响，
        //   和豆包输入法、微信语音的手感一致。原来是等 WS 握手完（onReady）才响，
        //   用户感觉是「点了半天没动静」。
        //   自动重连那几次不再重复响（否则一次点击听 2~3 声「叮」，像出故障）。
        if (mAutoRetry == 0) {
            playSound(mSoundStart);
            vibrate();
        }
    }

    @Override
    public void onEnd() {
        SpeechLog.i("onEnd: pendingLen=" + (mLastVoiceText == null ? 0 : mLastVoiceText.length())
                + " aborted=" + mAborted);
        stopTakeoverCheck(); // 会话结束，巡查停掉（否则 Handler 会一直空转）
        // ★★ 2026-10-29：会话结束了就把输入框里的 composing 定稿（下划线消失）。
        //   以前这里只改状态，如果服务端只给了中间结果、没给最终结果（说完就静音、
        //   或者被 VAD 截断），下划线会一直挂在字上 —— 用户看到的是「语音明明结束了，
        //   字还带着横线，而且一按删除就整句没了」。
        // ★★ 2026-12-15：判据只看还有没有待定稿的字，不再要求 `!mAborted`。
        //   局部追加模式（takeOverByCursorMove）会保留 mLastVoiceText 作增量基准，
        //   会话自然收尾时这里定稿（composing 已定稿则幂等跳过）。编辑接管
        //   （abortByUserTakeover）已把 mLastVoiceText 清空，不会误触发。
        if (mInline && mLastVoiceText != null && !mLastVoiceText.isEmpty()) {
            TrimeService t = TrimeService.getInstance();
            if (t != null) t.finishVoiceComposing();
            mLastVoiceText = "";
        }
        // 自定义 recognizer（豆包/vivo）的会话**彻底结束**（cleanup 之后才调）⇒ 直接回灰。
        // 不要再走 onEndOfSpeech() 的 STATE_END（橙「正在识别」）—— 那是系统
        // SpeechRecognizer 路径 onEndOfSpeech 的语义（话音停了、结果未出）。
        setState(STATE_DONE);
    }

    @Override
    public void onResult(String result) {
        SpeechLog.i("onResult len=" + (result == null ? -1 : result.length())
                + " aborted=" + mAborted + " inline=" + mInline);
        if (vSpeech == null && speech == null)
            return;
        // ★ 2026-10-25：用户已接管输入框（点了发送）⇒ 这段文字已经交付过了，不能再写一遍
        if (mAborted) {
            Log.i(TAG, "onResult ignored: session aborted by user takeover");
            return;
        }
        stopTakeoverCheck(); // 定稿了，不用再巡查输入框
        //stop();
        playSound(mSoundSuccess);
        // 会话仍活跃（豆包长会话：用户按住不放连续说，VAD 分段逐段出字）⇒ 保持「正在听」红，
        // 别一出字就回灰；只有整段结束（松手/取消）才 STATE_DONE 回灰。
        setState(vSpeech != null && vSpeech.isActive() ? STATE_BEGIN : STATE_DONE);
        // ★ 2026-10-24：inline 模式下**绝不能**在这里清空 —— 输入框里的 composing
        //   就是这次要定稿的正文，清掉等于把用户说的话删了。
        if (!mInline) showPartial("");
        TrimeService trime = TrimeService.getInstance();
        if (trime == null) return;
        boolean s2t2 = Function.getPref(context).getBoolean("voice_input_s2t", false);
        boolean s2t = !Rime.getRimeOption("simplification");
        if (result != null) {
            // ★ 上屏前校正：股票名同音/用户自定义误识词 → 标准词（在简繁转换之前做，词库为简体）
            result = mDict.correct(result);
            if (s2t2) {
                if (s2t)
                    result = OpenCCDictManager.convertLine(result, "s2t.json");
                else
                    result = OpenCCDictManager.convertLine(result, "t2s.json");
            }
            Object ret = ThemeManager.callFunction("onSpeechResults", result);
            if (ret != null) {
                if (ret.equals(Boolean.FALSE)) {
                    // 主题主动吞掉这次结果：inline 模式下仍要把输入框里的 composing 定稿，
                    // 否则下划线会一直挂着。
                    if (mInline) {
                        trime.finishVoiceComposing();
                        mLastVoiceText = "";
                    }
                    return;
                }
                if (ret instanceof String)
                    result = ret.toString();
            }
            if (mInline) {
                // 输入框里已经有这次识别的 composing 文本（含服务端修正版）。
                // 这里再写一次是为了覆盖「简繁转换 / 主题 onSpeechResults 改写」后的结果，
                // 然后定稿（下划线消失）——**不能再 commitText**，否则同一段文字会上屏两遍。
                //
                // ★ 2026-10-25：如果输入框里的 composing 已经不在了（用户点了发送、
                //   App 把内容发出去并清空），这里**一个字都不能写** —— 否则整段
                //   已发送的文字会被重新写进空的输入框。只把状态收干净。
                if (!trime.isVoiceComposingIntact()) {
                    Log.i(TAG, "onResult: composing gone (already sent by user), skip writing");
                    trime.finishVoiceComposing();
                    mLastVoiceText = "";
                    setState(STATE_DONE);
                    return;
                }
                String finalText = result;
                // 兜底：DoubaoRecognizer 的收尾是按「已提交过的前缀」算增量的，
                // 极端情况下（restart 复用实例且新会话文本以旧文本开头）只会回增量。
                // 这时以输入框里已有的全文为准，别把已经显示的字截掉。
                if (mLastVoiceText != null && !mLastVoiceText.isEmpty()
                        && !mLastVoiceText.equals(finalText) && mLastVoiceText.endsWith(finalText))
                    finalText = mLastVoiceText;
                trime.setVoiceComposingText(finalText);
                trime.finishVoiceComposing();
                mLastVoiceText = "";
                // ★ 2026-11-22：整段语音已上屏 ⇒ 记录原文并（若开关开）请求豆包智能整理。
                mPolish.onVoiceCommitted(trime, finalText);
            } else {
                trime.commitText(result, false); // ★ 2026-10-19：语音整句提交不进词组词流（否则整句里的词组会乱报）
                mPolish.onVoiceCommitted(trime, result);
            }
        } else if (mInline) {
            trime.finishVoiceComposing();
            mLastVoiceText = "";
        }
    }

    /** 用户编辑词库后重载校正词典，无需重启输入法。 */
    public void reloadVoiceDict() {
        mDict.reload();
    }

    /** 语音键上滑：再润色一次（已有润色版就直接切换）。由 TrimeService 转发。 */
    public void polishRedo() {
        TrimeService trime = TrimeService.getInstance();
        if (trime != null) mPolish.redo(trime);
    }

    /** 语音键下滑：撤销润色，换回原文。由 TrimeService 转发。 */
    public void polishUndo() {
        TrimeService trime = TrimeService.getInstance();
        if (trime != null) mPolish.undo(trime);
    }

    @Override
    public void onError(String msg) {
        // ★★ 2026-10-29：用户已经接管输入框（改了字 / 点了发送）之后，引擎收尾迟到的
        //   onError 一律不许碰输入框。这是「语音识别中按删除，整句话全没了」的根因：
        //   abortByUserTakeover() 会先清空 mLastVoiceText 再 cancel()，引擎随之回调
        //   onError ⇒ 走「一个字都还没出来」的清理分支 ⇒ clearVoiceComposing() 把
        //   用户正在改的那整句 composing 清掉。onPartial / onResult 早有守卫，这里漏了。
        if (mAborted) {
            SpeechLog.i("onError ignored: session aborted by user takeover");
            stopTakeoverCheck();
            setState(STATE_DONE);
            return;
        }
        stopTakeoverCheck();
        // ★ 2026-10-28：一帧都没采到就失败 ⇒ 会走自动重连（maybeRetryAfterEarlyError）。
        //   这期间**不弹错误提示、不放错误音**：用户只点了一下麦克风，
        //   不该先看到一个「连接失败」的 Toast，然后紧接着又正常录起来。
        final boolean willRetry = vSpeech != null && !mGotReady && mAutoRetry < MAX_AUTO_RETRY;
        setState(STATE_ERROR);
        if (mInline) {
            // 已经识别出来的字留在输入框里（用户已经看见了，突然消失更困惑）；
            // 一个字都还没出来时才做清理，免得留个空 composing 挂着。
            TrimeService trime = TrimeService.getInstance();
            if (trime != null) {
                if (mLastVoiceText != null && !mLastVoiceText.isEmpty())
                    trime.finishVoiceComposing();
                else
                    trime.clearVoiceComposing();
                trime.setComposingText("");
            }
            mLastVoiceText = "";
        } else {
            showPartial("");
        }
        if (willRetry) {
            SpeechLog.i("onError (auto retry pending, silent): " + msg);
            return;
        }
        SpeechLog.i("onError (final): " + msg);
        alert(msg);
        playSound(mSoundError);
    }
}
