import re
from pathlib import Path
from zipfile import ZipFile

import pytest

from pulseflow_agent.mcp_server.server import TOOLS
from pulseflow_agent.sop import SOP_VERSION, load_marketing_sop, sop_digest
from pulseflow_agent.sop.workbuddy import NAME, export


def test_skill_matches_shared_source_and_tool_registry(tmp_path: Path) -> None:
    export(tmp_path, set(TOOLS))
    with ZipFile(tmp_path / f"{NAME}.zip") as archive:
        assert archive.namelist() == [f"{NAME}/SKILL.md"]
        body = archive.read(f"{NAME}/SKILL.md").decode()
    assert SOP_VERSION in body and sop_digest() in body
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
