package main

import (
	"context"
	"errors"
	"flag"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/liuanasd/mika/sandbox-server/internal/runtime"
	"github.com/liuanasd/mika/sandbox-server/internal/server"
)

func main() {
	listenAddr := flag.String("listen", envOr("AURA_SANDBOX_LISTEN", "127.0.0.1:18765"), "loopback listen address")
	workspaceRoot := flag.String("workspace-root", envOr("AURA_SANDBOX_WORKSPACES", "/var/lib/aura-sandbox/workspaces"), "workspace base dir")
	image := flag.String("image", envOr("AURA_SANDBOX_IMAGE", runtime.DefaultImage), "container runtime image")
	tokenFile := flag.String("token-file", envOr("AURA_SANDBOX_TOKEN_FILE", "/etc/aura-sandbox/token"), "bearer token file")
	flag.Parse()

	host, _, err := net.SplitHostPort(*listenAddr)
	if err != nil {
		log.Fatalf("invalid listen address %q: %v", *listenAddr, err)
	}
	ip := net.ParseIP(host)
	if ip == nil || !ip.IsLoopback() {
		log.Fatalf("refusing non-loopback listen address %q: sandbox daemon must bind loopback only", *listenAddr)
	}

	token := strings.TrimSpace(os.Getenv("AURA_SANDBOX_TOKEN"))
	if token == "" {
		raw, err := os.ReadFile(*tokenFile)
		if err != nil {
			log.Fatalf("read bearer token from %s: %v", *tokenFile, err)
		}
		token = strings.TrimSpace(string(raw))
	}
	if len(token) < 16 {
		log.Fatal("bearer token missing or too short (min 16 chars)")
	}

	rt, err := runtime.NewDockerRuntime(*workspaceRoot, *image)
	if err != nil {
		log.Fatalf("init docker runtime: %v", err)
	}
	defer rt.Close()

	srv := &http.Server{
		Addr:              *listenAddr,
		Handler:           server.NewHandler(token, rt),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
	}

	go func() {
		sigCh := make(chan os.Signal, 1)
		signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
		<-sigCh
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_ = srv.Shutdown(ctx)
	}()

	log.Printf("aura-sandboxd listening strictly on %s (image=%s)", *listenAddr, *image)
	if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatalf("http server error: %v", err)
	}
}

func envOr(key, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return fallback
}
