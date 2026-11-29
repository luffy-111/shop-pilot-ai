"""受限子进程入口，仅读取标准输入中的 PDF 原件。"""

import io
import json
import sys

from pypdf import Configuration, PdfReader, apply_configuration


def main() -> None:
    if sys.platform == "linux":
        import resource

        resource.setrlimit(resource.RLIMIT_AS, (256 * 1024 * 1024,) * 2)
        resource.setrlimit(resource.RLIMIT_CPU, (8, 8))
    limits = Configuration(
        maximum_declared_stream_length=10 * 1024 * 1024,
        zlib_maximum_output_length=8 * 1024 * 1024,
        stream_decoding_work_maximum_length=32 * 1024 * 1024,
        page_tree_maximum_entries=500, page_tree_maximum_depth=32,
        stream_parsing_work_maximum_count=100_000, jbig2dec_binary=None, disable_legacy_handling=True,
    )
    data = sys.stdin.buffer.read(10 * 1024 * 1024 + 1)
    if not data.startswith(b"%PDF-") or len(data) > 10 * 1024 * 1024:
        sys.exit(2)
    with apply_configuration(limits):
        reader = PdfReader(io.BytesIO(data), strict=True, xref_stream_maximum_entries=10_000, xref_rebuild_maximum_entries=10_000)
        if reader.is_encrypted or len(reader.pages) > 100:
            sys.exit(2)
        sections = []
        total = 0
        for number, page in enumerate(reader.pages, 1):
            text = page.extract_text() or ""
            total += len(text)
            if total > 1_000_000:
                sys.exit(2)
            if text.strip():
                sections.append((number, text))
    sys.stdout.buffer.write(json.dumps(sections, ensure_ascii=False).encode("utf-8"))


if __name__ == "__main__":
    main()
