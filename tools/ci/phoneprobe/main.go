// A shell-UID probe for the isolated audit APK. Targets are fixed synthetic
// endpoints; this tool never discovers or connects to user-configured servers.
package main

import (
	"bufio"
	"bytes"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"sort"
	"strconv"
	"strings"
	"time"
)

const endpoint = "198.18.0.9:12345"

func main() {
	if err := run(os.Args[1:]); err != nil {
		fmt.Fprintln(os.Stderr, "audit probe:", err)
		os.Exit(1)
	}
}

func run(args []string) error {
	if os.Getuid() != 2000 {
		return errors.New("requires the allowlisted shell UID 2000")
	}
	if len(args) == 0 {
		return errors.New("expected tcp, udp, tcp-bulk, latency, bulk, or http PORT")
	}
	mode := args[0]
	if strings.HasPrefix(mode, "dns-") {
		if len(args) != 1 {
			return errors.New("unexpected DNS probe arguments")
		}
		return dnsProbe(mode)
	}
	if mode == "http" {
		if len(args) != 2 {
			return errors.New("http requires one audit proxy port")
		}
		return httpProbe(args[1])
	}
	if len(args) != 1 {
		return errors.New("unexpected probe arguments")
	}
	if mode == "udp" {
		return udpProbe()
	}
	if mode != "tcp" && mode != "tcp-bulk" && mode != "latency" && mode != "bulk" {
		return errors.New("unknown probe mode")
	}
	timeout := 3 * time.Second
	if mode == "tcp" || mode == "tcp-bulk" {
		timeout = time.Second
	}
	conn, err := net.DialTimeout("tcp4", endpoint, timeout)
	if err != nil {
		return err
	}
	defer conn.Close()
	if err := conn.(*net.TCPConn).SetNoDelay(mode == "latency" || mode == "bulk"); err != nil {
		return err
	}
	switch mode {
	case "tcp", "tcp-bulk":
		sent := []byte("tun-smoke")
		if mode == "tcp-bulk" {
			sent = payload(256 * 1024)
		}
		if err := exchange(conn, sent, make([]byte, len(sent)), 5*time.Second); err != nil {
			return err
		}
		_, err := fmt.Print("tun-smoke")
		return err
	case "latency":
		sent := make([]byte, 256)
		for index := range sent {
			sent[index] = byte(index * 31)
		}
		received := make([]byte, len(sent))
		samples := make([]float64, 500)
		for index := -20; index < len(samples); index++ {
			started := time.Now()
			if err := conn.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
				return err
			}
			if err := writeAll(conn, sent); err != nil {
				return err
			}
			if _, err := io.ReadFull(conn, received); err != nil {
				return err
			}
			if !bytes.Equal(sent, received) {
				return errors.New("latency echo payload changed")
			}
			if index >= 0 {
				samples[index] = float64(time.Since(started).Nanoseconds()) / 1000
			}
		}
		sort.Float64s(samples)
		return json.NewEncoder(os.Stdout).Encode(map[string]any{
			"kind": "latency", "samples": len(samples), "p50_us": samples[249],
			"p95_us": samples[474], "p99_us": samples[494], "max_us": samples[499],
		})
	case "bulk":
		sent := payload(4 * 1024 * 1024)
		received := make([]byte, len(sent))
		if err := exchange(conn, sent, received, 10*time.Second); err != nil {
			return err
		}
		started := time.Now()
		var rounds int64
		for {
			if err := exchange(conn, sent, received, 10*time.Second); err != nil {
				return err
			}
			rounds++
			if time.Since(started) >= 3*time.Second {
				break
			}
		}
		elapsed := time.Since(started)
		transferred := rounds * int64(len(sent)) * 2
		return json.NewEncoder(os.Stdout).Encode(map[string]any{
			"kind": "bulk", "bytes": transferred,
			"elapsed_ms":  float64(elapsed.Nanoseconds()) / 1e6,
			"duplex_MB_s": float64(transferred) / elapsed.Seconds() / 1e6,
		})
	}
	return nil
}

func payload(size int) []byte {
	buffer := make([]byte, size)
	for index := range buffer {
		buffer[index] = byte(index*31 + (index >> 11))
	}
	return buffer
}

func writeAll(writer io.Writer, data []byte) error {
	for len(data) > 0 {
		n, err := writer.Write(data)
		if err != nil {
			return err
		}
		if n == 0 {
			return io.ErrNoProgress
		}
		data = data[n:]
	}
	return nil
}

// Both directions drain together; a full-duplex echo must not depend on kernel
// socket buffers being large enough to hold the entire bulk payload.
func exchange(conn net.Conn, sent, received []byte, timeout time.Duration) error {
	if err := conn.SetDeadline(time.Now().Add(timeout)); err != nil {
		return err
	}
	written := make(chan error, 1)
	go func() { written <- writeAll(conn, sent) }()
	_, readErr := io.ReadFull(conn, received)
	if readErr != nil {
		_ = conn.Close()
	}
	writeErr := <-written
	if readErr != nil {
		return readErr
	}
	if writeErr != nil {
		return writeErr
	}
	if !bytes.Equal(sent, received) {
		return errors.New("echo payload changed")
	}
	return nil
}

func udpProbe() error {
	conn, err := net.DialTimeout("udp4", endpoint, time.Second)
	if err != nil {
		return err
	}
	defer conn.Close()
	if err := conn.SetDeadline(time.Now().Add(time.Second)); err != nil {
		return err
	}
	sent := []byte("tun-smoke")
	if _, err := conn.Write(sent); err != nil {
		return err
	}
	received := make([]byte, len(sent)+1)
	n, err := conn.Read(received)
	if err != nil {
		return err
	}
	if !bytes.Equal(sent, received[:n]) {
		return errors.New("UDP echo payload changed")
	}
	_, err = fmt.Print("tun-smoke")
	return err
}

func httpProbe(argument string) error {
	port, err := strconv.Atoi(argument)
	if err != nil || port < 1 || port > 65535 {
		return errors.New("invalid audit HTTP proxy port")
	}
	conn, err := net.DialTimeout("tcp4", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)), 3*time.Second)
	if err != nil {
		return err
	}
	defer conn.Close()
	if err := conn.(*net.TCPConn).SetNoDelay(false); err != nil {
		return err
	}
	if err := conn.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
		return err
	}
	credentials := base64.StdEncoding.EncodeToString([]byte("audit-local:audit-test-only"))
	request := "CONNECT " + endpoint + " HTTP/1.1\r\nHost: " + endpoint + "\r\nProxy-Authorization: Basic " + credentials + "\r\n\r\n"
	if err := writeAll(conn, []byte(request)); err != nil {
		return err
	}
	reader := bufio.NewReader(conn)
	header := make([]byte, 0, 128)
	for !bytes.HasSuffix(header, []byte("\r\n\r\n")) {
		if len(header) >= 8192 {
			return errors.New("audit HTTP reply header too large")
		}
		next, err := reader.ReadByte()
		if err != nil {
			return err
		}
		header = append(header, next)
	}
	if !strings.HasPrefix(string(header), "HTTP/1.1 200 ") && !strings.HasPrefix(string(header), "HTTP/1.0 200 ") {
		return errors.New("audit HTTP CONNECT refused")
	}
	if err := conn.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
		return err
	}
	sent := []byte("tun-smoke")
	if err := writeAll(conn, sent); err != nil {
		return err
	}
	received := make([]byte, len(sent))
	if _, err := io.ReadFull(reader, received); err != nil {
		return err
	}
	if !bytes.Equal(sent, received) {
		return errors.New("audit HTTP echo payload changed")
	}
	_, err = fmt.Print("tun-smoke")
	return err
}

// These probes use wire DNS to exercise the shell-UID TUN path without touching
// Android's resolver settings or querying any real domain or configured node.
func dnsProbe(mode string) error {
	tcp, fake, echo, lastOctet := false, false, false, byte(99)
	switch mode {
	case "dns-udp":
	case "dns-tcp":
		tcp = true
	case "dns-udp-rotated":
		lastOctet = 100
	case "dns-tcp-rotated":
		tcp, lastOctet = true, 100
	case "dns-fake-udp":
		fake = true
	case "dns-fake-tcp":
		tcp, fake = true, true
	case "dns-fake-echo":
		fake, echo = true, true
	default:
		return errors.New("unknown DNS probe mode")
	}
	name := fmt.Sprintf("p%x.audit.fixture.test", time.Now().UnixNano())
	query := []byte{0x61, 0x75, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0}
	for _, label := range strings.Split(name, ".") {
		query = append(query, byte(len(label)))
		query = append(query, label...)
	}
	query = append(query, 0, 0, 1, 0, 1)
	network := "udp4"
	if tcp {
		network = "tcp4"
	}
	conn, err := net.DialTimeout(network, "192.0.2.53:53", 1500*time.Millisecond)
	if err != nil {
		return err
	}
	defer conn.Close()
	if err = conn.SetDeadline(time.Now().Add(2 * time.Second)); err != nil {
		return err
	}
	var reply []byte
	if tcp {
		size := []byte{byte(len(query) >> 8), byte(len(query))}
		if err = writeAll(conn, append(size, query...)); err != nil {
			return err
		}
		if _, err = io.ReadFull(conn, size); err != nil {
			return err
		}
		length := int(binary.BigEndian.Uint16(size))
		if length < 12 || length > 4096 {
			return errors.New("invalid DNS TCP frame length")
		}
		reply = make([]byte, length)
		if _, err = io.ReadFull(conn, reply); err != nil {
			return err
		}
	} else {
		if err = writeAll(conn, query); err != nil {
			return err
		}
		reply = make([]byte, 4096)
		n, readErr := conn.Read(reply)
		if readErr != nil {
			return readErr
		}
		reply = reply[:n]
	}
	ip, err := dnsAnswerIPv4(reply)
	if err != nil {
		return err
	}
	if fake {
		if ip[0] != 198 || ip[1]&0xfe != 18 || ip.Equal(net.IPv4(198, 18, 0, 9)) {
			return fmt.Errorf("expected distinct FakeDNS pool address, got %s", ip)
		}
	} else if !ip.Equal(net.IPv4(192, 0, 2, lastOctet)) {
		return fmt.Errorf("controlled DNS answer %s does not match generation %d", ip, lastOctet)
	}
	if echo {
		stream, err := net.DialTimeout("tcp4", net.JoinHostPort(ip.String(), "12345"), 2*time.Second)
		if err != nil {
			return err
		}
		defer stream.Close()
		payload := []byte("fakedns-domain-restored")
		if err = exchange(stream, payload, make([]byte, len(payload)), 3*time.Second); err != nil {
			return err
		}
	}
	_, err = fmt.Print("dns-pass")
	return err
}

func skipDNSName(packet []byte, offset int) (int, error) {
	for labels := 0; labels < 128; labels++ {
		if offset >= len(packet) {
			break
		}
		length := int(packet[offset])
		offset++
		if length == 0 {
			return offset, nil
		}
		if length&0xc0 == 0xc0 {
			if offset < len(packet) {
				return offset + 1, nil
			}
			break
		}
		if length > 63 || offset+length > len(packet) {
			break
		}
		offset += length
	}
	return 0, errors.New("malformed DNS name")
}

func dnsAnswerIPv4(reply []byte) (net.IP, error) {
	if len(reply) < 12 || reply[0] != 0x61 || reply[1] != 0x75 ||
		binary.BigEndian.Uint16(reply[2:4])&0x800f != 0x8000 ||
		binary.BigEndian.Uint16(reply[4:6]) != 1 {
		return nil, errors.New("invalid DNS response header")
	}
	offset, err := skipDNSName(reply, 12)
	if err != nil || offset+4 > len(reply) {
		return nil, errors.New("invalid DNS question")
	}
	offset += 4
	for answers := int(binary.BigEndian.Uint16(reply[6:8])); answers > 0; answers-- {
		offset, err = skipDNSName(reply, offset)
		if err != nil || offset+10 > len(reply) {
			return nil, errors.New("invalid DNS answer")
		}
		kind, class := binary.BigEndian.Uint16(reply[offset:offset+2]), binary.BigEndian.Uint16(reply[offset+2:offset+4])
		length := int(binary.BigEndian.Uint16(reply[offset+8 : offset+10]))
		offset += 10
		if offset+length > len(reply) {
			return nil, errors.New("truncated DNS address")
		}
		if kind == 1 && class == 1 && length == 4 {
			return net.IP(append([]byte(nil), reply[offset:offset+4]...)), nil
		}
		offset += length
	}
	return nil, errors.New("DNS response has no IPv4 answer")
}
