package main

import (
	"bytes"
	"io"
	"math/rand"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/bencode"
	"github.com/anacrolix/torrent/metainfo"
)

// Downloads from a web seed on this machine, so the test needs no peers or internet.
func TestServesTorrentVideo(t *testing.T) {
	seed := t.TempDir()
	data := make([]byte, 3<<20)
	rand.New(rand.NewSource(1)).Read(data)
	folder := filepath.Join(seed, "show")
	os.Mkdir(folder, 0o755)
	os.WriteFile(filepath.Join(folder, "episode.mkv"), data, 0o644)
	os.WriteFile(filepath.Join(folder, "notes.txt"), []byte("not a video"), 0o644)
	web := httptest.NewServer(http.FileServer(http.Dir(seed)))
	defer web.Close()

	info := metainfo.Info{PieceLength: 256 << 10}
	if err := info.BuildFromFilePath(folder); err != nil {
		t.Fatal(err)
	}
	encoded, err := bencode.Marshal(info)
	if err != nil {
		t.Fatal(err)
	}
	source := filepath.Join(t.TempDir(), "show.torrent")
	out, _ := os.Create(source)
	(&metainfo.MetaInfo{InfoBytes: encoded, UrlList: []string{web.URL + "/"}}).Write(out)
	out.Close()

	c := config(t.TempDir())
	c.NoDHT = true
	client, err := torrent.NewClient(c)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	added, err := add(client, source)
	if err != nil {
		t.Fatal(err)
	}
	<-added.GotInfo()
	videos, handler, listener, err := serve(added)
	if err != nil {
		t.Fatal(err)
	}
	go http.Serve(listener, handler)
	if len(videos) != 1 || videos[0].Name != "episode.mkv" || videos[0].Size != int64(len(data)) {
		t.Fatalf("videos = %+v", videos)
	}

	get := func(url, byteRange string) (int, []byte) {
		request, _ := http.NewRequest("GET", url, nil)
		if byteRange != "" {
			request.Header.Set("Range", byteRange)
		}
		response, err := http.DefaultClient.Do(request)
		if err != nil {
			t.Fatal(err)
		}
		defer response.Body.Close()
		body, _ := io.ReadAll(response.Body)
		return response.StatusCode, body
	}
	if code, body := get(videos[0].URL, "bytes=2000000-2000999"); code != 206 || !bytes.Equal(body, data[2000000:2001000]) {
		t.Fatalf("range read failed: %d, %d bytes", code, len(body))
	}
	if code, body := get(videos[0].URL, ""); code != 200 || !bytes.Equal(body, data) {
		t.Fatalf("full read failed: %d, %d bytes", code, len(body))
	}
	if code, _ := get("http://"+listener.Addr().String()+"/0/video", ""); code != 404 {
		t.Fatalf("path without token returned %d", code)
	}
	if _, body := get(strings.TrimSuffix(videos[0].URL, "video")+"status", ""); !bytes.Contains(body, []byte(`"done":3145728`)) {
		t.Fatalf("status = %s", body)
	}
}
