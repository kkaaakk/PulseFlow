"""Single-source marketing SOP loaded from Markdown and versioned by digest."""

from functools import lru_cache
from hashlib import sha256
from importlib.resources import files

SOP_VERSION = "2026-12-29.2"


@lru_cache(maxsize=1)
def load_marketing_sop() -> str:
    """Return the full unified marketing SOP text bundled with the package."""
    return files("pulseflow_agent.sop").joinpath("marketing.md").read_text(encoding="utf-8")


def sop_digest() -> str:
    """Stable short content digest recorded in traces and evaluations."""
    return sha256(load_marketing_sop().encode("utf-8")).hexdigest()[:12]


def declared_sop_version() -> str:
    """Declared SOP version marker; must match the front matter of the Markdown file."""
    for line in load_marketing_sop().splitlines():
        if line.startswith("version:"):
            return line.split(":", 1)[1].strip()
    raise ValueError("SOP version missing")
