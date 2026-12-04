// Copyright 2026 OpenShelf contributors
// SPDX-License-Identifier: Apache-2.0

package main

import (
	"context"
	"net"
	"testing"
	"time"
)

func TestOrderedDNSServersPreferPublicIPv4AndSkipIPv6OnEdge4(t *testing.T) {
	env := "192.0.2.53:53,[2001:db8::53]:53"
	got := orderedDNSServers("4", env)
	if len(got) < 2 || got[0] != "1.1.1.1:53" {
		t.Fatalf("edge 4 should start at 1.1.1.1, got %v", got)
	}
	if !containsDNS(got, "8.8.8.8:53") || !containsDNS(got, "192.0.2.53:53") {
		t.Fatalf("edge 4 should keep public and carrier IPv4, got %v", got)
	}
	if containsDNS(got, "[2001:db8::53]:53") || containsDNS(got, "[2606:4700:4700::1111]:53") {
		t.Fatalf("edge 4 must not dial IPv6 resolvers, got %v", got)
	}
}

func TestOrderedDNSServersOnIPv6IncludeIPv6(t *testing.T) {
	got := orderedDNSServers("6", "[2001:db8::53]:53")
	if len(got) == 0 || !dnsAddrIsV6(got[0]) {
		t.Fatalf("edge 6 should lead with IPv6, got %v", got)
	}
	if !containsDNS(got, "[2001:db8::53]:53") || !containsDNS(got, "1.1.1.1:53") {
		t.Fatalf("edge 6 should keep both families, got %v", got)
	}
}

func TestPickDNSServerSkipsASilentResolver(t *testing.T) {
	silent, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer silent.Close()
	go func() {
		buf := make([]byte, 512)
		for {
			_, _, readErr := silent.ReadFrom(buf)
			if readErr != nil {
				return
			}
		}
	}()

	answer, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer answer.Close()
	go func() {
		buf := make([]byte, 512)
		for {
			n, addr, readErr := answer.ReadFrom(buf)
			if readErr != nil {
				return
			}
			if n >= 12 {
				reply := []byte{buf[0], buf[1], 0x81, 0x80, 0, 1, 0, 0, 0, 0, 0, 0}
				_, _ = answer.WriteTo(reply, addr)
			}
		}
	}()

	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	got, err := pickDNSServer(ctx, "udp", []string{silent.LocalAddr().String(), answer.LocalAddr().String()})
	if err != nil {
		t.Fatal(err)
	}
	if got != answer.LocalAddr().String() {
		t.Fatalf("silent resolver won the race: got %s want %s", got, answer.LocalAddr().String())
	}
}

func containsDNS(list []string, addr string) bool {
	for _, item := range list {
		if item == addr {
			return true
		}
	}
	return false
}
