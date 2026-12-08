/*
 * Test-only LD_PRELOAD shim for machines whose kernel has NO IPv6 at all
 * (socket(AF_INET6) fails with EAFNOSUPPORT), such as some CI sandboxes.
 *
 * Flexisip 2.6.2's B2BUA runs liblinphone 5.4 with IPv6 on ("sip/use_ipv6"
 * defaults to 1 and the B2BUA builds its liblinphone config in memory, so it
 * cannot be changed): it listens on [::0] and fails without IPv6 in the
 * kernel. On a normal Linux kernel (a VPS) [::0] is dual-stack and takes IPv4
 * as well, so production does not need this.
 *
 * What it does: an AF_INET6 socket the kernel refuses becomes an AF_INET one;
 * IPv6 socket addresses passed to it are mapped to IPv4 (:: -> 0.0.0.0,
 * ::ffff:a.b.c.d -> a.b.c.d, ::1 -> 127.0.0.1) and IPv4 addresses coming back
 * are returned as ::ffff:a.b.c.d. Options at the IPv6 level are ignored.
 * Other sockets are untouched. run-check.sh builds and loads it into the b2bua
 * container only when /proc/net/if_inet6 is missing.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <netinet/in.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#define MAXFD 65536
static unsigned char fake6[MAXFD];

#define REAL(name) static __typeof__(name) *real_##name; if (!real_##name) real_##name = dlsym(RTLD_NEXT, #name)

static int is_fake(int fd) { return fd >= 0 && fd < MAXFD && fake6[fd]; }

/* IPv6 sockaddr -> IPv4 sockaddr. Returns 0, or -1 for an address that has no IPv4 form. */
static int to4(const struct sockaddr *sa, struct sockaddr_in *out) {
	const struct sockaddr_in6 *s6 = (const struct sockaddr_in6 *)sa;
	memset(out, 0, sizeof(*out));
	out->sin_family = AF_INET;
	out->sin_port = s6->sin6_port;
	if (IN6_IS_ADDR_UNSPECIFIED(&s6->sin6_addr)) out->sin_addr.s_addr = htonl(INADDR_ANY);
	else if (IN6_IS_ADDR_V4MAPPED(&s6->sin6_addr)) memcpy(&out->sin_addr, &s6->sin6_addr.s6_addr[12], 4);
	else if (IN6_IS_ADDR_LOOPBACK(&s6->sin6_addr)) out->sin_addr.s_addr = htonl(INADDR_LOOPBACK);
	else return -1;
	return 0;
}

/* IPv4 sockaddr (in buf) -> v4-mapped IPv6 sockaddr written to sa (capacity *len). */
static void to6(const struct sockaddr_in *s4, struct sockaddr *sa, socklen_t *len) {
	struct sockaddr_in6 s6;
	memset(&s6, 0, sizeof(s6));
	s6.sin6_family = AF_INET6;
	s6.sin6_port = s4->sin_port;
	s6.sin6_addr.s6_addr[10] = 0xff;
	s6.sin6_addr.s6_addr[11] = 0xff;
	memcpy(&s6.sin6_addr.s6_addr[12], &s4->sin_addr, 4);
	socklen_t n = *len < sizeof(s6) ? *len : sizeof(s6);
	memcpy(sa, &s6, n);
	*len = sizeof(s6);
}

int socket(int domain, int type, int protocol) {
	REAL(socket);
	int fd = real_socket(domain, type, protocol);
	if (fd < 0 && domain == AF_INET6 && errno == EAFNOSUPPORT) {
		fd = real_socket(AF_INET, type, protocol);
		if (fd >= 0 && fd < MAXFD) fake6[fd] = 1;
		return fd;
	}
	if (fd >= 0 && fd < MAXFD) fake6[fd] = 0;
	return fd;
}

int close(int fd) {
	REAL(close);
	if (fd >= 0 && fd < MAXFD) fake6[fd] = 0;
	return real_close(fd);
}

#define ADDR_IN(fn, fd, addr, len, ...)                                                                              \
	do {                                                                                                         \
		if (is_fake(fd) && addr && ((const struct sockaddr *)addr)->sa_family == AF_INET6) {                 \
			struct sockaddr_in s4;                                                                       \
			if (to4((const struct sockaddr *)addr, &s4) < 0) { errno = ENETUNREACH; return -1; }       \
			return fn(__VA_ARGS__);                                                                      \
		}                                                                                                    \
	} while (0)

int bind(int fd, const struct sockaddr *addr, socklen_t len) {
	REAL(bind);
	ADDR_IN(real_bind, fd, addr, len, fd, (struct sockaddr *)&s4, sizeof(s4));
	return real_bind(fd, addr, len);
}

int connect(int fd, const struct sockaddr *addr, socklen_t len) {
	REAL(connect);
	ADDR_IN(real_connect, fd, addr, len, fd, (struct sockaddr *)&s4, sizeof(s4));
	return real_connect(fd, addr, len);
}

ssize_t sendto(int fd, const void *buf, size_t n, int flags, const struct sockaddr *addr, socklen_t len) {
	REAL(sendto);
	ADDR_IN(real_sendto, fd, addr, len, fd, buf, n, flags, (struct sockaddr *)&s4, sizeof(s4));
	return real_sendto(fd, buf, n, flags, addr, len);
}

ssize_t sendmsg(int fd, const struct msghdr *msg, int flags) {
	REAL(sendmsg);
	if (is_fake(fd) && msg && msg->msg_name && ((struct sockaddr *)msg->msg_name)->sa_family == AF_INET6) {
		struct sockaddr_in s4;
		if (to4(msg->msg_name, &s4) < 0) { errno = ENETUNREACH; return -1; }
		struct msghdr m = *msg;
		m.msg_name = &s4;
		m.msg_namelen = sizeof(s4);
		m.msg_control = NULL; /* IPv6 control messages mean nothing to an IPv4 socket */
		m.msg_controllen = 0;
		return real_sendmsg(fd, &m, flags);
	}
	return real_sendmsg(fd, msg, flags);
}

/* An IPv4 address the kernel returned (in ss, sl bytes) -> the caller's buffer (addr, *plen), as IPv6. */
static void give_back(const struct sockaddr_storage *ss, socklen_t sl, struct sockaddr *addr, socklen_t *plen) {
	if (!addr || !plen) return;
	if (ss->ss_family == AF_INET) {
		to6((const struct sockaddr_in *)ss, addr, plen);
	} else {
		memcpy(addr, ss, sl < *plen ? sl : *plen);
		*plen = sl;
	}
}

int getsockname(int fd, struct sockaddr *addr, socklen_t *plen) {
	REAL(getsockname);
	if (!is_fake(fd) || !addr || !plen) return real_getsockname(fd, addr, plen);
	struct sockaddr_storage ss;
	socklen_t sl = sizeof(ss);
	int r = real_getsockname(fd, (struct sockaddr *)&ss, &sl);
	if (r == 0) give_back(&ss, sl, addr, plen);
	return r;
}

int getpeername(int fd, struct sockaddr *addr, socklen_t *plen) {
	REAL(getpeername);
	if (!is_fake(fd) || !addr || !plen) return real_getpeername(fd, addr, plen);
	struct sockaddr_storage ss;
	socklen_t sl = sizeof(ss);
	int r = real_getpeername(fd, (struct sockaddr *)&ss, &sl);
	if (r == 0) give_back(&ss, sl, addr, plen);
	return r;
}

ssize_t recvfrom(int fd, void *buf, size_t n, int flags, struct sockaddr *addr, socklen_t *plen) {
	REAL(recvfrom);
	if (!is_fake(fd) || !addr || !plen) return real_recvfrom(fd, buf, n, flags, addr, plen);
	struct sockaddr_storage ss;
	socklen_t sl = sizeof(ss);
	ssize_t r = real_recvfrom(fd, buf, n, flags, (struct sockaddr *)&ss, &sl);
	if (r >= 0) give_back(&ss, sl, addr, plen);
	return r;
}

static int accept_common(int nfd, struct sockaddr *addr, socklen_t *plen, struct sockaddr_storage *ss,
                         socklen_t sl) {
	if (nfd >= 0 && nfd < MAXFD) fake6[nfd] = 1;
	give_back(ss, sl, addr, plen);
	return nfd;
}

int accept(int fd, struct sockaddr *addr, socklen_t *plen) {
	REAL(accept);
	if (!is_fake(fd)) return real_accept(fd, addr, plen);
	struct sockaddr_storage ss;
	socklen_t sl = sizeof(ss);
	int nfd = real_accept(fd, (struct sockaddr *)&ss, &sl);
	if (nfd < 0) return nfd;
	return accept_common(nfd, addr, plen, &ss, sl);
}

int accept4(int fd, struct sockaddr *addr, socklen_t *plen, int flags) {
	REAL(accept4);
	if (!is_fake(fd)) return real_accept4(fd, addr, plen, flags);
	struct sockaddr_storage ss;
	socklen_t sl = sizeof(ss);
	int nfd = real_accept4(fd, (struct sockaddr *)&ss, &sl, flags);
	if (nfd < 0) return nfd;
	return accept_common(nfd, addr, plen, &ss, sl);
}

ssize_t recvmsg(int fd, struct msghdr *msg, int flags) {
	REAL(recvmsg);
	if (!is_fake(fd) || !msg || !msg->msg_name) return real_recvmsg(fd, msg, flags);
	struct sockaddr_storage ss;
	void *orig = msg->msg_name;
	socklen_t cap = msg->msg_namelen;
	msg->msg_name = &ss;
	msg->msg_namelen = sizeof(ss);
	ssize_t r = real_recvmsg(fd, msg, flags);
	socklen_t got = msg->msg_namelen;
	msg->msg_name = orig;
	msg->msg_namelen = cap;
	if (r >= 0) give_back(&ss, got, orig, &msg->msg_namelen);
	return r;
}

int setsockopt(int fd, int level, int name, const void *val, socklen_t len) {
	REAL(setsockopt);
	if (is_fake(fd) && level == IPPROTO_IPV6) return 0;
	return real_setsockopt(fd, level, name, val, len);
}

int getsockopt(int fd, int level, int name, void *val, socklen_t *len) {
	REAL(getsockopt);
	if (is_fake(fd) && level == IPPROTO_IPV6) {
		if (val && len) memset(val, 0, *len);
		return 0;
	}
	if (is_fake(fd) && level == SOL_SOCKET && name == SO_DOMAIN && val && len && *len >= sizeof(int)) {
		*(int *)val = AF_INET6;
		*len = sizeof(int);
		return 0;
	}
	return real_getsockopt(fd, level, name, val, len);
}
