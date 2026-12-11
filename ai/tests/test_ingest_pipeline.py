"""处理流水线：字节 → chunk 行。用假的向量化客户端，不需要任何基础设施。"""

import asyncio
import io

import docx
import pytest

from app.ingest.errors import PermanentIngestError, RetryableIngestError
from app.ingest.pipeline import build_chunk_rows
from app.llm.errors import EmbeddingError
from tests.fakes import FakeEmbedder, vector_for

MD = (
    "# 部署手册\n\n## 3. 安装\n\n先安装依赖，然后启动服务。\n\n## 4. 运维\n\n定期备份数据库。"
).encode()


async def build(data: bytes = MD, *, file_type: str = "md", embedder=None, **kw):
    return await build_chunk_rows(
        data,
        file_type=file_type,
        file_name=kw.pop("file_name", "手册.md"),
        embedder=embedder or FakeEmbedder(),
        chunk_size=kw.pop("chunk_size", 600),
        chunk_overlap=kw.pop("chunk_overlap", 100),
        **kw,
    )


async def test_produces_rows_with_vector_tokens_and_path() -> None:
    rows = await build()
    assert [r.chunk.heading_path for r in rows] == [
        "手册 > 部署手册 > 3. 安装",
        "手册 > 部署手册 > 4. 运维",
    ]
    assert [r.chunk.chunk_index for r in rows] == [0, 1]
    for r in rows:
        assert r.embedding == vector_for(r.chunk.content)  # 向量确实对应这条 chunk 的内容
        assert len(r.embedding) == 1024
        assert r.tokens and "手册" in r.tokens  # 标题路径里的词也进了分词


async def test_embeds_the_full_content_including_heading_path() -> None:
    embedder = FakeEmbedder()
    rows = await build(embedder=embedder)
    assert embedder.calls == [[r.chunk.content for r in rows]]
    assert all(text.startswith("手册 > ") for text in embedder.calls[0])


async def test_vectors_stay_aligned_with_chunks_for_a_long_document() -> None:
    body = "\n\n".join(
        f"## 第{i}节\n\n" + "这是一段比较长的正文内容，用来产生多个切片。" * 20 for i in range(15)
    )
    rows = await build(f"# 大文档\n\n{body}".encode(), chunk_size=200, chunk_overlap=40)
    assert len(rows) > 30
    assert [r.chunk.chunk_index for r in rows] == list(range(len(rows)))
    assert all(r.embedding == vector_for(r.chunk.content) for r in rows)  # 没有错位


async def test_empty_documents_are_valid_and_make_no_embedding_call() -> None:
    embedder = FakeEmbedder()
    assert await build(b"", embedder=embedder) == []
    assert await build(b"   \n\n  ", embedder=embedder) == []
    assert embedder.calls == []  # 没有内容就不该调用（也不该为空花钱）


async def test_docx_goes_through_the_same_pipeline() -> None:
    d = docx.Document()
    d.add_heading("部署手册", level=1)
    d.add_paragraph("先安装依赖。")
    buf = io.BytesIO()
    d.save(buf)
    rows = await build(buf.getvalue(), file_type="docx", file_name="手册.docx")
    assert rows[0].chunk.heading_path == "手册 > 部署手册"


# ---------------------------------------------------------------------------
# 错误分类：决定要不要重试
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("data", "file_type", "message"),
    [
        (b"not a pdf", "pdf", "PDF"),
        (b"PK\x03\x04junk", "docx", "Word"),
        ("正文".encode("gbk"), "md", "UTF-8"),
        (b"x", "exe", "不支持的文件类型"),
    ],
)
async def test_unparseable_files_fail_permanently_with_a_user_readable_message(
    data, file_type, message
) -> None:
    embedder = FakeEmbedder()
    with pytest.raises(PermanentIngestError, match=message):
        await build(data, file_type=file_type, embedder=embedder)
    assert embedder.calls == []  # 解析失败后没有浪费向量化调用


async def test_embedding_api_failures_are_retryable() -> None:
    with pytest.raises(RetryableIngestError, match="向量化"):
        await build(embedder=FakeEmbedder(fail_times=1))


async def test_embedding_error_message_is_passed_through_without_document_content() -> None:
    secret = "客户机密正文"
    err = EmbeddingError("向量化请求失败（APITimeoutError，HTTP 504，本批 2 条）")
    with pytest.raises(RetryableIngestError) as exc:
        await build(f"# T\n\n{secret}".encode(), embedder=FakeEmbedder(fail_times=1, error=err))
    assert secret not in str(exc.value)
    assert "504" in str(exc.value)


async def test_empty_text_from_chunker_is_a_permanent_internal_error() -> None:
    with pytest.raises(PermanentIngestError, match="内部错误"):
        await build(embedder=FakeEmbedder(fail_times=1, error=ValueError("第 0 条文本为空")))


async def test_embedder_returning_wrong_number_of_vectors_is_detected() -> None:
    class Short:
        async def embed(self, texts):
            return [vector_for(t) for t in texts[:-1]]  # 少一条

    with pytest.raises(RetryableIngestError, match="期望"):
        await build(embedder=Short())


# ---------------------------------------------------------------------------
# 不能堵住事件循环
# ---------------------------------------------------------------------------


@pytest.mark.parametrize("slow_stage", ["parse_document", "chunk_blocks", "to_tsv_tokens"])
async def test_cpu_heavy_stages_do_not_block_the_event_loop(monkeypatch, slow_stage: str) -> None:
    # 解析、切分、分词都是 CPU 密集的，必须在线程里跑，否则整个期间事件循环停摆（Redis 保活失效）。
    # 用故意慢的同步函数替换其中一个阶段，让"阻塞与否"的差异是确定的，不依赖机器速度。
    # （实测真实输入下这些阶段只要几毫秒到几百毫秒，不适合拿来做确定性的断言）
    import time

    import app.ingest.pipeline as pipeline

    real = getattr(pipeline, slow_stage)

    def slow(*args, **kwargs):
        time.sleep(0.3)
        return real(*args, **kwargs)

    monkeypatch.setattr(pipeline, slow_stage, slow)

    ticks = 0

    async def ticker():
        nonlocal ticks
        while True:
            await asyncio.sleep(0.005)
            ticks += 1

    task = asyncio.create_task(ticker())
    started = time.perf_counter()
    await build()
    elapsed = time.perf_counter() - started
    task.cancel()

    assert elapsed >= 0.3
    # 慢阶段持续 0.3 秒，期间应当 tick 约 60 次；若它占着事件循环，只会有个位数
    assert ticks >= 20, f"{slow_stage} 运行期间事件循环只运转了 {ticks} 次，疑似被它堵住"


def _pdf_with_header_and_page_numbers() -> bytes:
    import pymupdf

    pdf = pymupdf.open()
    for i in range(8):
        page = pdf.new_page()
        page.insert_text((72, 40), "版权所有© 某公司", fontname="china-s", fontsize=9)
        for k in range(4):
            page.insert_text(
                (72, 150 + k * 40),
                f"第{i}页第{k}行：这是正文内容。",
                fontname="china-s",
                fontsize=11,
            )
        page.insert_text((290, 810), f"第{i + 1}/8页", fontname="china-s", fontsize=9)
    return pdf.tobytes()


async def test_noise_cleaning_applies_to_pdfs_and_can_be_switched_off() -> None:
    data = _pdf_with_header_and_page_numbers()
    cleaned = await build(data, file_type="pdf", file_name="手册.pdf")
    raw = await build(data, file_type="pdf", file_name="手册.pdf", clean_noise=False)

    joined = lambda rows: "\n".join(r.chunk.content for r in rows)  # noqa: E731
    assert "版权所有" not in joined(cleaned) and "/8页" not in joined(cleaned)
    assert "版权所有" in joined(raw) and "/8页" in joined(raw)
    assert "第3页第2行：这是正文内容。" in joined(cleaned)  # 正文一个字没少
    assert len(joined(cleaned)) < len(joined(raw))


async def test_the_switch_does_not_affect_other_formats() -> None:
    assert [r.chunk.content for r in await build(MD)] == [
        r.chunk.content for r in await build(MD, clean_noise=False)
    ]
