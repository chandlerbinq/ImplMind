"""内部接口共用的请求字段类型。

query 和 kbIds 在 /internal/retrieve 与 /internal/chat 中的规则必须完全一致：权限边界相关的校验
只写一份，避免两个接口的宽严程度悄悄分叉。
"""

import re
from typing import Annotated, Any

from fastapi.encoders import jsonable_encoder
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BeforeValidator, StringConstraints

MAX_QUERY_LENGTH = 2000
MAX_KB_IDS = 200
_MAX_BIGINT = 2**63 - 1  # chunk.kb_id 的列类型是 bigint
_DIGITS = re.compile(r"[1-9][0-9]{0,18}")  # 只接受 ASCII 数字，不接受前导 0、符号、空白、全角数字


def _parse_kb_ids(value: Any) -> list[int]:
    # 校验函数里的错误信息不能包含取值本身：422 响应和日志都不应回显请求内容
    if not isinstance(value, list):
        raise ValueError("kbIds 必须是数组")
    if len(value) > MAX_KB_IDS:
        raise ValueError(f"kbIds 最多 {MAX_KB_IDS} 个")
    parsed: dict[int, None] = {}  # 用 dict 去重并保持顺序
    for item in value:
        if isinstance(item, bool):  # bool 是 int 的子类，True 不能被当作 1
            raise ValueError("kbIds 的元素必须是正整数或纯数字字符串")
        if isinstance(item, int):
            number = item
        elif isinstance(item, str) and _DIGITS.fullmatch(item):
            number = int(item)
        else:
            raise ValueError("kbIds 的元素必须是正整数或纯数字字符串")
        if not 1 <= number <= _MAX_BIGINT:
            raise ValueError("kbIds 的元素超出范围")
        parsed[number] = None
    return list(parsed)


QueryText = Annotated[
    str, StringConstraints(strip_whitespace=True, min_length=1, max_length=MAX_QUERY_LENGTH)
]
KbIdList = Annotated[list[int], BeforeValidator(_parse_kb_ids)]


def sanitized_validation_response(exc: RequestValidationError) -> JSONResponse:
    """422 响应：只说明哪个字段、为什么不合法，不回显请求里的任何值。

    FastAPI 默认会带上 `input`（原始取值）和 `ctx`（可能包含异常对象），这里全部去掉。
    字段名来自接口定义；调用方多传的未知字段，其名字也不回显。
    """
    errors = []
    for error in exc.errors():
        loc = list(error["loc"])
        if error["type"] == "extra_forbidden":
            loc = loc[:-1]
        errors.append({"loc": loc, "msg": error["msg"], "type": error["type"]})
    return JSONResponse(
        status_code=422, content=jsonable_encoder({"detail": "invalid request", "errors": errors})
    )
