"""Small validators reused from the benchmark; no NLP engine or model loading."""

import ipaddress
import re
import unicodedata

import phonenumbers
import regex
from presidio_analyzer.predefined_recognizers import CreditCardRecognizer
from stdnum import luhn
from stdnum.cn import ric
from stdnum.util import clean

from pulseflow_agent.security.pii_entities import PiiEntity, overlaps

# Candidate extraction only. stdnum owns length, date, region and checksum validation.
# Match separately when the library groups adjacent contacts as one long number.
_MOBILE = re.compile(r"(?<!\d)1[3-9]\d[ \t-]*\d{4}[ \t-]*\d{4}(?!\d)")
_UNIONPAY = re.compile(r"(?<!\d)62(?:[ \t-]*\d){17}(?!\d)")
_NUMERIC_TOKEN = re.compile(r"(?<!\d)\d(?:[ \t-]*\d){13,17}[ \t-]*[\dXx](?!\d)")
_EMAIL = re.compile(
    r"[a-z0-9.!#$%&'*+/=?^_{}|~-]{1,64}\s*@\s*[a-z0-9-]{1,63}"
    r"(?:\s*\.\s*[a-z0-9-]{1,63})*\s*\.\s*[a-z]{2,63}",
    re.I | re.ASCII,
)
_NETWORK_TOKEN = re.compile(r"[0-9A-Fa-f:.]+")
_CONTACT_PREFIX = regex.compile(
    r"(?<![\p{L}\p{N}_+\p{Pd}\p{Cf}])"
    r"(?:手机号(?:码)?|联系电话|电话号码?|联系号码|回拨|"
    r"contact(?:[\p{Zs}\t]+number)?|call|tel(?:ephone)?)"
    r"[\p{Zs}\t\r\n:：\p{Pd}]*\Z",
    regex.IGNORECASE,
)


# 收集合法 IP 及带点网络或版本标识的区间，防止其内部数字片段被误识别为电话号码。
def _network_spans(text: str) -> list[tuple[int, int]]:
    spans = []
    for match in _NETWORK_TOKEN.finditer(text):
        value = match.group().strip(".")
        # Covers valid/invalid dotted identifiers, without enumerating IP cases.
        dotted = "." in value.strip(":")
        try:
            ipaddress.ip_address(value)
            network = ":" in value or dotted
        except ValueError:
            network = dotted
        if network:
            spans.append(match.span())
    return spans


def _inside_identifier(text: str, start: int, end: int) -> bool:
    """Check the lexical envelope of a library candidate, not its phone syntax.

    Keep ordinary Chinese prose and spaced/plus/hyphen phone notation. ASCII
    identifiers, Unicode dash variants and invisible format separators cannot
    hide an otherwise valid numeric substring inside a business code.
    """

    # 判断字符是否可与数字候选连为业务标识，覆盖 ASCII 字母数字、连接符及 Unicode 隐形字符和横线
    # 。
    def connected(char: str) -> bool:
        return (
            char.isascii()
            and (char.isalnum() or char in "_+-")
            or unicodedata.category(char) in {"Cf", "Pd"}
        )

    left, right = start, end
    while left > 0 and connected(text[left - 1]):
        left -= 1
    while right < len(text) and connected(text[right]):
        right += 1
    envelope = text[left:right]

    # 从指定边界向给定方向检查带空白或连接符的业务代码；存在连接符且后接 ASCII 字母时视为标识的
    # 一部分。
    def spaced_identifier(boundary: int, direction: int, include_edge: bool = True) -> bool:
        cursor = boundary - 1 if direction < 0 else boundary
        edge = (
            (text[boundary:start] if direction < 0 else text[end:boundary]) if include_edge else ""
        )
        connector = any(char == "_" or unicodedata.category(char) == "Pd" for char in edge)
        while 0 <= cursor < len(text):
            char = text[cursor]
            if char in "\r\n" or not (
                char.isspace() or char == "_" or unicodedata.category(char) in {"Cf", "Pd"}
            ):
                break
            connector |= char == "_" or unicodedata.category(char) == "Pd"
            cursor += direction
        letters = False
        while 0 <= cursor < len(text):
            char = text[cursor]
            if not char.isascii() or not (char.isalnum() or char == "_"):
                break
            letters |= char.isalpha()
            cursor += direction
        return connector and letters

    # Only a complete label can protect contact notation (including Contact-).
    # A label joined to an earlier code by a spaced connector is still a code.
    label = _CONTACT_PREFIX.search(text[:start])
    if label and not spaced_identifier(label.start(), -1, include_edge=False):
        return False
    if "_" in envelope or any(c.isascii() and c.isalpha() for c in envelope):
        return True
    return spaced_identifier(left, -1) or spaced_identifier(right, 1)


class StructuredPiiDetector:
    # 初始化信用卡识别器；电话号码和中国身份证验证使用库函数，不加载 NLP 模型。
    def __init__(self) -> None:
        self._card = CreditCardRecognizer(supported_language="zh")

    # 排除网络和业务代码中的伪电话以及卡号内的电话片段，按位置去重排序。
    def detect(self, text: str) -> list[PiiEntity]:
        text = unicodedata.normalize("NFKC", text)
        found = [PiiEntity(*m.span(), "EMAIL") for m in _EMAIL.finditer(text)]
        networks = _network_spans(text)
        for match in phonenumbers.PhoneNumberMatcher(
            text, "CN", leniency=phonenumbers.Leniency.STRICT_GROUPING
        ):
            # Dots/colons denote network/version tokens in this policy. This also
            # rejects a phone-like substring inside an invalid dotted IP or IPv6.
            if any(match.start < end and start < match.end for start, end in networks):
                continue
            if _inside_identifier(text, match.start, match.end):
                continue
            if phonenumbers.is_valid_number(match.number):
                found.append(PiiEntity(match.start, match.end, "PHONE"))
        for mobile in _MOBILE.finditer(text):
            start, end = mobile.span()
            if any(start < b and a < end for a, b in networks):
                continue
            if not _inside_identifier(text, start, end):
                phone = phonenumbers.parse(clean(mobile.group(), " -\t"), "CN")
                if phonenumbers.is_valid_number(phone):
                    if not any(start < e.end and e.start < end for e in found):
                        found.append(PiiEntity(start, end, "PHONE"))
        for card in _UNIONPAY.finditer(text):
            if luhn.is_valid(clean(card.group(), " -\t")):
                found.append(PiiEntity(*card.span(), "BANK_CARD"))
        for result in self._card.analyze(
            text=text,
            entities=self._card.supported_entities,
            nlp_artifacts=None,
            regex_flags=regex.ASCII | regex.IGNORECASE | regex.MULTILINE,
        ):
            if result.score > 0 and self._card.validate_result(text[result.start : result.end]):
                found.append(PiiEntity(result.start, result.end, "BANK_CARD"))
        for numeric_match in _NUMERIC_TOKEN.finditer(text):
            number = clean(numeric_match.group(), " -\t")
            if ric.is_valid(number):
                found.append(PiiEntity(*numeric_match.span(), "GOVERNMENT_ID_CN"))
        structural = [e for e in found if e.normalized_family in {"BANK_CARD", "GOVERNMENT_ID_CN"}]
        # A card/ID must not be counted again as a phone embedded in the same span.
        found = [
            e
            for e in found
            if e.normalized_family != "PHONE" or not any(overlaps(e, other) for other in structural)
        ]
        unique = {(e.start, e.end, e.normalized_family): e for e in found}
        return sorted(unique.values(), key=lambda e: (e.start, e.end, e.normalized_family))
