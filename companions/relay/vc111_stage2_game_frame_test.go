package main

import (
	"encoding/base64"
	"strings"
	"testing"
)

// TestStage2GameFrameBlackToWhiteVisualChangeDetection reproduces the audit's exact
// black-JPEG -> white-JPEG experiment under BOTH:
//  1) New client empty controls (len == 0), AND
//  2) Legacy client synthetic center placeholder box e1 [250,250,750,750].
func TestStage2GameFrameBlackToWhiteVisualChangeDetection(t *testing.T) {
	c := &controlPlane{}
	blackJPEG := transientJPEG(base64.StdEncoding.EncodeToString([]byte("\xff\xd8\xff\xe0BLACK_GAME_LOBBY\xff\xd9")))
	whiteJPEG := transientJPEG(base64.StdEncoding.EncodeToString([]byte("\xff\xd8\xff\xe0WHITE_MAIL_PANEL\xff\xd9")))

	for _, withLegacyPlaceholder := range []bool{false, true} {
		name := "empty_controls"
		var ctrls []planV2Node
		if withLegacyPlaceholder {
			name = "legacy_center_placeholder_e1"
			ctrls = []planV2Node{{
				Ref:        "e1",
				Role:       "VisualIcon",
				Clickable:  true,
				Scrollable: true,
				Bounds:     []int{250, 250, 750, 750},
			}}
		}
		t.Run(name, func(t *testing.T) {
			tr := &planV2Trace{TaskID: "task_" + strings.Repeat("2", 32)}
			in1 := &planV2Input{
				TaskID:        tr.TaskID,
				Step:          1,
				Package:       "com.tencent.tmgp.cf",
				Version:       "1.0",
				Controls:      ctrls,
				perceptionV33: perceptionV33{Level: "L2", Image: blackJPEG},
			}
			c.markPlanV2Progress(in1, tr)
			if tr.Unchanged {
				t.Fatal("step 1 must not be unchanged")
			}

			// Step 2: identical image -> MUST be Unchanged=true!
			in2Same := &planV2Input{
				TaskID:        tr.TaskID,
				Step:          2,
				Package:       "com.tencent.tmgp.cf",
				Version:       "1.0",
				Controls:      ctrls,
				perceptionV33: perceptionV33{Level: "L2", Image: blackJPEG},
			}
			c.markPlanV2Progress(in2Same, tr)
			if !tr.Unchanged {
				t.Fatal("identical JPEG frame must be marked Unchanged=true")
			}

			// Step 3: black -> white JPEG -> MUST be Unchanged=false!
			in3Diff := &planV2Input{
				TaskID:        tr.TaskID,
				Step:          3,
				Package:       "com.tencent.tmgp.cf",
				Version:       "1.0",
				Controls:      ctrls,
				perceptionV33: perceptionV33{Level: "L2", Image: whiteJPEG},
			}
			c.markPlanV2Progress(in3Diff, tr)
			if tr.Unchanged {
				t.Fatalf("%s: distinct black->white JPEG MUST be detected as changed (Unchanged=false)", name)
			}
		})
	}
}
