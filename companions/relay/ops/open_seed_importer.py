"""v4.4 C10-2: license-gated open-source cold-start seed importer plus the
offline approval and canary health checks. Relay owns live decisions.

Only datasets with an explicit commercial/redistribution license are admitted;
AITW (no clear license) and OpenMobile-Data-v2 (no public card) are blocked by
default. Imported experience is always isolated by rom/package/app-version/signing
digest. Streaming line-by-line keeps resident memory < 16 MiB. No paid model API
and no local large model are introduced.
"""

import hashlib
import json
import re

ALLOWED_LICENSES = {"MIT", "Apache-2.0", "CC-BY-4.0"}


def validate_dataset_license(dataset_id: str, license_id: str) -> bool:
    return bool(dataset_id.strip()) and license_id.strip() in ALLOWED_LICENSES


def verify_approval_digest(candidate_sha256: str, approved_sha256: str) -> bool:
    # Mirror the review wire format; identical malformed values are not a proof.
    return (type(candidate_sha256) is str and type(approved_sha256) is str
            and re.fullmatch(r"[0-9a-f]{64}", candidate_sha256) is not None
            and candidate_sha256 == approved_sha256)


def evaluate_canary_health(score: float, sample_count: int) -> str:
    # Reject malformed measurements, including bool (an int subclass) and
    # non-finite floats. Neither promotion nor rollback is a safe default.
    if (type(sample_count) is not int or sample_count < 0
            or type(score) not in (int, float) or not 0 <= score <= 100):
        raise ValueError("INVALID_CANARY_EVIDENCE")
    if sample_count < 3:
        return "keep_canary"
    if score < 40.0:
        return "auto_rollback"
    if score >= 75.0:
        return "promote_active"
    return "keep_canary"


def content_sha256(content: str) -> str:
    return hashlib.sha256(content.encode("utf-8")).hexdigest()


def import_open_seed(jsonl_path, dataset_id, license_id, isolation):
    """Stream a JSONL cold-start dataset through the license gate.

    isolation must carry rom_family/package_name/app_version/signing_digest so
    imported experience never crosses device/ROM/app-version/signature boundaries.
    Yields (content_sha256, record) for admitted rows; raises on a blocked license.
    """
    if not validate_dataset_license(dataset_id, license_id):
        raise ValueError("LICENSE_BLOCKED")
    required = ("rom_family", "package_name", "app_version", "signing_digest")
    if any(not str(isolation.get(k, "")).strip() for k in required):
        raise ValueError("ISOLATION_KEYS_REQUIRED")
    with open(jsonl_path, "r", encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            record = json.loads(line)
            record = dict(record)
            record.update({k: isolation[k] for k in required})
            record["source_dataset"] = dataset_id
            record["source_license"] = license_id
            yield content_sha256(json.dumps(record, ensure_ascii=False, sort_keys=True)), record