// pvpty: runs a command on a fresh pseudo-terminal and relays it over stdin/stdout.
// Java has no PTY API and the app ships no NDK code, so this tiny static binary fills the gap.
//
//	usage: pvpty <ctl-prefix> <cols> <rows> <argv...>
//
// Writes its pid to <ctl-prefix>.pid. On SIGUSR1 it reads "<cols> <rows>" from <ctl-prefix>.size
// and resizes the terminal. SIGTERM/SIGHUP/SIGINT are forwarded to the child's session.
// Exit code mirrors the child (128+signal when killed).
package main

import (
	"io"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"unsafe"
)

func ioctl(fd, req, arg uintptr) error {
	if _, _, e := syscall.Syscall(syscall.SYS_IOCTL, fd, req, arg); e != 0 {
		return e
	}
	return nil
}

type winsize struct{ rows, cols, x, y uint16 }

func setSize(fd uintptr, cols, rows int) {
	if cols <= 0 || rows <= 0 {
		return
	}
	ws := winsize{rows: uint16(rows), cols: uint16(cols)}
	_ = ioctl(fd, syscall.TIOCSWINSZ, uintptr(unsafe.Pointer(&ws)))
}

func fail(msg string, err error) {
	os.Stderr.WriteString("pvpty: " + msg + ": " + err.Error() + "\n")
	os.Exit(127)
}

func main() {
	if len(os.Args) < 5 {
		os.Stderr.WriteString("usage: pvpty <ctl-prefix> <cols> <rows> <argv...>\n")
		os.Exit(2)
	}
	ctl := os.Args[1]
	cols, _ := strconv.Atoi(os.Args[2])
	rows, _ := strconv.Atoi(os.Args[3])
	argv := os.Args[4:]

	master, err := os.OpenFile("/dev/ptmx", os.O_RDWR|syscall.O_NOCTTY, 0)
	if err != nil {
		fail("open /dev/ptmx", err)
	}
	var n uint32
	if err := ioctl(master.Fd(), syscall.TIOCGPTN, uintptr(unsafe.Pointer(&n))); err != nil {
		fail("TIOCGPTN", err)
	}
	var unlock int32
	if err := ioctl(master.Fd(), syscall.TIOCSPTLCK, uintptr(unsafe.Pointer(&unlock))); err != nil {
		fail("unlockpt", err)
	}
	slave, err := os.OpenFile("/dev/pts/"+strconv.Itoa(int(n)), os.O_RDWR|syscall.O_NOCTTY, 0)
	if err != nil {
		fail("open slave", err)
	}
	setSize(master.Fd(), cols, rows)

	sfd := slave.Fd()
	pid, err := syscall.ForkExec(argv[0], argv, &syscall.ProcAttr{
		Env:   os.Environ(),
		Files: []uintptr{sfd, sfd, sfd},
		Sys:   &syscall.SysProcAttr{Setsid: true, Setctty: true, Ctty: 0},
	})
	if err != nil {
		fail("exec "+argv[0], err)
	}
	slave.Close()
	_ = os.WriteFile(ctl+".pid", []byte(strconv.Itoa(os.Getpid())), 0o600)

	sigs := make(chan os.Signal, 8)
	signal.Notify(sigs, syscall.SIGUSR1, syscall.SIGTERM, syscall.SIGHUP, syscall.SIGINT)
	go func() {
		for s := range sigs {
			if s == syscall.SIGUSR1 {
				if b, err := os.ReadFile(ctl + ".size"); err == nil {
					f := strings.Fields(string(b))
					if len(f) == 2 {
						c, _ := strconv.Atoi(f[0])
						r, _ := strconv.Atoi(f[1])
						setSize(master.Fd(), c, r)
					}
				}
				continue
			}
			_ = syscall.Kill(-pid, s.(syscall.Signal))
		}
	}()

	go func() {
		_, _ = io.Copy(master, os.Stdin)
		_, _ = master.Write([]byte{4}) // stdin closed: send EOT like a user pressing ^D
	}()
	_, _ = io.Copy(os.Stdout, master) // ends with EIO once every slave fd is closed

	var ws syscall.WaitStatus
	for {
		if _, err := syscall.Wait4(pid, &ws, 0, nil); err != syscall.EINTR {
			break
		}
	}
	if ws.Signaled() {
		os.Exit(128 + int(ws.Signal()))
	}
	os.Exit(ws.ExitStatus())
}
