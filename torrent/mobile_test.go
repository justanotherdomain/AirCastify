//go:build android || mobile

package main

import (
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/bencode"
	"github.com/anacrolix/torrent/metainfo"
)

func TestOpensLongNames(t *testing.T) {
	// 254 bytes, the longest that any disk here takes, but too long once ".part" is added
	name := strings.Repeat("я", 125) + ".mkv"
	bodies := map[string]string{name: "a video", "second.mkv": "another video"}
	for _, folder := range []string{"", "Сериал"} {
		seed := t.TempDir()
		root := filepath.Join(seed, folder)
		os.MkdirAll(root, 0o755)
		if err := os.WriteFile(filepath.Join(root, name), []byte(bodies[name]), 0o644); err != nil {
			t.Fatal(err)
		}
		source := root
		if folder == "" {
			source = filepath.Join(root, name)
		} else {
			os.WriteFile(filepath.Join(root, "second.mkv"), []byte(bodies["second.mkv"]), 0o644)
		}
		web := httptest.NewServer(http.FileServer(http.Dir(seed)))
		defer web.Close()
		info := metainfo.Info{PieceLength: 256 << 10}
		if err := info.BuildFromFilePath(source); err != nil {
			t.Fatal(err)
		}
		encoded, _ := bencode.Marshal(info)
		c := config(t.TempDir())
		c.NoDHT = true
		client, err := torrent.NewClient(c)
		if err != nil {
			t.Fatal(err)
		}
		defer client.Close()
		address := web.URL + "/"
		if folder == "" {
			address += url.PathEscape(name)
		}
		added, err := client.AddTorrent(&metainfo.MetaInfo{InfoBytes: encoded, UrlList: []string{address}})
		if err != nil {
			t.Fatal(err)
		}
		videos, handler, listener, err := serve(added)
		if err != nil {
			t.Fatal(err)
		}
		go http.Serve(listener, handler)
		for _, video := range videos {
			response, err := (&http.Client{Timeout: 20 * time.Second}).Get(video.URL)
			if err != nil {
				t.Fatal(err)
			}
			body, _ := io.ReadAll(response.Body)
			if want := bodies[video.Name]; want == "" || string(body) != want {
				t.Fatalf("%q has %q", video.Name, body)
			}
		}
	}
}

func TestPausesOnMobileData(t *testing.T) {
	seed := t.TempDir()
	os.WriteFile(filepath.Join(seed, "film.mkv"), make([]byte, 3<<20), 0o644)
	web := httptest.NewServer(http.FileServer(http.Dir(seed)))
	defer web.Close()
	info := metainfo.Info{PieceLength: 256 << 10}
	if err := info.BuildFromFilePath(filepath.Join(seed, "film.mkv")); err != nil {
		t.Fatal(err)
	}
	encoded, _ := bencode.Marshal(info)
	c := config(t.TempDir())
	c.NoDHT = true
	client, err := torrent.NewClient(c)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()

	input, commands := io.Pipe()
	defer commands.Close()
	go listen(input)
	io.WriteString(commands, "pause\n")
	io.WriteString(commands, "pause\n") // the first one has been obeyed once this is read
	added, err := client.AddTorrent(&metainfo.MetaInfo{InfoBytes: encoded, UrlList: []string{web.URL + "/"}})
	if err != nil {
		t.Fatal(err)
	}
	watch(added)
	added.DownloadAll()
	time.Sleep(time.Second)
	if done := added.BytesCompleted(); done != 0 {
		t.Fatalf("downloaded %d bytes while paused", done)
	}
	io.WriteString(commands, "resume\n")
	for deadline := time.Now().Add(20 * time.Second); added.BytesCompleted() != 3<<20; time.Sleep(50 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("downloaded only %d bytes after resuming", added.BytesCompleted())
		}
	}
}
