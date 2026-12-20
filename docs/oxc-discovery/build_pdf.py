#!/usr/bin/env python3
"""Build the styled HTML and PDF for the OXC discovery design document."""
from pathlib import Path
import subprocess
import markdown

ROOT = Path(__file__).resolve().parent
MD_PATH = ROOT / "OXC连纤发现-编码方案设计.md"
HTML_PATH = ROOT / "OXC连纤发现-编码方案设计.html"
PDF_PATH = ROOT / "OXC连纤发现-编码方案设计.pdf"

text = MD_PATH.read_text(encoding="utf-8")
lines = text.splitlines()
if lines and lines[0].startswith("# "):
    lines = lines[1:]
    while lines and not lines[0].strip():
        lines.pop(0)
# The cover already carries document metadata; start the body at 摘要.
while lines and not lines[0].startswith("## 摘要"):
    lines.pop(0)
text = "\n".join(lines)

md = markdown.Markdown(
    extensions=["extra", "tables", "toc", "sane_lists", "fenced_code"],
    extension_configs={"toc": {"toc_depth": "2-3", "permalink": False}},
)
body = md.convert(text)
toc_html = md.toc

CSS = r"""
@page {
  size: A4;
  margin: 18mm 16mm 18mm 16mm;
}
html { -webkit-print-color-adjust: exact; }
body {
  font-family: "Noto Sans CJK SC", "Noto Sans CJK JP", "Noto Sans", sans-serif;
  font-size: 10.2pt;
  line-height: 1.68;
  color: #1f2937;
  margin: 0;
}
.cover {
  page-break-after: always;
  min-height: 240mm;
  padding-top: 10mm;
  box-sizing: border-box;
}
.cover .kicker {
  font-size: 10pt;
  letter-spacing: 0.18em;
  color: #2563eb;
  font-weight: 700;
  margin-bottom: 18mm;
}
.cover h1 {
  font-size: 27pt;
  line-height: 1.3;
  margin: 0 0 8mm 0;
  color: #0f172a;
  letter-spacing: -0.02em;
}
.cover .subtitle {
  font-size: 13pt;
  color: #475569;
  margin: 0 0 16mm 0;
  line-height: 1.6;
}
.cover .meta {
  border-top: 2px solid #dbeafe;
  padding-top: 6mm;
  font-size: 9.5pt;
  color: #475569;
  line-height: 1.9;
}
.cover .meta b { color: #0f172a; }
.cover .abstract {
  margin-top: 14mm;
  background: #f8fafc;
  border-left: 4px solid #2563eb;
  padding: 5mm 6mm;
  font-size: 10pt;
  color: #334155;
  text-align: left;
}
.toc-page { page-break-after: always; }
.toc-page h2 {
  font-size: 18pt;
  border-bottom: 2px solid #2563eb;
  padding-bottom: 3mm;
  margin-top: 0;
}
.toc, #TOC {
  font-size: 9.1pt;
  column-count: 2;
  column-gap: 10mm;
}
.toc ul, .toc li, #TOC ul, #TOC li { list-style: none; }
.toc ul, #TOC ul { padding-left: 0; margin: 0; }
.toc ul ul, #TOC ul ul { padding-left: 5mm; }
.toc li, #TOC li { margin: 1.1mm 0; line-height: 1.4; break-inside: avoid; }
.toc a, .toc a:visited, #TOC a, #TOC a:visited { color: #1e293b !important; text-decoration: none; }
.toc > ul > li > a, #TOC > ul > li > a { font-weight: 700; color: #0f172a !important; }
.toc ul ul a, #TOC ul ul a { color: #475569 !important; font-weight: 400; }

h1, h2, h3, h4 {
  color: #0f172a;
  line-height: 1.35;
  page-break-after: avoid;
}
h2 {
  font-size: 16.5pt;
  margin: 8mm 0 4mm 0;
  padding-bottom: 2.5mm;
  border-bottom: 1.5px solid #dbeafe;
}
h3 {
  font-size: 12.5pt;
  margin: 6mm 0 2.5mm 0;
  color: #1d4ed8;
}
h4 {
  font-size: 11pt;
  margin: 4mm 0 2mm 0;
  color: #334155;
}
p { margin: 0 0 2.6mm 0; text-align: justify; }
ul, ol { margin: 1.5mm 0 3mm 0; padding-left: 6mm; }
li { margin: 1.1mm 0; }
code {
  font-family: "Noto Sans Mono CJK SC", "DejaVu Sans Mono", monospace;
  font-size: 8.8pt;
  background: #f1f5f9;
  color: #0f172a;
  padding: 0.3mm 1.2mm;
  border-radius: 3px;
}
pre {
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-left: 4px solid #93c5fd;
  padding: 3.2mm 4mm;
  margin: 3mm 0 4mm 0;
  white-space: pre-wrap;
  word-break: break-word;
  font-size: 8.4pt;
  line-height: 1.5;
  page-break-inside: avoid;
}
pre code { background: none; padding: 0; font-size: 8.4pt; color: #0f172a; }
table {
  width: 100%;
  border-collapse: collapse;
  margin: 3mm 0 5mm 0;
  font-size: 9pt;
  page-break-inside: avoid;
}
th {
  background: #eff6ff;
  color: #0f172a;
  font-weight: 700;
  text-align: left;
  padding: 2.2mm 2.2mm;
  border: 1px solid #dbeafe;
}
td {
  padding: 2mm 2.2mm;
  border: 1px solid #e2e8f0;
  vertical-align: top;
}
tr:nth-child(even) td { background: #fbfdff; }
blockquote {
  margin: 3mm 0 4mm 0;
  padding: 3mm 4mm;
  background: #f8fafc;
  border-left: 4px solid #60a5fa;
  color: #334155;
}
blockquote p:last-child { margin-bottom: 0; }
hr { border: 0; border-top: 1px solid #e2e8f0; margin: 6mm 0; }
strong { color: #0f172a; }
a { color: #1d4ed8; }
"""

COVER = """
<div class="cover">
  <div class="kicker">TECHNICAL DESIGN · INTERNAL</div>
  <h1>OXC 连纤发现<br>基于自环掩码与受约束编码<br>组合方案设计</h1>
  <div class="subtitle">从“端口码字识别”到“带噪声的一对一匹配”的完整设计</div>
  <div class="meta">
    <div><b>版本</b>　v0.1</div>
    <div><b>日期</b>　2026-12-07</div>
    <div><b>适用范围</b>　OXC 端口与路由器/交换机端口对应关系发现</div>
    <div><b>文档性质</b>　方案设计，不是现场部署手册</div>
  </div>
  <div class="abstract">
    <b>摘要</b><br>
    将 OXC 连纤发现抽象为“码本识别 + 一对一匹配”：每轮对码字当前位为 1 的端口建自环，
    每个交换机端口观测到一段二进制序列；用受约束纠错码保证可区分性，用阈值拒绝和
    Hungarian 分配处理无关端口，用自环复核处理低置信度项。
  </div>
</div>
<div class="toc-page">
  <h2>目录</h2>
  TOC_PLACEHOLDER
</div>
"""

html_doc = f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<title>OXC 连纤发现：基于自环掩码与受约束编码的组合方案设计</title>
<style>{CSS}</style>
</head>
<body>
{COVER.replace('TOC_PLACEHOLDER', toc_html)}
{body}
</body>
</html>"""

HTML_PATH.write_text(html_doc, encoding="utf-8")
subprocess.run(
    [
        "google-chrome",
        "--headless",
        "--disable-gpu",
        "--no-sandbox",
        "--no-pdf-header-footer",
        f"--print-to-pdf={PDF_PATH}",
        f"file://{HTML_PATH}",
    ],
    check=True,
    stdout=subprocess.PIPE,
    stderr=subprocess.PIPE,
)
print(HTML_PATH)
print(PDF_PATH)

# Add simple page numbers ("n / total") without changing the HTML layout.
try:
    from pypdf import PdfReader, PdfWriter
    from reportlab.pdfgen import canvas
    from reportlab.lib.colors import Color
    from io import BytesIO

    reader = PdfReader(str(PDF_PATH))
    total = len(reader.pages)
    writer = PdfWriter()
    for idx, page in enumerate(reader.pages, start=1):
        width = float(page.mediabox.width)
        height = float(page.mediabox.height)
        buf = BytesIO()
        c = canvas.Canvas(buf, pagesize=(width, height))
        c.setFillColor(Color(0.58, 0.65, 0.72))
        c.setFont("Helvetica", 8)
        c.drawRightString(width - 45, 18, f"{idx} / {total}")
        c.save()
        buf.seek(0)
        overlay = PdfReader(buf).pages[0]
        page.merge_page(overlay)
        writer.add_page(page)
    with open(PDF_PATH, "wb") as fh:
        writer.write(fh)
except Exception as exc:
    print(f"page-number overlay skipped: {exc}")
