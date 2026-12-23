package tunnel

import (
	"encoding/json"
	"sort"
	"strings"

	"github.com/dlclark/regexp2"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/constant/provider"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
)

type SortMode int

const (
	Default SortMode = iota
	Title
	Delay
)

type Proxy struct {
	Name     string `json:"name"`
	Title    string `json:"title"`
	Subtitle string `json:"subtitle"`
	Type     string `json:"type"`
	Delay    int    `json:"delay"`
	Tested   bool   `json:"tested"`
	IsGroup  bool   `json:"isGroup"`
	// LastTestAt is the Unix-milli time of the delay history entry
	// the displayed delay came from, 0 when never tested. Delay
	// history is stored per proxy in the kernel, so the same node
	// shares one result across every group it appears in; the UI
	// uses this to avoid re-testing nodes that are still fresh.
	LastTestAt int64 `json:"lastTestAt"`
	// DialerProxy is the effective chain front (group or single
	// proxy) reported by the kernel ("" when none), shown as a
	// marker on the card.
	DialerProxy string `json:"dialerProxy"`
	// ProviderName is the proxy-provider this proxy came from,
	// "" for proxies: list entries and groups. Provider proxies
	// cannot be a chain front (the kernel's dialer-proxy
	// validation map excludes them, so pointing at one fails the
	// whole config load); the UI uses this to keep them out of
	// the single-node front candidates.
	ProviderName string `json:"providerName"`
}

type ProxyGroup struct {
	Type    string   `json:"type"`
	Now     string   `json:"now"`
	Fixed   string   `json:"fixed"`
	Proxies []*Proxy `json:"proxies"`
}

type sortableProxyList struct {
	list []*Proxy
	less func(a, b *Proxy) bool
}

func (s *sortableProxyList) Len() int {
	return len(s.list)
}

func (s *sortableProxyList) Less(i, j int) bool {
	return s.less(s.list[i], s.list[j])
}

func (s *sortableProxyList) Swap(i, j int) {
	s.list[i], s.list[j] = s.list[j], s.list[i]
}

func QueryProxyGroupNames(excludeNotSelectable bool) []string {
	mode := tunnel.Mode()

	if mode == tunnel.Direct {
		return []string{}
	}

	global := tunnel.Proxies()["GLOBAL"].Adapter().(outboundgroup.ProxyGroup)
	proxies := global.Providers()[0].Proxies()
	result := make([]string, 0, len(proxies)+1)

	if mode == tunnel.Global {
		result = append(result, "GLOBAL")
	}

	for _, p := range proxies {
		if g, ok := p.Adapter().(outboundgroup.ProxyGroup); ok {
			if !excludeNotSelectable || p.Type() == C.Selector ||
				p.Type() == C.URLTest || p.Type() == C.Fallback {
				if g.Hidden() {
					continue
				}
				result = append(result, p.Name())
			}
		}
	}

	return result
}

func QueryProxyGroup(name string, sortMode SortMode, uiSubtitlePattern *regexp2.Regexp) *ProxyGroup {
	p := tunnel.Proxies()[name]

	if p == nil {
		log.Warnln("Query group `%s`: not found", name)

		return nil
	}

	g, ok := p.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		log.Warnln("Query group `%s`: invalid type %s", name, p.Type().String())

		return nil
	}

	proxies := convertProxies(g.Proxies(), uiSubtitlePattern)
	// 	proxies := collectProviders(g.Providers(), uiSubtitlePattern)

	switch sortMode {
	case Title:
		wrapper := &sortableProxyList{
			list: proxies,
			less: func(a, b *Proxy) bool {
				return strings.Compare(a.Title, b.Title) < 0
			},
		}

		sort.Sort(wrapper)
	case Delay:
		wrapper := &sortableProxyList{
			list: proxies,
			less: func(a, b *Proxy) bool {
				return a.Delay < b.Delay
			},
		}

		sort.Sort(wrapper)
	case Default:
	default:
	}

	return &ProxyGroup{
		Type:    g.Type().String(),
		Now:     g.Now(),
		Fixed:   fixedOf(g),
		Proxies: proxies,
	}
}

// fixedOf returns the pinned proxy of a url-test/fallback group, parsed
// from the group's MarshalJSON ("fixed" field). Selector and other group
// types have no such field and yield "".
func fixedOf(g outboundgroup.ProxyGroup) string {
	raw, err := g.MarshalJSON()
	if err != nil {
		return ""
	}

	var parsed struct {
		Fixed string `json:"fixed"`
	}

	if err := json.Unmarshal(raw, &parsed); err != nil {
		return ""
	}

	return parsed.Fixed
}

func PatchSelector(selector, name string) bool {
	p := tunnel.Proxies()[selector]

	if p == nil {
		log.Warnln("Patch selector `%s`: not found", selector)

		return false
	}

	g, ok := p.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		log.Warnln("Patch selector `%s`: invalid type %s", selector, p.Type().String())

		return false
	}

	s, ok := g.(outboundgroup.SelectAble)
	if !ok {
		log.Warnln("Patch selector `%s`: invalid type %s", selector, p.Type().String())

		return false
	}

	if name == "" {
		// Unpin a url-test/fallback group back to automatic selection.
		s.ForceSet("")
	} else if err := s.Set(name); err != nil {
		log.Warnln("Patch selector `%s`: %s", selector, err.Error())
	}

	log.Infoln("Patch selector %s -> %s", selector, name)

	closeConnByGroup(selector)

	return true
}

func convertProxies(proxies []C.Proxy, uiSubtitlePattern *regexp2.Regexp) []*Proxy {
	result := make([]*Proxy, 0, 128)

	for _, p := range proxies {
		name := p.Name()
		title := name
		subtitle := p.Type().String()

		if uiSubtitlePattern != nil {
			if _, ok := p.Adapter().(outboundgroup.ProxyGroup); !ok {
				runes := []rune(name)
				match, err := uiSubtitlePattern.FindRunesMatch(runes)
				if err == nil && match != nil {
					title = string(runes[:match.Index]) + string(runes[match.Index+match.Length:])
					subtitle = string(runes[match.Index : match.Index+match.Length])
				}
			}
		}
		delay, tested, lastTestAt := delayOf(leafProxy(p))
		_, isGroup := p.Adapter().(outboundgroup.ProxyGroup)

		result = append(result, &Proxy{
			Name:         name,
			Title:        strings.TrimSpace(title),
			Subtitle:     strings.TrimSpace(subtitle),
			Type:         p.Type().String(),
			Delay:        delay,
			Tested:       tested,
			IsGroup:      isGroup,
			LastTestAt:   lastTestAt,
			DialerProxy:  p.ProxyInfo().DialerProxy,
			ProviderName: p.ProxyInfo().ProviderName,
		})
	}
	return result
}

func collectProviders(providers []provider.ProxyProvider, uiSubtitlePattern *regexp2.Regexp) []*Proxy {
	result := make([]*Proxy, 0, 128)

	for _, p := range providers {
		for _, px := range p.Proxies() {
			name := px.Name()
			title := name
			subtitle := px.Type().String()

			if uiSubtitlePattern != nil {
				if _, ok := px.Adapter().(outboundgroup.ProxyGroup); !ok {
					runes := []rune(name)
					match, err := uiSubtitlePattern.FindRunesMatch(runes)
					if err == nil && match != nil {
						title = string(runes[:match.Index]) + string(runes[match.Index+match.Length:])
						subtitle = string(runes[match.Index : match.Index+match.Length])
					}
				}
			}

			delay, tested, lastTestAt := delayOf(leafProxy(px))
			_, isGroup := px.Adapter().(outboundgroup.ProxyGroup)

			result = append(result, &Proxy{
				Name:         name,
				Title:        strings.TrimSpace(title),
				Subtitle:     strings.TrimSpace(subtitle),
				Type:         px.Type().String(),
				Delay:        delay,
				Tested:       tested,
				IsGroup:      isGroup,
				LastTestAt:   lastTestAt,
				DialerProxy:  px.ProxyInfo().DialerProxy,
				ProviderName: px.ProxyInfo().ProviderName,
			})
		}
	}

	return result
}

// leafProxy resolves a (possibly nested) group to the proxy it
// currently routes through, following Now() down to a real proxy.
// A sub-group card therefore shows the shared delay history of its
// current node instead of a history of its own: testing the node in
// any one group updates every group that contains it, and nested
// groups never need a test of their own just to display a delay.
// Groups without a current proxy (load-balance) and cycles resolve
// to the group itself.
func leafProxy(p C.Proxy) C.Proxy {
	seen := make(map[string]struct{})

	for depth := 0; depth < 16; depth++ {
		g, ok := p.Adapter().(outboundgroup.ProxyGroup)
		if !ok {
			return p
		}

		now := g.Now()
		if now == "" {
			return p
		}

		if _, dup := seen[p.Name()]; dup {
			return p
		}
		seen[p.Name()] = struct{}{}

		var next C.Proxy
		for _, member := range g.Proxies() {
			if member.Name() == now {
				next = member
				break
			}
		}
		if next == nil {
			return p
		}

		p = next
	}

	return p
}

// delayOf returns the last delay recorded for the preferred test URL,
// falling back to the default test URL. tested reports whether any history
// exists for the URL the delay came from, so the UI can tell a timeout
// (tested, delay 65535) apart from a proxy that was never tested.
// lastTestAt is the time (Unix milli) of that same history entry, so
// the UI can tell how fresh the displayed delay is.
func delayOf(p C.Proxy) (int, bool, int64) {
	url := PreferredTestURL()

	if history, ok := lastDelayHistory(p, url); ok {
		return int(p.LastDelayForTestUrl(url)), true, history.Time.UnixMilli()
	}

	if url != defaultTestURL {
		if history, ok := lastDelayHistory(p, defaultTestURL); ok {
			return int(p.LastDelayForTestUrl(defaultTestURL)), true, history.Time.UnixMilli()
		}
	}

	return int(p.LastDelayForTestUrl(url)), false, 0
}

func lastDelayHistory(p C.Proxy, url string) (C.DelayHistory, bool) {
	if h, ok := p.(interface {
		DelayHistoryForTestUrl(string) []C.DelayHistory
	}); ok {
		histories := h.DelayHistoryForTestUrl(url)
		if len(histories) > 0 {
			return histories[len(histories)-1], true
		}

		return C.DelayHistory{}, false
	}

	state, ok := p.ExtraDelayHistories()[url]
	if ok && len(state.History) > 0 {
		return state.History[len(state.History)-1], true
	}

	return C.DelayHistory{}, false
}
