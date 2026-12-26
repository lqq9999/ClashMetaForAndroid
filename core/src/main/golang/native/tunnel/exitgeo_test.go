package tunnel

import (
	"encoding/json"
	"strings"
	"testing"
)

func vote(source, code string) sourceVote {
	return sourceVote{source: source, countryCode: code}
}

func mainVote(code, connType string) sourceVote {
	return sourceVote{
		source: "ipwho.is", isMain: true,
		countryCode: code, connType: connType,
	}
}

func proxyVote(source string, proxy bool) sourceVote {
	v := vote(source, "HK")
	v.proxy, v.proxyKnown = proxy, true
	return v
}

func TestDecideCountryMajorityWithDissent(t *testing.T) {
	winner, detail := decideCountry([]sourceVote{
		mainVote("HK", "hosting"),
		vote("ipquery.io", "HK"),
		vote("ip-api.com", "JP"),
		vote("ip2location.io", "HK"),
		vote("iplocate.io", "HK"),
		vote("proxycheck.io", "SG"),
	})

	if winner != "HK" {
		t.Fatalf("winner = %s, want HK (%s)", winner, detail)
	}
	if !strings.Contains(detail, "6 家投票，4 家报 HK") ||
		!strings.Contains(detail, "ip-api.com 报 JP") ||
		!strings.Contains(detail, "proxycheck.io 报 SG") {
		t.Fatalf("detail missing vote/dissent: %s", detail)
	}
}

func TestDecideCountryTieKeepsMain(t *testing.T) {
	winner, detail := decideCountry([]sourceVote{
		mainVote("TW", "residential"),
		vote("ipquery.io", "HK"),
		vote("ip-api.com", "HK"),
		vote("ip2location.io", "TW"),
	})

	if winner != "TW" {
		t.Fatalf("winner = %s, want TW (%s)", winner, detail)
	}
	if !strings.Contains(detail, "平票保留主查") {
		t.Fatalf("detail missing tie note: %s", detail)
	}
}

func TestDecideCountryIdentMeDoesNotVote(t *testing.T) {
	ident := vote("ident.me", "US")
	ident.countryOnly = true

	winner, detail := decideCountry([]sourceVote{
		mainVote("JP", "hosting"), ident,
	})

	if winner != "JP" || !strings.Contains(detail, "1 家投票") {
		t.Fatalf("winner=%s detail=%s", winner, detail)
	}
}

func TestDecideCleanlinessDirtyByProxyMajority(t *testing.T) {
	level, detail := decideCleanliness([]sourceVote{
		mainVote("HK", "hosting"),
		proxyVote("ipquery.io", true),
		proxyVote("ip-api.com", true),
		proxyVote("ip2location.io", true),
		proxyVote("iplocate.io", false),
		proxyVote("proxycheck.io", false),
	})

	if level != "dirty" || !strings.Contains(detail, "5 家里 3 家标记代理") {
		t.Fatalf("level=%s detail=%s", level, detail)
	}
}

func TestDecideCleanlinessSingleProxyVoteIsFairNotDirty(t *testing.T) {
	// 1 of 2 is not a strict majority and below the >=2 floor.
	level, _ := decideCleanliness([]sourceVote{
		mainVote("HK", "hosting"),
		proxyVote("ipquery.io", true),
		proxyVote("ip-api.com", false),
	})

	if level != "fair" {
		t.Fatalf("level=%s, want fair", level)
	}
}

func TestDecideCleanlinessRiskThresholds(t *testing.T) {
	withRisk := func(risk int) []sourceVote {
		v := proxyVote("proxycheck.io", false)
		v.risk, v.riskKnown = risk, true
		return []sourceVote{mainVote("HK", "hosting"), v}
	}

	if level, _ := decideCleanliness(withRisk(50)); level != "dirty" {
		t.Fatalf("risk 50 level=%s, want dirty", level)
	}
	if level, _ := decideCleanliness(withRisk(49)); level != "fair" {
		t.Fatalf("risk 49 level=%s, want fair", level)
	}
	if level, _ := decideCleanliness(withRisk(20)); level != "fair" {
		t.Fatalf("risk 20 level=%s, want fair", level)
	}
	if level, _ := decideCleanliness(withRisk(19)); level != "clean" {
		t.Fatalf("risk 19 level=%s, want clean", level)
	}
}

func TestDecideCleanlinessDatacenterMajorityIsFair(t *testing.T) {
	dc := func(source string, isDc bool) sourceVote {
		v := vote(source, "HK")
		v.datacenter, v.dcKnown = isDc, true
		return v
	}
	ident := dc("ident.me", true)
	ident.countryOnly = true

	level, detail := decideCleanliness([]sourceVote{
		mainVote("HK", "hosting"),
		dc("ipquery.io", true),
		dc("ip-api.com", false),
		ident,
	})

	if level != "fair" || !strings.Contains(detail, "机房票 2/3") {
		t.Fatalf("level=%s detail=%s", level, detail)
	}
}

func TestDecideCleanlinessCleanAndFallback(t *testing.T) {
	level, _ := decideCleanliness([]sourceVote{
		mainVote("HK", "residential"),
		proxyVote("ipquery.io", false),
		proxyVote("ip-api.com", false),
	})
	if level != "clean" {
		t.Fatalf("level=%s, want clean", level)
	}

	// Voting sources all down: connection.type coarse judgement.
	for connType, want := range map[string]string{
		"hosting": "dirty", "business": "fair",
		"residential": "clean", "mobile": "clean", "": "unknown",
	} {
		level, detail := decideCleanliness([]sourceVote{
			mainVote("HK", connType),
		})
		if level != want {
			t.Fatalf("connType %q level=%s, want %s (%s)",
				connType, level, want, detail)
		}
	}
}

func TestParseExitGeoResponses(t *testing.T) {
	cases := []struct {
		name  string
		raw   string
		parse func(map[string]any) (sourceVote, bool)
		code  string
	}{
		{"ipwho", `{"ip":"1.2.3.4","success":true,"country":"Hong Kong",` +
			`"country_code":"HK","city":"Hong Kong",` +
			`"connection":{"isp":"Example ISP","type":"hosting"},` +
			`"timezone":{"id":"Asia/Hong_Kong"}}`, parseIpWho, "HK"},
		{"ipquery", `{"ip":"1.2.3.4","location":{"country_code":"JP",` +
			`"country":"Japan","city":"Tokyo","timezone":"Asia/Tokyo"},` +
			`"isp":{"isp":"Example"},"risk":{"is_proxy":true,` +
			`"is_datacenter":true}}`, parseIpQuery, "JP"},
		{"ip-api", `{"status":"success","country":"Singapore",` +
			`"countryCode":"SG","city":"Singapore","isp":"Example",` +
			`"timezone":"Asia/Singapore","query":"1.2.3.4",` +
			`"proxy":false,"hosting":true}`, parseIpApi, "SG"},
		{"ip2location", `{"ip":"1.2.3.4","country_code":"TW",` +
			`"country_name":"Taiwan","city_name":"Taipei",` +
			`"is_proxy":true}`, parseIp2Location, "TW"},
		{"iplocate", `{"ip":"1.2.3.4","country":"United States",` +
			`"country_code":"US","city":"Los Angeles",` +
			`"time_zone":"America/Los_Angeles",` +
			`"company":{"name":"Example"},` +
			`"privacy":{"is_proxy":false,"is_hosting":true}}`,
			parseIpLocate, "US"},
		{"proxycheck", `{"status":"ok","1.2.3.4":{"proxy":"yes",` +
			`"risk":72,"isocode":"KR","country":"South Korea",` +
			`"city":"Seoul","provider":"Example"}}`,
			parseProxyCheck, "KR"},
	}

	for _, tc := range cases {
		var decoded map[string]any
		if err := json.Unmarshal([]byte(tc.raw), &decoded); err != nil {
			t.Fatalf("%s: %v", tc.name, err)
		}
		vote, ok := tc.parse(decoded)
		if !ok || vote.countryCode != tc.code {
			t.Fatalf("%s: ok=%v vote=%+v", tc.name, ok, vote)
		}
	}

	// proxycheck risk + proxy flag feed the dirty rule.
	var decoded map[string]any
	raw := `{"status":"ok","1.2.3.4":{"proxy":"yes","risk":72,` +
		`"isocode":"KR"}}`
	if err := json.Unmarshal([]byte(raw), &decoded); err != nil {
		t.Fatal(err)
	}
	vote, ok := parseProxyCheck(decoded)
	if !ok || !vote.proxyKnown || !vote.proxy ||
		!vote.riskKnown || vote.risk != 72 {
		t.Fatalf("proxycheck vote=%+v ok=%v", vote, ok)
	}
}
