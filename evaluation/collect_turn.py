"""命令行入口，执行一次 LocalGuide SSE 采集。"""

import argparse
import asyncio
import json
import os
from pathlib import Path
from typing import Any
from uuid import uuid4

from .core.collector import (
    DEFAULT_CONNECT_TIMEOUT,
    DEFAULT_READ_TIMEOUT,
    DEFAULT_TOTAL_TIMEOUT,
    collect_turn,
)

# 把元数据转为json
def _metadata(value: str) -> dict[str, Any]:
    try:
        parsed = json.loads(value)
    except ValueError as error:
        raise argparse.ArgumentTypeError("metadata 应为 JSON 对象") from error
    if not isinstance(parsed, dict):
        raise argparse.ArgumentTypeError("metadata 应为 JSON 对象")
    return parsed


def main() -> int:
    parser = argparse.ArgumentParser(description="采集单轮 SSE，使用环境变量 LOCALGUIDE_AGENT_TOKEN 鉴权。")
    parser.add_argument("--base-url", default="http://127.0.0.1:8001", help="Agent 地址，可含 /agent 代理前缀")
    parser.add_argument("--session-id", required=True, help="与 Agent Token 对应的会话编号，用于本地记录")
    parser.add_argument("--input", required=True, dest="input_text", help="本轮用户输入")
    parser.add_argument("--client-message-id", default=str(uuid4()), help="默认生成新 UUID")
    parser.add_argument("--metadata", type=_metadata, help="JSON 对象，实际环境由服务端会话决定")
    parser.add_argument("--trace-path", required=True, type=Path, help="新建的 JSONL 文件路径")
    parser.add_argument("--connect-timeout", type=float, default=DEFAULT_CONNECT_TIMEOUT, help="连接超时秒数")
    parser.add_argument("--read-timeout", type=float, default=DEFAULT_READ_TIMEOUT, help="单次网络读取超时秒数")
    parser.add_argument("--total-timeout", type=float, default=DEFAULT_TOTAL_TIMEOUT, help="整轮超时秒数")
    args = parser.parse_args()
    token = os.environ.get("LOCALGUIDE_AGENT_TOKEN", "").strip()
    if not token:
        parser.error("请先设置 LOCALGUIDE_AGENT_TOKEN 环境变量")

    result = asyncio.run(collect_turn(**vars(args), agent_token=token))
    report = result.model_dump(mode="json")
    report["result_path"] = str(result.result_path)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if result.status == "completed" else 1


if __name__ == "__main__":
    raise SystemExit(main())
