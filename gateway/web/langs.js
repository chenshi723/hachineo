// 语言注册表：官方内置简体中文（源语言）与英文；其余语言已精简移除，开源社区可按需自行扩展。
//   code   词典文件名后缀，也是存进设置里的值（lang-<code>.js）；zh 是源语言，没有词典文件
//   name   在语言下拉框里显示的名字 —— 用该语言自己的写法，永远不翻译
//   match  系统语言（navigator.languages，小写）以这些前缀开头时，「跟随系统」选它
// 「跟随系统」找不到匹配时用英文。缺译的键先回退英文，再回退中文原文。
window.I18N_LANGS = [
  { code: "zh", name: "简体中文", match: ["zh"] },
  { code: "en", name: "English", match: ["en"] },
];
