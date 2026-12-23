package config

import (
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strings"

	"github.com/dlclark/regexp2"

	"cfa/native/common"

	"github.com/metacubex/mihomo/common/utils"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
)

var processors = []processor{
	patchExternalController, // must before patchOverride, so we only apply ExternalController in Override settings
	patchOverride,
	// Tailscale before manual rules: both prepend rules, so the
	// manual rules (explicit user choice) end up first.
	patchTailscale,
	patchManualRules,
	patchDialerProxies,
	patchGeneral,
	patchProfile,
	patchDns,
	patchTun,
	patchListeners,
	patchProviders,
	validConfig,
}

type processor func(cfg *config.RawConfig, profileDir string) error

func patchOverride(cfg *config.RawConfig, _ string) error {
	if err := json.NewDecoder(strings.NewReader(ReadOverride(OverrideSlotPersist))).Decode(cfg); err != nil {
		log.Warnln("Apply persist override: %s", err.Error())
	}
	if err := json.NewDecoder(strings.NewReader(ReadOverride(OverrideSlotSession))).Decode(cfg); err != nil {
		log.Warnln("Apply session override: %s", err.Error())
	}

	return nil
}

// Manual routing rules created from the live-connections page are
// stored in the persist override under
// clash-for-android.manual-rules (a list of rule strings). They are
// prepended to the profile rules so they match first, survive app
// restarts and profile switches, and take effect through the
// existing override-changed reload. A rule whose target group does
// not exist in the current profile is skipped (logged), never an
// error, so switching profiles cannot break loading.
type manualRulesOverride struct {
	ClashForAndroid struct {
		ManualRules []string `json:"manual-rules"`
	} `json:"clash-for-android"`
}

func manualRuleTarget(rule string) string {
	parts := strings.Split(rule, ",")
	if len(parts) < 3 {
		return ""
	}

	target := strings.TrimSpace(parts[len(parts)-1])
	if target == "no-resolve" && len(parts) >= 4 {
		target = strings.TrimSpace(parts[len(parts)-2])
	}

	return target
}

func patchManualRules(cfg *config.RawConfig, _ string) error {
	var rules []string
	for _, slot := range []OverrideSlot{OverrideSlotPersist, OverrideSlotSession} {
		var parsed manualRulesOverride
		if err := json.NewDecoder(strings.NewReader(ReadOverride(slot))).Decode(&parsed); err != nil {
			continue
		}
		rules = append(rules, parsed.ClashForAndroid.ManualRules...)
	}
	if len(rules) == 0 {
		return nil
	}

	targets := map[string]struct{}{
		"DIRECT": {}, "REJECT": {}, "REJECT-DROP": {}, "PASS": {},
		"COMPATIBLE": {}, "GLOBAL": {},
	}
	for _, group := range cfg.ProxyGroup {
		if name, ok := group["name"].(string); ok {
			targets[name] = struct{}{}
		}
	}
	for _, proxy := range cfg.Proxy {
		if name, ok := proxy["name"].(string); ok {
			targets[name] = struct{}{}
		}
	}

	applied := make([]string, 0, len(rules))
	for _, rule := range rules {
		rule = strings.TrimSpace(rule)
		if rule == "" {
			continue
		}
		if _, ok := targets[manualRuleTarget(rule)]; !ok {
			log.Warnln("Manual rule skipped, target not in profile: %s", rule)
			continue
		}
		applied = append(applied, rule)
	}

	if len(applied) > 0 {
		cfg.Rule = append(applied, cfg.Rule...)
	}

	return nil
}

// Chain-proxy (dialer-proxies) and Tailscale settings live in the
// persist override under clash-for-android, next to manual-rules,
// so they survive restarts/profile switches and ride along in the
// WebDAV backup (the Tailscale auth key is stripped from backups
// by the backup code, like the WebDAV password).
type cfaOverride struct {
	ClashForAndroid struct {
		DialerProxies map[string]string `json:"dialer-proxies"`
		Tailscale     *struct {
			Enable   bool   `json:"enable"`
			Hostname string `json:"hostname"`
			AuthKey  string `json:"auth-key"`
			ExitNode string `json:"exit-node"`
		} `json:"tailscale"`
	} `json:"clash-for-android"`
}

func readCfaOverride() cfaOverride {
	var parsed cfaOverride
	_ = json.NewDecoder(strings.NewReader(ReadOverride(OverrideSlotPersist))).Decode(&parsed)
	return parsed
}

// patchTailscale injects a built-in tailscale outbound (tsnet,
// compiled in via the with_gvisor tag) plus rules sending the
// tailnet CGNAT range and ts.net names to it, so the phone can
// reach tailnet devices (e.g. a NAS on 100.x) without a second
// VPN app. Runs before patchManualRules, whose prepend then puts
// manual rules ahead of these. Disabled or no auth key: no-op.
// An invalid auth key only fails when the outbound first dials,
// never at config load.
func patchTailscale(cfg *config.RawConfig, _ string) error {
	ts := readCfaOverride().ClashForAndroid.Tailscale
	if ts == nil || !ts.Enable || strings.TrimSpace(ts.AuthKey) == "" {
		return nil
	}

	taken := map[string]struct{}{}
	for _, proxy := range cfg.Proxy {
		if name, ok := proxy["name"].(string); ok {
			taken[name] = struct{}{}
		}
	}
	for _, group := range cfg.ProxyGroup {
		if name, ok := group["name"].(string); ok {
			taken[name] = struct{}{}
		}
	}

	name := "Tailscale"
	for i := 1; ; i++ {
		if _, ok := taken[name]; !ok {
			break
		}
		if i == 1 {
			name = "Tailscale-CMFA"
		} else {
			name = fmt.Sprintf("Tailscale-CMFA-%d", i)
		}
	}

	hostname := strings.TrimSpace(ts.Hostname)
	if hostname == "" {
		hostname = "cmfa-android"
	}

	proxy := map[string]any{
		"name":          name,
		"type":          "tailscale",
		"hostname":      hostname,
		"auth-key":      strings.TrimSpace(ts.AuthKey),
		"state-dir":     C.Path.Resolve("tailscale"),
		"udp":           true,
		"accept-routes": true,
	}
	if exitNode := strings.TrimSpace(ts.ExitNode); exitNode != "" {
		proxy["exit-node"] = exitNode
	}

	cfg.Proxy = append(cfg.Proxy, proxy)
	cfg.Rule = append([]string{
		"IP-CIDR,100.64.0.0/10," + name + ",no-resolve",
		"DOMAIN-SUFFIX,ts.net," + name,
	}, cfg.Rule...)

	log.Infoln("Tailscale outbound injected as %s", name)

	return nil
}

// patchDialerProxies applies chain-proxy settings (proxy name ->
// front group or single front proxy) set by long-pressing a proxy
// card. Proxies in the profile's proxies: list get dialer-proxy
// injected directly; provider proxies get a conditional
// override-expr appended to every proxy-provider (only the
// provider actually containing a proxy of that name matches).
// Every entry is re-validated against the current profile:
// unknown front, a front group that (transitively) contains the
// proxy itself, a front chain that loops back to the proxy
// (A -> B -> A, or A -> group -> B -> A), or a provider proxy
// whose front group draws members from providers (membership
// cannot be verified here, so a loop cannot be ruled out) are
// skipped with a log line, never an error, so switching profiles
// cannot break loading. The kernel itself rejects the whole
// config when a dialer-proxy points at a name missing from its
// proxies map (validateDialerProxies), and that map holds only
// built-ins, proxies: list entries and groups -- never provider
// proxies -- so a provider proxy can never be a front, hence the
// existence check (the UI likewise excludes provider proxies
// from the single-node candidates via ProxyInfo.ProviderName).
func patchDialerProxies(cfg *config.RawConfig, _ string) error {
	dialers := readCfaOverride().ClashForAndroid.DialerProxies
	if len(dialers) == 0 {
		return nil
	}

	proxiesByName := map[string]map[string]any{}
	for _, proxy := range cfg.Proxy {
		if name, ok := proxy["name"].(string); ok {
			proxiesByName[name] = proxy
		}
	}

	groupMembers := map[string][]string{}
	groupUsesProvider := map[string]bool{}
	for _, group := range cfg.ProxyGroup {
		name, ok := group["name"].(string)
		if !ok {
			continue
		}
		// Register every group, even one with only use: members,
		// so front-group existence checks see it.
		if _, exists := groupMembers[name]; !exists {
			groupMembers[name] = nil
		}
		if members, ok := group["proxies"].([]any); ok {
			for _, member := range members {
				if memberName, ok := member.(string); ok {
					groupMembers[name] = append(groupMembers[name], memberName)
				}
			}
		}
		if use, ok := group["use"].([]any); ok && len(use) > 0 {
			groupUsesProvider[name] = true
		}
	}

	var groupContains func(group, target string, visited map[string]bool) bool
	groupContains = func(group, target string, visited map[string]bool) bool {
		if visited[group] {
			return false
		}
		visited[group] = true
		for _, member := range groupMembers[group] {
			if member == target {
				return true
			}
			if _, isGroup := groupMembers[member]; isGroup &&
				groupContains(member, target, visited) {
				return true
			}
		}
		return false
	}

	var groupUsesProviders func(group string, visited map[string]bool) bool
	groupUsesProviders = func(group string, visited map[string]bool) bool {
		if visited[group] {
			return false
		}
		visited[group] = true
		if groupUsesProvider[group] {
			return true
		}
		for _, member := range groupMembers[group] {
			if _, isGroup := groupMembers[member]; isGroup &&
				groupUsesProviders(member, visited) {
				return true
			}
		}
		return false
	}

	// Effective chain graph for loop detection: dialer-proxy
	// already present in the profile, overlaid with the override
	// entries whose front exists in this profile. Following a
	// front group expands to its known members, so a loop through
	// a group member's own chain (A -> group -> B -> A) is caught
	// too, not just direct A -> B -> A. The kernel only validates
	// direct proxy -> dialer chains and fails the whole config on
	// a cycle, so cyclic entries must be dropped here.
	effectiveDialer := map[string]string{}
	for name, proxy := range proxiesByName {
		if front, ok := proxy["dialer-proxy"].(string); ok {
			if front = strings.TrimSpace(front); front != "" {
				effectiveDialer[name] = front
			}
		}
	}
	for node, front := range dialers {
		front = strings.TrimSpace(front)
		if front == "" || front == node {
			continue
		}
		if _, isGroup := groupMembers[front]; isGroup {
			effectiveDialer[node] = front
		} else if _, isProxy := proxiesByName[front]; isProxy {
			effectiveDialer[node] = front
		}
	}

	chainLoops := func(node string) bool {
		visited := map[string]bool{}
		stack := []string{effectiveDialer[node]}
		for len(stack) > 0 {
			current := stack[len(stack)-1]
			stack = stack[:len(stack)-1]
			if current == "" || visited[current] {
				continue
			}
			if current == node {
				return true
			}
			visited[current] = true
			if next := effectiveDialer[current]; next != "" {
				stack = append(stack, next)
			}
			// A front group routes through one of its members;
			// any member whose chain returns to node is a loop
			// waiting for that member to be selected.
			stack = append(stack, groupMembers[current]...)
		}
		return false
	}

	nodes := make([]string, 0, len(dialers))
	for node := range dialers {
		nodes = append(nodes, node)
	}
	sort.Strings(nodes)

	for _, node := range nodes {
		front := strings.TrimSpace(dialers[node])
		if front == "" || front == node {
			continue
		}

		_, frontIsGroup := groupMembers[front]
		_, frontIsProxy := proxiesByName[front]
		if !frontIsGroup && !frontIsProxy {
			log.Warnln("Chain proxy skipped, front %s not in profile: %s", front, node)
			continue
		}
		if frontIsGroup && groupContains(front, node, map[string]bool{}) {
			log.Warnln("Chain proxy skipped, front %s contains %s (loop)", front, node)
			continue
		}
		if chainLoops(node) {
			log.Warnln("Chain proxy skipped, front %s chain loops back to %s", front, node)
			continue
		}

		if proxy, ok := proxiesByName[node]; ok {
			proxy["dialer-proxy"] = front
			continue
		}

		// Not in proxies: it must come from a proxy-provider.
		if len(cfg.ProxyProvider) == 0 {
			log.Warnln("Chain proxy skipped, proxy not in profile: %s", node)
			continue
		}
		if frontIsGroup && groupUsesProviders(front, map[string]bool{}) {
			log.Warnln("Chain proxy skipped, cannot verify provider members of %s for %s", front, node)
			continue
		}

		expr := fmt.Sprintf(`(select(.name == %s) | ."dialer-proxy") = %s`,
			quoteOverrideExpr(node), quoteOverrideExpr(front))
		for providerName, provider := range cfg.ProxyProvider {
			if !appendOverrideExpr(provider, expr) {
				log.Warnln("Chain proxy: cannot append override-expr to provider %s", providerName)
			}
		}
	}

	return nil
}

func quoteOverrideExpr(value string) string {
	value = strings.ReplaceAll(value, `\`, `\\`)
	value = strings.ReplaceAll(value, `"`, `\"`)
	value = strings.ReplaceAll(value, "\n", `\n`)
	return `"` + value + `"`
}

func appendOverrideExpr(provider map[string]any, expr string) bool {
	override, _ := provider["override"].(map[string]any)
	if override == nil {
		if _, exists := provider["override"]; exists {
			return false
		}
		override = map[string]any{}
		provider["override"] = override
	}

	switch existing := override["override-expr"].(type) {
	case nil:
		override["override-expr"] = []any{expr}
	case []any:
		override["override-expr"] = append(existing, expr)
	case []string:
		exprs := make([]any, 0, len(existing)+1)
		for _, e := range existing {
			exprs = append(exprs, e)
		}
		override["override-expr"] = append(exprs, expr)
	default:
		return false
	}

	return true
}

func patchExternalController(cfg *config.RawConfig, _ string) error {
	cfg.ExternalController = ""
	cfg.ExternalControllerTLS = ""

	return nil
}

func patchGeneral(cfg *config.RawConfig, profileDir string) error {
	cfg.Interface = ""
	cfg.RoutingMark = 0
	if cfg.ExternalController != "" || cfg.ExternalControllerTLS != "" {
		cfg.ExternalUI = profileDir + "/ui"
	}

	return nil
}

func patchProfile(cfg *config.RawConfig, _ string) error {
	cfg.Profile.StoreSelected = false
	cfg.Profile.StoreFakeIP = true

	return nil
}

func patchDns(cfg *config.RawConfig, _ string) error {
	if !cfg.DNS.Enable {
		cfg.DNS = config.DefaultRawConfig().DNS
		cfg.DNS.Enable = true
		cfg.DNS.NameServer = defaultNameServers
		cfg.DNS.EnhancedMode = C.DNSFakeIP
		cfg.DNS.FakeIPRange = defaultFakeIPRange
		cfg.DNS.FakeIPFilter = defaultFakeIPFilter

		cfg.ClashForAndroid.AppendSystemDNS = true
	}

	if cfg.ClashForAndroid.AppendSystemDNS {
		cfg.DNS.NameServer = append(cfg.DNS.NameServer, "system://")
	}

	return nil
}

func patchTun(cfg *config.RawConfig, _ string) error {
	cfg.Tun.Enable = false
	cfg.Tun.AutoRoute = false
	cfg.Tun.AutoDetectInterface = false
	return nil
}

func patchListeners(cfg *config.RawConfig, _ string) error {
	newListeners := make([]map[string]any, 0, len(cfg.Listeners))
	for _, mapping := range cfg.Listeners {
		if proxyType, existType := mapping["type"].(string); existType {
			switch proxyType {
			case "tproxy", "redir", "tun":
				continue // remove those listeners which is not supported
			}
		}
		newListeners = append(newListeners, mapping)
	}
	cfg.Listeners = newListeners
	return nil
}

func patchProviders(cfg *config.RawConfig, profileDir string) error {
	forEachProviders(cfg, func(index int, total int, key string, provider map[string]any, prefix string) {
		path, _ := provider["path"].(string)
		if len(path) > 0 {
			path = common.ResolveAsRoot(path)
		} else if url, ok := provider["url"].(string); ok {
			path = prefix + "/" + utils.MakeHash([]byte(url)).String() // same as C.GetPathByHash
		} else {
			return // both path and url are empty, maybe inline provider
		}
		provider["path"] = profileDir + "/providers/" + path
	})

	return nil
}

func validConfig(cfg *config.RawConfig, _ string) error {
	if len(cfg.Proxy) == 0 && len(cfg.ProxyProvider) == 0 {
		return errors.New("profile does not contain `proxies` or `proxy-providers`")
	}

	if _, err := regexp2.Compile(cfg.ClashForAndroid.UiSubtitlePattern, 0); err != nil {
		return fmt.Errorf("compile ui-subtitle-pattern: %s", err.Error())
	}

	return nil
}

func process(cfg *config.RawConfig, profileDir string) error {
	for _, p := range processors {
		if err := p(cfg, profileDir); err != nil {
			return err
		}
	}

	return nil
}
