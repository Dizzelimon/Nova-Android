package novaturn

import (
	"bytes"
	"context"
	"crypto/rand"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"github.com/pion/logging"
	"github.com/pion/transport/v4/vnet"
	"github.com/pion/turn/v4"
	"golang.org/x/net/proxy"
)

func TestRelayPolicyAndSignaling(t *testing.T) {
	for _, s := range []string{"stun:test.example", "turn:relay.example?transport=tcp", "https://relay.example"} {
		if _, err := (Relay{[]string{s}, "user", "pass"}).configuration(); err == nil {
			t.Fatal("accepted", s)
		}
	}
	ctx := context.Background()
	endpoint := httptest.NewTLSServer(ExitHandler(ctx, "secret", func(context.Context) (Relay, error) { return Relay{}, nil }))
	defer endpoint.Close()
	hook := Webhook{URL: endpoint.URL, Token: "wrong", Transport: endpoint.Client().Transport}
	if _, err := hook.Relay(ctx); err == nil {
		t.Fatal("accepted wrong token")
	}
	hook.URL = "http://127.0.0.1"
	if _, err := hook.Relay(ctx); err == nil {
		t.Fatal("accepted HTTP")
	}
}

func TestRelayPayloadAndSessionLoss(t *testing.T) {
	wan, err := vnet.NewRouter(&vnet.RouterConfig{CIDR: "192.0.2.0/24", LoggerFactory: logging.NewDefaultLoggerFactory()})
	if err != nil {
		t.Fatal(err)
	}
	create := func(addr string) *vnet.Net {
		n, err := vnet.NewNet(&vnet.NetConfig{StaticIPs: []string{addr}})
		if err != nil {
			t.Fatal(err)
		}
		if err = wan.AddNet(n); err != nil {
			t.Fatal(err)
		}
		return n
	}
	clientNet, exitNet, turnNet := create("192.0.2.11"), create("192.0.2.12"), create("192.0.2.13")
	if err := wan.Start(); err != nil {
		t.Fatal(err)
	}
	defer wan.Stop()
	ip := net.ParseIP("192.0.2.13")
	udp, err := turnNet.ListenPacket("udp4", "192.0.2.13:3478")
	if err != nil {
		t.Fatal(err)
	}
	server, err := turn.NewServer(turn.ServerConfig{Realm: "nova.test",
		AuthHandler: func(user, realm string, _ net.Addr) ([]byte, bool) {
			return turn.GenerateAuthKey(user, realm, user+"-password"), user == "test-1" || user == "test-2"
		}, PacketConnConfigs: []turn.PacketConnConfig{{PacketConn: udp,
			RelayAddressGenerator: &turn.RelayAddressGeneratorStatic{RelayAddress: ip, Address: ip.String(), Net: turnNet},
		}},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	echo, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer echo.Close()
	go func() {
		for {
			c, err := echo.Accept()
			if err != nil {
				return
			}
			go func() { defer c.Close(); io.Copy(c, c) }()
		}
	}()
	owner, stopExit := context.WithCancel(context.Background())
	defer stopExit()
	var issued atomic.Int32
	issue := func(context.Context) (Relay, error) {
		user := fmt.Sprintf("test-%d", issued.Add(1))
		return Relay{[]string{"turn:" + udp.LocalAddr().String() + "?transport=udp"}, user, user + "-password"}, nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), 35*time.Second)
	defer cancel()
	original := exitOnNetwork(owner, "secret", issue, exitNet)
	renewed := exitOnNetwork(ctx, "secret", issue, exitNet)
	endpoint := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if owner.Err() != nil {
			renewed.ServeHTTP(w, r)
		} else {
			original.ServeHTTP(w, r)
		}
	}))
	defer endpoint.Close()
	updates := make(chan string, 8)
	end := make(chan error, 1)
	go func() {
		end <- RunOnNetwork(ctx, Webhook{endpoint.URL, "secret", endpoint.Client().Transport}, clientNet, func(addr string) { updates <- addr })
	}()
	defer func() { cancel(); <-end }()
	next := func() string {
		select {
		case addr := <-updates:
			return addr
		case <-ctx.Done():
			t.Fatal("endpoint update timed out", issued.Load())
			return ""
		}
	}
	active := next()
	dialer, err := proxy.SOCKS5("tcp", active, nil, &net.Dialer{Timeout: 3 * time.Second})
	if err != nil {
		t.Fatal(err)
	}
	open := func() net.Conn {
		c, err := dialer.(proxy.ContextDialer).DialContext(ctx, "tcp", echo.Addr().String())
		if err != nil {
			t.Fatal(err)
		}
		return c
	}
	one, two := open(), open()
	defer one.Close()
	defer two.Close()
	for _, c := range []net.Conn{one, two} {
		c.SetDeadline(time.Now().Add(5 * time.Second))
		data := make([]byte, 96<<10)
		if _, err := rand.Read(data); err != nil {
			t.Fatal(err)
		}
		if _, err := c.Write(data); err != nil {
			t.Fatal(err)
		}
		got := make([]byte, len(data))
		if _, err := io.ReadFull(c, got); err != nil || !bytes.Equal(data, got) {
			t.Fatal("payload", err)
		}
		c.SetDeadline(time.Time{})
	}
	stopExit()
	if next() != "" {
		t.Fatal("old endpoint not withdrawn")
	}
	one.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := one.Read(make([]byte, 1)); err == nil {
		t.Fatal("existing stream survived")
	}
	if c, err := net.DialTimeout("tcp", active, time.Second); err == nil {
		c.Close()
		t.Fatal("listener survived")
	}
	resumed := next()
	if resumed == "" || issued.Load() != 2 {
		t.Fatal("session not renewed", issued.Load())
	}
	dialer, err = proxy.SOCKS5("tcp", resumed, nil, &net.Dialer{Timeout: 3 * time.Second})
	if err != nil {
		t.Fatal(err)
	}
	restored := open()
	defer restored.Close()
	restored.SetDeadline(time.Now().Add(3 * time.Second))
	if _, err := restored.Write([]byte("restored")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 8)
	if _, err := io.ReadFull(restored, buf); err != nil || string(buf) != "restored" {
		t.Fatal("renewed stream", err)
	}
}
