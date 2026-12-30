import dev.savesync.helper.PushJournal;
import dev.savesync.mod.SaveSyncRuntime;
import dev.savesync.mod.SyncSettings;
import java.nio.file.Path;
import java.util.List;

public final class DebugT14 {
    public static void main(String[] args) throws Exception {
        Path instance = Path.of("E:/save-sync-mod-test/work/modh-runtime-harness/t14-run-1798609590349/instance");
        Path save = instance.resolve("saves").resolve("T14World");
        SyncSettings s = new SyncSettings(true, false, true, true, "main", List.of(), List.of(), true, false, List.of(),
                "confirm", "confirm", "x-access-token", "SAVESYNC_GITHUB_TOKEN", "config/savesync-token.txt", "git",
                120, 120, 40, 20, 512, 2, List.of(), false, false, false, 20, true, 5, 3600, true, 1800);
        SaveSyncRuntime rt = new SaveSyncRuntime(instance, () -> s);
        System.out.println("rt.file=" + rt.pushJournalFile(save));
        System.out.println("lib.file=" + PushJournal.defaultFile(save));
        System.out.println("eq=" + rt.pushJournalFile(save).equals(PushJournal.defaultFile(save)));
        try {
            PushJournal.Plan a = rt.readPushJournal(save);
            System.out.println("rt.read=" + (a == null ? "null" : a.phase() + " planned=" + a.plannedBatches() + " pushed=" + a.pushedBatches() + " rem=" + a.remainingBytes()));
        } catch (Throwable t) {
            System.out.println("rt.read threw " + t);
        }
        try {
            PushJournal.Plan b = PushJournal.read(PushJournal.defaultFile(save));
            System.out.println("lib.read=" + (b == null ? "null" : b.phase() + " planned=" + b.plannedBatches() + " pushed=" + b.pushedBatches() + " rem=" + b.remainingBytes()));
        } catch (Throwable t) {
            System.out.println("lib.read threw " + t);
        }
        System.out.println("rt.label=" + rt.pushJournalLabel(save));
        System.exit(0);
    }
}
