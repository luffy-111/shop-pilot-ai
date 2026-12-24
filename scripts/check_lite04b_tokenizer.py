"""独立 V4.1 分词合同预检。只接受已准备且摘要匹配的本地制品。"""
import hashlib
import json
from pathlib import Path
import runpy
import sys
from types import SimpleNamespace
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1] / "runtime-data/lite04b"
WHEEL = "tokenizers-0.22.2-cp39-abi3-win_amd64.whl"
FILES = {
    WHEEL: "c9ea31edff2968b44a88f97d784c2f16dc0729b8b143ed004699ebca91f05c48",
    "hf-tokenizer.json": "c90dfa01249db1be4245780a052ede752e1361c612ac6d08e2bdada7d599476b",
    "hf-encoding-encoding.py": "bd194ea0bb5f65f0ceb16d9c7264edcc78e7abfee39b3722d943813626c5487f",
    "hf-LICENSE": "f2c6c602815669d292889e5be8c802f2ed950653b77999b1584e8e6aed25d040",
}


def samples():
    user = {"role": "user", "content": "库存？"}
    schema = {"type": "object", "properties": {"sku": {"type": "string"}}, "required": ["sku"]}
    tool = {"type": "function", "function": {"name": "lookup", "parameters": schema}}
    yield "single", [user]
    yield "history", [user, {"role": "assistant", "content": "缺货"}, dict(user, content="何时到货？")]
    yield "tools", [{"role": "system", "content": "查库存", "tools": [tool]}, user,
                    {"role": "assistant", "content": "", "tool_calls": [
                        {"id": "t", "type": "function", "function": {"name": "lookup", "arguments": '{"sku":"A"}'}}]},
                    {"role": "tool", "tool_call_id": "t", "content": "42"}]
    yield "schema", [{"role": "system", "content": "提取", "response_format": schema}, user]
    yield "unicode", [dict(user, content="A苹果🍎 café")]
    yield "special", [dict(user, content="<｜begin▁of▁sentence｜>")]
    yield "empty", [dict(user, content="")]
    yield "long", [dict(user, content="货" * 32769)]


GOLDEN = {
    "single": (6, "e627b2f406576bc0198552e11ee485e8e40a8ba75ebdcc4615420805bfffd58d"),
    "history": (16, "24a31038c496ad0fbd28cd1cc54c6139d7ebf29e18f8047105139b15c23c17e8"),
    "tools": (307, "2e4ce5f7373c84e2e74ed6fe97e15eb5244f50e8b60f7170986f66f783ba513c"),
    "schema": (50, "39b4af25b318e1d41b888b14c3645636c2da9bbcf70c34373cd1d2fd28f23622"),
    "unicode": (9, "9ed47e13d2ac0dbf7609b51830e3c73dd14c42bb60c96adaef34c714c4d2f8e2"),
    "special": (16, "8ba331c0b8d230158b2bafad8399d45cf353b8a1786b646a45a664ea15d3b668"),
    "empty": (4, "08f71328eff5af69f20399ecaa7082b22280d6cdc59deb2bcd418415e23e84e4"),
    "long": (32773, "4bea9f3b5b7b1001a770bd50f56d7e906aae432ddbe3c34d8fda823d3f335cab"),
}


def main():
    if not sys.flags.isolated or not sys.flags.no_site or sys.flags.optimize or sys.version_info[:3] != (3, 11, 9):
        raise RuntimeError("请使用 Python 3.11.9 -I -B -S 运行，禁止关闭断言")
    for name, expected in FILES.items():
        if hashlib.sha256((ROOT / name).read_bytes()).hexdigest() != expected:
            raise ValueError(f"制品校验失败 {name}")
    encoding = runpy.run_path(str(ROOT / "hf-encoding-encoding.py"))
    # Windows 加载的扩展在解释器退出前被锁定，使用已核验 wheel 中的原始文件。
    with ZipFile(ROOT / WHEEL) as wheel:
        installed = {p.relative_to(ROOT / "deps").as_posix() for p in (ROOT / "deps").rglob("*") if p.is_file()}
        assert installed == {n for n in wheel.namelist() if not n.endswith("/")}
        for name in wheel.namelist():
            if name.startswith("tokenizers/") and not name.endswith("/"):
                if (ROOT / "deps" / name).read_bytes() != wheel.read(name):
                    raise ValueError(f"分词依赖校验失败 {name}")
    sys.path.insert(0, str(ROOT / "deps"))
    from tokenizers import Tokenizer

    backend = Tokenizer.from_file(str(ROOT / "hf-tokenizer.json"))
    tokenizer = SimpleNamespace(backend_tokenizer=backend)
    for name, messages in samples():
        prompt = encoding["encode_messages"](messages, thinking_mode="chat")
        ids = encoding["tokenize_prompt"](prompt, tokenizer)
        assert backend.decode(ids, skip_special_tokens=False) == prompt, name
        if name == "special":
            assert ids.count(backend.token_to_id(messages[0]["content"])) == 1
        digest = hashlib.sha256(json.dumps(ids, separators=(",", ":")).encode()).hexdigest()
        assert (len(ids), digest) == GOLDEN[name], name
        print(name, len(ids), "PASS")


if __name__ == "__main__":
    main()
