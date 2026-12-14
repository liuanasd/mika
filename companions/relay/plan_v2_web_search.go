package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"html"
	"io"
	"net/url"
	"regexp"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	duckSearchEndpoint  = "https://html.duckduckgo.com/html/"
	maxSearchCandidates = 12
)

var (
	errSearchUnconfigured = errors.New("WEB_SEARCH_UNCONFIGURED")
	errSearchTimeout      = errors.New("WEB_SEARCH_TIMEOUT")
	errSearchThrottled    = errors.New("WEB_SEARCH_RATE_LIMITED")
	errSearchInvalid      = errors.New("WEB_SEARCH_INVALID")
	errSearchTooLarge     = errors.New("WEB_SEARCH_RESPONSE_TOO_LARGE")
	errSearchUnavailable  = errors.New("WEB_SEARCH_UNAVAILABLE")
)

func decodeBoundedWebBody(r io.Reader) ([]byte, error) {
	return io.ReadAll(io.LimitReader(r, maxWebDecodeBytes))
}

// readBoundedHTMLBody reads at most maxWebDecodeBytes of UTF-8 HTML so large
// search/help pages (such as DuckDuckGo HTML) can still extract top result
// cards without exceeding the 64 MiB memory budget.
func readBoundedHTMLBody(r io.Reader) ([]byte, error) {
	raw, err := decodeBoundedWebBody(r)
	if err != nil {
		return nil, errSearchUnavailable
	}
	// Trim any partial UTF-8 sequence at the truncation boundary (at most 3 bytes).
	for n := 0; n < 3 && len(raw) > 0 && !utf8.Valid(raw); n++ {
		raw = raw[:len(raw)-1]
	}
	if !utf8.Valid(raw) {
		return nil, errSearchInvalid
	}
	return raw, nil
}

// The public helper returns a bounded prefix. Structured JSON evidence requires
// a complete body: a valid prefix plus trailing bytes is not valid JSON.
func readCompleteWebBody(r io.Reader) ([]byte, error) {
	raw, err := decodeBoundedWebBody(r)
	if err != nil {
		return nil, errSearchUnavailable
	}
	if len(raw) == maxWebDecodeBytes {
		var sentinel [1]byte
		if _, err := io.ReadFull(r, sentinel[:]); err == nil {
			return nil, errSearchTooLarge
		} else if err != io.EOF {
			return nil, errSearchUnavailable
		}
	}
	if !utf8.Valid(raw) {
		return nil, errSearchInvalid
	}
	return raw, nil
}

func cleanSearchText(raw string) string {
	text := html.UnescapeString(planV2DropMarkup.ReplaceAllString(raw, " "))
	text = strings.Map(func(r rune) rune {
		if r == '[' || r == ']' || unicode.IsControl(r) || unicode.Is(unicode.Cf, r) {
			return ' '
		}
		return r
	}, text)
	text = strings.Join(strings.Fields(text), " ")
	if len(text) > 600 {
		text = text[:600]
		for !utf8.ValidString(text) {
			text = text[:len(text)-1]
		}
	}
	return text
}

func sanitizeUntrustedWebSnippet(raw string) string {
	return "[UNTRUSTED_WEB_DATA] " + cleanSearchText(raw) + " [/UNTRUSTED_WEB_DATA]"
}

// One ephemeral backend for one validated public query. No templates,
// caller-provided client, ambient credentials or arbitrary result URLs.
type httpSearchBackend struct {
	source   *planV2WebSource
	fence    *stepKnowledgeFence
	cfg      planV2WebConfig
	query    planV2TechQuery
	digest   string
	cooldown time.Duration
}

func webDigest(raw []byte) string {
	sum := sha256.Sum256(raw)
	return hex.EncodeToString(sum[:])
}

func (b *httpSearchBackend) Search(ctx context.Context, query string, maxResults int) ([]WebResult, error) {
	if b == nil || b.source == nil || b.cfg.backend == "" || b.cfg.endpoint == "" {
		return nil, errSearchUnconfigured
	}
	if query == "" || query != b.query.terms() || maxResults < 1 {
		return nil, errSearchInvalid
	}
	args := url.Values{"q": {query}}
	var accept string
	switch {
	case b.cfg.backend == "searxng" && planV2SearchEndpoint(b.cfg.endpoint):
		accept = "application/json"
		args.Set("format", "json")
		args.Set("language", "en")
		args.Set("safesearch", "2")
		args.Set("categories", "general")
	case b.cfg.backend == "duckduckgo" && b.cfg.endpoint == duckSearchEndpoint:
		accept = "text/html"
	default:
		return nil, errSearchUnconfigured
	}

	ctx, cancel := context.WithTimeout(ctx, 4500*time.Millisecond)
	defer cancel()
	raw, delay := b.source.publicGET(ctx, b.fence, b.cfg, b.cfg.endpoint+"?"+args.Encode(), accept)
	b.cooldown = delay
	if raw == nil {
		switch {
		case delay > 0:
			return nil, errSearchThrottled
		case ctx.Err() != nil:
			return nil, errSearchTimeout
		default:
			return nil, errSearchUnavailable
		}
	}
	var err error
	var results []WebResult
	if b.cfg.backend == "duckduckgo" {
		results, err = duckResults(raw)
	} else {
		results, err = searxResults(raw)
	}
	if err != nil {
		return nil, err
	}
	b.digest = webDigest(raw)
	var out []WebResult
	for _, hit := range results {
		if len(hit.URL) > 256 || len(hit.Title) > 512 || !b.query.relevant(hit.Title) {
			continue
		}
		u, err := url.Parse(hit.URL)
		if err != nil || !planV2PublicDoc(u) || u.String() != hit.URL {
			continue
		}
		hit.Title = sanitizeUntrustedWebSnippet(hit.Title)
		hit.Snippet = sanitizeUntrustedWebSnippet(hit.Snippet)
		out = append(out, hit)
		if len(out) == min(maxResults, maxSearchCandidates) {
			break
		}
	}
	return out, nil
}

func searxResults(raw []byte) ([]WebResult, error) {
	// Validate the complete envelope before retaining at most twelve hits.
	// A small response may otherwise materialize thousands of empty structs.
	var page struct {
		Results json.RawMessage `json:"results"`
	}
	if json.Unmarshal(raw, &page) != nil {
		return nil, errSearchInvalid
	}
	d := json.NewDecoder(bytes.NewReader(page.Results))
	if token, err := d.Token(); err != nil || token != json.Delim('[') {
		return nil, errSearchInvalid
	}
	var out []WebResult
	for len(out) < maxSearchCandidates && d.More() {
		var result struct {
			WebResult
			Content string `json:"content"`
		}
		if d.Decode(&result) != nil {
			return nil, errSearchInvalid
		}
		hit := result.WebResult
		if result.Content != "" {
			hit.Snippet = result.Content
		}
		out = append(out, hit)
	}
	return out, nil
}

var (
	duckAnchor    = regexp.MustCompile(`(?is)<a\b([^>]*\sclass\s*=\s*["'][^"']*\bresult__a\b[^"']*["'][^>]*)>(.*?)</a\s*>`)
	duckHref      = regexp.MustCompile(`(?i)\shref\s*=\s*["']([^"']+)["']`)
	duckSnippet   = regexp.MustCompile(`(?is)<(?:a|div)\b[^>]*\sclass\s*=\s*["'][^"']*\bresult__snippet\b[^"']*["'][^>]*>(.*?)</(?:a|div)\s*>`)
	duckChallenge = regexp.MustCompile(`(?i)anomaly-modal|challenge-form|anomaly\.js`)
)

// Decode the one known provider link wrapper locally. Do not request it.
// The destination must still pass the same canonical vendor URL policy.
func duckResultURL(link string) string {
	link = html.UnescapeString(link)
	if strings.HasPrefix(link, "//") {
		link = "https:" + link
	}
	u, err := url.Parse(link)
	if err != nil || !planV2CleanURL(u) || u.String() != link {
		return ""
	}
	if u.Host != "duckduckgo.com" && u.Host != "html.duckduckgo.com" {
		return link
	}
	args, err := url.ParseQuery(u.RawQuery)
	if err != nil || u.Path != "/l/" || len(args["uddg"]) != 1 {
		return ""
	}
	return args.Get("uddg")
}

// Parse only the known result title and adjacent snippet classes. Snippets
// stop at the next recognized title, even when its URL is later rejected.
func duckResults(raw []byte) ([]WebResult, error) {
	if planV2HelpChallenge.Match(raw) || duckChallenge.Match(raw) {
		return nil, errSearchInvalid
	}
	anchors := duckAnchor.FindAllSubmatchIndex(raw, maxSearchCandidates+1)
	if len(anchors) == 0 {
		return nil, errSearchInvalid
	}
	var out []WebResult
	for i, a := range anchors[:min(len(anchors), maxSearchCandidates)] {
		link := duckHref.FindSubmatch(raw[a[2]:a[3]])
		if link == nil {
			continue
		}
		end := len(raw)
		if i+1 < len(anchors) {
			end = anchors[i+1][0]
		}
		snippet := duckSnippet.FindSubmatch(raw[a[1]:end])
		if snippet == nil {
			continue
		}
		out = append(out, WebResult{Title: string(raw[a[4]:a[5]]), URL: duckResultURL(string(link[1])), Snippet: string(snippet[1])})
	}
	return out, nil
}

// The planner receives only closed public terms, not titles, links or prose.
// Ledger snippet digests separately from the actual publisher page proof.
func (s *planV2WebSource) configuredSearch(ctx context.Context, fence *stepKnowledgeFence, cfg planV2WebConfig, q planV2TechQuery, e *planV2WebEvidence) time.Duration {
	e.Index = cfg.backend
	b := &httpSearchBackend{source: s, fence: fence, cfg: cfg, query: q}
	var backend WebSearchBackend = b
	results, err := backend.Search(ctx, q.terms(), maxSearchCandidates)
	if err != nil || ctx.Err() != nil || s.config() != cfg {
		return b.cooldown
	}
	e.IndexSHA256 = b.digest
	e.Status = "no_match"
	for _, hit := range results {
		labels := techLabels(hit.Snippet)
		if len(labels) == 0 || !q.relevant(hit.Snippet) {
			continue
		}
		e.Source, e.SourceSHA256 = hit.URL, webDigest([]byte(hit.Snippet))
		e.Labels, e.Status, e.SnippetOnly = labels, "found", true
		return 0
	}
	// Preserve title-only SearXNG compatibility: at most one canonical
	// article GET after validating the live query, credentials fence and URL.
	if cfg.backend != "searxng" || len(results) == 0 || results[0].Snippet != sanitizeUntrustedWebSnippet("") {
		return 0
	}
	if fence.web.exhausted() {
		e.Status = "unavailable"
		return 0
	}
	hit := results[0]
	signalPlanV2Web(ctx, "fetching")
	e.Status = "unavailable"
	raw, delay := s.publicGET(ctx, fence, cfg, hit.URL, "text/html")
	if raw == nil || planV2HelpChallenge.Match(raw) {
		return delay
	}
	e.Status = "no_match"
	main := planV2HelpMain.FindSubmatch(raw)
	if main != nil && q.relevant(string(main[1])) {
		if labels := techLabels(string(main[1])); len(labels) > 0 {
			e.Source, e.SourceSHA256 = hit.URL, webDigest(raw)
			e.Labels, e.Status = labels, "found"
		}
	}
	return 0
}
