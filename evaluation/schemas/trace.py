"""按实际接收顺序描述 LocalGuide 的单轮和多轮执行轨迹。"""

from __future__ import annotations

from typing import Annotated, Any, Literal

from pydantic import BaseModel, ConfigDict, Field, model_validator

from .collection import CollectionResult


class _TraceModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class ToolCall(_TraceModel):
    """模型发起的一次工具调用，call_id 对应工具返回事件中的同名字段。"""

    call_id: str
    name: str
    arguments: dict[str, Any]


class UserMessage(_TraceModel):
    type: Literal["user"] = "user"
    input_text: str


class AIMessage(_TraceModel):
    """一次完整的模型回复，同轮不同 step 可共用 message_id。"""

    type: Literal["ai"] = "ai"
    message_id: str
    step: int = Field(ge=1)
    text: str
    tool_calls: list[ToolCall] = Field(default_factory=list)
    final: bool
    elapsed_ms: float = Field(ge=0)
    seq: int = Field(ge=1)


class ToolMessage(_TraceModel):
    """完整保留单次工具返回的业务数据、分页信息或错误。"""

    type: Literal["tool"] = "tool"
    call_id: str
    step: int = Field(ge=1)
    name: str
    result: Any
    elapsed_ms: float = Field(ge=0)
    seq: int = Field(ge=1)


Message = Annotated[UserMessage | AIMessage | ToolMessage, Field(discriminator="type")]


class TurnTrace(_TraceModel):
    """一次用户请求的消息序列及原始采集结果，包括中途结束的请求。"""

    turn_id: int = Field(ge=1)
    messages: list[Message] = Field(min_length=1)
    collection_result: CollectionResult

    @model_validator(mode="after")
    def validate_user_message(self) -> TurnTrace:
        first = self.messages[0]
        if not isinstance(first, UserMessage) or any(isinstance(msg, UserMessage) for msg in self.messages[1:]):
            raise ValueError("messages must start with exactly one user message")
        if first.input_text != self.collection_result.user_input:
            raise ValueError("messages[0].input_text must match collection_result.user_input")
        return self

    @property
    def user_input(self) -> str:
        return self.collection_result.user_input

    @property
    def final_answer(self) -> str | None:
        for message in reversed(self.messages):
            if isinstance(message, AIMessage) and message.final:
                return message.text
        return None

    @property
    def llm_rounds(self) -> int:
        return sum(isinstance(message, AIMessage) for message in self.messages)

    @property
    def tool_call_count(self) -> int:
        return sum(len(message.tool_calls) for message in self.messages if isinstance(message, AIMessage))

    @property
    def tool_result_count(self) -> int:
        return sum(isinstance(message, ToolMessage) for message in self.messages)

    @property
    def tool_success_count(self) -> int:
        return sum(
            isinstance(message.result, dict) and message.result.get("success") is True
            for message in self.messages
            if isinstance(message, ToolMessage)
        )

    def tool_results_for(self, call_id: str) -> list[ToolMessage]:
        """按接收顺序查找指定调用的全部返回，尚未收到返回时为空列表。"""
        return [
            message for message in self.messages
            if isinstance(message, ToolMessage) and message.call_id == call_id
        ]


class ConversationTrace(_TraceModel):
    """同一评测用例、同一会话下从第 1 轮开始的连续轨迹。"""

    case_id: str
    session_id: str
    turns: list[TurnTrace] = Field(min_length=1)

    @model_validator(mode="after")
    def validate_turns(self) -> ConversationTrace:
        for position, turn in enumerate(self.turns, start=1):
            if turn.turn_id != position:
                raise ValueError(f"turns[{position - 1}].turn_id must be {position}, got {turn.turn_id}")
            if turn.collection_result.session_id != self.session_id:
                raise ValueError(f"turns[{position - 1}].collection_result.session_id must match session_id")
        return self
