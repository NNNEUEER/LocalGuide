"""Load and validate a LocalGuide JSONL evaluation dataset."""

from os import PathLike
from pathlib import Path

from pydantic import ValidationError

from .schemas import EvaluationCase


def load_dataset(path: str | PathLike[str]) -> list[EvaluationCase]:
    """Load cases in file order, raising ValueError for an invalid line or duplicate ID."""
    source = Path(path)
    cases: list[EvaluationCase] = []
    first_line_by_id: dict[str, int] = {}

    # Pass bytes to Pydantic so decoding errors receive the same line context as JSON errors.
    with source.open("rb") as dataset:
        for line_number, line in enumerate(dataset, start=1):
            try:
                case = EvaluationCase.model_validate_json(line)
            except ValidationError as error:
                raise ValueError(f"{source}:{line_number}: {error}") from error

            first_line = first_line_by_id.get(case.case_id)
            # 查重
            if first_line is not None:
                raise ValueError(
                    f"{source}:{line_number}: duplicate case_id {case.case_id!r} "
                    f"(first used on line {first_line})"
                )
            first_line_by_id[case.case_id] = line_number
            cases.append(case)

    return cases
