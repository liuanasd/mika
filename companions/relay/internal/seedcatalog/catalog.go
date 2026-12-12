package seedcatalog

// Concept is deliberately closed at conversion. These descriptions of
// structural properties are NOT rules, prompt text, approvals or UI actions.
type Concept string

const (
	visibility       Concept = "visibility_vs_listing"
	delta            Concept = "before_vs_after"
	discontinuity    Concept = "step_ordinals_with_gaps"
	inputPresent     Concept = "input_in_count_family"
	answerWithoutEnd Concept = "answer_without_termination"
	endWithoutAnswer Concept = "termination_without_answer"
)

// Fact is internal to offline review. It has no task/user/device identifiers,
// operational target, coordinates, arbitrary payload or executable template.
// Each occurrence is linked to the exact prompt segment or row digest.
type Fact struct {
	ID               string   `json:"id"`
	Revision         int      `json:"revision"`
	Namespace        string   `json:"namespace"`
	Lineage          string   `json:"lineage"`
	UpstreamRevision string   `json:"upstream_revision"`
	Concept          Concept  `json:"concept"`
	Support          []string `json:"support"`
	State            string   `json:"state"`
	Use              string   `json:"use"`
}

func (x *index) facts(profile int) ([]Fact, error) {
	out := make([]Fact, 0, 6)
	if profile == 0 {
		return out, nil
	}
	if profile < 1 || profile > 2 {
		return nil, errRefused
	}
	add := func(lineage, revision string, concept Concept, refs []string) {
		if len(refs) == 0 {
			return
		}
		out = append(out, Fact{
			ID: "seed:" + lineage + ":" + string(concept), Revision: 1, Namespace: x.Namespace,
			Lineage: lineage, UpstreamRevision: revision, Concept: concept,
			Support: refs, State: "candidate", Use: "offline_review_only",
		})
	}
	for i, obs := range x.Prompt.Observations {
		if !(i == 0 && obs.Concept == visibility && obs.Lines == "109-112" ||
			i == 1 && obs.Concept == delta && obs.Lines == "172-196") {
			return nil, errRefused
		}
		add("android_world", x.Prompt.Revision, obs.Concept, []string{x.Prompt.File.SHA + "#L" + obs.Lines})
	}
	if profile == 1 {
		return out, nil
	}

	// Aggregate structural risk, not transferable task labels. Even "reviewed"
	// and contiguous training rows do not carry a verified Mika outcome.
	refs := make(map[Concept][]string)
	seen := make(map[string]bool)
	for _, s := range x.Data.Episodes {
		if !s.Train || !s.Reviewed || s.Steps < 1 || s.Steps > 64 || len(s.SHA) != 64 ||
			s.Typed < 0 || s.Answers < 0 || s.Terminations < 0 ||
			s.Typed+s.Answers+s.Terminations > s.Steps || seen[s.SHA] {
			return nil, errRefused
		}
		seen[s.SHA] = true
		if len(s.Missing) > 0 {
			refs[discontinuity] = append(refs[discontinuity], s.SHA)
		}
		if s.Typed > 0 {
			refs[inputPresent] = append(refs[inputPresent], s.SHA)
		}
		if s.Answers > 0 && s.Terminations == 0 {
			refs[answerWithoutEnd] = append(refs[answerWithoutEnd], s.SHA)
		}
		if s.Answers == 0 && s.Terminations > 0 {
			refs[endWithoutAnswer] = append(refs[endWithoutAnswer], s.SHA)
		}
	}
	for _, c := range []Concept{discontinuity, inputPresent, answerWithoutEnd, endWithoutAnswer} {
		add("uni_gui_openmobile", x.Data.Revision, c, refs[c])
	}
	return out, nil
}

// View is never a release ticket. No selection, replay, error, missing private
// grant or source review can enable seeds in an authenticated execution.
type View struct {
	Manifest       string `json:"manifest_sha256"`
	Profile        int    `json:"candidate_profile"`
	Sequence       int    `json:"review_sequence"`
	PromptReview   string `json:"prompt_review"`
	DataReview     string `json:"dataset_review"`
	Candidates     []Fact `json:"candidates"`
	ColdStart      string `json:"cold_start"`
	Published      int    `json:"published"`
	DeviceEvidence string `json:"device_evidence"`
}

// Baseline is independent of bootstrap, consent, history, and availability
// of external sources. It never interprets an empty library as permission.
func Baseline() View {
	return View{
		ColdStart: "settings_readonly_v1_no_seed", Candidates: []Fact{},
		PromptReview: "not_loaded", DataReview: "not_loaded", DeviceEvidence: "NOT_RUN",
	}
}

// Snapshot is an offline candidate view under a pinned review journal. Do not
// infer device readiness or authorization from ColdStart. The existing Relay
// gates still decide whether a Settings read can be admitted at all.
func (j Journal) Snapshot() (View, error) {
	base := Baseline()
	x, err := reviewed()
	if err != nil {
		return base, err
	}
	state, err := j.replay()
	if err != nil {
		return base, err
	}
	facts, err := x.facts(state.profile)
	if err != nil {
		return base, err
	}
	base.Manifest, base.Profile, base.Candidates = manifestSHA, state.profile, facts
	base.Sequence = len(j.events)
	base.PromptReview = state.prompt.label()
	base.DataReview = state.data.label()
	return base, nil
}
