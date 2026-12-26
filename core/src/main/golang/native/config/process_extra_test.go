package config

import "testing"

func TestUniqueExtraName(t *testing.T) {
	taken := map[string]struct{}{"香港01": {}, "香港01（额外）": {}}
	if got := uniqueExtraName("日本01", taken); got != "日本01" {
		t.Fatalf("free name changed: %s", got)
	}
	if got := uniqueExtraName("香港01", taken); got != "香港01（额外）-2" {
		t.Fatalf("double clash: %s", got)
	}
	taken["香港01（额外）-2"] = struct{}{}
	if got := uniqueExtraName("香港01", taken); got != "香港01（额外）-3" {
		t.Fatalf("triple clash: %s", got)
	}
	if got := uniqueExtraName("额外节点", map[string]struct{}{"额外节点": {}}); got != "额外节点（额外）" {
		t.Fatalf("group clash: %s", got)
	}
}

func TestSelectExtraNodes(t *testing.T) {
	extra := &extraNodesOverride{
		Local: []map[string]any{
			{"name": "本地A", "type": "ss"},
			{"name": "a|b", "type": "ss"},
		},
		Include: map[string][]string{
			"uuid-1": {"local|本地A", "sub|我的订阅|节点|1", "local|不存在", "bogus", "local|本地A", "local|a|b"},
			"uuid-2": {"local|本地A"},
		},
	}
	extra.Subscriptions = append(extra.Subscriptions, struct {
		Name  string           `json:"name"`
		URL   string           `json:"url"`
		Nodes []map[string]any `json:"nodes"`
	}{Name: "我的订阅", Nodes: []map[string]any{{"name": "节点|1", "type": "vless"}}})

	nodes, missing := selectExtraNodes(extra, "uuid-1")
	if len(nodes) != 3 || nodes[0]["name"] != "本地A" ||
		nodes[1]["name"] != "节点|1" || nodes[2]["name"] != "a|b" {
		t.Fatalf("selected: %v", nodes)
	}
	if len(missing) != 2 {
		t.Fatalf("missing: %v", missing)
	}
	if nodes, _ := selectExtraNodes(extra, "uuid-unknown"); len(nodes) != 0 {
		t.Fatalf("unknown profile selected %v", nodes)
	}
	if nodes, _ := selectExtraNodes(nil, "uuid-1"); nodes != nil {
		t.Fatalf("nil store selected %v", nodes)
	}
}

func TestExtraGroupMatches(t *testing.T) {
	hk := map[string]any{"name": "香港", "filter": "(?i)香港|HK"}
	if !extraGroupMatches(hk, "香港01", "ss") {
		t.Fatal("filter should match")
	}
	if extraGroupMatches(hk, "日本01", "ss") {
		t.Fatal("filter should not match")
	}
	// Backtick-separated filters: any part matches.
	multi := map[string]any{"filter": "香港`日本"}
	if !extraGroupMatches(multi, "日本01", "ss") {
		t.Fatal("second filter part should match")
	}
	excl := map[string]any{"filter": "香港", "exclude-filter": "过期|官网"}
	if extraGroupMatches(excl, "香港过期节点", "ss") {
		t.Fatal("exclude-filter should block")
	}
	exclType := map[string]any{"filter": "香港", "exclude-type": "Shadowsocks|Vmess"}
	if extraGroupMatches(exclType, "香港01", "ss") {
		t.Fatal("exclude-type alias should block ss")
	}
	if !extraGroupMatches(exclType, "香港01", "trojan") {
		t.Fatal("exclude-type should not block trojan")
	}
	for _, key := range []string{"include-all", "include-all-proxies", "include-all-providers"} {
		group := map[string]any{"filter": "香港", key: true}
		if extraGroupMatches(group, "香港01", "ss") {
			t.Fatalf("%s group must not get explicit members", key)
		}
	}
	if extraGroupMatches(map[string]any{"filter": "(["}, "香港01", "ss") {
		t.Fatal("uncompilable filter must skip group")
	}
	if extraGroupMatches(map[string]any{"name": "无过滤"}, "香港01", "ss") {
		t.Fatal("group without filter must not match")
	}
}

func TestInsertExtraGroup(t *testing.T) {
	base := func() []map[string]any {
		return []map[string]any{{"name": "A"}, {"name": "B"}, {"name": "C"}}
	}
	extra := map[string]any{"name": "额外节点"}
	names := func(groups []map[string]any) []string {
		var out []string
		for _, group := range groups {
			out = append(out, group["name"].(string))
		}
		return out
	}
	cases := map[string][]string{
		"first":     {"额外节点", "A", "B", "C"},
		"last":      {"A", "B", "C", "额外节点"},
		"":          {"A", "B", "C", "额外节点"},
		"after:B":   {"A", "B", "额外节点", "C"},
		"after:不存在": {"A", "B", "C", "额外节点"},
	}
	for position, want := range cases {
		got := names(insertExtraGroup(base(), extra, position))
		if len(got) != len(want) {
			t.Fatalf("position %q: %v", position, got)
		}
		for i := range want {
			if got[i] != want[i] {
				t.Fatalf("position %q: got %v want %v", position, got, want)
			}
		}
	}
}

func TestProfileUUIDFromDir(t *testing.T) {
	if got := profileUUIDFromDir("/data/files/imported/abc-123"); got != "abc-123" {
		t.Fatalf("got %s", got)
	}
	if got := profileUUIDFromDir("/data/files/imported/abc-123/"); got != "abc-123" {
		t.Fatalf("trailing slash: %s", got)
	}
}

func TestAppendGroupMember(t *testing.T) {
	group := map[string]any{"proxies": []any{"A"}}
	appendGroupMember(group, "B")
	appendGroupMember(group, "B")
	if members := group["proxies"].([]any); len(members) != 2 {
		t.Fatalf("members: %v", members)
	}
	empty := map[string]any{}
	appendGroupMember(empty, "X")
	if members := empty["proxies"].([]any); len(members) != 1 || members[0] != "X" {
		t.Fatalf("empty group: %v", empty)
	}
}
