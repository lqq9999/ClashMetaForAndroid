package tunnel

import (
	"net"
	"sort"
	"strings"
	"sync"

	"cfa/native/app"

	"github.com/metacubex/mihomo/tunnel/statistic"
)

// Connection is one live connection flattened for the UI. Field
// names are the JSON contract with the Kotlin ConnectionInfo model.
type Connection struct {
	ID              string   `json:"id"`
	Network         string   `json:"network"`
	Host            string   `json:"host"`
	DestinationIP   string   `json:"destinationIP"`
	DestinationPort int      `json:"destinationPort"`
	SourceIP        string   `json:"sourceIP"`
	SourcePort      int      `json:"sourcePort"`
	Rule            string   `json:"rule"`
	RulePayload     string   `json:"rulePayload"`
	Chains          []string `json:"chains"`
	Upload          int64    `json:"upload"`
	Download        int64    `json:"download"`
	Start           int64    `json:"start"`
	Uid             int      `json:"uid"`
	Process         string   `json:"process"`
}

// Owning-app lookups are cached by connection id: the page polls
// once a second and each lookup is a JNI callback into Android.
var (
	connectionOwnerMu    sync.Mutex
	connectionOwnerCache = map[string]struct {
		uid     int
		process string
	}{}
)

// resolveOwner fills uid/process for one connection. Kernel
// metadata rarely carries them: in CMFA builds FindProcess only
// sets Process (package name), never Uid, and under the default
// strict find-process-mode it does not run at all unless a
// PROCESS rule is matched. So ask Android directly with the raw
// socket addresses, the same lookup the kernel uses for PROCESS
// rules; RawDstAddr keeps the fake IP the app actually dialed,
// while DstIP is cleared/resolved by then and never matches.
func resolveOwner(id string, uid int, process string, rawSrc, rawDst net.Addr) (int, string) {
	connectionOwnerMu.Lock()
	cached, ok := connectionOwnerCache[id]
	connectionOwnerMu.Unlock()
	if ok {
		return cached.uid, cached.process
	}

	if uid <= 0 && rawSrc != nil && rawDst != nil {
		if resolved := app.QuerySocketUid(rawSrc, rawDst); resolved > 0 {
			uid = resolved
		}
	}
	if process == "" && uid > 0 {
		process = app.QueryAppByUid(uid)
	}

	connectionOwnerMu.Lock()
	connectionOwnerCache[id] = struct {
		uid     int
		process string
	}{uid, process}
	connectionOwnerMu.Unlock()

	return uid, process
}

// QueryConnections returns a snapshot of all live connections,
// newest first.
func QueryConnections() []*Connection {
	snapshot := statistic.DefaultManager.Snapshot()

	result := make([]*Connection, 0, len(snapshot.Connections))
	alive := make(map[string]struct{}, len(snapshot.Connections))
	for _, info := range snapshot.Connections {
		if info == nil || info.Metadata == nil {
			continue
		}

		m := info.Metadata
		host := m.Host
		if host == "" {
			host = m.SniffHost
		}

		chains := make([]string, 0, len(info.Chain))
		chains = append(chains, info.Chain...)

		id := info.UUID.String()
		alive[id] = struct{}{}
		uid, process := resolveOwner(id, int(m.Uid), m.Process, m.RawSrcAddr, m.RawDstAddr)

		result = append(result, &Connection{
			ID:              id,
			Network:         strings.ToLower(m.NetWork.String()),
			Host:            host,
			DestinationIP:   m.DstIP.String(),
			DestinationPort: int(m.DstPort),
			SourceIP:        m.SrcIP.String(),
			SourcePort:      int(m.SrcPort),
			Rule:            info.Rule,
			RulePayload:     info.RulePayload,
			Chains:          chains,
			Upload:          info.UploadTotal.Load(),
			Download:        info.DownloadTotal.Load(),
			Start:           info.Start.UnixMilli(),
			Uid:             uid,
			Process:         process,
		})
	}

	// Drop cache entries for connections that are gone.
	connectionOwnerMu.Lock()
	for id := range connectionOwnerCache {
		if _, ok := alive[id]; !ok {
			delete(connectionOwnerCache, id)
		}
	}
	connectionOwnerMu.Unlock()

	sort.Slice(result, func(i, j int) bool {
		return result[i].Start > result[j].Start
	})

	return result
}

// CloseConnection closes one live connection by id.
func CloseConnection(id string) bool {
	tracker := statistic.DefaultManager.Get(id)
	if tracker == nil {
		return false
	}

	_ = tracker.Close()

	return true
}

// CloseConnectionsByHost closes every live connection to the given
// host or destination IP, so the next connection re-matches rules
// after a manual routing rule was added or removed. Either
// argument may be empty.
func CloseConnectionsByHost(host string, destinationIP string) int {
	closed := 0

	statistic.DefaultManager.Range(func(c statistic.Tracker) bool {
		info := c.Info()
		if info == nil || info.Metadata == nil {
			return true
		}

		m := info.Metadata
		if (host != "" && (m.Host == host || m.SniffHost == host)) ||
			(destinationIP != "" && m.DstIP.String() == destinationIP) {
			_ = c.Close()
			closed++
		}

		return true
	})

	return closed
}
