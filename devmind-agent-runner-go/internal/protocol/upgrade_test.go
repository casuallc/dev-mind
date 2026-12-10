package protocol

import "testing"

func TestDecodeUpgrade(t *testing.T) {
	command, err := DecodeCommand([]byte(`{"type":"upgrade","version":"v1.20261210","sha256":"abc","sizeBytes":123,"force":true,"runnerKind":"go","targetOs":"windows","targetArch":"amd64"}`))
	if err != nil {
		t.Fatal(err)
	}
	upgrade, ok := command.Payload.(*Upgrade)
	if !ok || upgrade.Version != "v1.20261210" || upgrade.SHA256 != "abc" || upgrade.SizeBytes != 123 ||
		!upgrade.Force || upgrade.RunnerKind != "go" || upgrade.TargetOS != "windows" || upgrade.TargetArch != "amd64" {
		t.Fatalf("upgrade payload was not decoded: %#v", command.Payload)
	}
}
