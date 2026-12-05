package auth

import (
	"crypto/subtle"
	"net/http"
	"strings"
)

// Middleware enforces Bearer token authentication on every HTTP endpoint
// using constant-time comparison to avoid timing side channels.
func Middleware(expectedToken string, next http.Handler) http.Handler {
	expected := []byte(strings.TrimSpace(expectedToken))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if len(expected) == 0 {
			writeUnauthorized(w)
			return
		}
		header := strings.TrimSpace(r.Header.Get("Authorization"))
		if len(header) < 8 || !strings.EqualFold(header[:7], "Bearer ") {
			writeUnauthorized(w)
			return
		}
		provided := []byte(strings.TrimSpace(header[7:]))
		if len(provided) != len(expected) || subtle.ConstantTimeCompare(provided, expected) != 1 {
			writeUnauthorized(w)
			return
		}
		next.ServeHTTP(w, r)
	})
}

func writeUnauthorized(w http.ResponseWriter) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("WWW-Authenticate", "Bearer")
	w.WriteHeader(http.StatusUnauthorized)
	_, _ = w.Write([]byte(`{"ok":false,"error":"unauthorized"}`))
}
