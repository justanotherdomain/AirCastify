//go:build android || mobile

// What differs on a phone. The "mobile" tag is for testing this on a computer.
package main

import (
	"bufio"
	"crypto/sha256"
	"fmt"
	"io"
	"strings"
	"sync"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/storage"
	"golang.org/x/time/rate"
)

const readahead = 32 << 20

// Fewer connections and a modest upload, to save battery and memory
func tune(c *torrent.ClientConfig) {
	c.EstablishedConnsPerTorrent = 25
	c.HalfOpenConnsPerTorrent = 10
	c.TotalHalfOpenConns = 30
	c.DisableAggressiveUpload = true
	c.UploadRateLimiter = rate.NewLimiter(256<<10, 256<<10)
	c.DefaultStorage = storage.NewFileOpts(storage.NewFileClientOpts{
		ClientBaseDir:   c.DataDir,
		FilePathMaker:   storedName,
		PieceCompletion: storage.NewMapPieceCompletion(), // the download is deleted with the session
		DisableMmap:     true,                            // Android counts mapped videos as the app's memory
	})
}

// The real name can be longer than a phone's 255 bytes, above all in Cyrillic or Hindi. The app still shows it.
func storedName(o storage.FilePathMakerOpts) string {
	return fmt.Sprintf("%x", sha256.Sum256([]byte(strings.Join(o.File.BestPath(), "/"))))
}

var control struct {
	sync.Mutex
	torrent *torrent.Torrent
	paused  bool
}

func watch(t *torrent.Torrent) {
	// Without this the library stops downloading and the video just hangs
	t.SetOnWriteChunkError(func(err error) { fail(fmt.Errorf("could not save the download: %w", err)) })
	control.Lock()
	defer control.Unlock()
	control.torrent = t
	apply()
}

// listen obeys "pause" and "resume" lines, which the app sends when the phone leaves or rejoins Wi-Fi.
func listen(input io.Reader) {
	for lines := bufio.NewScanner(input); lines.Scan(); {
		control.Lock()
		control.paused = lines.Text() == "pause"
		apply()
		control.Unlock()
	}
}

func apply() {
	t := control.torrent
	switch {
	case t == nil:
	case control.paused:
		t.DisallowDataDownload()
		t.DisallowDataUpload()
	default:
		t.AllowDataDownload()
		t.AllowDataUpload()
	}
}
