# Shared inbox: tabs and attachments

2026-11-28. Plan for item H1 of [remaining-plan.md](remaining-plan.md). Steps 1 to 4 are implemented, see Done. Steps 2 to 4 (a file attached to a message) follow ADR-035; the owner said to go on with all steps on 2026-11-28. The owner reported on 2026-11-30 that it works between the PC and the Mac.

## What the user sees

Shared inbox has two tabs under the heading: **Messages** and **Files**.

**Messages**

1. **New message** opens the composer: recipient, text, **Attach file**.
2. A chosen file shows as one line under the text with its name and size and a **Remove** button. Nothing is sent until **Send**.
3. The list shows text only: who, state, the text. A message with a file shows one compact line for it: name, size, state, and **Save as…** on the receiving device.

**Files**

1. **Send a file** (recipient, **Choose file**), and sharing with another account (receive code, grants) as today.
2. The history lists every file: sent alone or attached to a message. An attached file carries the note "Attached to a message".

The file is stored once. The message only points to it.

## What exists already

- `InboxScreen.kt` is one scrolling list: heading, two refresh buttons, the text composer, the file controls, grant cards, file cards, then "Recent text". This is the "too much at once" the owner reported.
- Text and files are two separate features end to end: `InboxPresenter` with `InboxRepository` (`SqlInbox`, table `inbox_local`), and `FileTransferPresenter` with `FileTransfers` (`DesktopFileTransfers`). The screen receives both states.
- On the server: `inbox_text` (V7, 16 KiB, expires after 7 days, at most 1000 per account) and `inbox_file` (V8, 64 MiB per file, 256 MiB per account, expires after 7 days), with separate services and routes.
- A file starts uploading as soon as it is chosen: `chooseFile(recipient)` opens the picker and queues the transfer. The transfer ID is created inside `DesktopFileTransfers.queueUpload`.
- A received file is downloaded only after **Save as…** (ADR-006).

## Step 1. Tabs (screens only)

No change to data, protocol or server.

- `:shared:ui`
  - `InboxScreen.kt`: keeps the heading and the tab row, and shows one of two lists. The chosen tab is screen state (`rememberSaveable`), not stored.
  - New `InboxMessages.kt`: the text composer and the message list, moved from `InboxScreen.kt`.
  - New `InboxFiles.kt`: the file controls, grants and file history, moved from `InboxScreen.kt`. `FileTransferPanel.kt` keeps the cards.
  - The tab row reuses the tab look the application already has, if one exists (to verify in Settings and Terminals); otherwise two `FilterChip`-like buttons in `WorkspaceControls`.
  - Each tab has its own refresh button, its own error and notice lines and its own composer button (**New message**, **Send a file**). The composer of one tab does not open the other.
  - A tab shows a count when something waits there: queued or failed messages on Messages; incoming files not saved yet on Files.
- The file recipient is chosen on the Files tab itself. Today it borrows the recipient of the text composer, which stops working once the composers are on different tabs. The choice stays in the screen; `FileIntent.Queue` already takes the recipient.
- `docs/design/DESIGN.md`: one paragraph on the tabs as a decided difference from the prototype. The prototype file itself is not changed in this step.
- Tests (`:shared:ui`): `InboxScreenTest` updated for the tabs; new cases: Files content is not on Messages and the reverse; the file recipient is chosen on Files; counts appear. `FileTransferUiTest` updated to open the Files tab.

## Steps 2 to 4. A file attached to a message (ADR-035, proposed)

### Decision in short

An attachment is a normal file transfer. The message carries its ID in a new optional field. Quotas, expiry, checksums, resumable upload, **Save as…** and receipts stay those of files (ADR-006).

- The server stores the reference and does not check that the file exists. The two are sent by separate queues, and either can arrive first.
- The receiving device looks the ID up among the files addressed to it. Found: the message shows the file line. Not found yet: "File on its way". Expired or revoked: "File no longer on the server". The text stays in every case.
- A message may have an empty text when it has a file. The client does not use this: a file sent alone goes under its file name as the text (review finding 1).
- One file per message.

### Step 2. Protocol and server

- `:shared:protocol`: `SendInboxText.fileId: String? = null`, `InboxText.fileId: String? = null`.
- Server: migration `V13__inbox_text_file.sql` adds `inbox_text.file_id UUID NULL`. `InboxService.send` accepts a blank text only with a file ID, and checks that the ID is a UUID.
- **Risk found:** the server keeps a hash of the request to detect a reused message ID, and it encodes defaults. Adding the field changes the hash of every message already stored, so a retry of an old queued message would be refused as "identifier was reused". The hash of a request without a file must be computed in the old form. A test covers a retry across the upgrade.
- **Risk found:** the HTTP layer of the server refuses unknown fields. A new client must not send `fileId` to an older server; the server is updated first, as in ADR-034. The client leaves the field out when there is no file, so plain text keeps working with an older server.
- Tests: send and pull with a file ID; blank text with and without it; retry of a stored request without a file; `test-restore.py` after V13.

### Step 3. Client data

- Local migration `20.sqm`: `inbox_local.file_id TEXT NULL`.
- `InboxRepository.queueText(recipient, text, fileId = null)`; `InboxItem.fileId`.
- `FileTransfers.queueUpload` returns the transfer ID, so the message can point to it.
- `FileTransferItem.attached: Boolean` for the note on the Files tab, taken from the local messages.
- Tests: a message with a file is stored, sent and received with its ID; an older message row reads as before.

### Step 4. Presentation and screens

- `InboxPresenter` gets the file transfers as an optional second dependency. `Attach(path)` and `Detach` keep the choice in the draft. `Send` queues the file first, then the message with its ID. If the message cannot be queued, the file is withdrawn.
- The desktop picker gets a mode that returns the chosen path instead of queueing at once.
- `InboxMessages.kt`: **Attach file**, the chosen-file line, the compact file line in a message with **Save as…**.
- `InboxFiles.kt`: the note "Attached to a message".
- Tests: presenter (order, failure of the second half, draft kept); UI (attach, remove, send enabled with a file and no text, file line states).

### Step 5. Review, then acceptance between PC and Mac

Independent review of steps 1 to 4. Then by hand: message with a file from PC to Mac and back; file arrives after the text; file revoked; both tabs show the same file.

## Open questions for the owner

1. Empty text with a file: allowed in this plan. The alternative is to send such a file from the Files tab only.
2. The prototype (`docs/design/prototype.html`) is not updated in this plan; DESIGN.md records the difference. Say if the prototype should get the tabs first.

## Not in this work

Several files per message; attachments to another account (sharing stays on Files with a receive code); previews of images; search in messages.

## Done

### Step 1 (2026-11-28)

- `InboxScreen.kt` keeps the heading, the tab row and the choice of tab; `InboxMessages.kt` and `InboxFiles.kt` hold the two lists. The tabs are `FilterChip`s with the tab role, as in Terminals.
- One button in the heading follows the tab: **New message** or **Send a file**; one **Refresh** next to the tabs refreshes the tab shown.
- A tab shows the count of what waits on it (queued or failed messages; incoming files not saved yet), or "!" when it has only an error. This keeps a file error visible while Messages is open.
- The file recipient is chosen on Files with the same picker as in the message composer (`RecipientPicker`); it no longer comes from the message composer.
- "Recent text" as a title is gone; the tab is the title. Files shows a note when there is no file yet.
- Tests: `InboxScreenTest` (2), `FileTransferUiTest` (2); `./release-checks.sh clients` passes.
- Not checked: the real application by hand.

### Step 2 (2026-11-28)

- `SendInboxText.fileId` and `InboxText.fileId`, both optional and never encoded when absent (`@EncodeDefault(NEVER)`). This settles both risks named in the plan without special cases: a message without a file is the same JSON as before, so its stored hash still matches and an older server still accepts it.
- Server: `V13__inbox_text_file.sql` (`inbox_text.file_id`), `InboxService.send` accepts a blank text only with a file ID and checks the ID is a UUID; the ID is part of the request hash, so a sent message cannot be pointed at another file.
- Test: `AccountSyncTest.aMessageNamesItsFileAndOlderRequestsKeepTheirHash`.

### Step 3 (2026-11-28)

- Local migration `20.sqm` (`inbox_local.file_id`); `InboxRepository.queueText(recipient, text, fileId)`; `InboxItem.fileId`; `FileTransfers.queueUpload` returns the transfer ID; `FileTransferItem.attached`.
- A received message is valid with an empty text only when it names a file; the ID must be a UUID.
- Tests: `DesktopFileTransferTest.aMessageCarriesItsFileWhichStaysAnOrdinaryTransfer` (two clients and a server: the message arrives before the file, then the file arrives as a normal transfer; survives a reopen). `DatabaseTest` writes its version 15 rows as that version stored them.

### Step 4 (2026-11-28)

- `InboxPresenter(repository, files)`: `Attach` and `Detach` keep the choice in the draft; `Send` queues the file, then the message naming it; if the message is refused the file is cancelled, and the draft and the choice stay.
- Desktop: the file picker has a mode that only puts the chosen path into the draft.
- Messages: **Attach file**, the line "Attached: <name>" with **Remove** (the name only, not the folder), sending enabled by a file alone; a message shows its file as one line with size, state and **Save as…**; an empty text shows no text box. Files: the note "Attached to a message".
- Tests: `InboxPresenterTest` (2 new), `InboxScreenTest.aMessageShowsItsFileAndTheComposerAttachesOne`.
- Checks: `test-postgres.py --clients` (59 server tests, none skipped), `./release-checks.sh clients`, `test-restore.py` after V13: all pass.
- Not checked: the real application between two computers. The server must be rebuilt (V13) before a client sends a message with a file.

### Step 5: review (2026-11-28)

Independent review of steps 1 to 4. No high finding. What was checked and found right: the request hash across the upgrade, server validation and access (the server never follows the file ID), V13 and migration 20, the wire format against an older server, cancellation during Send.

| # | Finding | Fix |
|---|---|---|
| 1 | A message with an empty text stops the text inbox of a device not yet updated: it refuses the page and never moves on, for 7 days | The client never sends an empty text: a file alone goes under its file name. Receiving an empty text with a file stays allowed |
| 2 | **Cancel queued send** left the file going out alone | Cancelling a waiting message withdraws its file. A message the server refuses stays for a retry, and its file is delivered; the comment now says so |
| 3 | A failed **Save as…** from a message showed only on Files | The file error also shows on Messages when a message carries a file |
| 4 | The file was copied before the text was checked | The text size is checked first |
| 5 | A message's file was matched by ID among all transfers | Only a transfer in the message's direction matches |
| 6 | "Not on this device yet" for a file that will never come | The line says the sender may have cancelled it |
| 7 | The plan said the file still goes when the message cannot be queued; the button said "Queue text" for a file | Plan corrected; the button reads "Queue text and file" |

Left as is: a new client against a server without V13 gets the message with a file refused (400) while the file is delivered; the server is updated first. A crash between queueing the file and the message sends the file alone.
Tests added: `InboxPresenterTest.cancellingAWaitingMessageWithdrawsItsFileAndAnOversizedTextCopiesNothing`; `InboxScreenTest` covers the direction rule and the error line.

### Owner report (2026-11-30)

The owner reported that this works between the PC and the Mac. The points of the acceptance list were not recorded one by one; see [M6D-B4.md](M6D-B4.md).
