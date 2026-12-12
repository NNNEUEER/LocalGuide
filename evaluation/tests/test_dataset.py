import json
from pathlib import Path
from typing import Any

import pytest
from pydantic import BaseModel, ValidationError

from evaluation.dataset_loader import load_dataset
from evaluation.schemas import (
    AnswerExpected,
    ContextExpected,
    EntityReference,
    EvaluationCase,
    Expected,
    TrajectoryExpected,
    TurnCase,
)


def case_data(case_id: str = "sample") -> dict[str, Any]:
    return {
        "case_id": case_id,
        "category": "custom_category",
        "turns": [{"turn_id": 1, "input": "  你好  "}],
    }


def reference_data(source_turn: int = 1) -> dict[str, Any]:
    return {"source_turn": source_turn, "entity_type": "shop", "index": 3}


def test_single_turn_and_optional_expectations() -> None:
    case = EvaluationCase.model_validate(case_data())

    assert case.category == "custom_category"
    assert case.description is None
    assert case.metadata == {}
    assert case.turns[0].input == "  你好  "
    assert case.turns[0].expected is None
    assert TurnCase(turn_id=1, input="你好", expected=None).expected is None


@pytest.mark.parametrize("expected", [
    {},
    {"trajectory": None, "answer": None, "context": None},
    {"trajectory": {"any_of_tools": []}, "answer": {}, "context": {"expected_state": {}}},
])
def test_empty_expectations_must_use_null(expected: dict[str, Any]) -> None:
    with pytest.raises(ValidationError, match="expected must contain at least one check"):
        TurnCase.model_validate({"turn_id": 1, "input": "你好", "expected": expected})


@pytest.mark.parametrize("expected", [
    {"trajectory": {"allow_tool_calls": False}},
    {"trajectory": {"max_tool_calls": 0}},
    {"answer": {"must_ground_in_tool_results": False}},
    {"context": {"expected_state": {"budget": 0, "outdoor": False}}},
])
def test_zero_and_false_expectations_are_preserved(expected: dict[str, Any]) -> None:
    assert Expected.model_validate(expected).model_dump(exclude_defaults=True) == expected


def test_multiturn_reference_can_point_to_an_unscored_turn() -> None:
    data = case_data()
    data["metadata"] = {"city": "shenyang", "custom_env": {"coords": [123.43, 41.8]}}
    reference = {**reference_data(), "target_tool": "listShopVouchers", "target_argument": "shopId"}
    data["turns"].append({
        "turn_id": 2,
        "input": "第三家有优惠券吗？",
        "expected": {"context": {"reference": reference, "expected_state": {"selection": ["shop", 3]}}},
    })

    case = EvaluationCase.model_validate(data)

    second_turn = case.turns[1]
    assert case.metadata == data["metadata"]
    assert case.turns[0].expected is None
    assert second_turn.expected is not None
    assert second_turn.expected.context == ContextExpected(
        reference=EntityReference.model_validate(reference),
        expected_state={"selection": ["shop", 3]},
    )


@pytest.mark.parametrize("model, field, nonempty_value", [
    (EvaluationCase, "metadata", {"city": "shenyang"}),
    (TrajectoryExpected, "required_tools", ["getShop"]),
    (TrajectoryExpected, "any_of_tools", ["searchShopsByType", "searchShopsByName"]),
    (TrajectoryExpected, "forbidden_tools", ["listShopVouchers"]),
    (TrajectoryExpected, "tool_arguments", {"getShop": {"shopId": 8}}),
    (AnswerExpected, "constraints", {"budget": {"value": 100, "currency": "CNY"}}),
    (AnswerExpected, "criteria", ["简短回应"]),
    (ContextExpected, "expected_state", {"past_topics": ["烧烤", "KTV"]}),
    (ContextExpected, "criteria", ["恢复之前的话题"]),
])
def test_mutable_defaults_are_independent(
    model: type[BaseModel], field: str, nonempty_value: dict[str, Any] | list[str]
) -> None:
    payload = case_data() if model is EvaluationCase else {}
    first = getattr(model.model_validate(payload), field)
    second = getattr(model.model_validate(payload), field)

    if isinstance(first, dict):
        first.update(nonempty_value)
    else:
        first.extend(nonempty_value)

    assert first == nonempty_value
    assert second == type(second)()


@pytest.mark.parametrize("value", ["", " \t\n\u3000"])
@pytest.mark.parametrize("field", ["case_id", "category", "input"])
def test_blank_strings_are_rejected(field: str, value: str) -> None:
    data = case_data()
    target = data["turns"][0] if field == "input" else data
    target[field] = value

    with pytest.raises(ValidationError, match="must not be blank") as error:
        EvaluationCase.model_validate(data)

    location = ("turns", 0, "input") if field == "input" else (field,)
    assert error.value.errors()[0]["loc"] == location


def test_empty_turns_are_rejected() -> None:
    with pytest.raises(ValidationError) as error:
        EvaluationCase.model_validate({**case_data(), "turns": []})

    assert error.value.errors()[0]["loc"] == ("turns",)


@pytest.mark.parametrize("turn_ids", [(2,), (1, 3), (1, 1), (1, 3, 2)])
def test_turn_ids_must_start_at_one_and_be_consecutive(turn_ids: tuple[int, ...]) -> None:
    turns = [{"turn_id": turn_id, "input": "你好"} for turn_id in turn_ids]

    with pytest.raises(ValidationError, match=r"turns\[\d+\].turn_id must be \d+, got \d+"):
        EvaluationCase.model_validate({**case_data(), "turns": turns})


@pytest.mark.parametrize("current_turn, source_turn", [(1, 1), (2, 2), (2, 5)])
def test_reference_must_point_to_a_prior_turn(current_turn: int, source_turn: int) -> None:
    turns: list[dict[str, Any]] = [{"turn_id": i, "input": "你好"} for i in range(1, current_turn + 1)]
    turns[-1]["expected"] = {"context": {"reference": reference_data(source_turn)}}

    with pytest.raises(ValidationError, match=r"reference.source_turn must refer to an earlier turn"):
        EvaluationCase.model_validate({**case_data(), "turns": turns})


@pytest.mark.parametrize("field", ["index", "source_turn"])
@pytest.mark.parametrize("value", [0, -1])
def test_reference_position_and_source_are_one_based(field: str, value: int) -> None:
    with pytest.raises(ValidationError) as error:
        EntityReference.model_validate({**reference_data(), field: value})

    assert error.value.errors()[0]["loc"] == (field,)


@pytest.mark.parametrize("target", [{"target_tool": "getShop"}, {"target_argument": "shopId"}])
def test_reference_target_fields_must_be_paired(target: dict[str, str]) -> None:
    with pytest.raises(ValidationError, match="target_tool and target_argument must be set together"):
        EntityReference.model_validate({**reference_data(), **target})


def test_reference_target_fields_can_both_be_null() -> None:
    reference = EntityReference.model_validate({**reference_data(), "target_tool": None, "target_argument": None})

    assert reference.target_tool is reference.target_argument is None


@pytest.mark.parametrize("field", ["entity_type", "target_tool", "target_argument"])
def test_blank_reference_field_is_rejected(field: str) -> None:
    data = {**reference_data(), "target_tool": "getShop", "target_argument": "shopId"}

    with pytest.raises(ValidationError, match="must not be blank") as error:
        EntityReference.model_validate({**data, field: " "})

    assert error.value.errors()[0]["loc"] == (field,)


@pytest.mark.parametrize("trajectory", [
    {"required_tools": [" "]},
    {"forbidden_tools": [""]},
    {"any_of_tools": ["getShop", "\t"]},
    {"tool_arguments": {" ": {"shopId": 1}}},
    {"tool_arguments": {"getShop": {" ": 1}}},
])
def test_blank_tool_and_argument_names_are_rejected(trajectory: dict[str, Any]) -> None:
    with pytest.raises(ValidationError, match="must not be blank"):
        TrajectoryExpected.model_validate(trajectory)


@pytest.mark.parametrize("group", ["answer", "context"])
def test_blank_criteria_do_not_count_as_checks(group: str) -> None:
    with pytest.raises(ValidationError, match="must not be blank"):
        Expected.model_validate({group: {"criteria": ["  "]}})


@pytest.mark.parametrize("trajectory, reason", [
    ({"required_tools": ["getShop"], "forbidden_tools": ["getShop"]},
     "required_tools and forbidden_tools overlap"),
    ({"allow_tool_calls": False, "required_tools": ["getShop"]},
     "allow_tool_calls=false"),
    ({"allow_tool_calls": False, "tool_arguments": {"getShop": {}}},
     "allow_tool_calls=false"),
    ({"allow_tool_calls": False, "any_of_tools": ["getShop"]}, "allow_tool_calls=false"),
    ({"any_of_tools": ["getShop", "searchShopsByName"], "forbidden_tools": ["getShop"]},
     "any_of_tools and forbidden_tools overlap"),
    ({"forbidden_tools": ["getShop"], "tool_arguments": {"getShop": {"shopId": 8}}},
     "tool_arguments contains forbidden tools"),
])
def test_conflicting_tool_constraints_are_rejected(trajectory: dict[str, Any], reason: str) -> None:
    with pytest.raises(ValidationError, match=reason):
        TrajectoryExpected.model_validate(trajectory)


@pytest.mark.parametrize("value", [-1, True, "2", 1.5])
def test_call_limit_is_a_nonnegative_integer(value: Any) -> None:
    with pytest.raises(ValidationError, match="max_tool_calls"):
        TrajectoryExpected.model_validate({"max_tool_calls": value})


@pytest.mark.parametrize("trajectory", [
    {"any_of_tools": ["getShop"], "max_tool_calls": 0},
    {"required_tools": ["getShop"], "max_tool_calls": 0},
    {"tool_arguments": {"getShop": {"shopId": 8}}, "max_tool_calls": 0},
    {"required_tools": ["listShopTypes", "searchShopsByType"], "max_tool_calls": 1},
    {"required_tools": ["listShopTypes"], "any_of_tools": ["searchShopsByName", "searchShopsByType"],
     "max_tool_calls": 1},
])
def test_call_limit_must_allow_all_required_calls(trajectory: dict[str, Any]) -> None:
    with pytest.raises(ValidationError, match="below the required minimum"):
        TrajectoryExpected.model_validate(trajectory)


def test_one_call_can_satisfy_multiple_expectations() -> None:
    trajectory = TrajectoryExpected(
        required_tools=["searchShopsByName"],
        any_of_tools=["searchShopsByName", "searchShopsByType"],
        tool_arguments={"searchShopsByName": {"current": 1}},
        max_tool_calls=1,
    )
    assert trajectory.max_tool_calls == 1


@pytest.mark.parametrize("trajectory, reason", [
    ({"allow_tool_calls": False}, "reference.target_tool conflicts with allow_tool_calls=false"),
    ({"forbidden_tools": ["listShopVouchers"]}, "reference.target_tool.*forbidden_tools"),
    ({"max_tool_calls": 0}, "required minimum of 1"),
    ({"any_of_tools": ["getShop", "searchShopsByName"], "max_tool_calls": 1}, "required minimum of 2"),
])
def test_target_tool_is_checked_against_trajectory(trajectory: dict[str, Any], reason: str) -> None:
    reference = {**reference_data(), "target_tool": "listShopVouchers", "target_argument": "shopId"}
    with pytest.raises(ValidationError, match=reason):
        Expected.model_validate({"trajectory": trajectory, "context": {"reference": reference}})


def test_reference_can_satisfy_a_tool_alternative() -> None:
    reference = EntityReference(**reference_data(), target_tool="getShop", target_argument="shopId")
    context = ContextExpected(reference=reference)
    trajectory = TrajectoryExpected(any_of_tools=["getShop", "searchShopsByName"], max_tool_calls=1)
    assert Expected(trajectory=trajectory, context=context).context == context


def test_answer_only_reference_can_forbid_tools() -> None:
    answer_only = ContextExpected(reference=EntityReference(**reference_data()))
    no_tools = TrajectoryExpected(allow_tool_calls=False)
    assert Expected(trajectory=no_tools, context=answer_only).context == answer_only


def test_trajectory_accepts_partial_arguments_and_independent_tool_lists() -> None:
    trajectory = TrajectoryExpected(
        required_tools=["listShopTypes", "searchShopsByType"],
        forbidden_tools=["listShopVouchers"],
        tool_arguments={"searchShopsByType": {"typeId": 1}},
    )

    assert trajectory.allow_tool_calls is None
    assert trajectory.tool_arguments == {"searchShopsByType": {"typeId": 1}}


@pytest.mark.parametrize("model, payload", [
    (EvaluationCase, case_data()),
    (TurnCase, {"turn_id": 1, "input": "你好"}),
    (Expected, {}),
    (TrajectoryExpected, {}),
    (AnswerExpected, {}),
    (ContextExpected, {}),
    (EntityReference, reference_data()),
])
def test_unknown_fields_are_forbidden_on_every_model(model: type[BaseModel], payload: dict[str, Any]) -> None:
    with pytest.raises(ValidationError) as error:
        model.model_validate({**payload, "typo": True})

    assert error.value.errors()[0]["type"] == "extra_forbidden"


@pytest.mark.parametrize("value", ["1", 1.0, True])
def test_turn_id_rejects_non_integer_types(value: str | float | bool) -> None:
    with pytest.raises(ValidationError) as error:
        TurnCase.model_validate({"turn_id": value, "input": "你好"})

    assert error.value.errors()[0]["type"] == "int_type"


def test_loader_preserves_file_order(tmp_path: Path) -> None:
    path = tmp_path / "ordered.jsonl"
    data = [case_data("b"), case_data("a")]
    path.write_text("\n".join(json.dumps(case, ensure_ascii=False) for case in data), encoding="utf-8")

    cases = load_dataset(str(path))

    assert cases == [EvaluationCase.model_validate(case) for case in data]


@pytest.mark.parametrize("invalid_line, reason", [
    (b"{", "Invalid JSON"),
    (b"   ", "Invalid JSON"),
    (b'{"case_id":"\xff"}', "Invalid JSON"),
    (b'{"case_id":"bad","category":"demo","turns":[]}', "turns"),
])
def test_loader_reports_file_line_and_reason(tmp_path: Path, invalid_line: bytes, reason: str) -> None:
    path = tmp_path / "invalid.jsonl"
    path.write_bytes(json.dumps(case_data()).encode("utf-8") + b"\r\n" + invalid_line + b"\r\n")

    with pytest.raises(ValueError) as error:
        load_dataset(path)

    assert str(error.value).startswith(f"{path}:2:")
    assert reason in str(error.value)
    assert isinstance(error.value.__cause__, ValidationError)


def test_loader_rejects_duplicate_case_ids(tmp_path: Path) -> None:
    path = tmp_path / "duplicates.jsonl"
    data = [case_data("repeated"), case_data("unique"), case_data("repeated")]
    path.write_text("\n".join(json.dumps(case) for case in data), encoding="utf-8")

    with pytest.raises(ValueError) as error:
        load_dataset(path)

    assert str(error.value) == f"{path}:3: duplicate case_id 'repeated' (first used on line 1)"


def test_loader_identifies_turn_with_unreachable_target_tool(tmp_path: Path) -> None:
    path = tmp_path / "conflict.jsonl"
    data = case_data()
    reference = {**reference_data(), "target_tool": "getShop", "target_argument": "shopId"}
    data["turns"].append({
        "turn_id": 2,
        "input": "它几点关门？",
        "expected": {
            "trajectory": {"allow_tool_calls": False},
            "context": {"reference": reference},
        },
    })
    path.write_text(json.dumps(case_data("first")) + "\n" + json.dumps(data), encoding="utf-8")

    with pytest.raises(ValueError) as error:
        load_dataset(path)

    assert str(error.value).startswith(f"{path}:2:")
    assert "turns.1.expected" in str(error.value)
    assert "reference.target_tool conflicts with allow_tool_calls=false" in str(error.value)


@pytest.fixture(scope="module")
def example_cases() -> dict[str, EvaluationCase]:
    examples = Path(__file__).resolve().parents[1] / "datasets" / "examples.jsonl"
    return {case.case_id: case for case in load_dataset(examples)}


def test_all_example_cases_load(example_cases: dict[str, EvaluationCase]) -> None:
    assert example_cases.keys() >= {
        "shenyang-bbq-under-100",
        "greeting-without-tools",
        "third-shop-vouchers",
        "third-shop-pronoun-hours",
        "bbq-budget-update-and-resume",
        "recall-dining-preferences-after-12-turns",
    }
    long_context = example_cases["recall-dining-preferences-after-12-turns"]
    assert len(long_context.turns[1:-1]) >= 12
    assert all(turn.expected is None for turn in long_context.turns[1:-1])
    assert long_context.turns[-1].expected is not None


def test_examples_allow_alternative_search_and_grounded_recall(example_cases: dict[str, EvaluationCase]) -> None:
    search = example_cases["shenyang-bbq-under-100"].turns[0].expected
    assert search is not None and search.trajectory is not None
    assert set(search.trajectory.any_of_tools) == {"searchShopsByName", "searchShopsByType"}
    assert not search.trajectory.required_tools
    assert not search.trajectory.tool_arguments

    hours = example_cases["third-shop-pronoun-hours"].turns[-1].expected
    assert hours is not None and hours.trajectory is None
    assert hours.context is not None and hours.context.reference is not None
    assert hours.context.reference.target_tool is None
    assert hours.answer is not None and hours.answer.must_ground_in_tool_results is True


def test_state_examples_specify_observable_evidence(example_cases: dict[str, EvaluationCase]) -> None:
    for case in example_cases.values():
        for turn in case.turns:
            context = turn.expected.context if turn.expected else None
            if context and context.expected_state:
                assert context.criteria, (case.case_id, turn.turn_id)

    recovery = example_cases["bbq-budget-update-and-resume"].turns[-1]
    assert "上限" in recovery.input and "150" not in recovery.input
    assert recovery.expected is not None and recovery.expected.context is not None
    context = recovery.expected.context
    assert context.expected_state["max_price_per_person_cny"] == 150
    assert any("150" in criterion for criterion in context.criteria)
