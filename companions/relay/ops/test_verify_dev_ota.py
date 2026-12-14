"""Offline public OTA tests: no sockets, deployment tools, or real artifacts."""
import contextlib
import hashlib
import io
import json
import sys
import unittest
import urllib.error
import urllib.request
import urllib.response
from email.message import Message
from unittest.mock import patch

import verify_dev_ota as verify

PRIMARY = "https://primary.example.test:8091/api/v1/app/latest"
MIRROR = "https://relay.example.test/mika-relay/ota/latest.json"
APK = "https://primary.example.test:8091/api/v1/app/apk/fixed-pin.apk"
DATA = b"local bytes only"
META = dict(versionCode=89, sha256=hashlib.sha256(DATA).hexdigest(),
            size=len(DATA), apk_download_url=APK)


class OfflineHTTP(urllib.request.HTTPSHandler):
    """Keep urllib's actual redirect/error handling; serve only in-memory fixtures."""
    def __init__(self):
        super().__init__()
        self.calls = []
        self.files = {PRIMARY: json.dumps(META).encode(), MIRROR: json.dumps(META).encode(), APK: DATA}
        self.redirect = None
        self.headers = {}
        self.bytes_read = []

    def https_open(self, req):
        url = req.full_url
        self.calls.append(url)
        headers = Message()
        if url == APK:
            for k, v in self.headers.items():
                headers[k] = v
        if url == self.redirect:
            headers["Location"] = "https://unexpected.example.test/next"
        code = 302 if url == self.redirect else 200
        observed = self.bytes_read

        class Body(io.BytesIO):
            def read1(self, size=-1):
                block = super().read1(size)
                observed.append((size, len(block)))
                return block

        response = urllib.response.addinfourl(Body(self.files[url]), headers, url, code)
        response.msg = "offline"
        return response


class PublicOtaTest(unittest.TestCase):
    def setUp(self):
        self.server = OfflineHTTP()

    def run_check(self, download=True, pinned=APK):
        argv = ["verify_dev_ota.py", "--primary", PRIMARY, "--mirror", MIRROR, "--download-url", pinned]
        if download:
            argv += ["--download-apk", "--size", str(META["size"]),
                     "--sha256", META["sha256"], "--version", "89"]
        factory = urllib.request.build_opener

        def offline(handler):
            return factory(urllib.request.ProxyHandler({}), self.server, handler)

        with patch.object(sys, "argv", argv), patch.object(urllib.request, "build_opener", offline), \
                contextlib.redirect_stdout(io.StringIO()) as out:
            verify.main()
        return json.loads(out.getvalue())

    def test_baseline_is_manifest_only_and_promotion_streams_once(self):
        self.assertEqual(self.run_check(download=False), META)
        self.assertEqual(self.server.calls, [PRIMARY, MIRROR])
        self.server.calls.clear()
        with patch.object(verify, "CHUNK", 3):
            self.assertEqual(self.run_check(), META)
        self.assertEqual(self.server.calls, [PRIMARY, MIRROR, APK])

    def test_manifest_mismatch_stops_before_download(self):
        for field, value in (("versionCode", 90), ("size", 30), ("sha256", "a" * 64),
                             ("apk_download_url", APK + ".apk")):
            with self.subTest(field=field):
                self.server.files[MIRROR] = json.dumps(dict(META, **{field: value})).encode()
                with self.assertRaisesRegex(SystemExit, "manifests differ"):
                    self.run_check()
        self.assertNotIn(APK, self.server.calls)

    def test_matching_manifests_cannot_retarget_download_or_change_local_bound(self):
        for field, value in (("apk_download_url", "https://other.example.test/other.apk"),
                             ("size", 2 ** 53), ("versionCode", 88), ("sha256", "f" * 64)):
            with self.subTest(field=field):
                self.server.files[PRIMARY] = self.server.files[MIRROR] = json.dumps(
                    dict(META, **{field: value})).encode()
                with self.assertRaisesRegex(SystemExit, field):
                    self.run_check()
        self.assertEqual(set(self.server.calls), {PRIMARY, MIRROR})

    def test_https_exact_origin_and_path_required(self):
        for url in (APK.replace("https:", "http:"), APK.replace(":8091", ""),
                    APK.replace("//", "//name@"), APK.replace("primary.", "other."),
                    APK + "?v", APK + "#", APK.replace("fixed", "../fixed")):
            with self.subTest(url=url), self.assertRaises(ValueError):
                self.run_check(pinned=url)
        self.assertFalse(self.server.calls)

    def test_redirects_never_followed(self):
        for url in (PRIMARY, MIRROR, APK):
            self.server.redirect = url
            with self.subTest(url=url), self.assertRaises(urllib.error.HTTPError) as exc:
                self.run_check()
            self.assertEqual(exc.exception.code, 302)
            exc.exception.close()
            self.assertEqual(self.server.calls[-1], url)

    def test_bad_bytes_cannot_pass_on_matching_manifests(self):
        for data, error in ((DATA[:-1], "truncated"), (DATA + b"!", "exceeds"),
                            (b"x" * len(DATA), "SHA-256 mismatch")):
            self.server.files[APK] = data
            with self.subTest(error=error), self.assertRaisesRegex(ValueError, error):
                self.run_check()

    def test_oversized_stream_read_stops_at_one_extra_byte(self):
        self.server.files[APK] = DATA + b"x" * 512
        with patch.object(verify, "CHUNK", 4), self.assertRaisesRegex(ValueError, "exceeds"):
            self.run_check()
        self.assertTrue(all(0 < size <= 4 for size, _ in self.server.bytes_read))
        self.assertEqual(sum(length for _, length in self.server.bytes_read), len(DATA) + 1)

    def test_false_length_and_compressed_data_rejected(self):
        for headers, error in (({"Content-Length": "3"}, "Content-Length"),
                               ({"Content-Encoding": "gzip"}, "encoding")):
            self.server.headers = headers
            with self.subTest(error=error), self.assertRaisesRegex(ValueError, error):
                self.run_check()

    def test_slow_stream_aborts_even_if_socket_still_delivers(self):
        with patch.object(verify.time, "monotonic", side_effect=[0, verify.DOWNLOAD_SECONDS + 1]), \
                self.assertRaisesRegex(TimeoutError, "deadline"):
            self.run_check()


if __name__ == "__main__":
    unittest.main()
