package bridge

import (
	"strings"
	"testing"
)

func TestSanitizeLog(t *testing.T) {
	in := "netmap: self: [AbC12] auth=machine-authorized u=user@example.com " +
		"[100.79.1.112/32 fd7a:115c:a1e0::cd37:171/128] " +
		"ep=[203.0.113.9:45675 192.168.0.106:41886 198.18.0.1:32979] " +
		"peer=[Td5xN] v6=2001:db8::1 local=127.0.0.1:7890"
	out := sanitizeLog(in)
	for _, leaked := range []string{"user@example.com", "203.0.113.9", "2001:db8::1"} {
		if strings.Contains(out, leaked) {
			t.Fatalf("未脱敏 %q: %s", leaked, out)
		}
	}
	for _, kept := range []string{"[AbC12]", "[Td5xN]", "100.79.1.112",
		"fd7a:115c:a1e0::cd37:171", "192.168.0.106", "198.18.0.1", "127.0.0.1:7890"} {
		if !strings.Contains(out, kept) {
			t.Fatalf("误脱敏 %q: %s", kept, out)
		}
	}
}
