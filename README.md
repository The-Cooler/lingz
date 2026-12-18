# 灵指（LingZhi / AuraTap）

> 开源纯单端免 Root 安卓多模态 GUI 智能体与轨迹蒸馏系统（兼容无控件树手游与常规 App，纯客户端运行）。

---

## 核心能力
* **纯单端免 Root + 分架构轻量化**：原生 Kotlin + Jetpack Compose，Gradle ABI Splits 独立产出 `arm64-v8a` / `armeabi-v7a` / `x86_64` 包，按需加载并在停止或划掉后台时释放模型句柄。
* **三分钟上手**：3 步引导 + 纯文字默认起步（不强制语音 Key），悬浮胶囊支持打字/语音实时操控、人工标点与物理音量下键急停。
* **本地轨迹蒸馏 + 异常热修**：示教录制剪枝后生成零 Token 声明式状态机（720p OpenCV 匹配 / 无障碍指纹），支持循环/限时风控、增量补丁与不可变快照回滚。
* **应用记忆与扩展能力**：按包名区分的应用操作记忆库、双模页面拓扑寻路、参数化子技能、二次局部放大精定位、紧凑输出协议、独立视觉协同（云端与本地/局域网服务）以及脱敏攻略包分享。

---

## 快速构建

```bash
# 按 CPU 架构分包构建 Debug / Release APK（JDK 17+ / 21, Android SDK 35）
./gradlew assembleDebug
./gradlew assembleRelease

# 运行单元测试与 Lint
./gradlew testDebugUnitTest lintDebug
```

> 仓库不提交 `.onnx` 二进制文件，内置 `Silero VAD v5` 在构建期由 Gradle 从 ModelScope 主源（备用 GitHub 源）拉取并校验 SHA-256；支持 `-PsileroVadLocalFile=...` 离线导入与 `-PuniversalApk=true` 按需通用包。
