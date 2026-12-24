<!-- 中英文都可以。Either Chinese or English is fine. -->

**改了什么、为什么 / What and why**


**怎么测的 / How it was tested**
<!-- 在哪台机型、什么系统版本上装了 CI 构建的包，测了哪些场景。Device, Android version, what you tried with the CI build. -->


- [ ] 新的界面文案均已接入国际化并补齐译文（Web 走 `t()` + `i18n/lang-*.txt`，原生走 `Tr.t()` + `android/assets/i18n/java-*.json`）/ New UI strings use `t()` or `Tr.t()` with translations
- [ ] 本地已通过核心门禁（`node scripts/native-lint.mjs`、`node i18n/scan.mjs --all`、`sh scripts/java-tests.sh`、`node scripts/test.mjs`）/ Local verification gates pass
- [ ] 没有引入新依赖或构建步骤 / No new dependencies or build steps
- [ ] 没有二进制、压缩或混淆过的代码；改到第三方代码的写明了来源和版本 / No binaries, minified or obfuscated code; third-party changes state their source and version
