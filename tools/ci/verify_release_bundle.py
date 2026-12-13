REQUIRED_KEYS = ("git_sha", "apk_sha256", "apk_signer_sha256", "relay_sha256", "test_results")
REQUIRED_CASES = [f"T{i:02d}" for i in range(1, 34)]

def verify_release_manifest(manifest: dict) -> list[str]:
    errs = []
    for k in REQUIRED_KEYS:
        if not manifest.get(k):
            errs.append(f"MISSING_{k.upper()}")
    results = manifest.get("test_results") or {}
    for cid in REQUIRED_CASES:
        st = results.get(cid)
        if st != "PASS":
            errs.append(f"CASE_{cid}_NOT_PASS:{st}")
    return errs
