#!/usr/bin/env bash
# Build the slim ROM core Google overlay in CI (the GAPPS system.img is
# 2.6 GB extracted; it does not fit the local workspace quota, CI disk does).
# Downloads the official Waydroid GAPPS image, extracts ONLY the core Google
# apps Play Store needs, and zips them mirroring the guest tree. The app
# downloads this overlay next to the VANILLA system image and verifies it
# against the .sha256 published beside it in the same GitHub release.
#
# v1.4.3 fix: run #27 slim-core still FATAL "PrebuiltGmsCore missing" after
# searching /product /system_ext /system /system/product /system/system_ext
# by exact dir name (Phonesky/ConfigUpdater/GooglePartnerSetup WERE found in
# /product/priv-app). So the GMS dir in this image is NOT named
# PrebuiltGmsCore, or does not sit in a priv-app/app dir at all. Nothing is
# assumed now:
#   1. The image is loop-mounted read-only (debugfs fallback) and the FULL
#      priv-app/app listing of every partition is dumped to the CI log.
#   2. Core apps are found by name PATTERN (gms / phonesky / vending / gsf /
#      googleservices / login) anywhere under priv-app/app, and the GMS
#      candidate is confirmed by package identity: its APK must contain
#      com.google.android.gms. Whatever dir name it has is what ships.
#   3. This job is continue-on-error in the workflow and the app only shows
#      the Slim card when the overlay release exists, so a failure here can
#      never block the APK or the user.
set -euo pipefail
cd "$(dirname "$0")/.."
WORK="${1:-/tmp/core-overlay}"
mkdir -p "$WORK/out"
cd "$WORK"

GAPPS_URL="https://sourceforge.net/projects/waydroid/files/images/system/lineage/waydroid_arm64_only/lineage-20.0-20260927-GAPPS-waydroid_arm64_only-system.zip/download"
GAPPS_SHA="29bf7d8b0a795f2b6972acc6bebb3607afc357b8d91a5e95310335bda87a728d"

if [ ! -f system.img ]; then
  curl -L --retry 3 -o gapps.zip "$GAPPS_URL"
  echo "$GAPPS_SHA  gapps.zip" | sha256sum -c -
  unzip -o -q gapps.zip system.img
  rm -f gapps.zip
fi
ls -l system.img
file system.img || true

# Sparse image? Convert before mounting.
if head -c 4 system.img | od -An -tx1 | grep -q '3a ff 26 ed'; then
  echo "sparse image detected, converting with simg2img"
  command -v simg2img >/dev/null || sudo apt-get update -qq && sudo apt-get install -y -qq android-sdk-libsparse-utils
  simg2img system.img system.raw.img && mv system.raw.img system.img
fi

# Mount read-only so find/cp see the real tree. Fallback: debugfs rdump.
MNT="$WORK/mnt"
mkdir -p "$MNT"
MOUNTED=0
if sudo mount -o loop,ro system.img "$MNT" 2>/dev/null; then
  MOUNTED=1
  echo "mounted system.img at $MNT"
else
  echo "WARN loop mount failed, falling back to debugfs"
fi
cleanup() { [ "$MOUNTED" = 1 ] && sudo umount "$MNT" || true; }
trap cleanup EXIT

# Partition roots inside the image (SAR layout: product/system_ext under /,
# sometimes under /system). Only ones that exist are used.
ROOTS=""
for r in product system_ext system system/product system/system_ext; do
  if [ "$MOUNTED" = 1 ]; then
    [ -d "$MNT/$r" ] && ROOTS="$ROOTS $r"
  else
    debugfs -R "stat /$r" system.img >/dev/null 2>&1 && ROOTS="$ROOTS $r"
  fi
done
echo "partition roots present:$ROOTS"

# 1. FULL listing dump (the evidence run #27 did not have).
echo "===== FULL priv-app/app LISTING ====="
if [ "$MOUNTED" = 1 ]; then
  for r in $ROOTS; do
    for sub in priv-app app; do
      echo "== /$r/$sub =="
      ls -1 "$MNT/$r/$sub" 2>/dev/null || echo "(absent)"
    done
  done
  echo "== top level =="; ls -1 "$MNT"
  echo "== google-ish dirs anywhere (maxdepth 4) =="
  (cd "$MNT" && find . -maxdepth 4 -type d \( -iname '*gms*' -o -iname '*google*' -o -iname '*phonesky*' -o -iname '*vending*' \) | sort) || true
else
  for r in $ROOTS; do
    for sub in priv-app app; do
      echo "== /$r/$sub =="
      debugfs -R "ls -l /$r/$sub" system.img 2>/dev/null | awk '{print $NF}' | grep -v '^\.\{1,2\}$' || echo "(absent)"
    done
  done
fi
echo "===== END LISTING ====="

# Copy a guest-relative path (e.g. product/priv-app/Phonesky) into out/.
copy_path() { # rel path under image root
  local rel="$1"
  mkdir -p "out/$(dirname "$rel")"
  if [ "$MOUNTED" = 1 ]; then
    if [ -e "$MNT/$rel" ]; then
      cp -a "$MNT/$rel" "out/$(dirname "$rel")/"
      echo "kept /$rel"
      return 0
    fi
  else
    if debugfs -R "stat /$rel" system.img >/dev/null 2>&1; then
      debugfs -R "rdump /$rel out/$(dirname "$rel")" system.img >/dev/null 2>&1 || true
      if [ -e "out/$rel" ]; then echo "kept /$rel"; return 0; fi
      echo "WARN could not extract /$rel"
    fi
  fi
  return 1
}

# All app dirs (rel paths) whose NAME matches a pattern, any partition.
app_dirs_matching() { # extended regex, case-insensitive, on dir name
  local pat="$1" r sub d
  for r in $ROOTS; do
    for sub in priv-app app; do
      if [ "$MOUNTED" = 1 ]; then
        [ -d "$MNT/$r/$sub" ] || continue
        for d in "$MNT/$r/$sub"/*/; do
          [ -d "$d" ] || continue
          basename "$d" | grep -qiE "$pat" && echo "$r/$sub/$(basename "$d")"
        done
      else
        debugfs -R "ls -l /$r/$sub" system.img 2>/dev/null | awk '{print $NF}' \
          | grep -viE '^\.\{1,2\}$' | grep -iE "$pat" \
          | while read -r name; do echo "$r/$sub/$name"; done
      fi
    done
  done
}

# Does an extracted app dir's APK carry this package? (binary manifest
# strings contain the package name; no aapt needed)
apk_has_package() { # extracted dir under out/, package
  local dir="$1" pkg="$2" apk
  for apk in "$dir"/*.apk; do
    [ -f "$apk" ] || continue
    if strings "$apk" 2>/dev/null | grep -q "^$pkg\$"; then return 0; fi
    if unzip -p "$apk" AndroidManifest.xml 2>/dev/null | strings | grep -q "$pkg"; then return 0; fi
  done
  return 1
}

# 2. Pattern search. GMS first, confirmed by package identity.
GMS_FOUND=0
for rel in $(app_dirs_matching 'gms|prebuiltgms|google.*play.*services|playservices'); do
  echo "GMS candidate: /$rel"
  if copy_path "$rel"; then
    if apk_has_package "out/$rel" "com.google.android.gms"; then
      echo "GMS confirmed by package com.google.android.gms at /$rel"
      GMS_FOUND=1
    else
      echo "WARN /$rel has no com.google.android.gms APK, keeping anyway as candidate"
    fi
  fi
done

# Play Store, Services Framework, login + the two run #27 proved exist.
for pat in 'phonesky|vending' 'googleservicesframework|^gsf$|servicesframework' \
           'googlelogin|loginservice' 'configupdater' 'googlepartnersetup|partnersetup'; do
  found=0
  for rel in $(app_dirs_matching "$pat"); do
    echo "candidate ($pat): /$rel"
    copy_path "$rel" && found=1
  done
  [ "$found" = 1 ] || echo "absent pattern $pat (skipped)"
done

# Permissions/sysconfig/framework the core apps need to be privileged:
# exact names first, then any google-named config in those dirs.
for r in $ROOTS; do
  for f in \
    etc/permissions/privapp-permissions-google.xml \
    etc/permissions/com.google.android.maps.xml \
    etc/sysconfig/google.xml \
    etc/sysconfig/google-hiddenapi-package-whitelist.xml \
    framework/com.google.android.maps.jar \
    etc/default-permissions/default-permissions-google.xml ; do
    copy_path "$r/$f" || true
  done
  if [ "$MOUNTED" = 1 ]; then
    for d in etc/permissions etc/sysconfig etc/default-permissions; do
      [ -d "$MNT/$r/$d" ] || continue
      for f in "$MNT/$r/$d"/*[Gg]oogle* "$MNT/$r/$d"/com.google.*; do
        [ -f "$f" ] && copy_path "$r/$d/$(basename "$f")" || true
      done
    done
  fi
done

# Hard requirement, by package identity where it matters: Play Store dir +
# GMS package + a services-framework dir. Fail loudly with the listing
# already in the log above.
FAIL=0
[ "$GMS_FOUND" = 1 ] || { echo "FATAL no APK with package com.google.android.gms found (see FULL LISTING above)"; FAIL=1; }
find out -type d \( -iname '*phonesky*' -o -iname '*vending*' \) | grep -q . \
  || { echo "FATAL Play Store (Phonesky/Vending) missing"; FAIL=1; }
find out -type d \( -iname '*googleservicesframework*' -o -iname 'gsf' -o -iname '*servicesframework*' \) | grep -q . \
  || { echo "FATAL GoogleServicesFramework missing"; FAIL=1; }
[ "$FAIL" = 0 ] || exit 1

find out -type f -printf "%s %p\n" | sort -rn | head -n 40
du -sh out
(cd out && zip -r -q -9 ../core-gapps-overlay.zip .)
sha256sum core-gapps-overlay.zip | tee core-gapps-overlay.zip.sha256
ls -l core-gapps-overlay.zip
