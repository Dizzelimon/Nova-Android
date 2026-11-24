package novaturn

import (
	"bytes"
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"sync"
	"time"

	socks "github.com/armon/go-socks5"
	"github.com/pion/transport/v4"
	"github.com/pion/webrtc/v4"
	"github.com/xtaci/smux"
)

const maxSDP = 256 << 10

// Webhook exchanges offers and fresh credentials with a single authenticated HTTPS endpoint.
type Webhook struct {
	URL, Token string
	Transport  http.RoundTripper
}

func (w Webhook) call(ctx context.Context, input, out any) error {
	u, err := url.Parse(w.URL)
	if err != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil || u.Fragment != "" || w.Token == "" {
		return errors.New("expected HTTPS endpoint and bearer token")
	}
	method := http.MethodGet
	var body io.Reader
	if input != nil {
		b, err := json.Marshal(input)
		if err != nil {
			return err
		}
		body = bytes.NewReader(b)
		method = http.MethodPost
	}
	req, err := http.NewRequestWithContext(ctx, method, w.URL, body)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+w.Token)
	req.Header.Set("Content-Type", "application/json")
	client := http.Client{Timeout: 15 * time.Second, Transport: w.Transport, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	resp, err := client.Do(req)
	if err != nil {
		return errors.New("signaling connection failed")
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return errors.New("signaling request rejected")
	}
	b, err := io.ReadAll(io.LimitReader(resp.Body, maxSDP+1))
	if err != nil || len(b) > maxSDP {
		return errors.New("invalid signaling response")
	}
	return json.Unmarshal(b, out)
}
func (w Webhook) Relay(ctx context.Context) (Relay, error) {
	var r Relay
	err := w.call(ctx, nil, &r)
	return r, err
}
func (w Webhook) Answer(ctx context.Context, offer webrtc.SessionDescription) (webrtc.SessionDescription, error) {
	var s webrtc.SessionDescription
	err := w.call(ctx, offer, &s)
	return s, err
}

// ExitHandler serves one operator's bridge. shutdown cancels its peers;
// issue may mint short-lived TURN credentials for each GET.
func ExitHandler(shutdown context.Context, token string, issue func(context.Context) (Relay, error)) http.Handler {
	return exitOnNetwork(shutdown, token, issue, nil)
}

func exitOnNetwork(shutdown context.Context, token string, issue func(context.Context) (Relay, error), network transport.Net) http.Handler {
	slots := make(chan struct{}, 16)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		if token == "" || subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), []byte("Bearer "+token)) != 1 {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		switch r.Method {
		case http.MethodGet:
			relay, err := issue(r.Context())
			if err != nil {
				http.Error(w, "relay unavailable", 503)
				return
			}
			json.NewEncoder(w).Encode(relay)
		case http.MethodPost:
			b, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxSDP))
			var offer webrtc.SessionDescription
			if err != nil || json.Unmarshal(b, &offer) != nil || offer.Type != webrtc.SDPTypeOffer {
				http.Error(w, "invalid offer", 400)
				return
			}
			select {
			case slots <- struct{}{}:
			default:
				http.Error(w, "busy", 503)
				return
			}
			setup, cancel := context.WithTimeout(r.Context(), 15*time.Second)
			defer cancel()
			answer, err := answerOffer(shutdown, setup, network, offer, func() { <-slots })
			if err != nil {
				http.Error(w, "offer failed", 400)
				return
			}
			json.NewEncoder(w).Encode(answer)
		default:
			w.Header().Set("Allow", "GET, POST")
			http.Error(w, "method not allowed", 405)
		}
	})
}

func answerOffer(owner, setup context.Context, network transport.Net, offer webrtc.SessionDescription, release func()) (webrtc.SessionDescription, error) {
	var answer webrtc.SessionDescription
	pc, err := peer(webrtc.Configuration{}, network)
	if err != nil {
		release()
		return answer, err
	}
	ctx, cancel := context.WithCancel(owner)
	watchPeer(pc, cancel)
	timeout := time.AfterFunc(25*time.Second, cancel)
	go func() { <-ctx.Done(); timeout.Stop(); pc.Close(); release() }()
	var once sync.Once
	pc.OnDataChannel(func(dc *webrtc.DataChannel) {
		if dc.Label() != label {
			dc.Close()
			return
		}
		owned := false
		once.Do(func() { owned = true })
		if !owned {
			dc.Close()
			return
		}
		dc.OnClose(cancel)
		dc.OnOpen(func() {
			defer cancel()
			timeout.Stop()
			raw, err := dc.Detach()
			if err != nil {
				return
			}
			mux, err := smux.Server(&byteStream{ReadWriteCloser: raw}, nil)
			if err != nil {
				return
			}
			defer mux.Close()
			stop := context.AfterFunc(ctx, func() { mux.Close() })
			defer stop()
			dialer := &net.Dialer{Timeout: 10 * time.Second}
			server, err := socks.New(&socks.Config{Rules: &socks.PermitCommand{EnableConnect: true},
				Dial: func(_ context.Context, network, addr string) (net.Conn, error) {
					conn, err := dialer.DialContext(ctx, network, addr)
					if err != nil {
						return nil, err
					}
					closer := context.AfterFunc(ctx, func() { conn.Close() })
					return &ownedConn{TCPConn: conn.(*net.TCPConn), stop: closer}, nil
				}, Logger: log.New(io.Discard, "", 0)})
			if err != nil {
				return
			}
			slots := make(chan struct{}, 128)
			for {
				stream, err := mux.AcceptStream()
				if err != nil {
					return
				}
				select {
				case slots <- struct{}{}:
					go func() { defer func() { <-slots }(); server.ServeConn(stream) }()
				default:
					stream.Close()
				}
			}
		})
	})
	if err = pc.SetRemoteDescription(offer); err == nil {
		if answer, err = pc.CreateAnswer(nil); err == nil {
			answer, err = gather(setup, pc, answer)
		}
	}
	if err != nil {
		cancel()
	}
	return answer, err
}

type ownedConn struct {
	*net.TCPConn
	stop func() bool
}

func (c *ownedConn) Close() error { c.stop(); return c.TCPConn.Close() }
