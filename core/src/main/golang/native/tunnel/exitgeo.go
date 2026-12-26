package tunnel

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/metacubex/mihomo/component/ca"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/tls"
)

// Exit-IP ("landing region") lookup through one named proxy.
//
// The lookup dials the proxy directly (leaf node when a group name
// is passed), so it never switches the currently selected node and
// never disturbs live connections: every request below is an
// independent dial through the same proxy, exactly like the speed
// test. Seven public IP-intelligence endpoints are queried in
// parallel through the node, each with an 8s budget:
//
//   - ipwho.is      main source: IP, country, city, ISP, timezone,
//     connection.type
//   - ipquery.io    country + risk.is_proxy / is_datacenter
//   - ip-api.com    country + proxy / hosting (plain HTTP: the
//     free tier has no HTTPS)
//   - ip2location.io country + is_proxy
//   - iplocate.io   country + privacy.is_proxy / is_hosting
//   - proxycheck.io country + proxy flag + risk score
//   - ident.me      datacenter vote only (no proxy verdict)
//
// Country is decided by majority vote of the first six; dissenting
// sources are named, and a tie keeps the main source's answer and
// says so. Cleanliness: dirty when proxy votes are a strict
// majority of the five proxy-voting sources and at least 2, or the
// risk score is >= 50; fair when any source flags a proxy, the
// datacenter vote (ident.me included) is a strict majority, or the
// risk score is 20-49; clean otherwise. When no voting source
// answers at all, ipwho.is connection.type is the coarse fallback
// (hosting = dirty, business = fair, residential/mobile = clean).
//
// Error codes: not_found, unsupported (reject-style proxy),
// all_failed (every source failed; errorMessage keeps the first
// raw error). Success has an empty errorCode.

type ExitGeoResult struct {
	Name           string `json:"name"`
	LeafName       string `json:"leafName"`
	IP             string `json:"ip"`
	CountryCode    string `json:"countryCode"`
	Country        string `json:"country"`
	City           string `json:"city"`
	ISP            string `json:"isp"`
	Timezone       string `json:"timezone"`
	ConnectionType string `json:"connectionType"`
	// clean / fair / dirty / unknown
	Cleanliness  string `json:"cleanliness"`
	CleanDetail  string `json:"cleanDetail"`
	VoteDetail   string `json:"voteDetail"`
	SourcesOk    int    `json:"sourcesOk"`
	SourcesTotal int    `json:"sourcesTotal"`
	ErrorCode    string `json:"errorCode"`
	ErrorMessage string `json:"errorMessage"`
	CheckedAt    int64  `json:"checkedAt"`
}

// sourceVote is one endpoint's parsed answer. The *Known flags
// separate "voted no" from "did not say", which the majority math
// depends on.
type sourceVote struct {
	source      string
	isMain      bool
	countryOnly bool // ident.me: datacenter vote only, no country vote

	ip          string
	countryCode string
	country     string
	city        string
	isp         string
	timezone    string
	connType    string

	proxyKnown bool
	proxy      bool
	dcKnown    bool
	datacenter bool
	riskKnown  bool
	risk       int
}

type exitGeoSource struct {
	name        string
	url         string
	isMain      bool
	countryOnly bool
	parse       func(map[string]any) (sourceVote, bool)
}

var exitGeoSources = []exitGeoSource{
	{
		name: "ipwho.is", url: "https://ipwho.is/", isMain: true,
		parse: parseIpWho,
	},
	{
		name: "ipquery.io", url: "https://api.ipquery.io/?format=json",
		parse: parseIpQuery,
	},
	{
		name: "ip-api.com",
		url: "http://ip-api.com/json/?fields=status,message,country," +
			"countryCode,city,isp,timezone,query,proxy,hosting",
		parse: parseIpApi,
	},
	{
		name: "ip2location.io", url: "https://api.ip2location.io/?format=json",
		parse: parseIp2Location,
	},
	{
		name: "iplocate.io", url: "https://www.iplocate.io/api/lookup/",
		parse: parseIpLocate,
	},
	{
		name: "proxycheck.io", url: "https://proxycheck.io/v2/?vpn=1&risk=1",
		parse: parseProxyCheck,
	},
	{
		name: "ident.me", url: "https://ident.me/json", countryOnly: true,
		parse: parseIdentMe,
	},
}

const exitGeoTimeout = 8 * time.Second

// QueryExitGeo runs the lookup synchronously (parallel sources,
// 8s each) and returns the merged result. Callers run it off the
// UI thread; it never touches selector state.
func QueryExitGeo(name string) ExitGeoResult {
	result := ExitGeoResult{
		Name:         name,
		Cleanliness:  "unknown",
		SourcesTotal: 6,
		CheckedAt:    time.Now().UnixMilli(),
	}

	proxy := findProxyByName(name)
	if proxy == nil {
		result.ErrorCode = "not_found"
		result.ErrorMessage = "proxy not found: " + name
		return result
	}

	proxy = leafProxy(proxy)
	result.LeafName = proxy.Name()

	if proxy.Type() == C.Reject || proxy.Type() == C.RejectDrop {
		result.ErrorCode = "unsupported"
		result.ErrorMessage = "proxy cannot dial out: " + name
		return result
	}

	votes := make([]*sourceVote, len(exitGeoSources))
	errs := make([]error, len(exitGeoSources))

	var wg sync.WaitGroup
	for i, source := range exitGeoSources {
		wg.Add(1)
		go func(i int, source exitGeoSource) {
			defer wg.Done()

			ctx, cancel := context.WithTimeout(
				context.Background(), exitGeoTimeout)
			defer cancel()

			body, err := fetchThroughProxy(ctx, proxy, source.url)
			if err != nil {
				errs[i] = err
				return
			}

			var decoded map[string]any
			if err := json.Unmarshal(body, &decoded); err != nil {
				errs[i] = err
				return
			}

			vote, ok := source.parse(decoded)
			if !ok {
				errs[i] = fmt.Errorf("%s: unusable response", source.name)
				return
			}

			vote.source = source.name
			vote.isMain = source.isMain
			vote.countryOnly = source.countryOnly
			votes[i] = &vote
		}(i, source)
	}
	wg.Wait()

	var okVotes []sourceVote
	for i, vote := range votes {
		if vote != nil {
			okVotes = append(okVotes, *vote)
			if !vote.countryOnly {
				result.SourcesOk++
			}
		} else if errs[i] != nil {
			log.Warnln("Exit geo %s via %s failed: %s",
				exitGeoSources[i].name, result.LeafName, errs[i])
		}
	}

	if result.SourcesOk == 0 {
		result.ErrorCode = "all_failed"
		for i, err := range errs {
			if err != nil && !exitGeoSources[i].countryOnly {
				result.ErrorMessage = exitGeoSources[i].name + ": " + err.Error()
				break
			}
		}
		if result.ErrorMessage == "" {
			result.ErrorMessage = "all exit-geo sources failed"
		}
		return result
	}

	mergeExitGeo(&result, okVotes)
	return result
}

// mergeExitGeo fills display fields from the votes: country by
// majority, the rest from the main source (or the first source
// voting for the winning country, so city/ISP match the flag).
func mergeExitGeo(result *ExitGeoResult, votes []sourceVote) {
	winner, voteDetail := decideCountry(votes)
	result.CountryCode = winner
	result.VoteDetail = voteDetail
	result.Cleanliness, result.CleanDetail = decideCleanliness(votes)

	var main *sourceVote
	var display *sourceVote
	for i := range votes {
		if votes[i].isMain {
			main = &votes[i]
		}
		if display == nil && !votes[i].countryOnly &&
			votes[i].countryCode == winner && winner != "" {
			display = &votes[i]
		}
	}
	if display == nil {
		display = main
	}
	if display == nil {
		for i := range votes {
			if !votes[i].countryOnly {
				display = &votes[i]
				break
			}
		}
	}

	pick := func(get func(*sourceVote) string) string {
		if display != nil {
			if value := get(display); value != "" {
				return value
			}
		}
		if main != nil {
			if value := get(main); value != "" {
				return value
			}
		}
		for i := range votes {
			if value := get(&votes[i]); value != "" {
				return value
			}
		}
		return ""
	}

	result.IP = pick(func(v *sourceVote) string { return v.ip })
	result.Country = pick(func(v *sourceVote) string {
		if v.countryCode == winner {
			return v.country
		}
		return ""
	})
	if result.Country == "" {
		result.Country = pick(func(v *sourceVote) string { return v.country })
	}
	result.City = pick(func(v *sourceVote) string { return v.city })
	result.ISP = pick(func(v *sourceVote) string { return v.isp })
	result.Timezone = pick(func(v *sourceVote) string { return v.timezone })
	if main != nil {
		result.ConnectionType = main.connType
	}
}

// decideCountry majority-votes the country code among the six
// country sources. A tie at the top keeps the main source's code
// when it is one of the tied codes, and the detail says so;
// dissenting sources are named either way.
func decideCountry(votes []sourceVote) (string, string) {
	counts := map[string]int{}
	total := 0
	mainCode := ""

	for _, vote := range votes {
		if vote.countryOnly || vote.countryCode == "" {
			continue
		}
		counts[vote.countryCode]++
		total++
		if vote.isMain {
			mainCode = vote.countryCode
		}
	}

	if total == 0 {
		return "", "没有一家返回国家"
	}

	best := 0
	for _, count := range counts {
		if count > best {
			best = count
		}
	}

	var tied []string
	for code, count := range counts {
		if count == best {
			tied = append(tied, code)
		}
	}
	sort.Strings(tied)

	winner := tied[0]
	tieNote := ""
	if len(tied) > 1 {
		if mainCode != "" && counts[mainCode] == best {
			winner = mainCode
			tieNote = "，平票保留主查 ipwho.is"
		} else {
			// Main source missing or outvoted into a tie it is
			// not part of: earliest source order breaks it.
			for _, vote := range votes {
				if !vote.countryOnly && counts[vote.countryCode] == best {
					winner = vote.countryCode
					break
				}
			}
			tieNote = "，平票按来源顺序取"
		}
	}

	var dissent []string
	for _, vote := range votes {
		if vote.countryOnly || vote.countryCode == "" ||
			vote.countryCode == winner {
			continue
		}
		dissent = append(dissent,
			fmt.Sprintf("%s 报 %s", vote.source, vote.countryCode))
	}

	detail := fmt.Sprintf("%d 家投票，%d 家报 %s%s",
		total, best, winner, tieNote)
	if len(dissent) > 0 {
		detail += "；异议：" + strings.Join(dissent, "、")
	}

	return winner, detail
}

// decideCleanliness applies the proxy/datacenter/risk rules
// described at the top of the file and returns the level plus a
// plain-language basis the UI shows under it.
func decideCleanliness(votes []sourceVote) (string, string) {
	proxyVoters, proxyYes := 0, 0
	dcVoters, dcYes := 0, 0
	risk, riskKnown := 0, false
	connType := ""

	for _, vote := range votes {
		if vote.proxyKnown {
			proxyVoters++
			if vote.proxy {
				proxyYes++
			}
		}
		if vote.dcKnown {
			dcVoters++
			if vote.datacenter {
				dcYes++
			}
		}
		if vote.riskKnown && (!riskKnown || vote.risk > risk) {
			risk, riskKnown = vote.risk, true
		}
		if vote.isMain {
			connType = vote.connType
		}
	}

	var basis []string
	if proxyVoters > 0 {
		basis = append(basis,
			fmt.Sprintf("%d 家里 %d 家标记代理", proxyVoters, proxyYes))
	}
	if dcVoters > 0 {
		basis = append(basis,
			fmt.Sprintf("机房票 %d/%d", dcYes, dcVoters))
	}
	if riskKnown {
		basis = append(basis, fmt.Sprintf("风险分 %d", risk))
	}
	detail := strings.Join(basis, "，")

	proxyMajority := proxyYes >= 2 && proxyYes*2 > proxyVoters
	dcMajority := dcVoters > 0 && dcYes*2 > dcVoters

	switch {
	case proxyMajority || (riskKnown && risk >= 50):
		return "dirty", detail
	case proxyYes > 0 || dcMajority || (riskKnown && risk >= 20):
		return "fair", detail
	case proxyVoters > 0 || dcVoters > 0 || riskKnown:
		return "clean", detail
	}

	// No voting source answered: coarse judgement from the main
	// source's connection type alone.
	switch strings.ToLower(connType) {
	case "hosting":
		return "dirty", "投票源都没返回，按主查连接类型 hosting 粗判"
	case "business":
		return "fair", "投票源都没返回，按主查连接类型 business 粗判"
	case "residential", "mobile":
		return "clean", "投票源都没返回，按主查连接类型 " + connType + " 粗判"
	case "":
		return "unknown", "投票源都没返回，主查也没给连接类型"
	default:
		return "fair", "投票源都没返回，按主查连接类型 " + connType + " 粗判"
	}
}

// fetchThroughProxy GETs rawURL through the proxy (independent
// dial, redirects followed through the same proxy) and returns
// the body, capped at 64 KiB. Same dial/TLS approach as the speed
// test: embedded CA bundle, HTTP/1.1.
func fetchThroughProxy(
	ctx context.Context, proxy C.Proxy, rawURL string,
) ([]byte, error) {
	current := rawURL

	for hop := 0; hop <= 3; hop++ {
		u, err := url.Parse(current)
		if err != nil || u.Hostname() == "" ||
			(u.Scheme != "http" && u.Scheme != "https") {
			return nil, fmt.Errorf("invalid url: %s", current)
		}

		port := u.Port()
		if port == "" {
			if u.Scheme == "https" {
				port = "443"
			} else {
				port = "80"
			}
		}

		var metadata C.Metadata
		if err := metadata.SetRemoteAddress(
			net.JoinHostPort(u.Hostname(), port)); err != nil {
			return nil, err
		}

		conn, err := proxy.DialContext(ctx, &metadata)
		if err != nil {
			return nil, err
		}

		body, redirect, err := exitGeoRequest(ctx, conn, u)
		_ = conn.Close()
		if err != nil {
			return nil, err
		}
		if redirect == "" {
			return body, nil
		}

		next, err := u.Parse(redirect)
		if err != nil {
			return nil, err
		}
		current = next.String()
	}

	return nil, fmt.Errorf("too many redirects")
}

func exitGeoRequest(
	ctx context.Context, conn net.Conn, u *url.URL,
) ([]byte, string, error) {
	stopWatcher := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stopWatcher()

	var stream net.Conn = conn
	if u.Scheme == "https" {
		tlsConfig, err := ca.GetTLSConfig(ca.Option{})
		if err != nil {
			return nil, "", err
		}
		tlsConfig.ServerName = u.Hostname()
		tlsConfig.NextProtos = []string{"http/1.1"}
		tlsConfig.MinVersion = tls.VersionTLS12

		tlsConn := tls.Client(conn, tlsConfig)
		if err := tlsConn.HandshakeContext(ctx); err != nil {
			return nil, "", err
		}
		stream = tlsConn
	}

	deadline, _ := ctx.Deadline()
	_ = stream.SetDeadline(deadline)

	path := u.RequestURI()
	if path == "" {
		path = "/"
	}

	request := fmt.Sprintf(
		"GET %s HTTP/1.1\r\nHost: %s\r\n"+
			"User-Agent: ClashMetaForAndroid exit geo\r\n"+
			"Accept: application/json\r\n"+
			"Accept-Encoding: identity\r\n"+
			"Connection: close\r\n\r\n",
		path, u.Host,
	)
	if _, err := io.WriteString(stream, request); err != nil {
		return nil, "", err
	}

	response, err := http.ReadResponse(
		bufio.NewReaderSize(stream, 32*1024), nil)
	if err != nil {
		return nil, "", err
	}
	defer func() { _ = response.Body.Close() }()

	if response.StatusCode >= 300 && response.StatusCode < 400 {
		if location := response.Header.Get("Location"); location != "" {
			return nil, location, nil
		}
	}
	if response.StatusCode != http.StatusOK {
		return nil, "", fmt.Errorf("http %s", response.Status)
	}

	body, err := io.ReadAll(io.LimitReader(response.Body, 64*1024))
	if err != nil {
		return nil, "", err
	}

	return body, "", nil
}

// ---- Response parsers (field names per each public API) ----

func geoString(m map[string]any, keys ...string) string {
	for _, key := range keys {
		if value, ok := m[key].(string); ok && value != "" {
			return value
		}
	}
	return ""
}

func geoObject(m map[string]any, key string) map[string]any {
	if value, ok := m[key].(map[string]any); ok {
		return value
	}
	return nil
}

func geoBool(m map[string]any, key string) (bool, bool) {
	if m == nil {
		return false, false
	}
	switch value := m[key].(type) {
	case bool:
		return value, true
	case string:
		switch strings.ToLower(value) {
		case "yes", "true", "1":
			return true, true
		case "no", "false", "0":
			return false, true
		}
	case float64:
		return value != 0, true
	}
	return false, false
}

func geoCode(code string) string {
	code = strings.ToUpper(strings.TrimSpace(code))
	if len(code) != 2 {
		return ""
	}
	return code
}

func parseIpWho(m map[string]any) (sourceVote, bool) {
	if success, ok := m["success"].(bool); ok && !success {
		return sourceVote{}, false
	}

	connection := geoObject(m, "connection")
	timezone := geoObject(m, "timezone")

	vote := sourceVote{
		ip:          geoString(m, "ip"),
		countryCode: geoCode(geoString(m, "country_code")),
		country:     geoString(m, "country"),
		city:        geoString(m, "city"),
		isp:         geoString(connection, "isp", "org"),
		timezone:    geoString(timezone, "id"),
		connType:    geoString(connection, "type"),
	}

	return vote, vote.ip != "" || vote.countryCode != ""
}

func parseIpQuery(m map[string]any) (sourceVote, bool) {
	location := geoObject(m, "location")
	isp := geoObject(m, "isp")
	risk := geoObject(m, "risk")

	vote := sourceVote{
		ip:          geoString(m, "ip"),
		countryCode: geoCode(geoString(location, "country_code")),
		country:     geoString(location, "country"),
		city:        geoString(location, "city"),
		isp:         geoString(isp, "isp", "org"),
		timezone:    geoString(location, "timezone"),
	}
	vote.proxy, vote.proxyKnown = geoBool(risk, "is_proxy")
	if !vote.proxyKnown {
		// A VPN exit is still not a clean residential exit.
		vote.proxy, vote.proxyKnown = geoBool(risk, "is_vpn")
	}
	vote.datacenter, vote.dcKnown = geoBool(risk, "is_datacenter")

	return vote, vote.ip != "" || vote.countryCode != ""
}

func parseIpApi(m map[string]any) (sourceVote, bool) {
	if status := geoString(m, "status"); status != "" && status != "success" {
		return sourceVote{}, false
	}

	vote := sourceVote{
		ip:          geoString(m, "query"),
		countryCode: geoCode(geoString(m, "countryCode")),
		country:     geoString(m, "country"),
		city:        geoString(m, "city"),
		isp:         geoString(m, "isp"),
		timezone:    geoString(m, "timezone"),
	}
	vote.proxy, vote.proxyKnown = geoBool(m, "proxy")
	vote.datacenter, vote.dcKnown = geoBool(m, "hosting")

	return vote, vote.ip != "" || vote.countryCode != ""
}

func parseIp2Location(m map[string]any) (sourceVote, bool) {
	vote := sourceVote{
		ip:          geoString(m, "ip"),
		countryCode: geoCode(geoString(m, "country_code")),
		country:     geoString(m, "country_name"),
		city:        geoString(m, "city_name"),
		isp:         geoString(m, "isp"),
	}
	vote.proxy, vote.proxyKnown = geoBool(m, "is_proxy")

	return vote, vote.ip != "" || vote.countryCode != ""
}

func parseIpLocate(m map[string]any) (sourceVote, bool) {
	privacy := geoObject(m, "privacy")
	company := geoObject(m, "company")

	vote := sourceVote{
		ip:          geoString(m, "ip"),
		countryCode: geoCode(geoString(m, "country_code")),
		country:     geoString(m, "country"),
		city:        geoString(m, "city"),
		isp:         geoString(company, "name"),
		timezone:    geoString(m, "time_zone"),
	}
	vote.proxy, vote.proxyKnown = geoBool(privacy, "is_proxy")
	if !vote.proxyKnown {
		vote.proxy, vote.proxyKnown = geoBool(privacy, "is_vpn")
	}
	vote.datacenter, vote.dcKnown = geoBool(privacy, "is_hosting")

	return vote, vote.ip != "" || vote.countryCode != ""
}

func parseProxyCheck(m map[string]any) (sourceVote, bool) {
	if status := geoString(m, "status"); status != "" && status != "ok" {
		return sourceVote{}, false
	}

	// Shape: {"status":"ok","query time":...,"<ip>":{...}} -- the
	// per-IP object is the one value that is itself an object.
	var entry map[string]any
	ip := ""
	for key, value := range m {
		if object, ok := value.(map[string]any); ok {
			entry, ip = object, key
			break
		}
	}
	if entry == nil {
		return sourceVote{}, false
	}

	vote := sourceVote{
		ip:          ip,
		countryCode: geoCode(geoString(entry, "isocode", "country_code")),
		country:     geoString(entry, "country"),
		city:        geoString(entry, "city"),
		isp:         geoString(entry, "provider", "organisation"),
	}
	vote.proxy, vote.proxyKnown = geoBool(entry, "proxy")
	if risk, ok := entry["risk"].(float64); ok {
		vote.risk, vote.riskKnown = int(risk), true
	}

	return vote, vote.countryCode != "" || vote.proxyKnown
}

func parseIdentMe(m map[string]any) (sourceVote, bool) {
	// ident.me/json: address + country fields; some deployments
	// also carry a datacenter/hosting flag. Only the datacenter
	// vote is used, so an answer without the flag still counts as
	// reachable but casts no vote.
	vote := sourceVote{
		ip:          geoString(m, "address", "ip"),
		countryCode: geoCode(geoString(m, "country_code", "countryCode")),
		country:     geoString(m, "country"),
		city:        geoString(m, "city"),
	}
	for _, key := range []string{"datacenter", "is_datacenter", "hosting", "is_hosting"} {
		if value, known := geoBool(m, key); known {
			vote.datacenter, vote.dcKnown = value, true
			break
		}
	}

	return vote, vote.ip != ""
}
