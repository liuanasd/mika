package runtime

import (
	"slices"
	"testing"
)

func TestBuildContainerRunArgsHardeningAndPipEnv(t *testing.T) {
	isoArgs := buildContainerRunArgs(containerRunSpec{
		Name:          "aura-sb-s1-iso",
		WorkspaceDir:  "/var/lib/aura-sandbox/workspaces/s1",
		Image:         DefaultImage,
		IsolationMode: "gvisor",
		MemLimit:      "384m",
		PidsLimit:     64,
		AllowNetwork:  false,
		NetworkName:   SandboxNetworkName,
	})

	mustContain := []string{
		"--read-only",
		"--cap-drop=ALL",
		"--security-opt=no-new-privileges",
		"--runtime=runsc",
		"1000:1000",
		"none",
		"/tmp:rw,nosuid,nodev,size=64m",
		"HOME=/workspace",
		"PIP_TARGET=/workspace/.pylib",
		"PYTHONPATH=/workspace/.pylib",
		"PIP_CACHE_DIR=/tmp/pip-cache",
		"MPLCONFIGDIR=/tmp/matplotlib",
	}
	for _, m := range mustContain {
		if !slices.Contains(isoArgs, m) {
			t.Fatalf("missing expected docker arg %q in %v", m, isoArgs)
		}
	}

	netArgs := buildContainerRunArgs(containerRunSpec{
		Name:          "aura-sb-s1-net",
		WorkspaceDir:  "/var/lib/aura-sandbox/workspaces/s1",
		Image:         DefaultImage,
		IsolationMode: "docker",
		MemLimit:      "768m",
		PidsLimit:     128,
		AllowNetwork:  true,
		NetworkName:   SandboxNetworkName,
	})
	if !slices.Contains(netArgs, SandboxNetworkName) {
		t.Fatalf("expected isolated bridge network %q, got %v", SandboxNetworkName, netArgs)
	}
	if slices.Contains(netArgs, "bridge") {
		t.Fatalf("must never fall back to shared default bridge network")
	}
	if slices.Contains(netArgs, "--runtime=runsc") {
		t.Fatalf("docker fallback mode must not pass --runtime=runsc")
	}
}

func TestPreinstalledToolsSummaryIncludesRichToolbox(t *testing.T) {
	expected := []string{
		"python3.11", "jq", "sqlite3", "zip", "unzip", "git", "curl", "procps",
		"poppler-utils", "tesseract-ocr", "tesseract-ocr-chi-sim", "fonts-wqy-zenhei", "fontconfig",
		"numpy", "pandas", "sympy", "pillow", "matplotlib", "qrcode", "openpyxl",
		"python-docx", "python-pptx", "pypdf", "pdfplumber", "reportlab",
		"requests", "httpx", "beautifulsoup4", "lxml", "pyyaml",
	}
	for _, tool := range expected {
		if !slices.Contains(PreinstalledToolsSummary, tool) {
			t.Fatalf("missing expected tool %q in PreinstalledToolsSummary", tool)
		}
	}
}
