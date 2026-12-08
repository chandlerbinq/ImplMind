"""文档解析器：Markdown、Word、PDF。测试文档全部用代码生成，不提交二进制文件。"""

import io
import zipfile

import docx
import pymupdf
import pytest

from app.ingest.docx_parser import parse_docx
from app.ingest.markdown_parser import parse_markdown
from app.ingest.models import ParseError
from app.ingest.pdf_parser import MAX_PAGES, parse_pdf

DOC = "手册"


def paths(doc) -> list[tuple[str, ...]]:
    return [b.heading_path for b in doc.blocks]


# ===========================================================================
# Markdown
# ===========================================================================

MD = """---
title: 元数据不是正文
---
# 部署手册

简介一段。

## 3. 安装

先装依赖：

1. 安装 JDK
2. 安装 **PostgreSQL**
   - 版本 18

```bash
docker compose up -d
```

### 3.2 数据库配置

| 参数 | 值 |
|---|---|
| 端口 | 5432 |

## 4. 运维

> 注意备份
"""


def test_markdown_heading_paths_follow_hierarchy() -> None:
    doc = parse_markdown(MD.encode(), DOC)
    assert doc.has_structure
    assert paths(doc) == [
        (DOC, "部署手册"),
        (DOC, "部署手册", "3. 安装"),
        (DOC, "部署手册", "3. 安装", "3.2 数据库配置"),
        (DOC, "部署手册", "4. 运维"),  # 回到同级后，3.2 不应残留在路径里
    ]


def test_markdown_front_matter_is_not_content() -> None:
    text = " ".join(b.text for b in parse_markdown(MD.encode(), DOC).blocks)
    assert "元数据不是正文" not in text


def test_markdown_front_matter_must_not_become_a_heading() -> None:
    # 不去除 front matter 时，markdown-it 会把 "title: x\n---" 当成 setext 标题。
    # 若后面接的是 "# 一级标题" 会碰巧把它弹出（上面的用例抓不到）；
    # 后面接正文时它就会残留在标题路径里
    doc = parse_markdown("---\ntitle: 元数据\nauthor: 张三\n---\n正文内容在这里。\n".encode(), DOC)
    assert doc.has_structure is False
    assert paths(doc) == [(DOC,)]
    assert doc.blocks[0].text == "正文内容在这里。"


def test_markdown_horizontal_rule_is_not_mistaken_for_front_matter() -> None:
    # 只有文档开头的 --- ... --- 才是 front matter；正文中间的分隔线不能吞掉内容
    doc = parse_markdown("# A\n\n前文。\n\n---\n\n后文。\n".encode(), DOC)
    text = doc.blocks[0].text
    assert "前文。" in text and "后文。" in text


def test_markdown_keeps_code_blocks_tables_and_numbered_steps() -> None:
    blocks = {b.heading_path[-1]: b.text for b in parse_markdown(MD.encode(), DOC).blocks}
    install = blocks["3. 安装"]
    assert "docker compose up -d" in install  # 代码块原样保留
    assert "1. 安装 JDK" in install and "2. 安装 PostgreSQL" in install  # 步骤编号保留
    assert "  - 版本 18" in install  # 嵌套列表缩进
    assert "**" not in install  # 强调标记被去掉
    assert blocks["3.2 数据库配置"] == "参数 | 值\n端口 | 5432"  # 表格每行一条
    assert blocks["4. 运维"] == "注意备份"


def test_markdown_without_headings_has_no_structure() -> None:
    doc = parse_markdown("只有一段话。\n\n还有另一段。".encode(), DOC)
    assert doc.has_structure is False
    assert paths(doc) == [(DOC,)]  # 相邻块合并，路径只有文档名
    assert doc.blocks[0].text == "只有一段话。\n\n还有另一段。"


def test_markdown_text_before_first_heading_belongs_to_document() -> None:
    doc = parse_markdown("前言内容。\n\n# 第一章\n\n正文。".encode(), DOC)
    assert paths(doc) == [(DOC,), (DOC, "第一章")]


def test_markdown_skipped_heading_levels() -> None:
    # 从 # 直接跳到 ###：路径不应凭空多出一级
    doc = parse_markdown("# A\n\n### C\n\n正文".encode(), DOC)
    assert paths(doc) == [(DOC, "A", "C")]


def test_markdown_empty_heading_and_empty_document() -> None:
    assert parse_markdown(b"", DOC).blocks == []
    assert parse_markdown("#\n\n正文".encode(), DOC).blocks[0].heading_path == (DOC,)


def test_markdown_accepts_bom_and_rejects_non_utf8() -> None:
    assert parse_markdown(
        b"\xef\xbb\xbf# \xe6\xa0\x87\xe9\xa2\x98\n\n\xe6\xad\xa3\xe6\x96\x87", DOC
    ).has_structure
    with pytest.raises(ParseError, match="UTF-8"):
        parse_markdown("正文".encode("gbk"), DOC)


def test_markdown_html_tags_are_not_treated_as_content() -> None:
    doc = parse_markdown("# T\n\n<script>alert(1)</script>\n\n正文".encode(), DOC)
    assert "script" not in " ".join(b.text for b in doc.blocks)


def test_markdown_blocks_have_no_page_number() -> None:
    assert all(b.page_no is None for b in parse_markdown(MD.encode(), DOC).blocks)


# ===========================================================================
# Word
# ===========================================================================


def make_docx(build) -> bytes:
    document = docx.Document()
    build(document)
    buffer = io.BytesIO()
    document.save(buffer)
    return buffer.getvalue()


def _build_manual(d) -> None:
    d.add_heading("部署手册", level=0)
    d.add_paragraph("简介一段。")
    d.add_heading("3. 安装", level=1)
    d.add_paragraph("先装依赖：")
    d.add_paragraph("安装 JDK", style="List Bullet")
    d.add_paragraph("安装 PostgreSQL", style="List Bullet")
    d.add_heading("3.2 数据库配置", level=2)
    table = d.add_table(rows=2, cols=2)
    table.cell(0, 0).text, table.cell(0, 1).text = "参数", "值"
    table.cell(1, 0).text, table.cell(1, 1).text = "端口", "5432"
    d.add_heading("4. 运维", level=1)
    d.add_paragraph("定期备份。")


def test_docx_heading_paths_follow_styles() -> None:
    doc = parse_docx(make_docx(_build_manual), DOC)
    assert doc.has_structure
    assert paths(doc) == [
        (DOC, "部署手册"),
        (DOC, "部署手册", "3. 安装"),
        (DOC, "部署手册", "3. 安装", "3.2 数据库配置"),
        (DOC, "部署手册", "4. 运维"),
    ]


def test_docx_tables_are_not_lost_and_stay_in_place() -> None:
    blocks = {b.heading_path[-1]: b.text for b in parse_docx(make_docx(_build_manual), DOC).blocks}
    # document.paragraphs 不含表格；只遍历它会让配置参数表整个丢失
    assert blocks["3.2 数据库配置"] == "参数 | 值\n端口 | 5432"


def test_docx_list_items_are_grouped_and_marked() -> None:
    text = {b.heading_path[-1]: b.text for b in parse_docx(make_docx(_build_manual), DOC).blocks}[
        "3. 安装"
    ]
    assert text == "先装依赖：\n\n- 安装 JDK\n- 安装 PostgreSQL"  # 列表项之间只换一行


def test_docx_merged_cells_are_not_duplicated() -> None:
    def build(d):
        d.add_heading("T", level=1)
        table = d.add_table(rows=2, cols=3)
        table.cell(0, 0).merge(table.cell(0, 2)).text = "合并的标题"
        for i, v in enumerate(["a", "b", "c"]):
            table.cell(1, i).text = v

    text = parse_docx(make_docx(build), DOC).blocks[0].text
    assert text == "合并的标题\na | b | c"


def test_docx_without_heading_styles_has_no_structure() -> None:
    doc = parse_docx(make_docx(lambda d: d.add_paragraph("只有正文。")), DOC)
    assert doc.has_structure is False
    assert paths(doc) == [(DOC,)]


def test_docx_blank_paragraphs_are_skipped_and_empty_doc_is_empty() -> None:
    assert (
        parse_docx(make_docx(lambda d: (d.add_paragraph(""), d.add_paragraph("  "))), DOC).blocks
        == []
    )


def test_docx_corrupt_files_raise_parse_error() -> None:
    for bad in (b"", b"not a zip at all", b"PK\x03\x04garbage"):
        with pytest.raises(ParseError, match="Word"):
            parse_docx(bad, DOC)


def test_docx_valid_zip_that_is_not_word_raises_parse_error() -> None:
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as zf:
        zf.writestr("hello.txt", "hi")
    with pytest.raises(ParseError, match="Word"):
        parse_docx(buffer.getvalue(), DOC)


def test_docx_zip_bomb_is_rejected_before_parsing(monkeypatch: pytest.MonkeyPatch) -> None:
    import app.ingest.docx_parser as module

    monkeypatch.setattr(module, "_MAX_UNCOMPRESSED_BYTES", 1000)
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("big.xml", b"0" * 100_000)  # 压缩后很小，解压后很大
    assert len(buffer.getvalue()) < 1000
    with pytest.raises(ParseError, match="过大"):
        parse_docx(buffer.getvalue(), DOC)


# ===========================================================================
# PDF
# ===========================================================================


def add_text(page, y: float, text: str, size: float) -> None:
    page.insert_text((72, y), text, fontname="china-s", fontsize=size)


def pdf_with_bookmarks() -> bytes:
    pdf = pymupdf.open()
    for title, body in [
        ("第一章 概述", "系统背景介绍，这里是第一页的正文内容。"),
        ("1.1 目标", "目标是提供知识库问答能力，这是第二页正文。"),
        ("第二章 安装", "安装步骤如下，这是第三页的正文内容。"),
    ]:
        page = pdf.new_page()
        add_text(page, 80, title, 18)
        add_text(page, 130, body, 11)
    pdf.set_toc([[1, "第一章 概述", 1], [2, "1.1 目标", 2], [1, "第二章 安装", 3]])
    return pdf.tobytes()


def pdf_with_font_headings() -> bytes:
    pdf = pymupdf.open()
    page = pdf.new_page()
    add_text(page, 80, "第一章 概述", 20)
    for k in range(8):
        add_text(page, 120 + k * 16, f"这是第 {k} 行正文内容，用于填充页面。", 11)
    add_text(page, 300, "第二章 安装", 20)
    for k in range(8):
        add_text(page, 340 + k * 16, f"这是安装部分第 {k} 行内容。", 11)
    return pdf.tobytes()


def pdf_plain(pages: int = 3) -> bytes:
    pdf = pymupdf.open()
    for i in range(pages):
        page = pdf.new_page()
        for k in range(5):
            add_text(page, 80 + k * 16, f"第 {i + 1} 页第 {k} 行，字号一致的普通文字内容。", 11)
    return pdf.tobytes()


def test_pdf_bookmarks_give_hierarchy_and_page_numbers() -> None:
    doc = parse_pdf(pdf_with_bookmarks(), DOC)
    assert doc.has_structure
    assert [(b.page_no, b.heading_path) for b in doc.blocks] == [
        (1, (DOC, "第一章 概述")),
        (2, (DOC, "第一章 概述", "1.1 目标")),
        (3, (DOC, "第二章 安装")),
    ]


def test_pdf_bookmark_title_is_not_repeated_in_body() -> None:
    doc = parse_pdf(pdf_with_bookmarks(), DOC)
    assert all(b.heading_path[-1] not in b.text.splitlines()[0] for b in doc.blocks)
    assert doc.blocks[0].text == "系统背景介绍，这里是第一页的正文内容。"


def test_pdf_without_bookmarks_infers_headings_from_font_size() -> None:
    doc = parse_pdf(pdf_with_font_headings(), DOC)
    assert doc.has_structure
    assert paths(doc) == [(DOC, "第一章 概述"), (DOC, "第二章 安装")]
    assert all(b.page_no == 1 for b in doc.blocks)
    assert "第二章" not in doc.blocks[0].text  # 标题行不混进上一章正文


def test_pdf_with_uniform_font_degrades_to_one_block_per_page() -> None:
    doc = parse_pdf(pdf_plain(3), DOC)
    assert doc.has_structure is False
    assert [(b.page_no, b.heading_path) for b in doc.blocks] == [
        (1, (DOC,)),
        (2, (DOC,)),
        (3, (DOC,)),
    ]


def pdf_section_spanning_pages() -> bytes:
    """第一章跨第 1、2 页，第二章跨第 3、4 页，用书签标出。"""
    pdf = pymupdf.open()
    for text in (
        "第一章的第一页内容，较长的一段文字。",
        "第一章的第二页内容，继续往下写。",
        "第二章的第一页内容，换了新章节。",
        "第二章的第二页内容，到这里结束。",
    ):
        add_text(pdf.new_page(), 80, text, 11)
    pdf.set_toc([[1, "第一章", 1], [1, "第二章", 3]])
    return pdf.tobytes()


def test_pdf_blocks_never_span_pages_so_citations_show_the_right_page() -> None:
    # 一个跨多页的章节如果合并成一个块、页码取起始页，之后切出的 chunk 会全部标成第一页：
    # 第 9 页的内容引用成第 7 页。块必须不跨页
    doc = parse_pdf(pdf_section_spanning_pages(), DOC)
    assert [(b.page_no, b.heading_path[-1]) for b in doc.blocks] == [
        (1, "第一章"),
        (2, "第一章"),
        (3, "第二章"),
        (4, "第二章"),
    ]
    assert "第二页" in doc.blocks[1].text  # 第 2 页的文字确实在页码 2 的块里


def test_pdf_font_inferred_sections_also_split_at_page_boundaries() -> None:
    pdf = pymupdf.open()
    pdf.new_page()
    pdf.new_page()
    # 页对象依赖所属的 pdf 对象，每次通过 pdf[i] 重新获取，不要同时持有多个 new_page() 的返回值
    add_text(pdf[0], 80, "第一章 概述", 20)
    for k in range(6):
        add_text(pdf[0], 120 + k * 16, f"这是第一页第 {k} 行正文内容，用于填充页面。", 11)
    for k in range(6):
        add_text(pdf[1], 80 + k * 16, f"这是第二页第 {k} 行正文内容，仍属于第一章。", 11)
    doc = parse_pdf(pdf.tobytes(), DOC)
    assert doc.has_structure
    assert [(b.page_no, b.heading_path[-1]) for b in doc.blocks] == [
        (1, "第一章 概述"),
        (2, "第一章 概述"),
    ]
    assert "第二页" not in doc.blocks[0].text and "第一页" not in doc.blocks[1].text


def test_pdf_page_numbers_are_always_recorded() -> None:
    for data in (pdf_with_bookmarks(), pdf_with_font_headings(), pdf_plain()):
        assert all(b.page_no is not None and b.page_no >= 1 for b in parse_pdf(data, DOC).blocks)


def test_pdf_with_too_many_large_lines_does_not_trust_font_inference() -> None:
    # 每行字号都不同且都偏大：说明差异来自排版而不是标题层级，应当降级，不能把几乎所有行都当标题
    pdf = pymupdf.open()
    page = pdf.new_page()
    for k in range(10):
        add_text(page, 60 + k * 22, f"第 {k} 行文字内容比较长一些的句子", 11 + k)
    doc = parse_pdf(pdf.tobytes(), DOC)
    assert doc.has_structure is False


@pytest.mark.parametrize(
    ("entry", "valid"),
    [
        ([1, "第一章", 1], True),
        ([2, "1.1 小节", 5], True),
        ([1, "指向不存在的页", 99], False),  # 页码越界
        ([1, "没有目标页", -1], False),  # -1 表示书签没有跳转目标
        ([1, "", 1], False),  # 空标题
        ([1, "   ", 1], False),
        ([0, "层级为 0", 1], False),
        ([1, "页码为 0", 0], False),
    ],
)
def test_pdf_bookmark_entries_are_validated(entry: list, valid: bool) -> None:
    # PyMuPDF 写入时就会拒绝坏书签，没法造出这样的 PDF，所以直接测试过滤逻辑；
    # 其他工具生成的 PDF 里这类坏书签是真实存在的
    from app.ingest.pdf_parser import _is_valid_toc_entry

    assert _is_valid_toc_entry(entry, page_count=5) is valid


def test_pdf_with_only_invalid_bookmarks_falls_back_to_other_strategies() -> None:
    # 书签全部无效 = 等于没有书签：不应据此建立结构，继续走字号推断/降级
    pdf = pymupdf.open()
    for i in range(2):
        add_text(pdf.new_page(), 80, f"第 {i + 1} 页的普通内容文字，字号一致。", 11)
    assert parse_pdf(pdf.tobytes(), DOC).has_structure is False


def test_pdf_scanned_or_image_only_is_rejected_with_clear_message() -> None:
    pdf = pymupdf.open()
    page = pdf.new_page()
    page.insert_image(
        pymupdf.Rect(50, 50, 200, 200),
        pixmap=pymupdf.Pixmap(pymupdf.csRGB, pymupdf.IRect(0, 0, 10, 10)),
    )
    with pytest.raises(ParseError, match="扫描件"):
        parse_pdf(pdf.tobytes(), DOC)


def test_pdf_blank_pages_are_rejected() -> None:
    pdf = pymupdf.open()
    pdf.new_page()
    with pytest.raises(ParseError, match="提取不到文字"):
        parse_pdf(pdf.tobytes(), DOC)


def test_pdf_encrypted_is_rejected() -> None:
    pdf = pymupdf.open()
    add_text(pdf.new_page(), 80, "这是一份加密文档的内容，需要密码才能打开。", 11)
    encrypted = pdf.tobytes(
        encryption=pymupdf.PDF_ENCRYPT_AES_256, user_pw="secret", owner_pw="owner"
    )
    with pytest.raises(ParseError, match="加密"):
        parse_pdf(encrypted, DOC)


@pytest.mark.parametrize("bad", [b"", b"%PDF-1.4 garbage", b"not a pdf"])
def test_pdf_corrupt_files_raise_parse_error(bad: bytes) -> None:
    with pytest.raises(ParseError):
        parse_pdf(bad, DOC)


def test_pdf_page_limit(monkeypatch: pytest.MonkeyPatch) -> None:
    import app.ingest.pdf_parser as module

    monkeypatch.setattr(module, "MAX_PAGES", 2)
    with pytest.raises(ParseError, match="页数过多"):
        parse_pdf(pdf_plain(3), DOC)
    assert MAX_PAGES == 2000  # 默认上限：100 页的验收场景远低于它


def test_pdf_errors_never_contain_document_text() -> None:
    secret = "客户机密内容绝不能出现在错误信息里"
    pdf = pymupdf.open()
    add_text(pdf.new_page(), 80, secret, 11)
    encrypted = pdf.tobytes(encryption=pymupdf.PDF_ENCRYPT_AES_256, user_pw="x", owner_pw="y")
    with pytest.raises(ParseError) as exc_info:
        parse_pdf(encrypted, DOC)
    assert secret not in str(exc_info.value)


# ===========================================================================
# 统一入口
# ===========================================================================

from app.ingest.parser import document_title, parse_document  # noqa: E402


def test_dispatches_by_file_type_not_by_file_name() -> None:
    # 文件名是 .pdf 但类型标成 md：以 file_type（Java 校验过的）为准
    doc = parse_document("# 标题\n\n正文".encode(), "md", "看起来像pdf.pdf")
    assert paths(doc) == [("看起来像pdf", "标题")]


@pytest.mark.parametrize("file_type", ["MD", "md", ".md", "Md"])
def test_file_type_is_normalized(file_type: str) -> None:
    assert parse_document(b"# A\n\nx", file_type, "a.md").has_structure


@pytest.mark.parametrize("file_type", ["exe", "txt", "doc", "", "pdf; rm -rf"])
def test_unsupported_file_types_are_rejected(file_type: str) -> None:
    with pytest.raises(ParseError, match="不支持的文件类型"):
        parse_document(b"x", file_type, "a.bin")


@pytest.mark.parametrize(
    ("file_name", "title"),
    [
        ("部署手册.pdf", "部署手册"),
        ("部署手册v2.1.docx", "部署手册v2.1"),  # 只去掉最后一个扩展名
        ("无扩展名", "无扩展名"),
        (".md", ".md"),  # 只有扩展名：保留原名，不产生空标题
        ("  带空格 .md ", "带空格"),
        ("", "未命名文档"),
        ("../../etc/passwd", "passwd"),  # 路径成分不进入标题
    ],
)
def test_document_title(file_name: str, title: str) -> None:
    assert document_title(file_name) == title
