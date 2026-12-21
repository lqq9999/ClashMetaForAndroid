package tunnel

import (
	"context"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/constant/provider"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
)

const defaultTestURL = "https://www.gstatic.com/generate_204"

// preferredTestURL is the test URL of the most recent manual health check.
// The proxy list reads delay history for this URL first so the numbers on
// screen always belong to the URL the user configured, instead of whichever
// URL a random map iteration happens to pick.
var preferredTestURL atomic.Value // string

func PreferredTestURL() string {
	if v := preferredTestURL.Load(); v != nil {
		if s, ok := v.(string); ok && s != "" {
			return s
		}
	}

	return defaultTestURL
}

func setPreferredTestURL(url string) {
	if url != "" {
		preferredTestURL.Store(url)
	}
}

func clampTimeout(timeoutMs int) time.Duration {
	if timeoutMs <= 0 {
		timeoutMs = 5000
	}
	if timeoutMs < 1000 {
		timeoutMs = 1000
	}
	if timeoutMs > 30000 {
		timeoutMs = 30000
	}

	return time.Duration(timeoutMs) * time.Millisecond
}

// HealthCheck tests every member of a proxy group.
//
// When testURL is empty it keeps the legacy behavior: each provider runs its
// own health check with the URL/timeout from the profile. Otherwise members
// are tested directly against testURL with a concurrency limit of 40 (the
// provider health check only allows 10, which makes large groups crawl) and
// a per-proxy timeout. Delay history is recorded per proxy as soon as its
// test finishes, so the UI can poll and display results progressively.
func HealthCheck(name string, testURL string, timeoutMs int) {
	p := tunnel.Proxies()[name]

	if p == nil {
		log.Warnln("Request health check for `%s`: not found", name)

		return
	}

	g, ok := p.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		log.Warnln("Request health check for `%s`: invalid type %s", name, p.Type().String())

		return
	}

	testURL = strings.TrimSpace(testURL)

	if testURL == "" {
		wg := &sync.WaitGroup{}

		for _, pr := range g.Providers() {
			wg.Add(1)

			go func(provider provider.ProxyProvider) {
				provider.HealthCheck()

				wg.Done()
			}(pr)
		}

		wg.Wait()

		return
	}

	setPreferredTestURL(testURL)

	timeout := clampTimeout(timeoutMs)
	sem := make(chan struct{}, 40)
	wg := &sync.WaitGroup{}
	seen := make(map[string]struct{})

	for _, proxy := range g.Proxies() {
		// Expand sub-groups to the leaf proxy they currently route
		// through, so testing a nested group refreshes the shared
		// leaf history (and its freshness) instead of recording a
		// separate history on the group itself.
		proxy = leafProxy(proxy)

		// REJECT always "times out" and shows no delay; skip it.
		if proxy.Type() == C.Reject || proxy.Type() == C.RejectDrop {
			continue
		}

		if _, dup := seen[proxy.Name()]; dup {
			continue
		}
		seen[proxy.Name()] = struct{}{}

		wg.Add(1)

		go func(proxy C.Proxy) {
			defer wg.Done()

			sem <- struct{}{}
			defer func() { <-sem }()

			ctx, cancel := context.WithTimeout(context.Background(), timeout)
			defer cancel()

			_, _ = proxy.URLTest(ctx, testURL, nil)
		}(proxy)
	}

	wg.Wait()
}

// HealthCheckProxy tests a single proxy by name.
func HealthCheckProxy(name string, testURL string, timeoutMs int) {
	p := tunnel.Proxies()[name]

	if p == nil {
		log.Warnln("Request health check for proxy `%s`: not found", name)

		return
	}

	testURL = strings.TrimSpace(testURL)
	if testURL == "" {
		testURL = defaultTestURL
	}

	setPreferredTestURL(testURL)

	ctx, cancel := context.WithTimeout(context.Background(), clampTimeout(timeoutMs))
	defer cancel()

	_, _ = p.URLTest(ctx, testURL, nil)
}

func HealthCheckAll() {
	for _, g := range QueryProxyGroupNames(false) {
		go func(group string) {
			HealthCheck(group, "", 0)
		}(g)
	}
}
