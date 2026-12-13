// Command knowledge-verify runs outside Relay. The phone cannot supply the
// issuer, trust anchors, CRL, expected app identity or registration challenge.
package main

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/sha256"
	"crypto/x509"
	"encoding/asn1"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"time"
)

type request struct {
	Challenge, Signer string
	Version           int64
	Proof             []byte
	Chain             [][]byte
}
type description struct {
	AttestationVersion int
	AttestationLevel   asn1.Enumerated
	KeyVersion         int
	KeyLevel           asn1.Enumerated
	Challenge, Unique  []byte
	Software, Hardware asn1.RawValue
}
type packageInfo struct {
	Name    []byte
	Version int64
}
type appID struct {
	Packages   []packageInfo `asn1:"set"`
	Signatures [][]byte      `asn1:"set"`
}
type rootOfTrust struct {
	Key    []byte
	Locked bool
	State  asn1.Enumerated
	Hash   []byte
}

var oid = asn1.ObjectIdentifier{1, 3, 6, 1, 4, 1, 11129, 2, 1, 17}

func check(ok bool, stage string) {
	if !ok {
		fmt.Fprintln(os.Stderr, stage)
		os.Exit(1)
	}
}
func der(raw []byte, out any) {
	tail, e := asn1.Unmarshal(raw, out)
	check(e == nil && len(tail) == 0, "der")
}
func fields(seq asn1.RawValue) map[int][]byte {
	check(seq.Tag == 16 && seq.IsCompound && seq.Class == 0, "auth_list")
	out := map[int][]byte{}
	for b := seq.Bytes; len(b) > 0; {
		var v asn1.RawValue
		rest, e := asn1.Unmarshal(b, &v)
		check(e == nil && v.Class == 2 && v.IsCompound && len(v.Bytes) > 0 && out[v.Tag] == nil, "auth_tag")
		out[v.Tag] = v.Bytes
		b = rest
	}
	return out
}
func numeric(raw []byte) int { var n int; der(raw, &n); return n }
func only(raw []byte, expected int) bool {
	var list []int
	rest, e := asn1.UnmarshalWithParams(raw, &list, "set")
	return e == nil && len(rest) == 0 && len(list) == 1 && list[0] == expected
}
func google(resource string, out any) {
	// Fixed endpoints. Never send a chain, device identifier, or certificate serial.
	client := http.Client{Timeout: 12 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	r, e := client.Get("https://android.googleapis.com/attestation/" + resource)
	check(e == nil && r.StatusCode == 200, "official_"+resource+"_unavailable")
	defer r.Body.Close()
	b, e := io.ReadAll(io.LimitReader(r.Body, 8<<20))
	check(e == nil && len(b) < 8<<20 && json.Unmarshal(b, out) == nil, "official_"+resource+"_invalid")
}
func main() {
	var q request
	data, e := io.ReadAll(io.LimitReader(os.Stdin, 65536))
	check(e == nil && len(data) < 65536 && json.Unmarshal(data, &q) == nil && len(q.Chain) >= 2 && len(q.Chain) <= 8 && q.Version > 0, "envelope")
	challenge, e := hex.DecodeString(q.Challenge)
	check(e == nil && len(challenge) == 32, "nonce")
	signer, e := hex.DecodeString(q.Signer)
	check(e == nil && len(signer) == 32, "signer")
	var leaf *x509.Certificate
	var extension []byte
	inter := x509.NewCertPool()
	for i, raw := range q.Chain {
		cert, e := x509.ParseCertificate(raw)
		check(e == nil, "certificate")
		for _, x := range cert.Extensions {
			if x.Id.Equal(oid) {
				check(i == 0 && extension == nil, "ambiguous_attestation")
				extension = x.Value
			}
		}
		if i == 0 {
			leaf = cert
		} else {
			inter.AddCert(cert)
		}
	}
	check(!leaf.IsCA && len(extension) > 0 && leaf.KeyUsage&x509.KeyUsageDigitalSignature != 0, "leaf")
	pub, ok := leaf.PublicKey.(*ecdsa.PublicKey)
	check(ok && pub.Curve == elliptic.P256(), "p256")
	proof := sha256.Sum256([]byte("mika/knowledge/enroll/v1:" + q.Challenge))
	check(ecdsa.VerifyASN1(pub, proof[:], q.Proof), "presence_signature")
	var d description
	der(extension, &d)
	check(d.AttestationVersion >= 3 && d.KeyVersion >= 4 && (d.AttestationLevel == 1 || d.AttestationLevel == 2) &&
		(d.KeyLevel == 1 || d.KeyLevel == 2) && bytes.Equal(d.Challenge, challenge) && len(d.Unique) == 0, "tee_challenge")
	hw, sw := fields(d.Hardware), fields(d.Software)
	for _, tag := range []int{503, 505, 506, 600, 710, 711, 712, 713, 714, 715, 716, 717, 723} {
		check(hw[tag] == nil && sw[tag] == nil, "forbidden_attribute")
	}
	check(only(hw[1], 2) && numeric(hw[2]) == 3 && numeric(hw[3]) == 256 && only(hw[5], 4) && numeric(hw[10]) == 1 &&
		numeric(hw[504]) == 2 && numeric(hw[702]) == 0 && sw[504] == nil, "hardware_per_use_policy")
	var boot rootOfTrust
	der(hw[704], &boot)
	check(boot.Locked && boot.State == 0 && len(boot.Key) >= 32 && len(boot.Hash) >= 32, "verified_boot")
	var app []byte
	der(sw[709], &app)
	var identity appID
	der(app, &identity)
	check(hw[709] == nil && len(identity.Packages) == 1 && string(identity.Packages[0].Name) == "com.wangzan101.mika.dev" &&
		identity.Packages[0].Version == q.Version && len(identity.Signatures) == 1 && bytes.Equal(identity.Signatures[0], signer), "apk_identity")
	var roots []string
	google("root", &roots)
	trusted := x509.NewCertPool()
	for _, s := range roots {
		blk, rest := pem.Decode([]byte(s))
		check(blk != nil && blk.Type == "CERTIFICATE" && len(bytes.TrimSpace(rest)) == 0, "issuer")
		root, e := x509.ParseCertificate(blk.Bytes)
		check(e == nil && root.IsCA && root.CheckSignatureFrom(root) == nil, "issuer_cert")
		trusted.AddCert(root)
	}
	paths, e := leaf.Verify(x509.VerifyOptions{Roots: trusted, Intermediates: inter, KeyUsages: []x509.ExtKeyUsage{x509.ExtKeyUsageAny}})
	check(e == nil && len(paths) == 1, "pinned_path")
	var status struct{ Entries map[string]json.RawMessage }
	google("status", &status)
	check(len(status.Entries) > 0, "revocations_unavailable")
	path := paths[0]
	check(len(path) == len(q.Chain) || len(path) == len(q.Chain)+1, "chain_size")
	for i, cert := range path {
		if i < len(q.Chain) {
			check(bytes.Equal(cert.Raw, q.Chain[i]), "chain_order")
		}
		_, listed := status.Entries[strings.ToLower(cert.SerialNumber.Text(16))]
		check(!listed, "revoked")
	}
	// Only public key and irreversible registration proof digest leave this process.
	digest := sha256.Sum256(data)
	check(json.NewEncoder(os.Stdout).Encode(map[string]any{"spki": leaf.RawSubjectPublicKeyInfo, "verdict": hex.EncodeToString(digest[:])}) == nil, "result")
}
