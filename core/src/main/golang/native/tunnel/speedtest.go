package tunnel

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/metacubex/mihomo/component/ca"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/tls"
)

// Real download speed test: download a large file through one
// named proxy and report the peak 1-second window rate in MB/s
// (decimal megabytes). One test runs at a time; the UI starts it,
// polls QuerySpeedTest for progress and may CancelSpeedTest at
// any point. Cancelling closes the live connection, so even a
// download that is hanging mid-stream stops immediately.
//
// Error codes are stable strings the UI maps to plain language;
// ErrorMessage keeps the raw error for detail display:
//   cancelled   user stopped the test (not a failure)
//   not_found   no proxy with that name in the current profile
//   unsupported built-in reject style proxy, cannot download
//   invalid_url speed test URL is not http/https
//   dns         name resolution failed
//   refused     connection refused
//   timeout     connect/TLS/headers or a stalled download timed out
//   tls         TLS handshake or certificate failure
//   http        server answered a non-200 status (see HttpStatus)
//   reset       connection reset / closed mid-download
//   empty       download finished without any data
//   dial        other connect failure
//   unknown     anything else

type SpeedTestState struct {
	Running      bool    `json:"running"`
	Done         bool    `json:"done"`
	Name         string  `json:"name"`
	URL          string  `json:"url"`
	CurrentMBps  float64 `json:"currentMBps"`
	PeakMBps     float64 `json:"peakMBps"`
	Bytes        int64   `json:"bytes"`
	ElapsedMs    int64   `json:"elapsedMs"`
	ErrorCode    string  `json:"errorCode"`
	ErrorMessage string  `json:"errorMessage"`
	HttpStatus   int     `json:"httpStatus"`
}

var speedTestSession struct {
	mu        sync.Mutex
	state     SpeedTestState
	cancel    context.CancelFunc
	startedAt time.Time
}

// StartSpeedTest begins downloading rawURL through the proxy with
// the given name (provider proxies included; a group name resolves
// to its current leaf, but callers should pass the leaf name so
// the result is stored against the real node). durationSec is the
// download window; connecting/TLS/headers get their own budget so
// a slow handshake does not eat the measured window. Returns
// false when another test is already running.
func StartSpeedTest(name string, rawURL string, durationSec int) bool {
	if durationSec <= 0 {
		durationSec = 8
	}
	if durationSec > 60 {
		durationSec = 60
	}

	speedTestSession.mu.Lock()
	if speedTestSession.state.Running {
		speedTestSession.mu.Unlock()
		return false
	}

	ctx, cancel := context.WithCancel(context.Background())
	speedTestSession.cancel = cancel
	speedTestSession.startedAt = time.Now()
	speedTestSession.state = SpeedTestState{
		Running: true,
		Name:    name,
		URL:     rawURL,
	}
	speedTestSession.mu.Unlock()

	go runSpeedTest(ctx, name, rawURL, time.Duration(durationSec)*time.Second)

	return true
}

// QuerySpeedTest returns a snapshot of the current or last test.
// The finished state stays available until the next test starts,
// so a poller can never miss the final result.
func QuerySpeedTest() SpeedTestState {
	speedTestSession.mu.Lock()
	defer speedTestSession.mu.Unlock()

	state := speedTestSession.state
	if state.Running {
		state.ElapsedMs = time.Since(speedTestSession.startedAt).Milliseconds()
	}

	return state
}

// CancelSpeedTest stops the running test, if any. The download
// connection is closed from the context watcher, so this takes
// effect immediately even when no data is flowing.
func CancelSpeedTest() bool {
	speedTestSession.mu.Lock()
	cancel := speedTestSession.cancel
	running := speedTestSession.state.Running
	speedTestSession.mu.Unlock()

	if !running || cancel == nil {
		return false
	}

	cancel()

	return true
}

func updateSpeedTest(mutator func(*SpeedTestState)) {
	speedTestSession.mu.Lock()
	mutator(&speedTestSession.state)
	speedTestSession.mu.Unlock()
}

func finishSpeedTest(code string, message string, httpStatus int) {
	updateSpeedTest(func(state *SpeedTestState) {
		state.Running = false
		state.Done = true
		state.ErrorCode = code
		state.ErrorMessage = message
		if httpStatus != 0 {
			state.HttpStatus = httpStatus
		}
		state.ElapsedMs = time.Since(speedTestSession.startedAt).Milliseconds()
		if code != "" {
			// A failed or cancelled test reports no speed; the
			// caller keeps any previous stored result.
			state.CurrentMBps = 0
			state.PeakMBps = 0
		}
	})
}

// findProxyByName looks a proxy up by its display name, including
// proxy-provider members, which are not in tunnel.Proxies().
func findProxyByName(name string) C.Proxy {
	if p := tunnel.Proxies()[name]; p != nil {
		return p
	}

	for _, provider := range tunnel.Providers() {
		for _, p := range provider.Proxies() {
			if p.Name() == name {
				return p
			}
		}
	}

	return nil
}

func runSpeedTest(ctx context.Context, name string, rawURL string, window time.Duration) {
	proxy := findProxyByName(name)
	if proxy == nil {
		finishSpeedTest("not_found", "proxy not found: "+name, 0)
		return
	}

	proxy = leafProxy(proxy)
	if proxy.Type() == C.Reject || proxy.Type() == C.RejectDrop {
		finishSpeedTest("unsupported", "proxy cannot download: "+name, 0)
		return
	}

	currentURL := rawURL
	for hop := 0; hop <= 5; hop++ {
		next, done := speedTestHop(ctx, proxy, currentURL, window)
		if done {
			return
		}
		currentURL = next
	}

	finishSpeedTest("http", "too many redirects", 0)
}

// speedTestHop performs one request. It returns done=true when the
// test finished (success or failure recorded), or the redirect
// target to follow through the same proxy.
func speedTestHop(ctx context.Context, proxy C.Proxy, rawURL string, window time.Duration) (string, bool) {
	u, err := url.Parse(rawURL)
	if err != nil || u.Hostname() == "" || (u.Scheme != "http" && u.Scheme != "https") {
		finishSpeedTest("invalid_url", "invalid speed test url: "+rawURL, 0)
		return "", true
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
	if err := metadata.SetRemoteAddress(net.JoinHostPort(u.Hostname(), port)); err != nil {
		finishSpeedTest("invalid_url", err.Error(), 0)
		return "", true
	}

	// Connect, TLS and response headers share a setup budget that
	// is separate from the measured download window.
	setupCtx, setupCancel := context.WithTimeout(ctx, 15*time.Second)
	defer setupCancel()

	conn, err := proxy.DialContext(setupCtx, &metadata)
	if err != nil {
		finishSpeedTest(classifySpeedTestError(ctx, "dial", err), err.Error(), 0)
		return "", true
	}

	// Closing the connection is what makes cancellation immediate
	// even when the download is hanging with no data flowing.
	stopWatcher := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stopWatcher()
	defer func() { _ = conn.Close() }()

	var stream net.Conn = conn
	if u.Scheme == "https" {
		// Same CA pool as the kernel URLTest: the embedded bundle
		// is what makes certificate verification work on Android,
		// where Go cannot rely on a system root store.
		tlsConfig, err := ca.GetTLSConfig(ca.Option{})
		if err != nil {
			finishSpeedTest("tls", err.Error(), 0)
			return "", true
		}

		tlsConfig.ServerName = u.Hostname()
		tlsConfig.NextProtos = []string{"http/1.1"}
		tlsConfig.MinVersion = tls.VersionTLS12

		tlsConn := tls.Client(conn, tlsConfig)

		if err := tlsConn.HandshakeContext(setupCtx); err != nil {
			finishSpeedTest(classifySpeedTestError(ctx, "tls", err), err.Error(), 0)
			return "", true
		}

		stream = tlsConn
	}

	path := u.RequestURI()
	if path == "" {
		path = "/"
	}

	request := fmt.Sprintf(
		"GET %s HTTP/1.1\r\nHost: %s\r\nUser-Agent: ClashMetaForAndroid speed test\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n",
		path, u.Host,
	)

	_ = stream.SetWriteDeadline(time.Now().Add(15 * time.Second))
	if _, err := io.WriteString(stream, request); err != nil {
		finishSpeedTest(classifySpeedTestError(ctx, "http", err), err.Error(), 0)
		return "", true
	}
	_ = stream.SetWriteDeadline(time.Time{})

	_ = stream.SetReadDeadline(time.Now().Add(15 * time.Second))
	response, err := http.ReadResponse(bufio.NewReaderSize(stream, 64*1024), nil)
	if err != nil {
		finishSpeedTest(classifySpeedTestError(ctx, "http", err), err.Error(), 0)
		return "", true
	}
	defer func() { _ = response.Body.Close() }()

	if response.StatusCode >= 300 && response.StatusCode < 400 {
		if location := response.Header.Get("Location"); location != "" {
			if target, err := u.Parse(location); err == nil {
				return target.String(), false
			}
		}
	}

	if response.StatusCode != http.StatusOK {
		finishSpeedTest("http", response.Status, response.StatusCode)
		return "", true
	}

	updateSpeedTest(func(state *SpeedTestState) {
		state.HttpStatus = response.StatusCode
	})

	downloadSpeedTestBody(ctx, stream, response.Body, window)

	return "", true
}

func downloadSpeedTestBody(ctx context.Context, stream net.Conn, body io.Reader, window time.Duration) {
	start := time.Now()
	deadline := start.Add(window)
	_ = stream.SetReadDeadline(deadline)

	tracker := newSpeedWindowTracker()
	buffer := make([]byte, 64*1024)
	var total int64

	for {
		n, err := body.Read(buffer)
		if n > 0 {
			total += int64(n)
			current, peak := tracker.add(time.Since(start).Seconds(), total)

			updateSpeedTest(func(state *SpeedTestState) {
				state.Bytes = total
				state.CurrentMBps = current
				state.PeakMBps = peak
			})
		}

		if err == nil {
			if time.Now().After(deadline) {
				break
			}
			continue
		}

		if errors.Is(err, io.EOF) {
			break
		}

		// The read deadline firing at the end of the window is the
		// normal way a full-window test ends.
		if !time.Now().Before(deadline) && ctx.Err() == nil {
			break
		}

		if ctx.Err() != nil {
			finishSpeedTest("cancelled", "cancelled", 0)
			return
		}

		// A connection that drops after a full measured window
		// still produced a trustworthy peak; only fail when the
		// download died before any full window was measured.
		if tracker.hasFullWindow() && total > 0 {
			log.Warnln("Speed test download ended early after %d bytes: %s", total, err.Error())
			break
		}

		finishSpeedTest(classifySpeedTestError(ctx, "download", err), err.Error(), 0)
		return
	}

	if total == 0 {
		finishSpeedTest("empty", "download finished without data", 0)
		return
	}

	peak := tracker.finish(time.Since(start).Seconds(), total)
	updateSpeedTest(func(state *SpeedTestState) {
		state.Bytes = total
		state.PeakMBps = peak
		state.CurrentMBps = peak
	})
	finishSpeedTest("", "", 0)
}

// classifySpeedTestError maps a raw error to a stable code the UI
// can show in plain language. phase is dial, tls, http or download.
func classifySpeedTestError(ctx context.Context, phase string, err error) string {
	if ctx.Err() != nil {
		return "cancelled"
	}

	message := strings.ToLower(err.Error())

	var dnsError *net.DNSError
	if errors.As(err, &dnsError) || strings.Contains(message, "no such host") ||
		strings.Contains(message, "name resolution") {
		return "dns"
	}

	if phase == "tls" || strings.Contains(message, "tls") ||
		strings.Contains(message, "x509") || strings.Contains(message, "certificate") {
		return "tls"
	}

	var netError net.Error
	if (errors.As(err, &netError) && netError.Timeout()) ||
		errors.Is(err, context.DeadlineExceeded) ||
		strings.Contains(message, "i/o timeout") ||
		strings.Contains(message, "deadline exceeded") ||
		strings.Contains(message, "timed out") {
		return "timeout"
	}

	if strings.Contains(message, "connection refused") {
		return "refused"
	}

	if strings.Contains(message, "connection reset") ||
		strings.Contains(message, "broken pipe") ||
		strings.Contains(message, "unexpected eof") ||
		errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) {
		return "reset"
	}

	if phase == "dial" {
		return "dial"
	}

	return "unknown"
}

// speedWindowTracker computes the current and peak download rate
// over a sliding 1-second window from cumulative byte samples.
// Times are seconds since the download started.
type speedWindowTracker struct {
	samples []speedSample
	peak    float64
}

type speedSample struct {
	at    float64
	bytes int64
}

func newSpeedWindowTracker() *speedWindowTracker {
	return &speedWindowTracker{samples: []speedSample{{at: 0, bytes: 0}}}
}

// add records a cumulative sample and returns the current window
// rate and the peak full-window rate so far, both in MB/s. The
// peak only counts full 1-second windows so an initial buffered
// burst cannot inflate it; finish handles sub-second downloads.
func (t *speedWindowTracker) add(at float64, total int64) (float64, float64) {
	t.samples = append(t.samples, speedSample{at: at, bytes: total})

	// Keep one sample before the window start for interpolation.
	for len(t.samples) > 2 && t.samples[1].at <= at-1 {
		t.samples = t.samples[1:]
	}

	windowStart := at - 1
	if windowStart < 0 {
		windowStart = 0
	}

	span := at - windowStart
	if span <= 0 {
		return 0, t.peak
	}

	rate := float64(total-t.bytesAt(windowStart)) / span / 1e6
	if at >= 1 && rate > t.peak {
		t.peak = rate
	}

	return rate, t.peak
}

func (t *speedWindowTracker) bytesAt(at float64) int64 {
	previous := t.samples[0]
	for _, sample := range t.samples[1:] {
		if sample.at >= at {
			if sample.at == previous.at {
				return sample.bytes
			}

			ratio := (at - previous.at) / (sample.at - previous.at)

			return previous.bytes + int64(float64(sample.bytes-previous.bytes)*ratio)
		}
		previous = sample
	}

	return previous.bytes
}

func (t *speedWindowTracker) hasFullWindow() bool {
	return t.peak > 0
}

// finish returns the final peak. A download that completed inside
// one second never filled a window, so its overall average is the
// peak; a longer download keeps the best full window.
func (t *speedWindowTracker) finish(elapsed float64, total int64) float64 {
	if t.peak > 0 {
		return t.peak
	}

	if elapsed <= 0 {
		return 0
	}

	return float64(total) / elapsed / 1e6
}
