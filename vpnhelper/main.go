package main

import (
	"fmt"
	"os"
	"syscall"
	"time"

	"golang.org/x/sys/unix"
)

const targetFD = 100

func main() {
	if len(os.Args) < 5 {
		fmt.Fprintln(os.Stderr, "usage: vpnhelper <socket> <mihomo> <home> <config>")
		os.Exit(2)
	}
	socketPath, mihomoPath, homePath, configPath := os.Args[1], os.Args[2], os.Args[3], os.Args[4]
	_ = os.Remove(socketPath)
	ln, err := unix.Socket(unix.AF_UNIX, unix.SOCK_STREAM|unix.SOCK_CLOEXEC, 0)
	if err != nil {
		fail("socket: " + err.Error())
	}
	if err := unix.Bind(ln, &unix.SockaddrUnix{Name: socketPath}); err != nil {
		fail("bind: " + err.Error())
	}
	if err := unix.Listen(ln, 1); err != nil {
		fail("listen: " + err.Error())
	}
	// Never hang forever waiting for the app: if it died before sending
	// the TUN fd, exit so the service can restart us cleanly.
	setTimeout(ln, 5*time.Second)
	conn, _, err := unix.Accept4(ln, unix.SOCK_CLOEXEC)
	if err != nil {
		fail("accept: " + err.Error())
	}
	setTimeout(conn, 5*time.Second)
	buf := make([]byte, 8)
	oob := make([]byte, 256)
	_, oobn, _, _, err := unix.Recvmsg(conn, buf, oob, 0)
	if err != nil {
		fail("recvmsg: " + err.Error())
	}
	msgs, err := unix.ParseSocketControlMessage(oob[:oobn])
	if err != nil {
		fail("parse cmsg: " + err.Error())
	}
	received := -1
	for i := range msgs {
		fds, err := unix.ParseUnixRights(&msgs[i])
		if err != nil {
			continue
		}
		for _, fd := range fds {
			if received < 0 {
				received = fd
			} else {
				// Only one TUN fd is expected; don't leak the rest.
				_ = unix.Close(fd)
			}
		}
	}
	if received < 0 {
		fail("no tun fd received")
	}
	if received != targetFD {
		if err := unix.Dup3(received, targetFD, 0); err != nil {
			fail("dup3: " + err.Error())
		}
		_ = unix.Close(received)
	}
	if _, err := unix.FcntlInt(uintptr(targetFD), unix.F_SETFD, 0); err != nil {
		fail("clear cloexec: " + err.Error())
	}
	_, _ = unix.Write(conn, []byte("OK\n"))
	_ = unix.Close(conn)
	_ = unix.Close(ln)
	_ = os.Remove(socketPath)
	argv := []string{"mihomo", "-d", homePath, "-f", configPath}
	if err := syscall.Exec(mihomoPath, argv, os.Environ()); err != nil {
		fail("exec: " + err.Error())
	}
}

func setTimeout(fd int, d time.Duration) {
	tv := unix.NsecToTimeval(d.Nanoseconds())
	_ = unix.SetsockoptTimeval(fd, unix.SOL_SOCKET, unix.SO_RCVTIMEO, &tv)
	_ = unix.SetsockoptTimeval(fd, unix.SOL_SOCKET, unix.SO_SNDTIMEO, &tv)
}

func fail(message string) {
	fmt.Fprintln(os.Stderr, "vpnhelper: "+message)
	os.Exit(1)
}
