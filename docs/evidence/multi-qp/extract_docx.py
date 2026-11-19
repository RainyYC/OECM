import sys, os
from docx import Document
from docx.table import Table
from docx.text.paragraph import Paragraph
from docx.oxml.ns import qn

def iter_block_items(parent):
    body = parent.element.body
    for child in body.iterchildren():
        if child.tag == qn('w:p'):
            yield Paragraph(child, parent)
        elif child.tag == qn('w:tbl'):
            yield Table(child, parent)

def dump(path, out):
    doc = Document(path)
    lines = []
    ti = 0
    for block in iter_block_items(doc):
        if isinstance(block, Paragraph):
            txt = block.text.strip()
            style = block.style.name if block.style is not None else ''
            if txt:
                prefix = f"[{style}] " if style and style.lower() not in ('normal',) else ""
                lines.append(prefix + txt)
        else:
            ti += 1
            lines.append(f"--- TABLE {ti} ({len(block.rows)} rows x {len(block.columns)} cols) ---")
            for row in block.rows:
                cells = []
                prev = None
                for c in row.cells:
                    t = c.text.replace('\n', ' / ').strip()
                    if t == prev:
                        continue
                    cells.append(t)
                    prev = t
                lines.append(" | ".join(cells))
            lines.append(f"--- END TABLE {ti} ---")
    with open(out, 'w', encoding='utf-8') as f:
        f.write("\n".join(lines))
    print(path, "->", out, len(lines), "lines")

dump(sys.argv[1], sys.argv[2])
