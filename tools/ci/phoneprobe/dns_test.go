package main

import (
	"net"
	"testing"
)

func TestDNSAnswerParserChecksIdentityAndPacketBounds(t *testing.T) {
	response := []byte{0x61, 0x75, 0x81, 0x80, 0, 1, 0, 1, 0, 0, 0, 0, 1, 'p', 0, 0, 1, 0, 1,
		0xc0, 0x0c, 0, 1, 0, 1, 0, 0, 0, 0, 0, 4, 192, 0, 2, 99}
	ip, err := dnsAnswerIPv4(response)
	if err != nil || !ip.Equal(net.IPv4(192, 0, 2, 99)) {
		t.Fatalf("answer %s %v", ip, err)
	}
	for length := 0; length < len(response); length++ {
		if _, err := dnsAnswerIPv4(response[:length]); err == nil {
			t.Fatalf("accepted truncated response at %d", length)
		}
	}
	for _, index := range []int{0, 1, 3, 5} {
		bad := append([]byte(nil), response...)
		bad[index] ^= 1
		if _, err := dnsAnswerIPv4(bad); err == nil {
			t.Fatalf("accepted invalid header byte %d", index)
		}
	}
}
