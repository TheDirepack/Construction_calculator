---
id: "2026-12-15-pool-board-pi-a-is-offline-netbird-unreachable-b"
type: "fact"
status: "active"
confidence: "inferred"
updated: "2026-12-15T04:17:15Z"
tags: []
supersedes: []
sources: []
---

Pool board pi-a is offline (netbird unreachable; broker release/reserve both SSH to it and time out, leaving the project lease l_50d2af stale and blocking the broker). Workaround verified 2026-12-14: pi-b is up and directly reachable via ssh root@pi-b.netbird.selfhosted with the default identity (no special key); it has 4 cores / 16 GB RAM.
