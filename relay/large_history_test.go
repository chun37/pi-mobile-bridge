package main

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestHistoryRPCAcceptsMoreThan24MiBWithoutTruncation(t *testing.T) {
	text := strings.Repeat("日本語😀\"\\\n", 128*1024)
	entries := []any{}
	for n := 0; n < 16; n++ {
		entries = append(entries, obj{"entryId": n, "message": obj{"role": "toolResult", "content": text}})
	}
	payload := obj{"entries": entries, "leafId": "last", "seq": 42}
	raw, err := json.Marshal(payload)
	if err != nil || len(raw) <= maxFrame {
		t.Fatalf("fixture too small: %d: %v", len(raw), err)
	}
	t.Logf("history JSON bytes=%d", len(raw))
	socket := fakeSocket(t, "large.sock", func(q obj) obj { return obj{"result": payload} })
	received, err := rpc(socket, "history", obj{})
	if err != nil {
		t.Fatal(err)
	}
	actual := array(received["entries"])
	if len(actual) != len(entries) || received["leafId"] != "last" || received["seq"] != float64(42) {
		t.Fatal("history metadata lost")
	}
	for n, entry := range actual {
		if str(object(object(entry)["message"])["content"]) != text || object(entry)["entryId"] != float64(n) {
			t.Fatalf("entry %d changed", n)
		}
	}
}

func TestOrdinaryRPCStillRejectsOversizedFrames(t *testing.T) {
	payload := strings.Repeat("x", maxFrame+1)
	socket := fakeSocket(t, "large.sock", func(q obj) obj { return obj{"result": obj{"text": payload}} })
	_, err := rpc(socket, "info", obj{})
	if err == nil || !strings.Contains(err.Error(), "token too long") {
		t.Fatalf("expected bounded info RPC, got %v", err)
	}
}

func TestLargeHistoryTraversesOpenAndRun(t *testing.T) {
	r := fixture(t)
	text := strings.Repeat("x", 1024*1024)
	entries := []any{}
	for n := 0; n < 28; n++ {
		entries = append(entries, obj{"entryId": n, "text": text})
	}
	socket := fakeSocket(t, "large.sock", func(q obj) obj {
		switch q["method"] {
		case "info":
			return obj{"result": obj{"paneId": "w1:p1", "sessionId": "large", "instanceId": "one", "idle": true}}
		case "subscribe":
			return obj{"result": obj{"seq": 0}}
		case "history":
			return obj{"result": obj{"entries": entries, "leafId": "last", "seq": 0,
				"info": obj{"sessionId": "large", "instanceId": "one"}}}
		}
		return obj{"error": obj{"code": "unsupported", "message": "unsupported"}}
	})
	// Discover the synthetic bridge, not any real user's Pi.
	r.dir = strings.TrimSuffix(socket, "/large.sock")
	var out strings.Builder
	request := "{\"id\":\"large-open\",\"method\":\"session.open\",\"params\":{\"sessionKey\":\"w1:p1\"}}\n"
	if err := run(strings.NewReader(request), &out, r.herdr, r.dir); err != nil {
		t.Fatal(err)
	}
	dec := json.NewDecoder(strings.NewReader(out.String()))
	for dec.More() {
		var packet obj
		if err := dec.Decode(&packet); err != nil {
			t.Fatal(err)
		}
		if packet["id"] != "large-open" {
			continue
		}
		if packet["error"] != nil {
			t.Fatal(packet["error"])
		}
		history := object(packet["result"])
		if len(array(history["entries"])) != 28 || history["leafId"] != "last" {
			t.Fatal("incomplete session.open")
		}
		return
	}
	t.Fatal("session.open response missing")
}
