import re
from pathlib import Path
from zipfile import ZipFile

import pytest

from pulseflow_agent.agent.instructions import GROWTH_INVESTIGATOR_INSTRUCTIONS
from pulseflow_agent.mcp_server.server import TOOLS, WRITE
from pulseflow_agent.sop import SOP_VERSION, load_marketing_sop, sop_digest
from pulseflow_agent.sop.workbuddy import NAME, export


def test_skill_matches_shared_source_and_tool_registry(tmp_path: Path) -> None:
    export(tmp_path, set(TOOLS))
    with ZipFile(tmp_path / f"{NAME}.zip") as archive:
        assert archive.namelist() == [f"{NAME}/SKILL.md"]
        body = archive.read(f"{NAME}/SKILL.md").decode()
    assert SOP_VERSION in body and sop_digest() in body and "version: 1.1.1" in body
    for line in load_marketing_sop().splitlines():
        if line.startswith(("- 成功率", "- 仅一次", "- 预估人数")):
            assert line in body
    tools = set(re.findall(r"\b[a-z]+(?:_[a-z]+)+\b", body))
    assert tools - {
        "sent_at",
        "display_name",
        "display_name_en",
        "description_en",
        "description_zh",
    } == set(TOOLS)
    for term in ("Azure", "password", "token", "提案", "API_KEY", "Pydantic"):
        assert term.lower() not in body.lower()


def test_detect_outdated_or_invalid_export(tmp_path: Path) -> None:
    names = set(TOOLS)
    export(tmp_path, names)
    export(tmp_path, names, check=True)
    with pytest.raises(ValueError):
        export(tmp_path, names - {"get_campaign"})
    (tmp_path / NAME / "SKILL.md").write_bytes(b"old")
    with pytest.raises(ValueError):
        export(tmp_path, names, check=True)
    export(tmp_path, names)
    export(tmp_path, names, check=True)


def test_shared_report_and_confirmation_instructions(tmp_path: Path) -> None:
    """Static publication contract only. Desktop responses need human review."""
    export(tmp_path, set(TOOLS))
    body = (tmp_path / NAME / "SKILL.md").read_text(encoding="utf-8")
    source = load_marketing_sop()
    for section in ("正文简列", "- 方案、建稿回执", "汇总无法确认", "查状态区分"):
        rule = next(line for line in source.splitlines() if line.startswith(section))
        assert rule in body and rule in GROWTH_INVESTIGATOR_INSTRUCTIONS
    assert "同一账号在上海自然日内跨活动最多一次" in body
    assert "单活动计数每次新预占续七天" in body
    assert "全部任务有尝试不等于全部发送成功" in body
    assert "表格、正文、解释和建议统一单位" in body
    assert "frequencySummary" in body and "frequencySummary" in TOOLS[WRITE].description
    assert "24 小时限一次" not in body
    assert "默认省略 UUID" in body and "回显请求号" not in body
    assert "先展示差异并等待用户再次明确确认" in body
    assert "若缺少原方案的未改字段" in body and "不套用默认值" in body
    assert "NO_MATCH 立即停止" in body and "预估人数为零则停止" in body
    assert "拒绝个人明细" in body and "跳过审批或直接发布时拒绝" in body
