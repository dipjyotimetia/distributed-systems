package recording

import (
	"bytes"
	"strings"
	"testing"
	"time"
)

func TestRoundTripKeepsBytesAndRedactsCredentials(t *testing.T) {
	var file bytes.Buffer
	w := NewWriter(&file)
	w.HTTP(HTTP{Seq: 1, Session: "a", Operation: "users.login", Status: 200, Response: map[string]any{
		"id": 9007199254740993, "access_token": "s3cret", "nested": []any{map[string]any{"clientSecret": "s3cret", "cardToken": "s3cret"}}}}, time.Now())
	value := []byte{0, 0, 0, 0, 5, 0xff, '\n', '"'}
	w.Kafka(Kafka{Topic: "t", Key: []byte{0xfe}, Value: value, Headers: []KafkaHeader{{Key: "h", Value: []byte{1}}}})
	if requests, records, err := w.Flush(); err != nil || requests != 1 || records != 1 {
		t.Fatalf("flushed %d, %d, %v", requests, records, err)
	}
	if strings.Contains(file.String(), "s3cret") {
		t.Errorf("the recording has a credential: %s", &file)
	}
	entries, err := Read(&file)
	if err != nil || len(entries) != 2 {
		t.Fatalf("read %d entries, %v", len(entries), err)
	}
	if id := entries[0].HTTP.Response.(map[string]any)["id"]; id.(interface{ String() string }).String() != "9007199254740993" {
		t.Errorf("a large id changed to %v", id)
	}
	k := entries[1].Kafka
	if !bytes.Equal(k.Value, value) || !bytes.Equal(k.Key, []byte{0xfe}) || !bytes.Equal(k.Headers[0].Value, []byte{1}) {
		t.Errorf("the Kafka record changed: %+v", k)
	}
}

func TestReadRefusesOtherFiles(t *testing.T) {
	for name, text := range map[string]string{"empty": "", "no header": `{"kafka":{"topic":"t"}}`,
		"newer version": `{"header":{"version":99}}`, "cut off": `{"header":{"version":1}}` + "\n" + `{"http":{"seq":1`} {
		if _, err := Read(strings.NewReader(text)); err == nil {
			t.Errorf("%s: no error", name)
		}
	}
}
