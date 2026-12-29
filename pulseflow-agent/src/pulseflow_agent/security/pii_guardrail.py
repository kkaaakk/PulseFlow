"""Fail-closed checks before any content is sent to a model."""

import re
import unicodedata
from collections.abc import Mapping
from typing import Any

from opentelemetry import trace
from pydantic import BaseModel

from pulseflow_agent.security.structured_pii import StructuredPiiDetector

_BLOCKED_FIELDS = frozenset(
    {
        "userid",
        "userids",
        "mobile",
        "phone",
        "email",
        "address",
        "idcard",
        "idnumber",
        "deviceid",
        "imei",
        "rawevents",
        "orderdetails",
        "behaviourlogs",
        "fullname",
        "realname",
        "phonenumber",
        "mobilenumber",
        "emailaddress",
        "idcardnumber",
        "bankcard",
        "bankcardnumber",
        "username",
        "customerid",
        "openid",
        "operatorid",
        "behaviorlogs",
        "rawevent",
        "rawclicks",
        "ordernumber",
        "orderid",
        "apikey",
        "internaltoken",
        "token",
        "secret",
        "mobilephone",
        "useremail",
        "userphone",
        "userdetails",
        "rawclickevents",
        "userbehavior",
        "userbehaviour",
        "联系方式",
        "个人信息",
        "用户标识",
        "用户姓名",
        "用户手机号",
        "证件号码",
        "身份证号码",
        "accesstoken",
        "password",
        "databaseurl",
        "手机号",
        "手机号码",
        "邮箱",
        "电子邮箱",
        "证件号",
        "身份证",
        "身份证号",
        "银行卡号",
        "姓名",
        "地址",
        "用户编号",
        "用户id",
        "订单明细",
        "原始点击",
        "用户明细",
    }
)
# Structured keys are always forbidden. In prose keep metric names and
# aggregate questions distinct from requests for personal data.
_PRIVATE_DETAIL = re.compile(
    r"(?:手机号码?+|电话号码?|电子邮箱|邮箱|邮件地址|身份证(?:号码?|(?=\s*[:=为是0-9]))|证件号码?|"
    r"银行卡号|用户\s*(?:ID|编号|标识)|真实姓名|姓名|用户(?:个人)?明细|个人信息|"
    r"(?:给我|索取|用户的?|导出|提供|所有)(?:身份证|手机|电子邮件)|电子邮件地址|"
    r"订单明细|原始(?:点击|事件|行为)|用户(?:行为记录|名单)|个人明细|"
    r"(?:用户的?|给我|查看|列出|导出|提供|所有)联系方式|联系方式(?=[:=]|全部|列表|明细))"
    r"(?!字段|绑定率|缺失率|覆盖率|数据质量|渠道|送达率)",
    re.I,
)
_SECRET = re.compile(
    r"(?<![a-z0-9])(?:sk-[a-z0-9_-]{12,}|bearer\s+\S+|(?:api[_-]?key|token|password)\s*[:=]\s*\S+)"
    r"|(?:x-pulseflow-(?:agent-token|read-scope)|internal[_-]?token|api[_-]?key)\s*[:=]"
    r"|(?:mysql|postgres(?:ql)?)(?:\+\w+)?://[^/\s]+@",
    re.I,
)
_FIELD_MENTION = re.compile(
    r"(?<![A-Za-z0-9_])(?:user[_-]ids?|device[_-]id|id[_-]card|raw[_-]events|order[_-]details|"
    + "|".join(sorted((k for k in _BLOCKED_FIELDS if k.isascii()), key=len, reverse=True))
    + r")(?![A-Za-z0-9_])",
    re.IGNORECASE,
)
_FIELD_NAME = r"(?:" + "|".join(sorted(_BLOCKED_FIELDS, key=len, reverse=True)) + r")"
_QUOTED_FIELD = rf'(?:{_FIELD_NAME}|`{_FIELD_NAME}`|"{_FIELD_NAME}")'
_ATTRIBUTE = (
    r"(?:含义|定义|数据类型|命名规范|文档用途|保留期限定义|缺失率的计算公式|数据质量指标定义)"
)
_CONCEPT_QUESTION = re.compile(
    rf"(?:"
    rf"(?:请)?(?:解释|说明|定义)\s*{_QUOTED_FIELD}\s*字段(?:的)?{_ATTRIBUTE}"
    rf"|{_QUOTED_FIELD}\s*字段(?:在数据字典中)?(?:的)?{_ATTRIBUTE}(?:是什么|如何定义)?"
    rf"|{_QUOTED_FIELD}\s*字段是什么意思"
    rf"|What does (?:the field )?{_QUOTED_FIELD} mean"
    rf"|What is the (?:definition|data type|retention policy) of (?:field )?{_QUOTED_FIELD}"
    rf"|(?:Define|Explain) (?:the )?(?:meaning|data type|naming convention) of "
    rf"(?:field )?{_QUOTED_FIELD}"
    rf")[。？?！!.]?",
    re.IGNORECASE,
)


def is_field_concept_question(text: str) -> bool:
    """A complete metadata-only grammar, never an instruction/keyword exemption.

    No arbitrary values, additional clauses, JSON or export operations fit this
    grammar. Structured forbidden keys still fail before any child is inspected.
    """
    return _CONCEPT_QUESTION.fullmatch(text.strip()) is not None


class PiiBlockedError(Exception):
    """A deliberately content-free error safe for API and logs."""

    # 仅保存不含原文的阻断原因码，供 HTTP 响应和遥测安全使用。
    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


# 递归提取模型、映射和列表中的非空文本，同时检查 Python 字段名、序列化别名及受禁业务字段；
# 发现违规立即抛出。
def _texts(value: Any) -> list[str]:
    if isinstance(value, BaseModel):
        # Check both Python names and serialization aliases, including nested models.
        return _texts(value.model_dump(mode="json")) + _texts(
            value.model_dump(mode="json", by_alias=True)
        )
    if isinstance(value, Mapping):
        result: list[str] = []
        for key, child in value.items():
            if isinstance(key, str):
                field = re.sub(r"[\s_-]", "", unicodedata.normalize("NFKC", key).casefold())
                if field == "channel" and child == "EMAIL":
                    continue
                if field in _BLOCKED_FIELDS:
                    raise PiiBlockedError("blocked_business_field")
                if (
                    field in {"campaignid", "draftid"}
                    and (
                        type(child) is int
                        or isinstance(child, str)
                        and re.fullmatch(r"[0-9]{1,19}", child)
                    )
                    and 0 < int(child) <= 2**63 - 1
                ):
                    continue
            result.extend(_texts(child))
        return result
    if isinstance(value, (list, tuple)):
        return [text for child in value for text in _texts(child)]
    if type(value) is int:
        return [str(value)]
    if isinstance(value, str):
        value = unicodedata.normalize("NFKC", value)
        if _SECRET.search(value) or (
            (_FIELD_MENTION.search(value) or _PRIVATE_DETAIL.search(value))
            and not is_field_concept_question(value)
        ):
            raise PiiBlockedError("blocked_business_field")
        return [value] if value.strip() else []
    return []


# Only apply to Java observations produced by the typed renderers. User text,
# campaign names and marketing copy must independently pass the full check.
_AGGREGATE_TOKEN = re.compile(
    r"(?<!\S)(?:(?:campaignId|draftId|CAMPAIGN)=[1-9][0-9]{0,18}|(?:channel|CHANNEL)=EMAIL)"
    r"(?=\s|$)"
)


class PiiGuardrail:
    """Apply identical, local checks to every model path."""

    def __init__(self) -> None:
        self._structured = StructuredPiiDetector()

    def check_observation(self, observation: str) -> None:
        self.check(_AGGREGATE_TOKEN.sub(" ", observation))

    def check(self, content: Any) -> None:
        with trace.get_tracer(__name__).start_as_current_span(
            "pii.preflight", record_exception=False, set_status_on_exception=False
        ) as span:
            try:
                for value in dict.fromkeys(_texts(content)):
                    if self._structured.detect(value):
                        raise PiiBlockedError("pii_detected")
            except PiiBlockedError as error:
                span.set_attribute("pii.result", error.reason)
                raise
            except Exception:
                span.set_attribute("pii.result", "pii_validator_unavailable")
                raise PiiBlockedError("pii_validator_unavailable") from None
            span.set_attribute("pii.result", "pass")
