"""离线读取 Collector 的文件，按事件接收顺序重建轨迹。"""

import json
from pathlib import Path

from pydantic import TypeAdapter, ValidationError

from ..schemas.collection import CollectionResult, RawSSEEvent, result_path_for
from ..schemas.trace import AIMessage, ConversationTrace, Message, ToolMessage, TurnTrace, UserMessage


def _read_result(path: Path, legacy_user_input: str | None) -> CollectionResult:
    content = path.read_bytes()
    try:
        if legacy_user_input is not None:
            data = json.loads(content)
            if isinstance(data, dict) and "user_input" not in data:
                data["user_input"] = legacy_user_input
                content = json.dumps(data, ensure_ascii=False).encode("utf-8")
        return CollectionResult.model_validate_json(content)
    except ValueError as error:
        raise ValueError(f"{path}: {error}") from error


def _parse_event(event: RawSSEEvent) -> AIMessage | ToolMessage | None:
    if event.event not in ("ai_message", "tool_result"):
        return None
    if not isinstance(event.data, dict):
        raise ValueError("data must be a JSON object")
    model = AIMessage if event.event == "ai_message" else ToolMessage
    return model.model_validate({**event.data, "elapsed_ms": event.elapsed_ms, "seq": event.seq})


def parse_trace(
    trace_path: str | Path,
    turn_id: int = 1,
    *,
    legacy_user_input: str | None = None,
) -> TurnTrace:
    """从 JSONL 和同名 .result.json 重建一轮。旧结果缺少 user_input 时可显式补入原句。"""
    source = Path(trace_path)
    with source.open("rb") as events:# 文件默认按行迭代
        result = _read_result(result_path_for(source), legacy_user_input)
        messages: list[Message] = [UserMessage(input_text=result.user_input)]
        for line_number, line in enumerate(events, start=1):
            try:
                event = RawSSEEvent.model_validate_json(line)
            except ValidationError as error:
                raise ValueError(f"{source}:{line_number}: {error}") from error
            try:
                message = _parse_event(event)
            except ValueError as error:
                raise ValueError(
                    f"{source}:{line_number}: {event.event} (seq={event.seq}): {error}"
                ) from error
            if message is not None:
                messages.append(message)

    return TurnTrace(turn_id=turn_id, messages=messages, collection_result=result)


def save_trace(trace: TurnTrace | ConversationTrace, path: str | Path) -> Path:
    """将单轮或会话轨迹写入新的 UTF-8 JSON 文件。"""
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    with target.open("x", encoding="utf-8", newline="\n") as output:
        output.write(trace.model_dump_json(indent=2) + "\n")
    return target


def load_trace(path: str | Path) -> TurnTrace | ConversationTrace:
    """读取结构化轨迹并恢复各条消息的具体类型。"""
    source = Path(path)
    try:
        return TypeAdapter(TurnTrace | ConversationTrace).validate_json(source.read_bytes())
    except ValidationError as error:
        raise ValueError(f"{source}: {error}") from error
