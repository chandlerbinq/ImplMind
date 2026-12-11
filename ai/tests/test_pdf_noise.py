"""PDF 噪声清洗（docs/adr/0007-pdf-noise-cleaning.md）。

第一部分直接构造"带纵向位置的文字行"测试各条规则的边界；第二部分用真实生成的 PDF 走完整解析。
测试数据全部是合成的，不使用任何真实文档。
"""

import pymupdf
import pytest

from app.ingest import pdf_noise as noise
from app.ingest.models import PageLine
from app.ingest.parser import parse_document
from app.ingest.pdf_noise import clean_pages
from app.ingest.pdf_parser import parse_pdf

DOC = "手册"


def L(text: str, y: float = 0.5, size: float = 11.0) -> PageLine:  # noqa: N802
    """y 是行在页面上的相对纵坐标（0 顶部，1 底部）。"""
    return PageLine(text=text, size=size, y0=y, y1=min(1.0, y + 0.02))


def texts(page: list[PageLine]) -> list[str]:
    return [line.text for line in page]


def body(page_no: int, count: int = 5) -> list[PageLine]:
    """一页正文：每行内容各不相同，位于页面中部。"""
    return [
        L(f"第{page_no}页的第{k}行正文内容，各页互不相同。", 0.3 + k * 0.05) for k in range(count)
    ]


def pages_with(n: int, extra) -> list[list[PageLine]]:
    """n 页正文；extra(page_index) 返回要追加到该页的行。"""
    return [body(i) + list(extra(i)) for i in range(n)]


# ------------------------------------------------------------------ 页码


@pytest.mark.parametrize(
    "number",
    [
        "3",
        "12",
        "第3页",
        "第 3 页",
        "第3/66页",
        "第 3 / 66 页",
        "- 3 -",
        "— 3 —",
        "Page 3",
        "Page 3 of 66",
        "3 / 66",
    ],
)
def test_page_numbers_in_the_bottom_margin_are_removed(number: str) -> None:
    pages = pages_with(4, lambda i: [L(number, 0.93)])  # 裸数字要在足够多的页上重复才算页码
    result = clean_pages(pages)
    assert all(number not in texts(p) for p in result.pages)
    assert result.removed["页码"] == 4


def test_page_numbers_in_the_top_margin_are_removed_too() -> None:
    pages = pages_with(2, lambda i: [L("第3/66页", 0.04)])
    assert all("第3/66页" not in texts(p) for p in clean_pages(pages).pages)


@pytest.mark.parametrize(
    ("total", "with_number", "removed"),
    [
        (4, 4, True),
        (4, 3, False),  # 少于 4 页的重复不算
        (12, 4, True),
        (12, 3, False),
        (20, 6, True),  # 30% × 20 = 6
        (20, 5, False),
    ],
)
def test_a_bare_number_is_a_page_number_only_if_enough_pages_have_one(
    total: int, with_number: int, removed: bool
) -> None:
    """表格逐格输出的数字（端口号、序号）只在个别页上；页码几乎每页都有。"""
    pages = [body(i) + ([L("8080", 0.93)] if i < with_number else []) for i in range(total)]
    result = clean_pages(pages)
    assert (all("8080" not in texts(p) for p in result.pages)) is removed
    assert (result.removed["页码"] == with_number) is removed


def test_numbers_written_with_words_are_page_numbers_even_on_a_single_page() -> None:
    pages = [body(0) + [L("第 3 页", 0.95)], body(1), body(2), body(3)]
    result = clean_pages(pages)
    assert "第 3 页" not in texts(result.pages[0])
    assert result.removed["页码"] == 1


def test_the_pages_are_counted_not_the_lines() -> None:
    """上下边缘各有一个数字的页，只算一页：两页 × 两行 不等于四页。"""
    pages = pages_with(4, lambda i: [L("5", 0.04), L("9", 0.95)] if i < 2 else [])
    result = clean_pages(pages)
    assert result.removed["页码"] == 0


@pytest.mark.parametrize(("number", "removed"), [("1234", True), ("12345", False)])
def test_a_page_number_has_at_most_four_digits(number: str, removed: bool) -> None:
    pages = pages_with(6, lambda i: [L(number, 0.95)])
    assert (all(number not in texts(p) for p in clean_pages(pages).pages)) is removed


def test_a_page_number_written_with_words_in_the_middle_of_the_page_is_content() -> None:
    pages = pages_with(4, lambda i: [L("第 3 页", 0.5)])
    assert all("第 3 页" in texts(p) for p in clean_pages(pages).pages)


def test_two_bare_numbers_in_one_margin_are_table_cells_not_a_page_number() -> None:
    """页面下边缘有一行端口号表格（8080、3306）：同一区域里不止一行裸数字，不是页码。"""
    cells = [L("8080", 0.90), L("3306", 0.93)]
    pages = pages_with(6, lambda i: cells)
    result = clean_pages(pages)
    assert all({"8080", "3306"} <= set(texts(p)) for p in result.pages)
    assert result.removed["页码"] == 0


def test_the_top_and_bottom_margins_are_judged_separately() -> None:
    pages = pages_with(4, lambda i: [L("5", 0.04), L("9", 0.95)])
    result = clean_pages(pages)
    assert all("5" not in texts(p) and "9" not in texts(p) for p in result.pages)
    assert result.removed["页码"] == 8


def test_a_table_cell_that_shares_the_margin_with_the_page_number_stays_on_that_page() -> None:
    """页码前面还有一个数字单元格时，这一页宁可留着页码，也不删表格里的数字。"""
    pages = pages_with(
        5, lambda i: [L("3306", 0.90), L(str(i + 1), 0.95)] if i == 2 else [L(str(i + 1), 0.95)]
    )
    result = clean_pages(pages)
    assert "3306" in texts(result.pages[2]) and "3" in texts(result.pages[2])
    assert all(str(i + 1) not in texts(result.pages[i]) for i in (0, 1, 3, 4))


def test_a_bare_number_in_the_middle_of_the_page_is_content() -> None:
    """PDF 把表格逐格输出：表格的序号列会是孤立的数字行，不能当页码删掉。"""
    pages = pages_with(2, lambda i: [L("4", 0.5)])
    result = clean_pages(pages)
    assert all("4" in texts(p) for p in result.pages)
    assert result.removed["页码"] == 0


def test_text_that_merely_contains_a_number_is_not_a_page_number() -> None:
    pages = pages_with(2, lambda i: [L("共 3 页内容请参见附录", 0.93)])
    assert all("共 3 页内容请参见附录" in texts(p) for p in clean_pages(pages).pages)


# ------------------------------------------------------------------ 重复的页眉页脚


def test_a_header_repeated_on_enough_pages_is_removed_everywhere() -> None:
    pages = pages_with(10, lambda i: [L("版权所有© 某公司", 0.05)] if i >= 1 else [])
    result = clean_pages(pages)
    assert all("版权所有© 某公司" not in texts(p) for p in result.pages)
    assert result.removed["页眉页脚"] == 9
    assert all(len(p) == 5 for p in result.pages)  # 正文一行没少


def test_a_footer_is_removed_the_same_way() -> None:
    pages = pages_with(10, lambda i: [L("内部资料 请勿外传", 0.95)])
    assert all("内部资料 请勿外传" not in texts(p) for p in clean_pages(pages).pages)


def test_numbers_inside_the_header_are_ignored_when_comparing() -> None:
    pages = pages_with(10, lambda i: [L(f"安装手册 第{i + 1}章", 0.05)])
    assert all(not any("安装手册" in t for t in texts(p)) for p in clean_pages(pages).pages)


@pytest.mark.parametrize(
    ("total_pages", "repeated_on", "removed"),
    [
        (10, 4, True),  # 门槛 = max(4, 30% × 10 = 3) = 4
        (10, 3, False),
        (20, 6, True),  # 门槛 = max(4, 30% × 20 = 6) = 6
        (20, 5, False),
        (100, 30, True),
        (100, 29, False),
    ],
)
def test_repetition_threshold(total_pages: int, repeated_on: int, removed: bool) -> None:
    pages = pages_with(total_pages, lambda i: [L("重复的一行", 0.05)] if i < repeated_on else [])
    result = clean_pages(pages)
    still_there = sum("重复的一行" in texts(p) for p in result.pages)
    assert (still_there == 0) is removed


def test_documents_shorter_than_four_pages_keep_repeated_lines() -> None:
    pages = pages_with(3, lambda i: [L("三页文档里的重复行", 0.05)])
    assert all("三页文档里的重复行" in texts(p) for p in clean_pages(pages).pages)


def test_a_repeated_line_in_the_middle_of_pages_is_content() -> None:
    pages = pages_with(10, lambda i: [L("每页中部都有的一行", 0.5)])
    assert all("每页中部都有的一行" in texts(p) for p in clean_pages(pages).pages)


def test_very_short_repeated_lines_are_kept() -> None:
    pages = pages_with(10, lambda i: [L("}", 0.93)])
    assert all("}" in texts(p) for p in clean_pages(pages).pages)


# ------------------------------------------------------------------ 目录页


def toc_page(entries: int) -> list[PageLine]:
    lines = [L("目录", 0.1, 16)]
    for k in range(entries):
        lines.append(
            L(
                f"{k + 1}.{k} 章节标题{k} ...........................................  {k + 3}",
                0.15 + k * 0.03,
            )
        )
    return lines


def padded(special: list[PageLine], at: int = 1, total: int = 8) -> list[list[PageLine]]:
    """把一页特殊内容放进一份正常的文档：正文页足够多，清洗的保险（删掉一半以上就放弃）不会触发。"""
    pages = [body(i) for i in range(total)]
    pages[at] = special
    return pages


def test_a_toc_page_is_dropped_entirely() -> None:
    result = clean_pages(padded(toc_page(10)))
    assert result.pages[1] == []
    assert result.removed["目录页"] == 11
    assert texts(result.pages[2]) == texts(body(2))


@pytest.mark.parametrize("leader", ["." * 8, "…" * 4, "·" * 8])
def test_leader_styles(leader: str) -> None:
    page = [L("目录", 0.1)] + [L(f"第 {k} 节 {leader} {k}", 0.2 + k * 0.03) for k in range(8)]
    assert clean_pages(padded(page)).pages[1] == []


@pytest.mark.parametrize(
    "line",
    [
        "填写项目：……………",  # 表单的填写栏
        "Starting service ........ OK",  # 日志样例
        "姓名 .......... ______",
        "说明 ........ 第三章",
        "页码 ........ 12345",  # 不是页码（5 位）
    ],
)
def test_dotted_lines_without_a_page_number_are_not_a_table_of_contents(line: str) -> None:
    page = [L(line, 0.1 + k * 0.05) for k in range(8)]
    result = clean_pages(padded(page))
    assert result.pages[1] == page
    assert result.removed["目录页"] == 0


@pytest.mark.parametrize(("count", "is_toc"), [(4, False), (5, True)])
def test_a_middle_dot_leader_needs_five_dots(count: int, is_toc: bool) -> None:
    page = [L(f"第 {k} 节 {'·' * count} {k + 1}", 0.1 + k * 0.05) for k in range(8)]
    assert (clean_pages(padded(page)).pages[1] == []) is is_toc


def test_a_single_ellipsis_character_is_not_a_leader() -> None:
    page = [L(f"第 {k} 节 … {k + 1}", 0.1 + k * 0.05) for k in range(8)]
    assert clean_pages(padded(page)).pages[1] == page


def test_a_toc_line_may_end_with_trailing_spaces_and_a_short_ellipsis() -> None:
    page = [L(f"第 {k} 节 …… {k + 1}  ", 0.1 + k * 0.05) for k in range(6)]
    assert clean_pages(padded(page)).pages[1] == []


def test_a_page_with_a_few_leader_lines_among_content_is_kept() -> None:
    page = body(1, count=30)[:30] + [L("参见 ........ 3", 0.9)] * 2
    assert clean_pages(padded(page)).pages[1] != []


def test_short_toc_continuation_is_dropped_by_ratio() -> None:
    page = [
        L("5.1 小节 ............ 40", 0.2),
        L("5.2 小节 ............ 42", 0.25),
        L("5.3 小节 ............ 44", 0.3),
        L("其他", 0.4),
    ]
    assert clean_pages(padded(page)).pages[1] == []


# ------------------------------------------------------------------ 封面


def test_a_short_first_page_with_a_version_is_a_cover() -> None:
    cover = [
        L("某某系统", 0.3, 28),
        L("安装手册", 0.4, 24),
        L("Ver 3.7.1", 0.5),
        L("2026 年8 月", 0.6),
    ]
    result = clean_pages([cover, body(1), body(2)])
    assert result.pages[0] == []
    assert result.removed["封面"] == 4


@pytest.mark.parametrize(
    "keyword_line", ["版本：v2.0", "Version 2023", "Release 2.0", "用户指南", "2026 年8 月"]
)
def test_cover_keywords(keyword_line: str) -> None:
    cover = [L("某某系统", 0.3, 28), L(keyword_line, 0.5)]
    assert clean_pages([cover, body(1), body(2)]).pages[0] == []


def test_a_short_first_page_without_cover_keywords_is_kept() -> None:
    page = [L("环境说明", 0.2), L("服务器需要 8 核 16G 内存", 0.3)]
    assert clean_pages([page, body(1), body(2)]).pages[0] != []


def test_a_long_first_page_is_content_even_with_keywords() -> None:
    page = [L("版本说明：" + "内容" * 90, 0.2)]
    assert clean_pages([page, body(1), body(2)]).pages[0] != []


def test_a_first_page_with_too_many_lines_is_content() -> None:
    page = [L(f"版本 {k}", 0.1 + k * 0.01) for k in range(15)]
    assert clean_pages([page, body(1), body(2)]).pages[0] != []


def test_only_the_first_page_can_be_a_cover() -> None:
    cover_like = [L("某某系统", 0.3), L("版本：v2.0", 0.5)]
    result = clean_pages([body(0), cover_like, body(2)])
    assert result.pages[1] != []


def test_two_page_documents_have_no_cover_removal() -> None:
    cover_like = [L("某某系统", 0.3), L("版本：v2.0", 0.5)]
    assert clean_pages([cover_like, body(1)]).pages[0] != []


# ------------------------------------------------------------------ 声明与联系方式


def legal_block() -> list[PageLine]:
    return [
        L("声明", 0.05),
        L("版权所有©", 0.08),
        L("某公司。保留所有权利。", 0.10),
        L("某公司地址：某路 1 号", 0.12),
        L("电话：021-12345678 | 电子邮件：a@b.com", 0.14),
        L("网址：www.example.com", 0.16),
        L("某公司的徽标都是某公司的注册商", 0.18),
        L("标。所有其他商标均为其各自所有者的财产。", 0.20),
    ]


STRONG = [
    "版权所有",
    "版权信息",
    "保留所有权利",
    "商标",
    "受版权法",
    "©",
    "Copyright",
    "All rights reserved",
    "内部资料",
    "禁止外传",
]
WEAK = ["声明", "电话：", "电子邮件", "E-mail", "网址：", "传真", "邮编"]


def weak_lines(n: int = 2, start: float = 0.1) -> list[PageLine]:
    return [L(f"{WEAK[k % len(WEAK)]}第{k}行", start + k * 0.02) for k in range(n)]


@pytest.mark.parametrize("keyword", STRONG)
def test_each_strong_keyword_is_enough_to_make_a_cluster_a_legal_block(keyword: str) -> None:
    page = weak_lines(2) + [L(f"{keyword}相关的文字。", 0.16)] + [L("正文内容很多很多很多。", 0.5)]
    result = clean_pages([body(0), page, body(2), body(3)])
    assert texts(result.pages[1]) == ["正文内容很多很多很多。"]


@pytest.mark.parametrize("keyword", WEAK)
def test_a_cluster_of_only_weak_keywords_is_body_text(keyword: str) -> None:
    """技术文档的正文里常有"E-mail 服务器地址""在配置文件中声明数据源"。"""
    page = [L(f"{keyword}配置项{k}的说明", 0.1 + k * 0.03) for k in range(4)]
    result = clean_pages([body(0), page, body(2), body(3)])
    assert result.pages[1] == page
    assert result.removed["声明"] == 0


def test_weak_keywords_match_regardless_of_case() -> None:
    page = [
        L("e-mail 联系方式见下", 0.10),
        L("EMAIL 联系方式见下", 0.12),
        L("版权所有。", 0.14),
        L("正文内容很多很多很多。", 0.5),
    ]
    result = clean_pages([body(0), page, body(2), body(3)])
    assert texts(result.pages[1]) == ["正文内容很多很多很多。"]


def test_a_short_document_does_not_lose_its_mail_configuration_section() -> None:
    page = [
        L("E-mail 服务器地址：mail.example.com", 0.2),
        L("E-mail 服务器端口：25", 0.25),
        L("E-mail 发件账号：noreply", 0.3),
        L("发件账号需要在服务器上先创建。", 0.35),
    ]
    result = clean_pages([body(0), page, body(2), body(3)])
    assert result.pages[1] == page


def test_a_legal_block_is_removed_but_the_content_after_it_stays() -> None:
    page = legal_block() + [L("管理平台", 0.3, 18), L("适用系统：CentOS 8.5", 0.35)]
    result = clean_pages([body(0), page, body(2), body(3)])
    assert texts(result.pages[1]) == ["管理平台", "适用系统：CentOS 8.5"]
    assert result.removed["声明"] == 8


def test_the_last_pages_are_checked_too() -> None:
    back_cover = [L("正文最后一段内容", 0.2)] + legal_block()
    result = clean_pages([body(0), body(1), body(2), body(3), body(4), body(5), back_cover])
    assert texts(result.pages[6]) == ["正文最后一段内容"]


def test_a_stray_keyword_line_far_from_the_legal_block_does_not_swallow_the_content_between() -> (
    None
):
    """页首有一条夹杂版权字样的行（比如页眉和小标题粘在一起），页尾才是真正的声明块：
    只能删页尾那一块，中间的正文必须保留。"""
    content = [
        L(f"这是第 {k} 行真实的正文内容，介绍安装步骤的细节。", 0.2 + k * 0.01) for k in range(15)
    ]
    page = [L("B.4 某脚本说明 版权所有©", 0.05)] + content + legal_block()
    result = clean_pages(padded(page))
    assert texts(result.pages[1]) == ["B.4 某脚本说明 版权所有©", *texts(content)]


def test_two_separate_legal_blocks_on_one_page_are_both_removed() -> None:
    content = [L(f"中间的正文第 {k} 行内容说明。", 0.4) for k in range(10)]
    page = legal_block() + content + legal_block()
    assert texts(clean_pages(padded(page)).pages[1]) == texts(content)


def test_the_third_page_is_in_range_but_the_fourth_is_not() -> None:
    pages = [
        body(0),
        body(1),
        legal_block() + [L("正文", 0.5)],
        legal_block() + [L("正文", 0.5)],
        body(4),
        body(5),
        body(6),
        body(7),
    ]
    result = clean_pages(pages)
    assert texts(result.pages[2]) == ["正文"]
    assert len(result.pages[3]) == 9  # 第 4 页（索引 3）不在检查范围内


def test_two_matching_lines_are_not_enough() -> None:
    page = [L("本产品声明如下", 0.2), L("版权所有", 0.25), L("安装步骤", 0.3)]
    assert clean_pages([body(0), page, body(2), body(3)]).pages[1] == page


def test_a_wrapped_sentence_is_removed_to_its_end() -> None:
    page = [
        L("声明", 0.05),
        L("版权所有© 某公司", 0.08),
        L("网址：www.example.com", 0.1),
        L("某产品受版权法和国际条约保护。未经授权擅自复制或分发本程序或软件、", 0.12),
        L(
            "手册、教程或支持材料的任何部分，可能会受到严厉的民事和刑事处罚，并将在法律允许的范围内受",
            0.14,
        ),
        L("到起诉。", 0.16),
        L("正文第一行", 0.3),
    ]
    assert texts(clean_pages([body(0), page, body(2), body(3)]).pages[1]) == ["正文第一行"]


def test_a_short_contact_line_does_not_swallow_the_content_after_it() -> None:
    page = [
        L("声明", 0.05),
        L("版权所有© 某公司", 0.08),
        L("电话：021-12345678", 0.1),
        L("网址：www.example.com", 0.12),
        L("安装前请先阅读以下说明，再执行后续步骤", 0.3),
        L("第二行正文", 0.35),
    ]
    assert texts(clean_pages([body(0), page, body(2), body(3)]).pages[1]) == [
        "安装前请先阅读以下说明，再执行后续步骤",
        "第二行正文",
    ]


def test_ordinary_use_of_the_word_address_is_not_contact_information() -> None:
    page = [
        L("访问地址：浏览器输入管理端 IP", 0.2),
        L("网络地址转换配置", 0.25),
        L("邮件服务器配置说明", 0.3),
    ]
    assert clean_pages([body(0), page, body(2), body(3)]).pages[1] == page


# ------------------------------------------------------------------ 图片文件名与符号行


@pytest.mark.parametrize(
    "name", ["linux_image_008.png", "win_image_025.PNG", "mgt_image_1.JPG", "图-3.jpeg", "a.gif"]
)
def test_image_file_name_lines_are_removed(name: str) -> None:
    pages = pages_with(2, lambda i: [L(name, 0.6)])
    result = clean_pages(pages)
    assert all(name not in texts(p) for p in result.pages)
    assert result.removed["图片文件名"] == 2


@pytest.mark.parametrize(
    "line", ["参见 install.png 中的截图", "README.md", "config.png.bak", "run.sh"]
)
def test_other_lines_that_mention_files_are_kept(line: str) -> None:
    pages = pages_with(2, lambda i: [L(line, 0.6)])
    assert all(line in texts(p) for p in clean_pages(pages).pages)


@pytest.mark.parametrize("line", ["---", "-----", "——", "•", "= = =", "=====", "· ·", "■", "○ ○"])
def test_decorative_lines_are_removed(line: str) -> None:
    pages = pages_with(2, lambda i: [L(line, 0.6)])
    result = clean_pages(pages)
    assert all(line not in texts(p) for p in result.pages)
    assert result.removed["符号行"] == 2


@pytest.mark.parametrize(
    "line", ["{", "}", "--verbose", "|grep ssh", "-", "*", "|", "||", "=", "—", "a = b"]
)
def test_symbols_that_can_be_content_are_kept(line: str) -> None:
    """PDF 会把表格逐格输出、把 `key = value` 拆成三行：单独的 | = — 可能是正文的一部分。"""
    pages = pages_with(2, lambda i: [L(line, 0.6)])
    assert all(line in texts(p) for p in clean_pages(pages).pages)


# ------------------------------------------------------------------ 控制字符


@pytest.mark.parametrize(
    ("raw", "cleaned"),
    [
        ("\x00 建议：请将 codec 设置为 h264", "建议：请将 codec 设置为 h264"),
        ("\x18 无共享功能", "无共享功能"),
        ("执行成功输出\x14vapppasswd执行成功", "执行成功输出vapppasswd执行成功"),
        ("\x00 \xa0重要限制：当 codec=jpeg 时", "重要限制：当 codec=jpeg 时"),
        ("a\u200bb", "a\u200bb"),  # 零宽空格不是控制字符，不处理
        ("普通的一行", "普通的一行"),
    ],
)
def test_control_characters_are_stripped_from_lines(raw: str, cleaned: str) -> None:
    pages = pages_with(2, lambda i: [L(raw, 0.6)])
    result = clean_pages(pages)
    assert all(cleaned in texts(p) for p in result.pages)
    assert result.removed["控制字符"] == (0 if raw == cleaned else 2)


def test_a_line_that_is_only_control_characters_disappears() -> None:
    pages = pages_with(2, lambda i: [L("\x00\x18 ", 0.6)])
    result = clean_pages(pages)
    assert all(len(p) == 5 for p in result.pages)


def test_tabs_and_newlines_are_not_touched() -> None:
    pages = pages_with(2, lambda i: [L("键\t值", 0.6)])
    assert all("键\t值" in texts(p) for p in clean_pages(pages).pages)


# ------------------------------------------------------------------ 保险与边界


def test_cleaning_is_abandoned_when_it_would_remove_most_of_the_text() -> None:
    """规则误判时的保险：比如整份文档都是"重复行"。"""
    pages = [[L("重复的一行内容很长很长很长很长很长很长", 0.05), L("短", 0.5)] for _ in range(10)]
    result = clean_pages(pages)
    assert result.aborted
    assert result.pages == pages
    assert sum(result.removed.values()) == 0


def test_removing_exactly_half_is_allowed() -> None:
    header = "页眉" * 5  # 10 字 × 10 页 = 100 字
    pages = [[L(header, 0.05), L("正" * 10, 0.5)] for _ in range(10)]
    result = clean_pages(pages)
    assert not result.aborted
    assert all(texts(p) == ["正" * 10] for p in result.pages)


def test_nothing_to_clean_returns_the_same_pages() -> None:
    pages = [body(i) for i in range(5)]
    result = clean_pages(pages)
    assert result.pages == pages
    assert not result.aborted
    assert sum(result.removed.values()) == 0


def test_empty_input() -> None:
    assert clean_pages([]).pages == []
    assert clean_pages([[], []]).pages == [[], []]


def test_the_input_is_not_modified() -> None:
    pages = pages_with(10, lambda i: [L("重复的页眉", 0.05)])
    snapshot = [list(p) for p in pages]
    clean_pages(pages)
    assert pages == snapshot


# ------------------------------------------------------------------ 边界值（阈值两侧各一个用例）


def at(text: str, *, y0: float, y1: float | None = None) -> PageLine:
    return PageLine(text=text, size=11.0, y0=y0, y1=y0 + 0.02 if y1 is None else y1)


def test_page_number_zone_boundaries_are_inclusive() -> None:
    bottom = pages_with(4, lambda i: [at("7", y0=1 - noise.PAGE_NUMBER_ZONE)])
    just_inside_content = pages_with(4, lambda i: [at("7", y0=1 - noise.PAGE_NUMBER_ZONE - 0.01)])
    top = pages_with(4, lambda i: [at("7", y0=0.0, y1=noise.PAGE_NUMBER_ZONE)])
    top_outside = pages_with(4, lambda i: [at("7", y0=0.0, y1=noise.PAGE_NUMBER_ZONE + 0.01)])
    assert all("7" not in texts(p) for p in clean_pages(bottom).pages)
    assert all("7" in texts(p) for p in clean_pages(just_inside_content).pages)
    assert all("7" not in texts(p) for p in clean_pages(top).pages)
    assert all("7" in texts(p) for p in clean_pages(top_outside).pages)


def test_a_number_followed_by_words_at_the_bottom_is_not_a_page_number() -> None:
    # 每页的文字不同（否则会被当作重复的页脚），都以数字开头
    batch = "甲乙丙丁戊己"
    pages = pages_with(6, lambda i: [L(f"{i + 3} 个节点已就绪，第{batch[i]}批", 0.93)])
    result = clean_pages(pages)
    assert all(
        f"{i + 3} 个节点已就绪，第{batch[i]}批" in texts(p) for i, p in enumerate(result.pages)
    )


def test_margin_zone_boundaries_are_inclusive() -> None:
    def header(y0: float, y1: float) -> list[list[PageLine]]:
        return pages_with(10, lambda i: [at("重复的页眉行", y0=y0, y1=y1)])

    inside_bottom = clean_pages(header(1 - noise.MARGIN_ZONE, 1.0)).pages
    outside_bottom = clean_pages(header(1 - noise.MARGIN_ZONE - 0.01, 1.0)).pages
    inside_top = clean_pages(header(0.0, noise.MARGIN_ZONE)).pages
    outside_top = clean_pages(header(0.0, noise.MARGIN_ZONE + 0.01)).pages
    assert all("重复的页眉行" not in texts(p) for p in inside_bottom)
    assert all("重复的页眉行" in texts(p) for p in outside_bottom)
    assert all("重复的页眉行" not in texts(p) for p in inside_top)
    assert all("重复的页眉行" in texts(p) for p in outside_top)


@pytest.mark.parametrize(
    ("total_pages", "repeated_on", "removed"),
    [(15, 4, False), (15, 5, True), (7, 4, True), (7, 3, False)],  # 15 页：30% = 4.5，向上取整为 5
)
def test_repetition_threshold_rounds_up(total_pages: int, repeated_on: int, removed: bool) -> None:
    pages = pages_with(total_pages, lambda i: [L("重复的一行", 0.05)] if i < repeated_on else [])
    still_there = sum("重复的一行" in texts(p) for p in clean_pages(pages).pages)
    assert (still_there == 0) is removed


def test_a_two_character_repeated_header_is_removed_but_one_character_is_not() -> None:
    two = pages_with(10, lambda i: [L("页眉", 0.05)])
    one = pages_with(10, lambda i: [L("页", 0.05)])
    assert all("页眉" not in texts(p) for p in clean_pages(two).pages)
    assert all("页" in texts(p) for p in clean_pages(one).pages)


def leader_lines(n: int, dots: int = 8) -> list[PageLine]:
    return [L(f"{k + 1} 章节{k} {'.' * dots} {k + 3}", 0.2 + k * 0.01) for k in range(n)]


def filler(n: int) -> list[PageLine]:
    return [L(f"这是第 {k} 行与目录无关的说明文字内容。", 0.5 + k * 0.001) for k in range(n)]


@pytest.mark.parametrize(
    ("leaders", "others", "dropped"),
    [
        (6, 34, True),  # 不看比例：6 行带点线就是目录（6/40 = 15%）
        (5, 35, False),  # 5/40 = 12.5%，不够 6 行，比例也不到
        (3, 7, True),  # 3/10 = 30%：恰好到比例线
        (3, 8, False),  # 3/11 = 27%
        (5, 12, False),  # 5/17 = 29.4%：略低于比例线
        (2, 2, False),  # 比例 50%，但只有 2 行带点线
        (4, 9, True),  # 4/13 = 30.8%
    ],
)
def test_toc_thresholds(leaders: int, others: int, dropped: bool) -> None:
    page = leader_lines(leaders) + filler(others)
    assert (clean_pages(padded(page, total=16)).pages[1] == []) is dropped


@pytest.mark.parametrize(("dots", "counts"), [(5, True), (6, True), (4, False)])
def test_leader_needs_at_least_five_dots(dots: int, counts: bool) -> None:
    assert (clean_pages(padded(leader_lines(8, dots))).pages[1] == []) is counts


def test_toc_takes_precedence_over_cover_for_the_first_page() -> None:
    page = [L(f"版本 {k} ......... {k}", 0.2 + k * 0.05) for k in range(6)]
    result = clean_pages([page, *[body(i) for i in range(1, 8)]])
    assert result.pages[0] == []
    assert result.removed["目录页"] == 6
    assert result.removed["封面"] == 0


def cover_of(chars: int, lines: int = 2) -> list[PageLine]:
    """恰好 chars 个字、lines 行的首页：第一行是"版本"，其余的字平均分配。"""
    rest = chars - 2
    per = rest // (lines - 1)
    texts_ = ["版本"] + ["字" * per] * (lines - 1)
    texts_[-1] += "字" * (rest - per * (lines - 1))
    return [L(t, 0.2 + k * 0.03) for k, t in enumerate(texts_)]


@pytest.mark.parametrize(("chars", "is_cover"), [(160, True), (161, False)])
def test_cover_character_limit(chars: int, is_cover: bool) -> None:
    page = cover_of(chars)
    assert sum(len(line.text) for line in page) == chars
    assert (clean_pages([page, body(1), body(2)]).pages[0] == []) is is_cover


@pytest.mark.parametrize(("lines", "is_cover"), [(14, True), (15, False)])
def test_cover_line_limit(lines: int, is_cover: bool) -> None:
    page = [L("版本 1.0", 0.1)] + [L("字", 0.12 + k * 0.01) for k in range(lines - 1)]
    assert len(page) == lines
    assert (clean_pages([page, body(1), body(2)]).pages[0] == []) is is_cover


def legal_lines(n: int) -> list[PageLine]:
    keywords = ["声明", "版权所有", "保留所有权利", "商标", "电话：1", "网址：x"]
    return [L(keywords[k % len(keywords)], 0.3 + k * 0.001) for k in range(n)]


def real(n: int, tag: str = "正文") -> list[PageLine]:
    return [L(f"{tag}第{k}行，是需要保留的真实内容。", 0.6 + k * 0.001) for k in range(n)]


def test_exactly_three_keyword_lines_make_a_legal_block() -> None:
    assert texts(clean_pages(padded(legal_lines(3) + real(2))).pages[1]) == texts(real(2))


def test_the_second_to_last_page_is_checked_but_the_third_to_last_is_not() -> None:
    pages = [body(i) for i in range(8)]
    pages[6] = legal_lines(4) + real(1)  # 倒数第 2 页
    pages[5] = legal_lines(4) + real(1)  # 倒数第 3 页
    result = clean_pages(pages)
    assert texts(result.pages[6]) == texts(real(1))
    assert len(result.pages[5]) == 5


def test_the_last_page_is_checked() -> None:
    pages = [body(i) for i in range(8)]
    pages[7] = legal_lines(4) + real(1)
    assert texts(clean_pages(pages).pages[7]) == texts(real(1))


def test_keyword_lines_three_lines_apart_are_one_block_four_lines_apart_are_two() -> None:
    three = legal_lines(2) + real(3, "间隔") + legal_lines(1)
    cleaned = clean_pages(padded(three + real(1, "后文"))).pages[1]
    assert texts(cleaned) == texts(real(1, "后文"))  # 合成一块，间隔的 3 行一起删掉

    four = legal_lines(3) + real(4, "间隔") + legal_lines(3)
    cleaned = clean_pages(padded(four + real(1, "后文"))).pages[1]
    assert texts(cleaned) == texts(real(4, "间隔")) + texts(real(1, "后文"))  # 两块，中间保留


def wrapped_tail(chars: int) -> PageLine:
    return L("版权所有" + "字" * (chars - 4), 0.5)  # 没有句末标点的长行


@pytest.mark.parametrize(("chars", "extends"), [(24, True), (23, False)])
def test_a_wrapped_last_line_needs_at_least_24_characters(chars: int, extends: bool) -> None:
    page = legal_lines(2) + [wrapped_tail(chars), L("接着的半句话。", 0.55), L("正文保留", 0.6)]
    remaining = texts(clean_pages(padded(page)).pages[1])
    assert remaining == (["正文保留"] if extends else ["接着的半句话。", "正文保留"])


def test_a_long_last_line_that_ends_a_sentence_is_not_extended() -> None:
    finished = L("版权所有" + "字" * 30 + "。", 0.5)
    page = legal_lines(2) + [finished, L("正文保留", 0.6)]
    assert texts(clean_pages(padded(page)).pages[1]) == ["正文保留"]


def test_extension_is_capped_at_four_lines() -> None:
    long_unfinished = [L("续" * 30 + str(k), 0.5 + k * 0.01) for k in range(6)]
    page = legal_lines(2) + [wrapped_tail(30)] + long_unfinished + [L("正文保留", 0.9)]
    remaining = texts(clean_pages(padded(page)).pages[1])
    assert remaining == texts(long_unfinished[4:]) + ["正文保留"]  # 补了 4 行，其余留下


@pytest.mark.parametrize("line", ["--", "-", "==", "__", "—"])
def test_short_dividers_are_content(line: str) -> None:
    pages = pages_with(2, lambda i: [L(line, 0.6)])
    assert all(line in texts(p) for p in clean_pages(pages).pages)


@pytest.mark.parametrize("line", ["•关闭Selinux", "• 安装数据库", "■ 注意事项"])
def test_a_bullet_followed_by_text_is_content(line: str) -> None:
    pages = pages_with(2, lambda i: [L(line, 0.6)])
    assert all(line in texts(p) for p in clean_pages(pages).pages)


@pytest.mark.parametrize(
    ("raw", "cleaned"),
    [("重要\xa0限制", "重要 限制"), ("\x85abc", "abc"), ("\x7fabc", "abc"), ("\x9fabc", "abc")],
)
def test_more_control_character_cases(raw: str, cleaned: str) -> None:
    pages = pages_with(2, lambda i: [L(raw, 0.6)])
    assert all(cleaned in texts(p) for p in clean_pages(pages).pages)


def test_the_guard_aborts_when_less_than_half_would_remain() -> None:
    pages = [[L("页" * 51, 0.05), L("正" * 49, 0.5)] for _ in range(10)]
    assert clean_pages(pages).aborted


# ------------------------------------------------------------------ 完整解析（真实生成的 PDF）


def noisy_pdf(n_pages: int = 10) -> bytes:
    pdf = pymupdf.open()
    cover = pdf.new_page()
    cover.insert_text((72, 300), "某某系统安装手册", fontname="china-s", fontsize=24)
    cover.insert_text((72, 360), "Ver 1.0  2026 年8 月", fontname="china-s", fontsize=12)
    for i in range(1, n_pages):
        page = pdf.new_page()
        page.insert_text((72, 40), "版权所有© 某公司", fontname="china-s", fontsize=9)
        for k in range(4):
            page.insert_text(
                (72, 150 + k * 40),
                f"第{i}页第{k}行：这是正文内容。",
                fontname="china-s",
                fontsize=11,
            )
        page.insert_text((72, 400), "step_image_001.png", fontname="china-s", fontsize=11)
        page.insert_text((290, 810), f"第{i + 1}/{n_pages}页", fontname="china-s", fontsize=9)
    return pdf.tobytes()


def all_text(doc) -> str:
    """正文加标题路径：封面标题在没有清洗时会成为标题，不在正文里。"""
    return "\n".join(b.text + "\n" + " > ".join(b.heading_path) for b in doc.blocks)


def test_parsing_removes_noise_by_default() -> None:
    doc = parse_pdf(noisy_pdf(), DOC)
    text = all_text(doc)
    for noisy_text in ("版权所有", "step_image_001", "某某系统安装手册", "Ver 1.0"):
        assert noisy_text not in text
    assert "第3页第2行：这是正文内容。" in text
    assert not any(f"第{i}/10页" in text for i in range(1, 11))


def test_the_switch_keeps_everything() -> None:
    text = all_text(parse_pdf(noisy_pdf(), DOC, clean_noise=False))
    for kept in ("版权所有", "step_image_001", "某某系统安装手册", "Ver 1.0", "/10页"):
        assert kept in text


def test_page_numbers_still_point_at_the_original_pages() -> None:
    doc = parse_pdf(noisy_pdf(), DOC)
    assert min(b.page_no for b in doc.blocks) == 2  # 第 1 页是封面，已删除
    assert max(b.page_no for b in doc.blocks) == 10
    block = next(b for b in doc.blocks if "第7页第0行" in b.text)
    assert block.page_no == 8  # 正文里的"第7页"是循环变量，对应 PDF 的第 8 页（第 1 页是封面）


def test_the_switch_is_passed_through_the_generic_entry_point() -> None:
    data = noisy_pdf()
    assert "版权所有" not in all_text(parse_document(data, "pdf", "手册.pdf"))
    assert "版权所有" in all_text(parse_document(data, "pdf", "手册.pdf", clean_noise=False))


def test_scanned_file_detection_still_looks_at_the_raw_text() -> None:
    """只有页眉页脚的 PDF 不是扫描件：它有文字，清洗后保险机制会把原文留下。"""
    pdf = pymupdf.open()
    for _ in range(8):
        page = pdf.new_page()
        page.insert_text((72, 40), "某公司内部资料版权所有", fontname="china-s", fontsize=9)
    doc = parse_pdf(pdf.tobytes(), DOC)
    assert "某公司内部资料版权所有" in all_text(doc)


def test_toc_page_is_removed_and_does_not_become_a_heading() -> None:
    pdf = pymupdf.open()
    page = pdf.new_page()
    page.insert_text((72, 80), "目录", fontname="china-s", fontsize=22)
    for k in range(10):
        page.insert_text(
            (72, 130 + k * 20),
            f"{k + 1} 章节标题{k} ............................ {k + 3}",
            fontname="china-s",
            fontsize=11,
        )
    for _n, title in enumerate(
        ["第一章 概述", "第二章 安装", "第三章 配置", "第四章 运维"], start=1
    ):
        page = pdf.new_page()
        page.insert_text((72, 80), title, fontname="china-s", fontsize=22)
        for k in range(6):
            page.insert_text(
                (72, 130 + k * 20),
                f"{title}的第 {k} 行说明文字，保证正文字号占多数。",
                fontname="china-s",
                fontsize=11,
            )
    doc = parse_pdf(pdf.tobytes(), DOC)
    assert all("目录" not in b.heading_path for b in doc.blocks)
    assert all("........" not in b.text for b in doc.blocks)
    assert (DOC, "第二章 安装") in [b.heading_path for b in doc.blocks]
