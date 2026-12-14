# Signal Grove Messenger — experimental beta.19

The text milestone below documents build 133. The owner resumed P0 on 14 December. For current setup, media, alerts, server support and physical checks, see [Private messaging with Hermes and Kat](PRIVATE_MESSAGING_P0.md).

## Original text trial

The first milestone was a private Android text messenger for opening conversations, exchanging text and reconnecting reliably.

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

## Original stopping point before P0 resumed

Defer attachments, multimedia, proactive inbox delivery, notifications, approval UI, automation, live activity dashboards, new offline AI work, broad redesign and public release qualification. Preserve those items for later review. Once the text-messaging trial is verified, stop and review it with the owner before expanding the scope.

## Running the private trial

Use the signed experimental APK supplied by the maintainer. Check the SHA-256 against the accompanying checksum and install **Signal Grove Messenger** alongside Signal Grove. This is a development build with a separate app ID and signing certificate. It has no public update channel. Keep the existing app installed. A future Messenger update must use the same package and signer.

1. Connect the phone to the private network used by your Hermes server. In Messenger's **Settings**, enter the HTTPS API address and its bearer token. Enter just the token value. On Android 17, grant local network access when the private network requires it. Tap **Save & test connection**.
2. To continue an existing non-API chat, enter the private **Hermes Webapp URL** supplied by the server owner. Sign in through the browser, return to Messenger, and tap the profile that owns the chat. Check that its radio button is selected and the **Conversations** button appears. The server must support the shared-session protocol. A read-only dashboard alone cannot enable sending.
3. In **Conversations**, search by title or ID. Search covers the conversations loaded so far. Use **Load more** for older entries. Open a conversation and review the server, profile, title and session before opening live access. Chats without a verified writable route remain readable.
4. For a fresh thread, tap **New chat**. Send a short text and wait for its reply. After a disconnect, return to the thread and refresh. Use **Check delivery** if offered. An unknown result means the original message might have arrived. Inspect the original conversation before writing another message. Reviewing an unknown result does not send a message. On a VPN, the phone can show Wi-Fi and a connected VPN before it can actually reach Hermes. If reconnect stalls, open the VPN app, confirm the private connection, then return to Messenger and refresh.
5. Drafts stay in Messenger's encrypted app storage, separated by account and conversation. Imported message history is in the app-private database. The Hermes server processes messages. This trial makes no end-to-end encryption claim. Do not enter private credentials into chat or include them in diagnostics.

### Continue a chat started in Hermes

1. On the device where you started the chat, let any turn finish and save any unsent draft. Older Desktop sessions can have an exclusive writer even when they look idle. Close that chat on Desktop to release it. If Desktop keeps it open, exit Desktop normally after saving work. Keep the history.
2. In **Signal Grove Messenger → Conversations**, select the existing chat. Search by title or session ID. **Load more** adds older results to the search.
3. Check the title, session, Webapp address and profile. Scroll inside the confirmation panel if necessary. Tap **Open and reconnect this chat while I stay here**.
4. Wait for **Live in Hermes** and the message box. Type a follow-up there. **New chat** starts a separate conversation. If you are paging through history, tap **Latest messages** to return to the composer.

A deliberate open loads the latest saved conversation and follows new activity. Older live events can be skipped. Automatic reconnects within that view try to pick up at the last verified event. After an unverified attachment, check Hermes first, then use **Reconnect** to review a fresh opening.

**If Hermes couldn’t take over the chat**, wait for work to finish and close the chat in the app holding it. Tap **Reconnect** in Messenger, check the identity again and open the same conversation. You can still open other available chats while Desktop holds this one.

**If an earlier opening needs review**, look at the session ID on the card. It can refer to a different chat on the same profile. Check that session in Hermes first. Once you know what happened, tap **Review uncertainty**, check the server, profile and chat, acknowledge the inspection and tap **Confirm**. This records your review locally. It never reopens the previous chat, sends a prompt or marks a message delivered. Review your selected chat separately to open it.

**If a message has an unknown outcome**, use **Check delivery** and inspect the original history before considering another send. Opening a chat and delivering a message have separate receipts.

### Build and test

Pass `-PsignalGroveMessenger=true` to Gradle for the isolated package. Use a separate output directory and the same private development signing key across upgrades. Run `:app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest :app:lint`. Omitting the property builds the regular app.

Run `MessengerUiTest` only on a disposable Android emulator with an empty Messenger installation. For the separate process test, run `MessengerProcessTest#prime` with the instrumentation argument `-e messengerProcess prime`, force-stop the Messenger package, verify it has no process, then run `MessengerProcessTest#verify` with `-e messengerProcess verify`. Both phases must pass. The second phase checks the new process start time and removes its synthetic data.

See [validation evidence](VALIDATION.md) for the distinction between synthetic checks and live phone acceptance.
