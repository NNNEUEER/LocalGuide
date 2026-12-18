import asyncio
import json
import sys
from collections.abc import AsyncIterator, Callable
from itertools import count
from pathlib import Path
from types import SimpleNamespace
from typing import Any

import httpx
import pytest

from evaluation.collect_turn import main
from evaluation.core import collector
from evaluation.schemas import CollectionResult, RawSSEEvent

pytestmark = pytest.mark.anyio
TOKEN = "mock-private-agent-token"
PROGRESS = b'event:progress\ndata:{"phase":"accepted"}\n\n'
DONE = b'event:done\ndata:{"status":"completed","assistant_message_id":"msg-1"}\n\n'


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


@pytest.fixture
def options(tmp_path: Path) -> dict[str, Any]:
    return {
        "base_url": "http://localguide.test/agent/",
        "session_id": "session-1",
        "client_message_id": "client-1",
        "input_text": "第三家有什么优惠券？",
        "agent_token": TOKEN,
        "trace_path": tmp_path / "traces" / "turn_001.jsonl",
    }


class Stream(httpx.AsyncByteStream):
    def __init__(self, *chunks: bytes | Exception | asyncio.Event) -> None:
        self.chunks = chunks
        self.closed = False

    async def __aiter__(self) -> AsyncIterator[bytes]:
        for chunk in self.chunks:
            if isinstance(chunk, Exception):
                raise chunk
            if isinstance(chunk, asyncio.Event):
                chunk.set()
                await asyncio.Event().wait()
            else:
                yield chunk

    async def aclose(self) -> None:
        self.closed = True


def sse_response(stream: Stream) -> httpx.Response:
    return httpx.Response(200, headers={"Content-Type": "text/event-stream;charset=UTF-8"}, stream=stream)


async def collect_mock(
    options: dict[str, Any], handler: Callable[[httpx.Request], httpx.Response]
) -> CollectionResult:
    requests = []

    def dispatch(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        return handler(request)

    async with httpx.AsyncClient(transport=httpx.MockTransport(dispatch), follow_redirects=True) as client:
        result = await collector.collect_turn(**options, client=client)
        assert not client.is_closed
    assert len(requests) == 1
    assert result.result_path == result.trace_path.with_name("turn_001.result.json")
    assert result.user_input == options["input_text"] == json.loads(requests[0].content)["input"]["text"]
    assert CollectionResult.model_validate_json(result.result_path.read_bytes()) == result
    assert TOKEN not in result.result_path.read_text(encoding="utf-8")
    assert TOKEN not in result.trace_path.read_text(encoding="utf-8")
    return result


def read_trace(path: Path) -> list[RawSSEEvent]:
    with path.open(encoding="utf-8") as trace:
        return [RawSSEEvent.model_validate_json(line) for line in trace]


async def test_request_trace_order_counts_and_first_delta(
    options: dict[str, Any], monkeypatch: pytest.MonkeyPatch
) -> None:
    options["input_text"] = "  第三家有什么优惠券？\n请列清楚。  "
    ticks = count(10)
    monkeypatch.setattr(collector, "time", SimpleNamespace(perf_counter=lambda: next(ticks)))
    tool_call = (
        '{"message_id":"msg-1", "step":1,"final":false,"text":"","tool_calls":'
        '[{"call_id":"call-1","name":"listShopVouchers","arguments":{"shopId":9007199254740993}}]}'
    )
    tool_result = '{"step":1,"call_id":"call-1","name":"listShopVouchers","result":{"data":["代金券"]}}'
    answer = '{"message_id":"msg-1","step":2,"final":true,"text":" 有代金券","tool_calls":[]}'
    payload = (
        f"event:ai_message\ndata:{tool_call}\n\n"
        f"event:tool_result\ndata:{tool_result}\n\n"
        'event:text_delta\ndata:{"delta":""}\n\n'
        'event:text_delta\ndata:{"delta":" "}\n\n'
        'event:text_delta\ndata:{"delta":"有代金券"}\n\n'
        f"event:ai_message\ndata:{answer}\n\n"
    ).encode("utf-8")
    split = payload.index("代".encode()) + 1
    stream = Stream(PROGRESS, payload[:split], payload[split:], DONE, AssertionError("read past done"))
    options.update(metadata={"city": "shenyang", "api_key": "private-key"}, connect_timeout=2, read_timeout=8)

    def handler(request: httpx.Request) -> httpx.Response:
        assert request.method == "POST"
        assert str(request.url) == "http://localguide.test/agent/turns"
        assert request.headers["X-Agent-Token"] == TOKEN
        assert request.headers["accept"] == "text/event-stream"
        assert request.headers["content-type"] == "application/json"
        assert json.loads(request.content) == {
            "client_message_id": "client-1", "input": {"type": "text", "text": options["input_text"]},
        }
        assert request.extensions["timeout"]["connect"] == 2
        assert request.extensions["timeout"]["read"] == 8
        return sse_response(stream)

    with pytest.warns(UserWarning, match="Redis"):
        result = await collect_mock(options, handler)

    assert stream.closed
    assert result.session_id == "session-1"
    assert result.client_message_id == "client-1"
    assert result.status == "completed"
    assert result.http_status_code == 200
    assert result.terminal_event == "done"
    assert result.error_type is result.error_message is None
    assert result.received_event_count == 8
    assert result.persisted_event_count == 5
    assert result.ttft_ms == 5000
    assert result.duration_ms == 9000
    assert "private-key" not in result.result_path.read_text(encoding="utf-8")
    lines = result.trace_path.read_text(encoding="utf-8")
    assert "代金券" in lines and "text_delta" not in lines and "private-key" not in lines
    events = read_trace(result.trace_path)
    assert [event.event for event in events] == ["progress", "ai_message", "tool_result", "ai_message", "done"]
    assert [event.seq for event in events] == [1, 2, 3, 7, 8]
    assert [event.elapsed_ms for event in events] == [1000, 2000, 3000, 7000, 8000]
    assert [event.raw_data for event in events[1:4]] == [tool_call, tool_result, answer]
    assert all(event.data == json.loads(event.raw_data) for event in events)
    assert all(event.event_id is None for event in events)


async def test_unknown_repeated_and_non_json_events(options: dict[str, Any]) -> None:
    unknown = b'event:new_event\r\ndata:{"seq":71,\r\ndata:"value":null}\r\n\r\n'
    stream = Stream(unknown, unknown, b'event:custom\ndata:broken!\n\nevent:custom\ndata:NaN\n\n',
                    b'id: abc-123\nevent:notice\ndata:[1,true]\n\n', DONE)
    result = await collect_mock(options, lambda request: sse_response(stream))

    assert result.status == "completed"
    assert result.received_event_count == result.persisted_event_count == 6
    assert result.ttft_ms is None
    events = read_trace(result.trace_path)
    assert [event.seq for event in events] == list(range(1, 7))
    assert events[0].data == events[1].data == {"seq": 71, "value": None}
    assert events[0].raw_data == '{"seq":71,\n"value":null}'
    assert events[2].data == events[2].raw_data == "broken!"
    assert events[3].data == events[3].raw_data == "NaN"
    assert events[4].data == [1, True]
    assert events[4].event_id == "abc-123"
    times = [event.elapsed_ms for event in events]
    assert 0 <= times[0] <= times[-1] <= result.duration_ms
    assert times == sorted(times)


@pytest.mark.parametrize("delta, has_ttft", [
    ('{"delta":""}', False), ('{"delta":false}', False), ('{"text":"hello"}', False),
    ('{"delta":"\\n"}', True), ('{"delta":" "}', True), ('{"delta":"你好"}', True),
    ('null', False), ('bad data', False),
])
async def test_ttft_uses_only_nonempty_string_delta(
    options: dict[str, Any], delta: str, has_ttft: bool
) -> None:
    stream = Stream(f"event:text_delta\ndata:{delta}\n\n".encode(), DONE)
    result = await collect_mock(options, lambda request: sse_response(stream))

    assert result.status == "completed"
    assert (result.ttft_ms is not None) == has_ttft
    assert result.received_event_count == 2
    assert result.persisted_event_count == 1
    assert read_trace(result.trace_path)[0].seq == 2


@pytest.mark.parametrize("status_code", [307, 401, 409, 429, 503])
async def test_http_errors_are_not_retried_or_logged(options: dict[str, Any], status_code: int) -> None:
    response = httpx.Response(status_code, headers={"Location": "http://example.test/"}, text=TOKEN)
    result = await collect_mock(options, lambda request: response)

    assert result.status == "http_error"
    assert result.http_status_code == status_code
    assert result.terminal_event is None
    assert result.received_event_count == result.persisted_event_count == 0
    assert result.trace_path.read_bytes() == b""
    assert response.is_closed


@pytest.mark.parametrize("headers", [{}, {"Content-Type": "application/json"}, {"Content-Type": "text/event-streamx"}])
async def test_non_sse_response(options: dict[str, Any], headers: dict[str, str]) -> None:
    response = httpx.Response(200, headers=headers, content=DONE)
    result = await collect_mock(options, lambda request: response)

    assert result.status == "protocol_error"
    assert result.http_status_code == 200
    assert result.error_type == "InvalidContentType"
    assert result.trace_path.read_bytes() == b""


async def test_mixed_case_sse_content_type(options: dict[str, Any]) -> None:
    response = httpx.Response(200, headers={"Content-Type": "Text/Event-Stream; charset=utf-8"}, content=DONE)
    result = await collect_mock(options, lambda request: response)
    assert result.status == "completed"


@pytest.mark.parametrize("last_event, status, terminal", [
    (b'event:ai_message\ndata:{"final":true,"text":"ok"}\n\n', "incomplete", None),
    (b'event:error\ndata:{"message":"upstream failed"}\n\n', "agent_error", "error"),
    (b'event:done\ndata:{"status":"failed"}\n\n', "agent_error", "done"),
    (b'event:done\ndata:{"status":"pending"}\n\n', "protocol_error", "done"),
    (b'event:done\ndata:{}\n\n', "protocol_error", "done"),
    (b'event:done\ndata:broken\n\n', "protocol_error", "done"),
])
async def test_terminal_protocol(
    options: dict[str, Any], last_event: bytes, status: str, terminal: str | None
) -> None:
    stream = Stream(PROGRESS, last_event)
    result = await collect_mock(options, lambda request: sse_response(stream))

    assert result.status == status
    assert result.terminal_event == terminal
    assert result.received_event_count == result.persisted_event_count == 2
    assert result.error_type and result.error_message
    assert read_trace(result.trace_path)[-1].raw_data.encode() in last_event
    assert stream.closed


@pytest.mark.parametrize("error, status", [
    (httpx.ConnectError(TOKEN), "connection_error"),
    (httpx.ConnectTimeout(TOKEN), "timeout"),
])
async def test_connection_failure_before_headers(
    options: dict[str, Any], error: httpx.RequestError, status: str
) -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        raise error

    result = await collect_mock(options, handler)
    assert result.status == status
    assert result.http_status_code is None
    assert result.error_type == type(error).__name__
    assert result.received_event_count == result.persisted_event_count == 0
    assert result.trace_path.read_bytes() == b""


@pytest.mark.parametrize("error, status", [
    (httpx.ReadTimeout(TOKEN), "timeout"),
    (httpx.ReadError(TOKEN), "connection_error"),
    (httpx.RemoteProtocolError(TOKEN), "connection_error"),
    (ConnectionResetError(TOKEN), "connection_error"),
])
async def test_interrupted_stream_preserves_events(
    options: dict[str, Any], error: Exception, status: str
) -> None:
    stream = Stream(PROGRESS, b'event:text_delta\ndata:{"delta":"start"}\n\n', error)
    result = await collect_mock(options, lambda request: sse_response(stream))

    assert result.status == status
    assert result.http_status_code == 200
    assert result.error_type == type(error).__name__
    assert result.ttft_ms is not None
    assert result.received_event_count == 2
    assert result.persisted_event_count == 1
    assert [event.event for event in read_trace(result.trace_path)] == ["progress"]
    assert stream.closed


async def test_total_timeout_closes_stream_and_keeps_trace(options: dict[str, Any]) -> None:
    stream = Stream(PROGRESS, asyncio.Event())
    options.update(read_timeout=30, total_timeout=0.1)
    result = await collect_mock(options, lambda request: sse_response(stream))

    assert result.status == "timeout"
    assert result.error_type == "TotalTimeout"
    assert result.terminal_event is None
    assert [event.event for event in read_trace(result.trace_path)] == ["progress"]
    assert stream.closed


async def test_cancellation_propagates_and_flushes_before_disconnect(options: dict[str, Any]) -> None:
    waiting = asyncio.Event()
    stream = Stream(PROGRESS, waiting)
    transport = httpx.MockTransport(lambda request: sse_response(stream))
    async with httpx.AsyncClient(transport=transport) as client:
        task = asyncio.create_task(collector.collect_turn(**options, client=client))
        await asyncio.wait_for(waiting.wait(), timeout=2)
        assert [event.event for event in read_trace(options["trace_path"])] == ["progress"]
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert stream.closed and not client.is_closed

    result_path = options["trace_path"].with_suffix(".result.json")
    result = CollectionResult.model_validate_json(result_path.read_bytes())
    assert result.status == "cancelled"
    assert result.received_event_count == result.persisted_event_count == 1
    assert result.terminal_event is None
    assert len(read_trace(result.trace_path)) == 1


@pytest.mark.parametrize("suffix", [".jsonl", ".result.json"])
async def test_existing_files_block_request(options: dict[str, Any], suffix: str) -> None:
    existing = options["trace_path"].with_suffix(suffix)
    existing.parent.mkdir()
    existing.write_bytes(b"previous run")
    transport = httpx.MockTransport(lambda request: pytest.fail("unexpected HTTP request"))
    async with httpx.AsyncClient(transport=transport) as client:
        result = await collector.collect_turn(**options, client=client)

    assert result.status == "io_error"
    assert result.error_type == "FileExistsError"
    assert result.http_status_code is None
    assert existing.read_bytes() == b"previous run"
    assert list(existing.parent.iterdir()) == [existing]


@pytest.mark.parametrize("fail_summary", [False, True])
async def test_local_write_failure(
    options: dict[str, Any], monkeypatch: pytest.MonkeyPatch, fail_summary: bool
) -> None:
    stream = Stream(PROGRESS, DONE)
    original_open = Path.open
    failed_path = options["trace_path"].with_suffix(".result.json" if fail_summary else ".jsonl")

    def failing_open(path: Path, mode: str = "r", **kwargs: Any) -> Any:
        if path == failed_path and mode == "x":
            if fail_summary:
                raise PermissionError(TOKEN)
            output = original_open(path, mode, **kwargs)

            def write(line: str) -> int:
                if output.tell():
                    raise OSError(TOKEN)
                return original_write(line)

            original_write = output.write
            output.write = write
            return output
        return original_open(path, mode, **kwargs)

    with monkeypatch.context() as patch:
        patch.setattr(Path, "open", failing_open)
        async with httpx.AsyncClient(transport=httpx.MockTransport(lambda request: sse_response(stream))) as client:
            result = await collector.collect_turn(**options, client=client)

    assert result.status == "io_error"
    assert TOKEN not in result.model_dump_json()
    assert result.received_event_count == 2
    assert result.terminal_event == "done"
    assert stream.closed
    if fail_summary:
        assert not result.result_path.exists()
        assert result.persisted_event_count == 2
    else:
        assert CollectionResult.model_validate_json(result.result_path.read_bytes()) == result
        assert result.persisted_event_count == 1
    assert len(read_trace(result.trace_path)) == result.persisted_event_count


async def test_token_echo_stays_out_of_trace_and_result(options: dict[str, Any]) -> None:
    stream = Stream(PROGRESS, f'event:error\ndata:{{"message":"{TOKEN}"}}\n\n'.encode())
    result = await collect_mock(options, lambda request: sse_response(stream))
    assert result.status == "protocol_error"
    assert result.error_type == "CredentialEcho"
    assert result.received_event_count == 2
    assert result.persisted_event_count == 1


@pytest.mark.parametrize("field, value", [("input_text", " "), ("client_message_id", ""), ("total_timeout", 0)])
async def test_invalid_request_is_reported_before_post(options: dict[str, Any], field: str, value: Any) -> None:
    options[field] = value
    transport = httpx.MockTransport(lambda request: pytest.fail("unexpected HTTP request"))
    async with httpx.AsyncClient(transport=transport) as client:
        result = await collector.collect_turn(**options, client=client)

    assert result.status == "protocol_error"
    assert result.http_status_code is None
    assert result.trace_path.read_bytes() == b""
    assert CollectionResult.model_validate_json(result.result_path.read_bytes()) == result


def test_cli_manages_client_and_prints_paths_and_metrics(
    options: dict[str, Any], monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        assert request.headers["X-Agent-Token"] == TOKEN
        assert request.url.path == "/turns"
        assert json.loads(request.content)["client_message_id"] == "client-1"
        return sse_response(Stream(PROGRESS, DONE))

    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    monkeypatch.setattr(httpx, "AsyncClient", lambda: client)
    monkeypatch.setenv("LOCALGUIDE_AGENT_TOKEN", TOKEN)
    monkeypatch.setattr(sys, "argv", [
        "evaluation.collect_turn", "--session-id", "session-1", "--input", "你好",
        "--client-message-id", "client-1", "--trace-path", str(options["trace_path"]),
        "--connect-timeout", "3", "--read-timeout", "4", "--total-timeout", "5",
        "--metadata", '{"city":"shenyang"}',
    ])
    with pytest.warns(UserWarning, match="Redis"):
        assert main() == 0

    assert client.is_closed
    captured = capsys.readouterr()
    assert TOKEN not in captured.out + captured.err
    report = json.loads(captured.out)
    summary = Path(report.pop("result_path"))
    assert report == json.loads(summary.read_text(encoding="utf-8"))
    assert report["status"] == "completed"
    assert report["received_event_count"] == report["persisted_event_count"] == 2
    assert report["ttft_ms"] is None
    assert report["duration_ms"] >= 0
