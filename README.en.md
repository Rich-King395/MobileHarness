# MobileHarness

English · [简体中文](README.md)

[![Android CI](https://github.com/Rich-King395/MobileHarness/actions/workflows/android-ci.yml/badge.svg)](https://github.com/Rich-King395/MobileHarness/actions/workflows/android-ci.yml)

Run a GUI agent directly on your Android phone. Take control when needed, make your changes, then hand control back to the agent.

Models run through remote APIs. After installation and permission setup, everyday use requires no computer connection.

## 📥 Download

| Edition | Purpose | Download |
| --- | --- | --- |
| **Standard · Recommended** | Everyday tasks, human–agent collaboration, Harness ON/OFF | [Download APK](https://github.com/Rich-King395/MobileHarness/releases/download/v0.11.0-beta.1/MobileHarness-0.11.0-beta.1-release.apk) |
| Deployment measurement | Normal task execution plus on-device resource measurement | [Download APK](https://github.com/Rich-King395/MobileHarness/releases/download/v0.11.0-beta.1/MobileHarness-0.11.0-beta.1-deployment.apk) |

[Release notes and SHA-256 checksums](https://github.com/Rich-King395/MobileHarness/releases/tag/v0.11.0-beta.1)

Requires **Android 11 or later and an ARM64 device**. Previous device deployments include Pixel 4, Galaxy S10, Redmi Note 13 and Huawei nova 8 Pro. Permission and background-management behavior may vary on other devices.

Both editions can coexist, with separate settings and records. Enable only the accessibility service of the edition you are using. The public measurement edition has a separate installation identity and preserves existing local research installations.

## ✨ Features

- **Choose your tasks**: the agent operates within your authorized app scope.
- **Take over and return control** through the edge overlay or notification.
- **Optional Harness**: when enabled, a Planner prepares recovery after you return control; when disabled, the agent continues with the original task and its own history.
- **Independent model selection**: save multiple profiles and select GUI Agent and Planner separately.
- **Local task records**: review tasks, step usage, Planner calls and termination reasons, and add your outcome rating.
- **English and Simplified Chinese UI**.

## 🚀 Get started

1. Install the standard edition. Enable its accessibility service and allow notifications when prompted. If Android blocks restricted settings, allow them in the system app-info screen before retrying.
2. Add a profile on the **Models** page with your service address, exact model name and API key. Select a profile for both GUI Agent and Planner.
3. Select the apps the agent may operate.
4. Enter a task, choose Harness ON/OFF and a step budget, acknowledge remote screenshot processing, and start.

The service must support the current Chat Completions, image-input and action-tool protocol. Matching model names do not guarantee compatibility across providers. The default GUI budget is 30 steps; Planner attempts are counted separately.

## 🤝 Take over and return

Expand the overlay and request control. Wait for **Manual control** before interacting with the phone. When finished, return control; the agent obtains a fresh observation and continues. Use Stop to end the task.

- Each task supports one effective takeover and return.
- Manual actions do not consume or reset the GUI budget.
- A model completion statement does not prove success. Check the final result.

## 📊 Deployment measurement

Tap **Measure** on the task page, select a mode and arm the measurement, then start a task normally. Return to the measurement page to inspect its status and export JSON.

Measurements cover CPU, resident memory, local processing latency and takeover response. The standard edition does not enable the deployment recorder. [Measurement guide](docs/MEASUREMENT_GUIDE.en.md)

## 🔒 Data and permissions

- Task content and necessary screenshots are sent to your configured remote model service.
- No screenshots or operation traces are collected during manual control. Observation resumes after return.
- Screenshots are temporary inference inputs; screenshot history is not retained.
- Authorize only permitted apps and data. Remote data handling follows your provider's policy.

## ❓ Troubleshooting

For failed requests, check connectivity, service address, API key, exact model name and the profiles selected for both roles. If accessibility disconnects, check its system setting and background restrictions.

Report problems through [GitHub Issues](https://github.com/Rich-King395/MobileHarness/issues), including the app version, phone model and error code. Do not attach credentials, private task content or sensitive screenshots.

## 📄 License

[Apache-2.0](LICENSE). Third-party components retain their own licenses; see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
