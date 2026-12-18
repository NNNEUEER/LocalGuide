import json
import sys
from pathlib import Path
from typing import Any

import pytest
from pydantic import ValidationError

from evaluation.core.parser import load_trace, parse_trace, save_trace
from evaluation.parse_trace import main
from evaluation.schemas import (
    AIMessage,
    CollectionResult,
    ConversationTrace,
    RawSSEEvent,
    ToolCall,
    ToolMessage,
    TurnTrace,
    UserMessage,
)


def event(seq: int, name: str, data: Any) -> RawSSEEvent:
    return RawSSEEvent(
        seq=seq, event=name, elapsed_ms=seq * 1.25, data=data,
        raw_data=json.dumps(data, ensure_ascii=False),
    )


def ai(seq: int, step: int, text: str, *calls: dict[str, Any]) -> RawSSEEvent:
    return event(seq, "ai_message", {
        "message_id": "same-message", "step": step, "text": text,
        "final": not calls, "tool_calls": list(calls),
    })


def tool(seq: int, step: int, call: dict[str, Any], result: Any) -> RawSSEEvent:
    return event(seq, "tool_result", {
        "step": step, "call_id": call["call_id"], "name": call["name"], "result": result,
    })


def write_capture(
    path: Path, events: list[RawSSEEvent], user_input: str = "帮我推荐沈阳烧烤店。", **updates: Any
) -> CollectionResult:
    fields = {
        "session_id": "session-1", "client_message_id": path.stem, "user_input": user_input,
        "trace_path": path, "status": "completed", "terminal_event": "done",
        "received_event_count": events[-1].seq if events else 0, "persisted_event_count": len(events),
        "ttft_ms": 27.5, "duration_ms": 800.0, "http_status_code": 200,
    }
    result = CollectionResult.model_validate({**fields, **updates})
    path.write_text("".join(item.model_dump_json() + "\n" for item in events), encoding="utf-8")
    result.result_path.write_text(result.model_dump_json(), encoding="utf-8")
    return result


@pytest.fixture
def capture(tmp_path: Path) -> CollectionResult:
    types = {"call_id": "types", "name": "listShopTypes", "arguments": {}}
    bbq = {"call_id": "bbq", "name": "searchShopsByName", "arguments": {"name": "烧烤"}}
    skewers = {"call_id": "skewers", "name": "searchShopsByName", "arguments": {"name": "串"}}
    meat = {"call_id": "meat", "name": "searchShopsByName", "arguments": {"name": "烤肉"}}
    return write_capture(tmp_path / "turn_001.jsonl", [
        event(1, "progress", {"phase": "accepted"}),
        ai(18, 1, "", types),
        tool(19, 1, types, {"success": True, "data": [{"id": 1, "name": "美食"}]}),
        ai(41, 2, "按店名检索。", bbq),
        tool(42, 2, bbq, {"success": True, "data": [], "page": {"current": 1, "pageSize": 10, "returned": 0}}),
        ai(70, 3, "扩大关键词范围。", skewers, meat),
        tool(71, 3, meat, {"success": False, "error": {"code": "TIMEOUT", "message": "超时"}}),
        tool(72, 3, skewers, {"success": True, "data": [{"id": 9007199254740993, "name": "烤串店"}]}),
        ai(432, 4, "推荐烤串店。\n人均80元。"),
        event(433, "done", {"status": "completed", "assistant_message_id": "same-message"}),
    ])


def test_rebuilds_in_receive_order_and_matches_calls_by_id(capture: CollectionResult) -> None:
    turn = parse_trace(capture.trace_path)

    assert turn.turn_id == 1
    assert turn.collection_result == capture
    assert turn.messages[0] == UserMessage(input_text=capture.user_input)
    assert turn.user_input == capture.user_input
    assert [message.type for message in turn.messages] == [
        "user", "ai", "tool", "ai", "tool", "ai", "tool", "tool", "ai",
    ]
    assert [message.seq for message in turn.messages[1:]] == [18, 19, 41, 42, 70, 71, 72, 432]
    assert [message.step for message in turn.messages[1:]] == [1, 1, 2, 2, 3, 3, 3, 4]
    assert all(message.elapsed_ms == message.seq * 1.25 for message in turn.messages[1:])
    assert {message.message_id for message in turn.messages if isinstance(message, AIMessage)} == {"same-message"}
    assert turn.messages[1].text == ""
    assert turn.messages[4].result["page"] == {"current": 1, "pageSize": 10, "returned": 0}
    first, second = turn.messages[5].tool_calls
    assert first == ToolCall(call_id="skewers", name="searchShopsByName", arguments={"name": "串"})
    assert turn.tool_results_for(first.call_id) == [turn.messages[7]]
    assert turn.tool_results_for(second.call_id) == [turn.messages[6]]
    assert turn.messages[7].result["data"][0]["id"] == 9007199254740993
    assert turn.messages[6].result == {"success": False, "error": {"code": "TIMEOUT", "message": "超时"}}
    assert turn.final_answer == "推荐烤串店。\n人均80元。"
    assert turn.llm_rounds == 4
    assert turn.tool_call_count == turn.tool_result_count == 4
    assert turn.tool_success_count == 3


def test_plain_reply_uses_envelope_timing_and_skips_unknown_events(tmp_path: Path) -> None:
    path = tmp_path / "chat.jsonl"
    reply = ai(12, 1, "你好！")
    reply.data.update(seq=200, elapsed_ms=999)
    write_capture(path, [
        event(1, "progress", {}), event(2, "new_event", "not JSON"),
        event(5, "text_delta", {"delta": "你"}), reply, event(13, "done", {"status": "completed"}),
    ], user_input="  你好\n")
    original = path.read_bytes()
    turn = parse_trace(str(path), turn_id=3)

    assert turn.turn_id == 3
    assert turn.user_input == "  你好\n"
    assert len(turn.messages) == 2
    assert turn.messages[1].seq == 12
    assert turn.messages[1].elapsed_ms == 15
    assert turn.final_answer == "你好！"
    assert turn.llm_rounds == 1
    assert turn.tool_call_count == turn.tool_result_count == turn.tool_success_count == 0
    assert path.read_bytes() == original


@pytest.mark.parametrize("status", ["incomplete", "timeout", "connection_error", "agent_error", "cancelled"])
def test_interrupted_turn_keeps_unanswered_calls(tmp_path: Path, status: str) -> None:
    path = tmp_path / "partial.jsonl"
    call = {"call_id": "lookup", "name": "getShop", "arguments": {"shopId": 3}}
    events = [ai(2, 1, "我来查一下。", call)]
    if status == "agent_error":
        events.append(event(3, "error", {"message": "查询失败"}))
    result = write_capture(
        path, events, status=status, terminal_event="error" if status == "agent_error" else None,
        error_type="TestFailure", error_message="查询失败", ttft_ms=None,
    )
    turn = parse_trace(path)

    assert turn.collection_result == result
    assert turn.final_answer is None
    assert turn.llm_rounds == turn.tool_call_count == 1
    assert turn.messages[1].tool_calls[0].arguments == {"shopId": 3}
    assert turn.tool_results_for("lookup") == []
    assert turn.tool_result_count == turn.tool_success_count == 0


def test_failed_request_without_events_has_only_user_message(tmp_path: Path) -> None:
    path = tmp_path / "failed.jsonl"
    result = write_capture(path, [], status="http_error", http_status_code=401, ttft_ms=None, terminal_event=None)
    turn = parse_trace(path)

    assert turn.collection_result == result
    assert turn.messages == [UserMessage(input_text=result.user_input)]
    assert turn.final_answer is None
    assert turn.llm_rounds == turn.tool_call_count == turn.tool_result_count == 0


def test_final_reply_survives_missing_done(tmp_path: Path) -> None:
    path = tmp_path / "no_done.jsonl"
    write_capture(path, [ai(1, 1, "")], status="incomplete", terminal_event=None)
    turn = parse_trace(path)
    assert turn.final_answer == ""
    assert turn.collection_result.status == "incomplete"


@pytest.mark.parametrize("result", [None, "超时", [1, 2], {}, {"success": "true"}, {"success": 1}])
def test_only_boolean_true_counts_as_tool_success(tmp_path: Path, result: Any) -> None:
    path = tmp_path / "results.jsonl"
    call = {"call_id": "lookup", "name": "getShop", "arguments": {"shopId": 3}}
    write_capture(path, [ai(1, 1, "", call), tool(2, 1, call, result)])
    turn = parse_trace(path)
    assert turn.tool_result_count == 1
    assert turn.tool_success_count == 0
    assert turn.messages[2].result == result


def test_turn_and_conversation_round_trip(capture: CollectionResult, tmp_path: Path) -> None:
    first = parse_trace(capture.trace_path)
    second_path = tmp_path / "turn_002.jsonl"
    write_capture(second_path, [ai(12, 1, "营业到晚上十点。")], user_input="它几点关门？")
    second = parse_trace(second_path, turn_id=2)
    single = ConversationTrace(case_id="solo", session_id=capture.session_id, turns=[first])
    conversation = ConversationTrace(case_id="follow-up", session_id=capture.session_id, turns=[first, second])

    assert TurnTrace.model_validate_json(first.model_dump_json()) == first
    assert ConversationTrace.model_validate_json(single.model_dump_json()) == single
    restored = ConversationTrace.model_validate_json(conversation.model_dump_json())
    assert restored == conversation
    assert isinstance(restored.turns[0].messages[0], UserMessage)
    assert isinstance(restored.turns[0].messages[1], AIMessage)
    assert isinstance(restored.turns[0].messages[1].tool_calls[0], ToolCall)
    assert isinstance(restored.turns[0].messages[2], ToolMessage)
    assert restored.turns[1].user_input == "它几点关门？"
    for name, trace in [("turn_001", first), ("conversation", conversation)]:
        output = save_trace(trace, tmp_path / "parsed" / f"{name}.trace.json")
        assert "推荐烤串店" in output.read_text(encoding="utf-8")
        assert load_trace(output) == trace
        with pytest.raises(FileExistsError):
            save_trace(trace, output)


@pytest.mark.parametrize("ids", [[], [2], [1, 1], [1, 3], [2, 1]])
def test_conversation_requires_consecutive_turns(capture: CollectionResult, ids: list[int]) -> None:
    turns = [parse_trace(capture.trace_path, turn_id=number) for number in ids]
    with pytest.raises(ValidationError, match="turns"):
        ConversationTrace(case_id="case", session_id=capture.session_id, turns=turns)


def test_conversation_rejects_mixed_sessions(capture: CollectionResult, tmp_path: Path) -> None:
    second = tmp_path / "other.jsonl"
    write_capture(second, [ai(1, 1, "你好")], session_id="unrelated")
    with pytest.raises(ValidationError, match=r"turns\[1\].collection_result.session_id"):
        ConversationTrace(
            case_id="case", session_id=capture.session_id,
            turns=[parse_trace(capture.trace_path), parse_trace(second, 2)],
        )


def test_turn_validates_input_and_position(capture: CollectionResult) -> None:
    with pytest.raises(ValidationError, match="turn_id"):
        parse_trace(capture.trace_path, 0)
    user = UserMessage(input_text=capture.user_input)
    reply = parse_trace(capture.trace_path).messages[-1]
    for invalid in [[reply], [reply, user], [user, reply, user], [UserMessage(input_text="其他问题")]]:
        with pytest.raises(ValidationError, match="messages"):
            TurnTrace(turn_id=1, messages=invalid, collection_result=capture)


@pytest.mark.parametrize("suffix", [".jsonl", ".result.json"])
def test_missing_file_identifies_path(capture: CollectionResult, suffix: str) -> None:
    missing = capture.trace_path.with_suffix(suffix)
    missing.unlink()
    with pytest.raises(FileNotFoundError) as error:
        parse_trace(capture.trace_path)
    assert error.value.filename == str(missing)


@pytest.mark.parametrize("bad_line", [b"{", b"", b"{}", b'{"event":"\xff"}'])
def test_invalid_raw_event_reports_file_and_line(capture: CollectionResult, bad_line: bytes) -> None:
    path = capture.trace_path
    with path.open("ab") as output:
        output.write(bad_line + b"\n")
    with pytest.raises(ValueError) as error:
        parse_trace(path)
    assert str(error.value).startswith(f"{path}:11:")
    assert isinstance(error.value.__cause__, ValidationError)


@pytest.mark.parametrize("name, data, reason", [
    ("ai_message", "plain text", "JSON object"),
    ("ai_message", {"message_id": "msg", "step": 1, "text": "text"}, "final"),
    ("ai_message", {"message_id": "msg", "step": 1, "text": "", "final": False,
                    "tool_calls": [{"call_id": "err", "name": "getShop", "arguments": "broken"}]},
     "tool_calls.0.arguments"),
    ("tool_result", {"step": 1, "name": "getShop", "result": {}}, "call_id"),
    ("tool_result", {"step": 1, "name": "getShop", "call_id": "abc"}, "result"),
])
def test_malformed_message_reports_event_context(tmp_path: Path, name: str, data: Any, reason: str) -> None:
    path = tmp_path / "malformed.jsonl"
    write_capture(path, [event(1, "progress", {}), event(29, name, data)])
    with pytest.raises(ValueError) as error:
        parse_trace(path)
    assert str(error.value).startswith(f"{path}:2: {name} (seq=29):")
    assert reason in str(error.value)


def test_bad_summary_and_structured_json_report_file(capture: CollectionResult, tmp_path: Path) -> None:
    capture.result_path.write_bytes(b"{")
    with pytest.raises(ValueError) as error:
        parse_trace(capture.trace_path)
    assert str(capture.result_path) in str(error.value)
    invalid = tmp_path / "broken.trace.json"
    invalid.write_bytes(b"{")
    with pytest.raises(ValueError) as error:
        load_trace(invalid)
    assert str(invalid) in str(error.value)


def test_legacy_input_must_be_explicit_and_cannot_override_recorded_input(capture: CollectionResult) -> None:
    path = capture.trace_path
    assert parse_trace(path, legacy_user_input="其他问题").user_input == capture.user_input
    legacy = capture.model_dump_json(exclude={"user_input"})
    capture.result_path.write_text(legacy, encoding="utf-8")
    with pytest.raises(ValueError, match="user_input") as error:
        parse_trace(path)
    assert str(capture.result_path) in str(error.value)
    turn = parse_trace(path, legacy_user_input="已核实的原始输入")
    assert turn.messages[0] == UserMessage(input_text="已核实的原始输入")
    assert turn.collection_result.user_input == turn.user_input
    assert capture.result_path.read_text(encoding="utf-8") == legacy


def test_offline_command_creates_separate_trace(
    capture: CollectionResult, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    path = capture.trace_path
    monkeypatch.setattr(sys, "argv", ["evaluation.parse_trace", str(path), "--turn-id", "2"])
    main()
    report = capsys.readouterr().out
    assert "llm_rounds=4" in report and "tool_success_count=3" in report
    assert load_trace(path.with_suffix(".trace.json")) == parse_trace(path, turn_id=2)
