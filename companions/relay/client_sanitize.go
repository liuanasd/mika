package main

const cloudManagedPrompt = "CLOUD_MANAGED"

// clientFacingContract strips high-value cloud assets before any phone-facing
// JSON response. Compatible with frozen v0.6.0 (80): system_prompt stays
// non-blank so CloudWorkflow.validate / systemPrompt.isNotBlank() passes.
// Real prompt, L2 rules, and upstream model names stay cloud-only.
func clientFacingContract(c workflowContract) workflowContract {
	out := c
	out.IntentAliases = nil
	out.Prompt = cloudManagedPrompt
	out.L2Rules = []l2Rule{}
	out.Models = modelRoles{
		Fast:    cloudManagedPrompt,
		Planner: cloudManagedPrompt,
		Vision:  cloudManagedPrompt,
	}
	return out
}
