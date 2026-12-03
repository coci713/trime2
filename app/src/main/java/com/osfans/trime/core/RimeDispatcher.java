package com.osfans.trime.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;


/**
 * RimeDispatcher is a wrapper of a single-threaded executor that runs RimeController.
 * It provides a method for dispatching jobs to the executor's internal queue.
 * It also provides a stop() method to gracefully stop the executor and return the remaining jobs.
 *
 * Adapted from [fcitx5-android/FcitxDispatcher.kt].
 */
public final class RimeDispatcher {

    // --- Static Constants (from Companion Object) ---

    private static final long JOB_WAITING_LIMIT = 2000L; // ms

    /**
     * 同步执行一段 JNI 代码，并返回结果。
     *
     * <p>⚠️ 2026-10-26 改：**必须投递到 rime-main 那一条队列上执行**，不能再走独立线程池。
     * 之前用 {@code Executors.newFixedThreadPool(1)}，任务跑在 pool-N 线程，
     * 而 {@code nativeStartup()} / {@code nativeFinalize()} 跑在 rime-main 线程，
     * 两者对同一份 librime 引擎**没有任何互斥**。部署（exitRime + startRime）期间
     * 另一条线程进来做 JNI，就会在引擎重建途中创建 session / 读半写好的 .table.bin，
     * 表现为 marisa::StringTable 里的 SIGSEGV（2026-10-25 22:12 真机崩溃即此）。
     *
     * <p>现在改成与上游 fcitx5-android 相同的模型：唯一 rime-main 线程消费队列，
     * startup / finalize / 所有 JNI 全部串行，天然互斥。
     */
    public <T> T submit(Callable<T> block) {
        return submit(block, JOB_WAITING_LIMIT);
    }

    public <T> T submit(Callable<T> block, long timeoutMs) {
        // 0) 已经在 rime-main 上（例如部署任务里又调了 Rime 的方法）：
        //    直接执行，绝不能入队再 get()，否则就是自己等自己，必定死等到超时。
        if (Thread.currentThread() == rimeMainThread) {
            try {
                return block.call();
            } catch (Throwable e) {
                e.printStackTrace();
                return null;
            }
        }

        // 1) 引擎没起来 / 已停止：不执行。此时 native 未初始化或已销毁，跑 JNI 必崩。
        if (!isRunning.get()) {
            return null;
        }

        // release 包走这条干净路径（R8 会把下面的埋点当死代码删掉）
        final boolean debug = com.osfans.trime.BuildConfig.DEBUG;
        final long t0 = debug ? System.nanoTime() : 0L;
        final boolean onMain = debug && isMainThread();
        // ★ 仅 debug：把「调用线程总等待(wait)」和「block 在引擎线程上真正执行(exec)」分开测，
        //   wait - exec 就是跨线程同步本身的净开销。
        //   结论（2026-10-25 实测）：overhead 只有 0.29ms，不是瓶颈。
        final java.util.concurrent.atomic.AtomicLong exStart =
                debug ? new java.util.concurrent.atomic.AtomicLong(0) : null;
        final java.util.concurrent.atomic.AtomicLong exEnd =
                debug ? new java.util.concurrent.atomic.AtomicLong(0) : null;

        Callable<T> job = block;
        if (debug) {
            job = () -> {
                exStart.set(System.nanoTime());
                try {
                    return block.call();
                } finally {
                    exEnd.set(System.nanoTime());
                }
            };
        }

        FutureTask<T> task = new FutureTask<>(job);
        WrappedRunnable wrapped = new WrappedRunnable(task);
        queue.offer(wrapped);

        // ★ 2026-12-02 参考上游：超时语义区分「还没执行」和「已进 JNI」。
        //   还在队列 → 取消是安全的；已被 rime-main 取走/已进 JNI → 不能强行中断，
        //   必须 awaitCompletion 等真实结果，否则会出现「调用方以为失败、任务却迟到上屏」
        //   （返回失败后又迟到上屏的状态不一致 bug）。
        T result = null;
        try {
            result = task.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            if (queue.remove(wrapped)) {
                task.cancel(false);
            } else {
                result = awaitCompletion(task);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (queue.remove(wrapped)) {
                task.cancel(false);
            } else {
                result = awaitCompletion(task);
            }
        } catch (CancellationException e) {
            // 任务被取消（例如 stop() 的 cancelPending），没有结果。
        } catch (ExecutionException e) {
            e.getCause().printStackTrace();
        }

        if (debug) {
            long waitNs = System.nanoTime() - t0;
            long execNs = exEnd.get() - exStart.get();
            perfRecord(waitNs, execNs, onMain);
        }
        return result;
    }

    /**
     * ★ 2026-12-02 参考上游：等一个「已经进入执行阶段」的任务到真实结果。
     *
     * <p>只有当任务已被 rime-main 取走（{@code queue.remove} 失败）才走这里：
     * 此时任务正在跑 JNI，不能中断（否则引擎状态错乱），必须等它完成。
     * 若本线程被中断，记录标志并在退出前恢复中断状态。
     */
    private static <T> T awaitCompletion(Future<T> task) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return task.get();
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (CancellationException e) {
                    return null;
                } catch (ExecutionException e) {
                    e.getCause().printStackTrace();
                    return null;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    // ===== 临时埋点（分析用，测完删除） =====
    private static final java.util.concurrent.atomic.AtomicLong sN = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong sSumNs = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong sMaxNs = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong sMainN = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong sMainSumNs = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong sMainMaxNs = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong sOver4 = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong sOver16 = new java.util.concurrent.atomic.AtomicLong();
    // exec = block 在引擎线程上真正执行的时间；overhead = wait - exec
    private static final java.util.concurrent.atomic.AtomicLong sExecSumNs = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong sExecMaxNs = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong sOhSumNs = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong sOhMaxNs = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong sOhMinNs = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);

    private static boolean isMainThread() {
        try {
            return android.os.Looper.myLooper() == android.os.Looper.getMainLooper();
        } catch (Throwable e) {
            return false;
        }
    }

    private static void perfRecord(long ns, long execNs, boolean onMain) {
        try {
            long n = sN.incrementAndGet();
            sSumNs.addAndGet(ns);
            bumpMax(sMaxNs, ns);
            sExecSumNs.addAndGet(execNs);
            bumpMax(sExecMaxNs, execNs);
            long oh = ns - execNs;
            sOhSumNs.addAndGet(oh);
            bumpMax(sOhMaxNs, oh);
            bumpMin(sOhMinNs, oh);
            if (onMain) {
                sMainN.incrementAndGet();
                sMainSumNs.addAndGet(ns);
                bumpMax(sMainMaxNs, ns);
            }
            if (ns >= 4_000_000L) sOver4.incrementAndGet();
            if (ns >= 16_000_000L) sOver16.incrementAndGet();
            if (n % 30 == 0) perfDump(n);
        } catch (Throwable ignored) {}
    }

    private static void bumpMin(java.util.concurrent.atomic.AtomicLong ref, long v) {
        long prev;
        do {
            prev = ref.get();
        } while (v < prev && !ref.compareAndSet(prev, v));
    }

    // ===== 临时埋点②：候选栏刷新（CandidateView.show）耗时 =====
    private static final java.util.concurrent.atomic.AtomicLong sCandN = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong sCandSum = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong sCandMax = new java.util.concurrent.atomic.AtomicLong();

    public static void perfCandidate(long ns) {
        try {
            long n = sCandN.incrementAndGet();
            sCandSum.addAndGet(ns);
            bumpMax(sCandMax, ns);
            if (n % 30 == 0) {
                String line = String.format(java.util.Locale.US,
                        "CandPerf n=%d show avg=%.2fms max=%.2fms", n,
                        sCandSum.get() / 1e6 / n, sCandMax.get() / 1e6);
                android.util.Log.w("RimePerf", line);
                try {
                    java.io.File f = new java.io.File(
                            com.androlua.LuaApplication.getInstance().getFilesDir(), "rimeperf.log");
                    java.io.FileWriter w = new java.io.FileWriter(f, true);
                    w.write(line + "\n");
                    w.close();
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private static void bumpMax(java.util.concurrent.atomic.AtomicLong ref, long v) {
        long prev;
        do {
            prev = ref.get();
        } while (v > prev && !ref.compareAndSet(prev, v));
    }

    private static void perfDump(long n) {
        long mn = sMainN.get();
        long ms = sMainSumNs.get();
        long all = sSumNs.get();
        String line = String.format(java.util.Locale.US,
                "RimePerf n=%d main=%d(%.0f%%) | wait avg=%.2f max=%.2f | exec avg=%.2f max=%.2f | overhead avg=%.3f min=%.3f max=%.3f",
                n, mn, n == 0 ? 0 : mn * 100.0 / n,
                all / 1e6 / n, sMaxNs.get() / 1e6,
                sExecSumNs.get() / 1e6 / n, sExecMaxNs.get() / 1e6,
                sOhSumNs.get() / 1e6 / n, sOhMinNs.get() / 1e6, sOhMaxNs.get() / 1e6);
        android.util.Log.w("RimePerf", line);
        try {
            java.io.File f = new java.io.File(
                    com.androlua.LuaApplication.getInstance().getFilesDir(), "rimeperf.log");
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            w.write(line + "\n");
            w.close();
        } catch (Throwable ignored) {}
    }

    // --- Interfaces ---

    public interface RimeController {
        void nativeStartup();
        void nativeFinalize();
    }

    // --- WrappedRunnable Class ---

    /**
     * Wraps a standard Runnable to track execution time and provide a debug name.
     */
    public static final class WrappedRunnable implements Runnable {
        private final Runnable runnable;
        private final String name;
        private final long time;
        private boolean started = false;

        public WrappedRunnable(Runnable runnable, String name) {
            this.runnable = runnable;
            this.name = name;
            this.time = System.currentTimeMillis();
        }

        public WrappedRunnable(Runnable runnable) {
            this(runnable, null);
        }

        public boolean isStarted() {
            return started;
        }

        private long getDelta() {
            return System.currentTimeMillis() - time;
        }

        @Override
        public void run() {
            long delta = getDelta();
            if (delta > JOB_WAITING_LIMIT) {
                //Timber.w("%s has waited %d ms to get run since created!", toString(), delta);
            }
            started = true;
            runnable.run();
        }

        @Override
        public String toString() {
            return "WrappedRunnable[" + (name != null ? name : String.valueOf(hashCode())) + "]";
        }

        public static final WrappedRunnable EMPTY = new WrappedRunnable(() -> {}, "Empty");

        // Simple Getter for the underlying Runnable (useful for 'stop()' return value)
        public Runnable getUnderlyingRunnable() {
            return runnable;
        }
    }

    // --- RimeDispatcher Fields ---

    private final RimeController controller;
    private final ExecutorService internalExecutor;
    private final LinkedBlockingQueue<WrappedRunnable> queue = new LinkedBlockingQueue<>();
    private final AtomicBoolean isRunning = new AtomicBoolean(false);
    private final Object lifecycleLock = new Object(); // Replaces Kotlin's Mutex
    /** 唯一消费队列的引擎线程；用于识别「已经在引擎线程上」以避免自己等自己。 */
    private volatile Thread rimeMainThread;

    // --- Constructor ---

    public RimeDispatcher(RimeController controller) {
        this.controller = controller;
        // Simulates the Executors.newSingleThreadExecutor { Thread(it, "rime-main") } setup
        this.internalExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r);
            t.setName("rime-main");
            return t;
        });
    }

    // --- Public Methods ---

    /**
     * Start the dispatcher.
     * This function immediately executes the native startup process on the single thread
     * and begins processing the job queue.
     */
    public void start() {

        // Launch the main loop on the single thread
        internalExecutor.execute(() -> {
            synchronized (lifecycleLock) {
                if (isRunning.compareAndSet(false, true)) {
                    rimeMainThread = Thread.currentThread();
                    try {
                        controller.nativeStartup();

                        // Main message loop: runs until 'isRunning' is set to false
                        while (isRunning.get() && !Thread.currentThread().isInterrupted()) {
                            // Blocks until a job is available (similar to Kotlin's queue.take())
                            WrappedRunnable block = queue.take();

                            // The 'EMPTY' sentinel is used to break the loop on stop()
                            if (block == WrappedRunnable.EMPTY) {
                                break;
                            }
                            block.run();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt(); // Restore interrupt status
                    } finally {
                        controller.nativeFinalize();
                        rimeMainThread = null;
                        // Executor is not shut down here, just the loop breaks.
                    }
                }
            }
        });
    }

    /**
     * Stop the dispatcher gracefully.
     * This function blocks until the dispatcher's main loop and native finalize are complete.
     *
     * @return A list of the underlying Runnables that were not executed (remaining jobs).
     */
    public List<Runnable> stop() {
        if (isRunning.compareAndSet(true, false)) {
            // 1. Offer the sentinel to break the blocking 'queue.take()' in the main loop
            queue.offer(WrappedRunnable.EMPTY);

            // 2. Block until the main loop finishes its synchronized section (nativeFinalize done)
            //    We submit a blocking task and wait for its completion.
            Future<List<Runnable>> future = internalExecutor.submit((Callable<List<Runnable>>) () -> {
                // This code runs *after* the main loop finishes its lifecycleLock section.
                synchronized (lifecycleLock) {
                    List<WrappedRunnable> rest = new ArrayList<>();
                    // 3. Drain any remaining jobs from the queue (including the sentinel if not consumed)
                    queue.drainTo(rest);

                    // Convert WrappedRunnable list to Runnable list for return
                    List<Runnable> result = new ArrayList<>(rest.size());
                    for (WrappedRunnable wrapped : rest) {
                        if (wrapped != WrappedRunnable.EMPTY) {
                            result.add(wrapped.getUnderlyingRunnable());
                        }
                    }
                    return result;
                }
            });

            // Block and wait for the final task to complete (i.e., the loop has stopped and queue is drained)
            try {
                // Shut down the executor after the main loop has finished its work
                internalExecutor.shutdown();
                // We use future.get() to block until the shutdown-cleanup task is done.
                return future.get();
            } catch (InterruptedException | ExecutionException e) {
                // Attempt a forced shutdown if waiting failed
                internalExecutor.shutdownNow();
                // Return what we can, likely an empty list due to the exception
                return new ArrayList<>();
            }
        } else {
            return new ArrayList<>();
        }
    }

    /**
     * 异步投递一段任务到引擎队列（不等待结果）。用于部署这种「耗时几十秒、调用方不该阻塞」的活。
     *
     * @return false 表示 dispatcher 未运行，任务没有投递。
     */
    public boolean post(Runnable block) {
        if (!isRunning.get()) {
            return false;
        }
        queue.offer(new WrappedRunnable(block));
        return true;
    }

    /**
     * Dispatches a Runnable block to the Rime processing queue.
     *
     * @param block The Runnable job to execute.
     */
    // Replaces the CoroutineDispatcher's dispatch method
    public void dispatch(Runnable block) {
        if (!isRunning.get()) {
            throw new IllegalStateException("Dispatcher is not in running state!");
        }
        queue.offer(new WrappedRunnable(block));
    }
}
