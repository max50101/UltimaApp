# Key store on macOS

2026-11-29. Plan for item H2 of [remaining-plan.md](remaining-plan.md), following ADR-036 (proposed). Steps 2 and 3 are implemented, see Done; the owner said on 2026-11-29 to write the code before the check on the Mac. Step 1 (the check on the owner's Mac) is still open and decides whether the mechanism stays.

## What the user sees

On a Mac, Ultima keeps the sign-in after a restart, as on Linux. Pairing no longer needs "this session only", and the Mac is connected again when the application starts. When the Keychain cannot be used, the application says so and offers the session-only choice, as today. The key is never written to a file.

## What exists already

- `CredentialStore` (`:shared:domain`, `Sync.kt`): `read`, `write`, `remove` by a key string. The only implementation is `LinuxCredentials` (`:platform:desktop`), which runs `/usr/bin/secret-tool` and passes the secret through standard input.
- `DesktopSessionFactory` constructs `LinuxCredentials()` on every platform. On a Mac `secret-tool` does not exist, so every call answers "unavailable".
- `SqlServerSync` calls the store in four places: read at reconnect, write at pairing, remove at disconnect and logout. The key is `endpoint|accountId|deviceId`; the secret is 64 hexadecimal characters.
- The platform is already chosen by `os.name` for the timer clock (`desktopTimerClock()` in `MacTimerClock.kt`).
- The Mac test bundle is unsigned and runs with the Java installed on the Mac (`ultima.command`). The process that would call the Keychain is `java`, not an application of its own.
- JNA is already on the classpath through `pty4j`. No new dependency is needed for either mechanism.

## Decision in short (ADR-036)

`MacCredentials` runs `/usr/bin/security`, the tool macOS ships, as `LinuxCredentials` runs `secret-tool`.

- **Write:** `security -i` reads commands from standard input. The command `add-generic-password -U …  -w <secret>` is written there, so the secret is never an argument of a process and other processes cannot see it. After writing, the item is read back and compared; the result of the write is the result of that comparison.
- **Read:** `security find-generic-password -s <service> -a <account> -w` prints the secret to standard output. Accepted only when it is 64 hexadecimal characters.
- **Remove:** `security delete-generic-password -s <service> -a <account>`. An item that is already absent counts as removed.
- **Names:** service `app.ultima.device`; account is the SHA-256 of the key string in hexadecimal. The key string contains `|`, `:` and `/`; hashing it keeps everything written to `security -i` inside `[0-9a-f]`, so nothing needs quoting and nothing typed by a user or sent by a server can become a second command. `write` refuses a secret that is not 64 hexadecimal characters for the same reason.
- **No plaintext fallback.** Tool missing, Keychain locked and not unlocked, access denied, timeout: the call answers "unavailable", as on Linux.

Who can read the item: any program the user runs can call `security` and read it without a prompt while the login Keychain is unlocked. This is the same level as on Linux, where any program of the user can call `secret-tool`.

### Fallback: Security framework through JNA

If step 1 shows that `security -i` does not take commands from a pipe, or does not keep the secret off the process list, the adapter calls `SecItemAdd`, `SecItemCopyMatching` and `SecItemDelete` through JNA instead. Known costs: more code with native memory to manage; the Keychain ties access to the calling program, which here is the installed `java`, so every Java program gets the same access and a Java update may bring a prompt. The step 1 check would be repeated for this path before it is written.

## Step 1. Check on the Mac (owner, about 5 minutes)

Run in Terminal on the Mac. The value is a made-up test value, not a real key.

```bash
printf 'add-generic-password -U -s app.ultima.test -a 0123abcd -l Ultima -w %s\n' abababababababababababababababababababababababababababababababab | /usr/bin/security -i; echo "write exit=$?"
```

```bash
/usr/bin/security find-generic-password -s app.ultima.test -a 0123abcd -w; echo "read exit=$?"
```

```bash
/usr/bin/security delete-generic-password -s app.ultima.test -a 0123abcd >/dev/null; echo "delete exit=$?"
```

```bash
/usr/bin/security find-generic-password -s app.ultima.test -a 0123abcd -w; echo "read after delete exit=$?"
```

Expected: the second command prints `abab…ab` and `read exit=0`; the last prints an error and a non-zero exit (44 on the versions known to the author). To report back:

1. The four outputs, and the macOS version (`sw_vers`).
2. Whether any dialog appeared (password, "allow access"), and at which command.
3. Whether the write command's exit code was 0. It does not matter for the design (the adapter reads back), but it is recorded.

Not checked by these commands, to try once the build exists: start from `ultima.command` and from a double-click; behaviour after the Mac was locked and unlocked; behaviour with the login Keychain locked by hand in Keychain Access.

## Step 2. Adapter (`:platform:desktop`)

- New `MacCredentials.kt`: `class MacCredentials(tool: Path = /usr/bin/security) : CredentialStore`, with the rules above. Bounded wait on every call, the tool's error output discarded, at most 1024 bytes read, as in `LinuxCredentials`. The wait is longer than the 5 seconds on Linux if step 1 shows an unlock dialog can appear; the number is set from that evidence.
- In the same file: `fun desktopCredentials(): CredentialStore`, choosing by `os.name` the way `desktopTimerClock()` does.
- `DesktopSessionFactory.kt`: `LinuxCredentials()` becomes `desktopCredentials()`. No other production file changes.
- Tests (`:platform:desktop`, new `MacCredentialsTest`), with a small script standing in for the tool, as the existing platform tests do for other tools:
  - the secret is written to standard input and is not among the arguments;
  - the account is the hash of the key, and a key with `|`, spaces, quotes or a line break never reaches standard input;
  - a secret of another shape is refused without starting the tool;
  - write answers false when the read-back differs; read rejects output of another shape;
  - remove of an absent item answers true; a missing tool, a non-zero exit and a timeout answer "unavailable".
- The tests run on Linux. They prove what the adapter sends, not what the Keychain does; that is step 4.

## Step 3. Texts

- `kmp/apps/desktop/src/mac/README.txt`: sign-in is kept in the Keychain; remove the advice to choose "this session only".
- `README.md`: the capability row "Keeping the device signed in" and the macOS paragraph.
- The message shown when the store is unavailable says "unlock the OS keyring"; it fits both systems and stays.

## Step 4. Review, then acceptance on the Mac

Independent review of steps 2 and 3. Then on the Mac, with a new bundle: pair without "this session only"; quit and start again, the Mac is connected without joining; join again with the account ID (ADR-034) replaces the stored key; disconnect removes the item (check in Keychain Access); `ps` during pairing shows no secret.

## Risks

- **`security -i` from a pipe is not verified.** Step 1 exists for this. Nothing is written before it.
- **A dialog at first use.** If macOS asks to allow access or to unlock, a short wait would report "unavailable" while the dialog is open. The wait is chosen in step 2 from what step 1 shows.
- **Older items.** None exist: no build has stored a key on a Mac.
- **Not a signed application.** The decision does not depend on signing. A signed build later may move to the Security framework with its own access group; that would be a new decision.

## Not in this work

Focus on macOS (H3), notifications and open at login on macOS, a signed installer, iCloud Keychain.

## New files expected

| File | Purpose |
|---|---|
| `kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/MacCredentials.kt` | The Keychain store for macOS and the choice of store by platform |
| `kmp/platform/desktop/src/test/kotlin/app/ultima/platform/desktop/MacCredentialsTest.kt` | What the adapter sends to the tool and how it reads the answers |

## Done

### Steps 2 and 3 (2026-11-29)

- `MacCredentials.kt`: the store and `desktopCredentials()`; `DesktopSessionFactory` uses the latter. The wait is 30 seconds on macOS, because an unlock or access dialog may appear; to confirm on the Mac.
- A write is sent as one line to `security -i` and counts only when the item reads back equal. Remove accepts exit 0 and exit 44 (item not found).
- `MacCredentialsTest` (7 tests) with a script standing in for the tool.
- Texts: the Mac bundle's `README.txt` and three places in `README.md`.
- Not checked: anything on a Mac. Step 1 and step 4 are open. If `security -i` does not take a command from a pipe, a write answers false and the application says the OS credential storage is unavailable; nothing is stored anywhere else.

### Review of steps 2 and 3 (2026-11-29)

Independent review, no high finding. Found right: no second command can be injected, the secret is in no argument, message or log, no plaintext fallback, callers degrade as before. The reviewer is fairly sure, not certain, that `security -i` reads a piped command and ends at its end; step 1 stays the proof.

| # | Finding | Fix |
|---|---|---|
| 1 | A write that succeeded but could not be read back left the key in the Keychain while the user was told it is held only in memory | An item that cannot be confirmed is removed again |
| 2 | The wait of up to 30 seconds could not be cancelled and holds the sync gate | The wait is interruptible; cancelling the caller ends the tool |
| 3 | Short real timeouts in the tests could fail on a loaded machine | The tests wait 20 seconds; only the hanging-tool cases use a short wait |

Left as is: `read` does not tell a timeout or a refusal from "no item", so a start with a locked Keychain stays offline without a message, as on Linux. With an unlock dialog left open, sync calls wait up to 30 seconds (a write up to 60). After a timeout the dialog may stay on screen and do nothing.


### Owner report (2026-11-29)

The owner built the Mac bundle, ran it on the Mac and reported that everything works. The report was given in one sentence: which browsers were tried, whether macOS showed a dialog and the output of the step 1 commands were not recorded.
