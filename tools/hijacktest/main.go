// hijacktest replays the docker CLI's HTTP sequences for `run -it`, `exec -it`, `exec -i` and `run --rm`
// against PocketVPS (through `adb forward tcp:2375 tcp:2375`). Usage: PV_TOKEN=... go run .
package main

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"strings"
	"time"
)

const addr = "127.0.0.1:2375"

var token = os.Getenv("PV_TOKEN")

func call(method, path string, body any) (int, []byte) {
	var rd io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	}
	req, _ := http.NewRequest(method, "http://"+addr+"/v1.41"+path, rd)
	req.Header.Set("X-PocketVPS-Token", token)
	req.Header.Set("Content-Type", "application/json")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		panic(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, b
}

// hijack sends a request with Upgrade: tcp and returns the raw connection after the 101 response.
func hijack(path string, body any) (net.Conn, *bufio.Reader) {
	c, err := net.Dial("tcp", addr)
	if err != nil {
		panic(err)
	}
	b, _ := json.Marshal(body)
	fmt.Fprintf(c, "POST /v1.41%s HTTP/1.1\r\nHost: docker\r\nX-PocketVPS-Token: %s\r\nContent-Type: application/json\r\n"+
		"Connection: Upgrade\r\nUpgrade: tcp\r\nContent-Length: %d\r\n\r\n%s", path, token, len(b), b)
	r := bufio.NewReader(c)
	resp, err := http.ReadResponse(r, nil)
	if err != nil {
		panic(err)
	}
	if resp.StatusCode != 101 {
		panic(fmt.Sprintf("esperava 101, veio %d", resp.StatusCode))
	}
	return c, r
}

// waitAsync mimics ContainerWait: the POST returns headers at once, the body arrives at exit.
func waitAsync(id, cond string) <-chan int {
	req, _ := http.NewRequest("POST", "http://"+addr+"/v1.41/containers/"+id+"/wait?condition="+cond, nil)
	req.Header.Set("X-PocketVPS-Token", token)
	resp, err := http.DefaultClient.Do(req) // returns once headers arrive
	if err != nil {
		panic(err)
	}
	ch := make(chan int, 1)
	go func() {
		var w struct{ StatusCode int }
		_ = json.NewDecoder(resp.Body).Decode(&w)
		resp.Body.Close()
		ch <- w.StatusCode
	}()
	return ch
}

func demux(raw []byte) string {
	var sb strings.Builder
	for len(raw) >= 8 {
		n := int(binary.BigEndian.Uint32(raw[4:8]))
		if 8+n > len(raw) {
			break
		}
		sb.Write(raw[8 : 8+n])
		raw = raw[8+n:]
	}
	return sb.String()
}

func readAll(r io.Reader, timeout time.Duration, c net.Conn) []byte {
	_ = c.SetReadDeadline(time.Now().Add(timeout))
	b, _ := io.ReadAll(r)
	return b
}

func check(name string, ok bool, detail string) {
	mark := "OK  "
	if !ok {
		mark = "FALHOU"
	}
	fmt.Printf("%s %s %s\n", mark, name, detail)
}

func main() {
	for _, n := range []string{"it-test", "exec-test", "rm-test"} {
		call("DELETE", "/containers/"+n+"?force=1", nil)
	}

	// A) docker run -it alpine sh
	code, b := call("POST", "/containers/create?name=it-test", map[string]any{
		"Image": "alpine:latest", "Cmd": []string{"/bin/sh"}, "Tty": true, "OpenStdin": true, "StdinOnce": true,
		"AttachStdin": true, "AttachStdout": true, "AttachStderr": true})
	check("run -it: create", code == 201, string(b))
	conn, r := hijack("/containers/it-test/attach?stream=1&stdin=1&stdout=1&stderr=1", nil)
	exit := waitAsync("it-test", "next-exit")
	code, _ = call("POST", "/containers/it-test/start", nil)
	check("run -it: start", code == 204, "")
	time.Sleep(800 * time.Millisecond)
	call("POST", "/containers/it-test/resize?h=40&w=120", nil)
	time.Sleep(300 * time.Millisecond)
	conn.Write([]byte("tty; stty size; echo marker-$((6*7)); exit 5\r")) // raw terminal sends CR
	out := string(readAll(r, 20*time.Second, conn))
	conn.Close()
	check("run -it: tem TTY", strings.Contains(out, "/dev/pts/"), "")
	check("run -it: resize 40x120", strings.Contains(out, "40 120"), "")
	check("run -it: comando rodou", strings.Contains(out, "marker-42"), "")
	select {
	case c := <-exit:
		check("run -it: código de saída", c == 5, fmt.Sprint(c))
	case <-time.After(10 * time.Second):
		check("run -it: código de saída", false, "wait não retornou")
	}
	fmt.Printf("     saída do terminal: %q\n", strings.TrimSpace(out))

	// B) docker exec -it <container> sh
	call("POST", "/containers/create?name=exec-test", map[string]any{"Image": "alpine:latest", "Cmd": []string{"sleep", "300"}})
	call("POST", "/containers/exec-test/start", nil)
	_, b = call("POST", "/containers/exec-test/exec", map[string]any{"Cmd": []string{"/bin/sh"}, "Tty": true,
		"AttachStdin": true, "AttachStdout": true, "AttachStderr": true})
	var ex struct{ Id string }
	json.Unmarshal(b, &ex)
	conn, r = hijack("/exec/"+ex.Id+"/start", map[string]any{"Detach": false, "Tty": true})
	time.Sleep(800 * time.Millisecond)
	call("POST", "/exec/"+ex.Id+"/resize?h=33&w=99", nil)
	time.Sleep(300 * time.Millisecond)
	conn.Write([]byte("stty size; echo inside-$((2+3)); ps | grep -c sleep; exit 3\r"))
	out = string(readAll(r, 20*time.Second, conn))
	conn.Close()
	_, b = call("GET", "/exec/"+ex.Id+"/json", nil)
	var ei struct{ ExitCode int; Running bool }
	json.Unmarshal(b, &ei)
	check("exec -it: resize 33x99", strings.Contains(out, "33 99"), "")
	check("exec -it: comando rodou", strings.Contains(out, "inside-5"), "")
	check("exec -it: código de saída", ei.ExitCode == 3 && !ei.Running, fmt.Sprint(ei.ExitCode))
	fmt.Printf("     saída do terminal: %q\n", strings.TrimSpace(out))

	// C) echo ... | docker exec -i <container> cat   (no TTY, stdin half-close)
	_, b = call("POST", "/containers/exec-test/exec", map[string]any{"Cmd": []string{"sh", "-c", "cat; echo fim >&2"},
		"AttachStdin": true, "AttachStdout": true, "AttachStderr": true})
	json.Unmarshal(b, &ex)
	conn, r = hijack("/exec/"+ex.Id+"/start", map[string]any{"Detach": false, "Tty": false})
	conn.Write([]byte("ola pelo pipe\n"))
	conn.(*net.TCPConn).CloseWrite()
	out = demux(readAll(r, 20*time.Second, conn))
	conn.Close()
	check("exec -i: stdin com EOF", out == "ola pelo pipe\nfim\n", fmt.Sprintf("%q", out))

	// D) docker run --rm alpine sh -c 'echo rm-ok; exit 7'
	call("POST", "/containers/create?name=rm-test", map[string]any{"Image": "alpine:latest",
		"Cmd": []string{"sh", "-c", "echo rm-ok; exit 7"}, "AttachStdout": true, "AttachStderr": true,
		"HostConfig": map[string]any{"AutoRemove": true}})
	conn, r = hijack("/containers/rm-test/attach?stream=1&stdout=1&stderr=1", nil)
	exit = waitAsync("rm-test", "removed")
	call("POST", "/containers/rm-test/start", nil)
	out = demux(readAll(r, 20*time.Second, conn))
	conn.Close()
	c := <-exit
	code, _ = call("GET", "/containers/rm-test/json", nil)
	check("run --rm: saída", out == "rm-ok\n", fmt.Sprintf("%q", out))
	check("run --rm: código 7 e removido", c == 7 && code == 404, fmt.Sprintf("code=%d inspect=%d", c, code))

	call("DELETE", "/containers/exec-test?force=1", nil)
	call("DELETE", "/containers/it-test?force=1", nil)
}
