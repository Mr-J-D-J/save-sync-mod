package dev.savesync.acceptance;

import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.io.PrintWriter;

import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectPackage;

/**
 * 独立验收兜底运行器：当 mod 集成代码暂时编译不通过时，test-dev 可用 javac 直接编译
 * core + acceptance 测试并用 JUnit Platform Launcher 运行，不依赖 Gradle/mod 主源集。
 *
 * <p>用法：{@code StandaloneAcceptanceRunner [全限定测试类名 ...]}；无参数则运行整个 acceptance 包。</p>
 */
public final class StandaloneAcceptanceRunner {
    private StandaloneAcceptanceRunner() {
    }

    public static void main(String[] args) {
        LauncherDiscoveryRequestBuilder builder = LauncherDiscoveryRequestBuilder.request();
        if (args.length == 0) {
            builder.selectors(selectPackage("dev.savesync.acceptance"));
        } else {
            for (String cls : args) {
                builder.selectors(selectClass(cls));
            }
        }
        LauncherDiscoveryRequest request = builder.build();
        SummaryGeneratingListener listener = new SummaryGeneratingListener();
        Launcher launcher = LauncherFactory.create();
        launcher.registerTestExecutionListeners(listener);
        launcher.execute(request);
        TestExecutionSummary summary = listener.getSummary();
        PrintWriter out = new PrintWriter(System.out, true);
        out.println("================ ACCEPTANCE SUMMARY ================");
        summary.printTo(out);
        summary.printFailuresTo(out, 30);
        out.println("ACCEPTANCE_TOTAL=" + summary.getTestsStartedCount()
                + " SUCCEEDED=" + summary.getTestsSucceededCount()
                + " FAILED=" + summary.getTestsFailedCount()
                + " SKIPPED=" + summary.getTestsSkippedCount()
                + " CONTAINER_FAILURES=" + summary.getContainersFailedCount());
        System.exit(summary.getTotalFailureCount() == 0 ? 0 : 1);
    }
}
