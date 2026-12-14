package main

import (
	"net/url"
	"regexp"
	"strings"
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
		return (planV2SearchEndpoint(cfg.endpoint) && cfg.endpoint == "https://"+u.Host+u.Path && u.RawQuery != "") || planV2PublicDoc(u)
	case "duckduckgo":
		return cfg.endpoint == duckSearchEndpoint && cfg.endpoint == "https://"+u.Host+u.Path && u.RawQuery != ""
	}
	return false
}

var (
	planV2HelpMain      = regexp.MustCompile(`(?is)<(?:article|main)\b[^>]*>(.*?)</(?:article|main)>`)
	planV2HelpChallenge = regexp.MustCompile(`(?i)(?:cf-chl-|<title>[^<]*(?:just a moment|verify you|security check|captcha|log in|sign in|access denied))`)
)
