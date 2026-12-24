package ha.chi.neo.ui.model;

import java.util.Locale;

/**
 * 纯 JVM 权限审批、守卫原因码与设备工具友好中文标签映射（供 ui/widgets 与 ui/composer 共用，零 Android 依赖）。
 */
public final class PermDisplayLabels {
    private PermDisplayLabels() {}

    public static String deviceToolLabelKey(String tool) {
        if (tool == null || tool.trim().isEmpty()) return "";
        return switch (tool.trim().toLowerCase(Locale.ROOT)) {
            case "screen_read" -> "设备工具：读取当前屏幕";
            case "screen_tap" -> "设备工具：模拟点击屏幕";
            case "screen_swipe" -> "设备工具：滑动屏幕";
            case "screen_type" -> "设备工具：屏幕输入文字";
            case "screen_key" -> "设备工具：系统按键";
            case "screenshot" -> "设备工具：截取当前屏幕";
            case "clipboard_read" -> "设备工具：读取剪贴板";
            case "clipboard_write" -> "设备工具：写入剪贴板";
            case "open" -> "设备工具：打开外部应用";
            case "share_file" -> "设备工具：对外分享文件";
            case "device_status" -> "设备工具：查看设备状态";
            case "app_list" -> "设备工具：查看已安装应用";
            case "notify" -> "设备工具：发送系统通知";
            default -> "";
        };
    }

    public static String translateGuardFromTextKey(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw.trim();
        if (s.toUpperCase(Locale.ROOT).startsWith("CC_GUARD:")) s = s.substring(9).trim();
        String hit = translateGuardCodeKey(s);
        if (!hit.isEmpty()) return hit;
        int colon = s.indexOf(':');
        if (colon > 0) {
            hit = translateGuardCodeKey(s.substring(0, colon));
            if (!hit.isEmpty()) return hit;
            int second = s.indexOf(':', colon + 1);
            if (second > colon) return translateGuardCodeKey(s.substring(0, second));
        }
        return "";
    }

    public static String translateGuardCodeKey(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String lo = raw.trim().toLowerCase(Locale.ROOT);
        if (lo.startsWith("prompt:")) return translatePromptTargetKey(lo.substring(7).trim());
        return switch (lo) {
            case "cross_app_private_data_access", "codex:cross_app" -> "试图访问其他应用的私有目录";
            case "sensitive_private_data_access", "codex:sensitive", "codex:sensitive_path" -> "试图访问敏感凭据或应用私有数据";
            case "git_hook_or_config_mutation" -> "试图修改 Git 钩子或配置文件";
            case "git_dangerous_config_override" -> "试图覆盖高危 Git 配置参数";
            case "dangerous_env_override" -> "试图注入高危环境变量";
            case "hard_deny_destructive_or_priv_esc", "codex:hard_deny" -> "高危破坏性或提权操作";
            case "pipe_to_shell_forbidden", "codex:rce" -> "远程内容直接管道送入 Shell 执行";
            case "outside_workspace", "exec_cwd_outside_workspace", "codex:cwd" -> "工作目录超出当前允许范围";
            case "outside_workspace_exec_cwd", "outside_workspace_path_traversal", "codex:outside_workspace",
                "lexical_escape_outside_workspace", "realpath_escape_outside_workspace" -> "访问或执行工作区外路径";
            case "exec_cwd_sensitive_or_forbidden" -> "工作目录指向敏感或受限路径";
            case "abnormal_short_flag_cluster" -> "异常短参数组合";
            case "path_resolve_failed" -> "路径解析失败";
            case "brace_expansion_truncated", "mcp:brace_truncated", "codex:obfuscation" -> "复杂花括号展开或混淆参数";
            case "mcp:args_truncated" -> "工具参数过长无法完整核验";
            case "env_prefix_assignment" -> "命令前缀改写环境变量";
            case "shell_metachar_or_redirect", "codex:shell_meta" -> "Shell 重定向或控制符";
            case "path_qualified_executable", "codex:path_exec" -> "指定路径可执行文件";
            case "forbidden_auto_wrapper", "codex:wrapper" -> "包装命令调用受限执行器";
            case "network_command", "codex:network" -> "网络访问命令";
            case "rg_preprocessor_exec" -> "rg 预处理器执行命令";
            case "find_exec_or_delete" -> "find 执行或删除操作";
            case "tar_exec_callback" -> "tar 回调执行命令";
            case "sed_inplace_or_exec" -> "sed 原地修改或执行命令";
            case "git_output_write", "codex:write" -> "写入或修改文件";
            case "git_destructive", "codex:destructive" -> "高危破坏性操作";
            case "device:screen" -> "读取或操控手机屏幕";
            case "device:clipboard" -> "读取系统剪贴板";
            case "device:share" -> "对外分享本地文件";
            case "sensitive_target_write_forbidden" -> "试图写入敏感系统或凭据路径";
            case "unparseable_shell_syntax", "codex:unparseable" -> "命令包含复杂或无法解析的 Shell 语法";
            case "codex:human_checkpoint", "human checkpoint" -> "该操作需要人工逐次确认";
            case "codex:policy", "codex:guard", "codex:cc_guard" -> "安全规则人工核验";
            default -> "";
        };
    }

    private static String translatePromptTargetKey(String target) {
        if (target == null || target.isEmpty()) return "敏感命令核验";
        String hit = matchPromptTargetKey(target);
        if (!hit.isEmpty()) return hit;
        int colon = target.indexOf(':');
        if (colon > 0) {
            hit = matchPromptTargetKey(target.substring(0, colon).trim());
            if (!hit.isEmpty()) return hit;
        }
        return "敏感命令核验";
    }

    private static String matchPromptTargetKey(String key) {
        return switch (key) {
            case "app settings" -> "应用核心配置";
            case "network" -> "网络访问命令";
            case "conversation history" -> "对话历史记录";
            case "this safety check" -> "安全守卫规则";
            case "safe mode (turns this check off)" -> "安全模式开关";
            case "gateway control endpoint (changes global state)" -> "网关全局控制接口";
            case "hachineo gateway code", "the gateway's own runtime" -> "网关核心代码或运行库";
            case "conversation integrity seals" -> "会话完整性封签";
            case "trusted project list" -> "受信任项目配置";
            case "project mcp servers", "claude code mcp config", "antigravity cli mcp config" -> "MCP 服务配置";
            case "shell startup files (run in every new terminal)", "command wrappers on path" -> "终端启动脚本或命令包装";
            case "device facts in the system prompt" -> "系统提示词环境配置";
            case "codex binary, install seal and runtime", "codex binary install seal",
                "the claude code program and its signed manifest",
                "the antigravity cli program and its signed manifest" -> "核心引擎程序或签名封签";
            case "claude code settings and hooks", "gemini cli settings", "antigravity cli settings",
                "codex settings, hooks, rules and skills", "hooks and agents", "output style",
                "the record of confirmed claude code config",
                "user-level claude.md (loaded into every session)",
                "user-level antigravity cli config, skills, rules and plugins",
                "user-level skills, commands and plugins (loaded into every session)" -> "模型与扩展安全配置";
            case "claude code started without this check",
                "antigravity cli started with modified settings or permissions",
                "claude code config via cli", "antigravity cli config via cli" -> "敏感命令行配置或权限参数";
            default -> "";
        };
    }
}
