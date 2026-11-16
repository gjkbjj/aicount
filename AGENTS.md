# 项目协作约定

## 打包与分发

- 每次改动并成功构建调试 APK 后，一律先做本地打包，安装包命名 `AI记账<versionName>.apk`。
- 版本号：补丁位默认 +1（如 0.2.19 → 0.2.20），`versionCode` 同步 +1；只有用户明确说「发版」才升次版本位（0.2.x → 0.3.0）。
- 本地打包完成后检查 `adb devices -l`：只要有一台已授权、状态为 `device` 的手机，就自动 `adb -s <序列号> install -r <本次 APK>` 覆盖安装并在回复中报告结果，不需要用户提醒。多台设备时使用用户指定的手机。
- GitHub 只在用户明确说「推送 GitHub」「发版」「发布」时才推送：仓库 `gjkbjj/aicount`，tag `v<versionName>`，附件复制为 `AIAccount-<versionName>.apk`，命令见 `开发文档.md` 第 8 节。用户没提前，默认仅本地打包，不创建 Release、不推 tag。
- 本地安装包保持 `AI记账<versionName>.apk`；只有 GitHub 附件用 `AIAccount-<version>.apk`。

## 更新日志

- 更新日志只写短句，分三类：「更新了 …」「优化了 …」「移除了 …」，每条一行，不写长段背景、不写实现细节。
- 适用位置：`开发文档.md` 的 `0.2.x` 小节与 GitHub Release notes。没有对应内容的类别直接省略。
- 示例：

  ```text
  更新了 账户别名的银行简称匹配
  优化了 悬浮窗被系统回收后的恢复
  移除了 支付宝草稿对交易单号的强依赖
  ```
