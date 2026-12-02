package main

import (
	"encoding/binary"
	"io"
	"net"
	"testing"
	"time"
)

func testDNSQuery() []byte {
	q := []byte{0x61, 0x75, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0}
	for _, label := range []string{"p123", "audit", "fixture", "test"} {
		q = append(q, byte(len(label)))
		q = append(q, label...)
	}
	return append(q, 0, 0, 1, 0, 1)
}

func TestControlledDNSGenerationAndBounds(t *testing.T) {
	q := testDNSQuery()
	for _, value := range []byte{99, 100} {
		r := controlledDNSReply(q, value)
		if len(r) != len(q)+16 || r[len(r)-1] != value || binary.BigEndian.Uint16(r[6:8]) != 1 {
			t.Fatalf("bad controlled response: %x", r)
		}
		if binary.BigEndian.Uint32(r[len(r)-10:len(r)-6]) != 0 {
			t.Fatal("DNS fixture cached its answer")
		}
	}
	for length := 0; length < len(q); length++ {
		if controlledDNSReply(q[:length], 99) != nil {
			t.Fatalf("accepted truncated query at %d", length)
		}
	}
	wrongName := append([]byte(nil), q...)
	wrongName[13] = 'x'
	if controlledDNSReply(wrongName, 99) != nil {
		t.Fatal("accepted an unrelated domain")
	}
	if auditDNSName("example.com") || auditDNSName("p123.audit.fixture.test.evil") {
		t.Fatal("fixture domain boundary")
	}
}

func TestControlledDNSFramesOverStream(t *testing.T) {
	client, server := net.Pipe()
	defer client.Close()
	done := make(chan struct{})
	go func() { defer close(done); defer server.Close(); serveControlledDNS(server, 100) }()
	_ = client.SetDeadline(time.Now().Add(time.Second))
	q := testDNSQuery()
	frame := append([]byte{byte(len(q) >> 8), byte(len(q))}, q...)
	written := make(chan error, 1)
	go func() { _, err := client.Write(frame); written <- err }()
	var size [2]byte
	if _, err := io.ReadFull(client, size[:]); err != nil {
		t.Fatal(err)
	}
	response := make([]byte, int(binary.BigEndian.Uint16(size[:])))
	if _, err := io.ReadFull(client, response); err != nil {
		t.Fatal(err)
	}
	if response[len(response)-1] != 100 {
		t.Fatal("wrong DNS generation")
	}
	if err := <-written; err != nil {
		t.Fatal(err)
	}
	client.Close()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("DNS fixture did not stop after stream close")
	}
}
