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
	// Extra nodes before chain proxies, so a dialer-proxies
	// entry can also front an injected node (and an injected
	// node carrying its own dialer-proxy is validated here).
	patchExtraNodes,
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
			// Pointer so files written before this switch
			// existed (field absent) keep the old default true.
			AcceptRoutes *bool `json:"accept-routes"`
		} `json:"tailscale"`
		ExtraNodes *extraNodesOverride `json:"extra-nodes"`
	} `json:"clash-for-android"`
}

// Locally stored extra nodes (share links / pure-node
// subscriptions) live in the persist override under
// clash-for-android.extra-nodes. Node entries are full mihomo
// proxy objects kept as raw maps so every protocol field passes
// through untouched. Include maps a profile UUID to the node
// keys joining that profile ("local|<name>" or
// "sub|<subscription name>|<name>"); Position maps a profile
// UUID to where the injected group sits ("first", "last" or
// "after:<group name>", default "last").
type extraNodesOverride struct {
	Local         []map[string]any `json:"local"`
	Subscriptions []struct {
		Name  string           `json:"name"`
		URL   string           `json:"url"`
		Nodes []map[string]any `json:"nodes"`
	} `json:"subscriptions"`
	Include  map[string][]string `json:"include"`
	Position map[string]string   `json:"position"`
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

	acceptRoutes := true
	if ts.AcceptRoutes != nil {
		acceptRoutes = *ts.AcceptRoutes
	}

	proxy := map[string]any{
		"name":          name,
		"type":          "tailscale",
		"hostname":      hostname,
		"auth-key":      strings.TrimSpace(ts.AuthKey),
		"state-dir":     C.Path.Resolve("tailscale"),
		"udp":           true,
		"accept-routes": acceptRoutes,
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

// profileUUIDFromDir extracts the profile UUID from the profile
// directory path (files/imported/<uuid>); it is the key the
// extra-nodes include/position maps are stored under.
func profileUUIDFromDir(profileDir string) string {
	dir := strings.TrimRight(profileDir, "/")
	if idx := strings.LastIndex(dir, "/"); idx >= 0 {
		return dir[idx+1:]
	}
	return dir
}

// selectExtraNodes resolves the include keys for one profile to
// the stored node objects, in include order. Unknown or
// malformed keys come back in missing so the caller can log
// them; duplicate keys resolve once.
func selectExtraNodes(extra *extraNodesOverride, profileUUID string) (nodes []map[string]any, missing []string) {
	if extra == nil {
		return nil, nil
	}

	seen := map[string]struct{}{}
	for _, key := range extra.Include[profileUUID] {
		if _, dup := seen[key]; dup {
			continue
		}
		seen[key] = struct{}{}

		var found map[string]any
		if strings.HasPrefix(key, "local|") {
			name := strings.TrimPrefix(key, "local|")
			for _, node := range extra.Local {
				if nodeName, _ := node["name"].(string); nodeName == name {
					found = node
					break
				}
			}
		} else if strings.HasPrefix(key, "sub|") {
			// Subscription and node names may themselves contain
			// "|"; the subscription name is matched against the
			// stored subscriptions, longest first, so the split
			// point is unambiguous in practice.
			rest := strings.TrimPrefix(key, "sub|")
			best := -1
			for i, sub := range extra.Subscriptions {
				if strings.HasPrefix(rest, sub.Name+"|") &&
					(best < 0 || len(sub.Name) > len(extra.Subscriptions[best].Name)) {
					best = i
				}
			}
			if best >= 0 {
				name := strings.TrimPrefix(rest, extra.Subscriptions[best].Name+"|")
				for _, node := range extra.Subscriptions[best].Nodes {
					if nodeName, _ := node["name"].(string); nodeName == name {
						found = node
						break
					}
				}
			}
		}

		if found == nil {
			missing = append(missing, key)
		} else {
			nodes = append(nodes, found)
		}
	}

	return nodes, missing
}

// uniqueExtraName returns name unchanged when free, otherwise
// name+"（额外）", then that plus -2, -3, ... until free. The
// caller registers the result in taken.
func uniqueExtraName(name string, taken map[string]struct{}) string {
	if _, ok := taken[name]; !ok {
		return name
	}
	candidate := name + "（额外）"
	for i := 2; ; i++ {
		if _, ok := taken[candidate]; !ok {
			return candidate
		}
		candidate = fmt.Sprintf("%s（额外）-%d", name, i)
	}
}

// extraTypeAliases maps a config proxy type to the kernel's
// AdapterType string, which is what a group's exclude-type list
// is written against (e.g. "Shadowsocks|Vmess").
var extraTypeAliases = map[string]string{
	"ss": "Shadowsocks", "ssr": "ShadowsocksR", "snell": "Snell",
	"socks5": "Socks5", "http": "Http", "vmess": "Vmess",
	"vless": "Vless", "trojan": "Trojan", "hysteria": "Hysteria",
	"hysteria2": "Hysteria2", "wireguard": "WireGuard",
	"tuic": "Tuic", "ssh": "Ssh", "mieru": "Mieru",
	"anytls": "AnyTLS", "openvpn": "OpenVPN",
	"tailscale": "Tailscale",
}

func extraGroupFlag(group map[string]any, key string) bool {
	switch value := group[key].(type) {
	case bool:
		return value
	case string:
		return strings.EqualFold(strings.TrimSpace(value), "true")
	}
	return false
}

// extraGroupMatches reports whether an injected node belongs in
// an existing group by the group's own filter rules, mirroring
// the kernel's provider filtering: filter / exclude-filter are
// backtick-separated regexp2 patterns (any filter match joins,
// any exclude-filter match stays out), exclude-type is a
// pipe-separated type list. Groups with include-all* expand
// over every proxy in the kernel, so they never match here --
// appending explicitly would list the node twice. A pattern
// that fails to compile skips the group entirely.
func extraGroupMatches(group map[string]any, nodeName, nodeType string) bool {
	if extraGroupFlag(group, "include-all") ||
		extraGroupFlag(group, "include-all-proxies") ||
		extraGroupFlag(group, "include-all-providers") {
		return false
	}

	filter, _ := group["filter"].(string)
	if strings.TrimSpace(filter) == "" {
		return false
	}

	matched := false
	for _, pattern := range strings.Split(filter, "`") {
		if pattern == "" {
			continue
		}
		reg, err := regexp2.Compile(pattern, 0)
		if err != nil {
			return false
		}
		if ok, _ := reg.MatchString(nodeName); ok {
			matched = true
		}
	}
	if !matched {
		return false
	}

	if excludeFilter, _ := group["exclude-filter"].(string); excludeFilter != "" {
		for _, pattern := range strings.Split(excludeFilter, "`") {
			if pattern == "" {
				continue
			}
			reg, err := regexp2.Compile(pattern, 0)
			if err != nil {
				return false
			}
			if ok, _ := reg.MatchString(nodeName); ok {
				return false
			}
		}
	}

	if excludeType, _ := group["exclude-type"].(string); excludeType != "" {
		alias := extraTypeAliases[strings.ToLower(nodeType)]
		for _, excluded := range strings.Split(excludeType, "|") {
			excluded = strings.TrimSpace(excluded)
			if excluded == "" {
				continue
			}
			if strings.EqualFold(excluded, nodeType) ||
				(alias != "" && strings.EqualFold(excluded, alias)) {
				return false
			}
		}
	}

	return true
}

// appendGroupMember adds name to a group's proxies list unless
// already present, tolerating the []any shape YAML decoding
// produces as well as []string.
func appendGroupMember(group map[string]any, name string) {
	switch members := group["proxies"].(type) {
	case nil:
		group["proxies"] = []any{name}
	case []any:
		for _, member := range members {
			if member == name {
				return
			}
		}
		group["proxies"] = append(members, name)
	case []string:
		for _, member := range members {
			if member == name {
				return
			}
		}
		group["proxies"] = append(members, name)
	}
}

// insertExtraGroup places the injected group per the stored
// position: "first", "after:<group name>" (missing group falls
// back to the end), anything else (including "" and "last") at
// the end.
func insertExtraGroup(groups []map[string]any, group map[string]any, position string) []map[string]any {
	position = strings.TrimSpace(position)
	switch {
	case position == "first":
		return append([]map[string]any{group}, groups...)
	case strings.HasPrefix(position, "after:"):
		anchor := strings.TrimPrefix(position, "after:")
		for i, existing := range groups {
			if name, _ := existing["name"].(string); name == anchor {
				groups = append(groups, nil)
				copy(groups[i+2:], groups[i+1:])
				groups[i+1] = group
				return groups
			}
		}
	}
	return append(groups, group)
}

// patchExtraNodes injects the extra nodes selected for the
// current profile (see extraNodesOverride) into cfg.Proxy, plus
// a select group "额外节点" holding them, and appends each
// injected node to existing groups whose filter matches it
// (region groups), so an extra Hong Kong node shows up in the
// Hong Kong group without manual group editing. Name clashes
// with existing proxies/groups get a "（额外）" suffix. A
// dialer-proxy pointing at a name that does not exist after
// injection (or looping through other injected nodes) is
// dropped, because the kernel rejects the whole config for
// that. Bad stored nodes (missing name/type, unknown include
// key) are skipped with a log line, never an error; no nodes
// selected for this profile is a complete no-op.
func patchExtraNodes(cfg *config.RawConfig, profileDir string) error {
	extra := readCfaOverride().ClashForAndroid.ExtraNodes
	if extra == nil {
		return nil
	}

	profileUUID := profileUUIDFromDir(profileDir)
	if len(extra.Include[profileUUID]) == 0 {
		return nil
	}

	selected, missing := selectExtraNodes(extra, profileUUID)
	for _, key := range missing {
		log.Warnln("Extra node skipped, not in store: %s", key)
	}
	if len(selected) == 0 {
		return nil
	}

	taken := map[string]struct{}{
		"DIRECT": {}, "REJECT": {}, "REJECT-DROP": {}, "PASS": {},
		"COMPATIBLE": {}, "GLOBAL": {},
	}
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

	type injectedNode struct {
		proxy     map[string]any
		origName  string
		finalName string
		nodeType  string
	}
	var injected []injectedNode
	for _, node := range selected {
		name, _ := node["name"].(string)
		nodeType, _ := node["type"].(string)
		if strings.TrimSpace(name) == "" || strings.TrimSpace(nodeType) == "" {
			log.Warnln("Extra node skipped, missing name or type: %v", node["name"])
			continue
		}

		proxy := make(map[string]any, len(node))
		for key, value := range node {
			proxy[key] = value
		}
		finalName := uniqueExtraName(name, taken)
		taken[finalName] = struct{}{}
		proxy["name"] = finalName

		injected = append(injected, injectedNode{
			proxy: proxy, origName: name,
			finalName: finalName, nodeType: nodeType,
		})
	}
	if len(injected) == 0 {
		return nil
	}

	// Validate dialer-proxy on injected nodes: the target must
	// exist after injection (existing proxy/group, built-in or
	// another injected node) and must not loop back through
	// injected nodes. Otherwise drop the field -- the kernel
	// fails the whole config load on a dangling or cyclic
	// dialer-proxy.
	injectedDialer := map[string]string{}
	for _, node := range injected {
		front, present := node.proxy["dialer-proxy"]
		if !present {
			continue
		}
		frontName, _ := front.(string)
		frontName = strings.TrimSpace(frontName)
		if frontName == "" || frontName == node.finalName {
			delete(node.proxy, "dialer-proxy")
			log.Warnln("Extra node %s: invalid dialer-proxy dropped", node.finalName)
			continue
		}
		if _, ok := taken[frontName]; !ok {
			delete(node.proxy, "dialer-proxy")
			log.Warnln("Extra node %s: dialer-proxy %s not in profile, dropped",
				node.finalName, frontName)
			continue
		}
		node.proxy["dialer-proxy"] = frontName
		injectedDialer[node.finalName] = frontName
	}
	for _, node := range injected {
		visited := map[string]bool{}
		for current := injectedDialer[node.finalName]; current != ""; current = injectedDialer[current] {
			if current == node.finalName || visited[current] {
				delete(node.proxy, "dialer-proxy")
				delete(injectedDialer, node.finalName)
				log.Warnln("Extra node %s: dialer-proxy chain loops, dropped", node.finalName)
				break
			}
			visited[current] = true
		}
	}

	for _, node := range injected {
		cfg.Proxy = append(cfg.Proxy, node.proxy)

		// A WireGuard node with an IPv6 address needs the
		// general IPv6 switch on, or its traffic never leaves.
		if strings.EqualFold(node.nodeType, "wireguard") {
			if ipv6, _ := node.proxy["ipv6"].(string); strings.TrimSpace(ipv6) != "" {
				cfg.IPv6 = true
			}
		}
	}

	// Region grouping by each existing group's own filter.
	// Matching uses the original node name: a renamed clash
	// ("香港01（额外）") still belongs to the 香港 group even
	// when the filter is anchored.
	for _, group := range cfg.ProxyGroup {
		for _, node := range injected {
			if extraGroupMatches(group, node.origName, node.nodeType) {
				appendGroupMember(group, node.finalName)
			}
		}
	}

	members := make([]any, 0, len(injected))
	for _, node := range injected {
		members = append(members, node.finalName)
	}
	groupName := uniqueExtraName("额外节点", taken)
	extraGroup := map[string]any{
		"name":    groupName,
		"type":    "select",
		"proxies": members,
	}
	cfg.ProxyGroup = insertExtraGroup(cfg.ProxyGroup, extraGroup, extra.Position[profileUUID])

	log.Infoln("Extra nodes injected: %d into group %s", len(injected), groupName)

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
