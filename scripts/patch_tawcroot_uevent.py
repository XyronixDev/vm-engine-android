"""Nestbox patch for tawcroot (Wayondroid a45f80b): the guest Android never gets a real uevent socket.

tawcroot hands a uevent listener a silent stub only after the kernel refuses
socket(AF_NETLINK, *, NETLINK_KOBJECT_UEVENT). On Snapdragon phones (HyperOS) SELinux refuses
it, so the guest's ueventd gets the stub and Android boots. Some vendor policies (MediaTek
phones: Redmi Note 15 Pro, Samsung SM-325M, issues #1 and #4) let apps open the socket, and the
uevent multicast group needs no root to join. The guest's ueventd then hears the PHONE's own
hotplug events, acts on them inside the container, and crash-loops: init gives up, its
reboot(2) is refused by the app seccomp filter (ENOSYS) and init dies with 139.

Device events from the host kernel mean nothing to a guest, so in an init session (the
guest Android) uevent sockets are always the stub, whatever the kernel would allow. Phones
that already refused the socket see no change.
"""
import sys

path = sys.argv[1]
s = open(path, encoding="utf-8").read()

old = '''	long ne = tawcroot_netemu_socket(args->a, args->b, args->c);
	if (ne != TAWC_ENOSYS) return ne;
	long rv = TAWC_RAW(TAWC_SYS_socket, args->a, args->b, args->c,
			   0, 0, 0);'''
new = '''	long ne = tawcroot_netemu_socket(args->a, args->b, args->c);
	if (ne != TAWC_ENOSYS) return ne;
	/* Nestbox: the guest Android must never hear the host's device
	 * events, even where the vendor policy would let an app open the
	 * socket (MediaTek). ueventd acting on the phone's hotplug events
	 * crash-loops and init dies (exit 139). */
	if ((int)args->a == AF_NETLINK_FAMILY &&
	    (int)args->c == NETLINK_KOBJECT_UEVENT_PROTO &&
	    (tawcroot_namespace.session & TAWC_NS_INIT_SESSION)) {
		long nb_stub = open_uevent_stub(args->b, 0);
		if (nb_stub >= 0) return nb_stub;
	}
	long rv = TAWC_RAW(TAWC_SYS_socket, args->a, args->b, args->c,
			   0, 0, 0);'''
if s.count(old) != 1:
    raise SystemExit("socket handler not found")
s = s.replace(old, new)
open(path, "w", encoding="utf-8").write(s)
print("patched", path)
