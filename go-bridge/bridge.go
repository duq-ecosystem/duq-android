// Package bridge provides the gomobile composition root for the Duq Android node.
package bridge

import (
	"context"
	"errors"
	"net/http"
	"strings"
	"time"

	"google.golang.org/grpc"
	_ "google.golang.org/genproto/googleapis/type/date"

	"github.com/duq-ecosystem/duq/pkg/nodemobile"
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
	Phase         string
	MicLevel      float64
	UserText      string
	AssistantText string
	StatusText    string
}

// AudioBridge connects Android AudioRecord/AudioTrack and Opus framing to nodemobile.
type AudioBridge interface {
	ReadPCM(buf []byte) (int, error)
	WritePCM(pcm []byte) error
	FlushPlayback() error
	EncodeOpus(pcm []byte) ([]byte, error)
	DecodeOpus(opus []byte) ([]byte, error)
}

// StatusListener receives live HudEvent updates from the running session.
type StatusListener interface {
	OnHud(event *HudEvent)
}

// Session wraps a running mobile node session and its gRPC client connection.
type Session struct {
	inner *nodemobile.Session
	conn  *grpc.ClientConn
}

// ParseInvite extracts the core origin and invite token from a duq://pair deep-link or install URL.
func ParseInvite(raw string) (*InviteTarget, error) {
	t, err := nodemobile.ParseInvite(raw)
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
	claimed, err := nodemobile.Claim(ctx, client.Do, origin, token)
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
	creds, err := nodemobile.ClientCredentials(cfg.TLSPin)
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
	var statusAdapter nodemobile.StatusListener
	if listener != nil {
		statusAdapter = hudAdapter{listener: listener}
	}
	var audioAdapter nodemobile.AudioBridge
	if audio != nil {
		audioAdapter = audio
	}
	sess, err := nodemobile.Start(
		context.Background(),
		conn,
		nodemobile.Config{
			Name:      cfg.Name,
			Title:     cfg.Title,
			Revision:  cfg.Revision,
			FilesRoot: cfg.FilesRoot,
		},
		cfg.Key,
		audioAdapter,
		statusAdapter,
	)
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	return &Session{inner: sess, conn: conn}, nil
}

type hudAdapter struct {
	listener StatusListener
}

func (a hudAdapter) OnHud(snap nodemobile.HudUpdate) {
	a.listener.OnHud(&HudEvent{
		Node:          snap.Node,
		Title:         snap.Title,
		Connected:     snap.Connected,
		Muted:         snap.Muted,
		Phase:         snap.Phase,
		MicLevel:      float64(snap.MicLevel),
		UserText:      snap.UserText,
		AssistantText: snap.AssistantText,
		StatusText:    snap.StatusText,
	})
}

// Stop shuts down the running node session and closes its gRPC connection.
func (s *Session) Stop() error {
	if s == nil {
		return nil
	}
	err1 := s.inner.Stop()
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
	return s.inner.Wait()
}

// TriggerListen opens an active listening window immediately (Push-to-Talk).
func (s *Session) TriggerListen() {
	if s != nil {
		s.inner.TriggerListen()
	}
}

// StopListen closes the active listening window.
func (s *Session) StopListen() {
	if s != nil {
		s.inner.StopListen()
	}
}

// SetMuted sets the local microphone mute state.
func (s *Session) SetMuted(muted bool) {
	if s != nil {
		s.inner.SetMuted(muted)
	}
}

// ToggleMute flips the local microphone mute state and returns the new value.
func (s *Session) ToggleMute() bool {
	if s == nil {
		return false
	}
	return s.inner.ToggleMute()
}

// Muted reports whether local microphone capture is muted.
func (s *Session) Muted() bool {
	return s != nil && s.inner.Muted()
}
