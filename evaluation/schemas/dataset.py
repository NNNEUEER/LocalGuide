"""定义 LocalGuide 评测用例及各轮对话预期的数据结构。"""

from __future__ import annotations

from typing import Annotated, Any

from pydantic import AfterValidator, BaseModel, ConfigDict, Field, model_validator

# 判空
def _require_non_blank(value: str) -> str:
    if not value.strip():
        raise ValueError("must not be blank")
    return value


NonBlankString = Annotated[str, AfterValidator(_require_non_blank)]

# 基类
class _DatasetModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class EntityReference(_DatasetModel):
    """按序号引用先前某轮最终回复中的实体，序号从 1 开始。"""

    source_turn: int = Field(ge=1, description="提供实体的历史轮次编号，必须小于当前轮次的 turn_id。")
    entity_type: NonBlankString = Field(description="要从历史最终回答中定位的实体类型，例如 shop、poi 或 voucher。")
    index: int = Field(ge=1, description="实体在该轮最终回答中的展示序号，从 1 开始。例如“第三家”填 3。")
    target_tool: NonBlankString | None = Field(
        default=None,
        description="指定时，本轮须调用该工具，并通过 target_argument 传入引用的实体。",
    )
    target_argument: NonBlankString | None = Field(
        default=None,
        description="目标工具中接收实体标识的参数名，例如 shopId。与 target_tool 同时填写或同时留空。",
    )

    @model_validator(mode="after")
    def validate_target(self) -> EntityReference:
        if (self.target_tool is None) != (self.target_argument is None):
            raise ValueError("target_tool and target_argument must be set together")
        return self


class TrajectoryExpected(_DatasetModel):
    """定义单轮对话的工具调用要求，必需工具的调用顺序不限。"""

    allow_tool_calls: bool | None = Field(
        default=None,
        description="本轮是否允许调用工具。false 禁止调用，true 允许调用，null 表示此项不作限制。",
    )
    required_tools: list[NonBlankString] = Field(
        default_factory=list,
        description="本轮必须各调用至少一次的工具名称列表，调用顺序不限。",
    )
    any_of_tools: list[NonBlankString] = Field(
        default_factory=list,
        description="非空时至少调用其中一个工具，可与其他必需调用重合。",
    )
    forbidden_tools: list[NonBlankString] = Field(
        default_factory=list,
        description="本轮禁止调用的工具名称列表，调用其中任一工具即违反要求。",
    )
    max_tool_calls: int | None = Field(
        default=None, ge=0, description="本轮工具调用总数上限，重复调用逐次计数。0 表示禁止调用，null 表示不限次数。",
    )
    tool_arguments: dict[NonBlankString, dict[NonBlankString, Any]] = Field(
        default_factory=dict,
        description="按工具名列出预期参数及其值。每个工具至少有一次调用须同时匹配所列参数，允许额外参数。",
    )

    def validate_call_limit(self, target_tool: str | None = None) -> None:
        if self.max_tool_calls is None:
            return

        # 同一次调用可以满足必需工具、参数约束、实体引用和候选工具中的多项要求。
        required = set(self.required_tools).union(self.tool_arguments)
        if target_tool is not None:
            required.add(target_tool)
        minimum = len(required)
        if self.any_of_tools and required.isdisjoint(self.any_of_tools):
            minimum += 1
        if self.max_tool_calls < minimum:
            raise ValueError(f"max_tool_calls={self.max_tool_calls} is below the required minimum of {minimum}")

    @model_validator(mode="after")
    def validate_tool_constraints(self) -> TrajectoryExpected:
        forbidden_tools = set(self.forbidden_tools)
        overlapping_tools = forbidden_tools.intersection(self.required_tools)
        if overlapping_tools:
            raise ValueError(f"required_tools and forbidden_tools overlap: {sorted(overlapping_tools)}")

        forbidden_alternatives = forbidden_tools.intersection(self.any_of_tools)
        if forbidden_alternatives:
            raise ValueError(f"any_of_tools and forbidden_tools overlap: {sorted(forbidden_alternatives)}")

        if self.allow_tool_calls is False and (self.required_tools or self.any_of_tools or self.tool_arguments):
            raise ValueError("allow_tool_calls=false requires empty required_tools, any_of_tools and tool_arguments")

        forbidden_arguments = forbidden_tools.intersection(self.tool_arguments)
        if forbidden_arguments:
            raise ValueError(f"tool_arguments contains forbidden tools: {sorted(forbidden_arguments)}")
        self.validate_call_limit()
        return self


class AnswerExpected(_DatasetModel):
    """定义面向用户的最终回复应满足的要求。"""

    constraints: dict[str, Any] = Field(
        default_factory=dict,
        description="最终回答应满足的业务条件，例如推荐城市、商家类型、人均预算上限和推荐数量。",
    )
    must_ground_in_tool_results: bool | None = Field(
        default=None,
        description="是否要求回答中的相关事实有本用例当前轮或历史轮的工具结果支持。null 表示不检查此项。",
    )
    criteria: list[NonBlankString] = Field(
        default_factory=list,
        description="用自然语言补充最终回答的评分标准，例如查询结果为空时应向用户说明。",
    )


class ContextExpected(_DatasetModel):
    """定义实体引用和会话状态的要求。"""

    reference: EntityReference | None = Field(
        default=None,
        description="按历史最终回答的实际展示顺序定位本轮指代的实体。null 表示无需核对实体引用。",
    )
    expected_state: dict[str, Any] = Field(
        default_factory=dict,
        description="应能从本轮最终回答或工具参数验证的对话状态，例如恢复后的预算上限。",
    )
    criteria: list[NonBlankString] = Field(
        default_factory=list,
        description="说明用什么可观察行为判断上下文理解，例如要求回答明确复述更新后的预算。",
    )


class Expected(_DatasetModel):
    """定义单轮对话的各组预期，每组均可单独指定。"""

    trajectory: TrajectoryExpected | None = Field(
        default=None, description="本轮对工具选择、调用次数和请求参数的要求。null 表示跳过轨迹检查。",
    )
    answer: AnswerExpected | None = Field(
        default=None, description="本轮最终回答的业务约束、事实依据和评分标准。null 表示跳过回答检查。",
    )
    context: ContextExpected | None = Field(
        default=None, description="本轮对历史实体指代和对话状态继承、更新或恢复的要求。null 表示跳过上下文检查。",
    )

    @model_validator(mode="after")
    def validate_expectations(self) -> Expected:
        # 省略默认值后，显式的 False 和 0 仍是有效约束。
        if not any(self.model_dump(exclude_defaults=True).values()):
            raise ValueError("expected must contain at least one check. Use null for an unscored turn")

        reference = self.context.reference if self.context is not None else None
        if reference is None or reference.target_tool is None or self.trajectory is None:
            return self

        target = reference.target_tool
        if self.trajectory.allow_tool_calls is False:
            raise ValueError("reference.target_tool conflicts with allow_tool_calls=false")
        if target in self.trajectory.forbidden_tools:
            raise ValueError(f"reference.target_tool {target!r} is in forbidden_tools")
        self.trajectory.validate_call_limit(target)
        return self


class TurnCase(_DatasetModel):
    """记录单轮对话的用户输入和可选的评测预期。"""

    turn_id: int = Field(ge=1, description="用例内的对话轮次编号，按 turns 数组顺序从 1 开始连续递增。")
    input: NonBlankString = Field(description="本轮发送给 Agent 的用户输入原文，须包含非空白字符。")
    expected: Expected | None = Field(
        default=None,
        description="本轮的评测要求，填写时至少指定一项检查。省略或设为 null 时仍执行并记录 Trace，跳过质量评分。",
    )


class EvaluationCase(_DatasetModel):
    """在同一会话中按轮次顺序评测的完整对话。"""

    case_id: NonBlankString = Field(description="评测用例编号，在同一份 JSONL 数据集中必须唯一。")
    category: NonBlankString = Field(description="评测场景分类，例如 tool_calling 或 long_context，支持自定义分类。")
    description: str | None = Field(default=None, description="用例的评测目的，例如验证切换话题后能否恢复更新过的预算。")
    metadata: dict[str, Any] = Field(
        default_factory=dict,
        description="整个用例共享的预期会话环境，例如城市、位置和时区。当前 /turns 接口从服务端会话读取实际值。",
    )
    turns: list[TurnCase] = Field(
        min_length=1, description="同一会话中按执行顺序排列的对话轮次。至少包含一轮，单轮用例也使用数组。",
    )

    @model_validator(mode="after")
    def validate_turns(self) -> EvaluationCase:
        for position, turn in enumerate(self.turns, start=1):
            if turn.turn_id != position:
                raise ValueError(f"turns[{position - 1}].turn_id must be {position}, got {turn.turn_id}")

            if turn.expected is None or turn.expected.context is None:
                continue

            reference = turn.expected.context.reference
            if reference is not None and reference.source_turn >= position:
                raise ValueError(
                    f"turns[{position - 1}].expected.context.reference.source_turn "
                    f"must refer to an earlier turn, got {reference.source_turn} for turn {position}"
                )
        return self
