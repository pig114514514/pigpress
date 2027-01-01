package com.pigpress.core.model;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 任务队列 — 可见的压缩/解压任务列表（v2）
 *
 * 底层执行：内部单线程 Executor 串行执行（保持串行纪律）。
 * 本类负责：状态/进度记录、取消联动、监听器广播（通知栏用）。
 *
 * 线程模型：更新在 worker 线程，UI 通过 snapshot() 取副本。
 */
public final class TaskQueue {

    public enum Status { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

    public static final class Task {
        public final int id;
        public final String title;   // 如 "压缩 → 7Z"
        public final String detail;  // 如 输出路径
        public volatile Status status = Status.QUEUED;
        public volatile int percent = -1;      // -1 = 未知
        public volatile String phase = "";     // 当前阶段描述
        public volatile boolean cancelRequested = false;
        /** v1.47.38: 协作式暂停——body 在文件边界轮询此标志挂起 */
        public volatile boolean paused = false;
        volatile boolean failedFlag = false;   // body 内调 fail() 置位
        public volatile long startMs = 0, endMs = 0;

        Task(int id, String title, String detail) {
            this.id = id;
            this.title = title;
            this.detail = detail;
        }

        /** body 内显式宣告失败（有 ❌ 日志但正常返回的路径用） */
        public void fail() { failedFlag = true; }

        public String statusLabel() {
            switch (status) {
                case QUEUED:   return "排队中";
                case RUNNING:  return paused ? "⏸ 已暂停"
                        : (percent >= 0 ? "运行 " + percent + "%" : "运行中");
                case DONE:     return "✅ 完成";
                case FAILED:   return "❌ 失败";
                case CANCELLED:return "⏹ 已取消";
            }
            return "";
        }
    }

    public interface TaskBody {
        void run(Task task) throws Exception;
    }

    /** 队列变化监听（通知栏服务用，全部回调在 worker 线程） */
    public interface Listener { void onQueueChanged(); }

    private static final TaskQueue INSTANCE = new TaskQueue();

    public static TaskQueue get() { return INSTANCE; }

    private final List<Task> tasks = new ArrayList<>();
    private final ExecutorService serial = Executors.newSingleThreadExecutor();
    /** 并行 lane：批量并行压缩用（v1.47.32）。池上限 6 路（dev181 放开：小文件极端场景每文件单独包时用户自担内存） */
    private final ExecutorService parallel = Executors.newFixedThreadPool(6);
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private int nextId = 1;
    /** 运行中任务被取消时回调（MainActivity 用它联动 taskCancelled） */
    public volatile Runnable onCancelRunning = null;

    public void addListener(Listener l) { listeners.add(l); }
    public void removeListener(Listener l) { listeners.remove(l); }

    private void notifyListeners() {
        for (Listener l : listeners) {
            try { l.onQueueChanged(); } catch (Throwable ignored) {}
        }
    }

    public synchronized Task enqueue(String title, String detail) {
        Task t = new Task(nextId++, title, detail);
        tasks.add(t);
        // 只保留最近 30 条，防止无限增长
        while (tasks.size() > 30) tasks.remove(0);
        return t;
    }

    /** 提交一个任务体：自动管理 RUNNING→终态 转换，内部单线程串行执行。返回 task 供 UI 取消。 */
    public Task submit(String title, String detail, TaskBody body) {
        return submitInternal(title, detail, body, serial);
    }

    /** 并行提交（v1.47.31）：走独立 2 线程池，与串行 lane 互不阻塞。批量并行压缩专用。 */
    public Task submitParallel(String title, String detail, TaskBody body) {
        return submitInternal(title, detail, body, parallel);
    }

    private Task submitInternal(String title, String detail, TaskBody body, ExecutorService pool) {
        final Task t = enqueue(title, detail);
        pool.submit(() -> {
            t.status = Status.RUNNING;
            t.startMs = System.currentTimeMillis();
            notifyListeners();
            try {
                body.run(t);
                t.status = t.cancelRequested ? Status.CANCELLED
                         : (t.failedFlag ? Status.FAILED : Status.DONE);
            } catch (Exception e) {
                t.status = t.cancelRequested ? Status.CANCELLED : Status.FAILED;
                t.phase = e.getMessage() == null ? "异常" : e.getMessage();
            } finally {
                t.endMs = System.currentTimeMillis();
                notifyListeners();
            }
        }, "pigpress-task-" + t.id);
        notifyListeners();
        return t;
    }

    /** v1.47.38: 暂停/恢复——协作式，body 在文件边界轮询 task.paused 挂起 */
    public synchronized boolean pause(int taskId) {
        for (Task t : tasks) {
            if (t.id == taskId && t.status == Status.RUNNING && !t.paused) {
                t.paused = true;
                notifyListeners();
                return true;
            }
        }
        return false;
    }

    public synchronized boolean resume(int taskId) {
        for (Task t : tasks) {
            if (t.id == taskId && t.paused) {
                t.paused = false;
                notifyListeners();
                return true;
            }
        }
        return false;
    }

    /** 取消：排队中直接标记；运行中触发全局取消回调 */
    public synchronized boolean cancel(int taskId) {
        for (Task t : tasks) {
            if (t.id == taskId) {
                if (t.status == Status.QUEUED) {
                    t.status = Status.CANCELLED;
                    t.endMs = System.currentTimeMillis();
                    notifyListeners();
                    return true;
                } else if (t.status == Status.RUNNING) {
                    t.cancelRequested = true;
                    if (onCancelRunning != null) onCancelRunning.run();
                    notifyListeners();
                    return true;
                }
                return false;
            }
        }
        return false;
    }

    public synchronized void clearFinished() {
        List<Task> keep = new ArrayList<>();
        for (Task t : tasks) {
            if (t.status == Status.QUEUED || t.status == Status.RUNNING) keep.add(t);
        }
        tasks.clear();
        tasks.addAll(keep);
        notifyListeners();
    }

    public synchronized int activeCount() {
        int n = 0;
        for (Task t : tasks) {
            if (t.status == Status.QUEUED || t.status == Status.RUNNING) n++;
        }
        return n;
    }

    /** 当前运行中的任务（无则 null） */
    public synchronized Task runningTask() {
        for (Task t : tasks) if (t.status == Status.RUNNING) return t;
        return null;
    }

    public synchronized List<Task> snapshot() {
        return new ArrayList<>(tasks);
    }
}
