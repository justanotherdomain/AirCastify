// aircastify-torrent <magnet link or .torrent file> <cache folder>
//
// Prints one line of JSON describing the video files, then serves them on
// 127.0.0.1, downloading only what is read. Exits when stdin closes, so it
// never outlives the app.
package main

import (
	"crypto/rand"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"os"
	"path"
	"strings"
	"time"

	"github.com/anacrolix/torrent"
)

type video struct {
	URL  string `json:"url"`
	Name string `json:"name"`
	Size int64  `json:"size"`
}

var videoTypes = map[string]bool{
	".mkv": true, ".mp4": true, ".m4v": true, ".mov": true, ".avi": true, ".ts": true, ".m2ts": true, ".webm": true, ".mpg": true, ".wmv": true,
}

func main() {
	if len(os.Args) != 3 {
		fail(fmt.Errorf("usage: aircastify-torrent <magnet or .torrent> <cache folder>"))
	}
	go func() {
		listen(os.Stdin)
		os.Exit(0)
	}()
	client, err := torrent.NewClient(config(os.Args[2]))
	if err != nil {
		fail(err)
	}
	t, err := add(client, os.Args[1])
	if err != nil {
		fail(err)
	}
	watch(t)
	<-t.GotInfo()
	videos, handler, listener, err := serve(t)
	if err != nil {
		fail(err)
	}
	json.NewEncoder(os.Stdout).Encode(videos)
	fail(http.Serve(listener, handler))
}

func fail(err error) {
	fmt.Fprintln(os.Stderr, err)
	os.Exit(1)
}

func config(folder string) *torrent.ClientConfig {
	c := torrent.NewDefaultClientConfig()
	c.DataDir = folder
	c.ListenPort = 0
	c.NoDefaultPortForwarding = true // never open ports on the user's router
	tune(c)
	return c
}

func add(client *torrent.Client, source string) (*torrent.Torrent, error) {
	if strings.HasPrefix(source, "magnet:") {
		return client.AddMagnet(source)
	}
	return client.AddTorrentFromFile(source)
}

func serve(t *torrent.Torrent) ([]video, http.Handler, net.Listener, error) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, nil, nil, err
	}
	// The random path keeps other programs and web pages from reading the files
	token := rand.Text()
	mux := http.NewServeMux()
	videos := []video{}
	for i, file := range t.Files() {
		if !videoTypes[strings.ToLower(path.Ext(file.Path()))] {
			continue
		}
		prefix := fmt.Sprintf("/%s/%d/", token, i)
		mux.HandleFunc(prefix+"status", func(w http.ResponseWriter, r *http.Request) {
			json.NewEncoder(w).Encode(map[string]int64{
				"done": file.BytesCompleted(), "size": file.Length(), "peers": int64(t.Stats().ActivePeers),
			})
		})
		mux.HandleFunc(prefix+"video", func(w http.ResponseWriter, r *http.Request) {
			reader := file.NewReader()
			defer reader.Close()
			reader.SetContext(r.Context())
			reader.SetReadahead(readahead)
			w.Header().Set("Content-Type", "application/octet-stream")
			http.ServeContent(w, r, "", time.Time{}, reader)
		})
		videos = append(videos, video{"http://" + listener.Addr().String() + prefix + "video", path.Base(file.Path()), file.Length()})
	}
	if len(videos) == 0 {
		listener.Close()
		return nil, nil, nil, fmt.Errorf("this torrent has no video files")
	}
	return videos, mux, listener, nil
}
