"""NestBox patch for Wayondroid's rootless helper (a45f80b), app/src/main/cpp/rootless.

Adds the machine overlay NestBox applies before every boot (the first one included):

1. <instance>/nestbox.prop: system properties for the guest, written as a marked block at the end
   of /system/product/etc/build.prop on every start (product loads last, so it wins).
2. <instance>/nestbox.remove: guest paths to delete before boot (one per line), e.g. bloat apps,
   /system/xbin/su when root is off.
3. <instance>/nestbox.files/: a tree copied over the guest's root with its file modes (NestBox's su
   with the set-uid bit, nb-runas, files a ROM ships in assets/guest/<rom id>/).
4. <instance>/nestbox.shared: a phone folder (one path) bound at the guest's /nestbox_host and
   mounted at /data/media/0/Host, which apps see as /sdcard/Host. The mount runs on post-fs-data
   from /product/etc/init/nestbox-shared.rc, which init parses before vine-rootless.rc, so the
   recursive /data/media binds that make /storage carry it along.

Usage: python3 scripts/patch_helper.py <wayondroid-source>/app/src/main/cpp/rootless
       (patches rootless_prep.cpp and rootless_instance.cpp in that folder)
"""
import os
import sys

folder = sys.argv[1]
path = os.path.join(folder, "rootless_prep.cpp")
s = open(path, encoding="utf-8").read()
if "nb_apply_overlay" in s:
    raise SystemExit("already patched: start from a clean copy of rootless_prep.cpp")

s = s.replace("#include <dirent.h>\n", "#include <dirent.h>\n#include <fcntl.h>\n#include <vector>\n", 1)

helpers = r'''
// ---- NestBox additions (see scripts/patch_helper.py) ----
namespace {

// nestbox.files: copies a tree over the rootfs, keeping each file's mode (set-uid included)
bool nb_copy_tree(const std::string& src, const std::string& dst, std::string* error) {
    DIR* d = opendir(src.c_str());
    if (!d) return true;
    bool ok = true;
    while (dirent* e = readdir(d)) {
        const std::string n = e->d_name;
        if (n == "." || n == "..") continue;
        const std::string from = src + "/" + n, to = dst + "/" + n;
        struct stat st{};
        if (lstat(from.c_str(), &st) != 0) continue;
        if (S_ISDIR(st.st_mode)) {
            ok = mkdirs_or_fail(to, error) && nb_copy_tree(from, to, error);
        } else if (S_ISREG(st.st_mode)) {
            struct stat old{};
            if (lstat(to.c_str(), &old) == 0 && !S_ISREG(old.st_mode)) ok = remove_if_exists(to, error);
            ok = ok && copy_mode(from, to, st.st_mode & 07777, error);
        }
        if (!ok) break;
    }
    closedir(d);
    return ok;
}

// nestbox.remove deleted, nestbox.prop into a marked block of /system/product/etc/build.prop,
// nestbox.files copied, the shared folder mount
bool nb_apply_overlay(const Layout& l, std::string* error) {
    const std::string R = l.rootfs;
    if (const auto list = read_file(l.instance + "/nestbox.remove")) {
        size_t at = 0;
        while (at < list->size()) {
            size_t nl = list->find('\n', at);
            std::string p = list->substr(at, nl == std::string::npos ? std::string::npos : nl - at);
            at = nl == std::string::npos ? list->size() : nl + 1;
            while (!p.empty() && (p.back() == '\r' || p.back() == ' ')) p.pop_back();
            if (p.size() < 2 || p[0] != '/' || p.find("..") != std::string::npos) continue;
            if (!remove_if_exists(R + p, error)) return false;
        }
    }
    const std::string props = read_file(l.instance + "/nestbox.prop").value_or("");
    const std::string prop = R + "/system/product/etc/build.prop";
    std::string text = read_file(prop).value_or("");
    const size_t b = text.find("\n# nestbox-begin");
    if (b != std::string::npos) {
        const size_t e = text.find("# nestbox-end", b);
        text.erase(b, e == std::string::npos ? std::string::npos : e + 14 - b);
    }
    while (!text.empty() && text.back() == '\n') text.pop_back();
    if (!props.empty()) text += "\n# nestbox-begin\n" + props + "\n# nestbox-end\n";
    else text += "\n";
    if (!mkdirs_or_fail(R + "/system/product/etc", error) || !write_mode(prop, text, 0644, error)) return false;
    if (!nb_copy_tree(l.instance + "/nestbox.files", R, error)) return false;
    const std::string init_dir = R + "/system/product/etc/init";
    // left by NestBox 0.6-0.7 (Android 10 port)
    if (!remove_if_exists(init_dir + "/nestbox-storage-q.rc", error)) return false;
    const std::string shared_rc = init_dir + "/nestbox-shared.rc";
    if (!is_regular_file(l.instance + "/nestbox.shared")) return remove_if_exists(shared_rc, error);
    return mkdirs_or_fail(R + "/nestbox_host", error) && mkdirs_or_fail(init_dir, error) &&
           write_mode(shared_rc,
                      "# NestBox shared folder: the phone's folder (bound at /nestbox_host) as /sdcard/Host\n"
                      "on post-fs-data\n"
                      "    mkdir /data/media/0 0770 media_rw media_rw\n"
                      "    mkdir /data/media/0/Host 0770 media_rw media_rw\n"
                      "    mount none /nestbox_host /data/media/0/Host bind\n",
                      0644, error);
}

} // namespace
'''

anchor = "bool prepare_rootfs(const Layout& l, const PrepOptions& o, std::string* error) {\n"
if anchor not in s:
    raise SystemExit("prepare_rootfs not found")
s = s.replace(anchor, helpers + "\n" + anchor, 1)

tail = "    return mkdirs_or_fail(l.run + \"/pulse\", error);\n}"
if tail not in s:
    raise SystemExit("prepare_rootfs end not found")
s = s.replace(tail, "    if (!mkdirs_or_fail(l.run + \"/pulse\", error)) return false;\n    return nb_apply_overlay(l, error);\n}", 1)


# ---- VM Engine fixes (phone-proven 2026-12-24/25, OnePlus DN2101 Android 13) ----
# 1. The tawcroot loader is arm64-only: it cannot exec 32-bit guest binaries even when the
#    host CPU supports AArch32. Android 11 then dies in early-init: init starts
#    boringssl_self_test32 (reboot_on_failure), execv fails "Exec format error", init shuts
#    the guest down (exit 139). So the guest is ALWAYS presented as 64-bit only.
#    v1.0.2 phone test proved the first attempt did not fire, for two measured reasons:
#    a) props_64bit_only only matched ro.<partition>.product.cpu.abilist32; the plain
#       ro.product.cpu.abilist32 (system/product build.prop) never matched, and the
#       product/system_ext build.prop files were not in the edited list at all.
#       kmsg showed init.zygote64_32.rc still imported and the abilist32 trigger firing.
#    b) The rc strip targeted /system/etc/init/boringssl_self_test.rc, which does not
#       exist in this image: the service is defined in /system/etc/init/hw/init.rc
#       (trigger at line 85) and the vendor copy is boringssl_self_test32_vendor.
old = "    const bool own_audio_hal = !o.host_has_32bit && is_regular_file(hal_service) &&"
assert s.count(old) == 1
s = s.replace(old, "    const bool own_audio_hal = is_regular_file(hal_service) &&", 1)
old = "    if (!o.host_has_32bit) {"
assert s.count(old) == 1
s = s.replace(old, "    if (true) {  // VM Engine: guest is always 64-bit only (see patch_helper.py)", 1)

# 1a. props_64bit_only: also match the plain ro.product.cpu.abilist* keys.
old = """        if (rest == ".product.cpu.abilist") line = key + "=arm64-v8a";
        else if (rest == ".product.cpu.abilist32") line = key + "=";"""
assert s.count(old) == 1
s = s.replace(old, """        if (rest == ".product.cpu.abilist" || key == "ro.product.cpu.abilist" ||
            key == "ro.product.cpu.abilist64")
            line = key + "=arm64-v8a";
        else if (rest == ".product.cpu.abilist32" || key == "ro.product.cpu.abilist32")
            line = key + "=";""", 1)

# 1b. Edit every partition build.prop that can carry abilist/zygote props.
old = '        for (const char* f : {"/system/build.prop", "/vendor/build.prop", "/vendor/odm/etc/build.prop"}) {'
assert s.count(old) == 1
s = s.replace(old, """        for (const char* f : {"/system/build.prop", "/system/product/etc/build.prop",
                              "/system/system_ext/etc/build.prop", "/vendor/build.prop",
                              "/vendor/odm/etc/build.prop", "/odm/etc/build.prop"}) {""", 1)

# 1c. Re-prepare after this fix: bump the rootfs stamp so a rootfs prepared by an
#     older build is re-extracted, but never delete the guest /data on re-extract.
old = 'const char* const kStampVersion = "vine-rootfs 1";'
assert s.count(old) == 1
s = s.replace(old, 'const char* const kStampVersion = "vine-rootfs vmengine-110";', 1)
old = "    if (!remove_if_exists(l.rootfs, error) || !remove_if_exists(l.store, error) || !remove_if_exists(l.data, error)) return false;"
assert s.count(old) == 1
s = s.replace(old, "    if (!remove_if_exists(l.rootfs, error) || !remove_if_exists(l.store, error)) return false;  // VM Engine: keep guest /data", 1)

# 2. Belt and braces, every boot inside nb_apply_overlay: strip every
#    boringssl_self_test32 trigger/service/exec_start from the rc files that
#    actually define it in this image (hw/init.rc + vendor rc), and write a
#    firing-proof status file the app shows in the boot log. No silent skips:
#    missing files are reported in the status line.
old = "    const std::string shared_rc = init_dir + \"/nestbox-shared.rc\";"
assert s.count(old) == 1
fix = r"""    {
        int nb_stripped = 0;
        std::string nb_missing;
        for (const char* rc_path : {"/system/etc/init/hw/init.rc",
                                    "/vendor/etc/init/boringssl_self_test.rc",
                                    "/system/etc/init/boringssl_self_test.rc"}) {
            const std::string full = R + rc_path;
            const auto text = read_file(full);
            if (!text) { nb_missing += std::string(" ") + rc_path; continue; }
            if (text->find("boringssl_self_test32") == std::string::npos) continue;
            std::string out;
            bool skipping = false;
            size_t at = 0;
            while (at < text->size()) {
                size_t nl = text->find('\n', at);
                std::string ln = text->substr(at, nl == std::string::npos ? std::string::npos : nl - at);
                at = nl == std::string::npos ? text->size() : nl + 1;
                const bool indented = !ln.empty() && (ln[0] == ' ' || ln[0] == '\t');
                if (!indented)
                    skipping = ln.find("boringssl_self_test32") != std::string::npos ||
                               ln.find("ro.product.cpu.abilist32") != std::string::npos;
                if (skipping || ln.find("boringssl_self_test32") != std::string::npos) {
                    ++nb_stripped;
                    continue;
                }
                out += ln + "\n";
            }
            if (!write_mode(full, out, 0644, error)) return false;
        }
        // Firing proof: abilist32 must read empty in every build.prop we can see.
        int nb_props = 0;
        for (const char* f : {"/system/build.prop", "/system/product/etc/build.prop",
                              "/system/system_ext/etc/build.prop", "/vendor/build.prop",
                              "/vendor/odm/etc/build.prop", "/odm/etc/build.prop"}) {
            const auto text = read_file(R + f);
            if (!text) continue;
            size_t at = 0;
            while (at < text->size()) {
                size_t nl = text->find('\n', at);
                std::string ln = text->substr(at, nl == std::string::npos ? std::string::npos : nl - at);
                at = nl == std::string::npos ? text->size() : nl + 1;
                if (ln.find("cpu.abilist32=") != std::string::npos &&
                    ln.substr(ln.find('=') + 1).find_first_not_of(" \r") != std::string::npos)
                    ++nb_props;
            }
        }
        const std::string status =
            "[vmengine] 64-bit only applied: abilist32 cleared (" +
            std::to_string(nb_props) + " non-empty left), boringssl32 stripped (" +
            std::to_string(nb_stripped) + " lines)" +
            (nb_missing.empty() ? "" : ", rc not found:" + nb_missing) + "\n";
        fprintf(stderr, "%s", status.c_str());
        write_file(l.instance + "/nb64-status.txt", status);
    }
    {
        // mdnsd aborts in this guest: tawcroot hands it fds >= FD_SETSIZE and
        // FORTIFY FD_SET kills it (phone tombstone 2026-12-25, fd 1071). It is
        // not fatal to boot, but a crash-looping service is noise and load, and
        // mDNS discovery is not needed inside the VM. Drop its service block.
        for (const char* rc_path : {"/system/etc/init/mdnsd.rc",
                                    "/system/etc/init/netd.rc",
                                    "/system/etc/init/hw/init.rc"}) {
            const std::string full = R + rc_path;
            const auto text = read_file(full);
            if (!text || text->find("service mdnsd") == std::string::npos) continue;
            std::string out;
            bool skipping = false;
            size_t at = 0;
            while (at < text->size()) {
                size_t nl = text->find('\n', at);
                std::string ln = text->substr(at, nl == std::string::npos ? std::string::npos : nl - at);
                at = nl == std::string::npos ? text->size() : nl + 1;
                const bool indented = !ln.empty() && (ln[0] == ' ' || ln[0] == '\t');
                if (!indented) skipping = ln.rfind("service mdnsd", 0) == 0;
                if (skipping) continue;
                out += ln + "\n";
            }
            if (!write_mode(full, out, 0644, error)) return false;
            fprintf(stderr, "[vmengine] mdnsd service disabled (%s)\n", rc_path);
        }
    }
"""
s = s.replace(old, fix + old, 1)

# 3. Android 11 vendor has no ANGLE (mesa/swiftshader only, verified in the image):
#    ro.hardware.egl=angle makes SurfaceFlinger/zygote fail to load EGL. Use mesa
#    when libEGL_angle.so is absent.
old = '           "ro.hardware.egl=angle\\n" +'
assert s.count(old) == 1, "egl line not found"
s = s.replace(old, '           std::string("ro.hardware.egl=") + (has_angle ? "angle" : "mesa") + "\\n" +', 1)
old = "std::string waydroid_prop(int dpi, bool gpu) {"
assert s.count(old) == 1
s = s.replace(old, "std::string waydroid_prop(int dpi, bool gpu, bool has_angle) {", 1)
old = "waydroid_prop(o.dpi, o.gpu)"
assert s.count(old) == 1
s = s.replace(old, 'waydroid_prop(o.dpi, o.gpu, is_regular_file(R + "/vendor/lib64/egl/libEGL_angle.so"))', 1)

open(path, "w", encoding="utf-8").write(s)
print("patched", path)

# rootless_instance.cpp: the shared folder joins the runtime's binds (init and exec alike)
ipath = os.path.join(folder, "rootless_instance.cpp")
t = open(ipath, encoding="utf-8").read()
if "nestbox.shared" in t:
    raise SystemExit("already patched: start from a clean copy of rootless_instance.cpp")
old = """             "/dev/pts:/dev/pts", l.run + ":/run/user/1000"}) {
        out.push_back("-b");
        out.push_back(b);
    }
    return out;
}"""
new = """             "/dev/pts:/dev/pts", l.run + ":/run/user/1000"}) {
        out.push_back("-b");
        out.push_back(b);
    }
    // NestBox: the phone folder shared with the guest (see patch_helper.py)
    if (const auto shared = read_file(l.instance + "/nestbox.shared")) {
        std::string host = *shared;
        while (!host.empty() && (host.back() == '\\n' || host.back() == '\\r' || host.back() == ' ')) host.pop_back();
        struct stat st{};
        if (!host.empty() && host[0] == '/' && host.find(':') == std::string::npos && stat(host.c_str(), &st) == 0 &&
            S_ISDIR(st.st_mode)) {
            out.push_back("-b");
            out.push_back(host + ":/nestbox_host");
        }
    }
    return out;
}"""
if old not in t:
    raise SystemExit("binds() not found in rootless_instance.cpp")
t = t.replace(old, new, 1)
open(ipath, "w", encoding="utf-8").write(t)
print("patched", ipath)
