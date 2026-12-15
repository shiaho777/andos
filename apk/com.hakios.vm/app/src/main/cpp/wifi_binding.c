#include <android/multinetwork.h>
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <inttypes.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/socket.h>
#include <unistd.h>

static const char resolver_path[] = "resolv.conf";
static net_handle_t bound_network;
static uint16_t dns_port;
static pthread_once_t sockets_once = PTHREAD_ONCE_INIT;
static int (*connect_socket)(int, const struct sockaddr *, socklen_t);
static ssize_t (*send_datagram)(int, const void *, size_t, int, const struct sockaddr *, socklen_t);
static ssize_t (*receive_datagram)(int, void *, size_t, int, struct sockaddr *, socklen_t *);

static void
load_sockets(void)
{
	connect_socket = dlsym(RTLD_NEXT, "connect");
	send_datagram = dlsym(RTLD_NEXT, "sendto");
	receive_datagram = dlsym(RTLD_NEXT, "recvfrom");
}

static int
dns_loopback(const struct sockaddr *address, socklen_t length, uint16_t port)
{
	if (!dns_port || !address || length < sizeof(struct sockaddr_in) || address->sa_family != AF_INET) return 0;
	const struct sockaddr_in *ip = (const void *)address;
	return ip->sin_addr.s_addr == htonl(INADDR_LOOPBACK) && ip->sin_port == port;
}

int
connect(int fd, const struct sockaddr *address, socklen_t length)
{
	pthread_once(&sockets_once, load_sockets);
	if (!connect_socket) { errno = ENOSYS; return -1; }
	if (dns_loopback(address, length, htons(53))) {
		struct sockaddr_in relay;
		memcpy(&relay, address, sizeof(relay));
		relay.sin_port = dns_port;
		return connect_socket(fd, (const void *)&relay, sizeof(relay));
	}
	return connect_socket(fd, address, length);
}

ssize_t
sendto(int fd, const void *data, size_t size, int flags, const struct sockaddr *address, socklen_t length)
{
	pthread_once(&sockets_once, load_sockets);
	if (!send_datagram) { errno = ENOSYS; return -1; }
	if (dns_loopback(address, length, htons(53))) {
		struct sockaddr_in relay;
		memcpy(&relay, address, sizeof(relay));
		relay.sin_port = dns_port;
		return send_datagram(fd, data, size, flags, (const void *)&relay, sizeof(relay));
	}
	return send_datagram(fd, data, size, flags, address, length);
}

ssize_t
recvfrom(int fd, void *data, size_t size, int flags, struct sockaddr *address, socklen_t *length)
{
	pthread_once(&sockets_once, load_sockets);
	if (!receive_datagram) { errno = ENOSYS; return -1; }
	socklen_t capacity = address && length ? *length : 0;
	ssize_t received = receive_datagram(fd, data, size, flags, address, length);
	if (received >= 0 && capacity >= sizeof(struct sockaddr_in) && dns_loopback(address, *length, dns_port)) {
		((struct sockaddr_in *)(void *)address)->sin_port = htons(53);
	}
	return received;
}

static void
update_network(void)
{
	FILE *resolver = fopen(resolver_path, "r");
	if (resolver == NULL) return;

	uint64_t handle;
	int matched = fscanf(resolver, "# hakios-network %" SCNu64, &handle);
	fclose(resolver);
	if (matched != 1 || handle == bound_network) return;

	if (android_setprocnetwork(handle) == 0) {
		bound_network = handle;
		fprintf(stderr, "HakiOS: QEMU network route: %s\n", handle ? "Android Wi-Fi" : "Android default");
	} else {
		fprintf(stderr, "HakiOS: cannot update the Wi-Fi network: %s\n", strerror(errno));
		if (android_setprocnetwork(NETWORK_UNSPECIFIED) == 0) bound_network = NETWORK_UNSPECIFIED;
	}
}

static void *
watch_network(void *argument)
{
	int fd = (int)(intptr_t)argument;
	_Alignas(struct inotify_event) char events[4096];

	for (;;) {
		ssize_t size = read(fd, events, sizeof(events));
		if (size < 0 && errno == EINTR) continue;
		if (size <= 0) break;

		for (size_t offset = 0; offset < (size_t)size;) {
			const struct inotify_event *event = (const void *)(events + offset);
			if ((event->mask & IN_Q_OVERFLOW) || (event->len && strcmp(event->name, resolver_path) == 0)) {
				update_network();
				break;
			}
			offset += sizeof(*event) + event->len;
		}
	}
	close(fd);
	return NULL;
}

__attribute__((constructor)) static void
bind_wifi_network(void)
{
	const char *port_text = getenv("HAKIOS_DNS_PORT");
	if (port_text) {
		char *end;
		unsigned long port = strtoul(port_text, &end, 10);
		if (*port_text >= '0' && *port_text <= '9' && *end == '\0' && port > 1023 && port <= UINT16_MAX) {
			dns_port = htons((uint16_t)port);
		}
	}
	int fd = inotify_init1(IN_CLOEXEC);
	int watched = fd >= 0 && inotify_add_watch(fd, ".", IN_MOVED_TO | IN_CREATE) >= 0;
	update_network();
	pthread_t worker;
	if (watched && pthread_create(&worker, NULL, watch_network, (void *)(intptr_t)fd) == 0) {
		pthread_detach(worker);
		return;
	}
	if (fd >= 0) close(fd);
	fprintf(stderr, "HakiOS: live network route updates unavailable\n");
}
