package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
)

func privateTestDir(t *testing.T) string {
	t.Helper()
	dir := filepath.Join(t.TempDir(), "private")
	if err := os.Mkdir(dir, 0700); err != nil {
		t.Fatal(err)
	}
	return dir
}

func unexpectedStart(t *testing.T) func(string, string) (<-chan error, error) {
	t.Helper()
	return func(string, string) (<-chan error, error) {
		t.Error("unexpected server start")
		return nil, errors.New("unexpected start")
	}
}

func TestHerdrAbsent(t *testing.T) {
	for _, e := range []error{syscall.ENOENT, syscall.ECONNREFUSED, &net.OpError{Err: syscall.ENOENT}} {
		if !herdrAbsent(e) {
			t.Fatal(e)
		}
	}
	for _, e := range []error{nil, syscall.EACCES, syscall.ETIMEDOUT, io.EOF, errors.New("ENOENT"), &rpcError{code: "denied", message: "no"}} {
		if herdrAbsent(e) {
			t.Fatal(e)
		}
	}
}

func TestBootstrapExistingNeedsNoFiles(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "never-created")
	if err := bootstrapHerdr(context.Background(), "socket", dir, func() error { return nil }, unexpectedStart(t)); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(dir); !errors.Is(err, os.ErrNotExist) {
		t.Fatal(err)
	}
}

func TestBootstrapDoesNotRestartUnhealthyServer(t *testing.T) {
	for _, err := range []error{syscall.EACCES, syscall.ETIMEDOUT, io.EOF, &rpcError{code: "unsupported", message: "old version"}} {
		t.Run(fmt.Sprint(err), func(t *testing.T) {
			got := bootstrapHerdr(context.Background(), "socket", t.TempDir(), func() error { return err }, unexpectedStart(t))
			if got == nil || !strings.Contains(got.Error(), "not restarted") {
				t.Fatal(got)
			}
		})
	}
}

func TestBootstrapStartsOnceAndWaitsForReadiness(t *testing.T) {
	var probes, starts int
	err := bootstrapHerdr(context.Background(), "chosen.sock", privateTestDir(t), func() error {
		probes++
		if probes >= 5 {
			return nil
		}
		return syscall.ENOENT
	}, func(socket, log string) (<-chan error, error) {
		starts++
		if socket != "chosen.sock" || !strings.HasSuffix(log, "-startup.log") {
			t.Error(socket, log)
		}
		return make(chan error), nil
	})
	if err != nil || starts != 1 || probes != 5 {
		t.Fatal(err, starts, probes)
	}
}

func TestBootstrapRechecksUnderLock(t *testing.T) {
	n := 0
	err := bootstrapHerdr(context.Background(), "socket", privateTestDir(t), func() error {
		n++
		if n == 1 {
			return syscall.ENOENT
		}
		return nil
	}, unexpectedStart(t))
	if err != nil || n != 2 {
		t.Fatal(err, n)
	}
}

func TestBootstrapConcurrentConnectionsStartOnce(t *testing.T) {
	var ready atomic.Bool
	var starts atomic.Int32
	dir := privateTestDir(t)
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
			defer cancel()
			err := bootstrapHerdr(ctx, "socket", dir, func() error {
				if ready.Load() {
					return nil
				}
				return syscall.ECONNREFUSED
			}, func(string, string) (<-chan error, error) {
				starts.Add(1)
				time.AfterFunc(150*time.Millisecond, func() { ready.Store(true) })
				return make(chan error), nil
			})
			if err != nil {
				t.Error(err)
			}
		}()
	}
	wg.Wait()
	if starts.Load() != 1 {
		t.Fatal(starts.Load())
	}
}

func TestBootstrapStartError(t *testing.T) {
	want := errors.New("missing executable")
	err := bootstrapHerdr(context.Background(), "socket", privateTestDir(t), func() error { return syscall.ENOENT }, func(string, string) (<-chan error, error) { return nil, want })
	if !errors.Is(err, want) {
		t.Fatal(err)
	}
}

func TestBootstrapExitAndTimeout(t *testing.T) {
	for _, exited := range []bool{true, false} {
		t.Run(fmt.Sprint(exited), func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 150*time.Millisecond)
			defer cancel()
			done := make(chan error, 1)
			if exited {
				done <- errors.New("bad config")
			}
			starts := 0
			err := bootstrapHerdr(ctx, "socket", privateTestDir(t), func() error { return syscall.ENOENT }, func(string, string) (<-chan error, error) { starts++; return done, nil })
			want := "herdr_start_timeout"
			if exited {
				want = "herdr_start_failed"
			}
			if err == nil || !strings.Contains(err.Error(), want) || starts != 1 {
				t.Fatal(err, starts)
			}
		})
	}
}

func TestBootstrapCancelledBeforeStart(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	err := bootstrapHerdr(ctx, "socket", t.TempDir(), func() error { return syscall.ENOENT }, unexpectedStart(t))
	if !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
}

func TestBootstrapLockTimeout(t *testing.T) {
	dir := privateTestDir(t)
	entered := make(chan struct{})
	release := make(chan struct{})
	finished := make(chan struct{})
	go func() {
		defer close(finished)
		_ = bootstrapHerdr(context.Background(), "socket", dir, func() error { return syscall.ENOENT }, func(string, string) (<-chan error, error) {
			close(entered)
			<-release
			return nil, errors.New("test complete")
		})
	}()
	select {
	case <-entered:
	case <-finished:
		t.Fatal("first connection did not acquire the startup lock")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 150*time.Millisecond)
	defer cancel()
	err := bootstrapHerdr(ctx, "socket", dir, func() error { return syscall.ENOENT }, unexpectedStart(t))
	close(release)
	<-finished
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatal(err)
	}
}

func TestBootstrapRejectsUnsafeDirectoryAndFiles(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "dir")
	if err := os.Mkdir(dir, 0700); err != nil {
		t.Fatal(err)
	}
	link := filepath.Join(root, "link")
	os.Symlink(dir, link)
	if err := bootstrapDirectory(link); err == nil {
		t.Fatal("directory symlink accepted")
	}
	os.Chmod(dir, 0755)
	if err := bootstrapDirectory(dir); err == nil {
		t.Fatal("public directory accepted")
	}
	target := filepath.Join(root, "target")
	os.WriteFile(target, []byte("preserved"), 0600)
	os.Symlink(target, filepath.Join(root, "symlink"))
	os.Link(target, filepath.Join(root, "hardlink"))
	os.Mkdir(filepath.Join(root, "directory"), 0700)
	os.WriteFile(filepath.Join(root, "public"), nil, 0644)
	syscall.Mkfifo(filepath.Join(root, "fifo"), 0600)
	for _, name := range []string{"symlink", "hardlink", "directory", "public", "fifo"} {
		if f, err := privateBootstrapFile(filepath.Join(root, name)); err == nil {
			f.Close()
			t.Error(name + " accepted")
		}
	}
	data, _ := os.ReadFile(target)
	if string(data) != "preserved" {
		t.Fatal(string(data))
	}
}

func TestProbeHerdrRejectsInvalidSnapshot(t *testing.T) {
	socket := fakeSocket(t, "invalid.sock", func(obj) obj { return obj{"result": obj{"pong": true}} })
	if err := probeHerdr(socket); err == nil {
		t.Fatal("invalid snapshot accepted")
	}
}

func TestHelloBootstrapErrorIsReturned(t *testing.T) {
	r := fixture(t)
	calls := 0
	r.bootstrap = func() error { calls++; return errors.New("herdr_not_installed") }
	_, err := r.handle(obj{"method": "hello", "params": obj{"protocol": float64(1)}})
	if err == nil || err.Error() != "herdr_not_installed" || calls != 1 {
		t.Fatal(err, calls)
	}
	_, _ = r.handle(obj{"method": "hello", "params": obj{"protocol": float64(2)}})
	if calls != 1 {
		t.Fatal("invalid protocol triggered startup")
	}
}

func TestStartHerdrMissingExecutable(t *testing.T) {
	t.Setenv("PATH", t.TempDir())
	_, err := startHerdr("socket", filepath.Join(t.TempDir(), "log"))
	if err == nil || !strings.Contains(err.Error(), "herdr_not_installed") {
		t.Fatal(err)
	}
}
