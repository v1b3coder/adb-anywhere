#!/bin/sh
# Extensive firewall e2e on a rooted emulator. The emulator has no VPN, so the
# app's debug-only vpnIp override points the relay at loopback; the host reaches it
# through adb forward. It exercises the IP allowlist, the app allowlist, the call
# policy prompts, the sync path and the audit log.
set -u
cd "$(dirname "$0")/.."

serial=${E2E_SERIAL:-emulator-5560}
pkg=cz.slush.adbanywhere
apk=app/build/outputs/apk/x86/debug/app-x86-debug.apk
# The app's VPN port, on the relay side.
device_port=5556
# The host forward gets a port of its own, so it cannot collide with an emulator
# console that happens to own 5556.
host_port=15556
relay=127.0.0.1:$host_port
host_key=$(cut -d' ' -f1 "$HOME/.android/adbkey.pub")
tmp=$(mktemp -d)
failures=0

cleanup() {
    adb -s "$serial" shell "am broadcast -n $pkg/.service.DebugReceiver -a cz.slush.adbanywhere.DEBUG --ez stop true" >/dev/null 2>&1 || true
    adb disconnect "$relay" >/dev/null 2>&1 || true
    adb -s "$serial" forward --remove tcp:$host_port >/dev/null 2>&1 || true
    rm -rf "$tmp"
}
trap cleanup EXIT

say() { printf '\n== %s ==\n' "$*"; }
ok() { printf 'ok   %s\n' "$*"; }
bad() { printf 'FAIL %s\n' "$*" >&2; failures=$((failures + 1)); }

# Opens the app (foreground for the app allowlist); it reads no extras.
intent() {
    adb -s "$serial" shell "am start -n $pkg/.MainActivity $*" >/dev/null 2>&1
}

# The debug hooks: a DUMP-protected receiver only the shell user can reach.
# Android does not let a background receiver start a foreground service, so the
# app is brought to the front before each command.
debug() {
    adb -s "$serial" shell "am start -n $pkg/.MainActivity" >/dev/null 2>&1
    adb -s "$serial" shell "am broadcast -n $pkg/.service.DebugReceiver -a cz.slush.adbanywhere.DEBUG $*" >/dev/null 2>&1
}

prefs() {
    adb -s "$serial" shell "cat /data/user_de/0/$pkg/shared_prefs/adb-anywhere.xml"
}

audit() {
    adb -s "$serial" shell "run-as $pkg tail -n 2000 /data/user_de/0/$pkg/files/firewall-audit.jsonl"
}

audit_has() { audit | grep -q "\"event\":\"$1\""; }

ui_dump() {
    adb -s "$serial" shell "uiautomator dump /sdcard/e2e-ui.xml >/dev/null 2>&1"
    adb -s "$serial" shell "cat /sdcard/e2e-ui.xml"
}

ui_center() {
    ui_dump | python3 -c '
import re, sys
xml = sys.stdin.read()
want = sys.argv[1]
for m in re.finditer(r"<node\b[^>]*>", xml):
    node = m.group(0)
    text = re.search(r"text=\"([^\"]*)\"", node)
    desc = re.search(r"content-desc=\"([^\"]*)\"", node)
    bounds = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", node)
    if bounds is None:
        continue
    if (text and text.group(1) == want) or (desc and desc.group(1) == want):
        x1, y1, x2, y2 = map(int, bounds.groups())
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
' "$1"
}

wait_for_text() {
    i=0
    while [ "$i" -lt 20 ]; do
        [ -n "$(ui_center "$1")" ] && return 0
        sleep 1
        i=$((i + 1))
    done
    return 1
}

tap_text() {
    local xy
    xy=$(ui_center "$1")
    if [ -z "$xy" ]; then
        scroll_down
        xy=$(ui_center "$1")
    fi
    [ -n "$xy" ] || return 1
    adb -s "$serial" shell input tap "$xy"
}

ui_prefix_checkbox() {
    ui_dump | python3 -c '
import re, sys
xml = sys.stdin.read()
text = None
for m in re.finditer(r"text=\"Prefix capability\"[^>]*bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", xml):
    text = tuple(map(int, m.groups()))
    break
if text is None:
    sys.exit(1)
tx1, ty1, tx2, ty2 = text
for m in re.finditer(r"checkable=\"true\"[^>]*bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", xml):
    x1, y1, x2, y2 = map(int, m.groups())
    if abs((y1 + y2) // 2 - (ty1 + ty2) // 2) <= 100 and x2 <= tx1 + 10:
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
'
}

tap_checkable() {
    local xy
    xy=$(ui_prefix_checkbox)
    [ -n "$xy" ] || return 1
    adb -s "$serial" shell input tap "$xy"
}

ui_centers() {
    ui_dump | python3 -c '
import re, sys
xml = sys.stdin.read()
want = sys.argv[1]
for m in re.finditer(r"<node\b[^>]*>", xml):
    node = m.group(0)
    text = re.search(r"text=\"([^\"]*)\"", node)
    desc = re.search(r"content-desc=\"([^\"]*)\"", node)
    bounds = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", node)
    if bounds is None:
        continue
    if (text and text.group(1) == want) or (desc and desc.group(1) == want):
        x1, y1, x2, y2 = map(int, bounds.groups())
        print((x1 + x2) // 2, (y1 + y2) // 2)
' "$1"
}

tap_last_text() {
    local xy
    xy=$(ui_centers "$1" | tail -1)
    [ -n "$xy" ] || return 1
    adb -s "$serial" shell input tap "$xy"
}

# A swipe that starts below the display does nothing, and the AVD sizes differ:
# the old fixed 540 1800 start point left the call rules unreachable from a
# 720x1280 screen, so take the coordinates from the device.
scroll_down() {
    local size w h
    size=$(adb -s "$serial" shell wm size | tr -d '\r' | sed 's/.*: //')
    w=${size%x*}
    h=${size#*x}
    adb -s "$serial" shell input swipe $((w / 2)) $((h * 8 / 10)) $((w / 2)) $((h * 4 / 10)) 250
    sleep 1
}

# /proc/net/tcp state 0A is LISTEN. `netstat -ltn` on toybox also prints
# TIME_WAIT sockets, and a closed relay leaves its port in TIME_WAIT locally, so
# the port would look open forever.
listen_open() {
    adb -s "$serial" shell "cat /proc/net/tcp /proc/net/tcp6" | python3 -c '
import sys
port = int(sys.argv[1])
for line in sys.stdin:
    parts = line.split()
    if len(parts) < 4 or parts[3] != "0A":
        continue
    if int(parts[1].rsplit(":", 1)[1], 16) == port:
        sys.exit(0)
sys.exit(1)
' "$1"
}

relay_connect() {
    # The app restarts the system adbd when it takes the VPN port, which drops
    # the host forward; recreate it before every relay connection.
    adb -s "$serial" forward tcp:$host_port tcp:$device_port >/dev/null 2>&1 || true
    adb disconnect "$relay" >/dev/null 2>&1 || true
    adb connect "$relay" >/dev/null 2>&1 || true
    sleep 2
}

run_ok() {
    local label=$1
    shift
    (adb -s "$relay" "$@" >"$tmp/call.out" 2>&1; echo $? >"$tmp/call.rc") &
    local pid=$!
    wait "$pid" 2>/dev/null || true
    [ "$(cat "$tmp/call.rc" 2>/dev/null)" = 0 ] && ok "$label" || bad "$label"
}

run_fails() {
    local label=$1
    shift
    (adb -s "$relay" "$@" >"$tmp/call.out" 2>&1; echo $? >"$tmp/call.rc") &
    local pid=$!
    wait "$pid" 2>/dev/null || true
    [ "$(cat "$tmp/call.rc" 2>/dev/null)" = 0 ] && bad "$label" || ok "$label"
}

prompt_call() {
    local label=$1
    shift
    (adb -s "$relay" "$@" >"$tmp/call.out" 2>&1; echo $? >"$tmp/call.rc") &
    CALL_PID=$!
    if wait_for_text "ADB call needs approval"; then
        ok "prompt for $label"
        return 0
    fi
    bad "no prompt for $label"
    kill "$CALL_PID" 2>/dev/null || true
    return 1
}

# The floating card only offers Review and Block; every other answer is given
# in the review activity, which hides other overlays while it is shown.
prompt_tap() {
    if [ "$1" != "Block" ] && ui_dump | grep -q 'text="Review"'; then
        tap_text "Review" || bad "could not tap Review"
        wait_for_text "Allow once" >/dev/null 2>&1 || true
    fi
    tap_text "$1" || bad "could not tap $1"
    sleep 1
}

finish_call() {
    wait "$CALL_PID" 2>/dev/null || true
    [ "$(cat "$tmp/call.rc" 2>/dev/null)" = 0 ] && ok "call finished" || bad "call failed"
}

say "build and install"
./gradlew :app:assembleX86Debug --no-daemon -q || exit 1
adb -s "$serial" install -r "$apk" >/dev/null || exit 1

say "prepare the emulator"
adb -s "$serial" shell "pm grant $pkg android.permission.WRITE_SECURE_SETTINGS" >/dev/null 2>&1 || true
adb -s "$serial" shell "pm grant $pkg android.permission.POST_NOTIFICATIONS" >/dev/null 2>&1 || true
adb -s "$serial" shell "appops set $pkg GET_USAGE_STATS allow" >/dev/null 2>&1 || true
adb -s "$serial" shell "appops set $pkg SYSTEM_ALERT_WINDOW allow" >/dev/null 2>&1 || true
adb -s "$serial" shell "am force-stop $pkg"
adb -s "$serial" root >/dev/null 2>&1 || true
adb -s "$serial" wait-for-device
adb -s "$serial" shell "cat /data/user_de/0/$pkg/files/appkey.pub >> /data/misc/adb/adb_keys; sort -u /data/misc/adb/adb_keys -o /data/misc/adb/adb_keys"
adb -s "$serial" shell "setprop ctl.restart adbd" >/dev/null 2>&1 || true
adb -s "$serial" wait-for-device
sleep 2
adb -s "$serial" shell "rm -f /data/user_de/0/$pkg/shared_prefs/adb-anywhere.xml"
adb -s "$serial" shell "ip tuntap add dev tun0 mode tun 2>/dev/null || true"
adb -s "$serial" shell "ip addr add 10.9.9.1/32 dev tun0 2>/dev/null || true"
adb -s "$serial" shell "ip link set tun0 up 2>/dev/null || true"
ok "emulator prepared"

say "start the app with the debug VPN"
debug "--ez start true"
sleep 6
debug "--es addkey '$host_key' --es addlabel e2e-laptop"
sleep 4
debug "--es vpnIp 127.0.0.1"
sleep 8
# The relay is the daemon's only developer endpoint, so it binds on its own: no
# switch to turn on, and the daemon itself never listens on the VPN address.
listen_open "$device_port" && ok "relay listening" || bad "relay not listening"
adb -s "$serial" shell "netstat -ltn 2>/dev/null" | grep -q "0.0.0.0:$device_port" && bad "a wildcard listener is open" || ok "no wildcard listener"
# A fresh install starts with the idle pause on at one hour, so a phone nobody
# is using does not keep the port open.
prefs | grep -q 'auto_pause_enabled" value="true"' && ok "auto pause on by default" || bad "auto pause on by default"
adb -s "$serial" forward tcp:$host_port tcp:$device_port >/dev/null
relay_connect
i=0
while [ "$i" -lt 20 ]; do
    adb -s "$relay" shell id 2>/dev/null | grep -q "uid=" && break
    sleep 1
    i=$((i + 1))
done
[ "$i" -lt 20 ] && ok "relay shell" || bad "relay shell"

say "baseline calls"
run_ok "shell" shell id
run_ok "exec-out" exec-out getprop ro.product.model
adb -s "$relay" exec-out getprop ro.product.model 2>/dev/null | grep -q "sdk_gphone" && ok "exec-out output" || bad "exec-out output"
run_ok "logcat" logcat -d -t 1
run_ok "forward" forward tcp:18080 tcp:8080
run_ok "reverse" reverse tcp:18081 tcp:8080
# A connection through the reverse forward: the device opens the stream and the
# host accepts it, so the relay must carry device-opened streams both ways.
python3 -c '
import socket, sys
s = socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
s.bind(("127.0.0.1", 18082)); s.listen(1); s.settimeout(20)
c, _ = s.accept(); c.settimeout(5)
data = c.recv(64); c.sendall(b"pong-" + data.strip() + b"\n"); c.close()
' >"$tmp/reverse.host" 2>&1 &
reverse_host=$!
sleep 1
run_ok "reverse to host" reverse tcp:18083 tcp:18082
# stdin stays open: nc closes at EOF, before the reverse stream is accepted.
adb -s "$relay" shell "(echo ping; sleep 2) | toybox nc -w 3 127.0.0.1 18083" >"$tmp/reverse.out" 2>&1
grep -q "pong-ping" "$tmp/reverse.out" && ok "reverse connection carries data both ways" || bad "reverse connection carries data both ways"
kill "$reverse_host" 2>/dev/null || true
adb -s "$relay" reverse --remove tcp:18083 >/dev/null 2>&1 || true
printf 'e2e-push\n' >"$tmp/push.txt"
run_ok "push" push "$tmp/push.txt" /data/local/tmp/e2e-push.txt
run_ok "pull" pull /data/local/tmp/e2e-push.txt "$tmp/pull.txt"
grep -q e2e-push "$tmp/pull.txt" 2>/dev/null && ok "pull content" || bad "pull content"
printf 'id\nexit\n' | adb -s "$relay" shell 2>/dev/null | grep -q "uid=" && ok "interactive shell" || bad "interactive shell"

say "IP allowlist"
debug "--es firewallIp 10.9.9.2/32"
debug "--ez firewallIpAllowlist true"
sleep 2
relay_connect
adb -s "$relay" shell id >/dev/null 2>&1 && bad "IP allowlist did not deny" || ok "IP allowlist denied"
audit_has ip_denied && ok "ip_denied audit" || bad "ip_denied audit"
debug "--ez firewallIpAllowlist false"
sleep 2
relay_connect
adb -s "$relay" shell id 2>/dev/null | grep -q "uid=" && ok "IP allowlist disabled" || bad "IP allowlist disabled"

say "app allowlist"
debug "--es firewallApp $pkg"
debug "--ez firewallAppAllowlist true"
sleep 6
relay_connect
adb -s "$relay" shell id 2>/dev/null | grep -q "uid=" && ok "app allowlist foreground" || bad "app allowlist foreground"
adb -s "$serial" shell input keyevent 3
sleep 4
relay_connect
adb -s "$relay" shell id >/dev/null 2>&1 && bad "app allowlist did not deny" || ok "app allowlist denied"
audit_has app_denied && ok "app_denied audit" || bad "app_denied audit"
intent ""
sleep 6
relay_connect
adb -s "$relay" shell id 2>/dev/null | grep -q "uid=" && ok "app allowlist re-entered" || bad "app allowlist re-entered"
debug "--ez firewallAppAllowlist false"
sleep 2

say "call policy"
debug "--ez firewallCallPolicy true"
sleep 2
if prompt_call "allow once" shell id; then
    prompt_tap "Allow once"
    finish_call
    audit_has call_allowed && ok "allow once audit" || bad "allow once audit"
fi

if prompt_call "always allow" shell getprop ro.product.model; then
    prompt_tap "Always allow this exact call"
    finish_call
    prefs | grep -q 'firewall_call_rules">\[{' && ok "always allow rule" || bad "always allow rule"
fi

if prompt_call "block" shell getprop ro.product.brand; then
    prompt_tap "Block"
    wait "$CALL_PID" 2>/dev/null || true
    audit_has call_denied && ok "block audit" || bad "block audit"
fi

if prompt_call "custom filter" shell 'ls /sdcard'; then
    prompt_tap "Custom filter"
    prompt_tap "Save rule"
    finish_call
    audit_has call_allowed && ok "custom filter audit" || bad "custom filter audit"
fi

say "prefix capability"
if prompt_call "prefix" shell "run-as cz.slush.adbanywhere sh -c 'id'"; then
    prompt_tap "Custom filter"
    wait_for_text "Prefix capability" && ok "prefix editor" || bad "prefix editor"
    tap_checkable && ok "prefix toggle" || bad "prefix toggle"
    sleep 1
    prompt_tap "Save rule"
    finish_call
    prefs | grep -q 'rawShell&quot;:true' && ok "raw shell rule" || bad "raw shell rule"
fi
run_ok "raw prefix rule" shell "run-as cz.slush.adbanywhere sh -c 'id'"

if prompt_call "chained run-as" shell 'run-as cz.slush.adbanywhere id && run-as cz.slush.adbanywhere id'; then
    prompt_tap "Block"
    wait "$CALL_PID" 2>/dev/null || true
    audit_has call_denied && ok "chained run-as denied" || bad "chained run-as denied"
fi

say "edit rule"
xy=$(ui_center "Firewall")
[ -n "$xy" ] && adb -s "$serial" shell input tap "$xy" || bad "firewall tab"
sleep 2
i=0
xy=""
while [ "$i" -lt 6 ]; do
    xy=$(ui_centers "Edit rule" | tail -1)
    [ -n "$xy" ] && break
    scroll_down
    i=$((i + 1))
done
if [ -n "$xy" ]; then
    adb -s "$serial" shell input tap "$xy"
    if wait_for_text "Edit filter"; then
        ok "edit dialog"
        prompt_tap "Deny"
        prompt_tap "Save changes"
        sleep 1
        prefs | grep -q '&quot;action&quot;:&quot;deny&quot;' && ok "edit saved" || bad "edit saved"
    else
        bad "edit dialog"
    fi
else
    bad "edit rule button"
fi

say "floating prompt"
adb -s "$serial" shell input keyevent 3
sleep 2
(adb -s "$relay" shell getprop ro.product.board >"$tmp/call.out" 2>&1; echo $? >"$tmp/call.rc") &
CALL_PID=$!
if wait_for_text "ADB call needs approval"; then
    ok "overlay prompt while backgrounded"
    prompt_tap "Allow once"
    finish_call
    audit_has call_allowed && ok "overlay allow audit" || bad "overlay allow audit"
else
    bad "no overlay prompt while backgrounded"
    kill "$CALL_PID" 2>/dev/null || true
fi
adb -s "$serial" shell "am start -n $pkg/.MainActivity" >/dev/null 2>&1
sleep 3

say "sync path"
(adb -s "$relay" push "$tmp/push.txt" /data/local/tmp/e2e-sync.txt >"$tmp/call.out" 2>&1; echo $? >"$tmp/call.rc") &
CALL_PID=$!
if wait_for_text "ADB call needs approval"; then
    # Every sync request is its own call: push asks for STAT, then SEND.
    prompt_tap "Allow once"
    rounds=0
    while kill -0 "$CALL_PID" 2>/dev/null && [ "$rounds" -lt 5 ]; do
        wait_for_text "ADB call needs approval" >/dev/null 2>&1 && prompt_tap "Allow once"
        rounds=$((rounds + 1))
    done
    finish_call
    audit_has call_allowed && ok "sync audit" || bad "sync audit"
else
    wait "$CALL_PID" 2>/dev/null || true
    [ "$(cat "$tmp/call.rc" 2>/dev/null)" = 0 ] && bad "sync push bypassed the prompt" || bad "sync push"
fi

say "timeout"
(adb -s "$relay" shell getprop ro.product.device >"$tmp/call.out" 2>&1; echo $? >"$tmp/call.rc") &
CALL_PID=$!
if wait_for_text "ADB call needs approval"; then
    sleep 35
    wait "$CALL_PID" 2>/dev/null || true
    [ "$(cat "$tmp/call.rc" 2>/dev/null)" = 0 ] && bad "timeout allowed" || ok "timeout denied"
    audit_has call_timeout && ok "call_timeout audit" || bad "call_timeout audit"
else
    bad "no prompt for timeout"
fi

say "screen off"
adb -s "$serial" shell input keyevent 26
sleep 6
(adb -s "$relay" shell getprop ro.product.cpu.abi >"$tmp/call.out" 2>&1; echo $? >"$tmp/call.rc") &
CALL_PID=$!
wait "$CALL_PID" 2>/dev/null || true
[ "$(cat "$tmp/call.rc" 2>/dev/null)" = 0 ] && bad "screen off allowed" || ok "screen off denied"
audit_has call_denied && ok "screen off audit" || bad "screen off audit"
adb -s "$serial" shell input keyevent 26
sleep 2
adb -s "$serial" shell input keyevent 82
sleep 2

debug "--ez firewallCallPolicy false"
sleep 2

say "pause and resume"
intent ""
adb -s "$serial" shell "am start-foreground-service -n $pkg/.service.ControlService -a cz.slush.adbanywhere.PAUSE_FIREWALL" >/dev/null 2>&1
sleep 4
prefs | grep -q 'lifecycle">Paused' && ok "pause stored" || bad "pause stored"
listen_open "$device_port" && bad "pause left the relay listening" || ok "pause closed the relay"
relay_connect
adb -s "$relay" shell id >/dev/null 2>&1 && bad "paused phone still answers adb" || ok "paused phone answers nothing"
# The daemon keeps its loopback channel, so the app still controls it while paused.
listen_open 15037 && ok "paused daemon keeps loopback" || bad "paused daemon keeps loopback"
adb -s "$serial" shell "am start-foreground-service -n $pkg/.service.ControlService -a cz.slush.adbanywhere.RESUME_FIREWALL" >/dev/null 2>&1
sleep 5
prefs | grep -q 'lifecycle">Running' && ok "resume stored" || bad "resume stored"
relay_connect
i=0
while [ "$i" -lt 20 ]; do
    adb -s "$relay" shell id 2>/dev/null | grep -q "uid=" && break
    sleep 1
    i=$((i + 1))
done
[ "$i" -lt 20 ] && ok "resume restores the relay" || bad "resume restores the relay"

say "auto pause"
# The one-tap minimum is one minute; the e2e uses it rather than an hour.
debug "--ez autoPause true --el autoPauseMs 60000"
sleep 3
relay_connect
adb -s "$relay" shell id >/dev/null 2>&1 && ok "auto pause session before the timeout" || bad "auto pause session before the timeout"
i=0
while [ "$i" -lt 90 ]; do
    listen_open "$device_port" || break
    sleep 1
    i=$((i + 1))
done
[ "$i" -lt 90 ] && ok "auto pause closed the relay" || bad "auto pause closed the relay"
prefs | grep -q 'lifecycle">Paused' && ok "auto pause wrote the pause" || bad "auto pause wrote the pause"
debug "--ez autoPause false"
sleep 1
intent ""
adb -s "$serial" shell "am start-foreground-service -n $pkg/.service.ControlService -a cz.slush.adbanywhere.RESUME_FIREWALL" >/dev/null 2>&1
sleep 5
relay_connect
i=0
while [ "$i" -lt 20 ]; do
    adb -s "$relay" shell id 2>/dev/null | grep -q "uid=" && break
    sleep 1
    i=$((i + 1))
done
[ "$i" -lt 20 ] && ok "resume after auto pause" || bad "resume after auto pause"

say "audit"
# No `call_open`: a call records one decision row, not an open plus a decision
# (AdbRelay.kt, docs/FIREWALL.md). Asserting it can only ever fail.
for event in connection_open call_prompted call_allowed call_denied call_timeout ip_denied app_denied; do
    audit_has "$event" && ok "$event" || bad "$event"
done

say "summary"
if [ "$failures" -ne 0 ]; then
    printf '\n%d firewall e2e checks failed\n' "$failures" >&2
    exit 1
fi
printf '\nfirewall e2e ok\n'
