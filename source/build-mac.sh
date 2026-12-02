#!/bin/bash
# Builds the latest Jett TV launcher on this Mac and installs it on the Onn box.
# Run it from Terminal with:
#   curl -fsSL https://raw.githubusercontent.com/Jettzimm/Jett-launcher/main/source/build-mac.sh -o ~/build-mac.sh && bash ~/build-mac.sh
# Safe to run again: it picks up where it left off. It never uninstalls anything.

BOX="${BOX:-192.168.1.250:5555}"
WORK="$HOME/JettLauncher-build"
set -u

say()  { printf '\n\033[1;34m==> %s\033[0m\n' "$1"; }
fail() { printf '\n\033[1;31mStopped: %s\033[0m\n' "$1"; exit 1; }

# ---------------------------------------------------------------- 1. tools
say "1/6  Checking the tools (Java, Android build tools, adb)…"
command -v brew >/dev/null || fail "Homebrew isn't installed. Install it from https://brew.sh, then run this again."
command -v git  >/dev/null || fail "git is missing. Run: xcode-select --install   then run this again."
BREW="$(brew --prefix)"
brew list openjdk@17 >/dev/null 2>&1 || brew install openjdk@17 || fail "Couldn't install Java."
brew list --cask android-commandlinetools >/dev/null 2>&1 || brew install --cask android-commandlinetools || fail "Couldn't install the Android build tools."
command -v adb >/dev/null || brew install android-platform-tools || fail "Couldn't install adb."
export JAVA_HOME="$BREW/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
export ANDROID_HOME="$BREW/share/android-commandlinetools"
export PATH="$JAVA_HOME/bin:$PATH"
[ -x "$JAVA_HOME/bin/java" ] || fail "Java didn't install where expected ($JAVA_HOME)."
if [ ! -d "$ANDROID_HOME/platforms/android-34" ] || [ ! -d "$ANDROID_HOME/build-tools/34.0.0" ]; then
  say "     Downloading the Android 14 build kit (one time, a few minutes)…"
  yes | sdkmanager --sdk_root="$ANDROID_HOME" --licenses >/dev/null 2>&1
  sdkmanager --sdk_root="$ANDROID_HOME" "platforms;android-34" "build-tools;34.0.0" >/dev/null || fail "Couldn't download the Android build kit."
fi

# ---------------------------------------------------------------- 2. code
say "2/6  Getting the latest code from GitHub…"
if [ -d "$WORK/.git" ]; then
  git -C "$WORK" fetch -q --depth 1 origin main && git -C "$WORK" reset -q --hard origin/main || fail "Couldn't update the code."
else
  rm -rf "$WORK"
  # Only the code folder (the photo library is several GB and isn't needed to build).
  git clone -q --depth 1 --filter=blob:none --sparse https://github.com/Jettzimm/Jett-launcher.git "$WORK" || fail "Couldn't download the code."
  git -C "$WORK" sparse-checkout set source || fail "Couldn't download the code."
fi
SRC="$WORK/source"
VERSION="$(grep -E 'versionName' "$SRC/app/build.gradle.kts" | head -1 | sed -E 's/.*"(.*)".*/\1/')"
echo "     Latest version: $VERSION"

# ---------------------------------------------------------------- 3. signing key
say "3/6  Finding your signing key (from JettLauncher-source.zip)…"
if [ ! -f "$SRC/jett.keystore" ] || [ ! -f "$SRC/keystore.properties" ]; then
  ZIP=""
  # Anywhere on this Mac (Spotlight): an unzipped copy of the key, or any zip that holds it.
  while IFS= read -r ks; do
    case "$ks" in "$WORK"/*) continue ;; esac
    if [ -f "$(dirname "$ks")/keystore.properties" ]; then
      cp "$ks" "$SRC/jett.keystore"; cp "$(dirname "$ks")/keystore.properties" "$SRC/keystore.properties"
      sed -i '' -E 's|^storeFile=.*|storeFile=jett.keystore|' "$SRC/keystore.properties"
      echo "     Found the key at: $(dirname "$ks")"; break
    fi
  done < <(mdfind -name jett.keystore 2>/dev/null)
  if [ ! -f "$SRC/jett.keystore" ]; then
    while IFS= read -r z; do
      case "$z" in *.zip) unzip -l "$z" 2>/dev/null | grep -q 'jett\.keystore' && { ZIP="$z"; break; } ;; esac
    done < <(mdfind 'kMDItemFSName == "*Jett*"c' 2>/dev/null)
  fi
  [ -f "$SRC/jett.keystore" ] && [ -f "$SRC/keystore.properties" ] && ZIP="(found)"
  [ -n "$ZIP" ] || for d in "$HOME/Library/Mobile Documents/com~apple~CloudDocs" "$HOME/Downloads" "$HOME/Desktop" "$HOME/Documents"; do
    [ -d "$d" ] || continue
    ZIP="$(find "$d" -maxdepth 4 -name 'JettLauncher-source*.zip' 2>/dev/null | head -1)"
    [ -n "$ZIP" ] && break
    if find "$d" -maxdepth 4 -name '.JettLauncher-source*.zip.icloud' 2>/dev/null | grep -q .; then
      fail "JettLauncher-source.zip is in iCloud Drive but not downloaded. Open iCloud Drive in Finder, double-click the zip once (or right-click → Download Now), then run this again."
    fi
  done
  if [ -z "$ZIP" ]; then
    echo "     Couldn't find JettLauncher-source.zip automatically."
    echo "     Drag the zip file from Finder into this Terminal window, then press Enter:"
    read -r ZIP < /dev/tty
    ZIP="${ZIP%\'}"; ZIP="${ZIP#\'}"; ZIP="${ZIP//\\ / }"; ZIP="$(echo "$ZIP" | sed 's/[[:space:]]*$//')"
  fi
fi
if [ ! -f "$SRC/jett.keystore" ] || [ ! -f "$SRC/keystore.properties" ]; then
  [ -f "$ZIP" ] || fail "No signing key found on this Mac (looked everywhere Spotlight can see). Tell Claude: it can set up a fresh key instead."
  echo "     Using: $ZIP"
  TMP="$(mktemp -d)"
  unzip -q -o "$ZIP" -d "$TMP" || fail "Couldn't open the zip."
  KS="$(find "$TMP" -name jett.keystore | head -1)"
  KP="$(find "$TMP" -name keystore.properties | head -1)"
  [ -n "$KS" ] && [ -n "$KP" ] || fail "The zip doesn't contain jett.keystore and keystore.properties."
  cp "$KS" "$SRC/jett.keystore"; cp "$KP" "$SRC/keystore.properties"
  # The key file sits next to the properties file in the build folder.
  sed -i '' -E 's|^storeFile=.*|storeFile=jett.keystore|' "$SRC/keystore.properties"
  rm -rf "$TMP"
fi
echo "     Key ready (it stays on this Mac; it's never uploaded)."

# ---------------------------------------------------------------- 4. build
say "4/6  Building the app (the first time takes a few minutes)…"
echo "sdk.dir=$ANDROID_HOME" > "$SRC/local.properties"
( cd "$SRC" && chmod +x gradlew && ./gradlew -q --no-daemon :app:assembleRelease ) || fail "The build failed. Send a screenshot of the messages above."
APK="$SRC/app/build/outputs/apk/release/app-release.apk"
[ -f "$APK" ] || fail "The build finished but the app file is missing."
cp "$APK" "$HOME/Desktop/JettLauncher-$VERSION.apk"
echo "     Built: ~/Desktop/JettLauncher-$VERSION.apk"
if [ "${INSTALL:-1}" = "0" ]; then
  printf '\nBuilt only (nothing was sent to the TV). When you are ready, run the same command without INSTALL=0.\n'
  exit 0
fi

# ---------------------------------------------------------------- 5. install
say "5/6  Installing on the TV box ($BOX)… make sure the TV is on."
adb connect "$BOX" >/dev/null 2>&1
if ! adb -s "$BOX" get-state >/dev/null 2>&1; then
  adb kill-server >/dev/null 2>&1; adb connect "$BOX" >/dev/null 2>&1; sleep 2
fi
STATE="$(adb -s "$BOX" get-state 2>&1)"
case "$STATE" in
  device) ;;
  *unauthorized*) fail "The box is asking for permission. On the TV, tick 'Always allow' and press OK, then run this again." ;;
  *) fail "Couldn't reach the box at $BOX. Is the TV on and the Mac on the home Wi-Fi?" ;;
esac
OUT="$(adb -s "$BOX" install -r "$APK" 2>&1)"
echo "$OUT" | tail -2
if ! echo "$OUT" | grep -q Success; then
  if echo "$OUT" | grep -q UPDATE_INCOMPATIBLE; then
    fail "The box refused the update because the signing key doesn't match. Don't uninstall anything; send a screenshot."
  fi
  fail "The install didn't go through. Send a screenshot of the messages above."
fi
NOW="$(adb -s "$BOX" shell dumpsys package com.jett.launcher | grep -m1 versionName | tr -d ' ')"
echo "     Installed: $NOW"

# ---------------------------------------------------------------- 6. test
say "6/6  Test: in 90 seconds the box will run a wake-up."
adb -s "$BOX" shell am broadcast -a com.jett.launcher.TEST_WAKE -n com.jett.launcher/.WakeTestReceiver \
  --ei delay 90 --es channel youtube:FxAgAyZYXJ8 --ei volume 15 >/dev/null 2>&1
cat <<'EOF'

     Now:
       1. Turn the TV OFF with the remote.
       2. In about 90 seconds it should turn back on by itself (that's the test).
       3. As soon as it comes on, turn it OFF again.
       4. Wait 2 minutes. It should STAY off. That means the bug is fixed.

Done.
EOF
