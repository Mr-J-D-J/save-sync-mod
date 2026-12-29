package dev.savesync.acceptance;

import dev.savesync.core.RemotePolicy;
import dev.savesync.core.SaveEntry;
import dev.savesync.core.SaveKind;
import dev.savesync.core.SaveScanner;
import dev.savesync.mod.ScanRoots;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static dev.savesync.acceptance.AcceptanceSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A 组：扫描与白名单独立验收（prompt §4.2–4.7 / CONTRACT §2、§8.5）。
 *
 * <p>仅通过公开 API（RemotePolicy / SaveScanner / ScanRoots）驱动，期望值来自需求与契约；
 * 不修改被测实现，不读取 token。</p>
 */
@Tag("acceptance")
@TestMethodOrder(MethodOrderer.MethodName.class)
@DisplayName("A. 扫描 / 白名单 / 只读不变性")
class ScanAllowlistAcceptanceTest extends AcceptanceTestBase {

    private static final String PUBLIC = "https://github.com/Mr-J-D-J/save-sync-mod.git";
    private static final String PUBLIC_CANON = "https://github.com/mr-j-d-j/save-sync-mod";

    // ------------------------------------------------------------------
    // A-01/A-02/A-04/A-05: URL 规范化等价类
    // ------------------------------------------------------------------

    @Test
    @DisplayName("A-01 URL 规范化：HTTPS/SSH/git/大小写/userinfo/.git 变体归一")
    void a01_urlCanonicalizationEquivalence() {
        String canon = RemotePolicy.canonicalize(PUBLIC);
        log("canonical(" + PUBLIC + ") = " + canon);
        assertNotNull(canon, "公开模组仓库 URL 必须可规范化");
        assertTrue(canon.contains("github.com") && canon.toLowerCase(Locale.ROOT).endsWith("save-sync-mod"),
                "规范化结果应指向 github.com/Mr-J-D-J/save-sync-mod，实际: " + canon);

        List<String> same = List.of(
                PUBLIC,
                "https://github.com/Mr-J-D-J/save-sync-mod",
                "https://github.com/Mr-J-D-J/save-sync-mod/",
                "https://GitHub.com/Mr-J-D-J/Save-Sync-Mod.git",
                "https://x-access-token@github.com/Mr-J-D-J/save-sync-mod.git",
                "https://someone@github.com/Mr-J-D-J/save-sync-mod.git",
                "git@github.com:Mr-J-D-J/save-sync-mod.git",
                "git@github.com:Mr-J-D-J/save-sync-mod",
                "ssh://git@github.com/Mr-J-D-J/save-sync-mod.git",
                "ssh://git@github.com:22/Mr-J-D-J/save-sync-mod.git",
                "git://github.com/Mr-J-D-J/save-sync-mod.git",
                "https://github.com:443/Mr-J-D-J/save-sync-mod.git",
                "github.com/Mr-J-D-J/save-sync-mod",
                "  https://github.com/Mr-J-D-J/save-sync-mod.git  "
        );
        for (String v : same) {
            log("same-remote variant: " + v);
            String c = RemotePolicy.canonicalize(v);
            assertNotNull(c, "应可规范化: " + v);
            assertEquals(canon, c, "变体应归一到同一 canonical: " + v);
            assertTrue(RemotePolicy.sameRemote(PUBLIC, v), "sameRemote 应为 true: " + v);
        }

        // 不同仓库/伪装必须不相等（不得前缀匹配）
        List<String> different = List.of(
                "https://github.com/Mr-J-D-J/save-sync-mod-evil.git",
                "https://github.com/Mr-J-D-J/save-sync-mod2.git",
                "https://github.com/Evil/save-sync-mod.git",
                "https://github.com/Mr-J-D-J/save-sync-mod/extra",
                "https://github.com/Mr-J-D-J/save-sync-demo.git"
        );
        for (String v : different) {
            String c = RemotePolicy.canonicalize(v);
            log("different-remote: " + v + " -> " + c);
            assertNotEquals(canon, c, "不同仓库不得归一为同一 canonical: " + v);
            assertFalse(RemotePolicy.sameRemote(PUBLIC, v), "sameRemote 必须为 false: " + v);
        }

        // 非法/危险输入必须拒绝（返回 null）
        List<String> invalid = List.of(
                "",
                "   ",
                "https://user:sup3rsecret@github.com/Mr-J-D-J/save-sync-mod.git",
                "https://github.com/Mr-J-D-J/../save-sync-mod.git",
                "https://github.com/Mr-J-D-J/save-sync-mod.git\nhttps://evil.example/x",
                "./relative/repo.git",
                "../relative/repo.git"
        );
        for (String v : invalid) {
            String c = RemotePolicy.canonicalize(v);
            log("invalid-input -> " + (c == null ? "null" : c) + " | input=" + v.replace("\n", "\\n"));
            assertNull(c, "非法/含密码输入必须拒绝: " + v.replace("\n", "\\n"));
        }

        // 展示脱敏：userinfo 与 query 中的凭据不得回显
        String display = RemotePolicy.sanitizeForDisplay("https://user:sup3rsecret@github.com/ExampleOrg/Repo.git?access_token=abc123#frag");
        log("sanitizeForDisplay -> " + display);
        assertFalse(display.contains("sup3rsecret"), "展示不得含密码: " + display);
        assertFalse(display.contains("access_token"), "展示不得含 query 凭据: " + display);
        assertTrue(display.contains("github.com"), "展示应保留主机: " + display);
    }

    // ------------------------------------------------------------------
    // A-02 默认策略 & 公开仓硬闸 + allowPublicRemoteSync 开关
    // ------------------------------------------------------------------

    @Test
    @DisplayName("A-02 默认策略：默认白名单=公开存档仓 Structure-1(SSH/大小写变体→MANAGED)；公开源码仓 save-sync-mod 默认 PUSH_BLOCKED；显式开关才放行")
    void a02_publicRepoGateAndSwitch() {
        String saveRepo = "https://github.com/Mr-J-D-J/Structure-1.git";
        assertEquals(saveRepo, RemotePolicy.DEFAULT_SAVE_REPO, "默认受管存档仓库应为 Structure-1");
        RemotePolicy def = RemotePolicy.defaults();
        assertFalse(def.allowPublicRemoteSync(), "默认 allowPublicRemoteSync 必须为 false");
        assertTrue(def.isAllowed(saveRepo), "默认 allowlist 应包含公开存档仓 Structure-1");
        assertFalse(def.isAllowed(PUBLIC), "默认 allowlist 不得包含公开模组代码仓 save-sync-mod");
        assertTrue(def.isKnownPublic(PUBLIC), "公开模组仓应被识别为 known-public");
        assertTrue(def.isPushBlocked(PUBLIC), "默认 allowPublicRemoteSync=false 时公开仓应禁写");
        assertFalse(def.isKnownPublic(saveRepo), "Structure-1 虽已公开，但 known-public 仅 save-sync-mod 源码仓，不应把这二者混为一谈");
        assertFalse(def.isPushBlocked(saveRepo), "Structure-1 不应被禁写");

        // 默认 origin=Structure-1（HTTPS/SSH/大小写/userinfo 变体）→ MANAGED
        for (String v : List.of(saveRepo,
                "https://github.com/Mr-J-D-J/Structure-1",
                "https://github.com/Mr-J-D-J/Structure-1/",
                "https://GitHub.com/Mr-J-D-J/Structure-1.git",
                "git@github.com:Mr-J-D-J/Structure-1.git",
                "git@github.com:Mr-J-D-J/Structure-1",
                "ssh://git@github.com/Mr-J-D-J/Structure-1.git",
                "ssh://git@github.com:22/Mr-J-D-J/Structure-1.git",
                "git://github.com/Mr-J-D-J/Structure-1.git",
                "https://x-access-token@github.com/Mr-J-D-J/Structure-1.git",
                "https://github.com:443/Mr-J-D-J/Structure-1.git")) {
            SaveKind k = def.classify(v, v);
            log("default classify(Structure-1 variant " + v + ") = " + k);
            assertEquals(SaveKind.MANAGED, k, "默认配置下 Structure-1 变体应为 MANAGED: " + v);
            assertTrue(RemotePolicy.sameRemote(saveRepo, v), "Structure-1 变体应视为同一仓库: " + v);
        }

        // 默认 origin=公开模组仓（任意变体，即使不在 allowlist）→ PUSH_BLOCKED_PUBLIC_REPO（第二道闸先于 allowlist）
        for (String v : List.of(PUBLIC, "https://github.com/Mr-J-D-J/save-sync-mod",
                "git@github.com:Mr-J-D-J/save-sync-mod.git",
                "ssh://git@github.com:22/Mr-J-D-J/save-sync-mod.git",
                "https://x-access-token@github.com/Mr-J-D-J/save-sync-mod.git",
                "https://GitHub.com/Mr-J-D-J/Save-Sync-Mod.git")) {
            SaveKind k = def.classify(v, v);
            log("default classify(public variant " + v + ") = " + k);
            assertEquals(SaveKind.PUSH_BLOCKED_PUBLIC_REPO, k,
                    "默认策略下公开仓变体必须分类为 PUSH_BLOCKED_PUBLIC_REPO: " + v);
        }
        assertEquals(SaveKind.REMOTE_NOT_ALLOWED, def.classify("https://github.com/Someone/Else.git", "https://github.com/Someone/Else.git"));
        assertEquals(SaveKind.REMOTE_NOT_ALLOWED, def.classify("https://github.com/Mr-J-D-J/save-sync-mod-evil.git",
                "https://github.com/Mr-J-D-J/save-sync-mod-evil.git"));
        assertEquals(SaveKind.REMOTE_NOT_ALLOWED, def.classify(null, null));
        assertEquals(SaveKind.REMOTE_NOT_ALLOWED, def.classify("", ""));

        // 即使显式 allowlist 加入 public 且 pushBlocked 为空，allowPublic=false 时 known-public 硬闸仍生效
        RemotePolicy hardGate = new RemotePolicy(List.of(PUBLIC), List.of(), false);
        log("hardGate classify(public) = " + hardGate.classify(PUBLIC, PUBLIC));
        assertEquals(SaveKind.PUSH_BLOCKED_PUBLIC_REPO, hardGate.classify(PUBLIC, PUBLIC),
                "known-public 硬闸不得被配置绕过（allowPublicRemoteSync=false）");
        assertFalse(hardGate.isPushBlocked("git@gitlab.com:Mr-J-D-J/save-sync-mod.git"), "非 github 同名仓不是 known-public");
        assertTrue(hardGate.isPushBlocked("git@github.com:Mr-J-D-J/save-sync-mod.git"));

        // 显式开启 allowPublicRemoteSync=true 且将公开仓加入 allowlist、不在 pushBlockedRemotes → MANAGED（仅策略层；不触网）
        RemotePolicy allowPublic = new RemotePolicy(List.of(PUBLIC), List.of(), true);
        assertTrue(allowPublic.allowPublicRemoteSync());
        assertTrue(allowPublic.isKnownPublic(PUBLIC), "known-public 身份不应改变");
        assertFalse(allowPublic.isPushBlocked(PUBLIC), "显式开启且未显式禁写时 known-public 不再默认禁写");
        SaveKind allowedKind = allowPublic.classify(PUBLIC, PUBLIC);
        log("allowPublic classify(public) = " + allowedKind);
        assertEquals(SaveKind.MANAGED, allowedKind, "allowPublicRemoteSync=true 时公开仓（在 allowlist 中且未禁写）应可受管");
        assertEquals(SaveKind.MANAGED, allowPublic.classify("git@github.com:Mr-J-D-J/save-sync-mod.git",
                "ssh://git@github.com:22/Mr-J-D-J/save-sync-mod.git"), "SSH(含默认端口 22) 变体在开启后同样可受管");
        assertEquals(SaveKind.MANAGED, allowPublic.classify("git@github.com:Mr-J-D-J/save-sync-mod.git",
                "ssh://git@github.com/Mr-J-D-J/save-sync-mod.git"), "SSH(无端口) 变体在开启后同样可受管");
        // 负向：ssh:// 下把 owner 写在端口位置是非法 URL（CONTRACT §2.3），不得被当作同一仓库放行
        assertNull(RemotePolicy.canonicalize("ssh://git@github.com:Mr-J-D-J/save-sync-mod.git"),
                "ssh://host:owner/repo 混合写法应判非法（端口位置不是数字）");
        assertEquals(SaveKind.REMOTE_NOT_ALLOWED,
                allowPublic.classify("git@github.com:Mr-J-D-J/save-sync-mod.git", "ssh://git@github.com:Mr-J-D-J/save-sync-mod.git"),
                "非法 ssh:// 端口写法即使 allowPublic=true 也不得分类为 MANAGED");

        // 仅 allowPublic=true 但未加入 allowlist → REMOTE_NOT_ALLOWED
        RemotePolicy allowOnly = new RemotePolicy(List.of(), List.of(), true);
        assertEquals(SaveKind.REMOTE_NOT_ALLOWED, allowOnly.classify(PUBLIC, PUBLIC),
                "仅 allowPublic=true 而未加入 allowlist → 不得 MANAGED");
        // 显式 pushBlockedRemotes 命中始终 PUSH_BLOCKED（不论 allowPublic 与 allowlist）
        RemotePolicy allowButBlocked = new RemotePolicy(List.of(PUBLIC), List.of(PUBLIC), true);
        assertEquals(SaveKind.PUSH_BLOCKED_PUBLIC_REPO, allowButBlocked.classify(PUBLIC, PUBLIC),
                "显式 pushBlockedRemotes 命中时必须始终拒绝（即使 allowPublic=true）");
        // 显式开启只解除 known-public；额外 pushBlocked 仍生效
        String blocked = "https://github.com/ExampleOrg/BlockedSave.git";
        RemotePolicy allowWithExtraBlock = new RemotePolicy(List.of(PUBLIC, blocked), List.of(blocked), true);
        assertEquals(SaveKind.PUSH_BLOCKED_PUBLIC_REPO, allowWithExtraBlock.classify(blocked, blocked),
                "显式 allowPublic 不应解除额外 pushBlockedRemotes");
        assertEquals(SaveKind.REMOTE_NOT_ALLOWED,
                allowWithExtraBlock.classify("https://github.com/ExampleOrg/NotListed.git", "https://github.com/ExampleOrg/NotListed.git"));

        // 空 allowlist：任何仓库都不受管
        RemotePolicy empty = new RemotePolicy(List.of(), null, true);
        assertTrue(empty.allowedRemotes().isEmpty());
        assertEquals(SaveKind.REMOTE_NOT_ALLOWED, empty.classify(PUBLIC, PUBLIC));

        // pushurl 安全：fetch 允许但 push 不合法/被禁 → 必须拒绝
        String allowedSave = "https://github.com/ExampleOrg/SharedSave.git";
        RemotePolicy custom = new RemotePolicy(List.of(allowedSave), List.of(), false);
        assertEquals(SaveKind.MANAGED, custom.classify(allowedSave, allowedSave));
        assertEquals(SaveKind.REMOTE_NOT_ALLOWED,
                custom.classify(allowedSave, "https://github.com/Other/Different.git"),
                "fetch 命中但 pushurl 不在 allowlist → 不得 MANAGED");
        assertEquals(SaveKind.PUSH_BLOCKED_PUBLIC_REPO,
                custom.classify(allowedSave, PUBLIC),
                "pushurl 指向 known-public → 必须 PUSH_BLOCKED_PUBLIC_REPO");
        assertEquals(SaveKind.REMOTE_NOT_ALLOWED,
                custom.classify("https://github.com/Other/Different.git", allowedSave),
                "fetch 不在 allowlist → 不得 MANAGED");
        // 默认配置下公开仓即使配置了 pushurl 指向合法仓库，fetch 命中 known-public 仍必须拒绝
        assertEquals(SaveKind.PUSH_BLOCKED_PUBLIC_REPO,
                new RemotePolicy(List.of(PUBLIC), List.of(), false).classify(PUBLIC, "https://github.com/ExampleOrg/SharedSave.git"),
                "fetch URL 命中 known-public 时整体必须拒绝");
    }

    @Test
    @DisplayName("A-03 自定义白名单：SSH/HTTPS 变体命中；伪装/越界拒绝")
    void a03_customPolicySshHttpsVariants() {
        String repo = "https://github.com/ExampleOrg/SharedSave.git";
        RemotePolicy policy = new RemotePolicy(List.of(repo), List.of(), false);
        String canon = RemotePolicy.canonicalize(repo);
        assertNotNull(canon);
        List<String> variants = List.of(
                repo,
                "https://github.com/ExampleOrg/SharedSave",
                "https://github.com/ExampleOrg/SharedSave/",
                "https://github.com/exampleorg/sharedsave.git",
                "https://x-access-token@github.com/ExampleOrg/SharedSave.git",
                "git@github.com:ExampleOrg/SharedSave.git",
                "git@github.com:ExampleOrg/SharedSave",
                "ssh://git@github.com/ExampleOrg/SharedSave.git",
                "ssh://git@github.com:22/ExampleOrg/SharedSave.git",
                "git://github.com/ExampleOrg/SharedSave.git"
        );
        for (String v : variants) {
            assertEquals(canon, RemotePolicy.canonicalize(v), "变体 canonical 应相等: " + v);
            assertEquals(SaveKind.MANAGED, policy.classify(v, v), "变体应命中 allowlist → MANAGED: " + v);
            log("managed variant OK: " + v);
        }
        for (String bad : List.of(
                "https://github.com/ExampleOrg/SharedSave-evil.git",
                "https://github.com/ExampleOrg/SharedSave/extra",
                "https://github.com/ExampleOrg2/SharedSave.git",
                "https://github.com/Mr-J-D-J/save-sync-mod.git",
                "https://gitlab.com/ExampleOrg/SharedSave.git")) {
            SaveKind k = policy.classify(bad, bad);
            log("non-matching " + bad + " -> " + k);
            assertNotEquals(SaveKind.MANAGED, k, "不相关仓库/伪装不得 MANAGED: " + bad);
        }

        // 本地 bare 路径与 file:// URI 等价、允许；未配置的裸仓不受管
        Path bare = TEST_ROOT.resolve("fixtures/scan/remotes/本地-未创建.git");
        String[] localForms = {
                bare.toString(),
                bare.toString().replace('\\', '/'),
                bare.toUri().toString()
        };
        String localCanon = RemotePolicy.canonicalize(localForms[0]);
        log("local canonical = " + localCanon);
        assertNotNull(localCanon);
        for (String f : localForms) {
            assertEquals(localCanon, RemotePolicy.canonicalize(f), "本地路径形式应归一: " + f);
            assertTrue(RemotePolicy.sameRemote(localForms[0], f), "sameRemote 本地路径应为 true: " + f);
        }
        RemotePolicy localPolicy = new RemotePolicy(List.of(bare.toString()), List.of(), false);
        assertEquals(SaveKind.MANAGED, localPolicy.classify(bare.toString(), bare.toString()), "配置的本地 bare 应受管");
        assertEquals(SaveKind.MANAGED, localPolicy.classify(localForms[0], localForms[2]), "本地路径与 file:// 混用应受管");
        assertEquals(SaveKind.REMOTE_NOT_ALLOWED,
                localPolicy.classify(bare.toString(), "E:/save-sync-mod-test/fixtures/scan/remotes/other.git"),
                "pushurl 指向未配置本地仓 → 不得 MANAGED");
        assertEquals(SaveKind.REMOTE_NOT_ALLOWED,
                localPolicy.classify("E:/save-sync-mod-test/fixtures/scan/remotes/unlisted.git",
                        "E:/save-sync-mod-test/fixtures/scan/remotes/unlisted.git"),
                "未配置本地 bare → REMOTE_NOT_ALLOWED");
        // 本地 allowlist 不影响 known-public 硬闸
        assertEquals(SaveKind.PUSH_BLOCKED_PUBLIC_REPO, localPolicy.classify(PUBLIC, PUBLIC),
                "仅配置本地 bare 时公开模组仓仍不得受管");
    }

    // ------------------------------------------------------------------
    // A-06/A-08/A-09: 扫描分类矩阵 + 只读不变性
    // ------------------------------------------------------------------

    @Test
    @DisplayName("A-06 扫描分类矩阵（受管/无.git/不匹配/公开仓/密码URL/pushurl 越界）+ 只读")
    void a06_scannerCategoriesAndReadOnly() {
        requireTestRoot();
        Path caseDir = freshCase("scan", "categories");
        Path bare = caseDir.resolve("remotes/managed.git");
        initBare(bare);
        Path saves = caseDir.resolve("versions/1.21.1-NeoForge_21.1.268/saves");
        FilesCreate(saves);

        String publicSsh = "git@github.com:Mr-J-D-J/save-sync-mod.git";
        String otherRepo = "https://github.com/Someone/OtherSave.git";
        String passwordUrl = "https://user:sup3rsecret@github.com/ExampleOrg/SharedSave.git";

        Map<String, Path> repos = new LinkedHashMap<>();
        repos.put("联机-受管", saveRepo(saves, "联机-受管", bare.toString(), null));
        repos.put("联机-受管-fileURI", saveRepo(saves, "联机-受管-fileURI", bare.toUri().toString(), null));
        repos.put("公开仓-HTTPS", saveRepo(saves, "公开仓-HTTPS", PUBLIC, null));
        repos.put("公开仓-SSH", saveRepo(saves, "公开仓-SSH", publicSsh, null));
        repos.put("其他仓库", saveRepo(saves, "其他仓库", otherRepo, null));
        repos.put("前缀伪装", saveRepo(saves, "前缀伪装", "https://github.com/Mr-J-D-J/save-sync-mod-evil.git", null));
        repos.put("pushurl越界", saveRepo(saves, "pushurl越界", bare.toString(), otherRepo));
        repos.put("无git-联机", savePlainDir(saves, "无git-联机"));
        repos.put("空remote", saveRepo(saves, "空remote", null, null));
        repos.put("含密码URL", saveRepo(saves, "含密码URL", passwordUrl, null));
        // 隐藏目录与普通文件不应出现在结果中
        saveRepo(saves, ".隐藏存档", bare.toString(), null);
        writeText(saves.resolve("普通文件.txt"), "not a save\n");

        RemotePolicy policy = new RemotePolicy(
                List.of(bare.toString(), PUBLIC, "https://github.com/ExampleOrg/SharedSave.git"),
                List.of(PUBLIC), false);
        SaveScanner scanner = new SaveScanner(policy);

        Map<String, String> before = snapshot(caseDir);
        List<SaveEntry> entries = scanner.scan(saves);
        List<SaveEntry> again = scanner.scanRoots(List.of(saves, saves, caseDir.resolve("no-such-root")));

        StringBuilder table = new StringBuilder("扫描结果 (" + entries.size() + "):\n");
        Map<String, SaveEntry> byName = new LinkedHashMap<>();
        for (SaveEntry e : entries) {
            byName.put(e.displayName, e);
            table.append(String.format("  %-22s kind=%-26s managed=%-5s hasGit=%-5s origin=%s reason=%s%n",
                    e.displayName, e.kind, e.managed, e.hasGit, e.originUrl, e.reason));
        }
        log(table.toString());

        assertEquals(10, entries.size(), "应有 10 个非隐藏存档目录");
        assertFalse(byName.containsKey(".隐藏存档"), "隐藏目录必须跳过");
        assertEquals(entries.size(), again.size(), "重复根应去重、缺失根应跳过");
        for (int i = 0; i < entries.size(); i++) {
            assertEquals(entries.get(i).saveDir, again.get(i).saveDir, "scan 与 scanRoots 顺序应一致");
        }
        // 排序：按目录名不区分大小写
        List<String> names = entries.stream().map(e -> e.displayName).collect(Collectors.toList());
        List<String> sorted = new ArrayList<>(names);
        sorted.sort((a, b) -> {
            int c = a.toLowerCase(Locale.ROOT).compareTo(b.toLowerCase(Locale.ROOT));
            return c != 0 ? c : a.compareTo(b);
        });
        assertEquals(sorted, names, "结果应按目录名不区分大小写排序");

        assertEntry(byName.get("联机-受管"), SaveKind.MANAGED, true, true);
        assertEntry(byName.get("联机-受管-fileURI"), SaveKind.MANAGED, true, true);
        assertEntry(byName.get("公开仓-HTTPS"), SaveKind.PUSH_BLOCKED_PUBLIC_REPO, false, true);
        assertEntry(byName.get("公开仓-SSH"), SaveKind.PUSH_BLOCKED_PUBLIC_REPO, false, true);
        assertEntry(byName.get("其他仓库"), SaveKind.REMOTE_NOT_ALLOWED, false, true);
        assertEntry(byName.get("前缀伪装"), SaveKind.REMOTE_NOT_ALLOWED, false, true);
        assertEntry(byName.get("pushurl越界"), SaveKind.REMOTE_NOT_ALLOWED, false, true);
        assertEntry(byName.get("无git-联机"), SaveKind.NO_GIT, false, false);
        assertEntry(byName.get("空remote"), SaveKind.REMOTE_NOT_ALLOWED, false, true);
        SaveEntry pw = byName.get("含密码URL");
        assertNotNull(pw);
        assertFalse(pw.managed, "含密码 URL 不得受管");
        assertTrue(pw.kind == SaveKind.REMOTE_NOT_ALLOWED || pw.kind == SaveKind.PROBE_ERROR,
                "含密码 URL 应为 REMOTE_NOT_ALLOWED/PROBE_ERROR，实际: " + pw.kind);
        assertFalse(pw.originUrl != null && pw.originUrl.contains("sup3rsecret"), "originUrl 必须脱敏: " + pw.originUrl);
        assertFalse(pw.toString().contains("sup3rsecret"), "SaveEntry.toString 不得泄漏密码");
        assertFalse(pw.reason.contains("sup3rsecret"), "reason 不得泄漏密码");
        assertEquals(SaveKind.NO_GIT, scanner.inspect(saves.resolve("无git-联机")).kind);
        assertEquals(SaveKind.PROBE_ERROR, scanner.inspect(saves.resolve("不存在的存档")).kind, "不存在的目录不得抛异常，应为 PROBE_ERROR");
        assertFalse(scanner.inspect(saves.resolve("不存在的存档")).managed);

        // 只读铁律：扫描前后（含全部 .git 文件）目录快照完全一致
        Map<String, String> after = snapshot(caseDir);
        assertUnchanged("扫描后夹具（含 .git）", before, after);
        log("只读快照一致: entries=" + before.size());
    }

    // ------------------------------------------------------------------
    // A-07: PCL 多版本扫描根 + 中文路径
    // ------------------------------------------------------------------

    @Test
    @DisplayName("A-07 PCL 多版本扫描根解析 + 中文目录 + 只读")
    void a07_pclMultiVersionRoots() {
        requireTestRoot();
        Path caseDir = freshCase("scan", "pcl");
        Path bare = caseDir.resolve("remotes/managed.git");
        initBare(bare);
        Path minecraft = caseDir.resolve("PCL/.minecraft");
        Path currentGd = minecraft.resolve("versions/1.21.1-NeoForge_21.1.268");
        Path currentSaves = currentGd.resolve("saves");
        FilesCreate(currentSaves);
        saveRepo(currentSaves, "联机", bare.toString(), null);
        savePlainDir(currentSaves, "本地未纳管");
        Path otherSaves = minecraft.resolve("versions/1.21.1-Other/saves");
        FilesCreate(otherSaves);
        saveRepo(otherSaves, "联机-其他版本", bare.toString(), null);
        saveRepo(otherSaves, "公开仓存档", PUBLIC, null);
        FilesCreate(minecraft.resolve("versions/EmptyVersion"));
        // 中文额外根
        Path extraSaves = caseDir.resolve("额外 存档根/中文目录");
        FilesCreate(extraSaves);
        saveRepo(extraSaves, "额外-联机-受管", bare.toString(), null);
        savePlainDir(extraSaves, "额外-无.git");

        RemotePolicy policy = new RemotePolicy(List.of(bare.toString(), PUBLIC), List.of(PUBLIC), false);
        SaveScanner scanner = new SaveScanner(policy);
        Map<String, String> before = snapshot(caseDir);

        ScanRoots.Resolution res = ScanRoots.resolve(currentGd, true, true, List.of(extraSaves.toString()));
        List<String> rootPaths = res.roots().stream().map(r -> r.path().toString()).collect(Collectors.toList());
        log("resolved roots=" + rootPaths + " warnings=" + res.warnings());
        assertEquals(3, res.roots().size(), "应解析出 当前实例 + 其他版本 + 额外根 共 3 个根");
        assertEquals(currentSaves.toAbsolutePath().normalize(), res.roots().get(0).path(), "当前实例根必须排第一");
        assertTrue(res.roots().get(0).currentInstance(), "第一个根应标记 currentInstance");
        assertTrue(rootPaths.contains(otherSaves.toAbsolutePath().normalize().toString()), "应包含其他版本 saves 根");
        assertTrue(rootPaths.contains(extraSaves.toAbsolutePath().normalize().toString()), "应包含额外根");
        assertFalse(rootPaths.stream().anyMatch(p -> p.contains("EmptyVersion")), "没有 saves 的版本目录不应成为根");

        List<SaveEntry> entries = scanner.scanRoots(res.roots().stream().map(ScanRoots.ScanRoot::path).collect(Collectors.toList()));
        Map<String, SaveEntry> byName = new LinkedHashMap<>();
        for (SaveEntry e : entries) {
            byName.put(e.displayName, e);
            log("  pcl entry " + e.displayName + " kind=" + e.kind + " path=" + e.saveDir);
        }
        assertEquals(6, entries.size(), "多版本+额外根合计应有 6 个存档（联机/本地未纳管/联机-其他版本/公开仓存档/额外-联机-受管/额外-无.git）");
        assertEntry(byName.get("联机"), SaveKind.MANAGED, true, true);
        assertEntry(byName.get("本地未纳管"), SaveKind.NO_GIT, false, false);
        assertEntry(byName.get("联机-其他版本"), SaveKind.MANAGED, true, true);
        assertEntry(byName.get("公开仓存档"), SaveKind.PUSH_BLOCKED_PUBLIC_REPO, false, true);
        assertEntry(byName.get("额外-联机-受管"), SaveKind.MANAGED, true, true);
        assertEntry(byName.get("额外-无.git"), SaveKind.NO_GIT, false, false);

        // 关闭多版本扫描：仅当前实例根（无额外根）
        ScanRoots.Resolution onlyCurrent = ScanRoots.resolve(currentGd, true, false, null);
        log("only-current roots=" + onlyCurrent.roots().stream().map(r -> r.path().toString()).collect(Collectors.toList()));
        assertEquals(1, onlyCurrent.roots().size(), "关闭多版本后应只有当前实例根");
        assertEquals(currentSaves.toAbsolutePath().normalize(), onlyCurrent.roots().get(0).path());

        // 先校验前两段（多版本根解析 + scanRoots）的只读性；下面会为 .minecraft 根布局新建 saves 目录，
        // 因此不能再用最初的 before 快照做全量比较（纯测试夹具顺序问题）。
        assertUnchanged("PCL 多版本夹具（含 .git，前两段扫描）", before, snapshot(caseDir));
        log("PCL 多版本扫描只读快照一致(前两段): entries=" + before.size());

        // gameDir 为 .minecraft 根目录（官方启动器布局）：<gameDir>/saves + versions/*/saves
        FilesCreate(minecraft.resolve("saves"));
        Map<String, String> beforeFromMc = snapshot(caseDir);
        ScanRoots.Resolution fromMcRoot = ScanRoots.resolve(minecraft, true, true, List.of());
        List<String> mcRootPaths = fromMcRoot.roots().stream().map(r -> r.path().toString()).collect(Collectors.toList());
        log("from .minecraft roots=" + mcRootPaths);
        assertTrue(mcRootPaths.contains(minecraft.resolve("saves").toAbsolutePath().normalize().toString()));
        // 用 Path.endsWith 判定，避免 Windows 反斜杠与硬编码正斜杠不匹配（纯测试缺陷）
        assertTrue(mcRootPaths.stream().anyMatch(p -> Path.of(p).endsWith(Path.of("1.21.1-Other", "saves"))),
                "从 .minecraft 根解析时应包含其他版本的 saves 根: " + mcRootPaths);

        // 只读：从 .minecraft 根解析也不得写盘（基于新建 saves 之后的快照）
        Map<String, String> after = snapshot(caseDir);
        assertUnchanged("PCL .minecraft 根解析夹具（含 .git）", beforeFromMc, after);
        log("PCL .minecraft 根解析只读快照一致: entries=" + beforeFromMc.size());
    }

    // ------------------------------------------------------------------
    // A-08: 真实只读目录扫描 + 全量快照 before/after
    // ------------------------------------------------------------------

    @Test
    @DisplayName("A-08 真实只读目录：save-copy(现为受管 Structure-1 仓) 与 large-test(remote→demo) 只读扫描 + 快照不变")
    void a08_realReadOnlyDirs() {
        requireRealData();
        RemotePolicy def = RemotePolicy.defaults();
        SaveScanner scanner = new SaveScanner(def);

        // 真实副本现可能已被 seeder 初始化为受管仓（含 2.2GB .git）：只对工作区文件做 SHA 快照（剪枝 .git/），
        // .git 的只读性用关键元数据（HEAD/refs/index/config/packed-refs）轻量指纹校验，避免哈希整个对象库。
        boolean copyHasGit = Files.isDirectory(SAVE_COPY.resolve(".git"));
        Map<String, String> beforeCopy = snapshot(SAVE_COPY, ".git/");
        Map<String, String> beforeCopyGit = copyHasGit ? gitMetaFingerprint(SAVE_COPY) : Map.of();
        Map<String, String> beforeLarge = snapshot(LARGE_TEST);
        log("before snapshot: save-copy worktree entries=" + beforeCopy.size() + " hasGit=" + copyHasGit
                + " gitMeta=" + beforeCopyGit.size() + " large-test entries=" + beforeLarge.size());

        SaveEntry copyEntry = scanner.inspect(SAVE_COPY);
        log("save-copy inspect: kind=" + copyEntry.kind + " hasGit=" + copyEntry.hasGit + " managed=" + copyEntry.managed
                + " origin=" + copyEntry.originUrl + " head=" + copyEntry.headCommit + " reason=" + copyEntry.reason);
        if (copyHasGit) {
            // 当前态（seeder 初始化后）：origin=Structure-1（默认 allowlist 命中）→ MANAGED，可同步
            assertEntry(copyEntry, SaveKind.MANAGED, true, true);
            assertNotNull(copyEntry.originUrl, "save-copy originUrl 应可读（脱敏）");
            assertTrue(RemotePolicy.sameRemote(RemotePolicy.DEFAULT_SAVE_REPO, copyEntry.originUrl),
                    "save-copy origin 应归一为默认受管仓 Structure-1: " + copyEntry.originUrl);
            assertFalse(copyEntry.reason.contains("sup3rsecret") || copyEntry.reason.contains("access_token"),
                    "reason 不得泄漏凭据: " + copyEntry.reason);
        } else {
            // 初始化前旧态：无 .git → NO_GIT，且扫描不得凭空创建 .git
            assertEntry(copyEntry, SaveKind.NO_GIT, false, false);
            assertFalse(Files.exists(SAVE_COPY.resolve(".git")), "只读副本扫描后不得出现 .git");
        }

        List<SaveEntry> parentScan = scanner.scan(SAVE_COPY.getParent());
        log("save-copy parent scan entries=" + parentScan.size() + " -> " + parentScan.stream().map(e -> e.displayName + ":" + e.kind).collect(Collectors.toList()));
        assertFalse(parentScan.isEmpty(), "扫描 save-sync-save-copy 父目录应至少有 1 个存档");

        SaveEntry largeEntry = scanner.inspect(LARGE_TEST);
        log("large-test inspect: kind=" + largeEntry.kind + " hasGit=" + largeEntry.hasGit + " managed=" + largeEntry.managed
                + " origin=" + largeEntry.originUrl + " reason=" + largeEntry.reason);
        assertEntry(largeEntry, SaveKind.REMOTE_NOT_ALLOWED, false, true);
        assertNotNull(largeEntry.originUrl, "large-test originUrl 应可读（脱敏）");
        assertFalse(largeEntry.originUrl.contains("save-sync-mod"), "large-test remote 应指向 demo 而非默认 allowlist: " + largeEntry.originUrl);

        Map<String, String> afterCopy = snapshot(SAVE_COPY, ".git/");
        Map<String, String> afterLarge = snapshot(LARGE_TEST);
        assertUnchanged("只读真实 save-copy 工作区（剪枝 .git，含 SHA-256）", beforeCopy, afterCopy);
        if (copyHasGit) {
            assertUnchanged("只读真实 save-copy .git 关键元数据（HEAD/refs/index/config/packed-refs）",
                    beforeCopyGit, gitMetaFingerprint(SAVE_COPY));
            assertTrue(Files.isDirectory(SAVE_COPY.resolve(".git")), "扫描不得删除 .git");
        }
        assertUnchanged("只读 large-test（全量含 .git 与 SHA-256）", beforeLarge, afterLarge);
        log("真实只读目录快照一致: save-copy worktree=" + afterCopy.size() + " gitMeta=" + beforeCopyGit.size()
                + " large-test=" + afterLarge.size());
    }

    /** 仅对 .git 关键元数据做轻量指纹（HEAD/refs/index/config/packed-refs），避免哈希整个 2.2GB 对象库。 */
    private static Map<String, String> gitMetaFingerprint(Path repo) {
        Map<String, String> m = new TreeMap<>();
        Path g = repo.resolve(".git");
        for (String rel : List.of("HEAD", "packed-refs", "index", "config", "refs/heads/main", "refs/remotes/origin/main")) {
            Path p = g.resolve(rel);
            if (Files.isRegularFile(p)) {
                try {
                    m.put(rel, Files.size(p) + "|" + sha256(p));
                } catch (IOException e) {
                    throw new IllegalStateException("读取 .git 元数据失败: " + p, e);
                }
            } else {
                m.put(rel, "absent");
            }
        }
        return m;
    }

    // ------------------------------------------------------------------
    // A-10: allowPublicRemoteSync 对扫描分类的影响（只读）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("A-10 公开仓扫描分类：默认 PUSH_BLOCKED；显式 allowPublicRemoteSync=true → MANAGED（不触网）")
    void a10_publicSwitchOnScanner() {
        requireTestRoot();
        Path caseDir = freshCase("scan", "public-switch");
        Path saves = caseDir.resolve("saves");
        FilesCreate(saves);
        saveRepo(saves, "公开仓-受管", PUBLIC, null);
        saveRepo(saves, "公开仓-SSH", "git@github.com:Mr-J-D-J/save-sync-mod.git", null);
        saveRepo(saves, "普通其他仓库", "https://github.com/Someone/Other.git", null);
        Map<String, String> before = snapshot(caseDir);

        SaveScanner strict = new SaveScanner(RemotePolicy.defaults());
        Map<String, SaveEntry> strictMap = strict.scan(saves).stream()
                .collect(Collectors.toMap(e -> e.displayName, e -> e, (a, b) -> a, LinkedHashMap::new));
        for (String name : List.of("公开仓-受管", "公开仓-SSH")) {
            assertEquals(SaveKind.PUSH_BLOCKED_PUBLIC_REPO, strictMap.get(name).kind, "默认策略应阻止: " + name);
            assertFalse(strictMap.get(name).managed);
        }
        assertEquals(SaveKind.REMOTE_NOT_ALLOWED, strictMap.get("普通其他仓库").kind);

        RemotePolicy allowPolicy = new RemotePolicy(List.of(PUBLIC), List.of(), true);
        SaveScanner allowed = new SaveScanner(allowPolicy);
        Map<String, SaveEntry> allowedMap = allowed.scan(saves).stream()
                .collect(Collectors.toMap(e -> e.displayName, e -> e, (a, b) -> a, LinkedHashMap::new));
        for (String name : List.of("公开仓-受管", "公开仓-SSH")) {
            log("allowPublic=true scan: " + name + " -> " + allowedMap.get(name).kind + " reason=" + allowedMap.get(name).reason);
            assertEquals(SaveKind.MANAGED, allowedMap.get(name).kind,
                    "显式 allowPublicRemoteSync=true 时公开仓（在 allowlist 中）应被扫描为受管: " + name);
            assertTrue(allowedMap.get(name).managed);
            assertTrue(allowedMap.get(name).pushAllowed);
        }
        assertEquals(SaveKind.REMOTE_NOT_ALLOWED, allowedMap.get("普通其他仓库").kind,
                "开启公开仓开关不应把未列入 allowlist 的其他仓库变为受管");

        assertUnchanged("公开仓开关扫描夹具", before, snapshot(caseDir));
        log("公开仓开关扫描仅做分类；未发起网络请求、未写入任何数据");
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static void FilesCreate(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("创建目录失败: " + dir, e);
        }
    }

    /** 建一个带提交与 origin 的小仓库（origin 可为 null）。 */
    private static Path saveRepo(Path saves, String name, String fetchUrl, String pushUrl) {
        Path dir = saves.resolve(name);
        initRepo(dir, "main");
        writeText(dir.resolve("level.dat"), "level=" + name + "\n");
        commitAll(dir, "seed " + name);
        if (fetchUrl != null) {
            gitOk(dir, "remote", "add", "origin", fetchUrl);
            if (pushUrl != null) {
                gitOk(dir, "remote", "set-url", "--push", "origin", pushUrl);
            }
        }
        return dir;
    }

    /** 建一个无 .git 的普通存档目录。 */
    private static Path savePlainDir(Path saves, String name) {
        Path dir = saves.resolve(name);
        FilesCreate(dir);
        writeText(dir.resolve("level.dat"), "level=" + name + "\n");
        writeText(dir.resolve("本地标记.txt"), "unmanaged " + name + "\n");
        return dir;
    }

    private static void assertEntry(SaveEntry entry, SaveKind kind, boolean managed, boolean hasGit) {
        assertNotNull(entry, "缺少预期扫描条目");
        assertEquals(kind, entry.kind, "分类不符: " + entry.displayName + " reason=" + entry.reason);
        assertEquals(managed, entry.managed, "managed 标志不符: " + entry.displayName);
        assertEquals(hasGit, entry.hasGit, "hasGit 标志不符: " + entry.displayName);
        assertEquals(managed, entry.pushAllowed, "pushAllowed 应与 managed 一致: " + entry.displayName);
    }
}
