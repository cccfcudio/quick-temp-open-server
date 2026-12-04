// Copyright 2026 OpenShelf contributors
// SPDX-License-Identifier: Apache-2.0
//
// Android builds of cloudflared have no usable /etc/resolv.conf, and the
// pure-Go resolver then falls back to 127.0.0.1:53, which phones do not run.
// This file is copied into cmd/cloudflared/ only for the OpenShelf Android
// build. It is not part of upstream cloudflared.
//
// Quick Tunnel still has to resolve api.trycloudflare.com and the edge
// hostnames. A UDP dial to a blackholed resolver (carrier IPv6 DNS on a 4G
// network that does not route IPv6) succeeds immediately and then every
// lookup waits out the query timeout. v0.1.12 always asked 1.1.1.1 first.
// v0.1.13 put the phone's resolvers, including IPv6, ahead of that, so the
// first dial stuck on the blackhole. We race the candidates and keep the
// first one that actually answers.

package main

import (
	"context"
	"encoding/binary"
	"net"
	"os"
	"strings"
	"sync"
	"time"
)

const (
	dnsProbeTimeout = 800 * time.Millisecond
	dnsCacheTTL     = 30 * time.Second
)

var publicV4DNS = []string{"1.1.1.1:53", "8.8.8.8:53", "9.9.9.9:53"}

var publicV6DNS = []string{
	"[2606:4700:4700::1111]:53",
	"[2001:4860:4860::8888]:53",
}

var (
	dnsMu       sync.Mutex
	dnsChoice   string
	dnsChoiceAt time.Time
)

func init() {
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial:     dialAndroidDNS,
	}
}

func orderedDNSServers(edge, env string) []string {
	var carrierV4 []string
	var carrierV6 []string
	if env != "" {
		for _, item := range strings.Split(env, ",") {
			addr := normalizeDNSAddr(item)
			if addr == "" {
				continue
			}
			if dnsAddrIsV6(addr) {
				carrierV6 = appendUniqueDNS(carrierV6, addr)
			} else {
				carrierV4 = appendUniqueDNS(carrierV4, addr)
			}
		}
	}
	switch strings.TrimSpace(edge) {
	case "6":
		return concatUniqueDNS(carrierV6, publicV6DNS, carrierV4, publicV4DNS)
	case "4":
		// IPv4 edge: never dial an IPv6 resolver. A silent one must not be
		// the server Go's resolver sticks to for the rest of startup.
		return concatUniqueDNS(publicV4DNS, carrierV4)
	default:
		return concatUniqueDNS(publicV4DNS, carrierV4, publicV6DNS, carrierV6)
	}
}

func resolveDNSServers() []string {
	return orderedDNSServers(os.Getenv("OPENSHELF_EDGE_IP"), os.Getenv("OPENSHELF_DNS_SERVERS"))
}

func appendUniqueDNS(list []string, addr string) []string {
	for _, existing := range list {
		if existing == addr {
			return list
		}
	}
	return append(list, addr)
}

func concatUniqueDNS(groups ...[]string) []string {
	out := make([]string, 0, 8)
	for _, group := range groups {
		for _, addr := range group {
			out = appendUniqueDNS(out, addr)
		}
	}
	return out
}

func dnsAddrIsV6(addr string) bool {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		return false
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.To4() == nil
}

func normalizeDNSAddr(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return ""
	}
	if _, _, err := net.SplitHostPort(trimmed); err == nil {
		return trimmed
	}
	host := strings.Trim(trimmed, "[]")
	if ip := net.ParseIP(host); ip != nil {
		return net.JoinHostPort(ip.String(), "53")
	}
	return ""
}

func dialAndroidDNS(ctx context.Context, network, _ string) (net.Conn, error) {
	proto := "udp"
	if strings.HasPrefix(network, "tcp") {
		proto = "tcp"
	}
	server, err := chooseDNSServer(ctx)
	if err != nil {
		return nil, err
	}
	dialer := net.Dialer{Timeout: dnsProbeTimeout}
	return dialer.DialContext(ctx, proto, server)
}

func chooseDNSServer(ctx context.Context) (string, error) {
	dnsMu.Lock()
	if dnsChoice != "" && time.Since(dnsChoiceAt) < dnsCacheTTL {
		chosen := dnsChoice
		dnsMu.Unlock()
		return chosen, nil
	}
	dnsMu.Unlock()

	servers := resolveDNSServers()
	chosen, err := pickDNSServer(ctx, "udp", servers)
	if err != nil {
		return "", err
	}
	dnsMu.Lock()
	dnsChoice = chosen
	dnsChoiceAt = time.Now()
	dnsMu.Unlock()
	return chosen, nil
}

// pickDNSServer returns the first server that answers a DNS query.
// UDP "connect" is not enough: a blackholed address connects and then never replies.
func pickDNSServer(ctx context.Context, network string, servers []string) (string, error) {
	if len(servers) == 0 {
		return "", errNoDNSServer
	}
	ctx, cancel := context.WithTimeout(ctx, dnsProbeTimeout)
	defer cancel()
	hits := make(chan string, 1)
	var wg sync.WaitGroup
	for _, server := range servers {
		wg.Add(1)
		go func(server string) {
			defer wg.Done()
			if dnsAnswers(ctx, network, server) {
				select {
				case hits <- server:
					cancel()
				default:
				}
			}
		}(server)
	}
	go func() {
		wg.Wait()
		close(hits)
	}()
	if server, ok := <-hits; ok && server != "" {
		return server, nil
	}
	// Nothing answered. Fall back to the first candidate (public IPv4 on an
	// IPv4 network, same as 0.1.12) so startup still has a resolver to try.
	return servers[0], nil
}

func dnsAnswers(ctx context.Context, network, server string) bool {
	dialer := net.Dialer{Timeout: dnsProbeTimeout}
	conn, err := dialer.DialContext(ctx, network, server)
	if err != nil {
		return false
	}
	defer conn.Close()
	deadline, hasDeadline := ctx.Deadline()
	if !hasDeadline || time.Until(deadline) > dnsProbeTimeout {
		deadline = time.Now().Add(dnsProbeTimeout)
	}
	_ = conn.SetDeadline(deadline)
	queryID := uint16(time.Now().UnixNano())
	query := dnsQuery(queryID, "cloudflare.com")
	if _, err = conn.Write(query); err != nil {
		return false
	}
	buf := make([]byte, 512)
	n, err := conn.Read(buf)
	if err != nil || n < 12 {
		return false
	}
	id := binary.BigEndian.Uint16(buf[:2])
	qr := buf[2]&0x80 != 0
	return qr && id == queryID
}

func dnsQuery(id uint16, name string) []byte {
	labels := strings.Split(name, ".")
	size := 12 + 4
	for _, label := range labels {
		size += 1 + len(label)
	}
	size++
	buf := make([]byte, 0, size)
	buf = append(buf, byte(id>>8), byte(id))
	buf = append(buf, 0x01, 0x00) // recursion desired
	buf = append(buf, 0x00, 0x01) // one question
	buf = append(buf, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
	for _, label := range labels {
		if label == "" {
			continue
		}
		buf = append(buf, byte(len(label)))
		buf = append(buf, label...)
	}
	buf = append(buf, 0x00)
	buf = append(buf, 0x00, 0x01) // A
	buf = append(buf, 0x00, 0x01) // IN
	return buf
}

type noDNSServerError struct{}

func (noDNSServerError) Error() string { return "no dns server" }

var errNoDNSServer error = noDNSServerError{}
