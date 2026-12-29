"""Synthetic contact, identifier and business-policy regressions."""

import hashlib
import json
from pathlib import Path
from typing import Any

import pytest

from pulseflow_agent.security.pii_guardrail import PiiBlockedError, PiiGuardrail
from pulseflow_agent.security.structured_pii import StructuredPiiDetector

FIXTURE = json.loads(
    (Path(__file__).parents[1] / "fixtures/pii_local_cases.json").read_text(encoding="utf-8")
)
SAVED = FIXTURE["cases"]


# 验证保存的合成语料摘要保持封存值，避免回归数据被静默修改。
def test_saved_synthetic_corpus_keeps_original_sealed_hash() -> None:
    canonical = json.dumps(SAVED, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode(
        "utf-8"
    )
    assert len(SAVED) == 100
    assert hashlib.sha256(canonical).hexdigest() == FIXTURE["corpus_sha256"]


@pytest.mark.parametrize("case", SAVED, ids=[row["id"] for row in SAVED])
def test_synthetic_policy(case: dict[str, Any]) -> None:
    text = case["text"]
    expected = case["entities"]
    if expected or case["expected_business_policy_block"]:
        with pytest.raises(PiiBlockedError):
            PiiGuardrail().check(text)
    else:
        PiiGuardrail().check(text)
    # Explicit name labels are blocked by field policy, not semantic NER.
    assert [
        (e.start, e.end, e.normalized_family) for e in StructuredPiiDetector().detect(text)
    ] == [(e["start"], e["end"], e["family"]) for e in expected if e["family"] != "NAME"]
