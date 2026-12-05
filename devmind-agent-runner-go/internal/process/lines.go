package process

import "bytes"

func NewLineWriter(line func(string)) *LineWriter { return &LineWriter{line: line} }

// Bound buffering even if the CLI produces a line without a newline.
type LineWriter struct {
	line      func(string)
	buf       []byte
	oversized bool
}

func (w *LineWriter) Write(data []byte) (int, error) {
	size := len(data)
	for len(data) > 0 {
		part, rest, newline := bytes.Cut(data, []byte("\n"))
		if !w.oversized && len(w.buf)+len(part) <= 1<<20 {
			w.buf = append(w.buf, part...)
		} else {
			w.oversized = true
		}
		if newline {
			w.Flush()
		}
		data = rest
	}
	return size, nil
}

func (w *LineWriter) Flush() {
	if w.oversized {
		w.line("[runner] CLI output line exceeded 1 MiB")
	} else if len(w.buf) > 0 {
		w.line(string(w.buf))
	}
	if cap(w.buf) > 64<<10 {
		w.buf = nil
	}
	w.buf = w.buf[:0]
	w.oversized = false
}
