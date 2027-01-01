package dns

import (
	"encoding/base64"
	"testing"
)

const testKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="

func TestParseLinkReadsALinkAndALine(t *testing.T) {
	json := `{"profile":{"name":"Mine","resolvers":["10.0.0.1"],"server":{"domain":"T.Example.com.","public_key":"` + testKey + `"}}}`
	for _, encoding := range []*base64.Encoding{base64.StdEncoding, base64.RawURLEncoding} {
		got, err := parseLink("SOAR://" + encoding.EncodeToString([]byte(json)) + "#note")
		if err != nil {
			t.Fatal(err)
		}
		if got.Zone != "t.example.com" || got.Name != "Mine" || len(got.Resolvers) != 1 {
			t.Fatalf("read %+v", got)
		}
	}
	got, err := parseLink("b.example.org " + testKey + " Second one")
	if err != nil || got.Name != "Second one" || len(got.Key) != 32 {
		t.Fatalf("read %+v, %v", got, err)
	}
}

func TestParseLinkRefusesDamage(t *testing.T) {
	for _, link := range []string{"", "soar://%%%", "soar://e30", "one", "b.example.org AAAA", "bad " + testKey, "-a.example.org " + testKey} {
		if got, err := parseLink(link); err == nil {
			t.Errorf("%q was read as %+v", link, got)
		}
	}
}
