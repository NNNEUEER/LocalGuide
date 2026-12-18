"""命令行入口，从本地采集文件重建单轮轨迹。"""

import argparse
from pathlib import Path

from .core.parser import parse_trace, save_trace


def main() -> None:
    parser = argparse.ArgumentParser(description="从 JSONL 和同名 .result.json 离线重建单轮轨迹。")
    parser.add_argument("trace_path", type=Path, help="Collector 生成的 JSONL 文件")
    parser.add_argument("--turn-id", type=int, default=1, help="会话中的轮次编号，默认 1")
    parser.add_argument("--legacy-user-input", help="仅在旧版采集结果缺少 user_input 时补入原句")
    parser.add_argument("--output", type=Path, help="默认在原文件旁新建同名 .trace.json")
    args = parser.parse_args()
    try:
        turn = parse_trace(args.trace_path, args.turn_id, legacy_user_input=args.legacy_user_input)
        target = save_trace(turn, args.output or args.trace_path.with_suffix(".trace.json"))
    except (OSError, ValueError) as error:
        parser.error(str(error))
    print(f"{target}  turn_id={turn.turn_id}  status={turn.collection_result.status}")
    print(
        f"llm_rounds={turn.llm_rounds}  tool_call_count={turn.tool_call_count}  "
        f"tool_result_count={turn.tool_result_count}  tool_success_count={turn.tool_success_count}"
    )


if __name__ == "__main__":
    main()
