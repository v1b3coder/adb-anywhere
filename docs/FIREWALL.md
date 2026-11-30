# adb-anywhere — Firewall design

Status: v1 implemented
Date: 2026-11-10
Scope: the relay every developer connection goes through, the built-in denies, the
IP allowlist, the foreground-app allowlist, call policy with custom filters and the
audit log

## 1. Goal

The relay sits between developer machines and the custom `adbd`, on every install
and in every state that exposes anything:

- `adbd` listens only on `127.0.0.1:<loopbackPort>`. It has no other listener.
- The app accepts TCP on `<vpn-ip>:<vpnPort>` and tunnels the ADB byte stream to
  the daemon's TLS listener on `127.0.0.1:<loopbackPort>` (`DESIGN.md` D20).
- The relay parses the ADB framing far enough to apply the built-in denies and
  three opt-in modules: IP allowlist, foreground-app allowlist and call policy. It
  records an audit log.

There is no mode to enable and no second path: the relay is the only endpoint a
developer machine can reach, and the Firewall tab is always present.

Non-goals:

- A general-purpose firewall for other apps.
- A replacement for the VPN ACL. The VPN ACL remains the outer boundary.
- TLS ADB, USB ADB, vsock ADB.
- Root or a sandbox for `shell`. The daemon still runs as `shell`.
- Filtering the app's own loopback channel.

## 2. Data path

| State | `adbd` listens on | App listens on | Developer machine connects to |
|---|---|---|---|
| running | TLS `127.0.0.1:<loopback>` only | `<vpn-ip>:<vpn-port>` | app relay, which tunnels to `adbd` loopback |
| paused | TLS `127.0.0.1:<loopback>` only | nothing | nothing until Resume |

The relay is byte-transparent at the ADB layer. It never authenticates a
developer, never signs a token and never rewrites ADB payloads. ADB key
authentication stays end-to-end between the developer machine and `adbd`.

The hop from the relay to `adbd` is TLS. The developer's first `A_CNXN` opens it:
the relay forwards that frame, consumes the daemon's `A_STLS`, completes the TLS
handshake with the app's daemon key and the pinned server key, and then relays
every further frame inside TLS. The daemon runs ADB key auth inside the tunnel,
so the developer signs the daemon's token. A process that holds the loopback
port without the pinned key fails the handshake, and the session is closed.

The app's own channel is unchanged: it still connects directly to
`127.0.0.1:<loopbackPort>` with the app key and is never filtered by the
firewall. That channel is how the app deploys the daemon, rewrites keys and runs
its own shell commands.

## 3. Where the relay lives

The requested design puts the TCP listener and relay in the app. The alternative is a
focused `adbd` patch with a policy socket back to the app. This document proposes
the app-side relay for the first version and records the trade-off.

**Decision:** the first implementation is the app-side Kotlin relay. It is revisited
only if throughput or protocol correctness becomes a problem; the parser stays small
because it reads framing, not service semantics.

| Option | Pros | Cons |
|---|---|---|
| App-side Kotlin relay | No C++ change; UI, prompts and audit share one process; fastest iteration; no new failure mode in `adbd` | Reimplements the ADB frame parser in Kotlin; lower throughput than C++; protocol bugs are app bugs |
| `adbd` patch + policy socket | Reuses the AOSP parser; best throughput; follows `adbd/AGENTS.md`; policy decisions still in the app | C++ work; new IPC; harder to iterate; `adbd` becomes policy-aware |
| Hybrid: app accepts TCP, `adbd` parses services | App owns connection/IP/foreground gates; `adbd` owns service/path parsing | Two components, two failure domains, still C++ work |

The relay needs only the 24-byte ADB header, `A_OPEN` service strings, sync
frames and shell-v2 packets. It does not need the auth, TLS, USB, vsock or mDNS
code. That is a small parser, not a second ADB implementation. If the parser grows
into payload rewriting or service emulation, it belongs in `adbd` as a focused patch
instead.

## 4. Components

| Component | Process | Responsibility |
|---|---|---|
| `FirewallProxy` | app, `ControlService` | Bind, accept, relay, enforce connection-level policy, own sessions |
| `AdbFrameCodec` | app | Read/write the 24-byte header and bounded payloads |
| `CallParser` | app | Normalize an `A_OPEN` service string into an `AdbCall` |
| `SyncParser` | app | Track `sync:` frame state per stream and extract paths |
| `CallRules` | app | Evaluate normalized calls against stored rules |
| `IpAllowlist` | app | Parse and match IPv4 addresses and CIDR ranges |
| `ForegroundAppMonitor` | app | Track the resumed package with `UsageStatsManager` |
| `AuditLog` | app | Bounded JSONL log and in-memory ring |
| `FirewallState` | app | Publish listener, sessions, prompts and errors to the UI |
| `FirewallScreen` | app UI | Status, modules, rules, audit |
| `CallPromptOverlay` | app UI | Non-modal floating card above the current app |
| `CallPromptActivity` | app UI | Fallback dialog when the overlay permission is missing |
| `RuleEditor` | app UI | Custom filter editor |

## 5. Module: IP allowlist

- Stored as a list of IPv4 addresses and CIDR ranges. A single address is
  `a.b.c.d/32`. IPv6 is out of scope for the first version because the app's
  endpoint selection is IPv4-only (`Endpoint.isUsableIpv4`).
- Checked immediately after `accept()`, before any ADB byte is read. A peer
  outside the list is closed at once; there is no prompt and no ADB error text.
  The audit log records `ip_denied` with the peer address.
- The allowlist is only active when its own switch is on. When it is on and the
  list is empty, all external connections are denied. The UI disables the switch
  while the list is empty and shows a warning if an older config is enabled with
  no addresses.
- Each entry records the last time it accepted a connection. Overlapping ranges all
  record the same connection. The UI shows the age as `2 hours ago` or `never`.
- The peer address is the VPN source address. A NAT or a VPN that rewrites source
  addresses must whitelist the rewritten address. This is documented in the UI.
- The relay accepts only a peer whose replies the phone routes into the tunnel:
  the longest VPN route that contains the peer must be more specific than every
  directly connected non-VPN subnet that contains it. Binding the VPN address
  does not stop a LAN host from addressing it, but such a host never completes
  the TCP handshake through the tunnel, and a LAN source is rejected
  (`ip_denied`, "not routed through the VPN"). This check runs whether or not
  the allowlist is on.
- The relay rejects loopback, link-local and the phone's own VPN address as peers.
  A local app that connects to the VPN address has the VPN address as its source;
  the only legitimate local client is the app's own loopback channel, which the
  firewall does not touch.

## 6. Module: foreground-app allowlist

- The user selects one or more launcher packages. ADB is available only while the
  resumed package is in that set.
- The list is built from `PackageManager.queryIntentActivities` with
  `ACTION_MAIN` + `CATEGORY_LAUNCHER`, deduplicated by package, with label,
  icon and package name. The manifest adds a `<queries>` element for that intent so
  Android 11+ package visibility returns launcher apps. The UI is a searchable picker
  (modal sheet with a search field and a `LazyColumn`), not a plain dropdown,
  because the list is long.
- The current foreground package comes from `UsageStatsManager.queryEvents` with
  `ACTIVITY_RESUMED` / `ACTIVITY_PAUSED`, reading the last resumed package, but
  skipping a resume of the app's own approval dialog.
  `PACKAGE_USAGE_STATS` is an appop, not a runtime permission; the manifest
  declares it and the app grants it with
  `appops set <package> GET_USAGE_STATS allow` through its own shell, or sends the
  user to Settings → Special app access → Usage access. The UI disables the
  switch while the appop is missing and says why; the monitor also clears the
  foreground when the appop is revoked, so the module fails closed. Work-profile
  apps are out of scope for the first version.
- ADB Anywhere itself appears in the picker and can be allowlisted like any other
  app, so external ADB keeps working while its own UI is in the foreground. Picking
  it opens a confirmation that this is the weakest choice, because it covers every
  screen of the app, not only the audit log.
- The approval dialog is not a foreground app. A resumed `CallPromptActivity`
  leaves the previous package in place, so a call that raises the dialog cannot
  make the app allowlist pass by itself. A visible prompt is still exempt from the
  app check, so answering it does not close the call.
- The relay checks the package at `accept()` and again at `A_OPEN`. The first
  check closes a connection whose target app is not foreground before any ADB
  handshake; the second closes a connection whose target app lost the foreground
  while the handshake was in progress.
- Screen off or keyguard locked means no foreground app: external calls are denied.
  Settings → Display → *Keep the screen on* keeps the display awake while the app is
  open, so the display timeout does not lock the phone and this denial does not fire
  on its own. It is a window flag on the app's own activity: it ends when the user
  leaves the app, and it never overrides the power button or a manual lock.
- The package is sampled at `A_OPEN` time. A prompt captures the package that was
  resumed when the call arrived, not the package that is resumed when the user
  answers. The app check is exempt while a prompt is visible, otherwise the act of
  answering the prompt would close the call. The captured package remains the basis
  for the decision for the lifetime of that prompt.
- The monitor polls every 1 s while an external session or a prompt exists, and every
  5 s otherwise. The relay never polls on the main thread.
- A pending prompt defers the close only for its own connection: when the grace
  timer fires, connections without a visible prompt close at once, and a
  connection with one is re-checked when its prompt ends. Another peer's prompts
  cannot keep a session open.
- On a foreground change away from the allowed set, the relay starts a grace timer
  (default 15 s, configurable, `0` means immediate). If the target app returns
  before it expires, nothing happens; otherwise the relay closes live sessions.
  New connections and new `A_OPEN`s are denied immediately while the target app
  is not foreground; the timer only delays closing live sessions. While a prompt
  is pending, the relay suspends the timer and keeps the captured package as the
  basis for the decision; otherwise answering the prompt would trip the rule.
- The module is advisory with respect to Android's own app lifecycle: a package can
  be "resumed" while a system dialog is on top. The relay treats the last resumed
  activity as the foreground app, which is the same signal app blockers use. The
  one exception is the app's own approval dialog, which is skipped.
- Each app entry records the last time a connection passed the app check while that
  app was foreground. The UI shows the age as `2 hours ago` or `never`.

## 7. Module: call policy

### 7.1 What an ADB call is

ADB is a multiplexed byte stream over one TCP connection. The unit that maps to
"a call" is `A_OPEN` plus its service string. The relay parses the framing, not
the service's own payload semantics.

| Message | Direction | Meaning | Relay use |
|---|---|---|---|
| `A_CNXN` | both | version, maxdata, banner/features | Audit only |
| `A_AUTH` | both | token, signature, public key | Optional key fingerprint |
| `A_OPEN` | client → device | local id, send buffer, service string | **Policy decision point** |
| `A_OPEN` | device → client | `adb reverse` connection to the host | Forward; tracked once the host accepts it |
| `A_OKAY` | both | stream accepted / delayed-ack credit | Binds the device id to the stream; a retired device id never binds again |
| `A_WRTE` | both | stream data | Forward, parse for `sync:` and shell-v2 |
| `A_CLSE` | both | stream closed | Close both sides, audit |
| `A_STLS` | both | TLS upgrade | Reject: plain ADB only |

A denied `A_OPEN` is answered with `A_CLSE(0, client-local-id)`, which is the
same close a device sends for an unknown service. The relay does not forward the
`A_OPEN` upstream.

Stream identity rules (I17):

- A client `A_CLSE` before the device's `A_OKAY` is not forwarded: adbd ignores a
  close without its id and keeps its stream open. The stream stays as a
  tombstone, its id cannot be reused (a reuse closes the connection), and when
  the device's `A_OKAY` arrives the relay sends `A_CLSE` for it.
- A device id that belonged to a closed stream is retired; a late `A_OKAY`
  naming it never binds a new stream that reuses the client id.
- A device-opened stream (`adb reverse`) is tracked by both ids once the host
  answers it with `A_OKAY(host-id, device-id)`. Only a device id the device
  opened can be accepted, and a host id that a forward stream uses cannot. Its
  data goes to the phone-side socket of the reverse listener, not to a service,
  so it carries no call policy; `reverse:forward` itself is policed at `A_OPEN`.
- A service string with a NUL inside is denied (`builtin:nul`), except
  `abb_exec:`, which separates its arguments with NUL: adbd ends the name at
  the NUL, so the relay would judge more than adbd runs.

### 7.2 Parsing depth per service

| Service string | Fields the relay extracts | Limit |
|---|---|---|
| `shell:<cmd>` | `command`, shell-lexed `argv[]`, `interactive`, `metacharacters` | Shell syntax is not interpreted |
| `shell,v2,raw:<cmd>` | same, plus shell-v2 stdin packets | Stdin after `OPEN` is opaque |
| `exec:<cmd>` | `command`, `argv[]` | Same as shell |
| `abb_exec:<argv\0...>` | NUL-separated `argv[]` | Used by `adb install` / `uninstall` |
| `sync:` | v1 and v2 `direction`, `path`, `mode`, `size` from sync frames | File contents are opaque |
| `tcp:<port>`, `tcp:<host>:<port>` | `port`, `host` | Device port for `adb forward`; adbd connects to loopback only |
| `reverse:forward:<remote>;<local>` | `remote`, `local` specs | adbd binds the device side to `127.0.0.1` only |
| `framebuffer:` | none | Screen stream is opaque |
| `jdwp:<pid>` | `pid` | Daemon rejects it |
| `root:`, `remount:`, `reboot:`, `usb:`, `tcpip:` | none | Daemon rejects them |
| `abb:`, `restore:`, `disable-verity:`, `enable-verity:` | none | Daemon rejects them |
| unknown | raw service string | Deny by default |

`adb install` uses `abb_exec:package install ...` with a NUL-separated argv on
modern `adb`. `adb push` and `adb pull` use `sync:` with `SEND` and `RECV` frames.
`adb shell <cmd>` uses `shell:` or `shell,v2,raw:<cmd>`. `adb shell` with no
command uses `shell:` and is an interactive session.

Examples:

| `adb` command | `A_OPEN` service string | Normalized |
|---|---|---|
| `adb shell ls /sdcard` | `shell:ls /sdcard` | shell, `argv=["ls","/sdcard"]` |
| `adb shell` | `shell:` | shell, interactive |
| `adb exec-out screencap -p` | `exec:screencap -p` | exec, `argv=["screencap","-p"]` |
| `adb install app.apk` | `abb_exec:package␀install␀...` | abb_exec, `argv=["package","install",...]` |
| `adb push app.apk /data/local/tmp/` | `sync:` then `SEND` | sync, SEND, path |
| `adb pull /sdcard/x` | `sync:` then `RECV` | sync, RECV, path |
| `adb forward tcp:1234 tcp:5678` | `tcp:5678` | tcp, port 5678 |
| `adb reverse tcp:8080 tcp:8080` | `reverse:forward:tcp:8080;tcp:8080` | reverse, specs |
| `adb logcat` | `shell:logcat` | shell, `argv=["logcat"]` |
| `adb shell "ls; rm -rf /sdcard"` | `shell:ls; rm -rf /sdcard` | shell, metacharacters |

### 7.3 Normalized call

```kotlin
data class AdbCall(
    val service: String,          // shell, exec, sync, tcp, reverse, abb_exec, ...
    val raw: String,              // exact OPEN payload
    val fields: Map<String, String>,
    val argv: List<String>?,      // shell, exec, abb_exec
    val path: String?,            // sync
    val direction: String?,       // SEND or RECV
    val port: Int?,               // tcp
    val interactive: Boolean,      // shell with no command
    val metacharacters: Boolean,   // ; | & < > ( ) $ ` \n * ? [ ] { } ~
)
```

Shell commands are tokenized with a small POSIX-like lexer that understands
single quotes, double quotes and backslash escapes. It does not expand variables,
globs or command substitutions. `metacharacters` is set when the raw command
contains shell operators outside quotes; those calls are treated as raw shell, not as
a normal argv match.

A shell binary with no script (`shell:sh`, `exec:sh -i`, `shell:toybox sh`) reads
its commands from stdin, so it is the same full shell as an empty `shell:` and is
parsed as `interactive`.

`sync:` is parsed as a byte stream per stream (`SyncStream`). ADB `A_WRTE` frame
boundaries do not line up with sync requests: `adb push` of small files writes
`SEND`, `DATA` and `DONE` at once, and a request can be split across frames.

- Every request that carries a path (`STAT`, `LIST`, `SEND`, `RECV` and the v2
  `STA2`, `LST2`, `LIS2`, `SND2`, `RCV2`) is reported, however the frames pack
  them, and evaluated before the frame that completes it is forwarded.
- The v2 setup messages (`SND2` mode and flags, `RCV2` flags) are consumed.
- `DATA` chunks are skipped by their exact length (at most 64 KiB) without
  inspection; bytes inside file data are never read as requests. `DONE` ends
  the data phase.
- `QUIT` ends the stream. An unknown request, a chunk outside a data phase, an
  oversized chunk or anything after `QUIT` is malformed: the stream is closed.
- A `SEND` v1 path drops its `,mode` suffix before matching.
- A path is decoded strictly: a NUL or bytes that are not UTF-8 make the stream
  malformed. adbd uses the path as a C string, so `/protected/key\0/../..` would
  open the key while the relay judged `/`.
- `path` is the normalized lexical path (`//`, `/./` and `..` resolved), and the
  built-in protection, every user rule, the prompt and the audit see that one
  value; `raw_path` keeps what the client sent when it differs. A relative path
  is denied (`builtin:relative-path`): adbd resolves it against a working
  directory the relay cannot see. Symlinks are not resolved; the UI labels path
  rules as advisory.

### 7.4 Rules

A rule is an ordered predicate over a normalized call:

```kotlin
data class CallRule(
    val id: String,
    val action: Action,          // ALLOW or DENY
    val service: String,         // exact, or "*"
    val predicates: List<Predicate>,
    val note: String,
    val createdAt: Long,
    val lastUsed: Long,          // last call this rule matched, 0 if never
    val rawShell: Boolean,       // no-metacharacter prefix capability
    val original: AdbCall?,       // kept so the editor can reopen the call
)

sealed interface Predicate {
    data class Exact(val field: String, val value: String) : Predicate
    data class Prefix(val field: String, val value: String) : Predicate
    data class Glob(val field: String, val pattern: String) : Predicate
    data class AnyValue(val field: String) : Predicate
}
```

A rule with `rawShell = true` and a `Prefix` predicate on `command` (or `raw`)
is a no-metacharacter prefix capability. It matches only when the call has no
top-level shell operators; the prefix is the authority and the remaining argv
tokens are not predicates. A call with `&&`, `;`, `|`, `$()` or redirections is
matched only by an exact rule (every field fixed, including
`metacharacters = true`). Quoted `sh -c '...'` has no top-level operators, so the
prefix capability still matches it and the quoted script runs as the app's UID.

A `Prefix` on `command` or `raw` covers whole words: `run-as com.foo` matches
`run-as com.foo id`, never `run-as com.foobar id`. A prefix that ends in a space
or `:` already ends a word. Other fields keep a plain string prefix.

A call the parser truncated (more than 32 fields or a value over 512 characters)
is never matched by an `ALLOW` rule with field predicates: the predicates would
compare only the kept part and admit whatever followed the cut. A `DENY` rule
still matches, and a service-wide allow (no field predicates) does too.

Evaluation is first match wins. A rule with fewer predicates is broader; a rule
with no predicates matches every call of its service. The editor warns before
saving a rule that matches every call of a service. The rule list is ordered and
the UI supports move up, move down and delete. Each rule records the last time it
matched a call, whether the action was allow or deny; the UI shows the age as
`2 hours ago` or `never`. Editing a rule keeps that timestamp.

Built-in rules, before user rules and before the call-policy switch:

1. Deny every service the patched `adbd` rejects (`jdwp:`, `root:`, `remount:`,
   `reboot:`, `usb:`, `tcpip:`, `abb:`, `backup:`, `restore:`, `disable-verity:`,
   `enable-verity:`, `dev-raw:` and the test services).
1a. Deny `tcp:` to the app's own ports and 5555, and a `tcp:` port that does not
   parse: a peer limited by the call policy must not reach adbd past the relay.
1b. Deny sync paths under the daemon directory after lexical normalization
   (`//`, `/./`, `..`): a limited peer must not rewrite the daemon's key files or
   scripts. Symlinks are not resolved, so this is advisory like every path rule.
2. An interactive `shell:` / `shell,v2:` with no command is a capability. It
   prompts unless the user has created an explicit interactive-shell rule; when
   prompts are disabled it is denied. That rule allows the session as a whole, not
   individual commands; it is labelled "full shell, not filtered" in the UI.
3. Deny any `A_STLS`.

The four built-in denies (1, 1a, 1b and a malformed or relative path) hold even
when call policy is off: nothing legitimate needs an unsupported service, the app's
own ports, a relative sync path or a write into the daemon's directory. Everything
else is allowed while call policy is off, and the IP and app allowlists still apply.

When no rule matches and call policy is on, the default is a prompt. When prompts
are disabled, the default is deny. The default is never allow. A matching `ALLOW` or
`DENY` rule never prompts; the prompt is only for an unmatched call.

### 7.5 Prompt flow

1. The relay parses `A_OPEN` and evaluates the rules.
2. No rule matches: the stream is held. The relay does not forward `A_OPEN`
   upstream yet.
3. If the app can draw overlays (`SYSTEM_ALERT_WINDOW`), a non-modal floating
   card appears above the current app, whether or not ADB Anywhere is foreground.
   The card shows the call and offers only **Review** and **Block**: it is itself
   an app overlay and cannot hide other apps' overlays, so a covered card can at
   worst deny. **Review** opens the approval activity. Without the overlay
   permission, the prompt opens the activity directly and posts a high-priority
   notification with a `Review` action; the call waits.
   The approval activity hides every non-system overlay while it is visible
   (`setHideOverlayWindows`), drops touches flagged as obscured or partially
   obscured, and sets `filterTouchesWhenObscured` on its own window and on every
   dialog window it opens. If the screen
   is off or locked, the call is denied without a prompt. The screen-off rule is separate from the app allowlist: an
   `A_OPEN` that arrived while the target app was foreground is still decided by
   the prompt, even if the screen turns off while the prompt is open.
4. The prompt shows the source IP, the key label or fingerprint when the relay
   saw the key, the service, the parsed fields, and the raw service string. Values
   are monospace and truncated to 512 characters per field. A call that arrives
   before the server's `A_CNXN` is denied without a prompt, and the audit log
   records `auth_unknown` for the offered key and `auth_ok` once the server
   accepts it.
5. The custom filter editor keeps its Save/Cancel footer outside the scrolling
   field list, so the action is always visible.
6. The user chooses:
   - **Block**: deny this call; no rule.
   - **Allow once**: allow this call; no rule.
   - **Always allow**: create an `ALLOW` rule with every field fixed, then allow.
   - **Custom filter**: open the editor; apply its rule, then allow or deny.
7. A prompt holds only its own stream. The relay keeps relaying the
   connection's other streams; a held sync stream queues its later frames in
   order until the answer, at most 4 MiB. A client that ignores flow control past
   that has the stream closed and audited (`held stream overflow`).
8. Timeout is 30 s and defaults to deny. The deadline is set when the call
   arrives, so time spent waiting behind another card counts against it. A closed prompt, a dismissed overlay, or a
   lost connection also denies, and the cleanup runs without suspending so a
   cancelled relay cannot leak the prompt slot. The ADB client has no
   application-level timeout for an `A_OPEN`, so the prompt timeout is the
   bound; the prompt shows a countdown. One card is shown at a time; a second
   unmatched call waits for the first to be answered.
9. Pending prompts are capped at 8; excess calls are denied and audited as
   `call_denied` with `rule=prompt-cap`.
10. A `once` grant is bound to the connection and stream id, not to "the next
   call". It cannot be replayed by another connection.

`Block` means "deny this call"; "always deny" is a custom filter with the `DENY`
action. This keeps the four options from the request and avoids a permanent deny
rule created by a mis-tap.

### 7.6 Custom filter editor

The editor is prefilled with the parsed call. Each field is a row with the value
and a lock toggle:

- **Locked**: exact match on this value.
- **Unlocked**: `AnyValue`; the field is omitted from the rule.

For paths the editor offers exact or glob. For shell commands it shows the tokenized
`argv[]` and hides the raw command, because the raw command and the argv are two
views of the same data. If the call has shell metacharacters, the editor does not
allow unlocking the command or any argv token; it offers only an exact raw-shell rule
with an explicit "raw shell" warning.

A shell or exec call also offers a **Prefix capability** toggle. It is available only
when the call has no top-level shell operators, and it is disabled for sync, tcp and
reverse calls. It shows a read-only prefix built from the first N argv tokens (N is
adjustable, default two, so `run-as <package> `); the remaining args are unlocked.
Saving it creates a rule with `rawShell = true` and `Prefix("command", prefix)`; the
preview reads `command starts with "..."`. The warning says top-level `&&`, `;`, `|`,
`$()` and redirections are rejected; quoted `sh -c '...'` is allowed and runs as the
app's UID. For an interactive `shell:` call, the editor offers a single "full shell,
not filtered" capability with an explicit confirmation; there are no fields to pin.

The action selector is `Allow` or `Deny`. The preview shows the normalized rule in
the same notation as the prompt, for example:

```
ALLOW shell where
  argv[0] = "ls"
  argv[1] matches "/sdcard/*"
  all other fields fixed
```

The rule list has an **Edit** action next to Delete. It reopens the editor with the
rule's action, fixed fields and prefix; the stored original call supplies the values
that the rule left unlocked. Rules created before the original was stored reconstruct a
call from their predicates, so old rules remain editable. The editor shows a warning when
the rule is broad (all fields unlocked, or `service` is `*`). A broad rule is allowed
but labelled "allows/denies every call of this service".

### 7.7 What the call policy cannot enforce

Shell is an execution primitive. Command-string filtering is policy and audit, not a
sandbox:

- `shell:sh -c '...'` and `shell:toybox ...` reach the same commands as a direct
  call. The parser can pin `sh` and its arguments, but cannot prove what the script
  does.
- A prefix capability (`rawShell = true` with `Prefix("command", ...)`) only
  matches calls without top-level shell operators. `run-as <package> sh -c '...'` is
  allowed and runs as the app's UID; `run-as <package> id && run-as evil` has a
  top-level `&&` and is rejected unless an exact rule pins the whole command. The
  prefix should pin the package token.
- `;`, `|`, `&&`, `$(...)`, backticks and redirection change the command. They are
  a `metacharacters` field; a normal argv rule never matches them.
- Interactive `shell:` is arbitrary after the first approval. It prompts by default
  and an `Always allow` answer creates an explicit capability rule. When that rule
  exists, the relay logs the open and close and does not inspect the typed
  commands; the UI labels the rule "full shell, not filtered".
- `sync:` paths can be bypassed with symlinks, `..`, bind mounts and aliases. Path
  matching is lexical and advisory.
- `tcp:` and `reverse:` expose ports and specs; the rule matches the spec, not what
  the peer does with it.
- File contents, screen frames and terminal output are not inspected.
- ADB key authentication is still enforced by `adbd`, not by the relay.
- The VPN ACL is still the outer boundary.

The UI says this in the module description and in the rule editor, so the user does
not mistake the firewall for a sandbox.

## 8. Audit log

Every event is a JSON line:

```json
{"t":"2026-11-05T10:00:00.000Z","event":"call_allowed","peer":"100.64.0.2","key":"phone-laptop","fingerprint":"SHA256:...","service":"shell","fields":{"argv[0]":"ls","argv[1]":"/sdcard/"},"rule":"r7","bytes":1234,"ms":42}
```

| Event | When |
|---|---|
| `connection_open` | TCP accepted |
| `session_evicted` | A new connection from the same peer replaced an authenticated session with no open stream and no pending prompt after five idle minutes |
| `ip_denied` | Peer rejected before auth: not in the IP allowlist, not routed through the VPN, or a local address. `detail` says which |
| `app_denied` | The app allowlist refused the peer; `detail` names the foreground package, or says the screen is off, the phone is locked or Usage access is missing |
| `auth_ok` / `auth_unknown` | The server accepted the transport (`auth_ok`, with the fingerprint of the paired key whose signature the relay verified over the server's token, or empty) or the client offered an unlisted public key (`auth_unknown`) |
| `call_allowed` / `call_denied` | One decision per `A_OPEN` or sync request, with the service, fields and rule |
| `call_prompted` / `call_timeout` | The call was held for approval and either answered elsewhere (`call_prompted`) or timed out |
| `proxy_error` | Bind, accept, upstream or relay failure; `detail` names the cause |
| `audit_suppressed` | Rate-limited unauthenticated events were dropped; `detail` has the count |

There is no separate `call_open` row: the decision line carries the same
service, fields and peer, and one call costs one line. The Firewall tab renders the
log as sentences (peer, foreground app, command or transfer, reason and time),
oldest first with the newest at the bottom. The list follows new decisions only
while it is scrolled to the bottom; scrolling up stops the follow until the user
returns to the end. Copy writes the same human lines with a full timestamp; the
JSONL file keeps the raw events for support.

Storage is an append-only `audit.jsonl` in device-protected storage, rotated at
256 KiB with four files. The UI keeps the last 500 events in memory and exposes a
`StateFlow`. Events a peer causes before ADB key auth (`connection_open`,
`ip_denied`, `app_denied`, pre-auth `call_denied`, `auth_unknown`,
pre-auth `proxy_error`, `session_evicted`) share a token bucket of 50 events
refilled at one per 6 s; the rest are counted and the count is recorded as `audit_suppressed` with
the next event. Anyone the VPN routes can connect, so without the limit an
unauthenticated peer could rotate every earlier entry out of the log.
Authenticated events are never limited. The audit log is always on while the firewall is on; it is separate
from the diagnostic log, which stays off by default.

Arguments can contain secrets (`adb shell` passwords, tokens, paths). The log stores
the parsed fields up to 512 characters each and offers a "Redact values" toggle that
replaces the field values with their SHA-256 prefix. The UI offers clear and copy.
The audit log never contains file contents, terminal output or screen frames.

## 9. State and lifecycle

`Prefs` holds:

```kotlin
var firewallIpAllowlistEnabled: Boolean
var firewallIpAllowlistJson: String
var firewallIpLastUsedJson: String
var firewallAppAllowlistEnabled: Boolean
var firewallAppAllowlistJson: String
var firewallAppLastUsedJson: String
var firewallAppGraceMs: Long
var firewallCallPolicyEnabled: Boolean
var firewallCallRulesJson: String
var firewallPromptTimeoutMs: Long
var firewallRedactAudit: Boolean
```

Debug-only: `debugVpnIp` overrides the detected VPN address for the emulator
e2e (`--es vpnIp`); a release build never sets it.

`ControlState` gains a `FirewallState` with the listener address, active
sessions, pending prompts, last denial and last error. `ControlService` owns the
relay exactly as it owns the daemon.

Lifecycle changes:

- `setup()` deploys the daemon with its one TLS listener; a VPN address change
  never restarts it, the relay rebinds instead.
- `verifyDaemon()` verifies loopback through the pinned channel; it never signs on
  the VPN address. The relay verifies its own listener, and it is the only writer
  of the listener state: after a bind it publishes its own address and port, and no
  control path writes `listening` itself (DESIGN I3, I20).
- The relay's upstream is the pinned TLS tunnel (`DaemonTunnel`).
- `watchdog()` checks the relay against the daemon and against the VPN address and
  port it should be bound to, and rebinds when either differs: a relay that is
  listening on a stale address or port is as unreachable as a closed one, and the
  tick logs what it found. The exception is a pause: a tick then only closes a relay
  that is somehow still up, so a pause survives every tick, a process restart and a
  network change (DESIGN D22).
- `ACTION_PAUSE_FIREWALL` stores `Prefs.lifecycle = Paused`, stops the relay and
  publishes a closed listener with no endpoint. The daemon and the loopback channel
  are untouched, so nothing on the network answers. `ACTION_RESUME_FIREWALL` stores
  `Running` and binds the relay against the same daemon; it never touches the system
  adbd, so it also works on mobile data. An occupied port or a daemon that is not
  running falls back to the full setup, which names the owner before replacing it.
- Auto pause is that same pause on a timer (DESIGN D24). The relay marks
  every authenticated relayed frame, the service restarts its wait on each mark and
  stops the relay through the pause path when the timeout expires. The pause is
  marked as the timer's, so opening the app or pressing Re-check clears it; the
  user's own Pause, a boot, an update and a sticky restart leave it closed. The app's own
  loopback channel, the watchdog and an unauthenticated peer never mark activity, so
  they cannot keep the VPN port open. The timeout is a duration from 1 min to 12 h,
  set in the Firewall tab; a fresh install has it on at 1 h, and an install that had
  already completed setup keeps the off value it ran with once, seeded from
  `setupComplete`. The ongoing notification and Home only show the resulting pause.
- `networkChanged()` rebinds the relay when the VPN address changes, and also when
  the address is unchanged but the relay is not bound to it (the app was just put on
  the VPN, or the listener is bound elsewhere), and stops it when the VPN is gone.
  "Gone" is sampled twice, one settle window apart: a network swap drops the VPN
  network from `allNetworks` for a moment, and a single read must not close a
  working listener.
- `stopEverything()` stops the relay before the daemon.
- `onDestroy()` stops the relay.
- A daemon that still carries `--listen` in its own arguments, or a binary that is
  not this build's, is restarted loopback-only before it is trusted (DESIGN D15).
  Active external connections drop once, on the upgrade.

The relay binds only the exact VPN address, never `0.0.0.0`. If the VPN is down or
the app is not on it, the relay does not listen and the UI says why; that is a soft
state, not a failed setup. If the VPN port is Android's legacy plain listener
(`adb tcpip`), the app sends `usb:` to the system adbd, reconnects, waits for the port
and retries the bind. It never calls `adb tcpip` and never moves to another port
silently.

## 10. UI

- The bottom bar always shows `Firewall`; there is no switch to hide it and no
  Settings card for it.
- `FirewallScreen` sections:
  - **Status**: listener address (or `paused, VPN port closed`), active sessions
    against the 8-per-machine cap, pending prompts, last error.
  - **Auto pause**: switch, one-tap timeouts (5 min, 10 min, 30 min, 1 h, 2 h,
    4 h) and a custom hours/minutes wheel (1 min to 12 h). It takes the same pause
    as the button after that long without an authenticated relay frame (DESIGN
    D24); 1 h is the default on a fresh install.
  - **IP allowlist**: switch, list, add dialog (`a.b.c.d` or `a.b.c.d/n`), delete;
    each entry shows its last accepted connection as a relative age.
  - **App allowlist**: switch, selected apps, searchable picker with a warning
    when ADB Anywhere itself is listed, delete, grace period (default 15 s, `0`
    means immediate); each entry shows its last accepted connection as a relative
    age.
  - **Call policy**: switch, rule list, default action, prompt timeout,
    interactive-shell capability, audit log link; each rule shows the last call it
    matched as a relative age.
  - **Audit log**: redact switch, clear and copy, and a newest-at-the-bottom feed
    that names the peer, the foreground app that failed the allowlist, the command
    or transfer and the reason; it follows new decisions only at the bottom.
- Last-use timestamps are persisted in the firewall configuration, not in the audit
  log. Clearing the audit log does not clear them.
- `CallPromptOverlay` is a `TYPE_APPLICATION_OVERLAY` window hosted by
  `ControlService`. It is non-modal (`FLAG_NOT_TOUCH_MODAL`), shows the same card,
  and is reachable only after the user grants Display over other apps. It cannot show
  over the keyguard; a locked phone gets a denial instead.
- `CallPromptActivity` is where a call is allowed: from the card's Review, from
  the notification, or directly when the overlay permission is missing. It uses
  `setShowWhenLocked(false)`, refuses to show over the keyguard, and hides other
  overlays while visible.
- `RuleEditor` is a modal screen with field rows, lock toggles, action selector,
  preview and save.
- The ongoing notification adds one line: `Firewall: 1 session`,
  `Firewall: 2 sessions`, `Firewall: paused, nothing exposed` or
  `Firewall: VPN is down`. `sessions`
  is the number of open TCP connections accepted by the relay, not the number of ADB
  calls or authenticated devices. Prompts are foreground dialogs, so the notification
  does not count them. The notification also carries Pause (or Resume) next to
  Stop.

## 11. Failure modes

| Failure | Response |
|---|---|
| Relay bind fails | Setup waits for the port, closes Android's legacy plain listener with `usb:` if it owns the port, and retries. If the port stays busy, the setup fails with the port and the recovery step. |
| Relay dies | Watchdog restarts it; active sessions drop and must reconnect |
| VPN excludes the app | A soft state: the daemon stays verified, the relay binds nothing, and the UI asks to include ADB Anywhere in the VPN. The next network change or watchdog tick binds it |
| VPN address changes | Relay rebinds; active sessions drop |
| VPN goes down | Relay stops; external ADB unavailable; UI says why |
| App process is killed | Service restart starts the relay again; prompts are lost and denied |
| `UsageStats` permission missing | App allowlist cannot be enabled; UI shows the grant action |
| Overlay permission missing | Notification fallback, unchanged |
| Overlay add rejected by the OEM | Notification fallback; diagnostic log |
| Prompt not answered | 30 s timeout, deny, audit |
| Notifications denied | Prompt cannot be shown; deny after timeout, audit |
| Prompt queue full | Deny excess, audit `prompt-cap` |
| Too many connections | Cap at 8, close excess, audit |
| Malformed ADB frame | Close the connection, audit, never crash the service |
| `adbd` dies | Watchdog restarts it; relay sessions drop |
| System adbd reappears | Existing warning remains; the relay does not hide it |
| Shell metacharacters | Denied unless an exact raw-shell rule exists |
| Path traversal / symlink | Path matching is advisory; the UI says so |

## 12. Security analysis

The firewall adds these layers:

1. The VPN address no longer reaches `adbd`; only the relay does.
2. The IP allowlist rejects peers before any ADB byte.
3. The app allowlist ties external ADB to a foreground app.
4. The call policy gates parsed services and arguments.
5. The audit log records every decision.

It does not add:

- A second authentication factor. ADB key auth remains the only
  authentication, enforced by `adbd`.
- A sandbox for `shell`. A shell is a shell.
- Protection from a compromised VPN peer that is on the IP allowlist and has a
  paired key. That peer has the same access as before, minus the call policy.
- Protection from a malicious overlay that covers the approval card and forwards a
  tap. The card sets `filterTouchesWhenObscured`, so an obscured touch does not
  approve the call.
- A second factor for an unauthenticated peer. The relay refuses an `A_OPEN`
  before the server's `A_CNXN`, and the prompt names a key only when the relay
  verified that key's signature over the server's own token; a public key the
  client merely offers is never shown as its identity. ADB key auth is still the
  only authentication. Rules are global, not per key.
- Protection from a local app that has the app's daemon key. The key stays in
  app-private storage and is excluded from backup and device transfer; without
  it a local app cannot finish the loopback TLS handshake.
- Protection from a malicious local app that binds the relay address before the
  relay starts. The relay sets `SO_REUSEADDR` so a `TIME_WAIT` socket from its own
  previous instance does not block the bind, but a live listener still does; it reports
  a bind failure and does not fall back to another port.
- A VPN that excludes ADB Anywhere from the tunnel: this is an accepted corner
  case, not a supported configuration. The relay's listener is in the app's UID, so
  a per-app VPN that excludes the app does not deliver inbound packets to it. The
  bind or accept fails, the setup shows the error, and the app does not fall back
  to another port or to the direct VPN listener.

The relay caps connections at 16 total and 8 per peer. When a new connection from
a peer would exceed its per-peer cap, the relay first closes the oldest
authenticated session from that peer that has no open stream, no pending prompt
and has been idle for five minutes. A stream or a prompt is never evicted; if no
such idle session exists, the new connection is refused. The relay also caps a
pre-`A_CNXN` payload at 4 KiB and any payload at 1 MiB, closes a transport that has not authenticated
10 s after accept (an absolute deadline that starts at `accept()`, before the
first frame, so trickled bytes do not extend it), caps a held stream's queue at
4 MiB, rate-limits pre-auth audit events, and closes a connection on a malformed
frame, a reused stream id or a client that does not start with `A_CNXN`. A frame for a stream the relay does not
track, or with a device id that does not match the tracked stream, is dropped. The parsed service string is capped at
32 fields and 512 characters per field, so the audit ring and a saved rule stay
bounded. That is DoS resistance for the app's own listener, not a general network
firewall.

The relay is a policy enforcement point, not a security boundary against a
determined shell user. The UI and this document say so.

## 13. Tests

JVM unit tests:

- CIDR parse and match, including `/0`, `/32`, malformed and IPv6 rejection.
- ADB frame parser: valid header, bad magic, oversized payload, truncated
  payload, `A_OPEN`, `A_CLSE`, `A_WRTE`, `A_AUTH`.
- Call parser: `shell:` v1/v2, quotes, escapes, metacharacters, interactive,
  `exec:`, `abb_exec:`, `sync:` SEND/RECV/STAT v1 and v2, `tcp:`, `reverse:`,
  unknown.
- Rule matcher: exact, prefix, glob, any, first match, built-in denies.
- Sync parser: v1 and v2 ids, split frames, path extraction, truncation,
  malformed.
- Foreground app state machine with a fake clock and fake usage events,
  including the grace timer and a return before it expires.
- Audit ring, rotation and redaction.
- Last-use timestamps round-trip in the configuration JSON and relative ages
  format as `just now`, `2 hours ago`, `3 days ago` or `never`.
- Relay with in-memory sockets: allow, deny, hold, timeout, close, oversized frame.
- Proxy connection cap: a new peer connection replaces the oldest idle authenticated
  session with no open stream; a session with an open stream is never evicted, so
  the new connection is refused.
- Relay stream identity and resource bounds (`AdbRelaySecurityTest`): a close
  before the device's `A_OKAY` keeps the id taken and the relay closes the
  device stream itself; a stale `A_OKAY` never binds a retired device id; a NUL
  or non-UTF-8 sync path and a NUL service are refused; a held stream is closed
  at the 4 MiB cap; a reverse stream carries data both ways and a host cannot
  accept a stream the device never opened; pre-auth opens cannot flood the audit.
- Path, prefix and truncation rules (`CallPolicyHardeningTest`): every spelling of
  a path matches the same rule, a traversal escapes no allow, relative paths are
  denied, prefixes cover whole words, an allow never matches a truncated call.
- Audit rate limit with a fake clock; the proxy's pre-auth deadline against a
  peer that trickles its first frame (`FirewallProxyTest`).
- Prefix capability: a `rawShell` rule with `Prefix("command", ...)` matches a
  quoted `run-as <package> sh -c 'id && uname'`; it does not match
  `run-as <package> id && run-as evil`; a different package does not match; an
  exact rule still matches the top-level `&&` call.

Device/integration:

- Emulator e2e: `scripts/e2e-firewall-emulator.sh` creates a debug-only
  fake VPN address, then exercises the relay, IP and app allowlists, call policy
  prompts, sync push/pull and the audit log against the real `adb` client.
- Real `adb` client through the relay: `shell`, `exec-out`, `push`, `pull`,
  `install`, `forward`, `reverse`, `logcat`.
- VPN bind probe: bind and accept on the VPN address from the app process,
  with and without per-app VPN exclusion.
- IP deny: `adb connect` fails, no prompt, audit event.
- App allowlist: switch apps and verify the decision, including the grace
  timer and a return before it expires.
- Floating prompt: with `SYSTEM_ALERT_WINDOW`, background the app, fire a call,
  assert the card is visible above the launcher, answer it, and assert the call
  proceeds without a notification tap.
- Prefix capability: create a `run-as <package>` prefix rule through the editor,
  then fire `run-as <package> sh -c 'id'` and assert it runs without a prompt; fire
  `run-as <package> id && run-as <package> id` and assert the prompt appears and
  Block denies it.
- Edit rule: open the rule list, tap Edit, change the action, save, and assert the
  stored rule changed while its id and original call stay the same.
- Custom filter footer: open the editor and assert Save rule and Cancel are visible
  without scrolling.
- Self allowlist: allowlisting ADB Anywhere keeps ADB open in its UI, and a call
  that raises the approval dialog does not count as the foreground app.
- Call policy: allow once, always, block, custom filter, timeout.
- Prompt while backgrounded: notification path.
- Screen off: deny.
- VPN address change: rebind, sessions drop.
- Daemon restart: relay recovers.

## 14. Phasing

- **Phase 1 — relay and IP allowlist**: probe the app's bind on the VPN
  address, mode switch, loopback-only daemon, TCP relay, IP allowlist,
  connection audit, tab and Settings switch.
- **Phase 2 — call policy**: `A_OPEN` parser, shell/exec/abb_exec/tcp/reverse
  calls, rules, prompt, custom filter, interactive-shell capability, audit per
  call.
- **Phase 3 — app allowlist**: `UsageStats` monitor, launcher picker, grace
  timer, live session enforcement, screen-off deny.
- **Phase 4 — depth**: `sync:` path rules, shell-v2 stdin rules, IPv6, audit
  export and redaction presets, per-key defaults.

## 15. Decisions and residual questions

Decisions:

0. The relay is the only developer endpoint, on every install: `adbd` has one TLS
   loopback listener and no plain listener. The built-in denies therefore hold
   whether or not the call policy is on; the rule engine, the IP allowlist and the
   app allowlist stay opt-in.
1. Relay placement: app-side Kotlin relay.
2. Foreground change: close live sessions after a configurable grace period
   (default 15 s, `0` means immediate); a return before it expires cancels it.
3. Prompt scope: apply rules first; prompt only an unmatched `A_OPEN`.
4. Interactive `shell:`: allow as an explicit capability rule created by
   `Always allow`; log open and close, do not inspect input; label it
   "full shell, not filtered".

Residual questions for implementation:

1. IPv6 allowlist entries: add after the IPv4 relay works, or keep IPv4 only.
2. Audit redaction: default on or off; which field names are treated as
   secrets.
3. Per-key defaults: should a developer key carry its own default action and
   rule set, or share one global rule set.
4. Audit export: share a file, copy JSONL, or both.

## 16. Implementation status

Implemented in the app:

- `firewall/FirewallModels.kt`: `IpNetwork`, `IpAllowlist`, `AdbCall`, `CallRule`,
  `CallPredicate`, `FirewallConfig` and their JSON form.
- `firewall/AdbFrameCodec.kt`: the 24-byte ADB header, bounded payloads and
  injected `A_CLSE`.
- `firewall/AdbCallParser.kt`: `shell`, `exec`, `abb_exec`, `sync`, `tcp`,
  `reverse`, `framebuffer`; unknown and unsupported services are denied.
- `firewall/SyncParser.kt`: the first client sync frame, path and direction,
  v1 and v2 ids.
- `firewall/CallRules.kt`: built-in denies, first-match user rules, raw-shell
  prefix capability, prompt and deny defaults.
- `firewall/AdbRelay.kt`: the byte relay, `A_OPEN` policy, sync path policy,
  stream tracking and denied-stream drops.
- `firewall/FirewallProxy.kt`: VPN listener, IP allowlist, app allowlist, grace
  timer, connection caps and the relay.
- `firewall/ForegroundAppMonitor.kt` and `ForegroundTracker.kt`: `UsageStatsManager`,
  screen and keyguard state; the first sample queries the last hour, so a
  long-running foreground app is still seen.
- `firewall/AuditLog.kt`: the bounded JSONL log and ring.
- `firewall/FirewallConfigStore.kt`: the persisted configuration.
- `adb/SystemAdb.closePlainListener()`: sends `usb:` to the system adbd so the
  relay can take over its port.
- `service/ControlService.kt`: the loopback-only daemon, the relay lifecycle,
  pause and resume, relay takeover from the system plain listener, the soft
  "not on the VPN" state and the prompt notification and response.
- `ui/FirewallScreen.kt`, `ui/CallPromptScreen.kt`, `ui/CallPromptOverlay.kt`,
  `ui/CallPromptActivity.kt`, `ui/RuleEditor.kt`: the tab, the floating prompt,
  the notification fallback, the custom filter and the rule edit dialog.
- `firewall/FirewallModels.kt`: `CallRule.original`/`toCall()` keep the call for
  editing; old rules reconstruct it from predicates.
- `ui/App.kt`: the Firewall tab is always in the bottom bar; there is no
  Settings switch.

Tests:

- `FirewallDataTest`: IPv4/CIDR, lexer, service parser, rules, sync parser,
  frame codec, foreground tracker, config JSON.
- `AdbRelayTest`: allow, deny, prompt, sync path deny, malformed frame.
- `AdbRelaySecurityTest`: requests packed after an allowed one, a close naming
  another device stream, a request inside a data phase, unknown streams, a prompt
  holding only its stream, signature-verified attribution, the absolute
  authentication deadline.
- `SyncStreamTest`: packed, split and v2 requests, data skipping, malformed input.
- `HardeningDataTest`: protected ports and paths with and without the call
  policy, interactive shell launchers, label sanitizing, the VPN routing check.
- `FirewallProxyTest`: accept and relay, IP deny, app deny.
- `AuditLogTest`: ring, file, redaction, clear.
- `ControlDataTest`: the daemon's single TLS listener, `firewallDown` and the
  paused state.
- `AutoPauseTest`: the 1 h default and the fresh-install seed rule.

Deferred:

- IPv6 allowlist entries.
- Audit export and redaction presets.
- Per-key default actions and rule sets.
- Sync `DATA` contents and shell output inspection.
- Work-profile apps in the picker.
- A dedicated "block once" action; Block denies this call only.
