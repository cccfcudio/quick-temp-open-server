// Copyright 2026 OpenShelf contributors
// SPDX-License-Identifier: Apache-2.0
//
// Android builds of cloudflared have no usable /etc/resolv.conf, and the
// pure-Go resolver then falls back to 127.0.0.1:53, which phones do not run.
// This file is copied into cmd/cloudflared/ only for the OpenShelf Android
// build. It is not part of upstream cloudflared.
//
// Quick Tunnel still has to resolve api.trycloudflare.com and the edge
// hostnames. We send those lookups to public resolvers. The Dial target is a
// literal IP, so this does not recurse through DefaultResolver.

package main

import (
	"context"
	"net"
	"os"
	"strings"
	"time"
)

var fallbackDNSServers = []string{
	"1.1.1.1:53",
	"8.8.8.8:53",
	"9.9.9.9:53",
	"[2606:4700:4700::1111]:53",
	"[2001:4860:4860::8888]:53",
}

func init() {
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial:     dialAndroidDNS,
	}
}

func resolveDNSServers() []string {
	seen := make(map[string]struct{}, 8)
	servers := make([]string, 0, 8)
	add := func(raw string) {
		addr := normalizeDNSAddr(raw)
		if addr == "" {
			return
		}
		if _, exists := seen[addr]; exists {
			return
		}
		seen[addr] = struct{}{}
		servers = append(servers, addr)
	}

	if env := os.Getenv("OPENSHELF_DNS_SERVERS"); env != "" {
		for _, item := range strings.Split(env, ",") {
			add(item)
		}
	}
	for _, item := range fallbackDNSServers {
		add(item)
	}
	return servers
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
	dialer := net.Dialer{Timeout: 2 * time.Second}
	proto := "udp"
	if strings.HasPrefix(network, "tcp") {
		proto = "tcp"
	}
	var last error
	for _, server := range resolveDNSServers() {
		conn, err := dialer.DialContext(ctx, proto, server)
		if err == nil {
			return conn, nil
		}
		last = err
	}
	return nil, last
}
