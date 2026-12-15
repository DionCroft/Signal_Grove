# Messenger privacy and storage review

Source assessment for [P0 group 6A](P0_IMPLEMENTATION_PLAN.md#6-privacy-compatibility-and-release-preparation). Device and signed upgrade checks remain separate.

## Who can read a conversation?

Signal Grove sends remote messages to the selected Hermes host. Hermes, its operator and the configured model or tools can read content routed to them. Production connections use HTTPS. Signal Grove does **not** provide end-to-end encryption. Someone with access to the unlocked app may read cached chats. Copying, exporting or [sharing an attachment](../app/src/main/java/org/hermesmobile/app/ui/MessengerMediaShareProvider.kt) can put a separate copy outside the app.

## What remains on the phone?

| Data | Protection and scope |
| --- | --- |
| API and Webapp sign-ins | [Credentials](../app/src/main/java/org/hermesmobile/app/data/Preferences.kt) use Android Keystore and AES-GCM. Preferences also store settings such as the server address. Forgetting a credential retains connection metadata and cached history. |
| API conversations | [Room v17](../app/src/main/java/org/hermesmobile/app/data/Models.kt) stores titles, messages, pending input, tool events and recovery records. [Request bodies](../app/src/main/java/org/hermesmobile/app/data/TurnRequestStore.kt) and [chat images](../app/src/main/java/org/hermesmobile/app/data/ImageBlobStore.kt) use separate files. These stores rely on Android app isolation without additional app encryption. |
| Messenger text drafts | [Drafts and submission markers](../app/src/main/java/org/hermesmobile/app/ui/MessengerDrafts.kt) use Keystore-backed AES-GCM. [API drafts](../app/src/main/java/org/hermesmobile/app/ui/MessengerPolicy.kt) use the connection and chat key. Live drafts also include the Webapp address, actor, profile and home. An accepted message keeps its encrypted text hidden until the original operation settles. A confirmed failure offers text-only recovery. Replacing the draft supersedes that revision. An unresolved operation can keep its copy hidden across restart. |
| Inbox and saved media | [Inbox records](../app/src/main/java/org/hermesmobile/app/data/CanonicalInbox.kt) include delivery IDs, checkpoints, unread state and subscription references. Explicitly [kept media](../app/src/main/java/org/hermesmobile/app/data/CanonicalRetainedMediaStore.kt) uses AES-GCM, requires a current grant to reopen and has a shared limit of 32 items and 64 MiB. |

The API scope derives from the URL and token. Switching Webapp profiles alone leaves the same [API history](../app/src/main/java/org/hermesmobile/app/ui/MessengerLive.kt) available. Treat a shared API credential as shared access to that cache. A current Webapp identity is required to continue a live chat.

## Before deleting anything

- Archiving hides a conversation. [Conversation history](../app/src/main/java/org/hermesmobile/app/ui/ConversationBrowser.kt) can offer local or **server** deletion depending on the session. Read the confirmation carefully.
- **Clear Hermes conversation cache** affects **all API connections**. It removes [local chat records, saved requests and chat images](../app/src/main/java/org/hermesmobile/app/ui/HermesViewModel.kt). Check outstanding work first. Clearing can remove recovery information while server work continues. A refresh can restore server history.
- Encrypted Messenger drafts, inbox records, management receipts, offline chats and explicitly kept media have separate lifecycles. [Clear saved media](../app/src/main/java/org/hermesmobile/app/ui/RetainedCompletionMediaSettings.kt) covers all kept copies. Individual removal requires access to the verified attachment. Deletion offers no forensic erasure guarantee.

## Reviewing private copies

With a verified Webapp sign-in, **Settings → Saved media → Review saved media for this profile** checks the selected connection, account, profile and home. Review copies saved at least 30 days ago, at least 7 days ago or on any date. Nothing expires automatically. Confirm the displayed count to delete those copies from this phone. A different profile, expired sign-in or replaced copy invalidates the review. Server attachments, manually exported files, temporary sharing grants and API chat images are separate.

Newly kept copies use an SGCM2 header with an authenticated encrypted save time. It binds the owner, vault filename and first encrypted block nonce. The phone clock supplies the time. This does not grant access to open media. SGCM1 files remain readable with their original authorization. The profile review skips them because their headers lack a verifiable save date and owner. Remove an older copy through its attachment, or review the separate **Clear saved media** action that spans all connections and profiles.

## Upgrade and remaining checks

The [manifest](../app/src/main/AndroidManifest.xml) and [extraction rules](../app/src/main/res/xml/data_extraction_rules.xml) exclude app backups and device transfers. The [database builder](../app/src/main/java/org/hermesmobile/app/HermesApplication.kt) registers [migrations](../app/src/main/java/org/hermesmobile/app/data/DatabaseMigrations.kt) through v17. The diagnostic redaction change leaves schema, identity and payloads unchanged.

Use [diagnostic tests](../app/src/test/java/org/hermesmobile/app/MessengerDiagnosticPrivacyTest.kt), [same-session isolation](../app/src/androidTest/java/org/hermesmobile/app/MessengerCacheIsolationTest.kt), [legacy storage upgrades](../app/src/androidTest/java/org/hermesmobile/app/StorageUpgradeTest.kt) and [inbox migrations](../app/src/androidTest/java/org/hermesmobile/app/CanonicalInboxStorageTest.kt) with synthetic data. Verify the signed beta.19 upgrade separately, including any pending request, with no automatic resend.

Both emulator versions passed the legacy database checks with saved tasks, chat messages and pending receipts, the v15 and v16 inbox migrations, per-conversation cache deletion, and reviewed [document export](contracts/2026-12-14-private-documents.md#android-acceptance). The separate debug installation test retained an app marker and the original UID. See [the validation record](VALIDATION.md#storage-picker-and-installer-checks) for the limits of that evidence.

Open work includes per-connection API history retention and deletion, draft cleanup, a reviewed encryption migration and an optional app lock. Biometric or device-credential unlock would need to cover relaunch, background return, shares and notification entry. Existing private dialogs and notification checks do not lock the entire app.
