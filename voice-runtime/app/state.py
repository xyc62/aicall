"""In-memory runtime state and Python 3.13-compatible PCM audio utilities (numpy replaces removed audioop)."""
from __future__ import annotations

import os
import sys
import time
from collections import OrderedDict
from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Any

import numpy as np

MAX_PREGEN_TRACKED = 100


def pcm16_rms(pcm_bytes: bytes) -> int:
    """Compute RMS energy for signed 16-bit little-endian mono PCM (replaces stdlib audioop.rms removed in Py3.13)."""
    if not pcm_bytes or len(pcm_bytes) < 2:
        return 0
    usable = len(pcm_bytes) - (len(pcm_bytes) % 2)
    samples = np.frombuffer(pcm_bytes[:usable], dtype="<i2").astype(np.float64)
    if samples.size == 0:
        return 0
    return int(np.sqrt(np.mean(samples * samples)))


@dataclass
class RuntimeState:
    started_at: float = field(default_factory=time.time)
    bootstrapped: bool = False
    infra_version: int = 0
    last_sync_at: str = ""
    bootstrap_error: str = ""
    configs: dict[str, dict[str, Any]] = field(default_factory=dict)
    lines: list[dict[str, Any]] = field(default_factory=list)
    shield_rules: list[dict[str, Any]] = field(default_factory=list)
    blacklist_phones: set[str] = field(default_factory=set)
    compiled_scripts: dict[str, dict[str, Any]] = field(default_factory=dict)
    active_calls: dict[str, dict[str, Any]] = field(default_factory=dict)
    active_media_streams: dict[str, dict[str, Any]] = field(default_factory=dict)
    pregen_jobs: "OrderedDict[str, dict[str, Any]]" = field(default_factory=OrderedDict)

    def apply_infra(
        self,
        configs: dict[str, dict[str, Any]],
        lines: list[dict[str, Any]],
        infra_version: int = 0,
        shield_rules: list[dict[str, Any]] | None = None,
        blacklist_phones: list[str] | None = None,
        compiled_scripts: dict[str, dict[str, Any]] | None = None,
    ) -> bool:
        """Apply infra snapshot only if version is newer or equal (prevents stale bootstrap overwriting fresh reload)."""
        if infra_version and infra_version < self.infra_version:
            return False
        if infra_version:
            self.infra_version = infra_version
        self.configs = configs or {}
        self.lines = lines or []
        if shield_rules is not None:
            self.shield_rules = shield_rules
        if blacklist_phones is not None:
            self.blacklist_phones = set(blacklist_phones)
        if compiled_scripts is not None:
            self.compiled_scripts = {str(k): v for k, v in compiled_scripts.items()}
        self.bootstrapped = True
        self.bootstrap_error = ""
        self.last_sync_at = datetime.now(timezone.utc).isoformat()
        return True

    def load_script(self, compiled_graph: dict[str, Any]) -> str:
        sid = str(compiled_graph.get("scriptId") or "")
        if sid:
            self.compiled_scripts[sid] = compiled_graph
        return sid

    def record_pregen(self, voice_id: str, job: dict[str, Any]) -> None:
        self.pregen_jobs[voice_id] = job
        self.pregen_jobs.move_to_end(voice_id)
        while len(self.pregen_jobs) > MAX_PREGEN_TRACKED:
            self.pregen_jobs.popitem(last=False)

    def metrics_snapshot(self) -> dict[str, Any]:
        return {
            "service": "aicall-voice-runtime",
            "pythonVersion": f"{sys.version_info.major}.{sys.version_info.minor}.{sys.version_info.micro}",
            "pid": os.getpid(),
            "uptimeSec": int(time.time() - self.started_at),
            "bootstrapped": self.bootstrapped,
            "infraVersion": self.infra_version,
            "bootstrapError": self.bootstrap_error,
            "lastSyncAt": self.last_sync_at,
            "configSections": len(self.configs),
            "loadedLines": len(self.lines),
            "enabledLines": sum(1 for l in self.lines if l.get("enabled")),
            "shieldRules": len(self.shield_rules),
            "blacklistCount": len(self.blacklist_phones),
            "compiledScripts": len(self.compiled_scripts),
            "activeCalls": len(self.active_calls),
            "activeMediaStreams": len(self.active_media_streams),
            "pregenJobs": len(self.pregen_jobs),
            "asrProvider": str((self.configs.get("asr") or {}).get("provider") or "aliyun"),
            "ttsProvider": str((self.configs.get("tts") or {}).get("cloneEngine") or "qianwen"),
            "bgeEnabled": bool((self.configs.get("bge") or {}).get("enabled")),
            "llmConfigured": bool((self.configs.get("llm") or {}).get("enabled") and (self.configs.get("llm") or {}).get("apiKey")),
            "lines": [
                {
                    "id": l.get("id"),
                    "name": l.get("name"),
                    "enabled": bool(l.get("enabled")),
                    "mediaTransport": l.get("mediaTransport", "rtp"),
                    "status": "ready" if l.get("enabled") else "offline",
                }
                for l in self.lines
            ],
        }
