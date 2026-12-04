package netutil

import (
	"net"
	"sort"
	"strings"
)

type Endpoint struct {
	IP       string `json:"ip"`
	Adapter  string `json:"adapter"`
	Priority int    `json:"-"`
}

var virtualKeywords = []string{
	"virtual", "vmware", "vbox", "hyper-v", "vethernet",
	"wsl", "docker", "tailscale", "zerotier", "vpn",
	"loopback", "tap-", "tun", "wireguard", "hamachi",
}

// DiscoverLocalEndpoints returns active private IPv4 LAN endpoints sorted by speed priority:
// 0 = Windows 5GHz Mobile Hotspot (Local Area Connection* / Wi-Fi Direct)
// 1 = Wired Ethernet
// 2 = Wi-Fi
// 3 = Other physical adapters
// 4 = Virtual adapters (fallback)
func DiscoverLocalEndpoints() []Endpoint {
	ifaces, err := net.Interfaces()
	if err != nil {
		return []Endpoint{{IP: "127.0.0.1", Adapter: "Localhost", Priority: 9}}
	}

	seen := make(map[string]bool)
	var list []Endpoint

	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}

		nameLower := strings.ToLower(iface.Name)
		isVirtual := false
		for _, kw := range virtualKeywords {
			if strings.Contains(nameLower, kw) {
				isVirtual = true
				break
			}
		}

		priority := 3
		switch {
		case isVirtual:
			priority = 4
		case strings.Contains(nameLower, "local area connection*") || strings.Contains(nameLower, "wi-fi direct"):
			priority = 0
		case strings.Contains(nameLower, "ethernet") || strings.HasPrefix(nameLower, "eth") || strings.HasPrefix(nameLower, "en"):
			priority = 1
		case strings.Contains(nameLower, "wi-fi") || strings.Contains(nameLower, "wifi") || strings.Contains(nameLower, "wlan") || strings.Contains(nameLower, "wireless"):
			priority = 2
		}

		for _, addr := range addrs {
			ipNet, ok := addr.(*net.IPNet)
			if !ok || ipNet.IP == nil {
				continue
			}
			v4 := ipNet.IP.To4()
			if v4 == nil || v4.IsLoopback() || !v4.IsPrivate() {
				continue
			}
			ipStr := v4.String()
			if seen[ipStr] {
				continue
			}
			seen[ipStr] = true
			list = append(list, Endpoint{
				IP:       ipStr,
				Adapter:  iface.Name,
				Priority: priority,
			})
		}
	}

	if len(list) == 0 {
		return []Endpoint{{IP: "127.0.0.1", Adapter: "Localhost", Priority: 9}}
	}

	sort.SliceStable(list, func(i, j int) bool {
		if list[i].Priority != list[j].Priority {
			return list[i].Priority < list[j].Priority
		}
		return list[i].IP < list[j].IP
	})
	return list
}
