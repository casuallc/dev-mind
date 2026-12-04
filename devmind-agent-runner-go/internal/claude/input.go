package claude

import "strings"

type Image struct{ MediaType, Data string }

func Args(model, mode, resumeID string) []string {
	if mode == "" {
		mode = "default"
	}
	args := []string{"-p", "--input-format", "stream-json", "--output-format", "stream-json",
		"--verbose", "--permission-mode", mode}
	if model != "" {
		args = append(args, "--model", model)
	}
	if resumeID != "" {
		args = append(args, "--resume", resumeID)
	}
	return args
}

func UserMessage(text string, images []Image) map[string]any {
	content := make([]map[string]any, 0, len(images)+1)
	for _, image := range images {
		content = append(content, map[string]any{"type": "image", "source": map[string]any{
			"type": "base64", "media_type": image.MediaType, "data": image.Data,
		}})
	}
	if strings.TrimSpace(text) != "" || len(content) == 0 {
		content = append(content, map[string]any{"type": "text", "text": text})
	}
	return map[string]any{"type": "user", "message": map[string]any{"role": "user", "content": content}}
}

func PermissionResult(requestID string, accepted bool, scope string) map[string]any {
	result := map[string]any{"type": "permission_result", "permission_request_id": requestID, "permission": "deny"}
	if accepted {
		result["permission"] = "allow"
		if scope != "" {
			result["scope"] = scope
		}
	}
	return result
}
