package ha.chi.neo;

/**
 * 第二份稳定性报告 l 组（Android 宿主）的纯逻辑回归：
 *   BUG-A01 有界等待时的「连续失联多久才结束重起」；
 *   BUG-A02 划掉后的空闲查询查完，复核前台与启动代次；
 *   BUG-A03 准备中的启动遇到停止 / 停住 / 服务换代就放弃；
 *   BUG-A04 通知总开关 / 渠道重要性决定能不能报「已发通知」；
 *   BUG-A05 网关启动号变了才回收旧轮次文本。
 * 用安卓桩（android.jar）编译运行，不碰安卓运行时；这些判断本身只用基本类型。
 */
public class Stab2LHostTest {
    static int fail = 0;
    static void eq(String what, boolean got, boolean want) {
        boolean ok = got == want;
        if (!ok) fail++;
        System.out.println((ok ? "✓ " : "✗ ") + what + "（得到 " + got + "，期望 " + want + "）");
    }
    static void eql(String what, long got, long want) {
        boolean ok = got == want;
        if (!ok) fail++;
        System.out.println((ok ? "✓ " : "✗ ") + what + "（得到 " + got + "，期望 " + want + "）");
    }

    public static void main(String[] a) {
        // ── BUG-A03：spawnGateway 准备期间与 pb.start 后发布的取消判断 ──
        eq("A03 一切都新鲜：照常启动", GatewayService.spawnCancelled(false, false, 7, 7), false);
        eq("A03 服务停止后：放弃这次启动", GatewayService.spawnCancelled(true, false, 7, 7), true);
        eq("A03 更新工具包停住：放弃这次启动", GatewayService.spawnCancelled(false, true, 7, 7), true);
        eq("A03 服务代次变了：放弃这次启动", GatewayService.spawnCancelled(false, false, 7, 8), true);
        eq("A03 停止且停住同时触发：放弃启动", GatewayService.spawnCancelled(true, true, 7, 7), true);
        eq("A03 pb.start 发布前代次漂移（post-start 须立即 terminate 进程）",
            GatewayService.spawnCancelled(false, false, 7, 9), true);
        eq("A03 pb.start 发布前收到 stop（post-start 须立即 terminate 进程）",
            GatewayService.spawnCancelled(true, false, 7, 8), true);

        // ── BUG-A02：划掉后的空闲查询查完还能不能停，以及并发重拉取消 stopSelfResult ──
        eq("A02 仍在后台、没被重新拉起：可以停", GatewayService.idleQueryStillValid(false, 3, 3), true);
        eq("A02 查询期间回到前台：不能停", GatewayService.idleQueryStillValid(true, 3, 3), false);
        eq("A02 查询期间收到新的启动请求：不能停", GatewayService.idleQueryStillValid(false, 3, 4), false);
        eq("A02 查询期间同时回前台与重拉：不能停", GatewayService.idleQueryStillValid(true, 3, 4), false);
        eq("A02 killGateway 后并发重拉（stopping 仍 true 但 startSeq 递增）：取消 stopSelfResult",
            GatewayService.shouldFinishStop(true, 3, 4), false);
        eq("A02 killGateway 后并发重拉（stopping 已被 onStartCommand 复位）：取消 stopSelfResult",
            GatewayService.shouldFinishStop(false, 3, 3), false);

        // ── BUG-A01：过了启动宽限、又连续失联够久才结束重起；安装宽限清零连续失联起点 ──
        eql("A01 启动宽限 20 秒", GatewayService.PROOF_GRACE_MS, 20_000L);
        eql("A01 连续失联杀进程阈值 15 秒", GatewayService.UNPROVEN_KILL_MS, 15_000L);
        long t0 = 1_000_000L;
        eq("A01 启动宽限内不杀",
            GatewayService.unprovenTooLong(t0 + GatewayService.PROOF_GRACE_MS - 1, t0, t0 + 1000), false);
        eq("A01 刚失联一次不杀",
            GatewayService.unprovenTooLong(t0 + GatewayService.PROOF_GRACE_MS + 1000, t0, t0 + GatewayService.PROOF_GRACE_MS + 1000), false);
        eq("A01 连续失联还不够久不杀",
            GatewayService.unprovenTooLong(t0 + GatewayService.PROOF_GRACE_MS + GatewayService.UNPROVEN_KILL_MS - 1,
                t0, t0 + GatewayService.PROOF_GRACE_MS), false);
        eq("A01 宽限后连续失联够久：结束重起",
            GatewayService.unprovenTooLong(t0 + GatewayService.PROOF_GRACE_MS + GatewayService.UNPROVEN_KILL_MS,
                t0, t0 + GatewayService.PROOF_GRACE_MS), true);
        eq("A01 没有失联记录（身份刚证明过）不杀",
            GatewayService.unprovenTooLong(t0 + 10_000_000, t0, 0), false);

        // ── 独立审查 P2-4 + §1：alive() 连续失联判定与安装宽限清零 unprovenSince ──
        eq("ALIVE 已证明：继续观察",
            GatewayService.aliveDecision(true, t0 + 10_000_000, t0, 0) == GatewayService.ALIVE_KEEP, true);
        eq("ALIVE 宽限内失联：继续观察",
            GatewayService.aliveDecision(false, t0 + GatewayService.PROOF_GRACE_MS - 1, t0, t0 + 1000)
                == GatewayService.ALIVE_KEEP, true);
        long firstUnproven = t0 + GatewayService.PROOF_GRACE_MS + 1000;
        eq("ALIVE 首次失联：记起点",
            GatewayService.aliveDecision(false, firstUnproven, t0, 0) == GatewayService.ALIVE_ARM, true);
        eq("ALIVE 连续失联还不够久：继续观察",
            GatewayService.aliveDecision(false,
                t0 + GatewayService.PROOF_GRACE_MS + GatewayService.UNPROVEN_KILL_MS - 1,
                t0, t0 + GatewayService.PROOF_GRACE_MS) == GatewayService.ALIVE_KEEP, true);
        eq("ALIVE 连续失联够久：结束重起",
            GatewayService.aliveDecision(false,
                t0 + GatewayService.PROOF_GRACE_MS + GatewayService.UNPROVEN_KILL_MS,
                t0, t0 + GatewayService.PROOF_GRACE_MS) == GatewayService.ALIVE_KILL, true);
        // 模拟安装宽限命中后将 unprovenSince 归零：宽限刚结束的第一次失联只能 ALIVE_ARM，不得把宽限前旧账一次清算成 ALIVE_KILL
        long afterGrace = firstUnproven + GatewayService.INSTALL_GRACE_MS + 1000;
        eq("§1 安装宽限清零 unprovenSince=0 后首次失联仅重新计时（ALIVE_ARM），不立即杀",
            GatewayService.aliveDecision(false, afterGrace, t0, 0) == GatewayService.ALIVE_ARM, true);
        eq("§1 宽限结束后新失联未满 15 秒仍保留",
            GatewayService.aliveDecision(false, afterGrace + GatewayService.UNPROVEN_KILL_MS - 1, t0, afterGrace)
                == GatewayService.ALIVE_KEEP, true);
        eq("§1 宽限结束后连续失联满 15 秒才结束重起",
            GatewayService.aliveDecision(false, afterGrace + GatewayService.UNPROVEN_KILL_MS, t0, afterGrace)
                == GatewayService.ALIVE_KILL, true);

        // ── 组件安装报告 §1 & 67ea9ba：安装阶段心跳 120s 宽限、SQUAT_WAIT 与共享向量契约 ──
        eql("§1 INSTALL_GRACE_MS == 120_000L", GatewayService.INSTALL_GRACE_MS, 120_000L);
        eql("67ea9ba SQUAT_WAIT 独立状态常量", GatewayService.SQUAT_WAIT, 3L);
        eq("67ea9ba SQUAT_WAIT 与其他 SQUAT 常量互斥",
            GatewayService.SQUAT_WAIT != GatewayService.SQUAT_NO
                && GatewayService.SQUAT_WAIT != GatewayService.SQUAT_ADOPTED
                && GatewayService.SQUAT_WAIT != GatewayService.SQUAT_HIJACKED, true);
        eq("67ea9ba SQUAT_WAIT 不误清 gwBlocked",
            GatewayService.shouldClearBlockedOnAdopt(GatewayService.SQUAT_WAIT), false);
        eq("安装 switch / move / recover 阶段算安装中", InstallHeartbeat.isInstallingPhase("switch"), true);
        eq("安装 switch / move / recover 阶段算安装中", InstallHeartbeat.isInstallingPhase("move"), true);
        eq("安装 启动恢复也算安装中", InstallHeartbeat.isInstallingPhase("recover"), true);
        eq("安装 downloading / verifying 不算", InstallHeartbeat.isInstallingPhase("downloading"), false);
        eq("安装 verifying 阶段不算", InstallHeartbeat.isInstallingPhase("verifying"), false);
        eq("安装 空阶段不算", InstallHeartbeat.isInstallingPhase(""), false);
        eq("安装 null 阶段不算", InstallHeartbeat.isInstallingPhase(null), false);
        eq("安装 心跳 100 秒前还新鲜", InstallHeartbeat.isFresh(t0 + 100_000, t0, GatewayService.INSTALL_GRACE_MS), true);
        eq("安装 心跳 119.999 秒前仍新鲜", InstallHeartbeat.isFresh(t0 + 119_999, t0, GatewayService.INSTALL_GRACE_MS), true);
        eq("安装 心跳刚过 120 秒不新鲜",
            InstallHeartbeat.isFresh(t0 + GatewayService.INSTALL_GRACE_MS, t0, GatewayService.INSTALL_GRACE_MS), false);
        eq("安装 心跳是未来时间不新鲜", InstallHeartbeat.isFresh(t0, t0 + 1, GatewayService.INSTALL_GRACE_MS), false);
        eq("安装 心跳时间戳为 0 不新鲜", InstallHeartbeat.isFresh(t0, 0, GatewayService.INSTALL_GRACE_MS), false);

        // ── 复核 P2-9：多份心跳取最新，未来时间戳 / 非安装阶段不能盖住新鲜的 ──
        eql("安装 取最新：更晚的新鲜心跳盖过旧的", InstallHeartbeat.pickNewer(t0 + 1000, t0 + 500, t0 + 900, "move"), t0 + 900);
        eql("安装 取最新：旧的不盖新的", InstallHeartbeat.pickNewer(t0 + 1000, t0 + 900, t0 + 500, "move"), t0 + 900);
        eql("安装 未来时间戳不参与（时间被回拨过）", InstallHeartbeat.pickNewer(t0, t0 - 500, t0 + 100, "move"), t0 - 500);
        eql("安装 非安装阶段的心跳不参与取最新", InstallHeartbeat.pickNewer(t0 + 1000, t0 + 500, t0 + 900, "downloading"), t0 + 500);
        // ── 复核 P2-13：备份阶段也算安装中，看门狗分得清「在备份」和「卡在 switch」 ──
        eq("安装 backup 阶段算安装中", InstallHeartbeat.isInstallingPhase("backup"), true);

        // ── 复核 P2-14 & R-97：InstallHeartbeat 解析、4096/4097 边界、跨 boot、多行乱序、损坏行与服务宽限接线 ──
        eq("安装 parseAt 缺 at 字段返回 null", InstallHeartbeat.parseAt("{\"id\":\"x\"}", t0) == null, true);
        eq("安装 parseAt 缺 phase 字段返回 null", InstallHeartbeat.parseAt("{\"at\":" + (t0 - 1) + "}", t0) == null, true);
        eq("安装 parseAt 未来 at 不认", InstallHeartbeat.parseAt("{\"phase\":\"move\",\"at\":" + (t0 + 1) + "}", t0) == null, true);
        eq("安装 parseAt 下载阶段不认", InstallHeartbeat.parseAt("{\"phase\":\"downloading\",\"at\":" + (t0 - 1) + "}", t0) == null, true);
        eq("安装 parseAt 畸形字符串不抛", InstallHeartbeat.parseAt("not-json-{", t0) == null, true);
        eq("安装 parseAt 截断缺闭合花括号拒收（防截断丢失 boot）",
            InstallHeartbeat.parseAt("{\"id\":\"cut\",\"phase\":\"move\",\"at\":" + (t0 - 1) + ",\"boo", t0, "boot-A") == null, true);
        eq("安装 parseAt 非法数字尾随字符拒收",
            InstallHeartbeat.parseAt("{\"phase\":\"move\",\"at\":" + (t0 - 1) + "abc}", t0, "boot-A") == null, true);
        eq("安装 parseAt 正常（无 boot 兼容旧记录）", (long) InstallHeartbeat.parseAt("{\"phase\":\"move\",\"at\":" + (t0 - 1) + "}", t0, "boot-A") == t0 - 1, true);
        // ── 复核 R2-P2-5 / R2-P3-4：解析容空白，跨 boot 变更拒收 ──
        eq("安装 parseAt 冒号后带空白也认", (long) InstallHeartbeat.parseAt("{\"phase\" : \"move\", \"at\" : " + (t0 - 1) + "}", t0) == t0 - 1, true);
        eq("安装 parseAt 换行缩进也认", (long) InstallHeartbeat.parseAt("{\n  \"phase\": \"move\",\n  \"at\": " + (t0 - 1) + "\n}", t0) == t0 - 1, true);
        eq("安装 parseAt 冒号前没空白字段不存在", InstallHeartbeat.parseAt("{\"phasex\":\"move\",\"at\":" + (t0 - 1) + "}", t0) == null, true);
        eq("安装 parseAt 注入 boot 匹配认", (long) InstallHeartbeat.parseAt("{\"phase\":\"move\",\"at\":" + (t0 - 1) + ",\"boot\":\"boot-A\"}", t0, "boot-A") == t0 - 1, true);
        eq("安装 parseAt 跨 boot 变更拒收", InstallHeartbeat.parseAt("{\"phase\":\"move\",\"at\":" + (t0 - 1) + ",\"boot\":\"boot-A\"}", t0, "boot-B") == null, true);
        eq("安装 parseAt boot 对不上不认（跨重启旧文件）", InstallHeartbeat.parseAt("{\"phase\":\"move\",\"at\":" + (t0 - 1) + ",\"boot\":\"wrong-boot\"}", t0) == null, true);
        // ── 复核第三轮 §2：id 恰叫 at/boot/phase 不能误命中字段名 ──
        eq("安装 parseAt id 叫 at 不干扰字段", (long) InstallHeartbeat.parseAt("{\"id\":\"at\",\"phase\":\"move\",\"at\":" + (t0 - 1) + "}", t0) == t0 - 1, true);
        eq("安装 parseAt id 叫 boot 不干扰字段", (long) InstallHeartbeat.parseAt("{\"id\":\"boot\",\"phase\":\"move\",\"at\":" + (t0 - 1) + "}", t0) == t0 - 1, true);
        eq("安装 parseAt id 叫 phase 不干扰字段", (long) InstallHeartbeat.parseAt("{\"id\":\"phase\",\"phase\":\"move\",\"at\":" + (t0 - 1) + "}", t0) == t0 - 1, true);
        // ── R-97：多行乱序取最新有效值、损坏行忽略、禁止跨行拼字段 ──
        String multiLineMix = String.join("\n",
            "corrupt-garbage-line-{",
            "{\"id\":\"a\",\"phase\":\"switch\",\"at\":" + (t0 - 500) + ",\"boot\":\"boot-A\"}",
            "{\"id\":\"future\",\"phase\":\"move\",\"at\":" + (t0 + 2000) + ",\"boot\":\"boot-A\"}",
            "{\"id\":\"stale-boot\",\"phase\":\"move\",\"at\":" + (t0 - 10) + ",\"boot\":\"boot-OLD\"}",
            "{\"id\":\"newest\",\"phase\":\"recover\",\"at\":" + (t0 - 100) + ",\"boot\":\"boot-A\"}",
            "{\"id\":\"older\",\"phase\":\"backup\",\"at\":" + (t0 - 300) + ",\"boot\":\"boot-A\"}",
            "{\"id\":\"truncated\",\"phase\":\"move\",\"at\":" + (t0 - 5) + ",\"boo"
        );
        eq("R-97 多行乱序忽略损坏/未来/跨boot行并取最新有效值",
            Long.valueOf(t0 - 100).equals(InstallHeartbeat.parseAt(multiLineMix, t0, "boot-A")), true);
        String crossLinePoison = "{\"id\":\"a\",\"at\":" + (t0 - 10) + ",\"boot\":\"boot-A\"}\n"
            + "{\"id\":\"b\",\"phase\":\"move\",\"boot\":\"boot-OLD\"}";
        eq("R-97 多行残缺对象绝不跨行串字段",
            InstallHeartbeat.parseAt(crossLinePoison, t0, "boot-A") == null, true);

        String boot = InstallHeartbeat.hostBoot();
        if (!boot.isEmpty()) eq("安装 parseAt 本机 boot 匹配认", (long) InstallHeartbeat.parseAt("{\"phase\":\"move\",\"at\":" + (t0 - 1) + ",\"boot\":\"" + boot + "\"}", t0) == t0 - 1, true);
        try {
            java.io.File tmp = java.nio.file.Files.createTempDirectory("hb").toFile();
            java.io.File runs = new java.io.File(tmp, "components/.runs");
            if (!runs.mkdirs()) throw new RuntimeException("mkdirs");
            java.nio.charset.Charset utf8 = java.nio.charset.StandardCharsets.UTF_8;
            // 精确 4096 字节通过 vs 4097 字节拒绝
            String prefix4k = "{\"id\":\"exact4k\",\"phase\":\"move\",\"at\":" + (t0 + 880) + ",\"boot\":\"boot-A\",\"pad\":\"";
            String suffix4k = "\"}";
            int padLen4096 = InstallHeartbeat.MAX_BYTES - prefix4k.getBytes(utf8).length - suffix4k.getBytes(utf8).length;
            String exact4096 = prefix4k + "x".repeat(padLen4096) + suffix4k;
            eq("R-97 4096 字节精确长度", exact4096.getBytes(utf8).length == 4096, true);
            java.nio.file.Files.write(new java.io.File(runs, "exact4096.installing").toPath(), exact4096.getBytes(utf8));
            String exact4097 = prefix4k.replace(String.valueOf(t0 + 880), String.valueOf(t0 + 990)) + "x".repeat(padLen4096 + 1) + suffix4k;
            eq("R-97 4097 字节精确长度", exact4097.getBytes(utf8).length == 4097, true);
            java.nio.file.Files.write(new java.io.File(runs, "exact4097.installing").toPath(), exact4097.getBytes(utf8));
            eq("R-97 latestBeatAt 接受精确 4096 字节并拒绝精确 4097 字节",
                Long.valueOf(t0 + 880).equals(InstallHeartbeat.latestBeatAt(tmp, t0 + 1000, "boot-A")), true);
            // 跨 boot 后同一文件返回 null
            eq("R-97 latestBeatAt 跨 bootId 变更后拒绝旧文件",
                InstallHeartbeat.latestBeatAt(tmp, t0 + 1000, "boot-B") == null, true);

            // 混合有效/未来/downloading/超大/目录/多行文件
            java.nio.file.Files.write(new java.io.File(runs, "a.installing").toPath(),
                ("{\"id\":\"a\",\"phase\":\"move\",\"moved\":100,\"at\":" + (t0 + 900) + "}").getBytes(utf8));
            java.nio.file.Files.write(new java.io.File(runs, "b.installing").toPath(),
                ("{\"id\":\"b\",\"phase\":\"move\",\"moved\":1,\"at\":" + (t0 + 5000) + "}").getBytes(utf8));   // 未来时间戳
            java.nio.file.Files.write(new java.io.File(runs, "c.installing").toPath(),
                ("{\"id\":\"c\",\"phase\":\"downloading\",\"at\":" + (t0 + 950) + "}").getBytes(utf8));      // 阶段不放行
            StringBuilder big = new StringBuilder("{\"id\":\"d\",\"phase\":\"move\",\"at\":" + t0 + ",\"pad\":\"");
            for (int i = 0; i < 4200; i++) big.append('x');
            java.nio.file.Files.write(new java.io.File(runs, "d.installing").toPath(), big.append("\"}").toString().getBytes(utf8));   // 超 4 KB
            if (!new java.io.File(runs, "e.installing").mkdir()) throw new RuntimeException("mkdir");                                  // 目录
            Long got = InstallHeartbeat.latestBeatAt(tmp, t0 + 1000);
            eq("安装 latestBeatAt 只取新鲜 move 心跳、挡掉未来/下载/超大/目录", Long.valueOf(t0 + 900).equals(got), true);
            // GatewayService 监督器接线验证：新鲜宽限放行、精确 119.999s 放行 / 120.000s 过期拒绝、空目录返回 false
            eq("R-97 GatewayService.installingGrace 新鲜心跳放行", GatewayService.installingGrace(tmp, t0 + 1000), true);
            eq("R-97 GatewayService.installingGrace 全部心跳过期(>=120s)拒绝",
                GatewayService.installingGrace(tmp, t0 + 5000 + GatewayService.INSTALL_GRACE_MS), false);
            java.io.File graceTmp = java.nio.file.Files.createTempDirectory("hb-grace-").toFile();
            try {
                java.io.File graceRuns = new java.io.File(graceTmp, "components/.runs");
                if (!graceRuns.mkdirs()) throw new RuntimeException("mkdirs");
                java.nio.file.Files.write(new java.io.File(graceRuns, "g.installing").toPath(),
                    ("{\"id\":\"g\",\"phase\":\"move\",\"at\":" + t0 + "}").getBytes(utf8));
                eq("R-97 GatewayService.installingGrace 精确 119999ms 仍放行",
                    GatewayService.installingGrace(graceTmp, t0 + GatewayService.INSTALL_GRACE_MS - 1), true);
                eq("R-97 GatewayService.installingGrace 精确 120000ms 过期拒绝",
                    GatewayService.installingGrace(graceTmp, t0 + GatewayService.INSTALL_GRACE_MS), false);
            } finally {
                deleteTree(graceTmp);
            }
            eq("R-97 GatewayService.installingGrace 空目录参数安全返回 false", GatewayService.installingGrace(null, t0 + 1000), false);
            deleteTree(tmp);
        } catch (java.io.IOException e) { throw new RuntimeException(e); }

        // ── R-40 跨语言共享心跳向量契约（gateway/tests/fixtures/install-heartbeat-vectors.json）──
        runSharedHeartbeatVectors(boot);

        // ── 真实网关等待循环与 pending Intent 状态机回归（替代已移除的旧 Web uiPageDecision） ──
        try {
            // 1. 立即 ping 就绪：0 次睡眠，返回 WAIT_READY
            final int[] sleeps = { 0 };
            int rReadyNow = MainActivity.runGatewayWaitLoop(
                true, () -> 1000L, () -> false, () -> true, () -> null,
                () -> null, () -> 0L, () -> 0L, s -> {}, (d, t) -> {}, () -> sleeps[0]++);
            eq("真实等待：首次 ping 成功立即 WAIT_READY 且 0 次睡眠",
                rReadyNow == MainActivity.WAIT_READY && sleeps[0] == 0, true);

            // 2. 轮询第 3 次成功：返回 WAIT_READY
            final long[] clk = { 10_000L };
            final int[] pings = { 0 };
            sleeps[0] = 0;
            int rReadyLater = MainActivity.runGatewayWaitLoop(
                true, () -> clk[0], () -> false, () -> ++pings[0] >= 3, () -> null,
                () -> null, () -> 0L, () -> 0L, s -> {}, (d, t) -> {},
                () -> { sleeps[0]++; clk[0] += 500L; });
            eq("真实等待：第 3 次 ping 成功返回 WAIT_READY（睡眠 2 次）",
                rReadyLater == MainActivity.WAIT_READY && sleeps[0] == 2, true);

            // 3. gwBlocked 优先于 ping 立即退出并返回 WAIT_BLOCKED
            sleeps[0] = 0;
            int rBlocked = MainActivity.runGatewayWaitLoop(
                true, () -> 10_000L, () -> false, () -> true, () -> "端口被占",
                () -> null, () -> 0L, () -> 0L, s -> {}, (d, t) -> {}, () -> sleeps[0]++);
            eq("真实等待：gwBlocked 优先于 ping 立即返回 WAIT_BLOCKED",
                rBlocked == MainActivity.WAIT_BLOCKED && sleeps[0] == 0, true);

            // 4. Activity 销毁立即中断等待并返回 WAIT_DESTROYED
            sleeps[0] = 0;
            final boolean[] dead = { false };
            int rDestroyed = MainActivity.runGatewayWaitLoop(
                true, () -> clk[0], () -> dead[0], () -> false, () -> null,
                () -> null, () -> 0L, () -> 0L, s -> {}, (d, t) -> {},
                () -> { sleeps[0]++; clk[0] += 500L; if (sleeps[0] == 2) dead[0] = true; });
            eq("真实等待：等待中途 Activity 销毁立即返回 WAIT_DESTROYED",
                rDestroyed == MainActivity.WAIT_DESTROYED && sleeps[0] == 2, true);

            // 5. 连续 60 秒未就绪超时返回 WAIT_TIMEOUT
            clk[0] = 100_000L;
            sleeps[0] = 0;
            int rTimeout = MainActivity.runGatewayWaitLoop(
                true, () -> clk[0], () -> false, () -> false, () -> null,
                () -> null, () -> 0L, () -> 0L, s -> {}, (d, t) -> {},
                () -> { sleeps[0]++; clk[0] += 20_000L; });
            eq("真实等待：累计 60s 未就绪返回 WAIT_TIMEOUT",
                rTimeout == MainActivity.WAIT_TIMEOUT && sleeps[0] == 3, true);

            // 6. 联网取回网关运行库阶段不计入 60s 超时，显示提示去重并透传进度；取回结束后恢复计时
            clk[0] = 200_000L;
            sleeps[0] = 0;
            java.util.List<String> says = new java.util.ArrayList<>();
            java.util.List<String> progs = new java.util.ArrayList<>();
            final String[] stepRef = { "下载运行库 1/2" };
            final long[] progRef = { 50L, 100L };
            int rFetchThenReady = MainActivity.runGatewayWaitLoop(
                true, () -> clk[0], () -> false, () -> sleeps[0] >= 5, () -> null,
                () -> stepRef[0], () -> progRef[0], () -> progRef[1],
                says::add, (d, t) -> progs.add(d + "/" + t),
                () -> {
                    sleeps[0]++;
                    clk[0] += 40_000L; // 每次 40s，前 4 次全在取回阶段，累计 160s > 60s 绝不超时
                    if (sleeps[0] == 2) { stepRef[0] = "解压运行库 2/2"; progRef[0] = 100L; }
                    if (sleeps[0] == 4) { stepRef[0] = null; }
                });
            eq("真实等待：联网取回超过 120s 不超时，取回后 ping 成功返回 WAIT_READY",
                rFetchThenReady == MainActivity.WAIT_READY, true);
            eq("真实等待：show=true 仅首条提示一次且步骤名去重",
                says.size() == 3 && "下载运行库 1/2".equals(says.get(1)) && "解压运行库 2/2".equals(says.get(2)), true);
            eq("真实等待：show=true 透传运行库取回进度",
                progs.size() == 4 && "50/100".equals(progs.get(0)) && "100/100".equals(progs.get(3)), true);

            // 7. show=false 时取回运行库仍暂停超时且不输出日志/进度
            clk[0] = 300_000L;
            sleeps[0] = 0;
            says.clear();
            progs.clear();
            stepRef[0] = "下载中";
            int rSilent = MainActivity.runGatewayWaitLoop(
                false, () -> clk[0], () -> false, () -> sleeps[0] >= 3, () -> null,
                () -> stepRef[0], () -> 10L, () -> 100L,
                says::add, (d, t) -> progs.add(d + "/" + t),
                () -> { sleeps[0]++; clk[0] += 50_000L; });
            eq("真实等待：show=false 仍不超时且静默不刷屏",
                rSilent == MainActivity.WAIT_READY && says.isEmpty() && progs.isEmpty(), true);

            // 8. pending 状态机边界：仅权限确认类在 boot 期间立即处理，其余（含冷分享/更新/通知打开）留 pending
            eq("pending 状态机：PRIV_OK/CONSENT/A11Y_OK 立即处理",
                MainActivity.immediateWhileBooting(MainActivity.ACTION_PRIV_OK)
                    && MainActivity.immediateWhileBooting(MainActivity.ACTION_CONSENT)
                    && MainActivity.immediateWhileBooting(MainActivity.ACTION_A11Y_OK), true);
            eq("pending 状态机：ACTION_SEND/SEND_MULTIPLE/OPEN/APPLY_DEVKIT/UPDATE 挂起待壳就绪",
                !MainActivity.immediateWhileBooting(android.content.Intent.ACTION_SEND)
                    && !MainActivity.immediateWhileBooting(android.content.Intent.ACTION_SEND_MULTIPLE)
                    && !MainActivity.immediateWhileBooting(Notify.ACTION_OPEN)
                    && !MainActivity.immediateWhileBooting(MainActivity.ACTION_APPLY_DEVKIT)
                    && !MainActivity.immediateWhileBooting(MainActivity.ACTION_UPDATE)
                    && !MainActivity.immediateWhileBooting(null), true);
        } catch (InterruptedException ie) {
            fail++;
            System.out.println("✗ 真实等待循环单测被意外中断：" + ie);
        }

        // ── BUG-A05：网关启动号变了才回收旧轮次文本；runText 条数与字数上限 + 订阅重置 ──
        eq("A05 同一网关不回收", Notify.gatewayChanged("boot1", "boot1"), false);
        eq("A05 网关换代回收", Notify.gatewayChanged("boot2", "boot1"), true);
        eq("A05 第一次 hello（没有上次启动号）不回收", Notify.gatewayChanged("boot1", ""), false);
        eq("A05 旧网关不带启动号不回收", Notify.gatewayChanged("", "boot1"), false);
        eql("A05 RUN_TEXT_KEEP == 64", Notify.RUN_TEXT_KEEP, 64L);
        eql("A05 RUN_TEXT_CHARS == 200", Notify.RUN_TEXT_CHARS, 200L);
        {
            Notify nt = Notify.createForTest();
            for (int i = 0; i < 70; i++) {
                nt.recordRunTextForTest("run-" + i, "msg-" + i);
            }
            eql("A05 runText 写入 70 条后淘汰最旧 6 条保留 64 条", nt.runTextSizeForTest(), 64L);
            eq("A05 最旧 run-0 已淘汰", nt.runTextValueForTest("run-0") == null, true);
            eq("A05 最旧 run-5 已淘汰", nt.runTextValueForTest("run-5") == null, true);
            eq("A05 run-6 仍在", "msg-6".equals(nt.runTextValueForTest("run-6")), true);
            eq("A05 最新 run-69 仍在", "msg-69".equals(nt.runTextValueForTest("run-69")), true);

            String longText = "  " + "A".repeat(250) + "  ";
            nt.recordRunTextForTest("run-long", longText);
            String clipped = nt.runTextValueForTest("run-long");
            eq("A05 超 200 字文本截断为 200 字且带省略号",
                clipped != null && clipped.length() == Notify.RUN_TEXT_CHARS && clipped.endsWith("…"), true);

            nt.onHelloBootForTest("boot-1");
            eq("A05 首次 hello 不清空 runText", nt.runTextSizeForTest() == 64, true);
            nt.onHelloBootForTest("boot-1");
            eq("A05 同 boot hello 不清空 runText", nt.runTextSizeForTest() == 64, true);
            nt.onHelloBootForTest("boot-2");
            eql("A05 boot 换代触发 gatewayChanged 清空 runText", nt.runTextSizeForTest(), 0L);

            nt.recordRunTextForTest("run-a", "hello");
            nt.onHelloBootForTest("");
            eql("A05 空 boot 不误清 runText", nt.runTextSizeForTest(), 1L);
            nt.onNewSubscriptionForTest();
            eql("A05 新一次订阅清空 runText", nt.runTextSizeForTest(), 0L);
            nt.recordRunTextForTest("run-b", "after-sub");
            nt.onHelloBootForTest("boot-3");
            eql("A05 新订阅重置 lastBoot 后首次 hello 不误清", nt.runTextSizeForTest(), 1L);
        }

        // ── BUG-A04：系统总开关 / 具体渠道关掉时 notify 与 launch 均拒绝，绝不返回 shown="notification" ──
        eq("A04 应用通知总开关关着：不可用",
            DeviceTools.notifyUsable(false, android.app.NotificationManager.IMPORTANCE_DEFAULT), false);
        eq("A04 agent 渠道被关成 IMPORTANCE_NONE：不可用",
            DeviceTools.notifyUsable(true, android.app.NotificationManager.IMPORTANCE_NONE), false);
        eq("A04 总开关与渠道都开着：可用",
            DeviceTools.notifyUsable(true, android.app.NotificationManager.IMPORTANCE_DEFAULT), true);
        eq("A04 低重要度渠道仍会显示：可用",
            DeviceTools.notifyUsable(true, android.app.NotificationManager.IMPORTANCE_LOW), true);
        {
            String nOff = DeviceTools.notifyGuardError(false, android.app.NotificationManager.IMPORTANCE_DEFAULT);
            String lOff = DeviceTools.launchGuardError(false, android.app.NotificationManager.IMPORTANCE_DEFAULT);
            eq("A04 总开关关闭时 notifyGuardError 拒绝", nOff != null && nOff.contains("本应用的通知"), true);
            eq("A04 总开关关闭时 launchGuardError 拒绝", lOff != null && lOff.contains("通知又被关掉了"), true);
            eq("A04 总开关关闭时 launchFallbackShown 绝不返回 notification",
                DeviceTools.launchFallbackShown(false, android.app.NotificationManager.IMPORTANCE_DEFAULT) == null, true);

            String nCh = DeviceTools.notifyGuardError(true, android.app.NotificationManager.IMPORTANCE_NONE);
            String lCh = DeviceTools.launchGuardError(true, android.app.NotificationManager.IMPORTANCE_NONE);
            eq("A04 渠道 IMPORTANCE_NONE 时 notifyGuardError 拒绝并指明渠道",
                nCh != null && nCh.contains("通知类别"), true);
            eq("A04 渠道 IMPORTANCE_NONE 时 launchGuardError 拒绝", lCh != null && !lCh.isEmpty(), true);
            eq("A04 渠道 IMPORTANCE_NONE 时 launchFallbackShown 绝不返回 notification",
                DeviceTools.launchFallbackShown(true, android.app.NotificationManager.IMPORTANCE_NONE) == null, true);

            eq("A04 总开关与渠道均开时 notifyGuardError 返回 null（放行）",
                DeviceTools.notifyGuardError(true, android.app.NotificationManager.IMPORTANCE_DEFAULT) == null, true);
            eq("A04 总开关与渠道均开时 launchGuardError 返回 null（放行）",
                DeviceTools.launchGuardError(true, android.app.NotificationManager.IMPORTANCE_DEFAULT) == null, true);
            eq("A04 总开关与渠道均开时 launchFallbackShown 返回 notification",
                "notification".equals(DeviceTools.launchFallbackShown(true, android.app.NotificationManager.IMPORTANCE_DEFAULT)), true);
            eq("A04 低重要度渠道时 launchFallbackShown 返回 notification",
                "notification".equals(DeviceTools.launchFallbackShown(true, android.app.NotificationManager.IMPORTANCE_LOW)), true);
        }

        // ── known-issues #10：Apk.pickSigner 在 history 为空时依次回退 contents / legacy ──
        byte[] certOld = new byte[]{1, 2}, certCur = new byte[]{3, 4}, certLegacy = new byte[]{5, 6};
        eq("APK 单签有轮换历史：取最后一张",
            java.util.Arrays.equals(Apk.pickSigner(false, new byte[][]{certOld, certCur}, new byte[][]{certOld}, new byte[][]{certLegacy}), certCur), true);
        eq("APK 单签 history 为空（无 v3 lineage）：回退 contents[0]",
            java.util.Arrays.equals(Apk.pickSigner(false, new byte[0][], new byte[][]{certCur}, new byte[][]{certLegacy}), certCur), true);
        eq("APK 单签 history 与 contents 都空：回退 legacy[0]",
            java.util.Arrays.equals(Apk.pickSigner(false, null, null, new byte[][]{certLegacy}), certLegacy), true);
        eq("APK 多签：优先取 contents[0]",
            java.util.Arrays.equals(Apk.pickSigner(true, new byte[][]{certOld}, new byte[][]{certCur}, new byte[][]{certLegacy}), certCur), true);
        eq("APK 全为空返回 null",
            Apk.pickSigner(false, null, null, null) == null, true);

        // ── GatewayService：killGateway 期间若收到新启动请求则放弃停机；前台撤销后复用重拉必须重挂 startForeground ──
        eq("STOP 仍停机且启动代次未变：继续 stopSelf", GatewayService.shouldFinishStop(true, 5, 5), true);
        eq("STOP 期间 onStartCommand 把 stopping 复位：放弃停机", GatewayService.shouldFinishStop(false, 5, 6), false);
        eq("STOP 期间启动代次递增：放弃停机", GatewayService.shouldFinishStop(true, 5, 6), false);
        eq("Wave1 5.2 非停机启动且前台已撤销：必须重挂 startForeground",
            GatewayService.needsForegroundOnStart(false, false), true);
        eq("Wave1 5.2 非停机启动且已在前台：不重复闪通知",
            GatewayService.needsForegroundOnStart(false, true), false);
        eq("Wave1 5.2 停机意图不重挂前台",
            GatewayService.needsForegroundOnStart(true, false), false);
        eq("Wave1 Bug5 SQUAT_ADOPTED 清除 gwBlocked",
            GatewayService.shouldClearBlockedOnAdopt(GatewayService.SQUAT_ADOPTED), true);
        eq("Wave1 Bug5 SQUAT_HIJACKED 不清除 gwBlocked",
            GatewayService.shouldClearBlockedOnAdopt(GatewayService.SQUAT_HIJACKED), false);

        // ── Env.probeLoopback：后台探测 127.0.0.2（不走主线程、显式 NO_PROXY）──
        try {
            eq("Env.probeLoopback(127.0.0.2) 在支持 127.0.0.2 的主机上返回 true", Env.probeLoopback("127.0.0.2", 300), true);
            eq("Env.HOST 未被误降级为 127.0.0.1", "127.0.0.2".equals(Env.HOST), true);
        } catch (java.io.IOException e) {
            eq("Env.HOST 在 127.0.0.2 不可达时回退 127.0.0.1", "127.0.0.1".equals(Env.HOST), true);
        }

        // ── Share.secret：大小写不敏感 FUSE 路径拦截 ──
        eq("Share.secret 拦截大写 FUSE 路径 .SSH/ID_RSA", Share.secret(new java.io.File("/sdcard/.SSH/ID_RSA")), true);
        eq("Share.secret 拦截大写 FUSE 路径 CCAPP-SEED.JSON", Share.secret(new java.io.File("/sdcard/CCAPP-SEED.JSON")), true);
        eq("Share.secret 放行普通文档", Share.secret(new java.io.File("/sdcard/Download/report.pdf")), false);

        // ── Env.invokeOnBoot：onBoot 抛异常（如无 Looper 线程调 CookieManager）不打翻网关证明 ──
        final String[] gotBoot = { null };
        Env.invokeOnBoot(v -> gotBoot[0] = v, "cookie-ok");
        eq("Env.invokeOnBoot 正常透传 cookieVal", "cookie-ok".equals(gotBoot[0]), true);
        boolean survived = true;
        try {
            Env.invokeOnBoot(v -> { throw new IllegalStateException("SetCookie must be called on a thread with a running Looper."); }, "cookie-boom");
        } catch (Throwable t) {
            survived = false;
        }
        eq("Env.invokeOnBoot 吞住回调异常不打翻证明结果", survived, true);

        // ── Priv 跨 Binder 进程等待与存活探测（ShizukuRemoteProcess 不重写带参 waitFor / isAlive）──
        eq("Priv.isBinderNotExited 识别 Binder 反序列化的 IllegalArgumentException",
            Priv.isBinderNotExited(new IllegalArgumentException("process hasn't exited")), true);
        eq("Priv.isBinderNotExited 不误判其他参数异常",
            Priv.isBinderNotExited(new IllegalArgumentException("bad flag")), false);
        try {
            final int[] polls = { 0 };
            java.lang.Process binderProc = new java.lang.Process() {
                @Override public java.io.OutputStream getOutputStream() { return new java.io.ByteArrayOutputStream(); }
                @Override public java.io.InputStream getInputStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
                @Override public java.io.InputStream getErrorStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
                @Override public int waitFor() { return 0; }
                @Override public int exitValue() {
                    if (++polls[0] <= 3) throw new IllegalArgumentException("process hasn't exited");
                    return 0;
                }
                @Override public void destroy() {}
            };
            eq("Priv.processAlive 在 exitValue 抛 Binder hasn't exited 时返回 true", Priv.processAlive(binderProc), true);
            eq("Priv.waitProcess 容忍 Binder hasn't exited 轮询直到进程退出", Priv.waitProcess(binderProc, 1000), true);
            eq("Priv.processAlive 在进程退出后返回 false", Priv.processAlive(binderProc), false);

            java.lang.Process hangProc = new java.lang.Process() {
                @Override public java.io.OutputStream getOutputStream() { return new java.io.ByteArrayOutputStream(); }
                @Override public java.io.InputStream getInputStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
                @Override public java.io.InputStream getErrorStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
                @Override public int waitFor() { return 0; }
                @Override public int exitValue() { throw new IllegalArgumentException("process hasn't exited"); }
                @Override public void destroy() {}
            };
            eq("Priv.waitProcess 到时未退出返回 false 而非误抛异常", Priv.waitProcess(hangProc, 60), false);

            final boolean[] remoteCalled = { false, false };
            java.lang.Process shzLikeProc = new java.lang.Process() {
                public boolean alive() { remoteCalled[0] = true; return true; }
                public boolean waitForTimeout(long t, java.util.concurrent.TimeUnit u) { remoteCalled[1] = true; return t == 500 && u == java.util.concurrent.TimeUnit.MILLISECONDS; }
                @Override public java.io.OutputStream getOutputStream() { return new java.io.ByteArrayOutputStream(); }
                @Override public java.io.InputStream getInputStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
                @Override public java.io.InputStream getErrorStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
                @Override public int waitFor() { return 0; }
                @Override public int exitValue() { throw new AssertionError("不应退化轮询 exitValue"); }
                @Override public void destroy() {}
            };
            eq("Priv.processAlive 优先走 ShizukuRemoteProcess.alive()", Priv.processAlive(shzLikeProc) && remoteCalled[0], true);
            eq("Priv.waitProcess 优先走 ShizukuRemoteProcess.waitForTimeout()", Priv.waitProcess(shzLikeProc, 500) && remoteCalled[1], true);

            java.lang.Process shzIteProc = new java.lang.Process() {
                public boolean alive() { throw new IllegalArgumentException("process hasn't exited"); }
                public boolean waitForTimeout(long t, java.util.concurrent.TimeUnit u) { throw new IllegalArgumentException("process hasn't exited"); }
                @Override public java.io.OutputStream getOutputStream() { return new java.io.ByteArrayOutputStream(); }
                @Override public java.io.InputStream getInputStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
                @Override public java.io.InputStream getErrorStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
                @Override public int waitFor() { return 0; }
                @Override public int exitValue() { throw new IllegalArgumentException("process hasn't exited"); }
                @Override public void destroy() {}
            };
            eq("Priv.processAlive 正确拆包反射 InvocationTargetException(Binder hasn't exited)", Priv.processAlive(shzIteProc), true);
            eq("Priv.waitProcess 反射抛 Binder hasn't exited 时回退轮询不崩", Priv.waitProcess(shzIteProc, 40), false);

            eq("Priv.cleanInstallLog 剥掉 STARTED 与 INSTALL_FAILED 保留真实报错",
                "Failure [INSTALL_FAILED_OLDER_SDK]".equals(Priv.cleanInstallLog("STARTED\nFailure [INSTALL_FAILED_OLDER_SDK]\nINSTALL_FAILED\n")), true);
        } catch (Exception e) {
            System.out.println("FAIL Priv 进程等待单测异常: " + e);
            fail++;
        }

        // ── DeviceTools.isSafeHttpUrl：收口 http/https URL 校验 ──
        eq("DeviceTools.isSafeHttpUrl 放行合法 https", DeviceTools.isSafeHttpUrl("https://example.com/path?q=1"), true);
        eq("DeviceTools.isSafeHttpUrl 放行合法 IPv6+端口", DeviceTools.isSafeHttpUrl("http://[::1]:8080/ok"), true);
        eq("DeviceTools.isSafeHttpUrl 放行大写十六进制 IPv6 [FF02::1]", DeviceTools.isSafeHttpUrl("http://[FF02::1]:8080/ok"), true);
        eq("DeviceTools.isSafeHttpUrl 拒绝伪装 IPv6 括号主机 [evil.com]", DeviceTools.isSafeHttpUrl("http://[evil.com]/"), false);
        eq("DeviceTools.isSafeHttpUrl 拒绝伪装 IPv6 全角主机", DeviceTools.isSafeHttpUrl("http://[Ｇｏｏｇｌｅ]/"), false);
        eq("DeviceTools.isSafeHttpUrl 拒绝 javascript:", DeviceTools.isSafeHttpUrl("javascript:alert(1)"), false);
        eq("DeviceTools.isSafeHttpUrl 拒绝 intent:", DeviceTools.isSafeHttpUrl("intent://scan/#Intent;end"), false);
        eq("DeviceTools.isSafeHttpUrl 拒绝内嵌凭据", DeviceTools.isSafeHttpUrl("https://user:pass@example.com/"), false);
        eq("DeviceTools.isSafeHttpUrl 拒绝非法端口", DeviceTools.isSafeHttpUrl("https://example.com:70000/"), false);
        eq("DeviceTools.isSafeHttpUrl 拒绝 authority 反斜杠混淆", DeviceTools.isSafeHttpUrl("https://evil.com\\@good.com/"), false);

        if (fail > 0) { System.out.println(fail + " 条失败"); System.exit(1); }
        System.out.println("全部通过");
    }

    private static java.nio.file.Path resolveRepoFile(String rel) throws java.io.IOException {
        String root = System.getProperty("repo.root", "").trim();
        if (!root.isEmpty()) {
            java.nio.file.Path p = java.nio.file.Paths.get(root).resolve(rel);
            if (java.nio.file.Files.exists(p)) return p;
        }
        java.nio.file.Path cur = java.nio.file.Paths.get("").toAbsolutePath();
        while (cur != null) {
            java.nio.file.Path p = cur.resolve(rel);
            if (java.nio.file.Files.exists(p)) return p;
            cur = cur.getParent();
        }
        throw new java.io.IOException("Cannot locate repo file: " + rel);
    }

    private static void deleteTree(java.io.File f) {
        if (f == null || !f.exists()) return;
        java.io.File[] kids = f.listFiles();
        if (kids != null) for (java.io.File k : kids) deleteTree(k);
        f.delete();
    }

    private static void runSharedHeartbeatVectors(String hostBoot) {
        try {
            java.nio.file.Path vecPath = resolveRepoFile("gateway/tests/fixtures/install-heartbeat-vectors.json");
            String rawJson = java.nio.file.Files.readString(vecPath, java.nio.charset.StandardCharsets.UTF_8);
            java.util.Map<String, Object> root = ha.chi.neo.ui.model.MiniJson.asObj(ha.chi.neo.ui.model.MiniJson.parse(rawJson));
            java.util.Map<String, Object> schema = ha.chi.neo.ui.model.MiniJson.asObj(root.get("schema"));
            String bootPlaceholder = ha.chi.neo.ui.model.MiniJson.str(schema, "hostBootPlaceholder", "__HOST_BOOT__");
            long graceMs = ha.chi.neo.ui.model.MiniJson.numLong(schema, "installGraceMs", -1L);
            long maxBytes = ha.chi.neo.ui.model.MiniJson.numLong(schema, "maxBytes", -1L);
            eql("共享心跳契约 installGraceMs == GatewayService.INSTALL_GRACE_MS", graceMs, GatewayService.INSTALL_GRACE_MS);
            eql("共享心跳契约 maxBytes == InstallHeartbeat.MAX_BYTES", maxBytes, InstallHeartbeat.MAX_BYTES);

            for (Object o : ha.chi.neo.ui.model.MiniJson.asArr(schema.get("allowedPhases"))) {
                String ph = String.valueOf(o);
                eq("共享心跳契约 allowedPhase=" + ph + " 放行", InstallHeartbeat.isInstallingPhase(ph), true);
            }
            for (Object o : ha.chi.neo.ui.model.MiniJson.asArr(schema.get("rejectedPhases"))) {
                String ph = String.valueOf(o);
                eq("共享心跳契约 rejectedPhase=" + ph + " 拒绝", InstallHeartbeat.isInstallingPhase(ph), false);
            }

            java.util.List<Object> parseVecs = ha.chi.neo.ui.model.MiniJson.asArr(root.get("parseVectors"));
            eq("共享心跳契约 parseVectors 非空", parseVecs.size() >= 20, true);
            String pad4200 = "x".repeat(4200);
            for (Object item : parseVecs) {
                java.util.Map<String, Object> v = ha.chi.neo.ui.model.MiniJson.asObj(item);
                String name = ha.chi.neo.ui.model.MiniJson.str(v, "name", "unnamed");
                long now = ha.chi.neo.ui.model.MiniJson.numLong(v, "now", 0L);
                String payload = ha.chi.neo.ui.model.MiniJson.str(v, "json", "")
                    .replace(bootPlaceholder, hostBoot)
                    .replace("__PAD_4200__", pad4200);
                Long expectedAt = ha.chi.neo.ui.model.MiniJson.exactLong(v, "expectedAt");
                boolean expectedFresh = ha.chi.neo.ui.model.MiniJson.bool(v, "expectedFresh", false);

                Long gotAt = InstallHeartbeat.parseAt(payload, now, hostBoot);
                boolean atMatch = expectedAt == null ? gotAt == null : expectedAt.equals(gotAt);
                eq("共享心跳向量 parseAt[" + name + "]", atMatch, true);
                boolean gotFresh = gotAt != null && InstallHeartbeat.isFresh(now, gotAt, GatewayService.INSTALL_GRACE_MS);
                eq("共享心跳向量 isFresh[" + name + "]", gotFresh, expectedFresh);

                if (v.containsKey("fileExpectedAt")) {
                    Long fileExpectedAt = ha.chi.neo.ui.model.MiniJson.exactLong(v, "fileExpectedAt");
                    java.io.File tmp = java.nio.file.Files.createTempDirectory("hb-vec-").toFile();
                    try {
                        java.io.File runs = new java.io.File(tmp, "components/.runs");
                        if (!runs.mkdirs()) throw new RuntimeException("mkdirs failed");
                        java.nio.file.Files.write(new java.io.File(runs, "v.installing").toPath(),
                            payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        Long gotBeat = InstallHeartbeat.latestBeatAt(tmp, now, hostBoot);
                        boolean fileMatch = fileExpectedAt == null ? gotBeat == null : fileExpectedAt.equals(gotBeat);
                        eq("共享心跳向量 latestBeatAt[" + name + "]", fileMatch, true);
                    } finally {
                        deleteTree(tmp);
                    }
                }
            }

            java.util.List<Object> multiVecs = ha.chi.neo.ui.model.MiniJson.asArr(root.get("multiFileVectors"));
            eq("共享心跳契约 multiFileVectors 非空", multiVecs.size() >= 2, true);
            for (Object item : multiVecs) {
                java.util.Map<String, Object> sc = ha.chi.neo.ui.model.MiniJson.asObj(item);
                String name = ha.chi.neo.ui.model.MiniJson.str(sc, "name", "unnamed");
                long now = ha.chi.neo.ui.model.MiniJson.numLong(sc, "now", 0L);
                Long expectedAt = ha.chi.neo.ui.model.MiniJson.exactLong(sc, "expectedAt");
                java.io.File tmp = java.nio.file.Files.createTempDirectory("hb-multi-").toFile();
                try {
                    java.io.File runs = new java.io.File(tmp, "components/.runs");
                    if (!runs.mkdirs()) throw new RuntimeException("mkdirs failed");
                    for (Object eo : ha.chi.neo.ui.model.MiniJson.asArr(sc.get("entries"))) {
                        java.util.Map<String, Object> e = ha.chi.neo.ui.model.MiniJson.asObj(eo);
                        String fname = ha.chi.neo.ui.model.MiniJson.str(e, "file", "");
                        String type = ha.chi.neo.ui.model.MiniJson.str(e, "type", "file");
                        java.io.File target = new java.io.File(runs, fname);
                        if ("dir".equals(type)) {
                            if (!target.mkdir()) throw new RuntimeException("mkdir failed: " + fname);
                        } else {
                            String content = ha.chi.neo.ui.model.MiniJson.str(e, "json", "")
                                .replace(bootPlaceholder, hostBoot)
                                .replace("__PAD_4200__", pad4200);
                            java.nio.file.Files.write(target.toPath(), content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        }
                    }
                    Long gotBeat = InstallHeartbeat.latestBeatAt(tmp, now, hostBoot);
                    boolean match = expectedAt == null ? gotBeat == null : expectedAt.equals(gotBeat);
                    eq("共享心跳多文件场景 latestBeatAt[" + name + "]", match, true);
                } finally {
                    deleteTree(tmp);
                }
            }
        } catch (Exception e) {
            fail++;
            System.out.println("✗ 共享心跳向量测试异常：" + e);
            e.printStackTrace(System.out);
        }
    }
}
