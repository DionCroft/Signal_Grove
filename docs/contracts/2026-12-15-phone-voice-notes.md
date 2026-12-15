# Private voice notes in Messages

A compatible shared Hermes conversation can accept an audio attachment. Open the attachment menu and choose **Record a voice note**. Microphone permission by itself starts nothing. Tap Record, speak and stop, then listen to the preview. Leaving the app while recording discards that take.

## Choose what to send

- **Text only** — Type or edit the transcript and use **Use text and discard audio**. The recording is discarded. The text joins the current draft.
- **Voice only** — Leave the draft and transcript blank, then choose **Add voice only**.
- **Both** — Add a transcript or keep an existing caption and choose **Add voice and text to draft**. The caption can still be edited.

Review the destination and press Send separately. The recording can be up to two minutes or 2 MiB, whichever limit comes first. Audio uploads require server support. A successful upload does not establish that the selected model understood the sound.

## Optional transcription on the phone

In the full app, open **Quick Capture → Record a voice note** and install or import the English speech pack there. The existing install path verifies its size and SHA-256. Returning to Messages never starts a download. The separate experimental Messenger package omits this engine.

For a short recording, tap **Transcribe on this phone** while the transcript is empty. The app uses Vosk on the device and returns editable text. Recognition never sends the audio, contacts a speech service, starts the microphone or saves a second copy in Quick Capture. Check the words before adding them to your draft. Editing the field, switching takes or leaving the review cancels pending recognition. Manual transcripts remain available without a pack.

This path accepts only a finished app recording in a local mono AAC-LC M4A container at 44.1 kHz. It checks the declared duration and decoded samples against a 20 second limit, then resamples to 16 kHz. Encoder padding near the boundary can put a clip over the limit. It rejects an overlong clip as a whole. Temporary PCM buffers are cleared after the attempt. The original note remains available for review on failure.

## Incoming voice

**Hermes voice reply** checks the status of one completed reply. Generate a note only after reviewing that request. Playback requires a separate tap. The text stays in the conversation. After a lost acknowledgement, check the same status before doing anything else. A server-generated voice, a phone microphone recording and local Kokoro playback are separate features. The speech pack transcribes a recording and does not synthesize replies.

## Reproduce the isolated checks

Use a disposable x86_64 test emulator, synthetic files and matching full debug and instrumentation APKs. Run `MessengerOfflineTranscriptTest`, `local.VoiceNotePcmDeviceTest`, `MessengerVoiceProgressTest`, `MessengerAudioControlsTest`, `MessengerMixedExchangeTest` and the two `CanonicalViewerUiTest` methods beginning with `replyVoice`. The standard tests include missing and malformed inputs, cancellation, replacing a take, editing, rejected sibling data and recovering an unconfirmed voice request.

The optional model case needs a new 32-character lowercase hex run ID per device. In the debug app’s private `no_backup/synthetic-note-<id>/` directory, stage only the verified `vosk-model-small-en-us-0.15.zip` from [the language pack manifest](../../app/src/main/java/org/hermesmobile/app/local/MediaCaptureModels.kt) and a synthetic `synthetic.m4a` in the format above. The sample reads “Please open the green window. The little garden has seven flowers.” Use Airplane mode and independently check for no default network before and after the case. Supply `voiceNoteModelRun=<id>` to `MessengerOfflineTranscriptTest#localRecognizerNeedsTheVerifiedPackAndNeverReadsTheNetwork`. Restore the original network settings afterward.

On Android 8 and 17, each guest passed 18 focused cases and separately ran the optional model case with networking disconnected. The actual decoder and recognizer recovered the required words from both sentences, and the input hash stayed unchanged. Both virtual networks were restored. Preparation attempts with incomplete guest files stopped at hash verification. The Android 8 guest needed its own Settings switch to enter Airplane mode. The 1,633 JVM tests passed. This evidence covers synthetic speech and synthetic Hermes reply media. Physical microphone quality, live p239 delivery and Bluetooth routing still need verification.
