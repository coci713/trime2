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
import android.media.SoundPool;
import android.os.Bundle;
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
import com.osfans.trime.core.Rime;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

import static android.Manifest.permission.RECORD_AUDIO;
import static android.content.Context.VIBRATOR_SERVICE;
import static android.media.AudioManager.STREAM_MUSIC;

/**
 * {@link RecognitionListener 語音輸入}
 */
class Speech implements RecognitionListener, RecognizerListener {
    public static final String RES_ID = "RES_ID";
    public static final String NAME = "NAME";
    public static final String config = "config";

    private final SoundPool mSoundPool;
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

    // ★★ 2026-10-24 语音「实时上屏」
    //   true（默认）= 识别中的文字作为 composing 直接写进输入框（带下划线），
    //                 修正版到了整体覆盖，收尾时定稿 —— 用户在输入框里就能看到字。
    //   false        = 老行为：中间结果只画在键盘上方的预编辑浮条里，整段说完才一次性上屏。
    //   可用 pref voice_inline_composing=false 关掉（个别输入框对 composing 支持差时）。
    private final boolean mInline;
    /** inline 模式下输入框里当前 composing 的内容（用于取消/出错时判断要不要清）。 */
    private String mLastVoiceText = "";
    public static final int STATE_DONE = -1;
    public static final int STATE_ERROR = -2;
    public static final int STATE_READY = 0;
    public static final int STATE_BEGIN = 1;
    public static final int STATE_END = 2;
    public static final int STATE_START = 3;
    public static final int STATE_CANCEL = -3;

    public Speech(TrimeService context) {
        this.context = context;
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
        if (mAsrClient != null) {
            mAudioRecorderHelper = new AudioRecorderHelper();
        } else if (name.length == 1) {
            if (name[0].equals("vivo")) {
                vSpeech = new VivoRecognizer(context, this);
            } else if (name[0].equals("doubao")) {
                // 非官方「豆包输入法」流式语音识别（免费，无需火山引擎 token）
                vSpeech = new DoubaoRecognizer(context, this);
            } else {
                speech = SpeechRecognizer.createSpeechRecognizer(context);
                if (speech != null)
                    speech.setRecognitionListener(this);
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
        mSoundPool = new SoundPool(4, STREAM_MUSIC, 0);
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
        if (mInline) {
            // 语音的 composing 与 Rime 的预编辑是两套状态：用户刚打了拼音没选字就点语音时，
            // 先把拼音提交上屏，否则两边会互相覆盖。
            TrimeService t = TrimeService.getInstance();
            if (t != null) t.flushRimeComposition();
        }
        if (mAudioRecorderHelper != null) {
            mAudioRecorderHelper.startRecord();
            setState(STATE_BEGIN);   // ★ 走 setState：ASR 路径也要让语音键变红（上游直接赋值不刷新 UI）
        } else if (vSpeech != null) {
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

    }

    public void cancel() {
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
            setState(STATE_END);
            playSound(mSoundEnd);
            byte[] bs = mAudioRecorderHelper.stopRecord();
            // ★ 2026-10-22 去掉上游的调试落盘（LuaUtil.save(.../a.wav)）：每次说完都在主线程
            //   写几百 KB，既卡顿又往 rime 数据目录扔垃圾文件，识别流程完全不需要它。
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
        if (vSpeech != null)
            vSpeech.stop();
        if (speech != null)
            speech.stopListening();
    }

    public void destroy() {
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

    // ★★ 2026-10-12：语音输入状态可视化
    //   原来点完语音键，除了提示音之外屏幕上没有任何变化，用户不知道到底在不在录。
    //   现在：① 状态变化 ⇒ 通知界面给工具栏的语音键变色（正在听=红 / 正在识别=橙）
    //        ② 中间识别结果 ⇒ 用 setComposingText 实时显示在预编辑条上
    private void setState(int s) {
        state = s;
        notifyVoiceState();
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
            mLastVoiceText = t;
            if (t.isEmpty())
                trime.clearVoiceComposing();   // 空 = 清掉输入框里的 composing
            else
                trime.setVoiceComposingText(t);
            // 输入框里已经有字了，浮条再显示一份只会重复 ⇒ 顺手清掉
            trime.setComposingText("");
        } else {
            trime.setComposingText(t);
        }
    }

    @Override
    public void onPartial(String text) {
        if (TextUtils.isEmpty(text))
            return;
        showPartial(text);
    }


    @Override
    public void onReady() {
        setState(STATE_READY);
        Log.i(TAG, "onReadyForSpeech");
        //alert("开始说话：");
        playSound(mSoundStart);
        vibrate();
    }

    @Override
    public void onBegin() {
        onBeginningOfSpeech();
    }

    @Override
    public void onEnd() {
        // 自定义 recognizer（豆包/vivo）的会话**彻底结束**（cleanup 之后才调）⇒ 直接回灰。
        // 不要再走 onEndOfSpeech() 的 STATE_END（橙「正在识别」）—— 那是系统
        // SpeechRecognizer 路径 onEndOfSpeech 的语义（话音停了、结果未出）。
        setState(STATE_DONE);
    }

    @Override
    public void onResult(String result) {
        if (vSpeech == null && speech == null)
            return;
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
            } else {
                trime.commitText(result, false); // ★ 2026-10-19：语音整句提交不进词组词流（否则整句里的词组会乱报）
            }
        } else if (mInline) {
            trime.finishVoiceComposing();
            mLastVoiceText = "";
        }
    }

    @Override
    public void onError(String msg) {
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
        alert(msg);
        playSound(mSoundError);
    }
}
