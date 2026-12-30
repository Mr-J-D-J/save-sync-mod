import dev.savesync.archive.ArchiveOp;
import dev.savesync.archive.ArchiveStore;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * T19/T20 E2E CLI harness: enqueue an ADOPT op exactly as the mod's ArchiveMismatchScreen "override"
 * does (ArchiveStore.enqueueAdopt), without touching the Minecraft UI. The worker then performs the
 * remote clone / backup / replacement itself.
 *
 * Usage: java -cp "savesync-0.1.0.jar;harness-classes" ArchiveEnqueueAdopt <gameDir> <saveDir> <saveName> <remoteSeq> <remoteMainSha> <branch>
 */
public final class ArchiveEnqueueAdopt {
    public static void main(String[] args) throws Exception {
        if (args.length < 6) {
            System.err.println("usage: ArchiveEnqueueAdopt <gameDir> <saveDir> <saveName> <remoteSeq> <remoteMainSha> <branch>");
            System.exit(2);
        }
        Path gameDir = Paths.get(args[0]).toAbsolutePath().normalize();
        Path saveDir = Paths.get(args[1]).toAbsolutePath().normalize();
        String saveName = args[2];
        int remoteSeq = Integer.parseInt(args[3]);
        String remoteMainSha = args[4];
        String branch = args[5];
        ArchiveOp op = ArchiveStore.enqueueAdopt(gameDir, saveDir, saveName, remoteSeq, remoteMainSha, branch);
        System.out.println("ENQUEUED mode=" + op.mode() + " phase=" + op.phase() + " seq=" + op.seq()
                + " remoteSeq=" + op.remoteSeq() + " remoteMainSha=" + op.remoteMainSha()
                + " targetSha=" + op.targetSha() + " runId=" + op.runId() + " branch=" + op.branch()
                + " backupPath=" + op.backupPath() + " tmpPath=" + op.tmpPath());
    }
}
