# VM Engine — attribution

VM Engine (com.xyronixdev.vmengine) is a fork of **NestBox**
(github.com/rifatrajbd/NestBox-An-Android-Emulator-Support-Lineage-OS),
licensed under **GNU GPL v3.0** (see LICENSE). Changes in this fork:
renamed to VM Engine, English UI, exactly one guest system
(Android 13, LineageOS 20 GAPPS arm64_only Waydroid image), root (su) on by
default with a Root Management test, Select System first screen,
dummy snapshot/maintenance actions removed, all features free
(no VIP, no ads, no paywall).

Engine: **Wayondroid** (github.com/yoro1836/wayondroid, GPL-3.0;
its tawcroot runtime is MIT) — tawcroot seccomp userspace container,
userspace binder (binderd), gfxstream GPU. Native engine libraries are
fetched/built from those projects by scripts/fetch_engines.py,
scripts/build_tawcroot.sh and scripts/build_helper.sh (which also
builds scripts/nbsu.c, the guest su).

Guest system image: official **Waydroid** LineageOS 18.1 arm64 GAPPS
system + MAINLINE vendor zips (build 20250628), downloaded at runtime
from SourceForge with SHA-256 verification. LineageOS is Apache-2.0 /
GPL as applicable; Google apps in the GAPPS image are Google's.

No X8 Sandbox code, ROM, native libraries or assets are used.
