// Package bridge provides the gomobile composition root for the Duq Android node.
package bridge

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"os"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"google.golang.org/grpc"
	_ "google.golang.org/genproto/googleapis/type/date"

	"github.com/duq-ecosystem/duq/pkg/node"
	"github.com/duq-ecosystem/duq/pkg/node/local"
)

const maxClaimResponseBytes = 16 << 10

var claimHTTPClient = &http.Client{Timeout: 20 * time.Second}

type limitedReadCloser struct {
	io.Reader
	io.Closer
}

// InviteTarget holds the parsed core origin URL and one-time invite token.
type InviteTarget struct {
	Origin string
	Token  string
}

// ClaimedNode holds the credentials and metadata returned by claiming a node invite.
type ClaimedNode struct {
	ID           string
	Name         string
	Title        string
	CoreAddr     string
	Key          string
	TLSPin       string
	ClientOrigin string
}

// NodeConfig holds the parameters needed to start a mobile node session.
type NodeConfig struct {
	Name      string
	Title     string
	Revision  string
	CoreAddr  string
	Key       string
	TLSPin    string
	FilesRoot string
}

// HudEvent represents a live state snapshot delivered to StatusListener.
type HudEvent struct {
	Node          string
	Title         string
	Connected     bool
	Muted         bool
	CallActive    bool
	Phase         string
	MicLevel      float64
	UserText      string
	AssistantText string
	StatusText    string
}

// AudioBridge connects Android AudioRecord/AudioTrack and Opus framing to pkg/node.
// ReadPCM returns captured PCM bytes as a return slice because gobind does not copy mutated input slices back to Go.
type AudioBridge interface {
	ReadPCM(maxBytes int) ([]byte, error)
	StopCapture() error
	WritePCM(pcm []byte) error
	FlushPlayback() error
	StopPlayback() error
	EncodeOpus(pcm []byte) ([]byte, error)
	DecodeOpus(opus []byte) ([]byte, error)
}

// StatusListener receives live HudEvent and call-state updates from the running session.
type StatusListener interface {
	OnHud(event *HudEvent)
	OnCallActive(active bool)
}

// Session wraps a running mobile node session and its gRPC client connection.
type Session struct {
	cancel   context.CancelFunc
	ctrl     *node.VoiceController
	done     chan struct{}
	runErr   error
	conn     *grpc.ClientConn
	stopOnce sync.Once
	stopErr  error
}

func newBridgeLogger(w io.Writer) *slog.Logger {
	if w == nil {
		w = os.Stderr
	}
	return slog.New(slog.NewTextHandler(w, &slog.HandlerOptions{
		Level: slog.LevelInfo,
		ReplaceAttr: func(_ []string, a slog.Attr) slog.Attr {
			k := strings.ToLower(a.Key)
			if strings.Contains(k, "key") ||
				strings.Contains(k, "token") ||
				strings.Contains(k, "secret") ||
				strings.Contains(k, "password") ||
				strings.Contains(k, "authorization") {
				return slog.String(a.Key, "[REDACTED]")
			}
			return a
		},
	}))
}

// ParseInvite extracts the core origin and invite token from a duq://pair deep-link or install URL.
func ParseInvite(raw string) (*InviteTarget, error) {
	t, err := node.ParseInvite(raw)
	if err != nil {
		return nil, err
	}
	return &InviteTarget{Origin: t.Origin, Token: t.Token}, nil
}

// ClaimInvite redeems a single-use node invite against origin/node-install/token/claim.
func ClaimInvite(origin, token string) (*ClaimedNode, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	post := func(reqCtx context.Context, claimURL string) (int, io.ReadCloser, error) {
		req, err := http.NewRequestWithContext(reqCtx, http.MethodPost, claimURL, http.NoBody)
		if err != nil {
			return 0, nil, err
		}
		resp, err := claimHTTPClient.Do(req)
		if err != nil {
			return 0, nil, err
		}
		return resp.StatusCode, &limitedReadCloser{
			Reader: io.LimitReader(resp.Body, maxClaimResponseBytes),
			Closer: resp.Body,
		}, nil
	}
	claimed, err := node.Claim(ctx, post, origin, token)
	if err != nil {
		return nil, err
	}
	return &ClaimedNode{
		ID:           claimed.ID,
		Name:         claimed.Name,
		Title:        claimed.Title,
		CoreAddr:     claimed.CoreAddr,
		Key:          claimed.Key,
		TLSPin:       claimed.TLSPin,
		ClientOrigin: claimed.ClientOrigin,
	}, nil
}

// StartSession dials CoreAddr with SPKI pinning and launches the mobile node tunnel and voice stream.
func StartSession(cfg *NodeConfig, audio AudioBridge, listener StatusListener) (*Session, error) {
	if cfg == nil {
		return nil, errors.New("node config is required")
	}
	addr := strings.TrimSpace(cfg.CoreAddr)
	if addr == "" {
		return nil, errors.New("core address is required")
	}
	name, err := node.ParseName(strings.TrimSpace(cfg.Name))
	if err != nil {
		return nil, err
	}
	key, err := node.ParseKey(strings.TrimSpace(cfg.Key))
	if err != nil {
		return nil, err
	}
	creds, err := local.ClientCredentials(cfg.TLSPin)
	if err != nil {
		return nil, err
	}
	conn, err := grpc.NewClient(addr, local.DialOptions(creds)...)
	if err != nil {
		return nil, err
	}

	rev := strings.TrimSpace(cfg.Revision)
	if rev == "" {
		rev = "dev"
	}
	if !strings.HasPrefix(rev, node.AndroidRevisionPrefix) {
		rev = node.AndroidRevisionPrefix + rev
	}

	runCtx, cancel := context.WithCancel(context.Background())
	ctrl := node.NewVoiceController()
	n := node.Node{
		Name:         name,
		Title:        strings.TrimSpace(cfg.Title),
		Revision:     rev,
		OS:           "android",
		Arch:         runtime.GOARCH,
		Log:          newBridgeLogger(os.Stderr),
		TellReady:    func(context.Context) error { return nil },
		VoiceControl: ctrl,
		Files:        local.NewFiles(cfg.FilesRoot),
		Actions:      local.NewActions(cfg.FilesRoot),
		OnHud:        wrapHudListener(listener),
	}
	if audio != nil {
		n.Voice = &node.Voice{
			Recorder: bridgeRecorder{bridge: audio},
			Player:   bridgePlayer{bridge: audio},
			Codec:    bridgeCodec{bridge: audio},
			OnActive: wrapActiveListener(listener),
		}
	}
	done := make(chan struct{})
	sess := &Session{cancel: cancel, ctrl: ctrl, done: done, conn: conn}
	go func() {
		defer close(done)
		sess.runErr = node.Run(runCtx, conn, n, key)
	}()
	return sess, nil
}

func wrapHudListener(listener StatusListener) func(node.HudSnapshot) {
	if listener == nil {
		return nil
	}
	return func(s node.HudSnapshot) {
		listener.OnHud(&HudEvent{
			Node:          s.Node,
			Title:         s.Title,
			Connected:     s.Connected,
			Muted:         s.Muted,
			CallActive:    s.CallActive,
			Phase:         string(s.Phase),
			MicLevel:      float64(s.MicLevel),
			UserText:      s.UserText,
			AssistantText: s.AssistantText,
			StatusText:    s.StatusText,
		})
	}
}

func wrapActiveListener(listener StatusListener) func(bool) {
	if listener == nil {
		return nil
	}
	return func(active bool) {
		listener.OnCallActive(active)
	}
}

// Stop shuts down the running node session and closes its gRPC connection idempotently.
func (s *Session) Stop() error {
	if s == nil {
		return nil
	}
	s.stopOnce.Do(func() {
		s.cancel()
		<-s.done
		var closeErr error
		if s.conn != nil {
			closeErr = s.conn.Close()
		}
		s.stopErr = errors.Join(s.runErr, closeErr)
	})
	return s.stopErr
}

// Await blocks until the node session exits.
func (s *Session) Await() error {
	if s == nil {
		return nil
	}
	<-s.done
	return s.runErr
}

// TriggerListen opens an active call/listening window immediately (Call Duq / Push-to-Talk).
func (s *Session) TriggerListen() {
	if s != nil {
		s.ctrl.TriggerListen()
	}
}

// StopListen closes the active call/listening window (Hang up).
func (s *Session) StopListen() {
	if s != nil {
		s.ctrl.StopListen()
	}
}

// AcceptCall accepts an incoming ringing call from core.
func (s *Session) AcceptCall() {
	if s != nil {
		s.ctrl.AcceptCall()
	}
}

// DeclineCall declines an incoming ringing call and returns to idle standby.
func (s *Session) DeclineCall() {
	if s != nil {
		s.ctrl.DeclineCall()
	}
}

// SetMuted sets the local microphone mute state.
func (s *Session) SetMuted(muted bool) {
	if s != nil {
		s.ctrl.SetMuted(muted)
	}
}

// ToggleMute flips the local microphone mute state and returns the new value.
func (s *Session) ToggleMute() bool {
	if s == nil {
		return false
	}
	return s.ctrl.ToggleMute()
}

// Muted reports whether local microphone capture is muted.
func (s *Session) Muted() bool {
	return s != nil && s.ctrl.Muted()
}

// ReportError forwards a bounded client audio, permission, or updater error to core telemetry.
func (s *Session) ReportError(msg string) {
	if s != nil {
		s.ctrl.ReportError(msg)
	}
}

type bridgeRecorder struct {
	bridge AudioBridge
}

func (r bridgeRecorder) Capture(ctx context.Context) (io.ReadCloser, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	reader := &pcmReader{ctx: ctx, bridge: r.bridge}
	reader.stopAfter = context.AfterFunc(ctx, func() {
		_ = reader.Close()
	})
	return reader, nil
}

type pcmReader struct {
	ctx       context.Context
	bridge    AudioBridge
	stopAfter func() bool
	pending   []byte
	closed    atomic.Bool
	closeOnce sync.Once
	closeErr  error
}

func (p *pcmReader) Read(buf []byte) (int, error) {
	if len(buf) == 0 {
		return 0, nil
	}
	if err := p.ctx.Err(); err != nil {
		return 0, err
	}
	if p.closed.Load() {
		return 0, io.EOF
	}
	if len(p.pending) > 0 {
		n := copy(buf, p.pending)
		p.pending = p.pending[n:]
		return n, nil
	}
	chunk, err := p.bridge.ReadPCM(len(buf))
	if ctxErr := p.ctx.Err(); ctxErr != nil {
		return 0, ctxErr
	}
	if p.closed.Load() {
		return 0, io.EOF
	}
	if err != nil {
		if isEOFError(err) {
			return 0, io.EOF
		}
		return 0, err
	}
	if len(chunk) == 0 {
		return 0, io.EOF
	}
	n := copy(buf, chunk)
	if n < len(chunk) {
		p.pending = append(p.pending[:0], chunk[n:]...)
	}
	return n, nil
}

func (p *pcmReader) Close() error {
	p.closed.Store(true)
	if p.stopAfter != nil {
		p.stopAfter()
	}
	p.closeOnce.Do(func() {
		p.closeErr = p.bridge.StopCapture()
	})
	return p.closeErr
}

func isEOFError(err error) bool {
	if errors.Is(err, io.EOF) {
		return true
	}
	msg := strings.ToLower(err.Error())
	return strings.Contains(msg, "eofexception") || msg == "eof" || strings.HasSuffix(msg, ": eof")
}

type bridgePlayer struct {
	bridge AudioBridge
}

func (p bridgePlayer) WritePCM(_ context.Context, pcm []byte) error {
	return p.bridge.WritePCM(pcm)
}

func (p bridgePlayer) Flush() error {
	return p.bridge.FlushPlayback()
}

func (p bridgePlayer) Close() error {
	return p.bridge.StopPlayback()
}

type bridgeCodec struct {
	bridge AudioBridge
}

func (c bridgeCodec) Encode(pcm []byte) ([]byte, error) {
	return c.bridge.EncodeOpus(pcm)
}

func (c bridgeCodec) Decode(opus []byte) ([]byte, error) {
	return c.bridge.DecodeOpus(opus)
}
