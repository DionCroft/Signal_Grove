<h1 align="center">Signal Grove</h1>

<p align="center"><strong>An open-source Android companion for Hermes Agent</strong></p>

<p align="center">
  Follow your agent from your phone, or load a compatible model for a separate offline chat.
  Original pixel art, eight themes, and English, Simplified Chinese and pinyin.
</p>

<p align="center">
  <a href="https://github.com/DionCroft/Signal_Grove/releases/download/v1.1.0-beta.21/hermes-agent-mobile-1.1.0-beta.21.apk"><strong>Download beta.21 preview APK</strong></a>
  · <a href="https://github.com/DionCroft/Signal_Grove/releases/tag/v1.0.0">Stable release</a>
  · <a href="docs/SETUP_GUIDE.md">Setup guide</a>
</p>

> **Messenger is now in Signal Grove.** Open **Home → Messenger** to find an existing Hermes conversation, reconnect and check delivery. [See the setup guide and server requirements](docs/PRIVATE_MESSAGING_P0.md).

<p align="center">
  <img src="docs/screenshots/beta16-launcher-logo.png" width="365" alt="Signal Grove on a wide display with the launcher logo on the left">
  <img src="docs/screenshots/beta10-phone-models.png" width="228" alt="On-device model catalogue showing the LFM3 licence, download size and memory requirement before download">
</p>

<p align="center"><em>Signal Grove’s wide layout and the phone model catalogue.</em> <a href="docs/screenshots.md">More screenshots</a></p>

## Browser lab · Review an order from Android

In the [isolated demo](docs/BROWSER_BUILD_PLAN.md), Hermes opens a test catalogue and Android shows the order for approval. Change the pickup and Hermes brings back a fresh review. If confirmation is lost, Signal Grove checks the original receipt. The [emulator handoff tests](docs/VALIDATION.md#android-browser-control-handoff--30-december-2026) also cover switching control between devices. These checks use scripted actions on a disposable site. The downloadable beta.21 retains the [existing messaging flow](docs/PRIVATE_MESSAGING_P0.md).

[How this complements the official Hermes app](docs/HERMES_MOBILE_COMPATIBILITY.md) · [Benchmark case](docs/contracts/browser-order-v1.json)

## Install or update

Signal Grove runs on **Android 8.0 and later**. It is an independent community app for [Hermes Agent](https://github.com/NousResearch/hermes-agent).

| Channel | Version | Download |
| --- | --- | --- |
| **Preview** | **1.1.0-beta.21**, version code 127, 114.5 MiB | [Production APK](https://github.com/DionCroft/Signal_Grove/releases/download/v1.1.0-beta.21/hermes-agent-mobile-1.1.0-beta.21.apk) · [Release notes and checksums](https://github.com/DionCroft/Signal_Grove/releases/tag/v1.1.0-beta.21) |
| **Stable** | **1.0.0** | [Production APK](https://github.com/DionCroft/Signal_Grove/releases/download/v1.0.0/hermes-agent-mobile-1.0.0.apk) · [Release notes and assets](https://github.com/DionCroft/Signal_Grove/releases/tag/v1.0.0) |

For an in-place update, install the matching production APK over your existing production installation. Matching the package and signing key preserves its data. Preview builds with the updater can check **Settings → App updates**. Enable **Include preview releases** to find betas, review the download, and confirm the installation in Android. [Update and migration guide](docs/APP_UPDATES.md)

## Get started

1. **Explore in Demo mode.** It starts enabled on a fresh installation. Try the interface, chat, tasks and sample approvals without a Hermes server. [User guide](docs/USER_GUIDE.md)
2. **Connect your Hermes server.** Use its authenticated API over trusted HTTPS, for example through a private Tailscale network. In **Settings → Server**, enter the API root and bearer token, then tap **Save & test connection**. Management features use a separate dashboard sign-in. [Full connection guide](docs/SETUP_GUIDE.md)
3. **Try offline chat.** In the preview, open **Settings → On-device AI → Phone models**. Review a catalogue model's licence or import a compatible GGUF file, then tap **Load**. You’ll need a supported 64-bit device, enough memory and storage, and a separately installed model. Phone chat has its own history. [Model and offline chat guide](docs/ON_DEVICE_AI.md)

## What you can do

| Area | How it helps |
| --- | --- |
| **Follow Hermes conversations** | Browse history and use **Continue in Hermes** to send a follow-up in a supported shared chat. See which tool is open and the reported MCP server, skill, subagent outcome, model and provider. Automatic model selection can follow the verified serving model. |
| **Work offline on your phone** | Open offline setup from the phone composer. Generate locally, review prompt fit, edit or branch a chat, search history, and export or back it up. The production LFM3 context is 4K. |
| **Review work before it runs** | Review individual approvals and choose **Allow once** or **Deny**. Browse bounded read-only workspace previews, and review upcoming schedules, time-zone offsets and scoped run receipts where supported. |
| **Make it yours** | Watch Home follow the local clock and calendar. Choose optional town weather or use offline scenery. Set Moonlit Grove, Midnight Observatory or Amber Terminal in **Settings → Make it yours → Dark themes**. Built-in tasks, a widget, scalable text and reduced motion are available. Dictation and read-aloud use Android’s installed speech services. |

Hermes controls depend on the connected runtime, authentication, and configured capabilities. Workspace browsing also needs an enrolled worker. The [compatibility guide](docs/COMPATIBILITY.md) and [feature matrix](docs/FEATURES.md) explain availability by area.

## Beta.21 · Maintenance preview

This [signed Android update](docs/releases/1.1.0-beta.21.md) was checked over beta.20 on Android 8 and Android 17 emulators. Messenger and offline AI retain the beta.20 workflow. The experimental browser controller remains confined to debug builds and an isolated gateway. Scheduled job review supports both the original and newer authenticated Hermes schema paths. The MCP catalogue is retired on newer hosts. [Compatibility notes](docs/COMPATIBILITY.md)

## Beta.20 · Private messaging preview

Open an existing conversation and choose **Continue in Hermes**. Review shared text or files before sending. After a disconnect, check delivery in the original conversation. The tested phone retained one prompt and reply after a cold restart. Sign-in on Xiaomi may need a floating window, and VPN recovery can require manual reconnection.

Attachments, proactive messages, progress and approvals depend on server support. The live test chat supported text and links. It had no private inbox or binary uploads. [Download and known limits](docs/releases/1.1.0-beta.20.md) · [Remaining live checks](docs/P0_IMPLEMENTATION_PLAN.md#remaining-work-after-beta20)

## Beta.19 · Messenger

Open **Home → Messenger** or tap the conversation bubbles at the top of **Chat**.
Search for an existing thread, check the signed-in profile and continue the conversation.
If delivery is uncertain, check the original receipt. A reviewed **Regenerate reply**
sends a new text follow-up and leaves the earlier answer intact.

Media, voice notes, approvals and progress depend on the connected Hermes server.
The full app keeps its own login, offline models and history. Data from the separate
Messenger experiment stays in that installation.
[Release notes and upgrade checks](docs/releases/1.1.0-beta.19.md)

## New in beta.18 · Kokoro offline voices

On compatible ARM64 phones, **Voice → Read aloud** offers an optional
147 MB Kokoro v1.1 voice pack. After installation, select **Kokoro
offline** to preview two English and two Mandarin voices, adjust speed,
and read completed Hermes or Phone Chat replies offline.
[Release details](docs/releases/1.1.0-beta.18.md)

## New in beta.17 · Offline workspace and Today

| Feature | What it adds |
| --- | --- |
| **Quick Capture** | Save and search notes, edit or archive captures, and review suggested tasks before saving them. Optional English language packs add on-device screenshot OCR and short voice-note transcription. |
| **Project notebooks** | Organize saved captures, ask a phone model about selected excerpts with citations, and review what will be sent when handing work to Hermes. Rename notebooks and review deletions. |
| **Selected offline backups** | Export chosen captures and notebooks with passphrase protection. Review the restore and ID conflicts before saving anything. |
| **Today approval inbox** | See due tasks and unprocessed captures. With a supported signed-in Hermes profile, find requests started on another client, review the exact approval, and open an older run's saved receipt. |

The LFM3 context limit is 4,096 tokens.
[Beta.17 user guide](https://github.com/DionCroft/Signal_Grove/blob/v1.1.0-beta.17/docs/USER_GUIDE.md)
· [Beta.17 release evidence](docs/releases/1.1.0-beta.17.md)
· [Open acceptance work](https://github.com/DionCroft/Signal_Grove/blob/feat/offline-workspace/docs/GOAL.md#active-scope--27-november-2026)

## Beta.21 verification

The [Android suite](https://github.com/DionCroft/Signal_Grove/actions/runs/52869594924) passed all 1,447 Android 8 cases and 1,448 Android 17 cases. All 1,721 local JVM tests passed. Both emulators upgraded from beta.20 with the original signing certificate. The [Hermes compatibility review](docs/contracts/2026-12-31-hermes-source-review.md) is still open.

## Beta.17 release verification

The beta.17 APK is **104.3 MB**. The build passed **1,279 JVM tests**,
**1,281 Android 8 cases**, and **1,282 Android 17 cases**. The original-key
Xiaomi upgrade kept the installation and showed retained task data and the
saved Hermes connection. All five public assets were downloaded anonymously
and checksum verified. [Beta.17 verification](docs/releases/1.1.0-beta.17.md).

## Help and development

- **Using Signal Grove** · [Setup](docs/SETUP_GUIDE.md) · [On-device AI](docs/ON_DEVICE_AI.md) · [Management](docs/MANAGEMENT.md) · [Troubleshooting](docs/DEVICE_DIAGNOSTICS.md)
- **Project status** · [Changelog](CHANGELOG.md) · [Roadmap](ROADMAP.md) · [Open audit items](docs/AUDIT_EXECUTION_PLAN.md)
- **Contributing** · [Development guide](docs/DEVELOPMENT.md) · [Contributing guide](CONTRIBUTING.md) · [Report a bug](https://github.com/DionCroft/Signal_Grove/issues/new/choose) · [Report a security issue](SECURITY.md)

The app uses Kotlin and Jetpack Compose. Use JDK 24 and the checked-in Gradle wrapper.

~~~sh
./gradlew testDebugUnitTest lint assembleDebug assembleDebugAndroidTest
~~~

On Windows, use the [snapshot build wrapper](scripts/build-windows.ps1) with tools and temporary files on the E drive.

~~~powershell
.\scripts\build-windows.ps1 -WorkRoot E:\Temp\hermes-mobile -AndroidSdk E:\Android\Sdk
~~~

[MIT licence](LICENSE) · [Third-party notices](NOTICE.md)
