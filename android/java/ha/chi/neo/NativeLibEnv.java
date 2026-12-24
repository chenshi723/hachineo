package ha.chi.neo;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 静态加载器与引擎原生二进制环境变量协作者（保持 Env.java 零膨胀）。
 * 统一构造 libccstaticrun.so 路径、注入 CCAPP_STATIC_RUN 及探测可执行 ELF。
 */
public final class NativeLibEnv {
    public static final String STATIC_RUN_LIB_NAME = "libccstaticrun.so";
    public static final String ENV_STATIC_RUN = "CCAPP_STATIC_RUN";
    public static final String ENV_STATIC_RUN_TARGET = "STATIC_RUN_TARGET_ELF";
    public static final String ENV_CODEX_BIN = "CCAPP_CODEX";

    private NativeLibEnv() {}

    /** 返回 APK nativeLibraryDir 下 libccstaticrun.so 的完整路径；输入为空时返回空串。 */
    public static String staticRunLibPath(String nativeLibDir) {
        if (nativeLibDir == null) return "";
        String dir = nativeLibDir.trim();
        if (dir.isEmpty()) return "";
        return new File(dir, STATIC_RUN_LIB_NAME).getPath();
    }

    /** 检查 nativeLibraryDir 中是否已存在 libccstaticrun.so 文件。 */
    public static boolean hasStaticRunLib(String nativeLibDir) {
        String path = staticRunLibPath(nativeLibDir);
        return !path.isEmpty() && new File(path).isFile();
    }

    /** 将 CCAPP_STATIC_RUN 写入子进程环境表；目录为空或 env 为 null 时不修改并返回 false。 */
    public static boolean applyStaticRunEnv(Map<String, String> env, String nativeLibDir) {
        if (env == null) return false;
        String path = staticRunLibPath(nativeLibDir);
        if (path.isEmpty()) return false;
        env.put(ENV_STATIC_RUN, path);
        return true;
    }

    /** 同时写入 CCAPP_STATIC_RUN 与可选的 CCAPP_CODEX 二进制路径。 */
    public static boolean applyStaticRunEnv(
        Map<String, String> env,
        String nativeLibDir,
        String codexBinaryPath
    ) {
        boolean applied = applyStaticRunEnv(env, nativeLibDir);
        if (env != null && codexBinaryPath != null) {
            String trimmed = codexBinaryPath.trim();
            if (!trimmed.isEmpty()) {
                env.put(ENV_CODEX_BIN, trimmed);
            }
        }
        return applied;
    }

    /** 快速校验文件魔数是否为合法 ELF（0x7F 'E' 'L' 'F'）。 */
    public static boolean isElfBinary(File file) {
        if (file == null || !file.isFile() || file.length() < 4L) return false;
        byte[] head = new byte[4];
        try (FileInputStream in = new FileInputStream(file)) {
            int read = in.read(head);
            return read == 4
                && head[0] == 0x7f
                && head[1] == 'E'
                && head[2] == 'L'
                && head[3] == 'F';
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 校验候选文件是否为可运行的 ELF。
     * 在 targetSdk >= 29 经加载器（W^X）模式下不依赖 canExecute()，仅要求常规文件且 ELF 魔数有效。
     */
    public static boolean isExecutableElf(File file, boolean loaderMode) {
        if (file == null || !file.isFile()) return false;
        if (!loaderMode && !file.canExecute()) return false;
        return isElfBinary(file);
    }

    /** 按候选顺序探测首个可用的 ELF 二进制；全部不可用时返回 null。 */
    public static File probeBinary(List<File> candidates, boolean loaderMode) {
        if (candidates == null || candidates.isEmpty()) return null;
        for (File candidate : candidates) {
            if (isExecutableElf(candidate, loaderMode)) {
                return candidate;
            }
        }
        return null;
    }

    /** 默认以 loaderMode=true 探测 Codex 二进制（优先按唯一提交点 current.path 解析当前代）。 */
    public static File probeCodexBinary(File homeDir, File usrDir) {
        return probeCodexBinary(homeDir, usrDir, true);
    }

    /** 按默认优先级（current.path 指向代 -> home/.codnexture/bin/codex -> home/.local/share/... -> usr/bin/codex）探测 Codex 二进制。 */
    public static File probeCodexBinary(File homeDir, File usrDir, boolean loaderMode) {
        if (homeDir != null) {
            CodexGenerationStore.ResolvedGeneration rg = CodexGenerationStore.resolveGeneration(homeDir);
            if (rg.corruptPointer()) return null;
            if ("generation".equals(rg.source())) {
                return (rg.found() && isExecutableElf(rg.binaryPath(), loaderMode)) ? rg.binaryPath() : null;
            }
        }
        List<File> candidates = new ArrayList<>(4);
        if (homeDir != null) {
            candidates.add(new File(homeDir, ".codnexture/bin/codex"));
            candidates.add(new File(homeDir, ".local/share/codnexture/codex/current/codex"));
            candidates.add(new File(homeDir, ".local/share/hachineo/codex/current/codex"));
        }
        if (usrDir != null) {
            candidates.add(new File(usrDir, "bin/codex"));
        }
        return probeBinary(candidates, loaderMode);
    }

    /** 构造经 libccstaticrun.so Mode A (--ccapp-static-exec <abs_elf> -- codex [args...]) 启动目标静态 ELF 的参数表。 */
    public static List<String> buildStaticRunCommand(
        String nativeLibDir,
        String targetElfPath,
        List<String> extraArgs
    ) {
        String runner = staticRunLibPath(nativeLibDir);
        if (runner.isEmpty()) {
            throw new IllegalArgumentException("nativeLibDir must not be blank");
        }
        String target = targetElfPath == null ? "" : targetElfPath.trim();
        if (target.isEmpty()) {
            throw new IllegalArgumentException("targetElfPath must not be blank");
        }
        List<String> argv = new ArrayList<>(5 + (extraArgs == null ? 0 : extraArgs.size()));
        argv.add(runner);
        argv.add("--ccapp-static-exec");
        argv.add(target);
        argv.add("--");
        argv.add("codex");
        if (extraArgs != null) {
            for (String arg : extraArgs) {
                if (arg != null) argv.add(arg);
            }
        }
        return Collections.unmodifiableList(argv);
    }
}
