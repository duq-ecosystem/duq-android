package bridge

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestParseAndClaimInvite(t *testing.T) {
	t.Parallel()

	target, err := ParseInvite("duq://pair?origin=https%3A%2F%2Fduq.example.com&token=tok1")
	if err != nil {
		t.Fatalf("ParseInvite() = %v", err)
	}
	if target.Origin != "https://duq.example.com" || target.Token != "tok1" {
		t.Fatalf("ParseInvite() = %+v", target)
	}

	key := strings.Repeat("cd", 32)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || r.URL.Path != "/node-install/tok1/claim" {
			http.NotFound(w, r)
			return
		}
		_, _ = fmt.Fprintf(w, "pixel-9\nduq.example:9090\n%s\npin-abc\nPixel 9\n%s\n11111111-1111-4111-8111-111111111111\n", key, "https://duq.example")
	}))
	defer srv.Close()

	claimed, err := ClaimInvite(srv.URL, "tok1")
	if err != nil {
		t.Fatalf("ClaimInvite() = %v", err)
	}
	if claimed.Name != "pixel-9" || claimed.Key != key || claimed.TLSPin != "pin-abc" {
		t.Fatalf("ClaimInvite() = %+v", claimed)
	}
}

func TestClaimInviteBoundsOversizedBody(t *testing.T) {
	t.Parallel()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(strings.Repeat("x", 128<<10)))
	}))
	defer srv.Close()

	if _, err := ClaimInvite(srv.URL, "tok-huge"); err == nil {
		t.Fatalf("ClaimInvite(oversized) = nil, want parse error")
	}
}

func TestBridgeLoggerWritesInfoAndRedactsSecrets(t *testing.T) {
	t.Parallel()

	var buf bytes.Buffer
	log := newBridgeLogger(&buf)
	log.Info("tunnel status",
		"name", "pixel-9",
		"key", "super-secret-node-key",
		"token", "invite-secret-token",
		"Authorization", "Bearer top-secret",
	)

	out := buf.String()
	if !strings.Contains(out, "pixel-9") || !strings.Contains(out, "tunnel status") {
		t.Fatalf("expected info log output, got %q", out)
	}
	for _, secret := range []string{"super-secret-node-key", "invite-secret-token", "top-secret"} {
		if strings.Contains(out, secret) {
			t.Fatalf("logger leaked secret %q in %q", secret, out)
		}
	}
}

type fakeAudioBridge struct {
	readFn      func(maxBytes int) ([]byte, error)
	stopCapCh   chan struct{}
	stopCapOnce sync.Once
	stopCapCnt  atomic.Int32
}

func newFakeAudioBridge(readFn func(maxBytes int) ([]byte, error)) *fakeAudioBridge {
	return &fakeAudioBridge{
		readFn:    readFn,
		stopCapCh: make(chan struct{}),
	}
}

func (f *fakeAudioBridge) ReadPCM(maxBytes int) ([]byte, error) {
	if f.readFn != nil {
		return f.readFn(maxBytes)
	}
	<-f.stopCapCh
	return nil, errors.New("java.io.EOFException: capture stopped")
}

func (f *fakeAudioBridge) StopCapture() error {
	f.stopCapCnt.Add(1)
	f.stopCapOnce.Do(func() { close(f.stopCapCh) })
	return nil
}

func (f *fakeAudioBridge) WritePCM([]byte) error          { return nil }
func (f *fakeAudioBridge) FlushPlayback() error           { return nil }
func (f *fakeAudioBridge) StopPlayback() error            { return nil }
func (f *fakeAudioBridge) EncodeOpus(b []byte) ([]byte, error) { return b, nil }
func (f *fakeAudioBridge) DecodeOpus(b []byte) ([]byte, error) { return b, nil }

func TestPcmReaderContextCancelUnblocksReadAndCloseIsIdempotent(t *testing.T) {
	t.Parallel()

	fb := newFakeAudioBridge(nil)
	ctx, cancel := context.WithCancel(context.Background())
	rec := bridgeRecorder{bridge: fb}
	r, err := rec.Capture(ctx)
	if err != nil {
		t.Fatalf("Capture() = %v", err)
	}

	readErrCh := make(chan error, 1)
	go func() {
		buf := make([]byte, 640)
		_, rErr := r.Read(buf)
		readErrCh <- rErr
	}()

	time.Sleep(20 * time.Millisecond)
	cancel()

	select {
	case rErr := <-readErrCh:
		if rErr == nil {
			t.Fatalf("Read() after cancel = nil, want error")
		}
	case <-time.After(2 * time.Second):
		t.Fatalf("Read() remained blocked after context cancellation")
	}

	var wg sync.WaitGroup
	for range 4 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if cErr := r.Close(); cErr != nil {
				t.Errorf("Close() = %v", cErr)
			}
		}()
	}
	wg.Wait()

	if got := fb.stopCapCnt.Load(); got != 1 {
		t.Fatalf("StopCapture() call count = %d, want 1", got)
	}
}

func TestPcmReaderMapsJniEofAndZeroReadToIoEOF(t *testing.T) {
	t.Parallel()

	jniBridge := newFakeAudioBridge(func(int) ([]byte, error) {
		return nil, errors.New("java.io.EOFException: capture stopped (-3)")
	})
	r1, err := (bridgeRecorder{bridge: jniBridge}).Capture(context.Background())
	if err != nil {
		t.Fatalf("Capture() = %v", err)
	}
	defer func() { _ = r1.Close() }()

	if _, err := r1.Read(make([]byte, 640)); !errors.Is(err, io.EOF) {
		t.Fatalf("Read(JNI EOFException) = %v, want io.EOF", err)
	}

	zeroBridge := newFakeAudioBridge(func(int) ([]byte, error) {
		return nil, nil
	})
	r2, err := (bridgeRecorder{bridge: zeroBridge}).Capture(context.Background())
	if err != nil {
		t.Fatalf("Capture() = %v", err)
	}
	defer func() { _ = r2.Close() }()

	if _, err := r2.Read(make([]byte, 640)); !errors.Is(err, io.EOF) {
		t.Fatalf("Read(empty, nil) = %v, want io.EOF", err)
	}

	want := bytes.Repeat([]byte{0x34, 0x12}, 320)
	pcmBridge := newFakeAudioBridge(func(maxBytes int) ([]byte, error) {
		if maxBytes != 640 {
			return nil, fmt.Errorf("unexpected maxBytes %d", maxBytes)
		}
		return append([]byte(nil), want...), nil
	})
	r3, err := (bridgeRecorder{bridge: pcmBridge}).Capture(context.Background())
	if err != nil {
		t.Fatalf("Capture() = %v", err)
	}
	defer func() { _ = r3.Close() }()
	got := make([]byte, 640)
	if _, err := io.ReadFull(r3, got); err != nil {
		t.Fatalf("io.ReadFull() = %v", err)
	}
	if !bytes.Equal(got, want) {
		t.Fatalf("ReadFull returned zeroed/mismatched PCM buffer")
	}
}

func testSPKIPin(t *testing.T) string {
	t.Helper()
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("GenerateKey: %v", err)
	}
	spki, err := x509.MarshalPKIXPublicKey(&priv.PublicKey)
	if err != nil {
		t.Fatalf("MarshalPKIXPublicKey: %v", err)
	}
	sum := sha256.Sum256(spki)
	return base64.StdEncoding.EncodeToString(sum[:])
}

func TestStartSessionValidationAndIdempotentStop(t *testing.T) {
	t.Parallel()

	if _, err := StartSession(nil, nil, nil); err == nil {
		t.Fatalf("StartSession(nil) = nil, want error")
	}
	if _, err := StartSession(&NodeConfig{}, nil, nil); err == nil {
		t.Fatalf("StartSession(empty) = nil, want error")
	}
	if _, err := StartSession(&NodeConfig{CoreAddr: "127.0.0.1:9090", TLSPin: "bad"}, nil, nil); err == nil {
		t.Fatalf("StartSession(bad pin) = nil, want error")
	}

	var nilSess *Session
	nilSess.TriggerListen()
	nilSess.StopListen()
	nilSess.AcceptCall()
	nilSess.DeclineCall()
	nilSess.SetMuted(true)
	nilSess.ReportError("ignored")
	if nilSess.ToggleMute() || nilSess.Muted() {
		t.Fatalf("nil session mute methods should return false")
	}
	if err := nilSess.Stop(); err != nil {
		t.Fatalf("nil session Stop() = %v", err)
	}
	if err := nilSess.Await(); err != nil {
		t.Fatalf("nil session Await() = %v", err)
	}

	sess, err := StartSession(&NodeConfig{
		Name:      "pixel-9",
		Title:     "Pixel 9",
		Revision:  "abc1234",
		CoreAddr:  "127.0.0.1:1",
		Key:       strings.Repeat("ab", 32),
		TLSPin:    testSPKIPin(t),
		FilesRoot: t.TempDir(),
	}, newFakeAudioBridge(nil), nil)
	if err != nil {
		t.Fatalf("StartSession(valid) = %v", err)
	}

	if !sess.ToggleMute() || !sess.Muted() {
		t.Fatalf("expected ToggleMute() to enable mute")
	}
	sess.SetMuted(false)
	sess.AcceptCall()
	sess.DeclineCall()
	sess.ReportError("AudioRecord failed (-3)")

	stopDone := make(chan struct{})
	go func() {
		defer close(stopDone)
		_ = sess.Stop()
		_ = sess.Stop()
		_ = sess.Await()
	}()

	select {
	case <-stopDone:
	case <-time.After(3 * time.Second):
		t.Fatalf("repeated Session.Stop() / Await() deadlocked")
	}
}
