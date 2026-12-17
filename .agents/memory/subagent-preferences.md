---
name: subagent-preferences
description: "User welcomes subagents incl. Gemini/Antigravity, OpenCode free models and Codex; all hit quota limits often"
metadata:
  node_type: memory
  type: feedback
  originSessionId: 2ca220b2-5dc6-4348-b423-03aaf245b5f3
  modified: 2026-11-22T03:01:55.588Z
---

User explicitly encourages subagents, including cross-runtime ones via T3 delegate_task: Antigravity (Gemini, or its Claude Opus 5.5), free OpenCode models, and OpenAI Codex. Codex is NOT blocked (corrected 2026-11-21: it only failed once because the user's OpenAI budget ran out).
Reliability notes: Antigravity hit "no capacity"/quota (2026-11-20, and Opus 5.5 there ran out ~10 min in on 2026-11-21); OpenCode free models hit usage limits mid-task; Codex budget can run out. Claude children (claudeAgent) were reliable. When a named provider fails on quota, tell the user and ask before switching.
**Why:** user stated preferences on 2026-11-20 and corrected the Codex block on 2026-11-21.
**How to apply:** use the provider the user names; for unnamed low-stakes work any of these is fine. See [[construction-calc-vision]].

2026-11-24: Nemotron 3.5 Super VL (free, OpenRouter) labeling agents crashed with "Provider returned error" after opening many large images at once, and their first boxes were wrong (columns labelled panelboards). User chose to keep them running and relaunch crashed ones rather than stop. Tooling: `remote/vlm_label.sh` + `annotator/VLM_LABELING.md`; agent boxes are tagged `vlm_agent`, and the queue backup is `work/pool/label_queue_json_backup_20261124.tgz` on the remote.

Root cause found 2026-11-24: Nvidia's endpoint for nemotron-3.5-super-vl:free rejects any request with more than 13 images (HTTP 422 "input rejected by content safety screening", shown in T3 as "Provider returned error"). Image size doesn't matter. OpenCode resends the whole history, so an agent dies on its ~14th image. Detailed provider errors are in ~/.local/share/opencode/opencode.db, table session_message.
