package dev.forbric.runtime;

/**
 * 一条从运行时探针日志中解析出的观测记录。
 *
 * <p>这是本项目里**唯一**来自实际运行的证据类型：其余一切都是静态源码结论。
 * 字段刻意与探针输出行一一对应，不做任何推断。
 *
 * @param seq    探针自增序号，代表观测到的先后（不是时间戳排序）
 * @param event  事件名，例如 {@code FMLCommonSetupEvent.dispatch}
 * @param thread 执行该观测的线程名，用于判断是否真的并行
 * @param micros 相对探针启动的微秒数
 * @param millis 绝对毫秒时间戳（epoch）
 * @param detail 附加信息，例如所属容器 modId
 */
public record ProbeObservation(
        int seq,
        String event,
        String thread,
        long micros,
        long millis,
        String detail) {

    public ProbeObservation {
        event = event == null ? "" : event;
        thread = thread == null ? "" : thread;
        detail = detail == null ? "" : detail;
    }

    /** 该观测是否发生在主线程上。 */
    public boolean onMainThread() {
        return thread.contains("main") || thread.contains("Server thread");
    }

    /** 简短可读形式。 */
    public String describe() {
        return "#" + seq + " " + event + " [" + thread + "]";
    }
}
