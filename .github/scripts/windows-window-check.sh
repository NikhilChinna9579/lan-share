#!/usr/bin/env bash
# LAN Share's own window on real Windows: it opens in LAN Share itself (WebView2), not in
# Edge; the cast viewer opens as a second window; quitting closes them. Usage: EXE OUTDIR
set -u
exe=$1; out=$2
mkdir -p "$out"
log="$out/window.log"
fail() { echo "FAIL: $*"; echo "---- log"; cat "$log"; exit 1; }
ps() { powershell -NoProfile -NonInteractive -Command "$1" | tr -d '\r'; }
wait_for() { for _ in $(seq 1 60); do grep -q "$1" "$log" && return 0; sleep 0.5; done; fail "no '$1' in the log"; }

"$exe" -data "$out/data" -port 47861 -name WinCheck > "$log" 2>&1 &
pid=$!
wait_for "window: LAN Share open (webview2)"
url=$(grep -o 'window at http://[^ ]*' "$log" | head -1 | cut -d' ' -f3)
base=${url%%/#*}; tok=${url##*#t=}
echo "window open; API at $base"
sleep 4 # let the page load

title=$(ps "(Get-Process -Name lanshare | Where-Object { \$_.MainWindowTitle -ne '' } | Select-Object -First 1).MainWindowTitle")
[ "$title" = "LAN Share" ] || fail "LAN Share's own window not found (title: '$title')"
views=$(ps "@(Get-CimInstance Win32_Process -Filter \"Name='msedgewebview2.exe'\" | Where-Object { \$_.CommandLine -like '*LanShare*webview*' }).Count")
[ "${views:-0}" -gt 0 ] || fail "no WebView2 running for LAN Share"
edge=$(ps "@(Get-CimInstance Win32_Process -Filter \"Name='msedge.exe'\" | Where-Object { \$_.CommandLine -like '*LanShare*' }).Count")
[ "${edge:-0}" -eq 0 ] || fail "Edge was started ($edge processes): the window should be LAN Share's own"
echo "ok: own window 'LAN Share', $views WebView2 processes, no Edge"

# The cast viewer: a second own window, full screen
curl -s -X POST -H "X-Token: $tok" -H "Content-Type: application/json" -d '{}' "$base/api/cast/open" > /dev/null
wait_for "window: LAN Share · phone screen open (webview2)"
sleep 3
cat > "$out/findwin.ps1" <<'PS'
param([string]$title)
Add-Type -Namespace W -Name U -MemberDefinition '[DllImport("user32.dll", CharSet=CharSet.Unicode)] public static extern System.IntPtr FindWindow(string c, string t);'
if ($title -eq 'cast') { $title = 'LAN Share ' + [char]0x00B7 + ' phone screen' }
if ([W.U]::FindWindow([NullString]::Value, $title) -ne [System.IntPtr]::Zero) { '1' } else { '0' }
PS
findwin() { powershell -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "$(cygpath -w "$out/findwin.ps1")" "$1" | tr -d '\r'; }
[ "$(findwin 'LAN Share')" = "1" ] || fail "window search itself doesn't work (main window not found)"
casts=$(findwin cast)
[ "$casts" = "1" ] || fail "the cast window isn't there"
echo "ok: cast viewer window open"

# Showing the window again brings the same one forward (no second main window)
curl -s -X POST -H "X-Token: $tok" -H "Content-Type: application/json" -d '{}' "$base/api/cast/open" > /dev/null
sleep 2
n=$(grep -c "window: LAN Share open (webview2)" "$log"); [ "$n" -eq 1 ] || fail "main window opened $n times"
n=$(grep -c "window: LAN Share · phone screen open (webview2)" "$log"); [ "$n" -eq 1 ] || fail "cast window opened $n times"

# Quitting closes the windows and ends LAN Share
curl -s -X POST -H "X-Token: $tok" -H "Content-Type: application/json" -d '{}' "$base/api/quit" > /dev/null
for _ in $(seq 1 30); do kill -0 $pid 2>/dev/null || break; sleep 0.5; done
kill -0 $pid 2>/dev/null && fail "LAN Share didn't quit"
grep -q "window: LAN Share closed" "$log" || fail "the main window wasn't closed on quit"
echo "ALL PASSED: LAN Share's own window"
