"""Nestbox patch for tawcroot (Wayondroid a45f80b): binder and socket calls skip the SIGSYS trap.

A measurement run (scripts/read_stats.py, Android 13, Max preset) still showed about 6,100
traps a second after the fast path. The top ones were ioctl (binder, ~2,600/s), sendmsg
(~1,500/s), prctl, dup and sendto. None of them is on the fast path's allowlist, so each one
pays full signal delivery (kernel signal frame, handler, sigreturn) on top of the real work.

Their handlers don't need the signal context: sendmsg, sendto, prctl, dup, dup3 and fcntl
never read it. Binder ioctl reads it for one thing only: the guest's signal mask, so a pending
signal can cancel a blocked wait in binderd. The fast path already has that mask (it saves it
when it blocks signals around the call), so ioctl gets a small stand-in context holding just
uc_sigmask. Blocking and cancelling stay exactly as on the trap path.

Stats builds also count fast-path calls, at index nr + 512 of the trap table, so read_stats.py
can show how many calls left the slow path.
"""
import sys

path = sys.argv[1]
s = open(path, encoding="utf-8").read()


def swap(old, new, what):
    global s
    if s.count(old) != 1:
        raise SystemExit(what + " not found")
    s = s.replace(old, new)


swap('''	case TAWC_SYS_getcwd:
		return 1;''', '''	case TAWC_SYS_getcwd:
	/* nb_binder_fast: uc-free handlers; ioctl gets a stand-in uc */
	case TAWC_SYS_ioctl: case TAWC_SYS_sendmsg: case TAWC_SYS_sendto:
	case TAWC_SYS_prctl: case TAWC_SYS_dup: case TAWC_SYS_dup3:
	case TAWC_SYS_fcntl:
		return 1;''', "eligible list")

swap('''#include "sysnr.h"
#include "usercopy.h"''', '''#include "sysnr.h"
#include "usercopy.h"
#include "stats.h"
#include <stddef.h>''', "includes")

old_entry = s[s.index("long tawcroot_fast_entry(long a, long b, long c, long d, long e, long f,\n\t\t\t long nr)\n{"):]
old_entry = old_entry[:old_entry.index("\treturn rv;\n}\n") + len("\treturn rv;\n}\n")]
new_entry = '''long tawcroot_fast_entry(long a, long b, long c, long d, long e, long f,
			 long nr)
{
	uint64_t old = 0;
#if TAWCROOT_FASTPATH == 1
	uint64_t all = ~((uint64_t)1 << (SIGSYS - 1));
	int mask = __atomic_load_n(&g_caught, __ATOMIC_RELAXED);
	if (mask)
		TAWC_RAW(TAWC_SYS_rt_sigprocmask, SIG_SETMASK, (long)&all,
			 (long)&old, 8, 0, 0);
	else
#endif
	if (nr == TAWC_SYS_ioctl)
		TAWC_RAW(TAWC_SYS_rt_sigprocmask, SIG_BLOCK, 0, (long)&old, 8,
			 0, 0);
	tawcroot_syscall_args args = {
		.nr = nr, .a = a, .b = b, .c = c, .d = d, .e = e, .f = f,
	};
	/* Binder reads only uc_sigmask (the guest's mask, before the
	 * block above), to cancel a blocked wait on a pending signal. */
	union {
		ucontext_t uc;
		unsigned char head[offsetof(ucontext_t, uc_sigmask) + 8];
	} *fake = 0;
	_Alignas(16) unsigned char fake_buf[offsetof(ucontext_t, uc_sigmask) + 8];
	if (nr == TAWC_SYS_ioctl) {
		fake = (void *)fake_buf;
		*(uint64_t *)(fake_buf + offsetof(ucontext_t, uc_sigmask)) = old;
	}
#ifdef TAWCROOT_STATS
	uint64_t stats_t0 = tawcroot_stats_now();
	uint64_t stats_i0 = tawcroot_stats_inner_seen();
#endif
	long rv = tawcroot_fs_sync();
	if (!rv) rv = tawcroot_dispatch_call(&args, fake ? &fake->uc : NULL);
#ifdef TAWCROOT_STATS
	tawcroot_stats_trap(nr + 512, tawcroot_stats_now() - stats_t0,
			    tawcroot_stats_inner_seen() - stats_i0);
#endif
#if TAWCROOT_FASTPATH == 1
	if (mask)
		TAWC_RAW(TAWC_SYS_rt_sigprocmask, SIG_SETMASK, (long)&old, 0, 8,
			 0, 0);
#endif
	return rv;
}
'''
s = s.replace(old_entry, new_entry)
open(path, "w", encoding="utf-8", newline="\n").write(s)
