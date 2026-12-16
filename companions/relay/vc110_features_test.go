package main

import (
	"strings"
	"testing"
)

func TestVC110IntentBriefPromptAndProjection(t *testing.T) {
	in := &planV2Input{
		TaskID:       "task_" + strings.Repeat("b", 32),
		Step:         1,
		Goal:         "帮我在BOSS直聘投递C++后端岗位，不能重复投递同一个公司",
		Package:      "com.wangzan101.mika.dev",
		Capabilities: []string{"open_app", "tap", "swipe", "back", "wait", "finish", "fail"},
	}
	var trace planV2Trace
	g1 := planV2Grammar(in, trace)
	if !strings.Contains(g1, "intent_brief") || !strings.Contains(g1, "先理解意图") {
		t.Fatalf("expected Step 1 grammar to request intent_brief, got:\n%s", g1)
	}

	// Once Intent is populated on Step 2 with no revision note, grammar drops the Step 1 prompt
	// and context projection feeds IntentBrief back to the model.
	trace.Intent = &planV2IntentBrief{
		Mode:         "execute",
		Target:       "C++后端岗位",
		Prohibitions: "不重复投递同一公司",
		DoneWhen:     "投递完成或达到上限",
	}
	in.Step = 2
	g2 := planV2Grammar(in, trace)
	if strings.Contains(g2, "先理解意图") {
		t.Fatalf("did not expect Step 1 intent prompt when Intent already exists without RevisionNote")
	}
	proj := planV2ProjectContext(in, trace, "")
	if proj.IntentBrief == nil || proj.IntentBrief.Target != "C++后端岗位" {
		t.Fatalf("expected IntentBrief in context projection, got %#v", proj.IntentBrief)
	}

	// Mid-task steering revision must re-trigger intent understanding.
	in.RevisionNote = "只投北京上海，跳过嵌入式"
	g3 := planV2Grammar(in, trace)
	if !strings.Contains(g3, "先理解意图") {
		t.Fatalf("expected steering revision to re-trigger intent_brief prompt")
	}
}

func TestVC110IntentBriefParseAndSanitize(t *testing.T) {
	raw := `{"action_type":"open_app","package_name":"com.hpbr.bosszhipin","thought_summary":"先理解意图后打开BOSS直聘。","intent_brief":{"mode":"EXECUTE","target":"C++与Linux后端岗位","prohibitions":"不能重复投递同一公司，密码:123456","done_when":"投递40次或满半小时"}}`
	act, err := parsePlanV2Action(raw)
	if err != nil {
		t.Fatalf("parsePlanV2Action failed: %v", err)
	}
	if act.intentBrief == nil {
		t.Fatalf("expected parsed intentBrief")
	}
	if act.intentBrief.Mode != "execute" {
		t.Fatalf("expected normalized mode=execute, got %q", act.intentBrief.Mode)
	}
	if strings.Contains(act.intentBrief.Prohibitions, "123456") {
		t.Fatalf("expected secret in intent_brief to be redacted, got %q", act.intentBrief.Prohibitions)
	}

	// Malformed intent_brief must NOT fail a valid Android action.
	malformed := `{"action_type":"back","thought_summary":"返回上一页。","intent_brief":"not-an-object"}`
	act2, err := parsePlanV2Action(malformed)
	if err != nil {
		t.Fatalf("malformed optional intent_brief should not reject action: %v", err)
	}
	if act2.Type != "back" || act2.intentBrief != nil {
		t.Fatalf("unexpected action=%#v intentBrief=%#v", act2, act2.intentBrief)
	}
}

func TestVC110IntentBriefExploreWriteSemantics(t *testing.T) {
	// 1. Readonly brief turns off WriteAllowed.
	trace := planV2Trace{
		Explore: &planV2ExploreState{Active: true, Budget: 35, WriteAllowed: true},
	}
	applyIntentBriefToExplore(&planV2Input{Goal: "看看岗位行情"}, &trace, &planV2IntentBrief{Mode: "readonly"})
	if trace.Explore.WriteAllowed {
		t.Fatalf("expected readonly intent_brief to set WriteAllowed=false")
	}

	// 2. Execute brief enables WriteAllowed on affirmative goal with dedup qualifier.
	trace.Explore.WriteAllowed = false
	applyIntentBriefToExplore(&planV2Input{Goal: "投递C++岗位，不能重复投递同一公司"}, &trace, &planV2IntentBrief{Mode: "execute"})
	if !trace.Explore.WriteAllowed {
		t.Fatalf("expected execute intent_brief to enable WriteAllowed for affirmative dedup goal")
	}

	// 3. Hard prohibition guard: even if LLM hallucinates mode:"execute", explicit "严禁投递" MUST stay read-only!
	trace.Explore.WriteAllowed = false
	applyIntentBriefToExplore(&planV2Input{Goal: "打开BOSS直聘浏览3个岗位，严禁投递"}, &trace, &planV2IntentBrief{Mode: "execute"})
	if trace.Explore.WriteAllowed {
		t.Fatalf("explicit prohibition goal must NEVER have WriteAllowed enabled by LLM intent_brief")
	}
}
