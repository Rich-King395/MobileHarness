# MobileHarness

[English](README.en.md) · 简体中文

[![Android CI](https://github.com/Rich-King395/MobileHarness/actions/workflows/android-ci.yml/badge.svg)](https://github.com/Rich-King395/MobileHarness/actions/workflows/android-ci.yml)

让 GUI Agent 在 Android 手机上执行任务。需要时接管手机，手动操作后归还控制权，由 Agent 继续完成任务。

模型通过远程 API 推理；完成安装和授权后，日常使用无需连接电脑。

## 📥 下载

| 版本 | 用途 | 下载 |
| --- | --- | --- |
| **普通版 · 推荐** | 日常任务、人机协作、Harness ON／OFF | [下载 APK](https://github.com/Rich-King395/MobileHarness/releases/download/v0.11.0-beta.1/MobileHarness-0.11.0-beta.1-release.apk) |
| 部署测量版 | 正常任务流程及手机端开销测量 | [下载 APK](https://github.com/Rich-King395/MobileHarness/releases/download/v0.11.0-beta.1/MobileHarness-0.11.0-beta.1-deployment.apk) |

[发布说明与 SHA-256 校验文件](https://github.com/Rich-King395/MobileHarness/releases/tag/v0.11.0-beta.1)

要求 **Android 11 或更新版本、ARM64 设备**。已有实机部署经验覆盖 Pixel 4、Galaxy S10、Redmi Note 13 和 Huawei nova 8 Pro；其他设备的权限与后台管理方式可能不同。

两版可并存，配置和记录各自独立；同一时间只开启正在使用版本的无障碍服务。公开测量版使用独立安装身份，保留原有本地实验版。

## ✨ 主要功能

- **自由下达任务**：Agent 根据任务操作已授权的 App。
- **主动接管与归还**：通过贴边悬浮入口或通知控制任务。
- **可选 Harness**：开启后，Planner 在归还时辅助判断剩余工作；关闭时，Agent 使用原任务及自身历史继续。
- **独立模型配置**：保存多份配置，分别选择 GUI Agent 和 Planner。
- **本地任务记录**：查看任务、步数、Planner 调用与结束情况，并补充完成评价。
- **中英双语界面**。

## 🚀 开始使用

1. 安装普通版，打开 App，按提示开启无障碍服务并允许通知。若 Android 提示“受限设置”，在系统的应用信息页面允许受限设置后重试。
2. 在“模型”页新增配置，填写服务地址、准确模型名称和自己的 API Key，再分别选择 GUI Agent 与 Planner。
3. 选择允许 Agent 操作的 App。
4. 输入任务，选择 Harness 开关与步数额度，确认截图远传提示后开始。

服务需兼容当前 Chat Completions、图片输入及动作工具协议；名称相同不代表不同服务商的接口完全兼容。默认 GUI 额度为 30 步，Planner 调用单独计数。

## 🤝 接管与归还

展开悬浮入口并点击接管。等待状态变为“人工控制”后操作手机；完成后点击归还，Agent 将获取新画面并继续。点击中止可结束任务。

- 每个任务支持一次有效接管与归还。
- 人工操作不消耗或重置 GUI 额度。
- 模型表示完成不等于任务成功，请检查最终结果。

## 📊 部署测量版

在任务页点击 **“测量”**，选择采集模式并设置本次测量，再按正常方式启动任务。完成后回到测量页查看状态并导出 JSON。

支持 CPU、运行内存、本地处理时延和接管响应测量；普通版不启用部署采集器。[测量版使用指南](docs/MEASUREMENT_GUIDE.md)

## 🔒 数据与授权

- 执行任务时，任务内容和必要截图会发送到你配置的远程模型服务。
- 人工控制期间不采集画面或操作轨迹；归还后重新观察。
- 截图仅临时用于当前推理，不保留截图历史。
- 请只授权允许操作的 App 和数据；远程数据处理以服务商政策为准。

## ❓ 遇到问题

请求失败时，先检查网络、服务地址、API Key、模型名称及两个角色所选配置。无障碍断开时，在系统设置中重新检查服务状态和后台限制。

可通过 [GitHub Issues](https://github.com/Rich-King395/MobileHarness/issues) 反馈，附上版本、手机型号和错误码；请勿提交凭据、私人任务内容或敏感截图。

## 📄 许可

[Apache-2.0](LICENSE)。第三方组件保留各自许可证，见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
