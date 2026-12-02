// A loopback-only SOCKS echo fixture for the isolated .audit APK. It never dials
// a requested destination and accepts only fixed synthetic echo/DNS endpoints.
package main

import (
	"encoding/binary"
	"io"
	"log"
	"net"
	"strings"
	"time"
)

func main() {
	listener, err := net.Listen("tcp4", "127.0.0.1:47183")
	if err != nil {
		log.Fatal(err)
	}
	log.Print("isolated SOCKS echo ready")
	for {
		conn, err := listener.Accept()
		if err != nil {
			log.Fatal(err)
		}
		go handle(conn)
	}
}

func handle(conn net.Conn) {
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(20 * time.Minute))
	var greeting [2]byte
	if _, err := io.ReadFull(conn, greeting[:]); err != nil || greeting[0] != 5 {
		return
	}
	methods := make([]byte, int(greeting[1]))
	if _, err := io.ReadFull(conn, methods); err != nil {
		return
	}
	noAuth := false
	for _, method := range methods {
		noAuth = noAuth || method == 0
	}
	if !noAuth {
		_, _ = conn.Write([]byte{5, 255})
		return
	}
	if _, err := conn.Write([]byte{5, 0}); err != nil {
		return
	}
	var request [4]byte
	if _, err := io.ReadFull(conn, request[:]); err != nil || request[0] != 5 || request[2] != 0 {
		return
	}
	var address string
	switch request[3] {
	case 1:
		var ip [4]byte
		if _, err := io.ReadFull(conn, ip[:]); err != nil {
			return
		}
		address = net.IP(ip[:]).String()
	case 3:
		var length [1]byte
		if _, err := io.ReadFull(conn, length[:]); err != nil {
			return
		}
		name := make([]byte, int(length[0]))
		if _, err := io.ReadFull(conn, name); err != nil {
			return
		}
		address = string(name)
	default:
		return
	}
	var portBytes [2]byte
	if _, err := io.ReadFull(conn, portBytes[:]); err != nil {
		return
	}
	port := binary.BigEndian.Uint16(portBytes[:])
	if request[1] == 1 {
		controlledDNS := request[3] == 1 && address == "127.0.0.1" && (port == 47184 || port == 47185)
		echo := port == 12345 && ((request[3] == 1 && address == "198.18.0.9") ||
			(request[3] == 3 && auditDNSName(address)))
		if !controlledDNS && !echo {
			return
		}
		if _, err := conn.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 0}); err != nil {
			return
		}
		if controlledDNS {
			lastOctet := byte(99)
			if port == 47185 {
				lastOctet = 100
			}
			serveControlledDNS(conn, lastOctet)
		} else {
			_, _ = io.Copy(conn, conn)
		}
		return
	}
	if request[1] != 3 {
		return
	}
	udp, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return
	}
	defer udp.Close()
	udpPort := udp.LocalAddr().(*net.UDPAddr).Port
	if _, err = conn.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, byte(udpPort >> 8), byte(udpPort)}); err != nil {
		return
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		packet := make([]byte, 65535)
		for {
			n, peer, err := udp.ReadFromUDP(packet)
			if err != nil {
				return
			}
			if n < 10 || packet[0] != 0 || packet[1] != 0 || packet[2] != 0 || packet[3] != 1 ||
				packet[4] != 198 || packet[5] != 18 || packet[6] != 0 || packet[7] != 9 || binary.BigEndian.Uint16(packet[8:10]) != 12345 {
				continue
			}
			_, _ = udp.WriteToUDP(packet[:n], peer)
		}
	}()
	_, _ = io.Copy(io.Discard, conn)
	_ = udp.Close()
	<-done
}

// Only nonce-prefixed names under this reserved test suffix are accepted. The
// fixture never resolves names or dials the requested SOCKS destination.
func auditDNSName(name string) bool {
	const suffix = ".audit.fixture.test"
	if !strings.HasSuffix(name, suffix) {
		return false
	}
	nonce := strings.TrimSuffix(name, suffix)
	if len(nonce) < 2 || len(nonce) > 32 || nonce[0] != 'p' {
		return false
	}
	for _, c := range nonce[1:] {
		if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'f') {
			return false
		}
	}
	return true
}

func controlledDNSReply(query []byte, lastOctet byte) []byte {
	if len(query) < 17 || binary.BigEndian.Uint16(query[2:4])&0x8000 != 0 ||
		binary.BigEndian.Uint16(query[4:6]) != 1 {
		return nil
	}
	offset := 12
	var labels []string
	for {
		if offset >= len(query) {
			return nil
		}
		length := int(query[offset])
		offset++
		if length == 0 {
			break
		}
		if length > 63 || offset+length > len(query) {
			return nil
		}
		labels = append(labels, string(query[offset:offset+length]))
		offset += length
	}
	if offset+4 > len(query) || !auditDNSName(strings.Join(labels, ".")) ||
		binary.BigEndian.Uint16(query[offset:offset+2]) != 1 ||
		binary.BigEndian.Uint16(query[offset+2:offset+4]) != 1 {
		return nil
	}
	end := offset + 4
	reply := append([]byte(nil), query[:end]...)
	binary.BigEndian.PutUint16(reply[2:4], 0x8180)
	binary.BigEndian.PutUint16(reply[6:8], 1)
	binary.BigEndian.PutUint16(reply[8:10], 0)
	binary.BigEndian.PutUint16(reply[10:12], 0)
	// A zero-TTL answer and a fresh nonce per probe prevent cache hits from
	// concealing a failed runtime DNS configuration change.
	return append(reply, 0xc0, 0x0c, 0, 1, 0, 1, 0, 0, 0, 0, 0, 4, 192, 0, 2, lastOctet)
}

func serveControlledDNS(conn net.Conn, lastOctet byte) {
	for {
		var size [2]byte
		if _, err := io.ReadFull(conn, size[:]); err != nil {
			return
		}
		length := int(binary.BigEndian.Uint16(size[:]))
		if length < 17 || length > 4096 {
			return
		}
		query := make([]byte, length)
		if _, err := io.ReadFull(conn, query); err != nil {
			return
		}
		reply := controlledDNSReply(query, lastOctet)
		if reply == nil {
			return
		}
		binary.BigEndian.PutUint16(size[:], uint16(len(reply)))
		if _, err := conn.Write(append(size[:], reply...)); err != nil {
			return
		}
	}
}
