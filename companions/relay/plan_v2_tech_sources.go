package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"io"
	"net/url"
	"regexp"
	"strings"
	"time"
)

// No default SearXNG instance, discovery, embedded key, private endpoint,
// URL templates or credentials. The protected file selects one HTTPS origin.
var (
	planV2PublicSearchHost = regexp.MustCompile(`^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,30}$`)
	planV2StackAnswers     = regexp.MustCompile(`^/2\.3/questions/[1-9][0-9]{0,8}/answers$`)
)

func planV2SearchEndpoint(addr string) bool {
	u, err := url.Parse(addr)
	if err != nil || !planV2CleanURL(u) || !planV2PublicSearchHost.MatchString(u.Host) ||
		len(u.Host) > 253 || addr != "https://"+u.Host+"/search" {
		return false
	}
	for _, suffix := range []string{".local", ".localdomain", ".internal", ".home", ".lan", ".onion", ".invalid", ".test", ".example", ".localhost", ".arpa"} {
		if strings.HasSuffix(u.Host, suffix) {
			return false
		}
	}
	return true
}

func planV2CleanURL(u *url.URL) bool {
	return u != nil && u.Scheme == "https" && u.User == nil && u.Host != "" && u.Host == u.Hostname() &&
		u.Opaque == "" && !u.ForceQuery && u.Fragment == "" && u.RawPath == "" && u.Path == u.EscapedPath()
}

// Match exact vendor help article routes, not generic third-party links,
// account centers, redirects or download endpoints. A URL must additionally
// appear on this call's actual SERP. No result-site query strings allowed.
var planV2HelpRoutes = map[string]*regexp.Regexp{
	"support.google.com":    regexp.MustCompile(`^/(android|accessibility/android|files|chrome|gboard|maps|calendar|photos|drive|docs|mail|youtube|pixelphone)/answer/[1-9][0-9]{3,11}$`),
	"support.mozilla.org":   regexp.MustCompile(`^/en-US/kb/[a-z0-9-]+/?$`),
	"www.samsung.com":       regexp.MustCompile(`^/[a-z]{2}/support/(mobile-devices|answer)/[a-zA-Z0-9-]+/?$`),
	"www.mi.com":            regexp.MustCompile(`^/(global|[a-z]{2})/support/faq/details/KA-[0-9]+/?$`),
	"consumer.huawei.com":   regexp.MustCompile(`^/[a-z-]{2,12}/support/content/[a-zA-Z0-9-]+/?$`),
	"www.vivo.com":          regexp.MustCompile(`^/[a-z]{2}/support/(question|faq)/[0-9]+/?$`),
	"support.oppo.com":      regexp.MustCompile(`^/[a-z]{2}/answer/[a-zA-Z0-9-]+/?$`),
	"support.signal.org":    regexp.MustCompile(`^/hc/en-us/articles/[0-9]+-[a-zA-Z0-9-]+/?$`),
	"support.microsoft.com": regexp.MustCompile(`^/en-us/(office|topic|microsoft-edge)/[a-zA-Z0-9-]+/?$`),
	"docs.github.com":       regexp.MustCompile(`^/en/[a-z0-9-]+(?:/[a-z0-9-]+){1,5}$`),
}

func planV2PublicDoc(u *url.URL) bool {
	if !planV2CleanURL(u) || len(u.Path) > 192 || u.RawQuery != "" {
		return false
	}
	pattern, ok := planV2HelpRoutes[u.Host]
	return ok && pattern.MatchString(u.Path)
}

func (cfg planV2WebConfig) permits(u *url.URL) bool {
	if cfg.backend == "" || !planV2CleanURL(u) {
		return false
	}
	if u.Host == planV2HelpHost && u.RawQuery == "hl=en" {
		for _, h := range planV2HelpTopics {
			if h.accepts(u, true) || h.accepts(u, false) {
				return true
			}
		}
		return false
	}
	switch cfg.backend {
	case "public_tech":
		return u.Host == "api.stackexchange.com" && (u.Path == "/2.3/search/advanced" || planV2StackAnswers.MatchString(u.Path))
	case "searxng":
		return (cfg.endpoint == "https://"+u.Host+u.Path && u.RawQuery != "") || planV2PublicDoc(u)
	}
	return false
}

var (
	planV2HelpMain      = regexp.MustCompile(`(?is)<(?:article|main)\b[^>]*>(.*?)</(?:article|main)>`)
	planV2HelpChallenge = regexp.MustCompile(`(?i)(?:cf-chl-|<title>[^<]*(?:just a moment|verify you|security check|captcha|log in|sign in|access denied))`)
)

func (s *planV2WebSource) searxSearch(ctx context.Context, fence *stepKnowledgeFence, cfg planV2WebConfig, q planV2TechQuery, e *planV2WebEvidence) time.Duration {
	var results struct {
		Results []struct {
			Title   string `json:"title"`
			Address string `json:"url"`
		} `json:"results"`
	}
	// Store the backend kind, not an operator's instance address or logs.
	e.Index = "searxng"
	args := url.Values{"q": {q.terms()}, "format": {"json"}, "language": {"en"}, "safesearch": {"2"}, "categories": {"general"}}
	sum, d := s.webJSON(ctx, fence, cfg, cfg.endpoint+"?"+args.Encode(), &results)
	if sum == "" {
		return d
	}
	e.IndexSHA256 = sum
	for i, hit := range results.Results {
		if i >= 12 {
			break
		}
		if len(hit.Title) > 512 || len(hit.Address) > 256 || !q.relevant(hit.Title) {
			continue
		}
		u, err := url.Parse(hit.Address)
		if err != nil || !planV2PublicDoc(u) || hit.Address != u.String() {
			continue
		}
		// This request has no relation to the search request's headers,
		// session or query. Only the exact vetted publisher URL is sent.
		signalPlanV2Web(ctx, "fetching")
		const bound = 384 << 10
		body, delay := s.publicGET(ctx, fence, cfg, u.String(), "text/html", bound)
		if body == nil {
			return delay
		}
		defer body.Close()
		raw, err := io.ReadAll(io.LimitReader(body, bound+1))
		if err != nil || len(raw) > bound || planV2HelpChallenge.Match(raw) {
			return 0
		}
		digest := sha256.Sum256(raw)
		e.SourceSHA256 = hex.EncodeToString(digest[:])
		main := planV2HelpMain.FindSubmatch(raw)
		if main == nil || !q.relevant(string(main[1])) {
			break
		}
		e.Labels = techLabels(string(main[1]))
		if len(e.Labels) == 0 {
			break
		}
		e.Source, e.Status = u.String(), "found"
		return 0
	}
	e.Status = "no_match"
	return 0
}
