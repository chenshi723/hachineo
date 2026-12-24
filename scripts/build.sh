#!/bin/sh
# ─────────────────────────────────────────────────────────────────────
#  build.sh —— 构建 HachiNeo 单 APK（ha.chi.neo）：原生小库 → aapt2 → javac --release 17 → d8 → 签名 → 产物验尸
#
#  P4 单包构建参数 + 同仓双引擎变体（ENGINE=agy|codex）：
#    ENGINE=agy|codex     引擎变体（默认 agy -> HachiNeo / ha.chi.neo:9893；codex -> Codnexture / ha.chi.codnexture:9894）
#    TARGET_SDK=36        覆写 targetSdkVersion（默认沿用清单里的 28）
#    VERSION_CODE=<N>     覆写 versionCode（默认沿用清单里的版本号）
#    OUT_APK=<path>       自定义输出 APK 路径（默认 dist/hachineo[-36].apk 或 dist/codnexture[-36].apk）
#
#  在哪都能跑：默认用作者平板上的一套工具；别的机器（含 GitHub Actions，见 .github/workflows/apk.yml）
#  用环境变量换掉 ——
#    CC_ANDROID    编 aarch64 安卓程序的 C 编译器（NDK 里的 aarch64-linux-android26-clang）
#    JAVAC D8 AAPT2 ANDROID_JAR   对应 SDK / JDK 里的工具
#    SIGN=apksigner  用 SDK 的 apksigner 签（再给 APKSIGNER、ZIPALIGN）；默认是仓库里的 scripts/apklib.mjs（node-forge，在 third_party/node-forge）
#  钥匙：KEY 指向 {"key": PEM 私钥, "cert": PEM 证书} 的 JSON，绝不进仓库（CI 里放在仓库 secret）。
#        换钥匙 = 已装的用户必须卸载重装，所以它丢了就再也发不了更新 —— 要另做离线备份。
#        只想自己编个包试试：SIGN=apksigner 再给 KS（keystore 文件，口令 KS_PASS，默认 android），装不上正式版之上，但能单独装。
#        KS 只有 apksigner 那条路认；默认的签名库（scripts/apklib.mjs）只认 KEY。
# ─────────────────────────────────────────────────────────────────────
set -e
FLAVOR=${FLAVOR:-main}
if [ -z "${ENGINE:-}" ] && [ -n "${APP_ENGINE:-}" ]; then ENGINE="$APP_ENGINE"; fi
ENGINE=${ENGINE:-agy}
WITH_DEV_BRIDGE=${WITH_DEV_BRIDGE:-0}
while [ $# -gt 0 ]; do
  case "$1" in
    --flavor=*)
      FLAVOR=${1#--flavor=}
      if [ "$FLAVOR" != "main" ]; then
        echo "✗ P4 已下线双 APK 构建：禁止 --flavor=$FLAVOR（仅支持 ha.chi.neo）" >&2
        exit 1
      fi
      ;;
    --flavor)
      shift
      if [ $# -eq 0 ] || [ "$1" != "main" ]; then
        echo "✗ P4 已下线双 APK 构建：禁止 --flavor ${1:-<empty>}（仅支持 ha.chi.neo）" >&2
        exit 1
      fi
      FLAVOR=$1
      ;;
    --engine=*)
      ENGINE=${1#--engine=}
      ;;
    --engine)
      shift
      [ $# -gt 0 ] || { echo "✗ --engine 需要参数（agy|codex）" >&2; exit 1; }
      ENGINE=$1
      ;;
    --with-dev-bridge|--with-dev-bridge=*)
      echo "✗ P4 已下线 DevBridgeProvider：禁止 $1" >&2
      exit 1
      ;;
    *) echo "✗ 未知参数：$1" >&2; exit 1 ;;
  esac
  shift
done
if [ "$FLAVOR" != "main" ]; then
  echo "✗ P4 已下线双 APK 构建：禁止 FLAVOR=$FLAVOR（仅支持 main）" >&2
  exit 1
fi
if [ "$WITH_DEV_BRIDGE" != "0" ] && [ "$WITH_DEV_BRIDGE" != "false" ]; then
  echo "✗ P4 已下线 DevBridgeProvider：禁止 WITH_DEV_BRIDGE=$WITH_DEV_BRIDGE" >&2
  exit 1
fi
BRIDGE_ONLY="false"
WITH_DEV_BRIDGE_BOOL="false"
case "$ENGINE" in
  agy)
    APP_PKG="ha.chi.neo"
    APP_PORT=9893
    APP_LABEL="HachiNeo"
    APP_ENGINE="agy"
    ;;
  codex)
    APP_PKG="ha.chi.codnexture"
    APP_PORT=9894
    APP_LABEL="Codnexture"
    APP_ENGINE="codex"
    ;;
  *)
    echo "✗ 未知引擎变体：ENGINE=$ENGINE（仅支持 agy | codex）" >&2
    exit 1
    ;;
esac

ROOT=$(cd "$(dirname "$0")/.." && pwd)
SRC=${SRC:-$ROOT/gateway}
F=/data/user/0/li.dsh.claudecli/files
P=$F/toolchain/dshtc/prefix
if [ -d "$P" ]; then
  # 作者的旧开发端（li.dsh.claudecli）：工具链在它的私有目录里
  B=${BLDTOOLS:-$F/bldtools}
  J=$P/lib/jvm/java-17-openjdk/bin
  CC_ANDROID=${CC_ANDROID:-cc4}
  JAVAC=${JAVAC:-"env LD_LIBRARY_PATH=$P/lib $J/javac"}
  D8=${D8:-"env LD_LIBRARY_PATH=$P/lib $J/java -cp $P/share/java/d8.jar com.android.tools.r8.D8"}
  AAPT2=${AAPT2:-"env LD_LIBRARY_PATH=$P/lib $P/bin/aapt2"}
  AJAR=${ANDROID_JAR:-$P/framework/android.jar}
else
  # HachiNeo 终端（作者 11-05 起在开发版里发版）：工具都在 PATH，钥匙与 android.jar 在 ~/.bldtools
  B=${BLDTOOLS:-$HOME/.bldtools}
  # 原生小库优先用旧开发端搬来的 GCC 10（~/.bldtools/cc4），产物和以前逐字节一致；没有才用 clang
  if [ -f "$B/cc4" ]; then CC_ANDROID=${CC_ANDROID:-$B/cc4}; else CC_ANDROID=${CC_ANDROID:-cc}; fi
  # 旧开发端搬来的 JDK 17 与 d8.jar（~/.bldtools/jdk17）：javac 21 编出的 dex 不同，用它才和以前的包逐字节一致
  K=$B/jdk17
  if [ -f "$K/java-17-openjdk/bin/javac" ]; then
    JAVAC=${JAVAC:-"env LD_LIBRARY_PATH=$K/prefixlib $K/java-17-openjdk/bin/javac"}
    D8=${D8:-"env LD_LIBRARY_PATH=$K/prefixlib $K/java-17-openjdk/bin/java -cp $K/d8.jar com.android.tools.r8.D8"}
  else
    JAVAC=${JAVAC:-javac}
    D8=${D8:-d8}
  fi
  AAPT2=${AAPT2:-aapt2}
  AJAR=${ANDROID_JAR:-$B/android.jar}
fi
if [ "$APP_ENGINE" = "codex" ]; then
  KEY=${KEY:-$B/codnexture-dev.json}
else
  KEY=${KEY:-$B/hachineo-release.json}
fi
SIGN=${SIGN:-apklib}
A=$ROOT/android
OUT=$ROOT/dist
if [ -z "$OUT_APK" ]; then
  _apk_base="hachineo"
  [ "${ENGINE:-agy}" = "codex" ] && _apk_base="codnexture"
  if [ "${TARGET_SDK:-28}" = "36" ]; then
    OUT_APK="$OUT/${_apk_base}-36.apk"
  else
    OUT_APK="$OUT/${_apk_base}.apk"
  fi
fi
[ -z "$KS" ] || [ "$SIGN" = apksigner ] || { echo "✗ KS 要配 SIGN=apksigner 用（默认的签名库只认 KEY 钥匙 JSON）"; exit 1; }
[ -n "$KS" ] || [ -f "$KEY" ] || { echo "✗ 找不到签名钥匙 $KEY（不会自动生成：换钥匙会让已装用户无法升级）"; exit 1; }
echo "▸ engine=$APP_ENGINE flavor=$FLAVOR pkg=$APP_PKG bridgeOnly=$BRIDGE_ONLY withDevBridge=$WITH_DEV_BRIDGE_BOOL port=$APP_PORT"

echo "▸ assets"
rm -rf "$A/assets/app"; mkdir -p "$A/assets/app/web" "$A/assets/app/scripts" "$A/assets/app/bin"
cp "$SRC/server.mjs" "$A/assets/app/"
cp "$SRC/boot.mjs" "$A/assets/app/"      # 网关引导：应用从安装包里读出来经 -e 交给 node（安全 5，见 gateway/boot.mjs）
mkdir -p "$A/assets/app/gw"; cp "$SRC/gw/"*.mjs "$SRC/gw/"*.js "$A/assets/app/gw/"     # 网关的各功能模块（含 ui-blocks.js 经典脚本）
mkdir -p "$A/assets/app/guard"; cp "$SRC/guard/"* "$A/assets/app/guard/"       # 敏感操作再确认的钩子（见 gw/claude.mjs guardHooks）
# 仅白名单打入 D 类按需 WebView 引擎、网关运行期高亮/词典与原生帮助/日志数据源（不再重复打入 8.8 MB fonts/、langs.js 与已退役 SPA）
for item in pdfjs office vendor xterm.js xterm.css xterm-addon-fit.js; do
  [ -e "$SRC/web/$item" ] && cp -R "$SRC/web/$item" "$A/assets/app/web/"
done
if [ "$APP_ENGINE" = "codex" ]; then
  [ -d "$SRC/web/help-codex" ] && cp -R "$SRC/web/help-codex" "$A/assets/app/web/help"
  [ -d "$SRC/web/changelog-codex" ] && cp -R "$SRC/web/changelog-codex" "$A/assets/app/web/changelog"
else
  for item in help changelog qq-group.jpg; do
    [ -e "$SRC/web/$item" ] && cp -R "$SRC/web/$item" "$A/assets/app/web/"
  done
fi
rm -f "$A/assets/app/web/vendor/hljs/hljs-worker.js"
cp "$SRC/web/"lang-*.js "$A/assets/app/web/"
rm -rf "$A/assets/native-fonts"
node "$ROOT/scripts/extract-native-fonts.mjs" "$SRC/web/fonts" "$A/assets/native-fonts" || exit 1
[ -f "$A/assets/native-fonts/hei-400.otf" ] && [ -f "$A/assets/native-fonts/song-400.otf" ] && [ -f "$A/assets/native-fonts/ccmono.ttf" ] || { echo "✗ 缺少解码后的原生字体"; exit 1; }
cp "$A/assets/scripts/"* "$A/assets/app/scripts/"
cp "$A/assets/bin/"* "$A/assets/app/bin/"
if [ "$APP_ENGINE" = "agy" ]; then
  # HachiNeo (ENGINE=agy) 严格剥离 Codex / Codnexture 明文源码与安装脚本，绝不随公开包分发
  rm -f "$A/assets/app/gw/"codex-*.mjs \
        "$A/assets/app/gw/engine-codex"*.mjs \
        "$A/assets/app/gw/install-codex"*.mjs \
        "$A/assets/app/bin/codex" \
        "$A/assets/app/scripts/install-codex.mjs" \
        "$A/assets/app/scripts/install-codex.sh"
elif [ "$APP_ENGINE" = "codex" ]; then
  # Codnexture (ENGINE=codex) 对称剥离 AGY 专属网关模块、封签脚本、包装入口与安装器，绝不随 Codex 包分发
  rm -f "$A/assets/app/gw/acp.mjs" \
        "$A/assets/app/gw/"acp-*.mjs \
        "$A/assets/app/gw/"agy-*.mjs \
        "$A/assets/app/gw/openaicompat.mjs" \
        "$A/assets/app/gw/"openaicompat-*.mjs \
        "$A/assets/app/gw/teamwork-guard.mjs" \
        "$A/assets/app/gw/engine-agy-adapter.mjs" \
        "$A/assets/app/gw/claudeseal.mjs" \
        "$A/assets/app/guard/cc-seal.mjs" \
        "$A/assets/app/bin/agy" \
        "$A/assets/app/scripts/install-agy.mjs" \
        "$A/assets/app/scripts/install-agy.sh"
fi
cp "$ROOT/devkit/pgp.mjs" "$A/assets/app/bin/"          # OpenPGP 验签：pkg.mjs 与 devkit 构建共用这一份
cp "$ROOT/devkit/zip-relocate.mjs" "$A/assets/app/bin/" # 等长前缀重定位与 ZIP 重建：pkg.mjs 与 devkit 共用这一份
mkdir -p "$A/assets/app/pre"; cp "$A/assets/pre/"* "$A/assets/app/pre/"     # pkg / apt：PATH 最前，压过工具包里的旧替身
cp "$A/assets/TOOLS.md" "$A/assets/app/"     # 给 claude 的工具说明（网关读进系统提示）
# 按需运行时工具索引（双引擎共用）与 HachiNeo 按需运行时 Skill（仅 AGY 随包，Codnexture 不装 AGY 插件）
mkdir -p "$A/assets/app/runtime"
[ -f "$A/assets/runtime/tool-intents.json" ] && cp "$A/assets/runtime/tool-intents.json" "$A/assets/app/runtime/"
if [ "$APP_ENGINE" != "codex" ] && [ -d "$A/assets/runtime/hachineo-runtime" ]; then
  cp -R "$A/assets/runtime/hachineo-runtime" "$A/assets/app/runtime/"
fi
if [ -d "$A/assets/runtime/peer-bridge" ]; then
  cp -R "$A/assets/runtime/peer-bridge" "$A/assets/app/runtime/"
fi
# 随包的第三方许可：Shizuku-API（MIT）与 AndroidX 最小闭包（Apache-2.0）编进了 classes.dex
mkdir -p "$A/assets/app/licenses"
cp "$ROOT/NOTICE" "$ROOT/LICENSE" "$ROOT/LICENSE-APACHE-2.0" "$A/assets/app/licenses/"
cp "$ROOT/third_party/shizuku/LICENSE" "$A/assets/app/licenses/Shizuku-API-LICENSE"
cp "$ROOT/third_party/androidx/LICENSE" "$A/assets/app/licenses/AndroidX-LICENSE"
# glibc 的 ld.so 以 libldlinux.so 进了 lib/：LGPL 要求随包带上许可原文和取源码的途径
cp "$ROOT/third_party/glibc/COPYING.LIB" "$A/assets/app/licenses/glibc-COPYING.LIB"; cp "$ROOT/third_party/glibc/README.md" "$A/assets/app/licenses/glibc-README.md"
# 7-Zip 以 libcc7zz.so 进了 lib/：LGPL 与 unRAR 许可原文、取源码的途径随包带上
for f in License.txt copying.txt unRarLicense.txt README.md; do cp "$ROOT/third_party/7zip/$f" "$A/assets/app/licenses/7zip-$f"; done
# Codnexture (ENGINE=codex) 随包带上 OpenAI Codex (Apache-2.0) 许可、NOTICE、§4(b) 变更声明与第三方 Crate 清单（严格 fail-closed）
if [ "$APP_ENGINE" = "codex" ]; then
  [ -d "$ROOT/third_party/codex" ] || { echo "✗ 缺少 third_party/codex 目录，无法打包 Codnexture 必需的 Apache-2.0 许可声明"; exit 1; }
  for f in LICENSE NOTICE MODIFICATIONS.txt THIRD_PARTY_LICENSES.txt; do
    [ -s "$ROOT/third_party/codex/$f" ] || { echo "✗ 缺少或为空的 third_party/codex/$f（Codnexture 合规必需文件）"; exit 1; }
    cp "$ROOT/third_party/codex/$f" "$A/assets/app/licenses/codex-$f"
  done
fi
# 工具包下载地址（Release 目录，按序尝试）。测试时可用 DEVKIT_BASES="http://… https://…" 覆盖
if [ -n "$DEVKIT_BASES" ]; then echo "$DEVKIT_BASES" | tr " " "\n" > "$A/assets/devkit-sources.txt"
else cp "$ROOT/devkit-sources.txt" "$A/assets/devkit-sources.txt"; fi
[ -s "$A/assets/devkit-sources.txt" ] || { echo "✗ devkit-sources.txt 为空（/sdcard 的 FUSE 有时报过时的大小 0，cp 会拷出空文件：rm 后重写源文件）"; exit 1; }
echo "  工具包来源：$(tr "\n" " " < "$A/assets/devkit-sources.txt")"
# 绑定那一版的清单（首装从镜像下、认本地文件时以它为准）。必须和 devkit-sources.txt 的第一个地址是同一版
DK_BASE=$(head -1 "$A/assets/devkit-sources.txt")
if [ -n "$DEVKIT_BASES" ]; then node "$ROOT/scripts/pin-devkit.mjs" "$DK_BASE" "$A/assets/devkit-pin.json" || exit 1
else cp "$ROOT/devkit-pin.json" "$A/assets/devkit-pin.json"; fi
node -e 'const p=JSON.parse(require("fs").readFileSync(process.argv[1],"utf8"));if(p.base!==process.argv[2]){console.error("✗ devkit-pin.json 是 "+p.base+"，devkit-sources.txt 是 "+process.argv[2]+"：跑 node scripts/pin-devkit.mjs 重新生成");process.exit(1)}' "$A/assets/devkit-pin.json" "$DK_BASE" || exit 1
# 原生小库与小程序一律进 APK 的原生库目录（lib/arm64-v8a，名字得是 lib*.so）：安装时系统解到 /data/app/…/lib/arm64，
# 应用自己的 uid 也改不了，起网关、起 claude 时直接从那里加载，没有「核过之后被换」的窗口（安全 4 第 1 层）。路径由 Env.java 经环境变量交出去
NL="$A/nativelib"; rm -rf "$NL"; mkdir -p "$NL" "$A/assets/app/lib"     # build/ 下面会被清空，先放这里、打包前拷过去
# seccomp 拦截 → ENOSYS（不依赖 libc，见源码注释）。Android 14 上没有它 claude 起不来
$CC_ANDROID -O2 -shared -fPIC -nostdlib -fno-stack-protector -Wl,-z,noexecstack -Wl,--hash-style=both \
  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
  -o "$NL/libccenosys.so" "$A/native/seccomp-enosys.c"
# 同一条思路的「从进程外面」版本：静态二进制挂不上 --preload，只好用 ptrace 做同一件事。
# 这个是**可执行文件**不是库，所以不用 -nostdlib（它自己就是被启动的那个进程，可以正常链 libc）。
# 入口包装在 assets/bin/enosys-run
$CC_ANDROID -O2 -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
  -o "$NL/libccenosysrun.so" "$A/native/seccomp-enosys-run.c"
# 应用内终端的伪终端（node 没有 pty）：stdin/stdout 与 pty 对转，fd 3 收窗口大小
$CC_ANDROID -O2 -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
  -o "$NL/libccptyhost.so" "$A/native/ptyhost.c"
# 「经加载器」执行方式（targetSdk 36 只能这样）：glibc 程序拉子进程时的 exec 改写垫片，和 seccomp-enosys.so 一起 --preload 给 claude；
# execpath.cjs 给经 linker64 起的 node 纠正 process.execPath（NODE_OPTIONS --require）
$CC_ANDROID -O2 -shared -fPIC -nostdlib -fno-stack-protector -Wl,-z,noexecstack -Wl,--hash-style=both \
  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
  -o "$NL/libccexecshim.so" "$A/native/exec-shim.c"
# 同一份源码的 bionic 版：排在 termux-exec 前面，把 bionic 进程里 exec glibc 程序 / glibc ld.so 改走 APK 里的 ld.so
$CC_ANDROID -DBIONIC -O2 -shared -fPIC -fno-stack-protector -Wl,-z,noexecstack -Wl,--hash-style=both \
  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
  -o "$NL/libccexecshimb.so" "$A/native/exec-shim.c" -ldl
# 「经加载器」下给 Go 等直发裸 SYS_execve（绕过 LD_PRELOAD）的程序（如 agy）提供的可执行跳板（见 loader-run.c）
$CC_ANDROID -O2 -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
  -o "$NL/libccrun.so" "$A/native/loader-run.c"
# 不可转储：网关（LD_PRELOAD）和发行版的 claude（--preload）挂它，认 CCAPP_NODUMP=1。不依赖 libc，bionic / glibc 两边都能载
$CC_ANDROID -O2 -shared -fPIC -nostdlib -fno-stack-protector -Wl,-z,noexecstack -Wl,--hash-style=both \
  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
  -o "$NL/libccnodump.so" "$A/native/nodump.c"
# 静态 ET_EXEC（如 16KB codex）在 targetSdk 36 W^X 下的零重定位 -nostdlib -static-pie 加载器（绝不对它跑 patchelf）
$CC_ANDROID -Os -ffreestanding -fno-builtin -fno-stack-protector -fno-jump-tables \
  -fno-asynchronous-unwind-tables -fno-unwind-tables -fPIE -mbranch-protection=standard \
  -nostdlib -static-pie -Wl,-e,_start -Wl,--no-dynamic-linker -Wl,--build-id=none \
  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 -Wl,-z,noexecstack -Wl,-z,relro,-z,now \
  -o "$NL/libccstaticrun.so" "$A/native/static-run.c"
# Termux 的 clang（没有 ~/.bldtools/cc4 时的回落）会给每个产物写死构建机的 RUNPATH（…/cc.codrdev/files/usr/lib）：
# 装到别人手机上指向不存在、或别的应用的目录。去掉它；cc4 和 NDK 编的本来就没有。
# 严格 Fail-Closed（P1-06）：缺 patchelf 时用 readelf/llvm-readelf 核查 ELF 动态段，只要存在 RPATH/RUNPATH 或两者都缺失就中止构建；
# 对 libccstaticrun.so 跳过 patchelf，改走严格 readelf 零重定位 / 无 PT_INTERP / 无 DT_NEEDED / 无 RWE / 16KB 门禁
PATCHELF=$(command -v patchelf 2>/dev/null || true)
READELF=$(command -v readelf 2>/dev/null || command -v llvm-readelf 2>/dev/null || true)
for f in "$NL"/libcc*.so; do
  _bn=${f##*/}
  if [ "$_bn" = "libccstaticrun.so" ]; then
    [ -n "$READELF" ] || { echo "✗ 缺少 readelf/llvm-readelf，无法核验 $_bn 零重定位与 16KB 对齐"; exit 1; }
    "$READELF" -rW "$f" | grep -q "There are no relocations" || { echo "✗ $_bn 存在动态重定位（必须严格零重定位）"; exit 1; }
    if "$READELF" -lW "$f" | grep -q "INTERP"; then echo "✗ $_bn 禁止包含 PT_INTERP"; exit 1; fi
    if "$READELF" -lW "$f" | grep -q "RWE"; then echo "✗ $_bn 禁止包含 RWE 段"; exit 1; fi
    if "$READELF" -d "$f" 2>/dev/null | grep -q "(NEEDED)"; then echo "✗ $_bn 禁止包含 DT_NEEDED"; exit 1; fi
    continue
  fi
  if [ -n "$PATCHELF" ]; then
    RP=$("$PATCHELF" --print-rpath "$f") || { echo "✗ patchelf 读不了 $_bn 的 RUNPATH"; exit 1; }
    [ -n "$RP" ] || continue
    "$PATCHELF" --remove-rpath "$f" && [ -z "$("$PATCHELF" --print-rpath "$f")" ] || { echo "✗ 去不掉 $_bn 的 RUNPATH（要 patchelf：C/C++ 构建模块）"; exit 1; }
  elif [ -n "$READELF" ]; then
    DYN=$("$READELF" -d "$f") || { echo "✗ $READELF 读不了 $_bn 的动态段"; exit 1; }
    case "$DYN" in
      *"(RPATH)"*|*"(RUNPATH)"*)
        echo "✗ $_bn 带硬编码 RUNPATH/RPATH，但缺 patchelf 无法剥离（请装 patchelf：C/C++ 构建模块）"
        exit 1
        ;;
    esac
  else
    echo "✗ 缺少 patchelf 且缺少 readelf/llvm-readelf，无法确认 $_bn 是否带硬编码 RUNPATH/RPATH"
    exit 1
  fi
done
cp "$A/native/execpath.cjs" "$A/assets/app/lib/"
# 校验全部自编 libcc*.so 的 PT_LOAD 均满足 16KB 页对齐且偏移/虚址 mod 16384 同余
if [ -n "$READELF" ]; then
  node -e '
  const { execFileSync } = require("child_process"), fs = require("fs"), path = require("path");
  const [readelf, dir] = process.argv.slice(1);
  for (const name of fs.readdirSync(dir).filter((n) => /^libcc.*\.so$/.test(n)).sort()) {
    const out = execFileSync(readelf, ["-lW", path.join(dir, name)], { encoding: "utf8" });
    let loads = 0;
    for (const line of out.split("\n")) {
      const p = line.trim().split(/\s+/);
      if (p[0] !== "LOAD") continue;
      const off = BigInt(p[1]), va = BigInt(p[2]), align = BigInt(p[p.length - 1]);
      if (align < 16384n) throw new Error(`${name} PT_LOAD align ${align} < 16384`);
      if ((va % 16384n) !== (off % 16384n)) throw new Error(`${name} PT_LOAD vaddr/offset not congruent mod 16384`);
      loads++;
    }
    if (loads < 1) throw new Error(`${name} has no PT_LOAD`);
  }
  ' "$READELF" "$NL" || exit 1
fi
# 7-Zip（压缩包浏览、解压、压缩）：成品存在仓库里，由 scripts/build-7zz.sh 从上游源码编出；核过哈希再进 APK
( cd "$A/prebuilt" && [ "$(sha256sum libcc7zz.so | cut -c1-64)" = "$(cat libcc7zz.so.sha256)" ] ) || { echo "✗ android/prebuilt/libcc7zz.so 和记下的哈希对不上：重跑 sh scripts/build-7zz.sh"; exit 1; }
cp "$A/prebuilt/libcc7zz.so" "$NL/"
TAG=$( (
  LC_ALL=C; export LC_ALL
  {
    printf '%s\0' \
      "$A/assets/app/server.mjs"* "$A/assets/app/gw/"* \
      "$A/assets/app/guard/"* "$A/assets/app/TOOLS.md"
    [ -f "$A/assets/app/boot.mjs" ] && printf '%s\0' "$A/assets/app/boot.mjs"
    find "$A/assets/app/web" -type f -print0 | LC_ALL=C sort -z
    [ -d "$A/assets/app/runtime" ] && find "$A/assets/app/runtime" -type f -print0 | LC_ALL=C sort -z
    [ -d "$A/assets/app/licenses" ] && find "$A/assets/app/licenses" -type f -print0 | LC_ALL=C sort -z
    printf '%s\0' \
      "$A/assets/app/scripts/"* "$A/assets/app/bin/"* "$A/assets/app/pre/"* \
      "$A/assets/app/lib/"* "$NL/"libcc*.so
  } | xargs -0 sha256sum | sha256sum | cut -c1-12
) )
echo "$TAG" > "$A/assets/app/TAG"
echo "  tag $TAG"
# 逐文件清单（sha256 + 相对路径）：启动时应用按它核对 files/app，被改过、多出来的就从安装包还原（防项目钩子 / MCP 之类偷偷改网关）
node -e 'const fs=require("fs"),p=require("path"),c=require("crypto"),R=process.argv[1],o=[];const w=(d)=>{for(const e of fs.readdirSync(p.join(R,d),{withFileTypes:true})){const r=d?d+"/"+e.name:e.name;if(e.name.startsWith("."))continue;if(e.isDirectory())w(r);else if(r!=="FILES")o.push(c.createHash("sha256").update(fs.readFileSync(p.join(R,r))).digest("hex")+" "+r)}};w("");o.sort((a,b)=>a.slice(65)<b.slice(65)?-1:1);fs.writeFileSync(p.join(R,"FILES"),o.join("\n")+"\n")' "$A/assets/app" || exit 1
if [ "$APP_ENGINE" = "agy" ]; then
  _codex_leak=$(find "$A/assets/app" -maxdepth 3 \( -name 'codex-*' -o -name 'engine-codex*' -o -name 'install-codex*' -o -name 'codex' -o -name '*betagate*' -o -name '*beta-gate*' \) 2>/dev/null || true)
  [ -z "$_codex_leak" ] || { echo "✗ 安全红线：ENGINE=agy 包内残余 Codex/BetaGate 文件：$_codex_leak" >&2; exit 1; }
elif [ "$APP_ENGINE" = "codex" ]; then
  _agy_leak=$(find "$A/assets/app" -maxdepth 3 \( -name 'acp.mjs*' -o -name 'acp-*.mjs*' -o -name 'agy-*.mjs*' -o -name 'openaicompat.mjs*' -o -name 'openaicompat-*.mjs*' -o -name 'teamwork-guard.mjs*' -o -name 'engine-agy-adapter*' -o -name 'claudeseal*' -o -name 'cc-seal*' -o -name 'agy' -o -name 'install-agy*' -o -name 'hachineo-runtime' \) 2>/dev/null || true)
  [ -z "$_agy_leak" ] || { echo "✗ 安全红线：ENGINE=codex 包内残余 AGY 文件：$_agy_leak" >&2; exit 1; }
fi
echo "  清单 $(wc -l < "$A/assets/app/FILES") 个文件"

# GitHub Release 资产下载：带 GH_TOKEN/GITHUB_TOKEN 且存在 gh 时优先鉴权拉取，失败回落加固 curl（一律先落 .part）
download_release_part() {
  _url="$1"
  _part="$2"
  rm -f "$_part"
  if command -v gh >/dev/null 2>&1 && { [ -n "${GH_TOKEN:-}" ] || [ -n "${GITHUB_TOKEN:-}" ]; }; then
    case "$_url" in
      https://github.com/*/*/releases/download/*/*)
        _rest=${_url#https://github.com/}
        _owner=${_rest%%/*}; _rest=${_rest#*/}
        _repo=${_rest%%/*}; _rest=${_rest#*/}
        case "$_rest" in
          releases/download/*/*)
            _rest=${_rest#releases/download/}
            _tag=${_rest%%/*}
            _file=${_rest#*/}
            case "$_file" in
              ''|*/*|*[\*\?\[]*) ;;
              *)
                if [ -n "$_owner" ] && [ -n "$_repo" ] && [ -n "$_tag" ] && \
                   gh release download "$_tag" -R "$_owner/$_repo" -p "$_file" -O "$_part" --clobber && [ -s "$_part" ]; then
                  return 0
                fi
                rm -f "$_part"
                echo "  gh release download 失败，回落 curl…" >&2
                ;;
            esac
            ;;
        esac
        ;;
    esac
  fi
  curl -fsSL --retry 5 --retry-all-errors --retry-delay 3 --connect-timeout 20 --max-time 600 -o "$_part" "$_url"
}

verify_lock_sha256() {
  node -e 'const fs=require("fs"),c=require("crypto");const p=JSON.parse(fs.readFileSync(process.argv[1],"utf8"));
if(!p.lock||!/^[0-9a-f]{64}$/.test(p.lock.sha256||"")){console.error("✗ devkit-pin.json 里没有 lock 的 sha256：跑 node scripts/pin-devkit.mjs 重新生成");process.exit(1)}
const h=c.createHash("sha256").update(fs.readFileSync(process.argv[2])).digest("hex");
if(h!==p.lock.sha256){fs.rmSync(process.argv[2],{force:true});console.error("✗ devkit.lock.json 的 sha256 是 "+h+"，钉的是 "+p.lock.sha256+"（已删缓存）");process.exit(1)}' "$1" "$2"
}

# 准备 build 目录与原生库/ld.so
rm -rf "$A/build"
mkdir -p "$A/build/classes" "$A/build/gen/ha/chi/neo" "$A/build/res-compiled" "$A/build/lib/arm64-v8a"
PIN_BASE=$(node -p 'require(process.argv[1]).base' "$A/assets/devkit-pin.json")
PIN_TARGET=$(node -p 'require(process.argv[1]).target' "$A/assets/devkit-pin.json")
GWPIN_TARGET="$APP_PKG"
if [ "${#APP_PKG}" -ne "${#PIN_TARGET}" ]; then
  GWPIN_TARGET="$PIN_TARGET"
fi
cp "$NL/"libcc*.so "$A/build/lib/arm64-v8a/"
# 先产出 assets/gwpin.json（仅收网关自身执行链与 ld.so 钉子，优先复用仓库 vendored，按 devkit-pin.json 密码学校验，见 devkit.mjs gwpin、GwRuntime.java）。
node "$ROOT/devkit/devkit.mjs" gwpin --pin "$A/assets/devkit-pin.json" --target "$GWPIN_TARGET" --vendored "$A/prebuilt" --out "$A/assets/gwpin.json" || exit 1
# 优先走 --gwpin 离线产出 libldlinux.so（核对 vendored ld.so 与 gwpin.json 钉死的 sha256，不碰网络）；
# 仅当离线未命中（如 devkit-pin.json 已升版）才回落拉取 devkit.lock.json 并按 p.lock.sha256 严格核验后产出
if ! node "$ROOT/devkit/devkit.mjs" ldso --gwpin "$A/assets/gwpin.json" --target "$GWPIN_TARGET" --vendored "$A/prebuilt/glibc" --out "$A/build/lib/arm64-v8a/libldlinux.so"; then
  echo "  离线 ld.so 未命中，回落拉取 devkit.lock.json 校验…"
  LOCK="$ROOT/devkit/cache/lock-$(node -p 'require(process.argv[1]).tag' "$A/assets/devkit-pin.json").json"
  LOCK_FILE=$(node -p '(require(process.argv[1]).lock && require(process.argv[1]).lock.file) || "devkit.lock.json"' "$A/assets/devkit-pin.json")
  mkdir -p "$ROOT/devkit/cache"
  if [ -s "$LOCK" ]; then
    verify_lock_sha256 "$A/assets/devkit-pin.json" "$LOCK" || exit 1
  else
    LOCK_PART="${LOCK}.part"
    download_release_part "${PIN_BASE}${LOCK_FILE}" "$LOCK_PART" || exit 1
    # 锁文件只靠 TLS 不够（审计 M-2c）：先核对 .part 的 sha256 再原子 mv 到缓存，对不上就删掉停下
    verify_lock_sha256 "$A/assets/devkit-pin.json" "$LOCK_PART" || exit 1
    mv "$LOCK_PART" "$LOCK"
  fi
  node "$ROOT/devkit/devkit.mjs" ldso --lock "$LOCK" --gwpin "$A/assets/gwpin.json" --target "$GWPIN_TARGET" --release "$PIN_BASE" --vendored "$A/prebuilt/glibc" --out "$A/build/lib/arm64-v8a/libldlinux.so" || exit 1
fi

# 生成 AppConfig.java 与模板化 AndroidManifest.xml
cat > "$A/build/gen/ha/chi/neo/AppConfig.java" <<EOF
package ha.chi.neo;

public final class AppConfig {
    private AppConfig() {}
    public static final String APP_PKG = "$APP_PKG";
    public static final String MAIN_PKG = "ha.chi.neo";
    public static final int PORT = $APP_PORT;
    public static final boolean BRIDGE_ONLY = $BRIDGE_ONLY;
    public static final boolean WITH_DEV_BRIDGE = $WITH_DEV_BRIDGE_BOOL;
    public static final String APP_LABEL = "$APP_LABEL";
    public static final String APP_ENGINE = "$APP_ENGINE";
}
EOF

MANIFEST="$A/build/AndroidManifest.xml"
node -e '
const fs = require("fs");
const [srcPath, outPath, targetSdk, verCode, appPkg, appLabel] = process.argv.slice(1);
let xml = fs.readFileSync(srcPath, "utf8");
if (targetSdk) {
  if (!/android:targetSdkVersion="[0-9]+"/.test(xml)) throw new Error("清单里改不动 targetSdkVersion");
  xml = xml.replace(/android:targetSdkVersion="[0-9]+"/, `android:targetSdkVersion="${targetSdk}"`);
}
if (verCode) {
  if (!/android:versionCode="[0-9]+"/.test(xml)) throw new Error("清单里改不动 versionCode");
  xml = xml.replace(/android:versionCode="[0-9]+"/, `android:versionCode="${verCode}"`);
}
if (appLabel && appLabel !== "HachiNeo") {
  xml = xml.replace(/android:label="HachiNeo"/g, `android:label="${appLabel}"`);
}
if (appPkg && appPkg !== "ha.chi.neo") {
  xml = xml.replace(/android:authorities="ha\.chi\.neo\.([A-Za-z0-9_.-]+)"/g, `android:authorities="${appPkg}.$1"`);
  xml = xml.replace(/android:name="\.([A-Za-z0-9_.$]+)"/g, `android:name="ha.chi.neo.$1"`);
}
if (/sharedUserId/.test(xml.replace(/<!--[\s\S]*?-->/g, ""))) throw new Error("安全红线：清单禁止 sharedUserId");
fs.writeFileSync(outPath, xml);
' "$A/AndroidManifest.xml" "$MANIFEST" "${TARGET_SDK:-}" "${VERSION_CODE:-}" "$APP_PKG" "$APP_LABEL"
[ -z "$TARGET_SDK" ] || echo "  targetSdk $TARGET_SDK"
[ -z "$VERSION_CODE" ] || echo "  versionCode $VERSION_CODE"

# ── 构建顺序：先 aapt2（含 AndroidX res + --auto-add-overlay + --java + --extra-packages）→ 再 javac --release 17 → 再 d8 ──
echo "▸ aapt2"
mkdir -p "$OUT" "$(dirname "$OUT_APK")"
for rdir in "$ROOT"/third_party/androidx/res/*; do
  [ -d "$rdir" ] || continue
  $AAPT2 compile --dir "$rdir" -o "$A/build/res-compiled/androidx-$(basename "$rdir").zip"
done
if [ "$APP_ENGINE" = "codex" ]; then
  [ -d "$A/res-codex" ] || { echo "✗ ENGINE=codex 缺少专用图标资源目录 $A/res-codex" >&2; exit 1; }
  rm -rf "$A/build/res-merged"
  cp -R "$A/res" "$A/build/res-merged"
  cp -R "$A/res-codex/." "$A/build/res-merged/"
  $AAPT2 compile --dir "$A/build/res-merged" -o "$A/build/res-compiled/zz-app.zip"
else
  $AAPT2 compile --dir "$A/res" -o "$A/build/res-compiled/zz-app.zip"
fi
EXTRA_PKGS="androidx.recyclerview:androidx.core:androidx.core.ktx:androidx.customview.poolingcontainer:androidx.annotation.experimental:androidx.lifecycle.runtime:androidx.arch.core"
# 仅向 APK 暂存运行时真实读取的 assets（排除已拷入 app/ 的外层 bin/pre/scripts/TOOLS.md 重复副本，且 whatsnew 仅保留最新 3 版）
APK_ASSETS="$A/build/apk-assets"
rm -rf "$APK_ASSETS"
mkdir -p "$APK_ASSETS/whatsnew"
for dir in app i18n native-browser native-documents native-fonts native-terminal; do
  [ -d "$A/assets/$dir" ] && cp -R "$A/assets/$dir" "$APK_ASSETS/"
done
for f in devkit-sources.txt devkit-pin.json gwpin.json; do
  [ -f "$A/assets/$f" ] && cp "$A/assets/$f" "$APK_ASSETS/"
done
WHATSNEW_SRC="$A/assets/whatsnew"
[ "$APP_ENGINE" = "codex" ] && [ -d "$A/assets/whatsnew-codex" ] && WHATSNEW_SRC="$A/assets/whatsnew-codex"
node --input-type=module -e '
import fs from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";
const [versionOrderPath, manifestPath, srcDir, dstDir] = process.argv.slice(1);
const { cmpVer, baseOf } = await import(pathToFileURL(versionOrderPath).href);
const curVer = (fs.readFileSync(manifestPath, "utf8").match(/android:versionName="([^"]*)"/) || [])[1] || "";
const files = fs.existsSync(srcDir) ? fs.readdirSync(srcDir).filter((f) => /^v.+\.md$/.test(f)) : [];
const byVer = new Map(), stables = new Set();
for (const f of files) {
  const v = f.slice(1, -3).replace(/\.(zh|en)$/, "");
  if (!byVer.has(v)) byVer.set(v, []);
  byVer.get(v).push(f);
  if (!v.includes("-")) stables.add(v);
}
const cur = curVer && curVer.includes("-") && ![...byVer.keys()].some((v) => v.includes("-") && baseOf(v) === baseOf(curVer))
  ? baseOf(curVer) : curVer;
const keep = [...byVer.keys()]
  .filter((v) => !cur || cmpVer(v, cur) <= 0)
  .filter((v) => !(v.includes("-") && stables.has(baseOf(v)) && (!cur || cmpVer(baseOf(v), cur) <= 0)))
  .sort((a, b) => cmpVer(b, a))
  .slice(0, 3);
for (const v of keep) for (const f of byVer.get(v)) fs.copyFileSync(path.join(srcDir, f), path.join(dstDir, f));
' "$ROOT/scripts/version-order.mjs" "$MANIFEST" "$WHATSNEW_SRC" "$APK_ASSETS/whatsnew" || exit 1
if [ "$APP_PKG" != "ha.chi.neo" ]; then
  $AAPT2 link -o "$A/build/unsigned.apk" -I "$AJAR" \
    --manifest "$MANIFEST" -A "$APK_ASSETS" -0 otf -0 ttf \
    --rename-manifest-package "$APP_PKG" \
    --auto-add-overlay --java "$A/build/gen" --extra-packages "$EXTRA_PKGS" \
    "$A/build/res-compiled/androidx-"*.zip "$A/build/res-compiled/zz-app.zip"
else
  $AAPT2 link -o "$A/build/unsigned.apk" -I "$AJAR" \
    --manifest "$MANIFEST" -A "$APK_ASSETS" -0 otf -0 ttf \
    --auto-add-overlay --java "$A/build/gen" --extra-packages "$EXTRA_PKGS" \
    "$A/build/res-compiled/androidx-"*.zip "$A/build/res-compiled/zz-app.zip"
fi
# FILES 里的每个文件都得真进了包（aapt2 会丢点开头的、_ 开头目录这类）：少一个，装好后 AppFiles 每次启动都判「被改过」、整个重铺
node -e 'const fs=require("fs"),b=fs.readFileSync(process.argv[1]);let e=b.length-22;while(e>=0&&b.readUInt32LE(e)!==0x06054b50)e--;
  const n=b.readUInt16LE(e+10),names=new Set();for(let i=0,p=b.readUInt32LE(e+16);i<n;i++){const l=b.readUInt16LE(p+28);names.add(b.toString("utf8",p+46,p+46+l));p+=46+l+b.readUInt16LE(p+30)+b.readUInt16LE(p+32)}
  const miss=fs.readFileSync(process.argv[2],"utf8").split("\n").filter(Boolean).map((l)=>"assets/app/"+l.slice(65)).filter((x)=>!names.has(x));
  if(miss.length){console.error("✗ FILES 里有 "+miss.length+" 个文件没进 APK：",miss.slice(0,5).join(" "));process.exit(1)}' "$A/build/unsigned.apk" "$A/assets/app/FILES" || exit 1

# 第三方库：Shizuku-API 13.1.5（MIT）+ AndroidX 纯 Java 最小闭包（Apache-2.0）
LIBS=$(ls "$ROOT"/third_party/shizuku/*.jar "$ROOT"/third_party/androidx/jars/*.jar | tr '\n' ':')
echo "▸ javac"
JAVA_SRCS=$(find "$A/java" "$A/build/gen" -name '*.java')
$JAVAC -encoding UTF-8 --release 17 -nowarn \
  -cp "$AJAR:$LIBS" -d "$A/build/classes" $JAVA_SRCS

echo "▸ d8"
$D8 --release --min-api 26 \
  --lib "$AJAR" --output "$A/build" \
  $(find "$A/build/classes" -name '*.class') \
  "$ROOT"/third_party/shizuku/*.jar \
  "$ROOT"/third_party/androidx/jars/*.jar

DEX_FILES=$(node -e '
const fs = require("fs");
const dex = fs.readdirSync(process.argv[1])
  .filter((n) => /^classes(\d+)?\.dex$/.test(n))
  .sort((x, y) => Number(x.slice(7, -4) || 1) - Number(y.slice(7, -4) || 1));
if (dex.length < 1 || !dex.includes("classes.dex")) {
  console.error("✗ d8 未产出有效的 classes*.dex");
  process.exit(1);
}
process.stdout.write(dex.join(" "));
' "$A/build")
echo "  dex: $DEX_FILES"
node "$ROOT/scripts/verify-dex-api26.mjs" "$A/build"

echo "▸ 签名"
if [ "$SIGN" = apksigner ]; then
  # SDK 的 apksigner：先把全部 classes*.dex 塞进包、对齐，再签（最低 API 26，它自己决定出 v2 / v3）
  ( cd "$A/build" && zip -q unsigned.apk $DEX_FILES && zip -q -0 unsigned.apk lib/arm64-v8a/libldlinux.so lib/arm64-v8a/libcc*.so )
  ${ZIPALIGN:-zipalign} -P 16 -f 4 "$A/build/unsigned.apk" "$A/build/aligned.apk"
  if [ -n "$KS" ]; then
    ${APKSIGNER:-apksigner} sign --ks "$KS" --ks-pass "pass:${KS_PASS:-android}" --out "$OUT_APK" "$A/build/aligned.apk"
  else
    # 钥匙 JSON → PKCS#8 DER + 证书，只在构建目录里待一下，签完就删
    trap 'rm -f "$A/build/key.pk8" "$A/build/cert.pem"' EXIT
    node -e 'const fs=require("fs"),c=require("crypto"),j=JSON.parse(fs.readFileSync(process.argv[1],"utf8"));
      fs.writeFileSync(process.argv[2],c.createPrivateKey(j.key).export({type:"pkcs8",format:"der"}),{mode:0o600});
      fs.writeFileSync(process.argv[3],j.cert)' "$KEY" "$A/build/key.pk8" "$A/build/cert.pem"
    ${APKSIGNER:-apksigner} sign --key "$A/build/key.pk8" --cert "$A/build/cert.pem" --out "$OUT_APK" "$A/build/aligned.apk"
  fi
  rm -f "${OUT_APK}.idsig"
  echo "  $(du -h "$OUT_APK" | cut -f1)"
else
node --input-type=module -e '
import fs from "node:fs"; import { pathToFileURL } from "node:url";
const [root, a, outApk, nl, key] = process.argv.slice(1);
const { signApk } = await import(pathToFileURL(root + "/scripts/apklib.mjs").href);
const dexNames = fs.readdirSync(a + "/build")
  .filter((n) => /^classes(\d+)?\.dex$/.test(n))
  .sort((x, y) => Number(x.slice(7, -4) || 1) - Number(y.slice(7, -4) || 1));
if (dexNames.length < 1 || !dexNames.includes("classes.dex")) throw new Error("d8 未产出有效的 classes*.dex");
const dexEntries = dexNames.map((n) => ({ name: n, data: fs.readFileSync(a + "/build/" + n), method: 8 }));
const libEntries = ["libldlinux.so", ...fs.readdirSync(nl).filter((n) => /^libcc.*\.so$/.test(n)).sort()]
  .map((n) => ({ name: "lib/arm64-v8a/" + n, data: fs.readFileSync(a + "/build/lib/arm64-v8a/" + n), method: 0 }));
const r = signApk(a + "/build/unsigned.apk", outApk, [...dexEntries, ...libEntries], key);
console.log("  " + r.entries + " 个条目 · " + dexNames.length + " 个 dex · " + (r.size / 1048576).toFixed(2) + " MB");
' -- "$ROOT" "$A" "$OUT_APK" "$NL" "$KEY"
fi

# 校验全部生成的 classes*.dex 均已真实打入成品 APK（防多 DEX 遗漏）
node -e '
const fs = require("fs");
const [apkPath, buildDir] = process.argv.slice(1);
const want = fs.readdirSync(buildDir).filter((n) => /^classes(\d+)?\.dex$/.test(n)).sort();
if (want.length < 1) { console.error("✗ 构建目录缺少 classes*.dex"); process.exit(1); }
const b = fs.readFileSync(apkPath);
let e = b.length - 22;
while (e >= 0 && b.readUInt32LE(e) !== 0x06054b50) e--;
if (e < 0) { console.error("✗ 成品 APK 缺少 ZIP EOCD"); process.exit(1); }
const n = b.readUInt16LE(e + 10), names = new Set();
for (let i = 0, p = b.readUInt32LE(e + 16); i < n; i++) {
  const l = b.readUInt16LE(p + 28);
  names.add(b.toString("utf8", p + 46, p + 46 + l));
  p += 46 + l + b.readUInt16LE(p + 30) + b.readUInt16LE(p + 32);
}
const miss = want.filter((d) => !names.has(d));
if (miss.length) { console.error("✗ 成品 APK 遗漏 dex：" + miss.join(", ")); process.exit(1); }
' "$OUT_APK" "$A/build"

# 产物二次验尸：P4 单 APK 绝不允许含 DevBridgeProvider / DEV_BRIDGE / sharedUserId
node "$ROOT/scripts/verify-apk-no-devbridge.mjs" "$OUT_APK" "${AAPT2:-aapt2}"
echo "✓ $OUT_APK"
