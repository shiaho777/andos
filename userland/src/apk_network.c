#include <net/if.h>
#include <net/route.h>
#include <netinet/in.h>
#include <netinet6/in6_var.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

#ifndef SIOCPROTOATTACH_IN6
#define SIOCPROTOATTACH_IN6 _IOWR('i', 110, struct in6_aliasreq)
#endif

extern long mini_syscall(long, long, long, long, long, long, long);

static int
control(int fd, unsigned long operation, void *argument)
{
	return (int)mini_syscall(54, fd, operation, (long)argument, 0, 0, 0);
}

static struct sockaddr_in
ipv4(uint32_t address)
{
	return (struct sockaddr_in){
		.sin_len = sizeof(struct sockaddr_in),
		.sin_family = AF_INET,
		.sin_addr.s_addr = __builtin_bswap32(address),
	};
}

int
apk_network_configure(void)
{
	struct ifaliasreq address = { 0 };
	struct ifreq flags = { 0 };
	struct {
		struct rt_msghdr header;
		struct sockaddr_in destination, gateway, netmask;
	} route = { 0 };
	int fd = socket(AF_INET, SOCK_DGRAM, 0);
	bool ok;

	if (fd < 0) {
		return -1;
	}
	memcpy(flags.ifr_name, "en0", sizeof("en0"));
	ok = control(fd, SIOCGIFFLAGS, &flags) == 0;
	if (ok) {
		flags.ifr_flags |= IFF_UP;
		ok = control(fd, SIOCSIFFLAGS, &flags) == 0;
	}
	memcpy(address.ifra_name, "en0", sizeof("en0"));
	struct sockaddr_in local = ipv4(0x0a00020f);
	struct sockaddr_in mask = ipv4(0xffffff00);
	struct sockaddr_in broadcast = ipv4(0x0a0002ff);
	memcpy(&address.ifra_addr, &local, sizeof(local));
	memcpy(&address.ifra_mask, &mask, sizeof(mask));
	memcpy(&address.ifra_broadaddr, &broadcast, sizeof(broadcast));
	ok = ok && control(fd, SIOCAIFADDR, &address) == 0;
	close(fd);
	if (!ok || (fd = socket(PF_ROUTE, SOCK_RAW, AF_UNSPEC)) < 0) {
		return -1;
	}
	route.header.rtm_msglen = sizeof(route);
	route.header.rtm_version = RTM_VERSION;
	route.header.rtm_type = RTM_ADD;
	route.header.rtm_flags = RTF_UP | RTF_GATEWAY | RTF_STATIC;
	route.header.rtm_addrs = RTA_DST | RTA_GATEWAY | RTA_NETMASK;
	route.header.rtm_pid = getpid();
	route.header.rtm_seq = 1;
	route.destination = ipv4(0);
	route.netmask = route.destination;
	route.gateway = ipv4(0x0a000202);
	ok = write(fd, &route, sizeof(route)) == sizeof(route);
	close(fd);
	return ok ? 0 : -1;
}

static struct sockaddr_in6
ipv6(uint8_t host)
{
	struct sockaddr_in6 address = {
		.sin6_len = sizeof(struct sockaddr_in6),
		.sin6_family = AF_INET6,
	};
	if (host) {
		const uint8_t prefix[] = { 0xfd, 0x48, 0x61, 0x6b, 0x69, 0x6f };
		memcpy(address.sin6_addr.s6_addr, prefix, sizeof(prefix));
		address.sin6_addr.s6_addr[15] = host;
	}
	return address;
}

int
apk_network_configure_ipv6(void)
{
	struct in6_aliasreq address = { 0 };
	struct {
		struct rt_msghdr header;
		struct sockaddr_in6 destination, gateway, netmask;
	} route = { 0 };
	int fd = socket(AF_INET6, SOCK_DGRAM, 0);
	if (fd < 0) return -1;

	memcpy(address.ifra_name, "en0", sizeof("en0"));
	(void)control(fd, SIOCPROTOATTACH_IN6, &address);
	address.ifra_addr = ipv6(15);
	address.ifra_prefixmask = ipv6(0);
	memset(address.ifra_prefixmask.sin6_addr.s6_addr, 0xff, 8);
	address.ifra_lifetime.ia6t_vltime = UINT32_MAX;
	address.ifra_lifetime.ia6t_pltime = UINT32_MAX;
	bool ok = control(fd, SIOCAIFADDR_IN6, &address) == 0;
	close(fd);
	if (!ok || (fd = socket(PF_ROUTE, SOCK_RAW, AF_UNSPEC)) < 0) return -1;

	route.header.rtm_msglen = sizeof(route);
	route.header.rtm_version = RTM_VERSION;
	route.header.rtm_type = RTM_ADD;
	route.header.rtm_flags = RTF_UP | RTF_GATEWAY | RTF_STATIC;
	route.header.rtm_addrs = RTA_DST | RTA_GATEWAY | RTA_NETMASK;
	route.header.rtm_pid = getpid();
	route.header.rtm_seq = 2;
	route.destination = ipv6(0);
	route.gateway = ipv6(2);
	route.netmask = ipv6(0);
	ok = write(fd, &route, sizeof(route)) == sizeof(route);
	close(fd);
	return ok ? 0 : -1;
}
