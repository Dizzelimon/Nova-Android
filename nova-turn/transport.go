// Package novaturn carries SOCKS5 CONNECT over an ordered WebRTC data channel.
package novaturn

import (
	"context"
	"errors"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"github.com/pion/ice/v4"
	"github.com/pion/stun/v3"
	"github.com/pion/transport/v4"
	"github.com/pion/webrtc/v4"
	"github.com/xtaci/smux"
)

const label = "nova-socks5-mux-v1"
const frameSize = 16 * 1024

// Relay credentials may be refreshed each time a session is negotiated.
type Relay struct {
	URLs     []string `json:"urls"`
	Username string   `json:"username"`
	Password string   `json:"password"`
}

type Signaling interface {
	Relay(context.Context) (Relay, error)
	Answer(context.Context, webrtc.SessionDescription) (webrtc.SessionDescription, error)
}

func (r Relay) configuration() (webrtc.Configuration, error) {
	if r.Username == "" || r.Password == "" || len(r.URLs) == 0 {
		return webrtc.Configuration{}, errors.New("missing TURN credentials")
	}
	for _, raw := range r.URLs {
		u, err := stun.ParseURI(raw)
		if err != nil || u.Scheme != stun.SchemeTypeTURN || u.Proto != stun.ProtoTypeUDP {
			return webrtc.Configuration{}, errors.New("expected TURN over UDP")
		}
	}
	return webrtc.Configuration{
		ICETransportPolicy: webrtc.ICETransportPolicyRelay,
		ICEServers:         []webrtc.ICEServer{{URLs: r.URLs, Username: r.Username, Credential: r.Password}},
	}, nil
}

func peer(cfg webrtc.Configuration, network transport.Net) (*webrtc.PeerConnection, error) {
	var s webrtc.SettingEngine
	if network != nil {
		s.SetNet(network)
	}
	s.SetICEMulticastDNSMode(ice.MulticastDNSModeDisabled)
	s.DetachDataChannels()
	s.EnableDataChannelBlockWrite(true)
	s.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4, webrtc.NetworkTypeUDP6})
	return webrtc.NewAPI(webrtc.WithSettingEngine(s)).NewPeerConnection(cfg)
}

// A detached DataChannel reads one whole message at a time. smux uses short header reads.
type byteStream struct {
	io.ReadWriteCloser
	pending []byte
	buffer  [frameSize]byte
}

func (s *byteStream) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	if len(s.pending) == 0 {
		n, err := s.ReadWriteCloser.Read(s.buffer[:])
		if err != nil {
			return 0, err
		}
		s.pending = s.buffer[:n]
	}
	n := copy(p, s.pending)
	s.pending = s.pending[n:]
	return n, nil
}
func (s *byteStream) Write(p []byte) (int, error) {
	written := 0
	for len(p) > 0 {
		size := min(len(p), frameSize)
		n, err := s.ReadWriteCloser.Write(p[:size])
		written += n
		if err != nil {
			return written, err
		}
		if n != size {
			return written, io.ErrShortWrite
		}
		p = p[size:]
	}
	return written, nil
}

func gather(ctx context.Context, pc *webrtc.PeerConnection, desc webrtc.SessionDescription) (webrtc.SessionDescription, error) {
	done := webrtc.GatheringCompletePromise(pc)
	if err := pc.SetLocalDescription(desc); err != nil {
		return desc, err
	}
	select {
	case <-ctx.Done():
		return desc, ctx.Err()
	case <-done:
		return *pc.LocalDescription(), nil
	}
}

// TurnTunnelTransport has no direct-dial fallback. Its local listener is published only after DTLS/SCTP opens.
type TurnTunnelTransport struct {
	Address string
	ctx     context.Context
	mux     *smux.Session
	cancel  context.CancelFunc
	done    chan struct{}
}

func (t *TurnTunnelTransport) Close()                { t.cancel(); <-t.done }
func (t *TurnTunnelTransport) Done() <-chan struct{} { return t.done }

func watchPeer(pc *webrtc.PeerConnection, cancel context.CancelFunc) {
	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		switch state {
		case webrtc.PeerConnectionStateDisconnected, webrtc.PeerConnectionStateClosed, webrtc.PeerConnectionStateFailed:
			cancel()
		}
	})
}

func Start(parent context.Context, signal Signaling) (*TurnTunnelTransport, error) {
	return StartOnNetwork(parent, signal, nil)
}

// StartOnNetwork accepts a network implementation whose UDP sockets are bound to
// the physical interface. Signaling uses its own protected HTTP transport.
func StartOnNetwork(parent context.Context, signal Signaling, network transport.Net) (*TurnTunnelTransport, error) {
	ctx, cancel := context.WithCancel(parent)
	success := false
	defer func() {
		if !success {
			cancel()
		}
	}()
	setup, finish := context.WithTimeout(ctx, 20*time.Second)
	defer finish()
	r, err := signal.Relay(setup)
	if err != nil {
		return nil, err
	}
	cfg, err := r.configuration()
	if err != nil {
		return nil, err
	}
	pc, err := peer(cfg, network)
	if err != nil {
		return nil, err
	}
	defer func() {
		if !success {
			pc.Close()
		}
	}()
	watchPeer(pc, cancel)
	dc, err := pc.CreateDataChannel(label, nil)
	if err != nil {
		return nil, err
	}
	opened := make(chan io.ReadWriteCloser, 1)
	dc.OnOpen(func() { raw, _ := dc.Detach(); opened <- raw })
	dc.OnClose(cancel)
	offer, err := pc.CreateOffer(nil)
	if err != nil {
		return nil, err
	}
	local, err := gather(setup, pc, offer)
	if err != nil {
		return nil, err
	}
	answer, err := signal.Answer(setup, local)
	if err != nil {
		return nil, err
	}
	if answer.Type != webrtc.SDPTypeAnswer {
		return nil, errors.New("expected SDP answer")
	}
	if err = pc.SetRemoteDescription(answer); err != nil {
		return nil, err
	}
	var raw io.ReadWriteCloser
	select {
	case <-setup.Done():
		return nil, setup.Err()
	case raw = <-opened:
	}
	if raw == nil {
		return nil, errors.New("data channel unavailable")
	}
	mux, err := smux.Client(&byteStream{ReadWriteCloser: raw}, nil)
	if err != nil {
		return nil, err
	}
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		mux.Close()
		return nil, err
	}
	t := &TurnTunnelTransport{ctx: ctx, mux: mux, Address: ln.Addr().String(), cancel: cancel, done: make(chan struct{})}
	go t.serve(ctx, pc, ln, mux)
	success = true
	return t, nil
}

func (t *TurnTunnelTransport) serve(ctx context.Context, pc *webrtc.PeerConnection, ln net.Listener, mux *smux.Session) {
	var workers sync.WaitGroup
	closed := make(chan struct{})
	go func() {
		select {
		case <-ctx.Done():
		case <-mux.CloseChan():
		}
		t.cancel()
		ln.Close()
		mux.Close()
		pc.Close()
		close(closed)
	}()
	slots := make(chan struct{}, 128)
	for {
		c, err := ln.Accept()
		if err != nil {
			break
		}
		select {
		case slots <- struct{}{}:
		default:
			c.Close()
			continue
		}
		workers.Add(1)
		go func() {
			defer workers.Done()
			defer func() { <-slots }()
			t.forward(c)
		}()
	}
	t.cancel()
	<-closed
	workers.Wait()
	close(t.done)
}

// Run obtains new relay credentials after each session loss. Callers retain
// their VPN interface and withdraw the old SOCKS endpoint on the empty callback.
func Run(ctx context.Context, signal Signaling, publish func(string)) error {
	return RunOnNetwork(ctx, signal, nil, publish)
}

// RunOnNetwork renews sessions using the same protected network adapter.
func RunOnNetwork(ctx context.Context, signal Signaling, network transport.Net, publish func(string)) error {
	if publish == nil {
		return errors.New("endpoint callback required")
	}
	delay := time.Second
	for ctx.Err() == nil {
		t, err := StartOnNetwork(ctx, signal, network)
		if err == nil {
			publish(t.Address)
			<-t.Done()
			publish("")
			delay = time.Second
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(delay):
		}
		delay = min(30*time.Second, delay*2)
	}
	return ctx.Err()
}

func (t *TurnTunnelTransport) forward(c net.Conn) {
	defer c.Close()
	stop := context.AfterFunc(t.ctx, func() { c.Close() })
	defer stop()
	stream, err := t.mux.OpenStream()
	if err != nil {
		return
	}
	defer stream.Close()
	both := make(chan struct{})
	go func() { io.Copy(stream, c); stream.CloseWrite(); close(both) }()
	io.Copy(c, stream)
	c.(*net.TCPConn).CloseWrite()
	select {
	case <-both:
		return
	case <-stream.GetDieCh():
	case <-t.ctx.Done():
	}
	c.Close()
	<-both
}

// ServeStable retains the same local endpoint during ICE renegotiation. An
// unconnected session closes local clients without dialing any destination.
func ServeStable(ctx context.Context, signaling Signaling, listener net.Listener, state func(bool)) {
	var current atomic.Pointer[TurnTunnelTransport]
	slots := make(chan struct{}, 128)
	stopAccept := context.AfterFunc(ctx, func() { listener.Close() })
	defer stopAccept()
	defer listener.Close()
	go func() {
		for {
			c, err := listener.Accept()
			if err != nil {
				return
			}
			t := current.Load()
			if t == nil {
				c.Close()
				continue
			}
			select {
			case slots <- struct{}{}:
				go func() { defer func() { <-slots }(); t.forward(c) }()
			default:
				c.Close()
			}
		}
	}()
	delay := time.Second
	for ctx.Err() == nil {
		session, err := Start(ctx, signaling)
		if err == nil {
			current.Store(session)
			state(true)
			<-session.Done()
			current.Store(nil)
			state(false)
			delay = time.Second
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(delay):
		}
		delay = min(8*time.Second, 2*delay)
	}
}
