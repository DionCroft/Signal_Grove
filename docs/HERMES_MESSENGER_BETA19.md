# Signal Grove Messenger — experimental beta.19

Build a small, private Android text messenger for everyday use with the existing Hermes server. The entire milestone is opening conversations, exchanging text and reconnecting reliably. Deliver one installable experimental APK, verify it on the owner's Xiaomi, then stop for review.

## Build only three screens

1. **Conversations** opens first after setup. Show the user's existing Hermes conversations, search, refresh, open an eligible conversation and start a new one. Explain when a conversation is read-only.
2. **Chat** is a full-screen message thread with earlier messages, timestamps, a text composer, Send and clear connection and delivery status. Keep follow-ups in the original conversation with its profile, project and model association. Preserve unsent drafts separately per account and conversation across navigation, backgrounding and restart.
3. **Settings** contains only the connection and sign-in controls, connection status, reconnect and essential diagnostics. Reuse existing theme and update controls only where they work safely for this separate build.

## Reuse the working foundation

- Work on `experimental/hermes-messenger` from the existing Signal Grove code. Use the separate application ID `org.hermesmobile.app.messenger` and a distinct launcher label. Keep this app's storage, login callbacks, providers and update path separate. Leave all existing installations and their data intact.
- Reuse the proven Hermes authentication, private HTTPS transport, session identity, history and request tracking. Replace the temporary live-chat dialog with a full-screen flow. Keep existing features in the original app and out of this experiment.
- Reconnect when the app returns or connectivity recovers. Verify the account and conversation before restoring the thread. Reconcile interrupted sends using the original submission ID, server history and receipts. If the outcome is still unknown, say so and do not resend automatically. Report completion only on confirmed evidence.
- Keep credentials, private endpoints and transcripts out of source, logs and GitHub. Preserve existing server permissions and approval safeguards.

## Implement first, then validate the complete workflow

Build the end-to-end text experience before the main validation pass. Use focused builds and tests as needed. Commit and push coherent changes to `experimental/hermes-messenger` on GitHub regularly. Verify the remote commits. Keep unfinished work clearly identified. Do not merge to main or publish a public release for this experiment.

Use an emulator when the phone is unavailable. Complete the following checks against the live Hermes setup on the Xiaomi before declaring success.

- Install alongside the existing app. Confirm the existing app and its data are preserved. Connect, sign in and load the correct conversation list.
- Reopen an existing test conversation and send one harmless prompt. Verify one new user message, one reply and one completed receipt in that exact thread with earlier history intact. Create a new chat and verify a follow-up stays there.
- Interrupt the connection immediately after sending a separate test prompt. Reconnect, reopen and check the original receipt. Verify no duplicate prompt, execution or reply. Confirm an unsent draft survives leaving the app and restarting without leaking into another chat.
- Deliver the signed experimental APK privately with its SHA-256, the source commit, concise installation instructions, test results and known issues. Distinguish emulator evidence from physical acceptance.

## Stop after beta.19

Defer attachments, multimedia, proactive inbox delivery, notifications, approval UI, automation, live activity dashboards, new offline AI work, broad redesign and public release qualification. Preserve those items for later review. Once the text-messaging trial is verified, stop and review it with the owner before expanding the scope.
