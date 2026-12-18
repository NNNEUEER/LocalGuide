"""单轮 SSE 采集的事件记录和执行结果。"""

from pathlib import Path
from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field


CollectionStatus = Literal[
    "completed", "agent_error", "http_error", "timeout", "connection_error",
    "incomplete", "protocol_error", "io_error", "cancelled",
]


def result_path_for(trace_path: Path) -> Path:
    """由原始事件文件名定位同目录的采集结果。"""
    return trace_path.with_suffix(".result.json")


class RawSSEEvent(BaseModel):
    """按接收顺序编号，保留 SSE 解码后的原文和 JSON 解析值。"""

    model_config = ConfigDict(extra="forbid", strict=True)

    seq: int = Field(
        ge=1, description="采集器按本轮接收顺序从 1 开始分配的序号。text_delta 也占序号，因此文件中可能跳号。",
    )
    event: str = Field(description="SSE 事件名称，例如 progress、ai_message、tool_result 或 done。")
    elapsed_ms: float = Field(ge=0, description="从客户端发起本轮 HTTP 请求到收到该事件的累计耗时，单位为毫秒。")
    data: Any = Field(description="将 SSE 的 data 内容按 JSON 解析得到的值。解析失败时保留原始字符串。")
    raw_data: str = Field(description="SSE 协议解码后、JSON 解析前的 data 字符串，多行 data 使用换行符拼接。")
    event_id: str | None = Field(
        default=None, description="SSE 解码器提供的事件 ID，可沿用上一次收到的 id。尚无 ID 或已清空时为 null。",
    )


class CollectionResult(BaseModel):
    """一次请求的采集状态和客户端计时，时间单位为毫秒。"""

    model_config = ConfigDict(extra="forbid", strict=True)

    session_id: str = Field(description="调用方提供的会话编号，用于关联同一会话的多轮记录，应与 Agent Token 绑定的会话一致。")
    client_message_id: str = Field(description="客户端为本轮请求分配的消息编号，服务端在同一会话内用它识别重复提交。")
    user_input: str = Field(description="发送给 /turns 的 input.text 原文，供离线重建用户消息。")
    trace_path: Path = Field(description="本轮原始 SSE 事件的 JSONL 输出路径，采集结果另存为同目录下的 .result.json 文件。")
    status: CollectionStatus = Field(description="本轮采集的执行状态。仅收到 status 为 completed 的 done 事件且采集成功时记为 completed。")
    received_event_count: int = Field(
        default=0, ge=0, description="实际收到的 SSE 事件总数，包含所有 text_delta 事件和未知事件。",
    )
    persisted_event_count: int = Field(
        default=0, ge=0, description="成功写入并刷新到 JSONL 文件的事件条数，不含 text_delta。",
    )
    duration_ms: float = Field(
        default=0.0, ge=0, description="从发起 HTTP 请求到本轮采集结束的总耗时，单位为毫秒。请求发起前失败时为 0。",
    )
    ttft_ms: float | None = Field(
        default=None, ge=0,
        description="从发起请求到收到首个非空字符串 delta 的耗时，单位为毫秒。空格和换行有效，未收到时为 null。",
    )
    http_status_code: int | None = Field(
        default=None, description="服务端返回的 HTTP 状态码，未收到响应时为 null。采集是否成功由 status 表示。",
    )
    terminal_event: str | None = Field(
        default=None, description="实际收到的 SSE 终止事件名称（done 或 error），流结束前未收到时为 null。",
    )
    error_type: str | None = Field(
        default=None, description="采集失败或取消时的异常类名或错误标识，例如 ReadTimeout 或 UnexpectedEOF。成功时为 null。",
    )
    error_message: str | None = Field(default=None, description="说明本轮采集失败或取消原因的文字，成功时为 null。")

    @property
    def result_path(self) -> Path:
        """由 trace_path 推导出的采集结果文件路径，例如 turn_001.result.json。"""
        return result_path_for(self.trace_path)
