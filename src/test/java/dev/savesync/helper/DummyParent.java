package dev.savesync.helper;

/**
 * 可执行 harness 的 dummy 父进程：睡指定毫秒后自然退出（模拟游戏进程存活/退出）。
 * 仅用于测试，不进入生产 jar。
 */
public final class DummyParent {
    private DummyParent() {
    }

    /**
     * 入口：{@code DummyParent <sleepMillis>}。
     *
     * @param args [0]=睡眠毫秒
     * @throws Exception 被中断时
     */
    public static void main(String[] args) throws Exception {
        long millis = args.length > 0 ? Long.parseLong(args[0]) : 5000L;
        try {
            Thread.sleep(Math.max(0L, millis));
        } catch (InterruptedException ignored) {
            // 退出。
        }
    }
}
