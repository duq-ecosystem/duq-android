package bridge

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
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

func TestStartSessionValidation(t *testing.T) {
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
	nilSess.SetMuted(true)
	if nilSess.ToggleMute() || nilSess.Muted() {
		t.Fatalf("nil session mute methods should return false")
	}
	if err := nilSess.Stop(); err != nil {
		t.Fatalf("nil session Stop() = %v", err)
	}
	if err := nilSess.Await(); err != nil {
		t.Fatalf("nil session Await() = %v", err)
	}
}
