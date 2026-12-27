//go:build !android && !mobile

package main

import (
	"io"

	"github.com/anacrolix/torrent"
)

const readahead = 64 << 20

func tune(*torrent.ClientConfig) {}

func watch(*torrent.Torrent) {}

func listen(input io.Reader) { io.Copy(io.Discard, input) }
