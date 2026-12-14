package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"html"
	"io"
	"mime"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	planV2HelpHost     = "support.google.com"
	planV2HelpOrigin   = "https://" + planV2HelpHost
	planV2HelpMaxBytes = maxWebDecodeBytes
)

// In addition to RFC1918, exclude special-purpose/reserved
// blocks that IsGlobalUnicast alone accepts, including fake-IP DNS pools.
var planV2NonPublic = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"), netip.MustParsePrefix("100.64.0.0/10"),
	netip.MustParsePrefix("192.0.0.0/24"), netip.MustParsePrefix("192.0.2.0/24"),
	netip.MustParsePrefix("192.88.99.0/24"), netip.MustParsePrefix("198.18.0.0/15"),
	netip.MustParsePrefix("198.51.100.0/24"), netip.MustParsePrefix("203.0.113.0/24"),
	netip.MustParsePrefix("240.0.0.0/4"),
	netip.MustParsePrefix("2001::/23"), netip.MustParsePrefix("2001:db8::/32"),
	netip.MustParsePrefix("2002::/16"), netip.MustParsePrefix("3fff::/20"),
}

var planV2PublicIPv6 = netip.MustParsePrefix("2000::/3")

func planV2HelpDial(ctx context.Context, host, address string) (net.Conn, error) {
	if address != host+":443" {
		return nil, errInvalidRunJSON
	}
	hosts, err := net.DefaultResolver.LookupNetIP(ctx, "ip", host+".")
	if err != nil || len(hosts) == 0 {
		return nil, errInvalidRunJSON
	}
	dst := hosts[0].Unmap()
	for _, h := range hosts {
		h = h.Unmap()
		if (!h.Is4() && !planV2PublicIPv6.Contains(h)) || !h.IsGlobalUnicast() || h.IsPrivate() || h.IsLoopback() || h.IsLinkLocalUnicast() {
			return nil, errInvalidRunJSON
		}
		if dst.Is6() && h.Is4() {
			dst = h
		}
		for _, reserved := range planV2NonPublic {
			if reserved.Contains(h) {
				return nil, errInvalidRunJSON
			}
		}
	}
	// Pin a checked address: no second DNS lookup. HTTPS still verifies
	// the original hostname. No environment proxy, cookies or model key.
	return (&net.Dialer{Timeout: 2 * time.Second}).DialContext(ctx, "tcp", net.JoinHostPort(dst.String(), "443"))
}

var planV2HelpArticle = regexp.MustCompile(`^/(android|accessibility/android|files)/answer/[1-9][0-9]{3,11}$`)

func (d planV2HelpTopic) article(path string) bool {
	section, _, _ := strings.Cut(d.section, "/topic/")
	section = strings.TrimSuffix(section, "/")
	return strings.HasPrefix(path, "/"+section+"/answer/") && planV2HelpArticle.MatchString(path)
}

func (d planV2HelpTopic) accepts(u *url.URL, index bool) bool {
	if u == nil || u.Scheme != "https" || u.Host != planV2HelpHost || u.User != nil || u.Opaque != "" ||
		u.RawQuery != "hl=en" || u.Fragment != "" || u.RawPath != "" {
		return false
	}
	if index {
		return u.Path == "/"+d.section
	}
	return d.article(u.Path)
}

func (s *planV2WebSource) document(ctx context.Context, fence *stepKnowledgeFence, cfg planV2WebConfig, address string, def planV2HelpTopic, index bool) (planV2HelpDocument, time.Duration) {
	u, err := url.Parse(address)
	if err != nil || !def.accepts(u, index) {
		return planV2HelpDocument{}, 0
	}
	raw, delay := s.publicGET(ctx, fence, cfg, address, "text/html")
	if raw == nil || planV2HelpChallenge.Match(raw) {
		return planV2HelpDocument{}, delay
	}
	return planV2ReadHelp(bytes.NewReader(raw), def, index), 0
}

// A turn may use different adapters, but they all share this one meter.
// Prevent accidental fan-out even inside an already reserved lookup group.
type webHTTPUsage struct {
	used, oversized int
}
type webHTTPBudget struct {
	mu    sync.Mutex
	busy  bool
	usage webHTTPUsage
}

func (b *webHTTPBudget) snapshot() webHTTPUsage {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.usage
}
func (b *webHTTPBudget) exhausted() bool {
	return b.snapshot().used >= planV2HTTPMax
}
func (b *webHTTPBudget) restore(step int, web []planV2WebEvidence) {
	prior := 0
	for _, e := range web {
		if e.Step == step {
			prior += min(planV2HTTPMax, max(0, e.HTTPRequests))
		}
	}
	b.mu.Lock()
	b.usage.used = max(b.usage.used, prior)
	b.mu.Unlock()
}
func (b *webHTTPBudget) begin() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.busy || b.usage.used >= planV2HTTPMax {
		return false
	}
	b.busy = true
	b.usage.used++
	return true
}
func (b *webHTTPBudget) finish(oversized bool) {
	b.mu.Lock()
	if oversized {
		b.usage.oversized++
	}
	b.busy = false
	b.mu.Unlock()
}

// Every call constructs a new request. No redirect (including same-host
// tracking, login or challenge redirects) is allowed to cause a second GET.
func (s *planV2WebSource) publicGET(ctx context.Context, fence *stepKnowledgeFence, cfg planV2WebConfig, address, accept string) ([]byte, time.Duration) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, address, nil)
	if err != nil || !cfg.permits(req.URL) || fence == nil || !fence.beforeNetwork(ctx) || cfg != s.config() {
		return nil, 0
	}
	req.Header.Set("Accept", accept)
	req.Header.Set("User-Agent", "Mika-Android-Help/1.0")
	client := &http.Client{
		Transport: &http.Transport{
			DisableKeepAlives:      true,
			MaxResponseHeaderBytes: 32 << 10,
			ResponseHeaderTimeout:  3 * time.Second,
			TLSHandshakeTimeout:    2 * time.Second,
			DialContext: func(_ context.Context, _, addr string) (net.Conn, error) {
				return planV2HelpDial(ctx, req.URL.Host, addr)
			},
		},
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	if s.transport != nil {
		client.Transport = s.transport
	}
	// Charge every attempted GET, including network errors and throttles.
	// Hold only this in-memory slot, never a database transaction, over I/O.
	if ctx.Err() != nil || !fence.web.begin() {
		return nil, 0
	}
	oversized := false
	defer func() { fence.web.finish(oversized) }()
	resp, err := client.Do(req)
	if err != nil {
		return nil, 0
	}
	defer resp.Body.Close()
	if resp.StatusCode == 429 || resp.StatusCode == 503 {
		delay := time.Minute
		h := strings.TrimSpace(resp.Header.Get("Retry-After"))
		if at, err := http.ParseTime(h); err == nil {
			delay = max(delay, time.Until(at))
		} else if sec, err := strconv.ParseUint(h, 10, 32); err == nil {
			delay = max(delay, time.Duration(sec)*time.Second)
		}
		return nil, delay
	}
	mimeType, _, err := mime.ParseMediaType(resp.Header.Get("Content-Type"))
	if err != nil || resp.StatusCode != 200 || mimeType != accept {
		return nil, 0
	}
	var raw []byte
	if accept == "text/html" && (cfg.backend == "duckduckgo" || cfg.backend == "searxng") {
		// Reject absurd multi-megabyte streams upfront, otherwise stream-read up
		// to maxWebDecodeBytes so real DuckDuckGo/search HTML pages parse cleanly.
		if resp.ContentLength > 4*1024*1024 {
			oversized = true
			return nil, 0
		}
		raw, err = readBoundedHTMLBody(resp.Body)
	} else {
		oversized = resp.ContentLength > maxWebDecodeBytes
		if oversized {
			return nil, 0
		}
		raw, err = readCompleteWebBody(resp.Body)
		oversized = err == errSearchTooLarge
	}
	if err != nil || ctx.Err() != nil || cfg != s.config() {
		return nil, 0
	}
	return raw, 0
}

type planV2HelpDocument struct {
	sha, path string
	labels    []string
}

// Only re-render symbols from this closed vocabulary. Never pass HTML,
// arbitrary page text, action suggestions, URLs or markup to the planner.
var planV2HelpLabels = func() map[string]string {
	labels := strings.Split("Settings|System|System update|About phone|Android version|Display|Display & touch|Auto-rotate screen|Auto-rotate|Screen rotation|Dark theme|Dark mode|Schedule|Color inversion|Color correction|Display size and text|Font size|Display size|Accessibility|Magnification|One-handed mode|Touch & hold delay|Live Caption|Caption preferences|Accessibility shortcuts|Short|Medium|Long|Quick Settings|Edit|Volume|Sound|Sound & vibration|Vibration & haptics|Battery|Battery Saver|Battery usage|Adaptive Battery|Storage|SD card|Files|Free up space|Storage manager|Apps|See all apps|App info|App battery usage|Notifications|App notifications|Notification history|Do Not Disturb|Modes|Digital Wellbeing & parental controls|Dashboard|Screen time|Network & internet|Internet|Wi-Fi|Hotspot & tethering|Wi-Fi hotspot|Bluetooth|Connected devices|Connection preferences|Pair new device|Quick Share|Airplane mode|Permissions|Permission manager|Security & privacy|Privacy|Languages|App languages|Gestures|Navigation mode|System navigation|Gesture navigation|3-button navigation|Screenshot|Power|Volume down|Recent|Recents|Browse|Search|Sort by|Sort|Name|Date|File size|Size|Internal storage|Categories|Downloads|Images|Videos|Documents|More|More options|Move to|Copy to|New folder", "|")
	out := make(map[string]string, len(labels))
	for _, v := range labels {
		out[strings.ToLower(v)] = v
	}
	return out
}()

var planV2HelpHref = regexp.MustCompile(`(?i)\shref=["'](?:https://support\.google\.com)?(/[a-z/]+/answer/[0-9]+)[?"'#]`)

// Only simple anchors on the publisher's live index and emphasized public
// labels inside the resulting article are supported. Unfamiliar markup is
// a miss. A complete bounded body digest binds the evidence to its source.
// Large embedded scripts/styles never become whole Go strings or a DOM.
func planV2ReadHelp(body io.Reader, def planV2HelpTopic, index bool) planV2HelpDocument {
	var out planV2HelpDocument
	h := sha256.New()
	limit := &io.LimitedReader{R: body, N: planV2HelpMaxBytes + 1}
	scan := bufio.NewReaderSize(io.TeeReader(limit, h), 32<<10)
	var link string
	var inArticle, titleMatches, overflow bool
	for {
		part, err := scan.ReadSlice('>')
		if err == io.EOF {
			break
		}
		if err == bufio.ErrBufferFull {
			overflow = true
			link = ""
			continue
		}
		if err != nil {
			return planV2HelpDocument{}
		}
		n := bytes.LastIndexByte(part, '<')
		if n < 0 || overflow || n > 1024 || len(part)-n > 2048 {
			overflow = false
			link = ""
			continue
		}
		tag := part[n : len(part)-1]
		if index {
			if out.path != "" {
				continue
			}
			if bytes.Equal(tag, []byte("</a")) && link != "" && strings.Contains(planV2HelpText(part[:n]), def.title) {
				out.path = link
			}
			link = ""
			if bytes.HasPrefix(tag, []byte("<a ")) {
				if m := planV2HelpHref.FindSubmatch(tag); m != nil && def.article(string(m[1])) {
					link = string(m[1])
				}
			}
			continue
		}
		switch {
		case bytes.HasPrefix(tag, []byte("<article ")) || bytes.Equal(tag, []byte("<article")):
			inArticle = true
		case bytes.Equal(tag, []byte("</article")):
			inArticle = false
		case inArticle && bytes.Equal(tag, []byte("</h1")):
			titleMatches = strings.Contains(planV2HelpText(part[:n]), def.title)
		case inArticle && titleMatches && len(out.labels) < 10 && (bytes.Equal(tag, []byte("</b")) || bytes.Equal(tag, []byte("</strong"))):
			if label, ok := planV2HelpLabels[planV2HelpText(part[:n])]; ok && !slices.Contains(out.labels, label) {
				out.labels = append(out.labels, label)
			}
		}
	}
	if limit.N <= 0 {
		return planV2HelpDocument{}
	}
	out.sha = hex.EncodeToString(h.Sum(nil))
	return out
}

func planV2HelpText(b []byte) string {
	return strings.ToLower(strings.Join(strings.Fields(html.UnescapeString(string(b))), " "))
}
