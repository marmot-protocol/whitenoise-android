package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/nbd-wtf/go-nostr"
)

func signed(t *testing.T, key string, kind int, tags nostr.Tags) *nostr.Event {
	t.Helper()
	event := &nostr.Event{Kind: kind, CreatedAt: nostr.Now(), Tags: tags}
	if err := event.Sign(key); err != nil {
		t.Fatal(err)
	}
	return event
}

func fixture(t *testing.T) (expectation, string) {
	key := nostr.GeneratePrivateKey()
	publisher, _ := nostr.GetPublicKey(key)
	return expectation{Publisher: publisher, App: "dev.example.app", Version: "2026.9.30", Code: "20",
		Commit: strings.Repeat("c", 40), APKSHA256: strings.Repeat("a", 64),
		CertSHA256: strings.Repeat("b", 64), Blossom: "https://cdn.example"}, key
}

func publication(t *testing.T, want expectation, key string, override map[string]string) ([]*nostr.Event, []*nostr.Event, []*nostr.Event) {
	values := map[string]string{"i": want.App, "x": want.APKSHA256, "version": want.Version,
		"version_code": want.Code, "commit": want.Commit, "apk_certificate_hash": want.CertSHA256,
		"url": want.Blossom + "/" + want.APKSHA256}
	for name, value := range override {
		values[name] = value
	}
	var assetTags nostr.Tags
	for name, value := range values {
		assetTags = append(assetTags, nostr.Tag{name, value})
	}
	asset := signed(t, key, 3063, assetTags)
	release := signed(t, key, 30063, nostr.Tags{{"d", want.App + "@" + want.Version}, {"i", want.App},
		{"version", want.Version}, {"e", asset.ID, "wss://relay.example"}})
	app := signed(t, key, 32267, nostr.Tags{{"d", want.App}})
	return []*nostr.Event{app}, []*nostr.Event{release}, []*nostr.Event{asset}
}

func TestMatchingPublicationVerifies(t *testing.T) {
	want, key := fixture(t)
	apps, releases, assets := publication(t, want, key, nil)
	got, err := checkEvents(want, apps, releases, assets)
	if err != nil {
		t.Fatal(err)
	}
	if got.Asset != assets[0].ID || got.URL != want.Blossom+"/"+want.APKSHA256 {
		t.Fatalf("unexpected receipt %+v", got)
	}
}

func TestEveryReviewedAssetPropertyIsRequired(t *testing.T) {
	want, key := fixture(t)
	for _, name := range []string{"i", "x", "version", "version_code", "commit", "apk_certificate_hash", "url"} {
		apps, releases, assets := publication(t, want, key, map[string]string{name: "different"})
		if _, err := checkEvents(want, apps, releases, assets); err == nil {
			t.Fatalf("asset with a different %s verified", name)
		}
	}
}

func TestOtherPublisherAndTamperedEventsAreRejected(t *testing.T) {
	want, key := fixture(t)
	apps, releases, assets := publication(t, want, nostr.GeneratePrivateKey(), nil)
	if _, err := checkEvents(want, apps, releases, assets); err == nil {
		t.Fatal("events from another publisher verified")
	}
	apps, releases, assets = publication(t, want, key, nil)
	assets[0].Tags = append(assets[0].Tags, nostr.Tag{"t", "tampered"})
	if _, err := checkEvents(want, apps, releases, assets); err == nil {
		t.Fatal("tampered asset verified")
	}
}

func TestReleaseMustReferenceTheAsset(t *testing.T) {
	want, key := fixture(t)
	apps, releases, assets := publication(t, want, key, nil)
	unrelated := signed(t, key, 30063, nostr.Tags{{"d", want.App + "@" + want.Version}, {"i", want.App},
		{"version", want.Version}, {"e", strings.Repeat("0", 64)}})
	unrelated.CreatedAt = releases[0].CreatedAt + 1
	if err := unrelated.Sign(key); err != nil {
		t.Fatal(err)
	}
	if _, err := checkEvents(want, apps, append(releases, unrelated), assets); err == nil {
		t.Fatal("newest release without the asset reference verified")
	}
}

func TestV2APKPathAndExactAcceptedRelease(t *testing.T) {
	want, key := fixture(t)
	apps, releases, assets := publication(t, want, key, map[string]string{"url": want.Blossom + "/" + want.APKSHA256 + ".apk"})
	want.ReleaseID = releases[0].ID
	if _, err := checkEvents(want, apps, releases, assets); err != nil {
		t.Fatal(err)
	}
	want.ReleaseID = strings.Repeat("f", 64)
	if _, err := checkEvents(want, apps, releases, assets); err == nil {
		t.Fatal("different accepted release verified")
	}
	for _, url := range []string{"https://other.example/" + want.APKSHA256 + ".apk", want.Blossom + "/" + want.APKSHA256 + ".apk?redirect=1"} {
		apps, releases, assets = publication(t, want, key, map[string]string{"url": url})
		want.ReleaseID = ""
		if _, err := checkEvents(want, apps, releases, assets); err == nil {
			t.Fatal("unapproved URL verified")
		}
	}
}

func TestRelayMustFinishWithEOSE(t *testing.T) {
	for _, frame := range []string{"EOSE", "CLOSED", "disconnect"} {
		t.Run(frame, func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				conn, err := websocket.Accept(w, r, nil)
				if err != nil {
					return
				}
				defer conn.CloseNow()
				ctx, cancel := context.WithTimeout(context.Background(), time.Second)
				defer cancel()
				if _, _, err := conn.Read(ctx); err != nil {
					return
				}
				if frame == "disconnect" {
					return
				}
				raw, _ := json.Marshal([]any{frame, "readback"})
				_ = conn.Write(ctx, websocket.MessageText, raw)
			}))
			defer server.Close()
			_, err := query(strings.Replace(server.URL, "http://", "ws://", 1), nostr.Filter{Kinds: []int{3063}})
			if (err == nil) != (frame == "EOSE") {
				t.Fatalf("query %s: %v", frame, err)
			}
		})
	}
}

func TestBlobRequiresExactSizeHashAndRejectsUnapprovedRedirect(t *testing.T) {
	data := []byte("reviewed bytes")
	hash := sha256.Sum256(data)
	expected := hex.EncodeToString(hash[:])
	for _, mode := range []string{"match", "oversize", "corrupt", "redirect"} {
		t.Run(mode, func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				switch mode {
				case "redirect":
					http.Redirect(w, r, "https://unapproved.example", 302)
				case "oversize":
					_, _ = w.Write(append(data, 'x'))
				case "corrupt":
					_, _ = w.Write([]byte(strings.Repeat("x", len(data))))
				default:
					_, _ = w.Write(data)
				}
			}))
			defer server.Close()
			err := checkBlob(http.DefaultTransport, server.URL, expected, int64(len(data)))
			if (err == nil) != (mode == "match") {
				t.Fatalf("blob %s: %v", mode, err)
			}
		})
	}
}

type blobTransport func(*http.Request) *http.Response

func (f blobTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	return f(req), nil
}

func TestBlobRedirectIsBoundToReviewedAPK(t *testing.T) {
	const data = "reviewed bytes"
	digest := sha256.Sum256([]byte(data))
	hash := hex.EncodeToString(digest[:])
	legacy := "https://cdn.zapstore.dev/" + hash
	source := legacy + ".apk"
	target := "https://zsapk.b-cdn.net/blobs/" + hash + ".apk"
	redirect := func(status int, locations ...string) *http.Response {
		return &http.Response{StatusCode: status, Header: http.Header{"Location": locations}, Body: http.NoBody}
	}
	download := func(body string) *http.Response {
		return &http.Response{StatusCode: http.StatusOK, Body: io.NopCloser(strings.NewReader(body))}
	}
	for _, tc := range []struct {
		name, from    string
		first, second *http.Response // nil second means the target must never be contacted.
		ok            bool
	}{
		{"v2", source, redirect(307, target), download(data), true},
		{"legacy", legacy, redirect(307, target), download(data), true},
		{"other origin", "https://other.example/" + hash, redirect(307, target), nil, false},
		{"wrong status", source, redirect(302, target), nil, false},
		{"other host", source, redirect(307, strings.Replace(target, ".net/", ".net.example/", 1)), nil, false},
		{"insecure", source, redirect(307, strings.Replace(target, "https:", "http:", 1)), nil, false},
		{"wrong hash", source, redirect(307, strings.Replace(target, hash, strings.Repeat("a", 64), 1)), nil, false},
		{"query", source, redirect(307, target+"?extra"), nil, false},
		{"fragment", source, redirect(307, target+"#fragment"), nil, false},
		{"credentials", source, redirect(307, strings.Replace(target, "://", "://user@", 1)), nil, false},
		{"other path", source, redirect(307, strings.Replace(target, "/blobs/", "/", 1)), nil, false},
		{"ambiguous", source, redirect(307, target, "https://other.example"), nil, false},
		{"another hop", source, redirect(307, target), redirect(307, target), false},
		{"corrupt", source, redirect(307, target), download(strings.Repeat("x", len(data))), false},
		{"oversize", source, redirect(307, target), download(data + "x"), false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			requests := 0
			transport := blobTransport(func(req *http.Request) *http.Response {
				requests++
				if requests == 1 && req.URL.String() == tc.from {
					return tc.first
				}
				if requests != 2 || tc.second == nil || req.URL.String() != target {
					t.Fatalf("unexpected request %d to %s", requests, req.URL)
				}
				return tc.second
			})
			err := checkBlob(transport, tc.from, hash, int64(len(data)))
			if (err == nil) != tc.ok || (requests == 2) != (tc.second != nil) {
				t.Fatalf("got %d requests, error %v", requests, err)
			}
		})
	}
}
