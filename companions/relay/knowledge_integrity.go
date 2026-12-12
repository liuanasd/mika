package main

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/x509"
	"database/sql/driver"
	"encoding/json"
	"strings"

	"modernc.org/sqlite"
)

// Hash the structural membership locally. The digest is NOT a credential,
// proof of presence or anonymization: a reader with the database can still
// guess a low-entropy resource. No page label/value or arbitrary input here.
func knowledgeMember(task, step, resource string) string {
	if !workflowIDPattern.MatchString(task) || !workflowIDPattern.MatchString(step) ||
		!safeGuardResourceFor(resource, settingsPkg) {
		return ""
	}
	return digest(strings.Join([]string{"mika/knowledge/member/v2", task, step, resource}, "\x00"))
}

// On every actual knowledge read, re-check the unique current authority
// against live verifier *hashes*. A lost trigger or mismatched restoration
// must not cause a historical credential binding to become authoritative.
// Never return any key material or permit enrollment through a UDF.
func knowledgeBindingOK(a []driver.Value) bool {
	if len(a) != 9 {
		return false
	}
	var f [8]string
	for i := range f {
		f[i], _ = a[i].(string)
		if i < 3 {
			if !workflowIDPattern.MatchString(f[i]) {
				return false
			}
		} else if !validDigest(f[i]) || f[i] == strings.Repeat("0", 64) {
			return false
		}
	}
	if !validTenantID(f[0]) || f[0] == "default" {
		return false
	}
	body, err := json.Marshal([]string{"mika/knowledge/binding/v1", f[0], f[1], f[2], f[3], f[4]})
	der, _ := a[8].([]byte)
	if err != nil || !matches(string(body), f[5]) || len(der) != 91 || !matches(string(der), f[6]) {
		return false
	}
	parsed, err := x509.ParsePKIXPublicKey(der)
	key, ok := parsed.(*ecdsa.PublicKey)
	if err != nil || !ok || key.Curve != elliptic.P256() || !key.Curve.IsOnCurve(key.X, key.Y) {
		return false
	}
	canonical, err := x509.MarshalPKIXPublicKey(key)
	return err == nil && bytes.Equal(canonical, der)
}

func init() {
	sqlite.MustRegisterScalarFunction("mika_knowledge_key_ok", 9, func(_ *sqlite.FunctionContext, a []driver.Value) (driver.Value, error) {
		if knowledgeBindingOK(a) {
			return int64(1), nil
		}
		return int64(0), nil
	})
	sqlite.MustRegisterScalarFunction("mika_knowledge_member", 3, func(_ *sqlite.FunctionContext, a []driver.Value) (driver.Value, error) {
		task, _ := a[0].(string)
		step, _ := a[1].(string)
		resource, _ := a[2].(string)
		if h := knowledgeMember(task, step, resource); h != "" {
			return h, nil
		}
		return nil, nil
	})
}
