"""Schema for LocalGuide evaluation cases and their turn expectations."""

from __future__ import annotations

from typing import Annotated, Any

from pydantic import AfterValidator, BaseModel, ConfigDict, Field, model_validator


def _require_non_blank(value: str) -> str:
    if not value.strip():
        raise ValueError("must not be blank")
    return value


NonBlankString = Annotated[str, AfterValidator(_require_non_blank)]


class _DatasetModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class EntityReference(_DatasetModel):
    """Reference an entity by its one-based position in an earlier final answer."""

    source_turn: int = Field(ge=1)
    entity_type: str
    index: int = Field(ge=1)
    target_tool: NonBlankString | None = None
    target_argument: NonBlankString | None = None

    @model_validator(mode="after")
    def validate_target(self) -> EntityReference:
        if (self.target_tool is None) != (self.target_argument is None):
            raise ValueError("target_tool and target_argument must be set together")
        return self


class TrajectoryExpected(_DatasetModel):
    """Tool requirements for one turn. Required tools may occur in any order."""

    allow_tool_calls: bool | None = None
    required_tools: list[str] = Field(default_factory=list)
    forbidden_tools: list[str] = Field(default_factory=list)
    tool_arguments: dict[str, dict[str, Any]] = Field(
        default_factory=dict,
        description="Expected subset of arguments keyed by tool name.",
    )

    @model_validator(mode="after")
    def validate_tool_constraints(self) -> TrajectoryExpected:
        forbidden_tools = set(self.forbidden_tools)
        overlapping_tools = forbidden_tools.intersection(self.required_tools)
        if overlapping_tools:
            raise ValueError(f"required_tools and forbidden_tools overlap: {sorted(overlapping_tools)}")

        if self.allow_tool_calls is False and (self.required_tools or self.tool_arguments):
            raise ValueError("allow_tool_calls=false requires empty required_tools and tool_arguments")

        forbidden_arguments = forbidden_tools.intersection(self.tool_arguments)
        if forbidden_arguments:
            raise ValueError(f"tool_arguments contains forbidden tools: {sorted(forbidden_arguments)}")
        return self


class AnswerExpected(_DatasetModel):
    """Requirements for the final user-facing answer."""

    constraints: dict[str, Any] = Field(default_factory=dict)
    must_ground_in_tool_results: bool | None = None
    criteria: list[str] = Field(default_factory=list)


class ContextExpected(_DatasetModel):
    """Requirements for entity references and conversation state."""

    reference: EntityReference | None = None
    expected_state: dict[str, Any] = Field(default_factory=dict)
    criteria: list[str] = Field(default_factory=list)


class Expected(_DatasetModel):
    """Independent expectation groups that may be supplied for a turn."""

    trajectory: TrajectoryExpected | None = None
    answer: AnswerExpected | None = None
    context: ContextExpected | None = None


class TurnCase(_DatasetModel):
    """User input and optional expectations for one turn."""

    turn_id: int = Field(ge=1)
    input: NonBlankString
    expected: Expected | None = Field(
        default=None,
        description="A null expectation marks a turn to execute and trace without quality scoring.",
    )


class EvaluationCase(_DatasetModel):
    """A complete, ordered conversation evaluated within a single session."""

    case_id: NonBlankString
    category: NonBlankString
    description: str | None = None
    metadata: dict[str, Any] = Field(default_factory=dict)
    turns: list[TurnCase] = Field(min_length=1)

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
