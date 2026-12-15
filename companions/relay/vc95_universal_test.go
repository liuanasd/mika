package main

import (
	"testing"
)

func TestVC95HybridL2AcceptsNativeControlsAndUniversalCoordinateGestures(t *testing.T) {
	in := fixtureV36Image(t)
	in.AllowVisionRegion = true
	in.Package = "com.hpbr.bosszhipin"
	in.Capabilities = []string{
		"open_app", "tap", "double_tap", "long_press", "swipe", "drag",
		"multi_touch", "input_text", "scroll", "back", "home", "finish", "wait", "observe", "fail",
	}
	in.Controls = []planV2Node{
		{
			Ref:       "e1",
			Role:      "TextView",
			Resource:  "com.hpbr.bosszhipin:id/tv_job_name",
			Text:      "C++开发实习生",
			Clickable: false,
			Bounds:    []int{50, 220, 760, 290},
		},
		{
			Ref:       "e2",
			Role:      "EditText",
			Resource:  "com.hpbr.bosszhipin:id/et_search",
			Hint:      "搜索职位、公司",
			Editable:  true,
			Clickable: true,
			Bounds:    []int{80, 90, 920, 150},
		},
	}
	if code := in.validateObservation(); code != "" {
		t.Fatalf("hybrid L2 frame with native controls should pass validateObservation, got %q", code)
	}

	g := installGateway(t)
	run := &planV2Run{
		Offered: &in,
		Trace:   planV2Trace{Steps: []planV2TraceStep{{Number: 1, ActionType: "open_app"}}},
	}
	cases := []struct {
		name string
		raw  string
	}{
		{"l2_direct_xy_tap", `{"action_type":"tap","x":410,"y":255,"thought_summary":"点击第一个C++开发实习生职位卡片。"}`},
		{"l2_native_ref_tap", `{"action_type":"tap","target_ref":"e1","thought_summary":"直接点击职位卡片控件。"}`},
		{"l2_unboxed_vision_region", `{"action_type":"tap","vision_region":{"display_id":0,"x_min":100,"y_min":500,"x_max":300,"y_max":620,"confidence":0.92},"thought_summary":"点击未命中OCR框的图标区域。"}`},
		{"l2_targetless_swipe", `{"action_type":"swipe","direction":"up","thought_summary":"向上滑动查看更多岗位。"}`},
		{"l2_xy_swipe", `{"action_type":"swipe","x":500,"y":750,"direction":"up","thought_summary":"从屏幕中下部向上滑动。"}`},
		{"l2_targetless_scroll", `{"action_type":"scroll","direction":"down","thought_summary":"向下滚动列表。"}`},
		{"l2_drag", `{"action_type":"drag","x1":500,"y1":780,"x2":500,"y2":260,"duration_ms":350,"thought_summary":"拖动列表翻页。"}`},
		{"l2_double_tap", `{"action_type":"double_tap","x":500,"y":500,"thought_summary":"双击画面中心。"}`},
		{"l2_input_ref", `{"action_type":"input_text","target_ref":"e2","text":"C++实习","thought_summary":"在搜索框输入C++实习。"}`},
		{"l2_input_xy", `{"action_type":"input_text","x":500,"y":120,"text":"C++实习","thought_summary":"点击坐标输入搜索词。"}`},
		{"l2_pure_vision_finish", `{"action_type":"finish","text":"已进入C++开发实习生详情页。","thought_summary":"确认页面已展示职位详情，任务完成。"}`},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			act, err := parsePlanV2ActionForFrame(tc.raw, &in)
			if err != nil {
				t.Fatalf("decode failed for %s: %v", tc.name, err)
			}
			if reason := g.control.checkPlanV2Action(&in, run, act); reason != "" {
				t.Fatalf("checkPlanV2Action rejected %s with %q", tc.name, reason)
			}
		})
	}
}
