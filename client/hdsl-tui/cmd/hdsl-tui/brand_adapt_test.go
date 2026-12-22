package main

import (
	"reflect"
	"testing"

	"github.com/nas200-timmy/HDSL-WEB/client/hdsl-tui/internal/panel"
)

func TestBrandFlagAcceptsAllCurrentAndFutureBrandIDs(t *testing.T) {
	for _, brand := range []string{"grok", "qwen", "mimo", "minimax", "hermes", "kimi", "pi-web", "zcode", "brand-new"} {
		opts, _, err := parseArgs([]string{"--brand", brand})
		if err != nil {
			t.Errorf("parseArgs --brand %s: %v", brand, err)
		} else if opts.brand != brand {
			t.Errorf("brand = %q, want %q", opts.brand, brand)
		}
	}
	for _, bad := range []string{"Kimi", "-bad", "has space", "pi/web"} {
		if _, _, err := parseArgs([]string{"--brand", bad}); err == nil {
			t.Errorf("parseArgs accepted invalid brand %q", bad)
		}
	}
}

func TestPlainBrandSurfacesUseCapabilitiesAndOnlyAttachableBrands(t *testing.T) {
	caps := []panel.BrandCapability{
		{ID: "kimi", Kind: "hybrid", Terminal: true},
		{ID: "octop", Kind: "web", Terminal: false},
		{ID: "grok", Kind: "tui", Terminal: true},
		{ID: "brand-new", Kind: "web", Terminal: true},
	}
	want := []string{"kimi", "grok", "brand-new"}
	if got := plainBrandSurfaces(caps); !reflect.DeepEqual(got, want) {
		t.Fatalf("plainBrandSurfaces = %v, want %v", got, want)
	}
	if got := plainBrandSurfaces(nil); !reflect.DeepEqual(got, brands) {
		t.Fatalf("fallback surfaces = %v, want %v", got, brands)
	}
}
