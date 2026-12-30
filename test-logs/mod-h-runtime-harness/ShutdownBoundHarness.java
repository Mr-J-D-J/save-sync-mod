import dev.savesync.mod.SaveSyncRuntime;
import dev.savesync.mod.SyncSettings;
import java.nio.file.Path;
import java.util.List;

/**
 * 验证 SaveSyncRuntime 的 shutdown hook 有界等待：
 * 提交一个 60s 的模拟慢任务后立即 System.exit(0)，钩子应只等待约 EXIT_WAIT_MILLIS(20000ms) → 中断 → 收尾退出，
 * 而不是等满 60s。由外部脚本计时并检查 instance/logs/savesync.log 末尾三行。
 */
public final class ShutdownBoundHarness {
    public static void main(String[] args) throws Exception {
        Path instance = Path.of(args.length > 0 ? args[0] : "E:/save-sync-mod-test/work/modh-runtime-harness/shutdown-run");
        SyncSettings s = new SyncSettings(
                true, false, false, true, "main",
                List.of(), List.of(),
                true, false, List.of(),
                "confirm", "confirm",
                "x-access-token", "SAVESYNC_GITHUB_TOKEN", "config/savesync-token.txt", "git",
                120, 300, 40, 20, 512, 1500, List.of(),
                false, false, false,
                20, true, 15, 3600, true, 1800);
        SaveSyncRuntime rt = new SaveSyncRuntime(instance, () -> s);
        rt.submit("长任务（模拟慢推送）", null, () -> {
            try {
                Thread.sleep(60_000L);
                System.out.println("WORKER_FINISHED_WITHOUT_INTERRUPT");
            } catch (InterruptedException e) {
                System.out.println("WORKER_INTERRUPTED_AT=" + System.currentTimeMillis());
                Thread.currentThread().interrupt();
            }
        });
        Thread.sleep(500L);
        System.out.println("MAIN_EXIT_REQUEST_AT=" + System.currentTimeMillis());
        System.out.flush();
        System.exit(0);
    }

    private ShutdownBoundHarness() {
    }
}
