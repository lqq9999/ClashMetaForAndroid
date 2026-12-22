package tunnel

import (
	"sort"
	"strings"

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

// QueryConnections returns a snapshot of all live connections,
// newest first. Source/destination addresses ride along so the
// Kotlin side can resolve the owning app via
// ConnectivityManager.getConnectionOwnerUid.
func QueryConnections() []*Connection {
	snapshot := statistic.DefaultManager.Snapshot()

	result := make([]*Connection, 0, len(snapshot.Connections))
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

		result = append(result, &Connection{
			ID:              info.UUID.String(),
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
			Uid:             int(m.Uid),
			Process:         m.Process,
		})
	}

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
