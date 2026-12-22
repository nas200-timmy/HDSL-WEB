package app

import "testing"

func TestAgentScopesMatchCurrentThirteenClasses(t *testing.T) {
	want := []string{
		"read", "mc", "mc-console", "system", "instances", "config", "plugins",
		"transcode", "transcode-raw", "chat-read", "chat-write", "chat-search", "chat-probe",
	}
	if len(agentScopes) != len(want) {
		t.Fatalf("agentScopes len = %d, want %d", len(agentScopes), len(want))
	}
	for i, id := range want {
		if agentScopes[i].ID != id || agentScopes[i].Label == "" {
			t.Fatalf("agentScopes[%d] = %+v, want id %q", i, agentScopes[i], id)
		}
	}
}

func TestGrokAndStateLabelsAreAdapted(t *testing.T) {
	if !brandIsTUI(nil, "grok") || !brandIsTUI(nil, "minimax") {
		t.Fatal("grok and minimax must be pure TUI in fallback")
	}
	surfaces := brandSurfaces(nil)
	grokAt, zcodeAt := -1, -1
	for i, b := range surfaces {
		if b == "grok" {
			grokAt = i
		}
		if b == "zcode" {
			zcodeAt = i
		}
	}
	if grokAt < 0 || zcodeAt < 0 || grokAt > zcodeAt {
		t.Fatalf("grok must sit with TUI brands before zcode: %v", surfaces)
	}
	if brandTitle("grok") != "Grok Build 实例（TUI）" || brandTitle("pi-web") != "Pi 实例" {
		t.Fatalf("brand titles drifted: %q / %q", brandTitle("grok"), brandTitle("pi-web"))
	}
	for in, want := range map[string]string{
		"error": "失败", "ready": "运行中", "installing": "安装中", "stopping": "停止中", "not_installed": "未安装",
	} {
		if got := stateText(in); got != want {
			t.Errorf("stateText(%q) = %q, want %q", in, got, want)
		}
	}
}
