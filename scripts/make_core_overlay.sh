#!/usr/bin/env bash
# Build the slim ROM core Google overlay in CI (the GAPPS system.img is
# 2.6 GB extracted; it does not fit the local workspace quota, CI disk does).
# Downloads the official Waydroid GAPPS image, extracts ONLY the core Google
# apps Play Store needs, and zips them mirroring the guest tree
# (product/priv-app/..., system_ext/priv-app/..., */etc/...). The app
# downloads this overlay next to the VANILLA system image and verifies it
# against the .sha256 published beside it in the same GitHub release.
#
# v1.4.2 fix: run #25 slim-core failed with "FATAL core app missing:
# PrebuiltGmsCore" — only Phonesky lives in /product/priv-app in this
# image; PrebuiltGmsCore / GoogleServicesFramework / GoogleLoginService
# are NOT there (LineageOS GAPPS puts GMS in system_ext). So nothing here
# assumes a partition any more: every app/file is searched across all
# partitions that can carry it, and extracted from wherever it actually
# is, mirrored at that same guest path. Core apps still fail loudly.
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

# Partitions inside the system image that can carry apps/config. The image
# root is the system partition (SAR layout): product/ and system_ext/ sit
# under it, guest /product and /system_ext symlink to them.
PARTITIONS="/product /system_ext /system /system/product /system/system_ext"

# What is actually in the image (printed to the CI log for the record).
for p in $PARTITIONS; do
  for d in "$p/priv-app" "$p/app" "$p/etc/permissions" "$p/etc/sysconfig"; do
    echo "== $d =="
    debugfs -R "ls -l $d" system.img 2>/dev/null | awk '{print $NF}' | grep -v '^\.\{1,2\}$' || true
  done
done

exists() { debugfs -R "stat $1" system.img >/dev/null 2>&1; }

extract() { # guest path -> out/<same path>; returns 0 only if extracted
  local guest="$1"
  local dest="out$(dirname "$guest")"
  mkdir -p "$dest"
  if exists "$guest"; then
    debugfs -R "rdump $guest $dest" system.img >/dev/null 2>&1 || true
    # rdump of a single file lands as dest/<basename>; of a dir as dest/<dirname>
    if [ -e "$dest/$(basename "$guest")" ]; then
      echo "kept $guest"
      return 0
    fi
    echo "WARN could not extract $guest"
  fi
  return 1
}

# Search every partition for an app dir; extract from the first hit.
# Prints the guest path it was found at (empty if nowhere).
find_app() { # app name
  local app="$1" p
  for p in $PARTITIONS; do
    for sub in priv-app app; do
      if extract "$p/$sub/$app"; then
        echo "found $app at $p/$sub/$app"
        return 0
      fi
    done
  done
  echo "absent $app in every partition (skipped)"
  return 1
}

# Search every partition for a config file by its path under the partition.
find_file() { # path under partition, e.g. etc/permissions/privapp-permissions-google.xml
  local rel="$1" p
  for p in $PARTITIONS; do
    if extract "$p/$rel"; then
      echo "found $rel at $p/$rel"
      return 0
    fi
  done
  echo "absent $rel in every partition (skipped)"
  return 1
}

# Core Google: Play Store + Play services + Services Framework + login.
for app in PrebuiltGmsCore Phonesky GoogleServicesFramework GoogleLoginService ConfigUpdater GooglePartnerSetup; do
  find_app "$app" || true
done
# Permissions/sysconfig/framework the core apps need to be privileged.
for f in \
  etc/permissions/privapp-permissions-google.xml \
  etc/permissions/com.google.android.maps.xml \
  etc/sysconfig/google.xml \
  etc/sysconfig/google-hiddenapi-package-whitelist.xml \
  framework/com.google.android.maps.jar \
  etc/default-permissions/default-permissions-google.xml ; do
  find_file "$f" || true
done

# Hard requirement: without these three there is no Play Store. Fail loudly,
# wherever in the overlay tree they were found.
for app in PrebuiltGmsCore Phonesky GoogleServicesFramework; do
  if ! find out -type d -name "$app" | grep -q .; then
    echo "FATAL core app missing: $app (searched: $PARTITIONS)"
    exit 1
  fi
done

find out -type f -printf "%s %p\n" | sort -rn | head -n 40
du -sh out
(cd out && zip -r -q -9 ../core-gapps-overlay.zip .)
sha256sum core-gapps-overlay.zip | tee core-gapps-overlay.zip.sha256
ls -l core-gapps-overlay.zip
