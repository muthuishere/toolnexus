package freehand

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"

	tn "github.com/muthuishere/toolnexus/golang"
)

// blobExt is the file extension a blob of mime gets.
func blobExt(mime string) string {
	switch strings.ToLower(mime) {
	case "image/png":
		return "png"
	case "image/jpeg", "image/jpg":
		return "jpg"
	case "image/gif":
		return "gif"
	case "image/webp":
		return "webp"
	case "application/pdf":
		return "pdf"
	case "audio/wav", "audio/x-wav", "audio/wave":
		return "wav"
	case "audio/mpeg", "audio/mp3":
		return "mp3"
	case "text/plain":
		return "txt"
	}
	return "bin"
}

// saveBlob stores data under blobs/<sha256>.<ext> and returns the stored part.
func (st *runState) saveBlob(kind, mime, name string, data []byte) (Part, error) {
	sum := sha256.Sum256(data)
	blob := hex.EncodeToString(sum[:]) + "." + blobExt(mime)
	dir := filepath.Join(st.dir, "blobs")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return Part{}, err
	}
	p := filepath.Join(dir, blob)
	if _, err := os.Stat(p); err != nil {
		if err := writeAtomic(p, data); err != nil {
			return Part{}, err
		}
	}
	return Part{Type: kind, MimeType: mime, Name: name, Blob: blob, Bytes: int64(len(data))}, nil
}

func readBlob(dir, blob string) ([]byte, error) {
	if blob != filepath.Base(blob) || strings.HasPrefix(blob, ".") {
		return nil, fmt.Errorf("bad blob name")
	}
	return os.ReadFile(filepath.Join(dir, "blobs", blob))
}

func isRemoteURL(u string) bool {
	l := strings.ToLower(u)
	return strings.HasPrefix(l, "http://") || strings.HasPrefix(l, "https://")
}

// storePart converts a §1B part to a transcript part: text stays text, inline
// data becomes a blob, a remote URL is kept.
func (st *runState) storePart(cp tn.ContentPart) Part {
	if cp.Type == tn.PartText || cp.Type == "" {
		return Part{Type: "text", Text: cp.Text}
	}
	data, mime := []byte(nil), cp.MimeType
	switch {
	case cp.Data != "":
		b, err := base64.StdEncoding.DecodeString(cp.Data)
		if err != nil {
			return Part{Type: "text", Text: fmt.Sprintf("[%s not stored: bad base64]", cp.Type)}
		}
		data = b
	case strings.HasPrefix(cp.URL, "data:"):
		meta, payload, _ := strings.Cut(cp.URL[5:], ",")
		if m, _, _ := strings.Cut(meta, ";"); m != "" && mime == "" {
			mime = m
		}
		b, err := base64.StdEncoding.DecodeString(payload)
		if err != nil {
			return Part{Type: "text", Text: fmt.Sprintf("[%s not stored: bad data URL]", cp.Type)}
		}
		data = b
	default:
		return Part{Type: cp.Type, MimeType: mime, Name: cp.Name, URL: cp.URL}
	}
	p, err := st.saveBlob(cp.Type, mime, cp.Name, data)
	if err != nil {
		return Part{Type: "text", Text: fmt.Sprintf("[%s not stored: %v]", cp.Type, err)}
	}
	return p
}

// saveToolParts stores a bridged tool's non-text parts and returns one
// announcement line per part, for tn-tool's output.
func (st *runState) saveToolParts(parts []tn.ContentPart) []string {
	st.mu.Lock()
	defer st.mu.Unlock()
	var lines []string
	for _, cp := range parts {
		if cp.Type == tn.PartText || cp.Type == "" {
			continue
		}
		p := st.storePart(cp)
		if p.Blob == "" {
			if p.URL != "" {
				lines = append(lines, fmt.Sprintf("[%s at %s %s]", cp.Type, p.URL, cp.MimeType))
			} else {
				lines = append(lines, p.Text)
			}
			continue
		}
		lines = append(lines, fmt.Sprintf("[%s saved: %s %s %d bytes; add it to transcript.json to view it]",
			p.Type, filepath.Join(st.dir, "blobs", p.Blob), p.MimeType, p.Bytes))
	}
	return lines
}

// imageMime sniffs png, jpeg, gif and webp by their magic bytes.
func imageMime(head []byte) string {
	switch {
	case bytes.HasPrefix(head, []byte("\x89PNG\r\n\x1a\n")):
		return "image/png"
	case bytes.HasPrefix(head, []byte{0xFF, 0xD8, 0xFF}):
		return "image/jpeg"
	case bytes.HasPrefix(head, []byte("GIF87a")), bytes.HasPrefix(head, []byte("GIF89a")):
		return "image/gif"
	case len(head) >= 12 && bytes.Equal(head[:4], []byte("RIFF")) && bytes.Equal(head[8:12], []byte("WEBP")):
		return "image/webp"
	}
	return ""
}

// allowedRoots are the folders an image the model adds may live in.
func (st *runState) allowedRoots() []string {
	var out []string
	for _, r := range []string{st.a.workDir(), st.dir, os.TempDir(), "/tmp"} {
		if r == "" {
			continue
		}
		if rr, err := filepath.EvalSymlinks(r); err == nil {
			out = append(out, rr)
		}
	}
	return out
}

func within(p, root string) bool {
	rel, err := filepath.Rel(root, p)
	return err == nil && rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator)) && !filepath.IsAbs(rel)
}

// loadImage loads an input-form image part, or says why it cannot.
func (st *runState) loadImage(url string) (Part, string) {
	p := strings.TrimPrefix(url, "file://")
	if !filepath.IsAbs(p) {
		p = filepath.Join(st.a.workDir(), p)
	}
	real, err := filepath.EvalSymlinks(p)
	if err != nil {
		return Part{}, "not found"
	}
	fi, err := os.Stat(real)
	if err != nil {
		return Part{}, "not found"
	}
	if !fi.Mode().IsRegular() {
		return Part{}, "not a regular file"
	}
	ok := false
	for _, r := range st.allowedRoots() {
		if within(real, r) {
			ok = true
			break
		}
	}
	if !ok {
		return Part{}, "outside allowed folders"
	}
	max := st.a.o.ImageMaxBytes
	if max <= 0 {
		max = DefaultImageMaxBytes
	}
	if fi.Size() > max {
		return Part{}, "too large"
	}
	f, err := os.Open(real)
	if err != nil {
		return Part{}, "not found"
	}
	data, err := io.ReadAll(io.LimitReader(f, max+1))
	f.Close()
	if err != nil {
		return Part{}, "not found"
	}
	mime := imageMime(data)
	if mime == "" {
		return Part{}, "not an image"
	}
	part, err := st.saveBlob("image", mime, filepath.Base(real), data)
	if err != nil {
		return Part{}, "not found"
	}
	return part, ""
}

// loadInputParts rewrites every input-form image part of an edited transcript to
// the stored form, or to the text [image not attached: REASON].
func (st *runState) loadInputParts(items []Item) {
	for i := range items {
		for j, p := range items[i].Parts {
			if p.Blob != "" || p.URL == "" || isRemoteURL(p.URL) || strings.HasPrefix(p.URL, "data:") {
				continue
			}
			if p.Type != "image" {
				items[i].Parts[j] = Part{Type: "text", Text: fmt.Sprintf("[%s not attached: only images can be added by path]", p.Type)}
				continue
			}
			if part, why := st.loadImage(p.URL); why != "" {
				items[i].Parts[j] = Part{Type: "text", Text: "[image not attached: " + why + "]"}
			} else {
				items[i].Parts[j] = part
			}
		}
	}
}
