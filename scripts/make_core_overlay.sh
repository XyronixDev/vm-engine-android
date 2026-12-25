#!/usr/bin/env bash
# Build the slim ROM core Google overlay in CI (the GAPPS system.img is
# 2.6 GB extracted; it does not fit the local workspace quota, CI disk does).
# Downloads the official Waydroid GAPPS image, extracts ONLY the core Google
# apps Play Store needs, and zips them mirroring the guest tree
# (product/priv-app/..., product/etc/...). The app downloads this overlay
# next to the VANILLA system image and verifies it against the .sha256
# published beside it in the same GitHub release.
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

# What is actually in the image (printed to the CI log for the record).
for d in /product/priv-app /product/app /system/priv-app /product/etc/permissions /product/etc/sysconfig; do
  echo "== $d =="
  debugfs -R "ls -l $d" system.img 2>/dev/null | awk '{print $NF}' | grep -v '^\.\{1,2\}$' || true
done

extract() { # guest path -> out/<same path>
  local guest="$1"
  local dest="out$(dirname "$guest")"
  mkdir -p "$dest"
  if debugfs -R "stat $guest" system.img >/dev/null 2>&1; then
    debugfs -R "rdump $guest $dest" system.img >/dev/null 2>&1 || true
    # rdump of a single file lands as dest/<basename>; of a dir as dest/<dirname>
    if [ -e "$dest/$(basename "$guest")" ]; then
      echo "kept $guest"
    else
      echo "WARN could not extract $guest"
    fi
  else
    echo "absent $guest (skipped)"
  fi
}

# Core Google: Play Store + Play services + Services Framework + login.
for app in PrebuiltGmsCore Phonesky GoogleServicesFramework GoogleLoginService ConfigUpdater GooglePartnerSetup; do
  extract "/product/priv-app/$app"
done
# Permissions/sysconfig/framework the core apps need to be privileged.
for f in \
  /product/etc/permissions/privapp-permissions-google.xml \
  /product/etc/permissions/com.google.android.maps.xml \
  /product/etc/sysconfig/google.xml \
  /product/etc/sysconfig/google-hiddenapi-package-whitelist.xml \
  /product/framework/com.google.android.maps.jar \
  /product/etc/default-permissions/default-permissions-google.xml ; do
  extract "$f"
done

# Hard requirement: without these three there is no Play Store. Fail loudly.
for app in PrebuiltGmsCore Phonesky GoogleServicesFramework; do
  test -d "out/product/priv-app/$app" || { echo "FATAL core app missing: $app"; exit 1; }
done

find out -type f -printf "%s %p\n" | sort -rn | head -n 40
du -sh out
(cd out && zip -r -q -9 ../core-gapps-overlay.zip .)
sha256sum core-gapps-overlay.zip | tee core-gapps-overlay.zip.sha256
ls -l core-gapps-overlay.zip
