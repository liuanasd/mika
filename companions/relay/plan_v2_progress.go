package main

import "context"

// Background tools can signal transitions only. In particular, query text,
// URLs, provider identifiers and upstream error bodies cannot be displayed.
type planV2ProgressKey struct{}

type planV2Signal struct {
	stage, summary, web string
}

func (signal planV2Signal) emit(ctx context.Context) {
	if notify, ok := ctx.Value(planV2ProgressKey{}).(chan planV2Signal); ok {
		select {
		case notify <- signal:
		default:
		}
	}
}

func signalPlanV2Retry(ctx context.Context) {
	planV2Signal{"重新规划", "正在重新思考，仍在处理这一步。", ""}.emit(ctx)
}

func signalPlanV2Web(ctx context.Context, status string) {
	switch status {
	case "searching":
		planV2Signal{"联网查询", "正在联网查找公开资料。", status}.emit(ctx)
	case "fetching":
		planV2Signal{"查阅资料", "正在查看公开资料，核实可用的方法。", status}.emit(ctx)
	case "found":
		planV2Signal{"核对资料", "找到了参考资料，正在结合当前页面核对。", status}.emit(ctx)
	case "reused":
		planV2Signal{"核对资料", "正在用已有的参考资料核对当前页面。", "found"}.emit(ctx)
	case "unavailable":
		planV2Signal{"继续探索", "暂时没有查到可用资料，正在尝试其他办法。", status}.emit(ctx)
	}
}

// Old checkpoints have no goal revision boundary. New checkpoints tell us
// exactly which frame starts a revision, including a retry of that frame.
func planV2RevisionBoundary(t *planV2Trace, step int) bool {
	revised, ok := any(t).(interface{ isRevisedPlanV2Step(int) bool })
	return ok && revised.isRevisedPlanV2Step(step)
}
