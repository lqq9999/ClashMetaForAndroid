package tunnel

import (
	"context"
	"errors"
	"math"
	"testing"
)

func almostEqual(a, b float64) bool {
	return math.Abs(a-b) < 0.01
}

func TestSpeedWindowSteady(t *testing.T) {
	tracker := newSpeedWindowTracker()

	var current, peak float64
	for i := 1; i <= 8; i++ {
		current, peak = tracker.add(float64(i)*0.25, int64(i)*2_500_000)
	}

	if !almostEqual(current, 10) || !almostEqual(peak, 10) {
		t.Fatalf("steady 10MB/s: current=%v peak=%v", current, peak)
	}
}

func TestSpeedWindowPeakIsBestSecond(t *testing.T) {
	tracker := newSpeedWindowTracker()

	// 2MB in the first second, 10MB in the second, 4MB in the third.
	tracker.add(0.5, 1_000_000)
	tracker.add(1, 2_000_000)
	tracker.add(1.5, 7_000_000)
	_, peak := tracker.add(2, 12_000_000)
	current, peak := tracker.add(3, 16_000_000)

	if !almostEqual(peak, 10) {
		t.Fatalf("peak should be the best 1s window 10MB/s, got %v", peak)
	}
	if !almostEqual(current, 4) {
		t.Fatalf("current should be the last 1s window 4MB/s, got %v", current)
	}
	if got := tracker.finish(3, 16_000_000); !almostEqual(got, 10) {
		t.Fatalf("finish should keep peak 10MB/s, got %v", got)
	}
}

func TestSpeedWindowSubSecondFinish(t *testing.T) {
	tracker := newSpeedWindowTracker()

	tracker.add(0.25, 12_500_000)
	_, peak := tracker.add(0.5, 25_000_000)

	if peak != 0 {
		t.Fatalf("no full window yet, peak should be 0, got %v", peak)
	}
	if got := tracker.finish(0.5, 25_000_000); !almostEqual(got, 50) {
		t.Fatalf("sub-second finish should average 50MB/s, got %v", got)
	}
}

func TestClassifySpeedTestError(t *testing.T) {
	ctx := context.Background()
	cancelled, cancel := context.WithCancel(context.Background())
	cancel()

	cases := []struct {
		ctx   context.Context
		phase string
		err   error
		want  string
	}{
		{cancelled, "download", errors.New("connection reset by peer"), "cancelled"},
		{ctx, "dial", errors.New("dial tcp: lookup x: no such host"), "dns"},
		{ctx, "tls", errors.New("tls: first record does not look like a TLS handshake"), "tls"},
		{ctx, "download", errors.New("x509: certificate signed by unknown authority"), "tls"},
		{ctx, "dial", errors.New("dial tcp 1.2.3.4:443: i/o timeout"), "timeout"},
		{ctx, "dial", errors.New("dial tcp 1.2.3.4:443: connect: connection refused"), "refused"},
		{ctx, "download", errors.New("read: connection reset by peer"), "reset"},
		{ctx, "dial", errors.New("proxy handshake failed"), "dial"},
		{ctx, "download", errors.New("something odd"), "unknown"},
	}

	for _, c := range cases {
		if got := classifySpeedTestError(c.ctx, c.phase, c.err); got != c.want {
			t.Errorf("classify(%s, %q) = %s, want %s", c.phase, c.err, got, c.want)
		}
	}
}
