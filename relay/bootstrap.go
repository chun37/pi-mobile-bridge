package main

import (
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

const herdrStartTimeout = 10 * time.Second

// Only an absent listener permits startup. Permission, RPC, protocol and timeout
// errors must never cause a second server to be launched.
func herdrAbsent(err error) bool {
	return errors.Is(err, syscall.ENOENT) || errors.Is(err, syscall.ECONNREFUSED)
}

func probeHerdr(socket string) error {
	result, err := rpcWithTimeout(socket, "session.snapshot", obj{}, 500*time.Millisecond)
	if err != nil {
		return err
	}
	if _, ok := result["snapshot"].(map[string]any); !ok {
		return errors.New("invalid herdr snapshot")
	}
	return nil
}

// A private, non-symlink directory and no-follow files keep startup logs and locks
// from redirecting writes. Lock files are never unlinked (waiters share the inode).
func bootstrapDirectory(dir string) error {
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	st, err := os.Lstat(dir)
	if err != nil {
		return err
	}
	stat, ok := st.Sys().(*syscall.Stat_t)
	if !ok || !st.IsDir() || stat.Uid != uint32(os.Getuid()) || st.Mode().Perm()&0077 != 0 {
		return errors.New("unsafe_bridge_directory")
	}
	return nil
}

func privateBootstrapFile(path string) (*os.File, error) {
	fd, err := syscall.Open(path, syscall.O_WRONLY|syscall.O_CREAT|syscall.O_APPEND|syscall.O_NOFOLLOW|syscall.O_CLOEXEC|syscall.O_NONBLOCK, 0600)
	if err != nil {
		return nil, err
	}
	f := os.NewFile(uintptr(fd), path)
	st, err := f.Stat()
	if err == nil {
		stat, ok := st.Sys().(*syscall.Stat_t)
		if !ok || !st.Mode().IsRegular() || stat.Uid != uint32(os.Getuid()) || stat.Nlink != 1 || st.Mode().Perm()&0077 != 0 {
			err = errors.New("unsafe_bootstrap_file")
		}
	}
	if err != nil {
		f.Close()
		return nil, err
	}
	return f, nil
}

func waitBootstrap(ctx context.Context) error {
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-time.After(100 * time.Millisecond):
		return nil
	}
}

// startHerdr deliberately does not use CommandContext: the server belongs to the
// user, not to this SSH connection. No inherited SSH pipes or controlling TTY.
func startHerdr(socket, logPath string) (<-chan error, error) {
	executable, err := exec.LookPath("herdr")
	if err != nil {
		return nil, errors.New("herdr_not_installed: install herdr on the remote machine")
	}
	log, err := privateBootstrapFile(logPath)
	if err != nil {
		return nil, err
	}
	defer log.Close()
	cmd := exec.Command(executable, "server")
	for _, value := range os.Environ() {
		key := strings.SplitN(value, "=", 2)[0]
		switch key {
		case "HERDR_SOCKET_PATH", "HERDR_ENV", "HERDR_PANE_ID", "HERDR_TAB_ID", "HERDR_WORKSPACE_ID":
			continue
		}
		cmd.Env = append(cmd.Env, value)
	}
	cmd.Env = append(cmd.Env, "HERDR_SOCKET_PATH="+socket)
	cmd.Stdout, cmd.Stderr = log, log
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	if err := cmd.Start(); err != nil {
		return nil, fmt.Errorf("herdr_start_failed: %w", err)
	}
	done := make(chan error, 1)
	go func() { done <- cmd.Wait() }()
	return done, nil
}

func ensureHerdr(ctx context.Context, socket, dir string) error {
	return bootstrapHerdr(ctx, socket, dir, func() error { return probeHerdr(socket) }, startHerdr)
}

func bootstrapHerdr(ctx context.Context, socket, dir string, probe func() error, start func(string, string) (<-chan error, error)) error {
	if err := probe(); err == nil {
		return nil
	} else if !herdrAbsent(err) {
		return fmt.Errorf("herdr_unavailable (not restarted): %w", err)
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	if err := bootstrapDirectory(dir); err != nil {
		return err
	}
	hash := fmt.Sprintf("%x", sha256.Sum256([]byte(filepath.Clean(socket))))[:16]
	lock, err := privateBootstrapFile(filepath.Join(dir, "herdr-"+hash+".lock"))
	if err != nil {
		return err
	}
	defer lock.Close()
	for {
		err = syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB)
		if err == nil {
			break
		}
		if !errors.Is(err, syscall.EWOULDBLOCK) {
			return err
		}
		if err := waitBootstrap(ctx); err != nil {
			return fmt.Errorf("herdr_start_timeout: %w", err)
		}
	}
	defer syscall.Flock(int(lock.Fd()), syscall.LOCK_UN)
	// Another connection may have started it while we waited for the lock.
	if err := probe(); err == nil {
		return nil
	} else if !herdrAbsent(err) {
		return fmt.Errorf("herdr_unavailable (not restarted): %w", err)
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	logPath := filepath.Join(dir, "herdr-"+hash+"-startup.log")
	done, err := start(socket, logPath)
	if err != nil {
		return err
	}
	for {
		err := probe()
		if err == nil {
			return nil
		}
		// The process may be bound but not yet accepting RPCs. Never relaunch it.
		select {
		case exit := <-done:
			if err := probe(); err == nil {
				return nil
			}
			return fmt.Errorf("herdr_start_failed: server exited (%v); see %s", exit, logPath)
		default:
		}
		if err := waitBootstrap(ctx); err != nil {
			return fmt.Errorf("herdr_start_timeout: %w; see %s", err, logPath)
		}
	}
}
