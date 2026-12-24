"""Nestbox patch for tawcroot (Wayondroid a45f80b): forced socket buffer sizes never fail in the guest.

Android's ueventd opens its uevent socket with libcutils' uevent_open_socket(16 MiB). That sets
SO_RCVBUF and, when the kernel's net.core.rmem_max caps it below the request, retries with
SO_RCVBUFFORCE. The forced variant needs CAP_NET_ADMIN, which an app never has, so it fails
EPERM. ueventd then logs "Could not open uevent socket", aborts, and init gives up (exit 139).
Phones whose rmem_max is large enough (Snapdragon HyperOS) never take that path. Phones with a
smaller cap (Redmi 12, MediaTek Helio G88) cannot boot at all.

When SO_RCVBUFFORCE or SO_SNDBUFFORCE is refused, set the ordinary SO_RCVBUF or SO_SNDBUF
instead (the kernel caps it at rmem_max or wmem_max) and report success. The guest gets the
largest buffer an app may have, which is what it would get on a phone with a bigger cap.
"""
import sys

path = sys.argv[1]
s = open(path, encoding="utf-8").read()

old = '''			long r = TAWC_RAW(TAWC_SYS_setsockopt, a->a, a->b, a->c, a->d, a->e, 0);
			return r < 0 ? 0 : r;
		}
	}
	return TAWC_RAW(TAWC_SYS_setsockopt, a->a, a->b, a->c, a->d, a->e, 0);
}'''
new = '''			long r = TAWC_RAW(TAWC_SYS_setsockopt, a->a, a->b, a->c, a->d, a->e, 0);
			return r < 0 ? 0 : r;
		}
	}
	long r = TAWC_RAW(TAWC_SYS_setsockopt, a->a, a->b, a->c, a->d, a->e, 0);
	/* nb_rcvbuf: SO_RCVBUFFORCE / SO_SNDBUFFORCE need CAP_NET_ADMIN.
	 * ueventd treats the refusal as fatal; give it the largest
	 * ordinary buffer instead. */
	if ((r == TAWC_EPERM || r == TAWC_EACCES) && level == NE_SOL_SOCKET &&
	    (opt == 32 /* SO_SNDBUFFORCE */ || opt == 33 /* SO_RCVBUFFORCE */)) {
		(void)TAWC_RAW(TAWC_SYS_setsockopt, a->a, a->b,
			       opt == 33 ? 8 /* SO_RCVBUF */ : 7 /* SO_SNDBUF */,
			       a->d, a->e, 0);
		return 0;
	}
	return r;
}'''
if s.count(old) != 1:
    raise SystemExit("setsockopt handler not found")
s = s.replace(old, new)
open(path, "w", encoding="utf-8").write(s)
print("patched", path)
