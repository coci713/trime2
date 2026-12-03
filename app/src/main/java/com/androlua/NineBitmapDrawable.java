package com.androlua;

import android.graphics.*;
import android.graphics.drawable.*;

import com.osfans.trime.BuildConfig;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class NineBitmapDrawable extends Drawable implements LuaGcable {
    private int mRB;
    private int mLT;
    private int mL;
    private int mR;
    private int mT;
    private int mB;
    private Paint mPaint = new Paint();
    private Bitmap mBitmap;

    private int mX1;
    private int mY1;
    private int mX2;
    private int mY2;

    private Rect mRect1;
    private Rect mRect2;
    private Rect mRect3;

    private Rect mRect4;
    private Rect mRect5;
    private Rect mRect6;

    private Rect mRect7;
    private Rect mRect8;
    private Rect mRect9;
    private boolean mGc;
    private int mH;
    private int mW;
    private float s1=1;
    /** ★ 本地定制：本实例的 Bitmap 是否来自**共享缓存**（是 ⇒ gc() 不得 recycle）。 */
    private boolean mShared;

    // ★★ 2026-10-09 本地定制（性能）★★
    // 同一个 .9.png 会被**每个 KeyView** 各解码一遍（符号面板一屏 30+ 个键 ⇒ 30+ 次
    // BitmapFactory 解码），这是「打开符号键盘很慢、有几率卡死」的主因之一。
    // 同一路径的解码结果永远相同，而且下面的解析过程**只读不写** Bitmap，
    // 所以按路径缓存解码结果：后续构造只做一次纯像素扫描（~0.7ms），省掉 PNG 解码（~2-5ms/次）。
    // 上限 8MB —— 键盘底图都是几十 KB 的小图，足够放下整屏用到的全部底图。
    private static final android.util.LruCache<String, Bitmap> sBitmapCache =
            new android.util.LruCache<String, Bitmap>(8 * 1024 * 1024) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value.getByteCount();
                }
            };

    private static Bitmap sharedBitmap(String path) throws IOException {
        Bitmap b = sBitmapCache.get(path);
        if (b != null && !b.isRecycled())
            return b;
        b = LuaBitmap.getLocalBitmap(path);
        if (b != null)
            sBitmapCache.put(path, b);
        return b;
    }

    public NineBitmapDrawable(String path) throws IOException {
        this(sharedBitmap(path), true);
    }

    public NineBitmapDrawable(Bitmap bitmap) {
        this(bitmap, false);
    }

    public NineBitmapDrawable(Bitmap bitmap, boolean shared) {
        mShared = shared;
        /*final byte[] chunk = bitmap.getNinePatchChunk();
        // 如果 .9.png 没有经过第一步，那么 chunk 就是 null, 只能按照普通方式加载
        if (NinePatch.isNinePatchChunk(chunk)) {
            loadCompiled(bitmap, chunk);
            return;
        }*/

        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int c = Color.BLACK;
        int x1 = 0;
        int x2 = 0;
        for (int i = 0; i < w; i++) {
            int p = bitmap.getPixel(i, 0);
            if (p == c) {
                x1 = i;
                break;
            }
            if (p != -1 && p != 0)
                break;
        }
        if (x1 == 0 || x1 == w - 1)
            throw new IllegalArgumentException("not found x1");
        for (int i = x1; i < w; i++) {
            int p = bitmap.getPixel(i, 0);
            if (p != c) {
                x2 = i;
                break;
            }
        }
        if (x2 == 0 || x2 == 1)
            throw new IllegalArgumentException("not found x2");

        int y1 = 0;
        int y2 = 0;
        for (int i = 0; i < h; i++) {
            int p = bitmap.getPixel(0, i);
            if (p == c) {
                y1 = i;
                break;
            }
            if (p != -1 && p != 0)
                break;
        }
        if (y1 == 0 || y1 == h - 1)
            throw new IllegalArgumentException("not found y1");
        for (int i = y1; i < h; i++) {
            if (bitmap.getPixel(0, i) != c) {
                y2 = i;
                break;
            }
        }
        if (y2 == 0 || y2 == 1)
            throw new IllegalArgumentException("not found y2");

        int l = 0;
        int r = 0;
        for (int i = 0; i < w; i++) {
            int p = bitmap.getPixel(i, h - 1);
            if (p == c) {
                l = i;
                break;
            }
            if (p != -1 && p != 0)
                break;
        }
        for (int i = l; i < w; i++) {
            int p = bitmap.getPixel(i, h - 1);
            if (p != c) {
                r = w - i;
                break;
            }
        }
        mL = l;
        mR = r;
        int t = 0;
        int b = 0;
        for (int i = 0; i < h; i++) {
            int p = bitmap.getPixel(w - 1, i);
            if (p == c) {
                t = i;
                break;
            }
            if (p != -1 && p != 0)
                break;
        }
        for (int i = t; i < h; i++) {
            if (bitmap.getPixel(w - 1, i) != c) {
                b = h - i;
                break;
            }
        }
        mT = t;
        mB = b;
        /*if (r == 0) {
            mL = x1;
            mR = x2;
        }
        if (b == 0) {
            mT = y1;
            mB = y2;
        }*/

        mLT=1;
        mRB=2;
        init(bitmap, x1, y1, x2, y2);
    }


    public NineBitmapDrawable(Bitmap bitmap, int x1, int y1, int x2, int y2) {
        /*mL = x1;
        mR = x2;
        mT = y1;
        mB = y2;*/

        init(bitmap, x1, y1, x2, y2);
    }

    private void loadCompiled(Bitmap bitmap, byte[] bArr) {
        ByteBuffer order = ByteBuffer.wrap(bArr).order(ByteOrder.nativeOrder());
        order.get();
        order.get();
        order.get();
        order.get();
        order.getInt();
        order.getInt();
        mL = order.getInt();
        mR = order.getInt();
        mT = order.getInt();
        mB = order.getInt();
        order.getInt();
        int mX1 = order.getInt();
        int mX2 = order.getInt();
        int mY1 = order.getInt();
        int mY2 = order.getInt();
        init(bitmap,mX1,mY1,mX2,mY2);
    }

    @Override
    public boolean getPadding(Rect padding) {
        if (mR > 0) {
            //Log.i("trime", "getPadding: "+s1+new Rect((int)(mL), (int)(mT), (int)(mR), (int)(mB))+new Rect((int)(mL*s1), (int)(mT*s1), (int)(mR*s1), (int)(mB*s1)));
            padding.set(new Rect((int)(mL*s1), (int)(mT*s1), (int)(mR*s1), (int)(mB*s1)));
            return true;
        }
        return super.getPadding(padding);
    }

    private void init(Bitmap bitmap, int x1, int y1, int x2, int y2) {
        //Log.i("rime", "init: "+x1+";"+y1+";"+x2+";"+y2);
        mBitmap = bitmap;
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();


        mRect1 = new Rect(mLT, mLT, x1, y1);
        mRect2 = new Rect(x1, mLT, x2, y1);
        mRect3 = new Rect(x2, mLT, w - mRB, y1);

        mRect4 = new Rect(mLT, y1, x1, y2);
        mRect5 = new Rect(x1, y1, x2, y2);
        mRect6 = new Rect(x2, y1, w - mRB, y2);

        mRect7 = new Rect(mLT, y2, x1, h - mRB);
        mRect8 = new Rect(x1, y2, x2, h - mRB);
        mRect9 = new Rect(x2, y2, w - mRB, h - mRB);
        x2 = w - x2;
        y2 = h - y2;
        mX1 = x1;
        mY1 = y1;
        mX2 = x2;
        mY2 = y2;
        mW = w;
        mH = h;
        mPaint.setColor(0xffffffff);
    }

    @Override
    public void draw(Canvas canvas) {
        Rect rect = getBounds();
        int w = rect.right;
        int h = rect.bottom;
        // ★ 2026-11-27 标准九宫格（修正版）：
        //   mX1/mY1 = 源图黑标记起（拉伸带左/上边界，绝对坐标）；
        //   mX2 = mW - x2、mY2 = mH - y2 是【镜像坐标】（拉伸带右/下边界到图右/下缘的距离）。
        //   因此右/下固定区宽度 = mX2 - mRB、mY2 - mRB（此前误写成 (mW-mRB) - mX2，
        //   会把整条拉伸带并进固定区，导致目标宽度下 x2 < x1 反向重叠、主题整体撕裂变形）。
        //   目标 ≥ 固定区之和时：固定区按源像素 1:1（圆角/边框/阴影不变形），仅拉伸带被拉长；
        //   目标更小（缩小）时回退到等比缩放整图（唯一能保持圆角比例、避免固定区反向重叠的方案）。
        int fixL = mX1 - mLT;
        int fixR = mX2 - mRB;
        int fixT = mY1 - mLT;
        int fixB = mY2 - mRB;
        int x1, x2, y1, y2;
        if (w >= fixL + fixR && h >= fixT + fixB) {
            s1 = 1;
            x1 = fixL;
            x2 = w - fixR;
            y1 = fixT;
            y2 = h - fixB;
        } else {
            s1 = Math.min(w * 1f / mW, h * 1f / mH);
            if (s1 > 2) s1 = 2;
            // mX2/mY2 是镜像坐标（= 右/下固定区宽度），须转成绝对坐标（拉伸带右/下边界），
            // 否则 rect3/6/9 会与拉伸带错位、甚至反向重叠。
            x1 = (int) (mX1 * s1);
            x2 = w - (int) (mX2 * s1);
            y1 = (int) (mY1 * s1);
            y2 = h - (int) (mY2 * s1);
        }

        Rect rect1 = new Rect(0, 0, x1, y1);
        Rect rect2 = new Rect(x1, 0, x2, y1);
        Rect rect3 = new Rect(x2, 0, w, y1);

        Rect rect4 = new Rect(0, y1, x1, y2);
        Rect rect5 = new Rect(x1, y1, x2, y2);
        Rect rect6 = new Rect(x2, y1, w, y2);

        Rect rect7 = new Rect(0, y2, x1, h);
        Rect rect8 = new Rect(x1, y2, x2, h);
        Rect rect9 = new Rect(x2, y2, w, h);

        canvas.drawBitmap(mBitmap, mRect1, rect1, mPaint);
        canvas.drawBitmap(mBitmap, mRect2, rect2, mPaint);
        canvas.drawBitmap(mBitmap, mRect3, rect3, mPaint);

        canvas.drawBitmap(mBitmap, mRect4, rect4, mPaint);
        canvas.drawBitmap(mBitmap, mRect5, rect5, mPaint);
        canvas.drawBitmap(mBitmap, mRect6, rect6, mPaint);

        canvas.drawBitmap(mBitmap, mRect7, rect7, mPaint);
        canvas.drawBitmap(mBitmap, mRect8, rect8, mPaint);
        canvas.drawBitmap(mBitmap, mRect9, rect9, mPaint);
    }

    @Override
    public void setAlpha(int p1) {
        // TODO: Implement this method
        mPaint.setAlpha(p1);
    }

    @Override
    public void setColorFilter(ColorFilter p1) {
        // TODO: Implement this method
        mPaint.setColorFilter(p1);
    }

    @Override
    public int getOpacity() {
        // TODO: Implement this method
        return PixelFormat.UNKNOWN;
    }

    @Override
    public void gc() {
        try {
            // ★ 本地定制：来自共享缓存的 Bitmap 不能回收 —— 它还被同路径的其它 Drawable 用着，
            //   recycle 会让那些 Drawable 拿到已回收的位图（画面空白 / 崩溃）。
            if (!mShared)
                mBitmap.recycle();
            mGc = true;
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    @Override
    public boolean isGc() {
        return mGc;
    }
}
