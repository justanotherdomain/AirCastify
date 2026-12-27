//go:build android || mobile

package main

import (
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/bencode"
	"github.com/anacrolix/torrent/metainfo"
)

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
