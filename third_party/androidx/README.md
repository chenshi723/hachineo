# AndroidX 最小运行闭包（RecyclerView 1.4.0）

来源：Google Maven (`https://dl.google.com/dl/android/maven2/`，`androidx.*`) 与 Maven Central (`https://repo1.maven.org/maven2/`，`com.google.guava` / `org.jetbrains*`) 原样下载并校验上游 `.sha256` / `.sha1`（实际 SHA-256 见 `MANIFEST.json`）。应用自写业务源码仍保持 100% 纯 Java、零 Gradle。

包含构件（共 18 枚，全 Apache-2.0）：
- `androidx.recyclerview:recyclerview:1.4.0`（AAR：`classes.jar` + `res/`，`androidx.recyclerview`）
- `androidx.core:core:1.13.0`（AAR：`classes.jar` + `res/`，`androidx.core`）
- `androidx.core:core-ktx:1.13.0`（AAR：`classes.jar` + `res/`，`androidx.core.ktx`）
- `androidx.customview:customview:1.1.0`（AAR：`classes.jar`）
- `androidx.customview:customview-poolingcontainer:1.0.0`（AAR：`classes.jar` + `res/`，`androidx.customview.poolingcontainer`）
- `androidx.collection:collection-jvm:1.4.2`（JAR）
- `androidx.annotation:annotation-jvm:1.8.1`（JAR）
- `androidx.annotation:annotation-experimental:1.4.0`（AAR：`classes.jar` + `res/`，`androidx.annotation.experimental`）
- `androidx.lifecycle:lifecycle-runtime:2.6.2`（AAR：`classes.jar` + `res/`，`androidx.lifecycle.runtime`）
- `androidx.lifecycle:lifecycle-common:2.6.2`（JAR）
- `androidx.arch.core:core-common:2.2.0`（JAR）
- `androidx.arch.core:core-runtime:2.2.0`（AAR：`classes.jar` + `res/`，`androidx.arch.core`）
- `androidx.versionedparcelable:versionedparcelable:1.1.1`（AAR：`classes.jar`）
- `androidx.interpolator:interpolator:1.0.0`（AAR：`classes.jar`）
- `androidx.concurrent:concurrent-futures:1.1.0`（JAR）
- `com.google.guava:listenablefuture:1.0`（JAR）
- `org.jetbrains.kotlin:kotlin-stdlib:1.8.22`（JAR）
- `org.jetbrains:annotations:13.0`（JAR）

- 许可：Apache License 2.0（见 `LICENSE`）
- 上游项目：https://developer.android.com/jetpack/androidx
