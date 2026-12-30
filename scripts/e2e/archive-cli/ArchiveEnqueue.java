import dev.savesync.archive.ArchiveOp;
import dev.savesync.archive.ArchiveStore;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * T19 E2E CLI harness: enqueue an ARCHIVE op exactly as the mod does (ArchiveStore.enqueueArchive),
 * without touching the Minecraft UI. Used only when the desktop is locked / for worker CLI integration
 * evidence. The worker then performs all git/API/Release/force-push work itself.
 *
 * Usage: java -cp "savesync-0.1.0.jar;harness-classes" ArchiveEnqueue <gameDir> <saveDir> <saveName>
 */
public final class ArchiveEnqueue {
    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: ArchiveEnqueue <gameDir> <saveDir> <saveName>");
            System.exit(2);
        }
        Path gameDir = Paths.get(args[0]).toAbsolutePath().normalize();
        Path saveDir = Paths.get(args[1]).toAbsolutePath().normalize();
        String saveName = args[2];
        ArchiveOp op = ArchiveStore.enqueueArchive(gameDir, saveDir, saveName);
        System.out.println("ENQUEUED mode=" + op.mode() + " phase=" + op.phase() + " seq=" + op.seq()
                + " reservedSeq=" + op.reservedSeq() + " tag=" + op.tagName() + " runId=" + op.runId()
                + " branch=" + op.branch() + " repo=" + op.repoPath());
    }
}
