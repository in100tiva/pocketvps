// pvtunnel: USB access to PocketVPS that keeps TCP half-close working.
//
// `adb forward` kills the whole stream when the client half-closes, which the docker CLI does after every
// attach/exec without a TTY (so `docker run alpine echo hi` printed nothing over USB). pvtunnel listens on
// the PC, forwards to the app's tunnel port (2376) through adb, and sends half-close as an in-band EOF frame:
// [type:1][len:4 big-endian][payload], type 0 = data, 1 = EOF. The adb stream itself is closed only when both
// directions are done.
//
//	pvtunnel [-listen 127.0.0.1:2375] [-s <serial>] [-adb adb]
//	DOCKER_HOST=tcp://127.0.0.1:2375 docker ...
package main

import (
	"bufio"
	"encoding/binary"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"os/exec"
	"os/signal"
	"strings"
	"sync"
)

const devicePort = 2376
const maxFrame = 1 << 20

func adbArgs(serial string, args ...string) []string {
	if serial != "" {
		return append([]string{"-s", serial}, args...)
	}
	return args
}

func writeFrame(w io.Writer, typ byte, p []byte) error {
	var h [5]byte
	h[0] = typ
	binary.BigEndian.PutUint32(h[1:], uint32(len(p)))
	if _, err := w.Write(h[:]); err != nil {
		return err
	}
	_, err := w.Write(p)
	return err
}

func readFrame(r *bufio.Reader, buf []byte) (byte, []byte, error) {
	var h [5]byte
	if _, err := io.ReadFull(r, h[:]); err != nil {
		return 0, nil, err
	}
	n := binary.BigEndian.Uint32(h[1:])
	if n > maxFrame {
		return 0, nil, fmt.Errorf("frame grande demais: %d", n)
	}
	if int(n) > len(buf) {
		buf = make([]byte, n)
	}
	if _, err := io.ReadFull(r, buf[:n]); err != nil {
		return 0, nil, err
	}
	return h[0], buf[:n], nil
}

func handle(client *net.TCPConn, tunnelAddr string) {
	defer client.Close()
	t, err := net.Dial("tcp", tunnelAddr)
	if err != nil {
		log.Printf("adb forward indisponível (%v): o celular está conectado e o app aberto?", err)
		return
	}
	defer t.Close()
	var wmu sync.Mutex
	var wg sync.WaitGroup
	wg.Add(2)
	go func() { // client -> phone
		defer wg.Done()
		buf := make([]byte, 32*1024)
		for {
			n, err := client.Read(buf)
			if n > 0 {
				wmu.Lock()
				werr := writeFrame(t, 0, buf[:n])
				wmu.Unlock()
				if werr != nil {
					return
				}
			}
			if err != nil {
				break
			}
		}
		wmu.Lock()
		_ = writeFrame(t, 1, nil) // half-close travels in-band
		wmu.Unlock()
	}()
	go func() { // phone -> client
		defer wg.Done()
		r := bufio.NewReaderSize(t, 64*1024)
		buf := make([]byte, 64*1024)
		for {
			typ, p, err := readFrame(r, buf)
			if err != nil {
				client.Close() // tunnel broke: unblock the other direction
				return
			}
			if typ == 1 {
				_ = client.CloseWrite()
				return
			}
			if _, err := client.Write(p); err != nil {
				return
			}
		}
	}()
	wg.Wait()
}

func main() {
	listen := flag.String("listen", "127.0.0.1:2375", "endereço local para o docker CLI")
	serial := flag.String("s", "", "serial do aparelho (adb devices), se houver mais de um")
	adb := flag.String("adb", "adb", "caminho do adb")
	flag.Parse()

	out, err := exec.Command(*adb, adbArgs(*serial, "forward", "tcp:0", fmt.Sprintf("tcp:%d", devicePort))...).CombinedOutput()
	if err != nil {
		log.Fatalf("adb forward falhou: %v: %s", err, strings.TrimSpace(string(out)))
	}
	localPort := strings.TrimSpace(string(out))
	tunnelAddr := "127.0.0.1:" + localPort
	removeForward := func() { _ = exec.Command(*adb, adbArgs(*serial, "forward", "--remove", "tcp:"+localPort)...).Run() }

	ln, err := net.Listen("tcp", *listen)
	if err != nil {
		removeForward()
		log.Fatalf("não consegui escutar em %s: %v", *listen, err)
	}
	sig := make(chan os.Signal, 1)
	signal.Notify(sig, os.Interrupt)
	go func() { <-sig; removeForward(); os.Exit(0) }()

	fmt.Printf("PocketVPS via USB pronto: DOCKER_HOST=tcp://%s  (adb tcp:%s -> celular tcp:%d)\n", *listen, localPort, devicePort)
	for {
		c, err := ln.Accept()
		if err != nil {
			log.Print(err)
			continue
		}
		go handle(c.(*net.TCPConn), tunnelAddr)
	}
}
