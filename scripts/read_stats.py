#!/usr/bin/env python3
"""Reads a NestBox measurement build's tawcroot statistics.

A measurement build (scripts/build_tawcroot.sh with EXTRA_CFLAGS="-DTAWCROOT_STATS
-DTAWCROOT_FASTPATH=1", then ./gradlew assembleDebug -Pstats) saves
/sdcard/Nestbox/logs/stats-<machine>-<time>.bin and .txt when a machine is powered off.
The fast path stays on, so every trap counted here is one that still went through SIGSYS:
what a guest bionic that translates paths itself would save. Builds with
scripts/patch_tawcroot_binder.py also count fast-path calls (at nr + 512), shown as "fast".

Usage: python scripts/read_stats.py stats-vm1-20261218-120000.bin [--top 25]
Layout: tawcroot/include/stats.h (struct tawcroot_stats_file, magic "tawcsta5").
"""
import argparse
import os
import struct
import sys

MAGIC = 0x7461776373746135
NR = 1024
HEADER_WORDS = 56
# Calls tawcroot's fast path rewrites (tawcroot/src/fastpath.c, eligible()).
FASTPATH = {"getuid", "geteuid", "getgid", "getegid", "openat", "close", "newfstatat", "fstat", "statx",
            "readlinkat", "faccessat", "faccessat2", "getdents64", "getcwd",
            # scripts/patch_tawcroot_binder.py
            "ioctl", "sendmsg", "sendto", "prctl", "dup", "dup3", "fcntl"}
FAST = 512  # fast-path calls are counted at nr + FAST

# arm64 (asm-generic) syscall numbers
NAMES = {
    17: "getcwd", 19: "eventfd2", 20: "epoll_create1", 21: "epoll_ctl", 22: "epoll_pwait", 23: "dup",
    24: "dup3", 25: "fcntl", 29: "ioctl", 33: "mknodat", 34: "mkdirat", 35: "unlinkat", 36: "symlinkat",
    37: "linkat", 38: "renameat", 40: "mount", 43: "statfs", 44: "fstatfs", 46: "ftruncate", 48: "faccessat",
    49: "chdir", 50: "fchdir", 51: "chroot", 52: "fchmod", 53: "fchmodat", 54: "fchownat", 55: "fchown",
    56: "openat", 57: "close", 59: "pipe2", 61: "getdents64", 62: "lseek", 63: "read", 64: "write",
    65: "readv", 66: "writev", 67: "pread64", 68: "pwrite64", 71: "sendfile", 72: "pselect6", 73: "ppoll",
    78: "readlinkat", 79: "newfstatat", 80: "fstat", 82: "fsync", 88: "utimensat", 93: "exit",
    94: "exit_group", 96: "set_tid_address", 98: "futex", 99: "set_robust_list", 101: "nanosleep",
    113: "clock_gettime", 117: "ptrace", 122: "sched_setaffinity", 123: "sched_getaffinity",
    124: "sched_yield", 129: "kill", 130: "tkill", 131: "tgkill", 134: "rt_sigaction",
    135: "rt_sigprocmask", 139: "rt_sigreturn", 140: "setpriority", 141: "getpriority", 142: "reboot",
    143: "setregid", 144: "setgid", 145: "setreuid", 146: "setuid", 147: "setresuid", 148: "getresuid",
    149: "setresgid", 150: "getresgid", 151: "setfsuid", 152: "setfsgid", 154: "setpgid", 155: "getpgid",
    156: "getsid", 157: "setsid", 158: "getgroups", 159: "setgroups", 160: "uname", 161: "sethostname",
    163: "getrlimit", 164: "setrlimit", 165: "getrusage", 166: "umask", 167: "prctl", 172: "getpid",
    173: "getppid", 174: "getuid", 175: "geteuid", 176: "getgid", 177: "getegid", 178: "gettid",
    179: "sysinfo", 198: "socket", 199: "socketpair", 200: "bind", 201: "listen", 202: "accept",
    203: "connect", 204: "getsockname", 205: "getpeername", 206: "sendto", 207: "recvfrom",
    208: "setsockopt", 209: "getsockopt", 210: "shutdown", 211: "sendmsg", 212: "recvmsg", 214: "brk",
    215: "munmap", 216: "mremap", 220: "clone", 221: "execve", 222: "mmap", 226: "mprotect",
    233: "madvise", 242: "accept4", 260: "wait4", 261: "prlimit64", 268: "setns", 277: "seccomp",
    278: "getrandom", 279: "memfd_create", 281: "execveat", 291: "statx", 424: "pidfd_send_signal",
    434: "pidfd_open", 435: "clone3", 436: "close_range", 437: "openat2", 439: "faccessat2",
}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("file")
    ap.add_argument("--top", type=int, default=25)
    opt = ap.parse_args()

    raw = open(opt.file, "rb").read()
    need = 8 * (HEADER_WORDS + 4 * NR)
    if len(raw) < need:
        sys.exit(f"{opt.file}: {len(raw)} bytes, expected at least {need}")
    w = struct.unpack_from(f"<{HEADER_WORDS + 4 * NR}Q", raw)
    if w[0] != MAGIC:
        sys.exit(f"{opt.file}: not a tawcroot stats file (magic {w[0]:#x})")
    freq = w[1] or 1
    execs, exec_prep, children, child_init, sessions = w[2:7]
    pc_lookups, pc_hits = w[48], w[49]
    events = w[50:56]
    count = w[HEADER_WORDS:HEADER_WORDS + NR]
    ticks = w[HEADER_WORDS + NR:HEADER_WORDS + 2 * NR]
    inner = w[HEADER_WORDS + 2 * NR:HEADER_WORDS + 3 * NR]

    meta = {}
    txt = os.path.splitext(opt.file)[0] + ".txt"
    if os.path.isfile(txt):
        for line in open(txt, encoding="utf-8"):
            k, _, v = line.strip().partition("=")
            meta[k] = v
    secs = float(meta.get("seconds", 0) or 0)

    fast = count[FAST:]
    count, ticks, inner = count[:FAST], ticks[:FAST], inner[:FAST]
    traps = sum(count)
    handler = sum(ticks) / freq
    print(f"File: {opt.file}")
    for k in ("phone", "app", "rom", "preset", "res", "gpu", "lowMemory"):
        if k in meta:
            print(f"  {k}: {meta[k]}")
    print()
    print(f"Run time:            {secs:,.0f} s" if secs else "Run time:            unknown (no .txt)")
    print(f"Traps still slow:    {traps:,}" + (f"  ({traps / secs:,.0f} per second)" if secs else ""))
    # Handler time is wall time: a blocking call (binder ioctl, futex, recv) counts its wait too.
    BLOCKING = {29, 98, 63, 207, 212, 22, 73, 72, 260, 101}
    busy = sum(ticks[n] for n in range(FAST) if n not in BLOCKING) / freq
    if sum(fast):
        print(f"Fast-path calls:     {sum(fast):,}" + (f"  ({sum(fast) / secs:,.0f} per second, no trap)" if secs else ""))
    print(f"Time in handlers:    {handler:,.1f} s wall (includes waiting in blocking calls such as binder)")
    print(f"  non-blocking calls {busy:,.1f} s" + (f"  (about {100 * busy / secs:.0f}% of one core)" if secs else ""))
    print(f"Avg per trap:        {1e6 * handler / max(traps, 1):.1f} us (signal delivery is extra)")
    print(f"Guest programs run:  {execs:,} (prepare {exec_prep / freq:.1f} s, start-up {child_init / freq:.1f} s over {children:,})")
    print(f"Sessions:            {sessions:,}")
    if pc_lookups:
        print(f"Path cache:          {pc_hits:,} / {pc_lookups:,} hits ({100 * pc_hits / pc_lookups:.0f}%)")
    print(f"Events:              procfd_readlink={events[0]:,} dirfd_lift={events[1]:,} fstat_nlink={events[2]:,} "
          f"getdents_classify={events[3]:,} ro_bind_fd={events[4]:,} fdpath_hit={events[5]:,}")
    print()

    rows = sorted(((ticks[n], count[n], n) for n in range(FAST) if count[n]), reverse=True)[:opt.top]
    print(f"{'syscall':<20}{'traps':>12}{'per s':>9}{'time s':>9}{'share':>7}{'avg us':>9}{'inner':>9}{'fast':>12}  fast path")
    for t, c, n in rows:
        name = NAMES.get(n, f"nr{n}")
        fp = "yes (missed)" if name in FASTPATH else "-"
        per = f"{c / secs:,.0f}" if secs else "-"
        print(f"{name:<20}{c:>12,}{per:>9}{t / freq:>9.2f}{100 * t / max(sum(ticks), 1):>6.0f}%"
              f"{1e6 * t / freq / c:>9.1f}{inner[n] / c:>9.1f}{fast[n]:>12,}  {fp}")
    print()
    print("'fast path: yes (missed)' = a call the fast path covers that still trapped (first call at a site,")
    print("JIT code, or a site it cannot patch); 'fast' = calls that skipped the trap. 'inner' = real syscalls tawcroot made per trap.")
    print("ioctl, futex, read, recv*, epoll/poll, wait4, nanosleep can block: their time is mostly waiting.")


if __name__ == "__main__":
    main()
