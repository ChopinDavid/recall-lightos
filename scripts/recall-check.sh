#!/bin/bash
# Build Recall and check it end to end on a Light Phone III emulator, or set the
# emulator up against a local test sync server to explore by hand. macOS; see
# docs/development.md for the emulator and what this needs.
#
#   bash scripts/recall-check.sh             # the full check
#   bash scripts/recall-check.sh --sandbox   # sign in to a test server and leave it running
#
# Overrides: RECALL_AVD (default Light_Phone_III_API_34), ANDROID_HOME (default
# ~/Library/Android/sdk), RECALL_REPO (default: this script's repo).
#
# The full check, in order:
#   1. Finds a JDK 17 (the SDK's Gradle plugin pins a Java 17 toolchain). If there
#      isn't one, it asks before downloading Eclipse Temurin 17 into ~/.gradle/jdks.
#   2. Sets up Python's `anki` package (the same Anki version Recall's backend uses) in
#      ~/.cache/recall-check, which provides a real Anki sync server. The repo's
#      live-sync unit tests use it too, so they run instead of skipping.
#   3. Boots the Light Phone III emulator (RECALL_AVD) if it isn't running and turns off its
#      animations, as Light's emulator guide suggests.
#   4. Runs the tool's unit tests.
#   5. Builds the debug APK and installs it on that emulator, then runs the device tests there
#      (tool-device-tests), which check how Russian stress marks are drawn.
#   6. Clears Recall's data on the emulator (only there), then drives the first-run
#      screen: types a username on the on-screen keyboard, submits, checks Back cancels.
#   7. Starts a throwaway sync server on port 8080 (where the debug build points), seeds
#      it with three cards, and drives the app through it: enters the password,
#      downloads the collection, runs Settings > Test login, studies every card
#      (including a typed answer), taps SYNC, and checks the reviews reached the server.
#      The server and its data are deleted afterwards.
#   8. Builds the minified release APK, which is what Light's build server makes.
#
# --sandbox does steps 1-3 and 5, then starts the sync server with a richer collection
# (nested decks; new, learning and review cards; formatting, MathJax, an image, a sound),
# signs Recall in and downloads it, and keeps the server running until you press Return.
#
# Logs, screenshots and a results.txt land in build/recall-check/ (git-ignored).

set -u

MODE=check
case "${1:-}" in
  --sandbox) MODE=sandbox ;;
  "") ;;
  *) echo "usage: bash ${BASH_SOURCE[0]} [--sandbox]" >&2; exit 2 ;;
esac

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="${RECALL_REPO:-$(cd "$HERE/.." && pwd)}"
AVD="${RECALL_AVD:-Light_Phone_III_API_34}"
PKG="com.dvdutch.recall"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
ADB="$SDK/platform-tools/adb"
EMULATOR="$SDK/emulator/emulator"
ANKI_VERSION="25.9.2"   # matches anki-android-backend 0.1.64-anki25.09.2 in tool/build.gradle.kts
VENV="${XDG_CACHE_HOME:-$HOME/.cache}/recall-check/anki-$ANKI_VERSION"
SYNC_PORT=8080           # the debug build's sync endpoint is http://10.0.2.2:8080/
SYNC_USER=recalltest     # letters only: they're typed on the on-screen keyboard
SYNC_PASS=recallpass
OUT="$REPO/build/recall-check/$(date +%Y%m%d-%H%M%S)"
[ "$MODE" = sandbox ] && OUT="$OUT-sandbox"
mkdir -p "$OUT"
RESULTS="$OUT/results.txt"

say()  { printf '\n==> %s\n' "$*"; }
pass() { printf 'PASS  %s\n' "$*" | tee -a "$RESULTS"; }
fail() { printf 'FAIL  %s\n' "$*" | tee -a "$RESULTS"; }
note() { printf 'NOTE  %s\n' "$*" | tee -a "$RESULTS"; }

SERVER_PID=""
SYNC_BASE=""
stop_server() {
  if [ -n "$SERVER_PID" ]; then kill "$SERVER_PID" 2>/dev/null; wait "$SERVER_PID" 2>/dev/null; SERVER_PID=""; fi
}
cleanup() { stop_server; if [ -n "$SYNC_BASE" ]; then rm -rf "$SYNC_BASE"; fi; }
trap cleanup EXIT

# ---------------------------------------------------------------- JDK 17
is_jdk17() { [ -x "$1/bin/java" ] && "$1/bin/java" -version 2>&1 | grep -q 'version "17'; }
find_jdk17() {
  local c
  c=$(/usr/libexec/java_home -v 17 2>/dev/null) && is_jdk17 "$c" && { echo "$c"; return 0; }
  for c in "$HOME"/.gradle/jdks/*/Contents/Home "$HOME"/.gradle/jdks/* \
           /Library/Java/JavaVirtualMachines/*/Contents/Home \
           /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
           /usr/local/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home; do
    is_jdk17 "$c" && { echo "$c"; return 0; }
  done
  return 1
}

say "Looking for JDK 17"
JDK17=$(find_jdk17)
if [ -z "$JDK17" ]; then
  echo "No JDK 17 found. The SDK's Gradle plugin needs one (jvmToolchain(17))."
  read -r -p "Download Eclipse Temurin 17 (about 190 MB, from adoptium.net) into ~/.gradle/jdks? [y/N] " ans
  case "$ans" in
    [Yy]*)
      arch=x64; [ "$(uname -m)" = arm64 ] && arch=aarch64
      mkdir -p "$HOME/.gradle/jdks"
      tmp=$(mktemp -d)
      curl -fL --progress-bar \
        "https://api.adoptium.net/v3/binary/latest/17/ga/mac/$arch/jdk/hotspot/normal/eclipse" \
        -o "$tmp/jdk17.tar.gz" && tar -xzf "$tmp/jdk17.tar.gz" -C "$HOME/.gradle/jdks"
      rm -rf "$tmp"
      JDK17=$(find_jdk17)
      ;;
  esac
fi
[ -n "$JDK17" ] || { fail "no JDK 17 available, stopping"; exit 1; }
echo "Using $JDK17"
export JAVA_HOME="$JDK17" ANDROID_HOME="$SDK"
GRADLE=(./gradlew --console=plain "-Porg.gradle.java.installations.paths=$JDK17")

# ---------------------------------------------------------------- Python anki (sync server)
say "Python anki $ANKI_VERSION (real Anki sync server)"
ANKI_PY=""
if [ -x "$VENV/bin/python" ] && "$VENV/bin/python" -c 'import anki.syncserver' 2>/dev/null; then
  ANKI_PY="$VENV/bin/python"
else
  PY=$(command -v python3 || true)
  if [ -n "$PY" ] && "$PY" -c 'import sys; sys.exit(sys.version_info < (3, 9))' 2>/dev/null; then
    echo "Installing anki==$ANKI_VERSION into $VENV (about 30 MB)..."
    "$PY" -m venv "$VENV" \
      && "$VENV/bin/pip" install -q --upgrade pip \
      && "$VENV/bin/pip" install -q "anki==$ANKI_VERSION" \
      && "$VENV/bin/python" -c 'import anki.syncserver' \
      && ANKI_PY="$VENV/bin/python"
  fi
fi
if [ -n "$ANKI_PY" ]; then
  export RECALL_SYNC_TEST_PYTHON="$ANKI_PY"   # read by ThrowawaySyncServer in the unit tests
  pass "Python anki $ANKI_VERSION is ready"
elif [ "$MODE" = sandbox ]; then
  fail "the sandbox needs Python anki (python3 3.9 or newer), stopping"; exit 1
else
  note "couldn't set up Python anki (needs python3 3.9+); live-sync tests stay skipped and the sync run is skipped"
fi

# ---------------------------------------------------------------- repo
say "Repository"
cd "$REPO" || { fail "no repo at $REPO"; exit 1; }
echo "$(git rev-parse --abbrev-ref HEAD) @ $(git log -1 --format='%h %s')" | tee -a "$RESULTS"

# ---------------------------------------------------------------- emulator
say "Emulator"
find_serial() {
  local s
  for s in $("$ADB" devices | awk '/^emulator-[0-9]+[[:space:]]+device$/ {print $1}'); do
    [ "$("$ADB" -s "$s" emu avd name 2>/dev/null | head -1 | tr -d '\r')" = "$AVD" ] && { echo "$s"; return 0; }
  done
  return 1
}
"$ADB" start-server >/dev/null 2>&1
SERIAL=$(find_serial)
if [ -z "$SERIAL" ]; then
  echo "Starting $AVD..."
  nohup "$EMULATOR" -avd "$AVD" >"$OUT/emulator.log" 2>&1 &
  for _ in $(seq 1 90); do SERIAL=$(find_serial) && break; sleep 2; done
fi
[ -n "$SERIAL" ] || { fail "couldn't start or find the $AVD emulator"; exit 1; }
A() { "$ADB" -s "$SERIAL" "$@"; }
for _ in $(seq 1 120); do
  [ "$(A shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break
  sleep 2
done
for k in window_animation_scale transition_animation_scale animator_duration_scale; do
  A shell settings put global "$k" 0
done
SCREEN=$(A shell wm size | tr -d '\r' | sed 's/Physical size: //')
SCREEN_H=${SCREEN#*x}
pass "emulator $AVD is up ($SERIAL, Android $(A shell getprop ro.build.version.release | tr -d '\r'), $SCREEN)"

# ---------------------------------------------------------------- unit tests
if [ "$MODE" = check ]; then
  say "Unit tests (the first run downloads Gradle and dependencies, so it can take a while)"
  "${GRADLE[@]}" :tool:testDebugUnitTest --rerun 2>&1 | tee "$OUT/unit-tests.log"   # --rerun: the sync-test python isn't a task input
  rc=${PIPESTATUS[0]}
  TR="$REPO/tool/build/test-results/testDebugUnitTest"
  totals=""
  if ls "$TR"/*.xml >/dev/null 2>&1; then
    totals=$(cat "$TR"/*.xml | grep -o '<testsuite [^>]*>' \
      | sed -E 's/.*tests="([0-9]+)".*skipped="([0-9]+)".*failures="([0-9]+)".*errors="([0-9]+)".*/\1 \2 \3 \4/' \
      | awk '{t+=$1; s+=$2; f+=$3; e+=$4} END {printf "%d tests, %d failed, %d errors, %d skipped", t, f, e, s}')
    grep -l '<failure\|<error' "$TR"/*.xml 2>/dev/null | sed 's|.*/TEST-||; s|\.xml$||' > "$OUT/failed-test-classes.txt"
    grep -l '<skipped' "$TR"/*.xml 2>/dev/null | sed 's|.*/TEST-||; s|\.xml$||' > "$OUT/skipped-test-classes.txt"
  fi
  cp -R "$REPO/tool/build/reports/tests/testDebugUnitTest" "$OUT/unit-test-report" 2>/dev/null
  if [ "$rc" = 0 ]; then pass "unit tests: ${totals:-ran}"; else fail "unit tests: ${totals:-did not run} (see unit-tests.log)"; fi
fi

# ---------------------------------------------------------------- install
say "Build and install the debug APK"
ANDROID_SERIAL="$SERIAL" "${GRADLE[@]}" :tool:installDebug 2>&1 | tee "$OUT/install-debug.log"
if [ "${PIPESTATUS[0]}" = 0 ]; then pass "debug APK builds and installs on $AVD"
else fail "debug build/install (see install-debug.log)"; [ "$MODE" = sandbox ] && exit 1; fi

# ---------------------------------------------------------------- device tests
if [ "$MODE" = check ]; then
  say "Device tests"
  TEST_PKG=com.dvdutch.recall.devicetests
  if "${GRADLE[@]}" :tool-device-tests:assembleDebug >"$OUT/device-tests-build.log" 2>&1 \
      && A install -r "$REPO/tool-device-tests/build/outputs/apk/debug/tool-device-tests-debug.apk" >>"$OUT/device-tests-build.log" 2>&1; then
    A shell am instrument -w "$TEST_PKG/.AccentsOnDevice" 2>&1 | tee "$OUT/device-tests.log"
    A uninstall "$TEST_PKG" >/dev/null 2>&1
    totals=$(grep '^Tests run:' "$OUT/device-tests.log" | tr -d '\r')
    case "$totals" in
      *"Failures: 0") pass "device tests: $totals" ;;
      *) fail "device tests: ${totals:-did not finish} (see device-tests.log)" ;;
    esac
  else
    fail "device tests didn't build or install (see device-tests-build.log)"
  fi
fi

# ---------------------------------------------------------------- UI helpers
n=0
dump() { A shell uiautomator dump /sdcard/recall-ui.xml >/dev/null 2>&1; A exec-out cat /sdcard/recall-ui.xml > "$OUT/ui.xml" 2>/dev/null; }
shot() { n=$((n+1)); local f; f="$OUT/$(printf %02d $n)-$1"; A exec-out screencap -p > "$f.png"; cp "$OUT/ui.xml" "$f.xml" 2>/dev/null; }
has() { tr '>' '\n' < "$OUT/ui.xml" | grep -qF "$1=\"$2\""; }          # attribute is exactly $2
contains() { tr '>' '\n' < "$OUT/ui.xml" | grep -qF "$1=\"$2"; }       # attribute starts with $2
center() {  # center of the first node whose attribute $1 is exactly $2, from the last dump
  tr '>' '\n' < "$OUT/ui.xml" | grep -F "$1=\"$2\"" | head -1 \
    | sed -nE 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\1 \2 \3 \4/p' \
    | awk '{printf "%d %d", ($1+$3)/2, ($2+$4)/2}'
}
key() { local c; c=$(center text "$1"); [ -n "$c" ] || c=$(center text "$(printf %s "$1" | tr a-z A-Z)"); echo "$c"; }
wait_for() { local i; for i in $(seq 1 "${3:-20}"); do dump; has "$1" "$2" && return 0; sleep 1; done; return 1; }
tap() {  # tap a node from the last dump, scrolling down first if it's below the screen
  local c i
  for i in 1 2 3; do
    c=$(center "$1" "$2")
    if [ -n "$c" ] && [ "${c#* }" -lt "$((SCREEN_H - 20))" ]; then A shell input tap $c; return 0; fi
    A shell input swipe 540 900 540 300 300; sleep 0.5; dump
  done
  return 1
}
type_word() {  # taps each letter of $1 on the on-screen keyboard (positions from the last dump)
  local coords="" ch c
  for ch in $(printf %s "$1" | sed 's/./& /g'); do
    c=$(key "$ch"); [ -n "$c" ] || return 1
    coords="$coords $c"
  done
  set -- $coords
  while [ $# -ge 2 ]; do A shell input tap "$1" "$2"; sleep 0.3; shift 2; done
  dump
}
launch_fresh() {  # clears Recall's data on the emulator and opens it on the first-run screen
  A shell pm clear "$PKG" >/dev/null 2>&1
  A shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
  wait_for text Welcome 45
}
enter_field() {  # $1: first-run row label, $2: letters to type into its editor
  dump
  tap text "$1" && wait_for content-desc SUBMIT 15 && type_word "$2" && has text "$2" || return 1
  tap content-desc SUBMIT
  wait_for text Welcome 15
}
download_collection() {  # taps "download collection" and waits for home to show deck $1
  tap text "download collection" || return 1
  local i
  for i in $(seq 1 120); do
    dump
    has text "$1" && return 0
    contains text "download failed" && return 1
    sleep 1
  done
  return 1
}

# ---------------------------------------------------------------- sync server
start_server() {
  SYNC_BASE=$(mktemp -d)
  SYNC_USER1="$SYNC_USER:$SYNC_PASS" SYNC_BASE="$SYNC_BASE" SYNC_HOST=127.0.0.1 SYNC_PORT="$SYNC_PORT" \
    "$ANKI_PY" -m anki.syncserver >"$OUT/sync-server.log" 2>&1 &
  SERVER_PID=$!
  local i
  for i in $(seq 1 50); do (echo >"/dev/tcp/127.0.0.1/$SYNC_PORT") 2>/dev/null && return 0; sleep 0.2; done
  fail "the sync server didn't start (see sync-server.log)"
  return 1
}
port_busy() { lsof -nP -iTCP:"$SYNC_PORT" -sTCP:LISTEN >/dev/null 2>&1; }
seed() {  # $1: check | sandbox. Full-uploads a test collection to the running server.
  "$ANKI_PY" - "$1" "http://127.0.0.1:$SYNC_PORT/" "$SYNC_USER" "$SYNC_PASS" >>"$OUT/sync-server.log" 2>&1 <<'PY'
# check = 3 cards for the scripted run; sandbox = a richer collection to explore.
import io, math, os, struct, sys, tempfile, time, wave, zlib
from anki.collection import Collection

mode, endpoint, user, password = sys.argv[1:5]
col = Collection(os.path.join(tempfile.mkdtemp(prefix="recall-seed-"), "collection.anki2"))

def add(deck, notetype, **fields):
    note = col.new_note(col.models.by_name(notetype))
    for name, value in fields.items():
        note[name] = value
    col.add_note(note, col.decks.id(deck))
    return note

def png(size=96, cell=12):  # a grey checkerboard
    rows = b"".join(
        b"\x00" + b"".join(bytes([255 if (x // cell + y // cell) % 2 else 60] * 3) for x in range(size))
        for y in range(size)
    )
    chunk = lambda kind, data: struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))

def tone(seconds=0.8, freq=440, rate=22050):  # a short A4 sine
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(rate)
        w.writeframes(b"".join(struct.pack("<h", int(9000 * math.sin(2 * math.pi * freq * i / rate)))
                               for i in range(int(seconds * rate))))
    return buf.getvalue()

if mode == "check":
    add("Recall Check", "Basic", Front="What is the capital of France?", Back="Paris")
    add("Recall Check", "Basic (type in the answer)", Front="Type the capital of Germany", Back="berlin")
    add("Recall Check", "Cloze", Text="{{c1::Rome}} is the capital of Italy")
else:
    cap, fmt, med = "Recall Sandbox::Capitals", "Recall Sandbox::Formatting", "Recall Sandbox::Media"
    review_now = [
        add(cap, "Basic", Front="What is the capital of France?", Back="Paris"),
        add(cap, "Basic", Front="What is the capital of Japan?", Back="Tokyo"),
    ]
    add(cap, "Basic (and reversed card)", Front="Spain", Back="Madrid")
    add(cap, "Basic (type in the answer)", Front="Type the capital of Germany", Back="berlin")
    add(cap, "Cloze", Text="{{c1::Rome}} is the capital of {{c2::Italy}}")
    relearn = add(fmt, "Basic", Front="<b>Bold</b>, <i>italic</i> and <u>underlined</u> text",
                  Back="<ol><li>first</li><li>second<ul><li>nested</li></ul></li></ol>")
    add(fmt, "Basic", Front="Area of a circle?", Back=r"\(A = \pi r^2\), and \(H_2O\) is water")
    add(fmt, "Basic", Front="What's the hint?", Back="<details><summary>Show hint</summary>It starts with a B.</details>")
    add(fmt, "Basic", Front="A long card to scroll",
        Back="<br>".join(f"Line {i}: the quick brown fox jumps over the lazy dog." for i in range(1, 41)))
    img = col.media.write_data("checkerboard.png", png())
    snd = col.media.write_data("tone.wav", tone())
    add(med, "Basic", Front=f'What pattern is this?<br><img src="{img}">', Back="A checkerboard")
    add(med, "Basic", Front=f"What note is this? [sound:{snd}]", Back="A (440 Hz)")
    # A mix of due cards: two reviews due today and one relearning card
    col.sched.set_due_date([c.id for n in review_now for c in n.cards()], "0")
    col.sched.set_due_date([c.id for c in relearn.cards()], "0")
    card = col.get_card(relearn.cards()[0].id)
    card.start_timer()
    col.sched.answerCard(card, 1)

auth = col.sync_login(username=user, password=password, endpoint=endpoint)
col.sync_collection(auth, sync_media=False)
col.close_for_full_sync()
col.full_upload_or_download(auth=auth, server_usn=None, upload=True)
col.reopen(after_full_sync=True)
if mode != "check":
    col.sync_media(auth)
    for _ in range(150):
        time.sleep(0.2)
        if not col.media_sync_status().active:
            break
decks = [d.name for d in col.decks.all_names_and_ids() if d.name != "Default"]
print(f"seeded {endpoint} for {user}: {col.card_count()} cards in {', '.join(decks)}")
PY
}

# ================================================================ sandbox
if [ "$MODE" = sandbox ]; then
  say "Sandbox: Recall signed in to a local test sync server"
  port_busy && { fail "something already listens on port $SYNC_PORT, where the debug build's sync endpoint points; stop it and rerun"; exit 1; }
  start_server || exit 1
  seed sandbox || { fail "couldn't seed the sandbox server (see sync-server.log)"; exit 1; }
  launch_fresh || { fail "Recall's first-run screen didn't appear"; exit 1; }
  if ! enter_field Username "$SYNC_USER" || ! enter_field Password "$SYNC_PASS"; then
    fail "couldn't type the test account"; shot sandbox-sign-in; exit 1
  fi
  if ! download_collection "Recall Sandbox"; then fail "the sandbox collection didn't download"; shot sandbox-download; exit 1; fi
  shot sandbox-home
  pass "Recall is signed in to the sandbox server and has the Recall Sandbox collection"
  cat <<EOF

  The emulator is ready to explore.

  Server   http://10.0.2.2:$SYNC_PORT/ from the emulator (Recall's debug default)
  Account  $SYNC_USER / $SYNC_PASS
  Decks    Recall Sandbox > Capitals   basic, reversed (Spain/Madrid), type-in ("berlin"), cloze
                          > Formatting bold/italic/lists, MathJax, a collapsible hint, a long card
                          > Media      an image and a short tone
  Due      10 new, 1 learning, 2 review

  Study, SYNC, Settings and Test login all work against it. To start over, run --sandbox again.
  Server log: $OUT/sync-server.log

EOF
  read -r -p "Press Return here when you're done; that stops the server and deletes its data. " _
  cleanup
  echo "Sandbox server stopped."
  exit 0
fi

# ================================================================ full check
# ---------------------------------------------------------------- first-run text entry
say "Driving the first-run screen"
if launch_fresh; then pass "Recall launches to the first-run screen"; else fail "first-run screen didn't appear"; fi
shot first-run
if has text "http://10.0.2.2:$SYNC_PORT/"; then pass "debug build pre-fills the emulator's host sync endpoint"; else note "endpoint pre-fill not shown"; fi

typed=0
tap text Username
if wait_for content-desc SUBMIT 15 && has text "Sync username"; then
  pass "tapping Username opens the SDK editor (embedded keyboard: no LightOS keyboard app here)"
  if type_word "$SYNC_USER"; then
    typed=1
    if has text "$SYNC_USER"; then pass "typing on the on-screen keyboard fills the field, all lowercase (no auto-capitalize)"
    elif has text "$(printf %s "${SYNC_USER:0:1}" | tr a-z A-Z)${SYNC_USER:1}"; then fail "the editor auto-capitalized the first letter"
    else fail "typed text didn't show up in the editor"; fi
  else
    note "couldn't find the on-screen keyboard keys in the UI tree, so typing was skipped"
  fi
else
  fail "Username editor didn't open"
fi
shot username-editor

tap content-desc SUBMIT
if wait_for text Welcome 15; then
  if [ "$typed" = 1 ]; then
    if has text "$SYNC_USER"; then pass "SUBMIT saves the typed username"; else fail "username wasn't saved after SUBMIT"; fi
  else
    pass "SUBMIT returns to the first-run screen"
  fi
else
  fail "didn't return to the first-run screen after SUBMIT"
fi
shot after-submit

before="not set"; [ "$typed" = 1 ] && before="$SYNC_USER"
tap text Username
if wait_for content-desc SUBMIT 15; then
  c=$(key z); [ -n "$c" ] && A shell input tap $c
  A shell input keyevent KEYCODE_BACK
  if wait_for text Welcome 15 && has text "$before"; then pass "Back closes the editor without saving"; else fail "Back didn't cancel cleanly"; fi
else
  fail "Username editor didn't reopen"
fi
shot after-back

# ---------------------------------------------------------------- sync, Settings and Study
run_sync_flow() {
  start_server || return
  if ! seed check; then fail "couldn't seed the throwaway sync server (see sync-server.log)"; return; fi
  pass "throwaway sync server on :$SYNC_PORT seeded with 3 cards (basic, type-in, cloze)"

  # Password, then download
  if ! enter_field Password "$SYNC_PASS"; then fail "couldn't enter the password"; shot password-failed; return; fi
  if ! download_collection "Recall Check"; then fail "the collection didn't download (see the after-download screenshot)"; shot after-download; return; fi
  shot after-download
  pass "download collection pulls the seeded collection (home shows the Recall Check deck)"
  if has text "3 · 0 · 0"; then pass "home shows 3 new cards"; else note "home counts weren't 3 · 0 · 0"; fi

  # Settings
  if tap content-desc Settings && wait_for text "Test login" 15; then
    if has text "$SYNC_USER"; then pass "Settings shows the account from first run"; else fail "Settings doesn't show the username"; fi
    tap text "Test login"
    if wait_for text "login ok" 30; then pass "Settings > Test login reaches the server (login ok)"; else fail "Test login didn't report 'login ok'"; fi
    shot settings
  else
    fail "Settings didn't open"
  fi
  A shell input keyevent KEYCODE_BACK
  wait_for text "Recall Check" 15

  # Study every card, typing the answer on the type-in card
  tap text "Recall Check"
  if ! wait_for text REVEAL 30; then fail "the Study screen didn't show a card"; shot study-failed; return; fi
  pass "opening the deck starts a study session"
  local graded=0 typein_seen=0 i
  for i in $(seq 1 10); do
    dump
    contains text "session done" && break
    if has text "⌨ TYPE ANSWER"; then
      typein_seen=1
      tap text "⌨ TYPE ANSWER"
      if wait_for text "Type your answer" 15 && type_word berlin && has text berlin; then
        tap content-desc SUBMIT
        if wait_for text Easy 15 && has text "your answer"; then
          pass "type-in card: typing the answer and submitting reveals the back with the comparison"
          shot type-in-answer
        else
          fail "type-in card didn't reveal after submitting"
          shot type-in-failed
        fi
      else
        fail "the type-answer editor didn't take the typed answer"
        A shell input keyevent KEYCODE_BACK
      fi
    elif has text REVEAL; then
      tap text REVEAL
      wait_for text Easy 15
    fi
    if has text Easy; then tap text Easy; graded=$((graded + 1)); fi
    sleep 1   # let the next card load
  done
  [ "$typein_seen" = 1 ] || fail "the type-in card never came up"
  if wait_for text "session done — 3 reviewed" 20 && has text "all caught up"; then
    pass "the study session finishes: session done — 3 reviewed, all caught up"
  else
    fail "the study session didn't finish as expected ($graded cards graded)"
  fi
  shot study-done
  tap text DONE
  wait_for text "Recall Check" 20

  # Sync, then check the reviews reached the server
  if tap text SYNC; then
    sleep 8; dump
    if contains text "sync failed" || contains text "sync not configured"; then fail "SYNC reported a failure"; else pass "SYNC completes without an error"; fi
  else
    fail "no SYNC button on the home screen"
  fi
  if has text "3 · 0 · 0"; then fail "home still shows 3 new cards after studying"; else pass "home counts update after studying"; fi
  shot after-sync
  stop_server   # the server locks its collection while running
  local reviews
  reviews=$("$ANKI_PY" -c 'import sqlite3, sys
con = sqlite3.connect("file:" + sys.argv[1] + "?mode=ro", uri=True)
print(con.execute("select count() from revlog").fetchone()[0])' "$SYNC_BASE/$SYNC_USER/collection.anki2" 2>>"$OUT/sync-server.log")
  if [ "${reviews:-0}" -ge 3 ] 2>/dev/null; then pass "the 3 reviews reached the sync server (server revlog: $reviews)"
  else fail "the server has ${reviews:-no} reviews, expected 3"; fi
}

say "Sync, Settings and Study against a throwaway sync server"
if [ -z "$ANKI_PY" ]; then note "skipped: no Python anki"
elif [ "$typed" != 1 ]; then note "skipped: credentials can't be typed on the on-screen keyboard"
elif port_busy; then
  note "skipped: something already listens on port $SYNC_PORT, where the debug build's sync endpoint points; stop it and rerun"
else
  run_sync_flow
fi
cleanup
note "the emulator's Recall now has a test account for a server that's gone; the next run clears it"

# ---------------------------------------------------------------- release
say "Minified release build (what Light's build server makes)"
"${GRADLE[@]}" :tool:assembleRelease 2>&1 | tee "$OUT/release.log"
if [ "${PIPESTATUS[0]}" = 0 ]; then pass "release APK builds with R8"; else fail "release build (see release.log)"; fi

say "Summary"
cat "$RESULTS"
echo
echo "Logs and screenshots: $OUT"
