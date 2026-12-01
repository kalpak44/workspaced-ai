package control

import (
	"bytes"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"reflect"
	"strings"
	"testing"
	"time"
)

type vectors struct {
	Frames []struct {
		Name, Hex string
		Decoded   struct {
			Type           byte
			StreamID       uint32
			Envelope, JSON json.RawMessage
			PayloadHex     string
			Credit         uint32
		}
	}
	InvalidFrames []struct {
		Name, Hex string
		CloseCode int
	}
	OversizeFrames []struct {
		Type                    byte
		StreamID                uint32
		PayloadBytes, CloseCode int
	}
	Envelopes []struct {
		Name, JSON    string
		Valid         bool
		CloseCode     int
		ErrorCode     string
		Silent        bool
		DispatchError string
	}
}

func loadVectors(t *testing.T) vectors {
	t.Helper()
	data, err := os.ReadFile("../../../../docs/agent-protocol-vectors.json")
	if err != nil {
		t.Fatal(err)
	}
	var v vectors
	if err := json.Unmarshal(data, &v); err != nil {
		t.Fatal(err)
	}
	return v
}

func unhex(t *testing.T, s string) []byte {
	t.Helper()
	b, err := hex.DecodeString(s)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func sameJSON(t *testing.T, got, want []byte) {
	t.Helper()
	var a, b any
	if json.Unmarshal(got, &a) != nil || json.Unmarshal(want, &b) != nil || !reflect.DeepEqual(a, b) {
		t.Fatalf("JSON mismatch: %s / %s", got, want)
	}
}

func TestGoldenFrames(t *testing.T) {
	v := loadVectors(t)
	for _, test := range v.Frames {
		t.Run(test.Name, func(t *testing.T) {
			data := unhex(t, test.Hex)
			f, err := decodeFrame(data)
			if err != nil {
				t.Fatal(err)
			}
			if f.typ != test.Decoded.Type || f.stream != test.Decoded.StreamID {
				t.Fatalf("frame = %+v", f)
			}
			encoded, err := encodeFrame(f)
			if err != nil || !bytes.Equal(encoded, data) {
				t.Fatalf("roundtrip: %x %v", encoded, err)
			}
			switch f.typ {
			case 0:
				e, err := decodeEnvelope(f.payload)
				if err != nil {
					t.Fatal(err)
				}
				body, _ := json.Marshal(e)
				sameJSON(t, body, test.Decoded.Envelope)
			case 1, 3:
				sameJSON(t, f.payload, test.Decoded.JSON)
			case 2:
				if hex.EncodeToString(f.payload) != test.Decoded.PayloadHex {
					t.Fatal("DATA bytes differ")
				}
			case 4:
				if binary.BigEndian.Uint32(f.payload) != test.Decoded.Credit {
					t.Fatal("WINDOW differs")
				}
			}
		})
	}
	for _, test := range v.InvalidFrames {
		t.Run(test.Name, func(t *testing.T) { _, err := decodeFrame(unhex(t, test.Hex)); assertClose(t, err, test.CloseCode) })
	}
	for _, test := range v.OversizeFrames {
		t.Run("oversize-"+string(rune('0'+test.Type)), func(t *testing.T) {
			_, err := encodeFrame(frame{test.Type, test.StreamID, make([]byte, test.PayloadBytes)})
			assertClose(t, err, test.CloseCode)
		})
	}
}

func assertClose(t *testing.T, err error, code int) {
	t.Helper()
	var failure *protocolError
	if !errors.As(err, &failure) || failure.closeCode != code {
		t.Fatalf("error = %v, want close %d", err, code)
	}
}

func TestGoldenEnvelopes(t *testing.T) {
	for _, test := range loadVectors(t).Envelopes {
		t.Run(test.Name, func(t *testing.T) {
			_, err := decodeEnvelope([]byte(test.JSON))
			if test.Valid {
				if err != nil {
					t.Fatal(err)
				}
				if test.DispatchError != "" {
					e, _ := decodeEnvelope([]byte(test.JSON))
					if got := refusalCode(e.Type); got != test.DispatchError {
						t.Fatalf("dispatch error = %s, want %s", got, test.DispatchError)
					}
				}
				return
			}
			assertClose(t, err, test.CloseCode)
			var failure *protocolError
			_ = errors.As(err, &failure)
			if failure.code != test.ErrorCode || failure.silent != test.Silent {
				t.Fatalf("failure = %+v, want %s silent=%v", failure, test.ErrorCode, test.Silent)
			}
		})
	}
}

func TestEnvelopeStrictnessAndAdditiveFields(t *testing.T) {
	base := `{"v":1,"id":"01KBDYKGM00000000000000001","type":"future","ts":"2026-12-01T09:00:00Z","re":null,"payload":{}}`
	for name, data := range map[string]string{
		"nested duplicate": strings.Replace(base, `"payload":{}`, `"payload":{"a":{"b":1,"b":2}}`, 1),
		"invalid UTF8":     strings.Replace(base, "future", string([]byte{0xff}), 1),
		"BOM":              "\xef\xbb\xbf" + base,
		"fraction seconds": strings.Replace(base, "00Z", "00.1234567890Z", 1),
		"NaN":              strings.Replace(base, `"payload":{}`, `"payload":{"n":NaN}`, 1),
		"Infinity":         strings.Replace(base, `"payload":{}`, `"payload":{"n":Infinity}`, 1),
		"deep":             strings.Replace(base, `"payload":{}`, `"payload":{"x":`+strings.Repeat("[", 65)+"0"+strings.Repeat("]", 65)+"}", 1),
	} {
		t.Run(name, func(t *testing.T) {
			if _, err := decodeEnvelope([]byte(data)); err == nil {
				t.Fatal("accepted invalid envelope")
			}
		})
	}
	for _, data := range []string{base, strings.Replace(base, `"payload":{}`, `"extra":{"new":[]},"payload":{"future":null}`, 1)} {
		if _, err := decodeEnvelope([]byte(data)); err != nil {
			t.Fatal(err)
		}
	}
}

func TestFrameBoundaries(t *testing.T) {
	for typ, size := range []int{524288, 65536, 32768, 1024, 4} {
		stream := uint32(2)
		if typ == 0 {
			stream = 0
		}
		if _, err := encodeFrame(frame{byte(typ), stream, make([]byte, size)}); err != nil {
			t.Fatal(err)
		}
		if typ != 0 {
			_, err := encodeFrame(frame{byte(typ), 0, nil})
			assertClose(t, err, 1002)
		}
	}
}

func TestIDs(t *testing.T) {
	seen := map[string]bool{}
	for range 1000 {
		id, err := newID()
		if err != nil || !validID(id) || seen[id] {
			t.Fatalf("id %q, error %v", id, err)
		}
		seen[id] = true
		const alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
		var ms int64
		for _, c := range id[:10] {
			ms = ms*32 + int64(strings.IndexRune(alphabet, c))
		}
		if time.Since(time.UnixMilli(ms)).Abs() > time.Second {
			t.Fatal("ULID time differs")
		}
	}
}
