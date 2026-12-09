"""Prepare local test users and Redis sessions. Never submits an order."""
import argparse
import csv
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import urllib.request

HERE = Path(__file__).resolve().parent
MYSQL = r"C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe"
DB_PASSWORD = os.environ["SPRING_DATASOURCE_PASSWORD"]
REDIS_HOST = os.environ.get("SPRING_REDIS_HOST", "localhost")
REDIS_PORT = int(os.environ.get("SPRING_REDIS_PORT", "6379"))
REDIS_PASSWORD = os.environ["SPRING_REDIS_PASSWORD"]
DB = "hmdp2"


def sql(query):
    env = dict(os.environ, MYSQL_PWD=DB_PASSWORD)
    result = subprocess.run(
        [MYSQL, "--host=127.0.0.1", "--port=3306", "--user=root", f"--database={DB}",
         "--default-character-set=utf8mb4", "--batch", "--raw", "--skip-column-names"],
        input=query, text=True, encoding="utf-8", capture_output=True, env=env, check=True,
    )
    return result.stdout.strip()


class Redis:
    def __init__(self):
        self.sock = socket.create_connection((REDIS_HOST, REDIS_PORT), timeout=10)
        self.file = self.sock.makefile("rb")
        assert self.command("AUTH", REDIS_PASSWORD) == "OK"
        assert self.command("SELECT", 0) == "OK"

    def read(self):
        line = self.file.readline()
        if not line:
            raise ConnectionError("Redis closed connection")
        kind, value = line[:1], line[1:-2]
        if kind == b"+":
            return value.decode()
        if kind == b"-":
            raise RuntimeError(value.decode())
        if kind == b":":
            return int(value)
        if kind == b"$":
            size = int(value)
            if size == -1:
                return None
            data = self.file.read(size)
            assert self.file.read(2) == b"\r\n"
            return data.decode()
        if kind == b"*":
            return [self.read() for _ in range(int(value))]
        raise RuntimeError("Unexpected Redis response")

    def command(self, *args):
        encoded = [str(arg).encode() for arg in args]
        self.sock.sendall(b"*%d\r\n" % len(encoded) + b"".join(
            b"$%d\r\n" % len(arg) + arg + b"\r\n" for arg in encoded))
        return self.read()


def inspect(redis):
    stock = redis.command("GET", "seckill:stock:11")
    order_members = redis.command("SCARD", "seckill:order:11")
    try:
        groups = redis.command("XINFO", "GROUPS", "stream.orders")
        groups = [dict(zip(g[::2], g[1::2])) for g in groups]
    except RuntimeError as error:
        if "no such key" not in str(error):
            raise
        groups = []
    return {"redis_stock": stock, "redis_order_members": order_members, "stream_groups": groups,
            "pending_rabbit_publishes": redis.command("ZCARD", "seckill:orders:outbox"),
            "database_stock": sql("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=11;"),
            "database_orders": sql("SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=11;")}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inspect", action="store_true")
    parser.add_argument("--refresh-only", action="store_true")
    args = parser.parse_args()
    redis = Redis()
    before = inspect(redis)
    if args.inspect:
        print(json.dumps(before, ensure_ascii=False))
        return
    csv_path = HERE / "users-1000.csv"
    if csv_path.exists():
        with csv_path.open(encoding="utf-8", newline="") as file:
            users = list(csv.DictReader(file))
        assert len(users) == 1000
        user_ids = ",".join(str(int(user["userId"])) for user in users)
        records = sql(f"SELECT id,phone FROM tb_user WHERE id IN ({user_ids});")
        assert {tuple(row.split("\t")) for row in records.splitlines()} == {(u["userId"], u["phone"]) for u in users}
    else:
        if args.refresh_only:
            raise RuntimeError("users-1000.csv missing; cannot refresh")
        phones = [str(19911000000 + i) for i in range(1000)]
        phone_list = ",".join(f"'{phone}'" for phone in phones)
        assert sql(f"SELECT COUNT(*) FROM tb_user WHERE phone IN ({phone_list});") == "0", "Test phone range already used"
        assert sql("SELECT COUNT(*) FROM tb_seckill_voucher WHERE voucher_id=11;") == "1"
        values = ",".join(f"('{phone}','jmeter11_{i+1:04d}','')" for i, phone in enumerate(phones))
        rows = sql("START TRANSACTION; INSERT INTO tb_user (phone,nick_name,icon) VALUES " + values + "; COMMIT; "
                   f"SELECT id,phone,nick_name,icon FROM tb_user WHERE phone IN ({phone_list}) ORDER BY phone;")
        users = []
        for row in rows.splitlines():
            parts = row.split("\t")
            users.append(dict(userId=parts[0], phone=parts[1], nickName=parts[2], token=secrets.token_hex(16)))
        assert len(users) == 1000
        with csv_path.open("w", encoding="utf-8", newline="") as file:
            writer = csv.DictWriter(file, fieldnames=["userId", "phone", "nickName", "token"])
            writer.writeheader()
            writer.writerows(users)
    for user in users:
        key = "login:token:" + user["token"]
        redis.command("HSET", key, "id", user["userId"], "nickName", user["nickName"], "icon", "")
        assert redis.command("EXPIRE", key, 7 * 24 * 3600) == 1
    for user in users:
        key = "login:token:" + user["token"]
        assert redis.command("HGET", key, "id") == user["userId"]
        assert redis.command("TTL", key) > 6 * 24 * 3600
    assert len({u["token"] for u in users}) == len({u["userId"] for u in users}) == 1000
    # Read-only authentication checks; never call the purchase endpoint.
    api_users = []
    for user in (users[0], users[499], users[-1]):
        request = urllib.request.Request("http://127.0.0.1:8081/user/me", headers={"authorization": user["token"]})
        with urllib.request.urlopen(request, timeout=10) as response:
            data = json.load(response)
        assert data["success"] and str(data["data"]["id"]) == user["userId"], data
        api_users.append(user["userId"])
    after = inspect(redis)
    assert before == after, "Voucher/order state changed during preparation; inspect before starting"
    result = dict(users=1000, min_id=min(int(u["userId"]) for u in users), max_id=max(int(u["userId"]) for u in users),
                  auth_checked_ids=api_users, session_ttl_days=7, before=before, after=after,
                  purchase_requests_sent=0, load_test_started=False)
    (HERE / "preparation-report.json").write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
