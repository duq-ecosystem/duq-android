// Package bridge provides the gomobile composition root for the Duq Android node.
package bridge

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"runtime"
	"strings"
	"sync"
	"time"

	"google.golang.org/grpc"
	_ "google.golang.org/genproto/googleapis/type/date"

	"github.com/duq-ecosystem/duq/pkg/node"
	"github.com/duq-ecosystem/duq/pkg/node/local"
)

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
type AudioBridge interface {
	ReadPCM(buf []byte) (int, error)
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
	cancel context.CancelFunc
	ctrl   *node.VoiceController
	done   chan error
	conn   *grpc.ClientConn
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

	client := &http.Client{Timeout: 20 * time.Second}
	post := func(reqCtx context.Context, claimURL string) (int, io.ReadCloser, error) {
		req, err := http.NewRequestWithContext(reqCtx, http.MethodPost, claimURL, http.NoBody)
		if err != nil {
			return 0, nil, err
		}
		resp, err := client.Do(req)
		if err != nil {
			return 0, nil, err
		}
		return resp.StatusCode, resp.Body, nil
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
	conn, err := grpc.NewClient(
		addr,
		grpc.WithTransportCredentials(creds),
		grpc.WithInitialWindowSize(16<<20),
		grpc.WithInitialConnWindowSize(32<<20),
		grpc.WithReadBufferSize(1<<20),
		grpc.WithWriteBufferSize(1<<20),
		grpc.WithDefaultCallOptions(
			grpc.MaxCallRecvMsgSize(8<<20),
			grpc.MaxCallSendMsgSize(8<<20),
		),
	)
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
		Log:          slog.New(slog.DiscardHandler),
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
	done := make(chan error, 1)
	go func() {
		done <- node.Run(runCtx, conn, n, key)
	}()
	return &Session{cancel: cancel, ctrl: ctrl, done: done, conn: conn}, nil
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

// Stop shuts down the running node session and closes its gRPC connection.
func (s *Session) Stop() error {
	if s == nil {
		return nil
	}
	s.cancel()
	err1 := <-s.done
	var err2 error
	if s.conn != nil {
		err2 = s.conn.Close()
	}
	return errors.Join(err1, err2)
}

// Await blocks until the node session exits.
func (s *Session) Await() error {
	if s == nil {
		return nil
	}
	return <-s.done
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

type bridgeRecorder struct {
	bridge AudioBridge
}

func (r bridgeRecorder) Capture(ctx context.Context) (io.ReadCloser, error) {
	return &pcmReader{done: ctx.Done(), ctxErr: ctx.Err, bridge: r.bridge}, nil
}

type pcmReader struct {
	done   <-chan struct{}
	ctxErr func() error
	bridge AudioBridge
	mu     sync.Mutex
	closed bool
}

func (p *pcmReader) Read(buf []byte) (int, error) {
	select {
	case <-p.done:
		return 0, p.ctxErr()
	default:
	}
	p.mu.Lock()
	closed := p.closed
	p.mu.Unlock()
	if closed {
		return 0, io.EOF
	}
	return p.bridge.ReadPCM(buf)
}

func (p *pcmReader) Close() error {
	p.mu.Lock()
	already := p.closed
	p.closed = true
	p.mu.Unlock()
	if already {
		return nil
	}
	return p.bridge.StopCapture()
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
