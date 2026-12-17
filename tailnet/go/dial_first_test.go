package libtailnet

import (
	"context"
	"errors"
	"net"
	"os"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
)

// closeCounter is one end of a pipe that counts its Close calls.
type closeCounter struct {
	net.Conn
	closed *atomic.Int32
}

func (c closeCounter) Close() error {
	c.closed.Add(1)
	return c.Conn.Close()
}

func pipeConn(closed *atomic.Int32) net.Conn {
	a, b := net.Pipe()
	go func() { b.Close() }()
	return closeCounter{a, closed}
}

var errRefused = &net.OpError{Op: "dial", Net: "tcp", Err: os.NewSyscallError("connect", syscall.ECONNREFUSED)}

func TestDialFirstMovesOnFromAnAddressThatHangs(t *testing.T) {
	var closed atomic.Int32
	hung := make(chan error, 1)
	start := time.Now()
	conn, err := dialFirst(context.Background(), []string{"hangs", "answers"}, func(ctx context.Context, addr string) (net.Conn, error) {
		if addr == "hangs" {
			<-ctx.Done()
			hung <- ctx.Err()
			return nil, ctx.Err()
		}
		return pipeConn(&closed), nil
	})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if took := time.Since(start); took < sshDialStagger || took > sshDialStagger+time.Second {
		t.Errorf("connected after %v", took)
	}
	select {
	case <-hung:
	case <-time.After(5 * time.Second):
		t.Error("the dial that hangs was not cancelled")
	}
}

func TestDialFirstTriesTheNextAddressAtOnceWhenOneFails(t *testing.T) {
	var closed atomic.Int32
	start := time.Now()
	conn, err := dialFirst(context.Background(), []string{"refuses", "answers"}, func(ctx context.Context, addr string) (net.Conn, error) {
		if addr == "refuses" {
			return nil, errRefused
		}
		return pipeConn(&closed), nil
	})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if took := time.Since(start); took >= sshDialStagger {
		t.Errorf("waited %v for the second address", took)
	}
}

func TestDialFirstClosesAConnectionThatComesLate(t *testing.T) {
	var closed atomic.Int32
	conn, err := dialFirst(context.Background(), []string{"slow", "fast"}, func(ctx context.Context, addr string) (net.Conn, error) {
		if addr == "slow" {
			// A dial that connects after it was cancelled.
			<-ctx.Done()
			return pipeConn(&closed), nil
		}
		return pipeConn(&closed), nil
	})
	if err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(5 * time.Second)
	for closed.Load() == 0 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if closed.Load() != 1 {
		t.Errorf("%d connections closed, want the late one", closed.Load())
	}
	conn.Close()
}

func TestDialFirstSaysRefusedWhenAnyAddressRefused(t *testing.T) {
	unreachable := errors.New("no route to host")
	fail := func(errs map[string]error) error {
		_, err := dialFirst(context.Background(), []string{"a", "b"}, func(_ context.Context, addr string) (net.Conn, error) {
			return nil, errs[addr]
		})
		return err
	}
	for _, errs := range []map[string]error{
		{"a": errRefused, "b": unreachable},
		{"a": unreachable, "b": errRefused},
	} {
		if err := fail(errs); err == nil || !strings.HasPrefix(err.Error(), sshErrRefused) {
			t.Errorf("%v: got %v", errs, err)
		}
	}
	if err := fail(map[string]error{"a": unreachable, "b": unreachable}); err == nil || !strings.HasPrefix(err.Error(), errUnreachable) {
		t.Errorf("both unreachable: got %v", err)
	}
	if err := fail(map[string]error{"a": unreachable, "b": context.DeadlineExceeded}); err == nil || !strings.HasPrefix(err.Error(), errTimeout) {
		t.Errorf("the last timed out: got %v", err)
	}
	if _, err := dialFirst(context.Background(), nil, nil); err == nil || !strings.HasPrefix(err.Error(), errUnreachable) {
		t.Errorf("no address: got %v", err)
	}
}
