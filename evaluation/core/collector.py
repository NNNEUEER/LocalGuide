"""向 LocalGuide 发送一次请求，逐事件落盘并记录客户端耗时。"""

import asyncio
import json
import math
import time
import warnings
from contextlib import aclosing, nullcontext
from pathlib import Path
from typing import Any, TextIO

import httpx
from httpx_sse import SSEError, ServerSentEvent, aconnect_sse

from ..schemas.collection import CollectionResult, CollectionStatus, RawSSEEvent

DEFAULT_CONNECT_TIMEOUT = 5.0
DEFAULT_READ_TIMEOUT = 115.0
DEFAULT_TOTAL_TIMEOUT = 125.0


def _fail(result: CollectionResult, status: CollectionStatus, error_type: str, message: str) -> None:
    result.status = status
    result.error_type = error_type
    result.error_message = message


def _reject_constant(value: str) -> None:
    raise ValueError(f"Invalid JSON constant: {value}")


def _record_event(
    sse: ServerSentEvent, elapsed_ms: float, trace: TextIO, result: CollectionResult, agent_token: str
) -> None:
    result.received_event_count += 1
    try:
        data = json.loads(sse.data, parse_constant=_reject_constant)
    except ValueError:
        data = sse.data

    if sse.event == "text_delta":
        delta = data.get("delta") if isinstance(data, dict) else None
        if result.ttft_ms is None and isinstance(delta, str) and delta:
            result.ttft_ms = elapsed_ms
        return

    if sse.event in ("error", "done"):
        result.terminal_event = sse.event
    if agent_token in sse.data or agent_token in sse.id or agent_token in sse.event:
        _fail(result, "protocol_error", "CredentialEcho", "SSE 响应包含请求凭证，已停止采集。")
        return

    # 构建对象并写入文件
    event = RawSSEEvent(
        seq=result.received_event_count,
        event=sse.event,
        elapsed_ms=elapsed_ms,
        data=data,
        raw_data=sse.data,
        event_id=sse.id or None,
    )
    trace.write(event.model_dump_json() + "\n")
    trace.flush()
    result.persisted_event_count += 1

    if sse.event == "error":
        _fail(result, "agent_error", "AgentError", "服务端返回 error 事件，详情见 Trace。")
    elif sse.event == "done":
        status = data.get("status") if isinstance(data, dict) else None
        if status == "completed":
            result.status = "completed"
        elif status in ("failed", "error"):
            _fail(result, "agent_error", "AgentError", "服务端在 done 事件中报告失败。")
        else:
            _fail(result, "protocol_error", "InvalidDone", "done 事件缺少有效的 status。")


async def _receive(
    client: httpx.AsyncClient,
    base_url: str,
    agent_token: str,
    timeout: httpx.Timeout,
    trace: TextIO,
    result: CollectionResult,
    started: float,
) -> None:
    async with aconnect_sse(
        client,
        "POST",
        f"{base_url.rstrip('/')}/turns",
        headers={"X-Agent-Token": agent_token},
        json={"client_message_id": result.client_message_id, "input": {"type": "text", "text": result.user_input}},
        timeout=timeout,
        follow_redirects=False,
    ) as source:
        response = source.response
        result.http_status_code = response.status_code
        if not response.is_success:
            _fail(result, "http_error", "HTTPStatusError", f"POST /turns 返回 HTTP {response.status_code}。")
            return
        content_type = response.headers.get("content-type", "")
        media_type, separator, parameters = content_type.partition(";")
        if media_type.strip().lower() != "text/event-stream":
            _fail(result, "protocol_error", "InvalidContentType", "响应 Content-Type 应为 text/event-stream。")
            return
        if media_type != "text/event-stream":
            response.headers["content-type"] = "text/event-stream" + separator + parameters

        async with aclosing(source.aiter_sse()) as events:
            async for sse in events:
                elapsed_ms = (time.perf_counter() - started) * 1000
                _record_event(sse, elapsed_ms, trace, result, agent_token)
                if result.terminal_event is not None or result.error_type is not None:
                    return
        _fail(result, "incomplete", "UnexpectedEOF", "SSE 流结束时尚未收到终止事件。")


async def collect_turn(
    *,
    base_url: str,
    session_id: str,
    input_text: str,
    client_message_id: str,
    agent_token: str,
    trace_path: str | Path,
    metadata: dict[str, Any] | None = None,
    connect_timeout: float = DEFAULT_CONNECT_TIMEOUT,
    read_timeout: float = DEFAULT_READ_TIMEOUT,
    total_timeout: float = DEFAULT_TOTAL_TIMEOUT,
    client: httpx.AsyncClient | None = None,
) -> CollectionResult:
    """采集一轮，超时单位为秒。外部 client 由调用方关闭。

    session_id 用于关联本地记录。Java 依据 Agent Token 确定会话并读取 Redis 元数据。
    """
    result = CollectionResult(
        session_id=session_id,
        client_message_id=client_message_id,
        user_input=input_text,
        trace_path=Path(trace_path),
        status="incomplete",
    )
    if metadata:
        warnings.warn("/turns 从 Redis 读取会话元数据，传入的 metadata 无法覆盖服务端值。", stacklevel=2)

    if not result.trace_path.name:
        _fail(result, "io_error", "InvalidTracePath", "Trace 路径须包含文件名。")
        return result

    try:
        result.trace_path.parent.mkdir(parents=True, exist_ok=True)
        if result.result_path.exists():
            raise FileExistsError
        output = result.trace_path.open("x", encoding="utf-8", newline="\n")
    except FileExistsError:
        _fail(result, "io_error", "FileExistsError", "Trace 或结果文件已存在，请使用新路径。")
        return result
    except OSError as error:
        _fail(result, "io_error", type(error).__name__, "无法创建 Trace 文件或父目录。")
        return result

    try:
        with output as trace:
            # 检查准备是否完备
            required = (base_url, session_id, client_message_id, input_text, agent_token)
            if not all(value.strip() for value in required):
                _fail(result, "protocol_error", "InvalidRequest", "服务地址、会话编号、消息编号、输入和凭证均为必填。")
                return result
            timeouts = (connect_timeout, read_timeout, total_timeout)
            if not all(math.isfinite(value) and value > 0 for value in timeouts):
                _fail(result, "protocol_error", "InvalidTimeout", "超时秒数必须为有限正数。")
                return result
            if client is not None and client.is_closed:
                _fail(result, "connection_error", "ClientClosed", "传入的 HTTP 客户端已关闭。")
                return result

            timeout = httpx.Timeout(10.0, connect=connect_timeout, read=read_timeout)
            async with (nullcontext(client) if client is not None else httpx.AsyncClient()) as http:
                started = time.perf_counter()
                try:
                    await asyncio.wait_for(
                        _receive(http, base_url, agent_token, timeout, trace, result, started),
                        timeout=total_timeout,
                    )
                finally:
                    result.duration_ms = (time.perf_counter() - started) * 1000
    except asyncio.CancelledError:
        _fail(result, "cancelled", "CancelledError", "调用方取消了采集任务。")
        raise
    except httpx.TimeoutException as error:
        _fail(result, "timeout", type(error).__name__, "HTTP 请求阶段超时。")
    except asyncio.TimeoutError:
        _fail(result, "timeout", "TotalTimeout", "超过整轮采集时间上限。")
    except (
        SSEError, httpx.InvalidURL, httpx.UnsupportedProtocol, httpx.LocalProtocolError,
        httpx.DecodingError, UnicodeError,
    ) as error:
        _fail(result, "protocol_error", type(error).__name__, "请求格式或 SSE 响应异常。")
    except (httpx.RequestError, ConnectionError) as error:
        _fail(result, "connection_error", type(error).__name__, "HTTP 连接失败或传输中断。")
    except OSError as error:
        _fail(result, "io_error", type(error).__name__, "写入 Trace 文件失败。")
    finally:
        try:
            with result.result_path.open("x", encoding="utf-8") as summary:
                summary.write(result.model_dump_json(indent=2) + "\n")
        except OSError as error:
            _fail(result, "io_error", type(error).__name__, "写入采集结果文件失败。")

    return result
