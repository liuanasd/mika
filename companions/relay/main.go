// Mika's optional single-owner, single-device gateway. TLS terminates at the reverse proxy.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"runtime/debug"
	"strconv"
	"strings"
	"syscall"
	"time"
)

func main() {
	// This is Go-managed memory, not an RSS/cgroup cap. Leave an explicit
	// operator GOMEMLIMIT untouched; do not modify the 64 MiB service limit.
	if os.Getenv("GOMEMLIMIT") == "" {
		debug.SetMemoryLimit(44 << 20)
	}
	listen := flag.String("listen", "127.0.0.1:8787", "HTTP address behind a TLS reverse proxy")
	public := flag.String("public-url", "", "public HTTPS origin, without a path")
	legacyPublic := flag.String("legacy-public-url", "", "previous paired-device HTTPS origin")
	data := flag.String("data", "data/relay.json", "persistent state file")
	ownerFile := flag.String("owner-key-file", "data/owner-key", "file containing the owner's secret (at least 32 characters)")
	controlDB := flag.String("control-db", "", "SQLite control plane file; empty disables public beta endpoints")
	controlKey := flag.String("control-key-file", "", "private encryption key file for the control plane")
	modelKey := flag.String("model-key-file", "", "private loopback inference token file")
	trainerFile := flag.String("trainer-token-file", "", "protected Trainer bearer file; default: trainer.token beside -model-key-file; missing disables Trainer")
	planGateway := flag.String("plan-v2-gateway", "", "protected V2 model profiles; default: plan-v2-gateway.json beside -model-key-file")
	ota := flag.String("ota-dir", "", "directory containing signed APKs and latest.json")
	banner := flag.String("status-banner-v2-file", "", "absolute, separate read-only public status-banner-v2.json; empty disables")
	initKey := flag.Bool("init-owner-key", false, "create an owner key file and exit; never overwrite")
	trustProxy := flag.Bool("trust-proxy", false, "take the caller's address from the last X-Forwarded-For entry set by a reverse proxy on a loopback or private address")
	local := flag.Bool("local-http", false, "development only: allow HTTP with both public URL and listen address on 127.0.0.1")
	flag.Parse()
	if *initKey {
		if err := os.MkdirAll(filepath.Dir(*ownerFile), 0700); err != nil {
			log.Fatal(err)
		}
		f, err := os.OpenFile(*ownerFile, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if err != nil {
			log.Fatal(err)
		}
		_, err = fmt.Fprintln(f, secret())
		closeErr := f.Close()
		if err != nil {
			log.Fatal(err)
		}
		if closeErr != nil {
			log.Fatal(closeErr)
		}
		fmt.Println("Owner key created. Read the file locally; do not share it with MCP clients.")
		return
	}
	base, err := gatewayOrigin(*public, *listen, *local)
	if err != nil {
		log.Fatal("public-url must be an HTTPS origin")
	}
	key, err := os.ReadFile(*ownerFile)
	if err != nil || len(strings.TrimSpace(string(key))) < 32 {
		log.Fatal("owner key unavailable or too short; use -init-owner-key")
	}
	s, err := openStore(*data)
	if err != nil {
		log.Fatal(err)
	}
	owner := strings.TrimSpace(string(key))
	g := newGateway(base, owner, s)
	g.trustProxy = *trustProxy
	g.bannerFile = statusBannerConfig(*banner, *ota)
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if *legacyPublic != "" {
		g.legacyBase, err = gatewayOrigin(*legacyPublic, *listen, *local)
		if err != nil {
			log.Fatal("legacy-public-url must be an HTTPS origin")
		}
	}
	if *controlDB != "" {
		atRest, atRestErr := os.ReadFile(*controlKey)
		upstream, upstreamErr := os.ReadFile(*modelKey)
		if atRestErr != nil || len(strings.TrimSpace(string(atRest))) < 32 || upstreamErr != nil || len(strings.TrimSpace(string(upstream))) < 10 {
			log.Fatal("control plane or loopback inference key unavailable")
		}
		control, err := openControlStore(ctx, *controlDB, strings.TrimSpace(string(atRest)))
		if err != nil {
			log.Fatal("cannot open control plane storage: ", err)
		}
		defer control.db.Close()
		client := newStepUpstream(strings.TrimSpace(string(upstream)))
		if *planGateway == "" {
			*planGateway = filepath.Join(filepath.Dir(*modelKey), "plan-v2-gateway.json")
		}
		client.gateway = newPlanV2Gateway(*planGateway)
		if path, e := filepath.Abs(filepath.Join(filepath.Dir(*modelKey), "plan-v2-web.json")); e == nil {
			client.web = &planV2WebSource{path: path}
		}
		g.control = newControlPlane(control, owner, base, *ota, client)
		if *trainerFile == "" && *modelKey != "" {
			*trainerFile = filepath.Join(filepath.Dir(*modelKey), "trainer.token")
		}
		if *trainerFile != "" {
			if path, e := filepath.Abs(*trainerFile); e == nil {
				g.control.trainerTokenFile = path
			}
		}
		// Default-on in-process private desensitized trainer loop: collects from
		// local SQLite control_trainer_runs, distills closed-vocabulary assets,
		// and feeds back into trainerRecall without sending private data to any
		// third-party model.
		log.Print("plan_v2 private_auto_trainer=on mode=in_process_desensitized outbox=sqlite")
	}
	log.Printf("runtime_budget go_memory_limit_bytes=%d run_active=%d run_waiting=%d feedback_active=%d feedback_waiting=%d run_bytes=%d feedback_bytes=%d", debug.SetMemoryLimit(-1), runActiveSlots, runWaitingSlots, feedbackActiveSlots, feedbackWaitingSlots, runUploadBodyMax, feedbackBodyMax)
	srv := &http.Server{Addr: *listen, Handler: g, ReadHeaderTimeout: 10 * time.Second, IdleTimeout: 90 * time.Second, MaxHeaderBytes: 16 << 10}
	go func() {
		<-ctx.Done()
		g.disconnect()
		shutdown, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutdown)
	}()
	if g.control != nil {
		go g.control.reapDeviceLocks(ctx)
		go g.control.runPrivateAutoTrainer(ctx)
	}
	log.Printf("Mika relay listening on %s", *listen)
	if err = srv.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
}

// Match the phone's URL canonicalization, including case and default ports.
func gatewayOrigin(raw, listen string, local bool) (string, error) {
	u, err := url.Parse(raw)
	if err != nil {
		return "", err
	}
	u.Scheme = strings.ToLower(u.Scheme)
	listenHost, _, _ := net.SplitHostPort(listen)
	localHTTP := local && u.Scheme == "http" && u.Hostname() == "127.0.0.1" && listenHost == "127.0.0.1"
	if u.Scheme != "https" && !localHTTP || u.Hostname() == "" || u.User != nil || u.RawQuery != "" || u.ForceQuery || strings.Contains(raw, "#") || (u.Path != "" && u.Path != "/") {
		return "", errors.New("invalid origin")
	}
	host, port := strings.ToLower(u.Hostname()), u.Port()
	if port != "" {
		n, e := strconv.Atoi(port)
		if e != nil || n < 1 || n > 65535 {
			return "", errors.New("invalid port")
		}
	}
	if u.Scheme == "https" && port == "443" || u.Scheme == "http" && port == "80" {
		port = ""
	}
	if port != "" {
		host = net.JoinHostPort(host, port)
	} else if strings.Contains(host, ":") {
		host = "[" + host + "]"
	}
	return u.Scheme + "://" + host, nil
}

func writeJSON(w http.ResponseWriter, status int, body any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(body)
}

func failure(w http.ResponseWriter, status int, code string) {
	writeJSON(w, status, map[string]any{"error": code})
}

func decode(w http.ResponseWriter, r *http.Request, dst any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, 16<<10)
	d := json.NewDecoder(r.Body)
	d.DisallowUnknownFields()
	if err := d.Decode(dst); err != nil {
		failure(w, 400, "invalid_request")
		return false
	}
	if err := d.Decode(new(any)); err != io.EOF {
		failure(w, 400, "invalid_request")
		return false
	}
	return true
}

func bearer(r *http.Request) string {
	h := r.Header.Get("Authorization")
	if len(h) > 7 && strings.EqualFold(h[:7], "Bearer ") {
		return strings.TrimSpace(h[7:])
	}
	return ""
}
