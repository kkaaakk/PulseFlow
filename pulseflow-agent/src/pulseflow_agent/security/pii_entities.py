"""Offsets in normalized text only. Never keep the matched value."""

from dataclasses import dataclass


@dataclass(frozen=True, repr=False)
class PiiEntity:
    start: int
    end: int
    normalized_family: str


def overlaps(left: PiiEntity, right: PiiEntity) -> bool:
    return left.start < right.end and right.start < left.end
