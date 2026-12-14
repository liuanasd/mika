"""C12 offline tests. Only the published RFC 8032 TEST 1 public key and a detached fixture."""
import base64
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import status_banner_v2 as tool


KEY_ID = "06e3fd8fda29bb60ab59557de61edb0aecdb231134be30e75b455f8e1b792fa9"
REQUEST = "a41e84033e3da363e433aced87f44ccf8f20a8d55afbc387a85a0800ac92f569"
ENVELOPE = "fb6c767810f61200a683b7bc6a168c80858a167ac2a105181d0f33c7a49fbb25"
SPKI = base64.b64decode("MCowBQYDK2VwAyEA11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=")
SIG = base64.b64decode("6Ou5MxJtklLgQUB73Qdzzu5H7PrONuj2a4Sn3S19AL93LFV8F2HInI3iM31OWAse8Zntthmuv/Kkx29eJV6nDQ==")
REVIEW = {"min_version_code": 89, "max_version_code": 94, "release_id": "fixture-only-1",
          "sequence": 41, "issued_at": 1797200000, "expires_at": 1797203600, "bannerText": "TEST ONLY 说明"}


class OfflineBannerTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = Path(tmp.name)
        (self.dir / "public.der").write_bytes(SPKI)
        (self.dir / "review.json").write_bytes(tool.encode(REVIEW))
        (self.dir / "fixture.sig").write_bytes(SIG)

    def invoke(self, step, *args, test=True, ok=True):
        command = [sys.executable, "-I", "-B", str(Path(tool.__file__).resolve()), step]
        if test:
            command.append("--rfc8032-test-only")
        command.extend(["--spki", "public.der", "--fingerprint", KEY_ID, "--previous-sequence", "40",
                        "--target-version-code", "89", "--review", "review.json"])
        p = subprocess.run([*command, *args], cwd=self.dir, capture_output=True, timeout=10)
        self.assertEqual(p.returncode, 0 if ok else 1, p.stderr)
        self.assertNotIn(b"TEST ONLY", p.stdout + p.stderr)
        return tool.parse(p.stdout if ok else p.stderr)

    def seal(self, sha=REQUEST, ok=True, name="candidate.json"):
        return self.invoke("seal", "--signature", "fixture.sig", "--approved-request-sha256", sha,
                           "--out", name, ok=ok)

    def test_exact_android_and_relay_fixture(self):
        prepared = self.invoke("prepare", "--out", "request.bin")
        raw = (self.dir / "request.bin").read_bytes()
        self.assertTrue(raw.startswith(b"MIKA-RESOURCE-MANIFEST-V2\0{"))
        self.assertEqual(tool.digest(raw), REQUEST)
        self.assertEqual(prepared["signing_request_sha256"], REQUEST)
        self.assertFalse(prepared["signature_verified"])
        seal = self.seal()
        wire = (self.dir / "candidate.json").read_bytes()
        self.assertEqual(len(wire), 735)
        self.assertEqual(tool.digest(wire), ENVELOPE)
        self.assertEqual(base64.b64decode(tool.parse(wire)["manifest_b64"]), raw[len(tool.DOMAIN):])
        verify = self.invoke("verify", "--approved-request-sha256", REQUEST, "--envelope", "candidate.json")
        for result in (seal, verify):
            self.assertEqual(result["envelope_sha256"], ENVELOPE)
            self.assertTrue(result["test_only"] and result["signature_verified"])
            self.assertFalse(result["trusted_time_checked"] or result["publish_authorized"])

    def test_no_approval_no_overwrite_no_live_filename(self):
        self.assertEqual(tool.APPROVED_INTERVALS, ())
        result = self.invoke("prepare", "--out", "bad", test=False, ok=False)
        self.assertEqual(result["rejected"], "production_disabled")
        self.assertFalse((self.dir / "bad").exists())
        self.seal(sha="0" * 64, ok=False)
        self.assertFalse((self.dir / "candidate.json").exists())
        self.seal(name="status-banner-v2.json", ok=False)
        self.assertFalse((self.dir / "status-banner-v2.json").exists())
        (self.dir / "candidate.json").write_bytes(b"retained")
        self.seal(ok=False)
        self.assertEqual((self.dir / "candidate.json").read_bytes(), b"retained")

    def test_changed_approval_invalid_signature_and_untrusted_pin(self):
        for signature in (SIG[:-1], SIG + b"0", bytes(64)):
            (self.dir / "fixture.sig").write_bytes(signature)
            self.seal(ok=False)
        (self.dir / "fixture.sig").write_bytes(SIG)
        (self.dir / "review.json").write_bytes(tool.encode(dict(REVIEW, sequence=42)))
        self.assertEqual(self.seal(ok=False)["rejected"], "approval_mismatch")
        (self.dir / "review.json").write_bytes(tool.encode(REVIEW))
        for wrong in (SPKI[12:], bytes(44), SPKI[:12] + bytes(32)):
            (self.dir / "public.der").write_bytes(wrong)
            self.seal(ok=False)
        self.assertFalse((self.dir / "candidate.json").exists())

    def test_review_is_strict_and_requires_independent_sequence_and_target(self):
        for delta in ({"unknown": 1}, {"sequence": True}, {"sequence": 41.0}, {"sequence": 40},
                      {"sequence": 2**53}, {"min_version_code": 90}, {"max_version_code": 2**31},
                      {"expires_at": REVIEW["issued_at"]}, {"expires_at": REVIEW["issued_at"] + 86401},
                      {"expires_at": 253402300800}, {"release_id": "builtin"}, {"release_id": "../bad"},
                      {"release_id": "unlabelled"}, {"bannerText": "not a marked test sample"},
                      {"bannerText": "TEST ONLY a\nnext"}, {"bannerText": "TEST ONLY a\u202eb"},
                      {"bannerText": "TEST ONLY a\u2028b"}, {"bannerText": "TEST ONLY \ud800"},
                      {"bannerText": "TEST ONLY " + "☘" * 71}, {"bannerText": "TEST ONLY x "}):
            with self.subTest(delta=delta), self.assertRaises(ValueError):
                tool.prepare(dict(REVIEW, **delta), KEY_ID, 40, 89, True)
        with self.assertRaises(ValueError):
            tool.parse(b'{"sequence":41,"\\u0073equence":42}')
        with self.assertRaises(ValueError):
            tool.parse(b'\xef\xbb\xbf{"sequence":41}')
        with self.assertRaises(ValueError):
            tool.parse(b'{"bannerText":"\\ud800\xff"}')

    def test_malformed_or_nonidentical_envelope_never_passes(self):
        self.seal()
        source = self.dir / "candidate.json"
        self.assertEqual(source.stat().st_mode & 0o777, 0o400)
        wire = source.read_bytes()
        path = self.dir / "mutated.json"
        for bad in (wire[:-1], wire.replace(b"eyJi", b"eYJi"), wire.replace(b"eyJ2", b"fCJ2"),
                    wire + b"\n", wire.replace(b"==", b""), wire.replace(b"DQ==", b"DR=="),
                    wire.replace(b"manifest_b64", b"unknown"), wire.replace(b"payload_b64", b"manifest_b64"),
                    b" " * (96 * 1024 + 1)):
            path.write_bytes(bad)
            self.invoke("verify", "--approved-request-sha256", REQUEST, "--envelope", path.name, ok=False)

    def test_symlink_input_and_output_are_not_followed(self):
        original = self.dir / "fixture.sig"
        other = self.dir / "other"
        original.rename(other)
        original.symlink_to(other)
        self.seal(ok=False)
        original.unlink()
        original.write_bytes(SIG)
        (self.dir / "candidate.json").symlink_to(other)
        self.seal(ok=False)
        self.assertEqual(other.read_bytes(), SIG)


if __name__ == "__main__":
    unittest.main()
