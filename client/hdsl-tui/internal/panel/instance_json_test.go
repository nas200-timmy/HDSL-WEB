package panel

import (
	"encoding/json"
	"testing"
)

func TestInstanceUnmarshalHandlesDshStringAndBrandObjectAccount(t *testing.T) {
	var list instanceList
	err := json.Unmarshal([]byte(`{"instances":[
		{"id":"d1","name":"dsh","state":"RUNNING","account":"deepseek","versionLock":true},
		{"id":"b1","brand":"kimi","name":"kimi","state":"running","accountId":"dashscope|主账号","account":{"id":"dashscope|主账号","label":"阿里云主账号","model":"qwen3-max"},"nativeUrl":"/pi/b1","versionLocked":true},
		{"id":"b2","brand":"pi-web","name":"pi","state":"stopped","accountId":null,"account":null}
	]}`), &list)
	if err != nil {
		t.Fatalf("mixed account shapes must unmarshal: %v", err)
	}
	if len(list.Instances) != 3 {
		t.Fatalf("len = %d", len(list.Instances))
	}
	if got := list.Instances[0].Account; got != "deepseek" {
		t.Fatalf("dsh account = %q", got)
	}
	if !list.Instances[0].IsVersionLocked() || list.Instances[0].AccountDisplay() != "deepseek" {
		t.Fatalf("dsh lock/account display wrong: %+v", list.Instances[0])
	}
	b1 := list.Instances[1]
	if b1.AccountDisplay() != "阿里云主账号" || b1.AccountID != "dashscope|主账号" || b1.AccountModel != "qwen3-max" {
		t.Fatalf("brand account flattened wrong: %+v", b1)
	}
	if !b1.IsVersionLocked() || b1.NativeURL != "/pi/b1" {
		t.Fatalf("brand lock/native url wrong: %+v", b1)
	}
	if list.Instances[2].AccountDisplay() != "" {
		t.Fatalf("null account must be empty, got %q", list.Instances[2].AccountDisplay())
	}

	// When the account was deleted on the panel (account null, accountId set),
	// the binding id is still visible in details.
	dangling := Instance{}
	if err := json.Unmarshal([]byte(`{"id":"x","accountId":"vendor|gone","account":null}`), &dangling); err != nil {
		t.Fatal(err)
	}
	if dangling.AccountDisplay() != "vendor|gone" {
		t.Fatalf("dangling account fallback = %q", dangling.AccountDisplay())
	}
}
